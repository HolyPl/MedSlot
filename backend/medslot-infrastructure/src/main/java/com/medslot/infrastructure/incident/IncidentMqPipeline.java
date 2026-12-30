package com.medslot.infrastructure.incident;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.outbox.OutboxDeliveryStore;
import com.rabbitmq.client.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

/**
 * Reliable RabbitMQ pipeline for Module 7 {@code IncidentChanged} events (D-M07-01 §3 & §5):
 * Outbox ({@link OutboxDeliveryStore#claimForEventType}) -> RabbitMQ (mandatory + publisher confirms)
 * -> {@code inbox_event} dedup in PG tx -> wakeup {@link IncidentRecoveryAnalyzer}.
 * Supports simulated lost ACK after commit for redelivery dedup verification, and graceful degradation
 * when RabbitMQ is offline (PG {@code recovery_work} fallback always completes analysis).
 */
public final class IncidentMqPipeline implements AutoCloseable {
    public static final String CONSUMER_NAME = "incident-recovery-analyzer";
    public static final String EVENT_INCIDENT_CHANGED = "IncidentChanged";
    public static final String EVENT_RECOVERY_SOLVE_QUEUED = "RecoverySolveQueued";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record PublishSummary(int published, int failed) {}
    public record ConsumeSummary(int delivered, int processed, int duplicates, int analyzedGroups, int solvedJobs) {
        public ConsumeSummary(int delivered, int processed, int duplicates, int analyzedGroups) {
            this(delivered, processed, duplicates, analyzedGroups, 0);
        }
    }

    private final OutboxDeliveryStore outboxDelivery;
    private final IdentityService identity;
    private final IncidentRecoveryAnalyzer analyzer;
    private final RecoveryPlanService recoveryPlanService;
    private final ConnectionFactory connectionFactory;
    private final String exchangeName;
    private final String queueName;
    private final String routingKey = "incident.changed";
    private final String solveRoutingKey = "incident.solve.queued";

    private volatile Connection conn;
    private volatile Channel ch;
    private final AtomicInteger mqProcessedCount = new AtomicInteger();
    private final AtomicInteger mqSolveProcessedCount = new AtomicInteger();

    public IncidentMqPipeline(
        DataSource dataSource,
        IdentityService identity,
        IncidentRecoveryAnalyzer analyzer,
        ConnectionFactory connectionFactory,
        String namespace
    ) {
        this(dataSource, identity, analyzer, null, connectionFactory, namespace);
    }

    public IncidentMqPipeline(
        DataSource dataSource,
        IdentityService identity,
        IncidentRecoveryAnalyzer analyzer,
        RecoveryPlanService recoveryPlanService,
        ConnectionFactory connectionFactory,
        String namespace
    ) {
        this.outboxDelivery = new OutboxDeliveryStore(Objects.requireNonNull(dataSource), 5);
        this.identity = Objects.requireNonNull(identity);
        this.analyzer = Objects.requireNonNull(analyzer);
        this.recoveryPlanService = recoveryPlanService;
        this.connectionFactory = Objects.requireNonNull(connectionFactory);
        String ns = (namespace == null || namespace.isBlank()) ? "medslot" : namespace;
        this.exchangeName = ns + ".incident.exchange";
        this.queueName = ns + ".incident.queue";
    }

    public int totalMqProcessed() { return mqProcessedCount.get(); }
    public int totalMqSolveProcessed() { return mqSolveProcessedCount.get(); }
    public String exchangeName() { return exchangeName; }
    public String queueName() { return queueName; }

    public synchronized void ensureTopology() throws Exception {
        if (conn == null || !conn.isOpen()) {
            conn = connectionFactory.newConnection("medslot-incident-mq");
            ch = conn.createChannel();
            ch.confirmSelect();
            ch.exchangeDeclare(exchangeName, BuiltinExchangeType.DIRECT, true);
            ch.queueDeclare(queueName, true, false, false, Map.of());
            ch.queueBind(queueName, exchangeName, routingKey);
            ch.queueBind(queueName, exchangeName, solveRoutingKey);
        }
    }

    /** Publishes pending IncidentChanged & RecoverySolveQueued outbox rows to RabbitMQ with mandatory flag & confirms. */
    public PublishSummary publishPendingOutbox(int limit) {
        int published = 0, failed = 0;
        var s1 = publishForEventType(EVENT_INCIDENT_CHANGED, routingKey, limit);
        published += s1.published();
        failed += s1.failed();
        var s2 = publishForEventType(EVENT_RECOVERY_SOLVE_QUEUED, solveRoutingKey, limit);
        published += s2.published();
        failed += s2.failed();
        return new PublishSummary(published, failed);
    }

