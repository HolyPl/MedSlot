package com.medslot.infrastructure.availability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.availability.UnitDayPlanCodec;
import com.medslot.domain.availability.UnitDayPlanCodec.EncodedSlice;
import com.medslot.infrastructure.availability.UnitDayRedisProjectionStore.PublishOutcome;
import com.medslot.infrastructure.inbox.TransactionalInbox;
import com.medslot.infrastructure.outbox.OutboxDeliveryStore;
import com.medslot.infrastructure.outbox.OutboxDeliveryStore.Claim;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import com.rabbitmq.client.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Isolated PG -> Outbox -> RabbitMQ -> TransactionalInbox -> unit_day_projection_pending -> Redis CAS pipeline (D-M03-03 §5).
 *
 * <p>Never registered as a Spring bean or background scheduler; explicitly driven in isolated integration tests.
 */
public final class UnitDayProjectionPipeline {
    public static final String EVENT_TYPE = "UnitDayPlanChanged";
    public static final String EXCHANGE = "ms.c2.events.v1";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int[] BACKOFF_SECONDS = {1, 2, 4, 8, 16};

    public record DayVersionChange(UUID unitId, LocalDate utcDay, long version) {}
    public record PendingProcessResult(int processed, int succeeded, int failed) {}

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final UnitDayRedisProjectionStore redisStore;
    private final OutboxDeliveryStore deliveryStore;

