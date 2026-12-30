package com.medslot.infrastructure.waitlist;

import com.medslot.infrastructure.inbox.TransactionalInbox;
import com.medslot.infrastructure.outbox.OutboxDeliveryStore;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * D-M05-01 §5.2 Reliable RabbitMQ release-event publisher & consumer for Waitlist matching.
 * Uses dedicated exchange/queue/consumer namespace so it NEVER steals UnitDayPlanChanged or HoldExpiryDue queues.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>OutboxDeliveryStore lease-based claim for ResourcesReleased & HoldExpired + mandatory/confirm publish.</li>
 *   <li>TransactionalInbox + waitlist_work ingestion commit atomically in ONE PG transaction BEFORE basicAck.</li>
 *   <li>Duplicate deliveries (same eventId) deduplicated by TransactionalInbox; different eventIds for the same
 *       business release deduplicated by waitlist_work UNIQUE(tenant_id, release_key).</li>
 *   <li>HoldExpired with waitlistOwned=true is acknowledged as NOOP (never opens a duplicate root chain).</li>
 * </ul>
 */
public final class WaitlistMqPipeline {
    public static final String CONSUMER_NAME = "waitlist-release-consumer";
    public static final String EVENT_RESOURCES_RELEASED = "ResourcesReleased";
    public static final String EVENT_HOLD_EXPIRED = "HoldExpired";

    private final DataSource dataSource;
    private final OutboxDeliveryStore outboxDelivery;
    private final WaitlistService waitlistService;
    private final String exchange;
    private final String queue;
    private final String routingKey;

    public WaitlistMqPipeline(DataSource dataSource, WaitlistService waitlistService, String prefix) {
        String p = (prefix == null || prefix.isBlank()) ? "medslot.wl" : prefix.trim();
        this.dataSource = Objects.requireNonNull(dataSource);
        this.outboxDelivery = new OutboxDeliveryStore(dataSource, 5);
        this.waitlistService = Objects.requireNonNull(waitlistService);
        this.exchange = p + ".release.exchange";
        this.queue = p + ".release.queue";
        this.routingKey = p + ".release";
    }

    public String exchange() { return exchange; }
    public String queue() { return queue; }
    public String routingKey() { return routingKey; }

    public void declareTopology(Channel ch) throws Exception {
        ch.exchangeDeclare(exchange, "direct", true);
        ch.queueDeclare(queue, true, false, false, null);
        ch.queueBind(queue, exchange, routingKey);
    }

    /**
     * Claims pending ResourcesReleased & HoldExpired outbox rows via lease and publishes with mandatory+confirm.
     * Returns count of published & confirmed events.
     */
    public int publishPendingReleaseEvents(Channel ch, int batchSize, Duration leaseDuration) throws Exception {
        ch.confirmSelect();
        int published = 0;
        for (String eventType : List.of(EVENT_RESOURCES_RELEASED, EVENT_HOLD_EXPIRED)) {
            var claimed = outboxDelivery.claimForEventType(eventType, batchSize, leaseDuration);
            for (var ev : claimed) {
                var returned = new AtomicBoolean(false);
                var listener = ch.addReturnListener(r -> returned.set(true));
                try {
                    var props = new AMQP.BasicProperties.Builder()
                        .contentType("application/json")
                        .deliveryMode(2)
                        .messageId(ev.eventId()).headers(ev.traceHeaders())
                        .type(eventType)
                        .build();
                    ch.basicPublish(exchange, routingKey, true, props, ev.envelope().getBytes(StandardCharsets.UTF_8));
                    boolean acked = ch.waitForConfirms(5_000L);
                    if (acked && !returned.get()) {
                        outboxDelivery.published(ev);
                        published++;
                    } else {
                        outboxDelivery.failed(ev, Duration.ofSeconds(2));
                    }
                } catch (Exception ex) {
                    outboxDelivery.failed(ev, Duration.ofSeconds(2));
                } finally {
                    ch.removeReturnListener(listener);
                }
            }
        }
        return published;
    }

    public record ConsumeStats(int applied, int deduplicated, int skippedNoop, int failed) {}

    /**
     * Consumes up to {@code maxMessages} from RabbitMQ: commits TransactionalInbox + waitlist_work in ONE PG tx,
     * and ONLY calls basicAck AFTER PG commit succeeds.
     */
    public ConsumeStats consumeAvailable(Channel ch, int maxMessages) throws Exception {
        return consumeAvailable(ch, maxMessages, false);
    }

    /**
     * Overload with {@code simulateDropAckAfterCommit} to test Inbox commit -> lost ACK -> broker redelivery dedup.
     */
    public ConsumeStats consumeAvailable(Channel ch, int maxMessages, boolean simulateDropAckAfterCommit) throws Exception {
        int applied = 0, dedup = 0, noop = 0, failed = 0;
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var txTemplate = new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        var jdbc = new JdbcTemplate(dataSource);
        for (int i = 0; i < maxMessages; i++) {
            GetResponse resp = ch.basicGet(queue, false);
            if (resp == null) break;
            long tag = resp.getEnvelope().getDeliveryTag();
            String body = new String(resp.getBody(), StandardCharsets.UTF_8);
            try {
                var root = mapper.readTree(body);
                String tenantId = root.path("tenantId").asText("");
                String eventId = root.path("eventId").asText(resp.getProps() != null ? resp.getProps().getMessageId() : ("wl-" + tag));
                String eventType = root.path("eventType").asText("");

                // Atomic PG commit: inbox_event dedup + waitlist_work ingestion in ONE root transaction BEFORE basicAck!
                var outcomeHolder = new WaitlistService.IngestOutcome[1];
                Boolean newlyProcessed = txTemplate.execute(status -> {
                    int ins = jdbc.update("""
                        INSERT INTO inbox_event(tenant_id, consumer_id, event_id, envelope)
                        VALUES (?,?,?,?::jsonb)
                        ON CONFLICT (tenant_id, consumer_id, event_id) DO NOTHING
                        """, tenantId, CONSUMER_NAME, eventId, body);
                    if (ins == 0) return Boolean.FALSE;
                    outcomeHolder[0] = waitlistService.ingestOutboxEnvelopeInTx(jdbc, body);
                    return Boolean.TRUE;
                });

                if (!simulateDropAckAfterCommit) {
                    ch.basicAck(tag, false);
                } else {
                    ch.basicNack(tag, false, true);
                }
                if (!Boolean.TRUE.equals(newlyProcessed)) {
                    dedup++;
                } else if (outcomeHolder[0] == WaitlistService.IngestOutcome.CREATED) {
                    applied++;
                } else if (outcomeHolder[0] == WaitlistService.IngestOutcome.DUPLICATE_RELEASE_KEY) {
                    dedup++;
                } else {
                    noop++;
                }
            } catch (Exception ex) {
                failed++;
                try { ch.basicNack(tag, false, true); } catch (Exception ignored) {}
            }
        }
        return new ConsumeStats(applied, dedup, noop, failed);
    }
}
