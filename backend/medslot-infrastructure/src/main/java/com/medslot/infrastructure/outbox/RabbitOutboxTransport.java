package com.medslot.infrastructure.outbox;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.ConnectionFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/** One channel/one outstanding message: return is delivered before its confirm on this channel. */
public final class RabbitOutboxTransport implements OutboxPublisher.Transport {
    private final ConnectionFactory factory;
    private final String exchange, routingKey;
    private final long timeoutMillis;
    public RabbitOutboxTransport(ConnectionFactory factory, String exchange, String routingKey, Duration timeout) {
        if (timeout.isNegative() || timeout.toMillis() <= 0 || timeout.toMillis()>60000)
            throw new IllegalArgumentException("Invalid confirm timeout");
        this.factory=factory; this.exchange=exchange; this.routingKey=routingKey; this.timeoutMillis=timeout.toMillis();
        // Recovery belongs to durable Outbox, not transparent client republishing.
        factory.setAutomaticRecoveryEnabled(false);
        factory.setConnectionTimeout((int)timeoutMillis);
        factory.setHandshakeTimeout((int)timeoutMillis);
        factory.setChannelRpcTimeout((int)timeoutMillis);
    }
    @Override public void publishConfirmed(OutboxDeliveryStore.Claim event) throws Exception {
        var observation=event.observation();
        try(var trace=observation==null?null:event.traceId()==null?observation.root(java.util.UUID.fromString(event.tenantId()),null):observation.resume(java.util.UUID.fromString(event.tenantId()),event.traceId(),event.correlationId(),event.parentId())) {
        try (var connection=factory.newConnection(); var channel=connection.createChannel()) {
            var returned=new AtomicBoolean();
            channel.addReturnListener(message -> returned.set(true));
            channel.confirmSelect();
            var properties=new AMQP.BasicProperties.Builder().deliveryMode(2)
                .contentType("application/json").messageId(event.eventId())
                 .headers(traceHeaders(event)).build();
            channel.basicPublish(exchange,routingKey,true,properties,event.envelope().getBytes(StandardCharsets.UTF_8));
            channel.waitForConfirmsOrDie(timeoutMillis);
            if (returned.get()) throw new IllegalStateException("Unroutable outbox message");
            if(observation!=null)observation.mqConnected(true);

        }
        } catch(Exception failed){if(observation!=null)observation.mqConnected(false);throw failed;}
    }
    private static java.util.Map<String,Object> traceHeaders(OutboxDeliveryStore.Claim event){
        var h=new java.util.HashMap<String,Object>();h.put("tenantId",event.tenantId());
        var c=com.medslot.infrastructure.observation.Observation.current();
        h.putAll(event.traceHeaders());return h;
    }

}
