package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.booking.HoldExpiryService.ExpiryFaultHook;
import com.medslot.infrastructure.booking.HoldExpiryService.ReleaseOutcome;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.inbox.TransactionalInbox;
import com.medslot.infrastructure.outbox.OutboxDeliveryStore;
import com.medslot.infrastructure.outbox.OutboxDeliveryStore.Claim;
import com.medslot.infrastructure.timer.DurableTimer;
import com.rabbitmq.client.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import javax.sql.DataSource;

/**
 * Reliable hold expiry pipeline (D-M04-01B §4):
 * DurableTimer.scan -> OutboxDeliveryStore (eventType=HoldExpiryDue) -> RabbitMQ ->
 * TransactionalInbox + HoldExpiryService.releaseExpiredHoldInTx (single PG tx) -> ACK.
 *
 * <p>Early deliveries (NOT_DUE) roll back the inbox insert and NACK-requeue without marking consumed.
 * Confirmed or already-expired holds (NOOP) commit the inbox record and ACK without releasing resources.
 */
public final class HoldExpiryPipeline {
    public static final String EVENT_TYPE = "HoldExpiryDue";
    public static final String EXCHANGE = "ms.c1.booking.v1";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static final class EarlyDeliveryException extends RuntimeException {
        public EarlyDeliveryException(String msg) { super(msg); }
    }

    private final DataSource dataSource;
    private final DurableTimer durableTimer;
    private final OutboxDeliveryStore deliveryStore;
    private final HoldExpiryService expiryService;

    public HoldExpiryPipeline(DataSource dataSource, IdentityService identity) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.durableTimer = new DurableTimer(dataSource);
        this.deliveryStore = new OutboxDeliveryStore(dataSource, 5);
        this.expiryService = new HoldExpiryService(dataSource, identity);
    }

    public HoldExpiryService expiryService() { return expiryService; }
    public OutboxDeliveryStore deliveryStore() { return deliveryStore; }

    public static String declareTopology(Channel ch, String queuePrefix, UUID tenantId) throws Exception {
        ch.exchangeDeclare(EXCHANGE, BuiltinExchangeType.DIRECT, true);
        String routingKey = "hold-expiry.v1." + tenantId;
        String queueName = queuePrefix + ".hold-expiry.v1." + tenantId;
        ch.queueDeclare(queueName, true, false, false, null);
        ch.queueBind(queueName, EXCHANGE, routingKey);
        return queueName;
    }

    /** Fires due DurableTimer rows into outbox_event (FIRED != released). */
    public int scanTimers(int limit) {
        return durableTimer.scan(limit);
    }

    /** Claims ONLY (tenantId, HoldExpiryDue) outbox rows with lease fencing and publishes to RabbitMQ. */
    public int publishDueEvents(Channel ch, UUID tenantId, Duration lease) throws Exception {
        ch.confirmSelect();
        var returnedIds = Collections.synchronizedSet(new HashSet<String>());
        ReturnListener rl = (replyCode, replyText, exchange, routingKey, properties, body) -> {
            if (properties != null && properties.getMessageId() != null) {
                returnedIds.add(properties.getMessageId());
            }
        };
        ch.addReturnListener(rl);
        try {
            String routingKey = "hold-expiry.v1." + tenantId;
            List<Claim> claims = deliveryStore.claimForTenantAndEventType(tenantId.toString(), EVENT_TYPE, 64, lease);
            int published = 0;
            for (Claim claim : claims) {
                var props = new AMQP.BasicProperties.Builder()
                    .messageId(claim.eventId())
                    .contentType("application/json")
                    .deliveryMode(2)
                    .headers(Map.of(
                        "tenantId", tenantId.toString(),
                        "eventType", EVENT_TYPE,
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

    public TransactionalInbox.Result consumeOne(Channel ch, String queueName, UUID expectedTenantId, String consumerId) throws Exception {
        return consumeOne(ch, queueName, expectedTenantId, consumerId, p -> {}, () -> {});
    }

    /**
     * Atomically records Inbox + executes HoldExpiryService.releaseExpiredHoldInTx in the SAME PG transaction,
     * then ACKs RabbitMQ. If afterCommit throws (simulated ACK loss / crash), the DB commit is already durable
     * and redelivery is deduplicated as DUPLICATE with zero double-restore.
     */
    public TransactionalInbox.Result consumeOne(
        Channel ch, String queueName, UUID expectedTenantId, String consumerId,
        ExpiryFaultHook faultHook, Runnable afterCommit
    ) throws Exception {
        var inbox = new TransactionalInbox(dataSource, expectedTenantId.toString(), consumerId, EVENT_TYPE, 5, (txJdbc, body) -> {
            try {
                JsonNode root = MAPPER.readTree(body);
                UUID tenantId = UUID.fromString(root.path("tenantId").asText());
                if (!expectedTenantId.equals(tenantId)) {
                    throw new IllegalStateException("tenant mismatch in HoldExpiryDue envelope");
                }
                JsonNode payload = root.path("payload");
                UUID holdId = UUID.fromString(payload.path("holdId").asText());
                long expectedVersion = payload.path("version").asLong(-1);
                if (expectedVersion < 1) {
                    throw new IllegalStateException("invalid expectedVersion in HoldExpiryDue envelope");
                }
                ReleaseOutcome outcome = expiryService.releaseExpiredHoldInTx(
                    txJdbc, tenantId, holdId, expectedVersion, faultHook);
                if (outcome == ReleaseOutcome.NOT_DUE) {
                    // Roll back inbox insert and NACK-requeue: early arrival must NOT mark event consumed!
                    throw new EarlyDeliveryException("hold " + holdId + " not yet due at DB clock");
                }
            } catch (EarlyDeliveryException early) {
                throw early;
            } catch (RuntimeException rex) {
                throw rex;
            } catch (Exception ex) {
                throw new IllegalStateException("failed to process HoldExpiryDue envelope", ex);
            }
        });
        return inbox.consumeOne(ch, queueName, afterCommit == null ? () -> {} : afterCommit);
    }
}
