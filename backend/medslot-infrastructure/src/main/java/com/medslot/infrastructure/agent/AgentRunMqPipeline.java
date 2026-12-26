package com.medslot.infrastructure.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.outbox.OutboxDeliveryStore;
import com.rabbitmq.client.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * D-M08-02 §6: RabbitMQ reliable wakeup pipeline for {@code AgentRunReady.v1}.
 *
 * <p>Reuses OutboxDeliveryStore (publisher confirm + mandatory) and {@code inbox_event} dedup in PG tx
 * (commit BEFORE ACK). Never reactivates PAUSED/SUSPENDED, terminal, or superseded runs.
 */
public final class AgentRunMqPipeline {

    public static final String EVENT_TYPE = "AgentRunReady";
    public static final String CONSUMER_NAME = "agent-run-ready-wakeup-v1";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record ConsumeStats(int delivered, int applied, int deduplicated, int ignoredStaleOrPaused) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;
    private final OutboxDeliveryStore deliveryStore;
    private final String exchangeName;
    private final String queueName;
    private final String routingKey = "agent.run.ready.v1";

    public AgentRunMqPipeline(DataSource dataSource, String topologyPrefix) {
        Objects.requireNonNull(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.txTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.deliveryStore = new OutboxDeliveryStore(dataSource, 5);
        String prefix = Objects.requireNonNull(topologyPrefix);
        this.exchangeName = prefix + ".agent.exchange";
        this.queueName = prefix + ".agent.ready.queue";
    }

    public String exchangeName() { return exchangeName; }
    public String queueName() { return queueName; }

    public void declareTopology(Channel ch) throws Exception {
        ch.exchangeDeclare(exchangeName, BuiltinExchangeType.DIRECT, true);
        ch.queueDeclare(queueName, true, false, false, null);
        ch.queueBind(queueName, exchangeName, routingKey);
    }

    /** Publishes pending {@code AgentRunReady} Outbox rows with publisher confirm + mandatory check. */
    public int publishPendingWakeups(Channel ch, int batchSize, Duration claimLease) throws Exception {
        ch.confirmSelect();
        var claimed = deliveryStore.claimForEventType(EVENT_TYPE, batchSize, claimLease);
        int published = 0;
        for (var item : claimed) {
            boolean[] returned = {false};
            ReturnListener rl = (replyCode, replyText, exchange, rk, props, body) -> returned[0] = true;
            ch.addReturnListener(rl);
            try {
                AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
                    .contentType("application/json")
                    .deliveryMode(2)
                    .messageId(item.eventId())
                    .build();
                ch.basicPublish(exchangeName, routingKey, true, props, item.envelope().getBytes(StandardCharsets.UTF_8));
                boolean confirmed = ch.waitForConfirms(5_000L);
                if (confirmed && !returned[0]) {
                    deliveryStore.published(item);
                    published++;
                } else {
                    deliveryStore.failed(item, Duration.ofSeconds(1));
                }
            } finally {
                ch.removeReturnListener(rl);
            }
        }
        return published;
    }

    /**
     * Consumes available wakeup messages: {@code inbox_event} dedup + conditional wakeup hint commit BEFORE ACK.
     * Supports injecting "committed before ACK" crash window (§8.1).
     */
    public ConsumeStats consumeAvailable(Channel ch, int maxMessages, boolean dropAckAfterCommit) throws Exception {
        int delivered = 0, applied = 0, dedup = 0, ignored = 0;
        List<Long> pendingNacks = new ArrayList<>();
        for (int i = 0; i < maxMessages; i++) {
            GetResponse resp = ch.basicGet(queueName, false);
            if (resp == null) break;
            delivered++;
            long tag = resp.getEnvelope().getDeliveryTag();
            String body = new String(resp.getBody(), StandardCharsets.UTF_8);
            JsonNode env = MAPPER.readTree(body);
            String eventType = env.path("eventType").asText("");
            if (!EVENT_TYPE.equals(eventType)) {
                ignored++;
                if (!dropAckAfterCommit) ch.basicAck(tag, false); else pendingNacks.add(tag);
                continue;
            }
            UUID tenantId = UUID.fromString(env.path("tenantId").asText());
            String eventId = env.path("eventId").asText();
            UUID runId = UUID.fromString(env.path("payload").path("runId").asText());
            long scheduleSeq = env.path("payload").path("scheduleSeq").asLong(-1L);

            String outcome = txTemplate.execute(status -> {
                int inserted = jdbc.update("""
                    INSERT INTO inbox_event(tenant_id, consumer_id, event_id, envelope)
                    VALUES (?, ?, ?, ?::jsonb)
                    ON CONFLICT (tenant_id, consumer_id, event_id) DO NOTHING
                    """, tenantId.toString(), CONSUMER_NAME, eventId, body);
                if (inserted == 0) {
                    return "DUPLICATE";
                }
                // D-M08-02 r2 §12: NEVER pull back due_at (respects retry backoff!).
                // Verify run head_seq matches scheduleSeq and job is READY & actually due!
                List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT j.state, j.due_at, r.head_seq, clock_timestamp() AS db_now
                    FROM agent_run_job j
                    JOIN agent_run r ON r.tenant_id = j.tenant_id AND r.id = j.run_id
                    WHERE j.tenant_id = ? AND j.run_id = ?
                    """, tenantId, runId);
                if (rows.isEmpty()) return "IGNORED";
                var row = rows.getFirst();
                String jState = (String) row.get("state");
                long headSeq = ((Number) row.get("head_seq")).longValue();
                java.time.Instant dueAt = toInstant(row.get("due_at"));
                java.time.Instant dbNow = toInstant(row.get("db_now"));
                boolean seqMatch = scheduleSeq < 0 || headSeq == scheduleSeq;
                boolean isDueNow = dueAt == null || !dueAt.isAfter(dbNow);
                if ("READY".equals(jState) && seqMatch && isDueNow) {
                    return "APPLIED";
                }
                return "IGNORED";
            });

            if ("DUPLICATE".equals(outcome)) dedup++;
            else if ("APPLIED".equals(outcome)) applied++;
            else ignored++;

            if (!dropAckAfterCommit) {
                ch.basicAck(tag, false);
            } else {
                pendingNacks.add(tag);
            }
        }
        for (long tag : pendingNacks) {
            ch.basicNack(tag, false, true);
        }
        return new ConsumeStats(delivered, applied, dedup, ignored);
    }

    private static java.time.Instant toInstant(Object o) {
        if (o == null) return null;
        if (o instanceof java.time.OffsetDateTime odt) return odt.toInstant();
        if (o instanceof java.sql.Timestamp t) return t.toInstant();
        return java.time.Instant.parse(o.toString());
    }
}