    public UnitDayProjectionPipeline(DataSource dataSource, UnitDayRedisProjectionStore redisStore) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.redisStore = Objects.requireNonNull(redisStore);
        this.deliveryStore = new OutboxDeliveryStore(dataSource, 5);
    }

    public OutboxDeliveryStore deliveryStore() { return deliveryStore; }

    /** Appends chunked UnitDayPlanChanged events into TransactionalOutbox inside caller's existing transaction (no patient PII). */
    public static List<UUID> appendUnitDayChangedEvents(
        TransactionalOutbox outbox, UUID tenantId, String aggregateType, UUID aggregateId,
        long aggregateVersion, List<DayVersionChange> changes, Instant occurredAt
    ) {
        if (changes == null || changes.isEmpty()) return List.of();
        var sorted = new ArrayList<>(changes);
        sorted.sort(Comparator.comparing((DayVersionChange c) -> c.unitId().toString())
            .thenComparing(DayVersionChange::utcDay));
        int chunkSize = 128;
        int parts = (sorted.size() + chunkSize - 1) / chunkSize;
        var eventIds = new ArrayList<UUID>(parts);
        for (int p = 0; p < parts; p++) {
            var sub = sorted.subList(p * chunkSize, Math.min(sorted.size(), (p + 1) * chunkSize));
            UUID eventId = UUID.nameUUIDFromBytes((EVENT_TYPE + ":" + tenantId + ":" + aggregateType
                + ":" + aggregateId + ":" + aggregateVersion + ":" + (p + 1)).getBytes(StandardCharsets.UTF_8));
            var daysList = sub.stream().map(d -> Map.<String, Object>of(
                "unitId", d.unitId().toString(),
                "utcDay", d.utcDay().toString(),
                "version", d.version())).toList();
            var envelope = new LinkedHashMap<String, Object>();
            envelope.put("schemaVersion", 1);
            envelope.put("payloadVersion", 1);
            envelope.put("eventId", eventId.toString());
            envelope.put("eventType", EVENT_TYPE);
            envelope.put("tenantId", tenantId.toString());
            envelope.put("aggregateType", aggregateType);
            envelope.put("aggregateId", aggregateId.toString());
            envelope.put("aggregateVersion", aggregateVersion);
            envelope.put("occurredAt", occurredAt.toString());
            envelope.put("payload", Map.of("part", p + 1, "parts", parts, "days", daysList));
            try {
                String json = MAPPER.writeValueAsString(envelope);
                if (json.getBytes(StandardCharsets.UTF_8).length > 65_536) {
                    throw new IllegalStateException("UnitDayPlanChanged envelope exceeds 64KiB");
                }
                outbox.append(tenantId.toString(), eventId.toString(), json);
                eventIds.add(eventId);
            } catch (Exception ex) {
                throw new IllegalStateException("failed to serialize UnitDayPlanChanged", ex);
            }
        }
        return eventIds;
    }

    /** Declares isolated durable direct exchange and tenant-scoped queue on RabbitMQ. */
    public static String declareTopology(Channel ch, String queuePrefix, UUID tenantId) throws Exception {
        ch.exchangeDeclare(EXCHANGE, BuiltinExchangeType.DIRECT, true);
        String routingKey = "unit-day.v1." + tenantId;
        String queueName = queuePrefix + ".unit-day.v1." + tenantId;
        ch.queueDeclare(queueName, true, false, false, null);
        ch.queueBind(queueName, EXCHANGE, routingKey);
        return queueName;
    }

    /**
     * Claims ONLY (tenantId, UnitDayPlanChanged) outbox rows with lease & fencing token via
     * {@link OutboxDeliveryStore}, publishes with mandatory + publisher confirm + ReturnListener,
     * and conditionally completes via delivery_token (never directly sets published_at without lease fencing!).
     */
    public int publishTenantUnitDayEvents(Channel ch, UUID tenantId) throws Exception {
        return publishTenantUnitDayEvents(ch, tenantId, Duration.ofSeconds(10));
    }

    public int publishTenantUnitDayEvents(Channel ch, UUID tenantId, Duration lease) throws Exception {
        ch.confirmSelect();
        var returnedIds = java.util.Collections.synchronizedSet(new HashSet<String>());
        ReturnListener rl = (replyCode, replyText, exchange, routingKey, properties, body) -> {
            if (properties != null && properties.getMessageId() != null) {
                returnedIds.add(properties.getMessageId());
            }
        };
        ch.addReturnListener(rl);
        try {
            String routingKey = "unit-day.v1." + tenantId;
            List<Claim> claims = deliveryStore.claimForTenantAndEventType(tenantId.toString(), EVENT_TYPE, 64, lease);
            int published = 0;
            for (Claim claim : claims) {
                var props = new AMQP.BasicProperties.Builder()
                    .messageId(claim.eventId())
                    .contentType("application/json")
                    .deliveryMode(2)
                    .headers(Map.of("tenantId", tenantId.toString(), "eventType", EVENT_TYPE,
                        "deliveryToken", claim.token()))
                    .build();
                ch.basicPublish(EXCHANGE, routingKey, true, props, claim.envelope().getBytes(StandardCharsets.UTF_8));
                boolean confirmed = ch.waitForConfirms(5000);
                if (confirmed && !returnedIds.contains(claim.eventId())) {
                    if (deliveryStore.published(claim)) {
                        published++;
                    }
                } else {
                    deliveryStore.failed(claim, Duration.ofMillis(100));
                }
            }
            return published;
        } finally {
            ch.removeReturnListener(rl);
        }
    }

    /**
     * Consumes one message from RabbitMQ queue via existing {@link TransactionalInbox}:
     * atomically records Inbox + UPSERTs unit_day_projection_pending (NO Redis/network in tx), then ACKs.
     */
    public TransactionalInbox.Result consumeOneToPending(Channel ch, String queueName, UUID expectedTenantId, String consumerId) throws Exception {
        var inbox = new TransactionalInbox(dataSource, expectedTenantId.toString(), consumerId, EVENT_TYPE, 3, (txJdbc, body) -> {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> env = MAPPER.readValue(body, Map.class);
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = (Map<String, Object>) env.get("payload");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> days = (List<Map<String, Object>>) payload.get("days");
                for (var d : days) {
                    UUID unitId = UUID.fromString((String) d.get("unitId"));
                    LocalDate utcDay = LocalDate.parse((String) d.get("utcDay"));
                    long targetVer = ((Number) d.get("version")).longValue();
                    txJdbc.update("""
                        INSERT INTO unit_day_projection_pending(tenant_id, unit_id, utc_day, target_version, attempts, next_attempt_at, updated_at)
                        VALUES (?, ?, ?, ?, 0, now(), now())
                        ON CONFLICT (tenant_id, unit_id, utc_day) DO UPDATE
                        SET target_version = GREATEST(unit_day_projection_pending.target_version, EXCLUDED.target_version),
                            attempts = CASE WHEN EXCLUDED.target_version > unit_day_projection_pending.target_version THEN 0 ELSE unit_day_projection_pending.attempts END,
                            next_attempt_at = CASE WHEN EXCLUDED.target_version > unit_day_projection_pending.target_version THEN now() ELSE unit_day_projection_pending.next_attempt_at END,
                            updated_at = now()
                        """, expectedTenantId, unitId, utcDay, targetVer);
                }
            } catch (Exception ex) {
                throw new IllegalStateException("invalid UnitDayPlanChanged payload", ex);
            }
        });
        return inbox.consumeOne(ch, queueName);
    }

    /**
     * Bounded pending rebuild loop (§5.3): reads up to maxKeys due rows (no row lock held across network),
     * reads PG RR current version w & active allocations, builds & CAS-publishes to Redis,
     * then conditionally deletes WHERE key AND target_version = :readTarget.
     */
    public PendingProcessResult processPendingBatch(UUID tenantId, long deltaMicros, int headTtlSec, int maxKeys) {
        var due = jdbc.queryForList("""
            SELECT unit_id, utc_day, target_version, attempts
            FROM unit_day_projection_pending
            WHERE tenant_id = ? AND attempts < 5 AND next_attempt_at <= now()
            ORDER BY next_attempt_at, unit_id, utc_day
            LIMIT ?
            """, tenantId, Math.min(maxKeys, 64));
        int ok = 0, fail = 0;
        TransactionTemplate rr = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        rr.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        rr.setReadOnly(true);

        for (var row : due) {
            UUID unitId = (UUID) row.get("unit_id");
            LocalDate utcDay = ((java.sql.Date) row.get("utc_day")).toLocalDate();
            long targetVer = ((Number) row.get("target_version")).longValue();
            int attempts = ((Number) row.get("attempts")).intValue();

            EncodedSlice slice = rr.execute(status -> {
                var vers = jdbc.queryForList("""
                    SELECT version FROM occupancy_day_version
                    WHERE tenant_id = ? AND subject_kind = 'UNIT' AND subject_id = ? AND utc_day = ?
                    """, Long.class, tenantId, unitId, utcDay);
                if (vers.isEmpty() || vers.getFirst() < targetVer) return null;
                long pgVer = vers.getFirst();
                Instant dayStart = utcDay.atStartOfDay(ZoneOffset.UTC).toInstant();
                Instant dayEnd = utcDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
                var busy = jdbc.query("""
                    SELECT lower(span), upper(span) FROM resource_allocation
                    WHERE tenant_id = ? AND unit_id = ? AND active
                      AND span && tstzrange(?, ?, '[)')
                    """, (rs, n) -> new TimeInterval(
                        rs.getObject(1, OffsetDateTime.class).toInstant(),
                        rs.getObject(2, OffsetDateTime.class).toInstant()),
                    tenantId, unitId,
                    OffsetDateTime.ofInstant(dayStart, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(dayEnd, ZoneOffset.UTC));
                return UnitDayPlanCodec.encodeFromBusy(tenantId, unitId, utcDay, deltaMicros, pgVer, busy);
            });

            if (slice == null) {
                markPendingFailure(tenantId, unitId, utcDay, targetVer, attempts, "PG_VERSION_BEHIND_OR_MISSING");
                fail++;
                continue;
            }
            PublishOutcome outcome = redisStore.publishCas(slice, headTtlSec);
            if (outcome == PublishOutcome.PUBLISHED || outcome == PublishOutcome.IDEMPOTENT || outcome == PublishOutcome.STALE) {
                // Conditional delete: only delete if target_version did NOT advance concurrently!
                jdbc.update("""
                    DELETE FROM unit_day_projection_pending
                    WHERE tenant_id = ? AND unit_id = ? AND utc_day = ? AND target_version = ?
                    """, tenantId, unitId, utcDay, targetVer);
                ok++;
            } else {
                markPendingFailure(tenantId, unitId, utcDay, targetVer, attempts, "REDIS_" + outcome.name());
                fail++;
            }
        }
        return new PendingProcessResult(due.size(), ok, fail);
    }

    private void markPendingFailure(UUID tenantId, UUID unitId, LocalDate utcDay, long targetVer, int attempts, String code) {
        int backoff = BACKOFF_SECONDS[Math.min(attempts, BACKOFF_SECONDS.length - 1)];
        jdbc.update("""
            UPDATE unit_day_projection_pending
            SET attempts = attempts + 1,
                next_attempt_at = now() + (? || ' seconds')::interval,
                last_error_code = ?,
                updated_at = now()
            WHERE tenant_id = ? AND unit_id = ? AND utc_day = ? AND target_version = ? AND attempts = ?
            """, backoff, code, tenantId, unitId, utcDay, targetVer, attempts);
    }
}