    private PublishSummary publishForEventType(String eventType, String rk, int limit) {
        int published = 0, failed = 0;
        var claimed = outboxDelivery.claimForEventType(eventType, limit, Duration.ofSeconds(15));
        for (var ev : claimed) {
            try {
                ensureTopology();
                var returned = new AtomicBoolean(false);
                var listener = ch.addReturnListener(r -> returned.set(true));
                try {
                    var props = new AMQP.BasicProperties.Builder()
                        .contentType("application/json")
                        .deliveryMode(2)
                        .messageId(ev.eventId()).headers(ev.traceHeaders())
                        .type(eventType)
                        .build();
                    ch.basicPublish(exchangeName, rk, true, props, ev.envelope().getBytes(StandardCharsets.UTF_8));
                    boolean acked = ch.waitForConfirms(5_000L);
                    if (acked && !returned.get()) {
                        outboxDelivery.published(ev);
                        published++;
                    } else {
                        outboxDelivery.failed(ev, Duration.ofSeconds(2));
                        failed++;
                    }
                } finally {
                    ch.removeReturnListener(listener);
                }
            } catch (Exception ex) {
                failed++;
                try { outboxDelivery.failed(ev, Duration.ofSeconds(2)); } catch (Exception ignored) {}
            }
        }
        return new PublishSummary(published, failed);
    }

    public ConsumeSummary pollAndConsume(int maxMessages) {
        return pollAndConsume(maxMessages, false);
    }

    /**
     * Polls up to maxMessages from RabbitMQ, records in {@code inbox_event} in ONE PG tx, triggers analyzer,
     * and ACKs ONLY after commit. When {@code simulateLostAckAfterCommit} is true, closes channel without ACK
     * so broker redelivers the message and proves TransactionalInbox deduplication!
     */
    public ConsumeSummary pollAndConsume(int maxMessages, boolean simulateLostAckAfterCommit) {
        int delivered = 0, processed = 0, duplicates = 0, analyzed = 0, solved = 0;
        try {
            ensureTopology();
            for (int i = 0; i < maxMessages; i++) {
                GetResponse resp = ch.basicGet(queueName, false);
                if (resp == null) break;
                delivered++;
                long tag = resp.getEnvelope().getDeliveryTag();
                String body = new String(resp.getBody(), StandardCharsets.UTF_8);
                try {
                    JsonNode root = MAPPER.readTree(body);
                    String eventId = root.path("eventId").asText();
                    String eventType = root.path("eventType").asText(EVENT_INCIDENT_CHANGED);
                    UUID tenantId = UUID.fromString(root.path("tenantId").asText());
                    boolean firstTime = Boolean.TRUE.equals(identity.withSystemTenantTransaction(tenantId, txJdbc -> {
                        int ins = txJdbc.update("""
                            INSERT INTO inbox_event(tenant_id, consumer_id, event_id, envelope)
                            VALUES (?, ?, ?, ?::jsonb)
                            ON CONFLICT (tenant_id, consumer_id, event_id) DO NOTHING
                            """, tenantId.toString(), CONSUMER_NAME, eventId, body);
                        return ins == 1;
                    }));
                    if (firstTime) {
                        processed++;
                        mqProcessedCount.incrementAndGet();
                        if (EVENT_RECOVERY_SOLVE_QUEUED.equals(eventType)) {
                            if (recoveryPlanService != null) {
                                String jobIdStr = root.path("payload").path("jobId").asText("");
                                if (!jobIdStr.isBlank()) {
                                    String out = recoveryPlanService.processSpecificJobIfQueued(tenantId, UUID.fromString(jobIdStr));
                                    if (!"SKIPPED".equals(out)) {
                                        solved++;
                                        mqSolveProcessedCount.incrementAndGet();
                                    }
                                }
                            }
                        } else {
                            var tick = analyzer.runOneTick();
                            analyzed += tick.completed() + tick.merged();
                        }
                    } else {
                        duplicates++;
                    }
                    if (simulateLostAckAfterCommit) {
                        // Drop channel without ACK so RabbitMQ redelivers!
                        close();
                        break;
                    }
                    ch.basicAck(tag, false);
                } catch (Exception ex) {
                    try { ch.basicNack(tag, false, true); } catch (Exception ignored) {}
                    break;
                }
            }
        } catch (Exception ignored) {
            // RabbitMQ offline -> PG recovery_work / recovery_solve_job fallback handles progress!
        }
        return new ConsumeSummary(delivered, processed, duplicates, analyzed, solved);
    }

    @Override
    public synchronized void close() {
        try { if (ch != null && ch.isOpen()) ch.close(); } catch (Exception ignored) {}
        try { if (conn != null && conn.isOpen()) conn.close(); } catch (Exception ignored) {}
        ch = null;
        conn = null;
    }
}
