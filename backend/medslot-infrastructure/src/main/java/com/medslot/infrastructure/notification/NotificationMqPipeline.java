package com.medslot.infrastructure.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.outbox.OutboxDeliveryStore;
import com.medslot.infrastructure.outbox.RabbitOutboxTransport;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ConnectionFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.BiConsumer;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Multi-tenant V10 inbox: the persisted outbox, not the received payload, establishes identity. */
public final class NotificationMqPipeline {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final com.medslot.infrastructure.observation.Observation observation;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OutboxDeliveryStore delivery;
    private final RabbitOutboxTransport transport;
    private final String exchange,queue;
    public NotificationMqPipeline(DataSource ds,ConnectionFactory factory,String queue) {
        this.observation=com.medslot.infrastructure.observation.Observation.forDataSource(ds);this.jdbc=new JdbcTemplate(ds);this.tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        this.delivery=new OutboxDeliveryStore(ds,3);this.queue=queue;this.exchange=queue+".exchange";
        this.transport=new RabbitOutboxTransport(factory,exchange,"notice",Duration.ofSeconds(3));
    }
    public String queue(){return queue;}
    public void declare(Channel ch) throws Exception {
        ch.exchangeDeclare(exchange,"direct",true);ch.queueDeclare(queue,true,false,false,null);
        ch.queueBind(queue,exchange,"notice");ch.basicQos(8);
    }
    public int publish(int limit) throws Exception {
        int count=0,attempted=0;
        for(String kind:new TreeSet<>(PatientNotificationService.EVENTS)) {
            if(attempted>=limit) break;
            for(var event:delivery.claimForEventType(kind,limit-attempted,Duration.ofSeconds(15))) {
                attempted++;
                try {transport.publishConfirmed(event);delivery.published(event);count++;}
                catch(Exception ex){delivery.failed(event,Duration.ofSeconds(2));}
            }
        }
        return count;
    }
    public int consume(Channel ch,BiConsumer<UUID,String> wake,boolean dropAck) throws Exception {
        int count=0;
        for(int i=0;i<8;i++) {
            var response=ch.basicGet(queue,false);if(response==null) break;
            JsonNode incoming;
            try {incoming=JSON.readTree(response.getBody());}
            catch(Exception invalid){ch.basicReject(response.getEnvelope().getDeliveryTag(),false);continue;}
            String eventId=incoming.path("eventId").asText();
            // No UUID conversion, payload lookup or recipient choice is based on untrusted input.
            var original=jdbc.queryForList("""
                SELECT o.tenant_id,o.envelope::text FROM outbox_event o JOIN notification_job j
                  ON j.event_id=o.event_id AND j.tenant_id::text=o.tenant_id WHERE o.event_id=?
                """,eventId);
            if(original.size()!=1 || !JSON.readTree(original.getFirst().get("envelope").toString()).equals(incoming)) {
                ch.basicReject(response.getEnvelope().getDeliveryTag(),false);continue;
            }
            UUID tenant=UUID.fromString(original.getFirst().get("tenant_id").toString());
            String body=original.getFirst().get("envelope").toString();
            try(var trace=observation==null?null:observation.event(tenant,eventId,response.getProps().getHeaders())){
            tx.executeWithoutResult(st->{
                if(jdbc.queryForList("SELECT event_id FROM notification_job WHERE tenant_id=? AND event_id=?",tenant,eventId).isEmpty())
                    throw new IllegalStateException("persisted notification registration missing");
                int inserted=jdbc.update("""
                    INSERT INTO inbox_event(tenant_id,consumer_id,event_id,envelope) VALUES (?,'patient-notice-v1',?,?::jsonb)
                    ON CONFLICT (tenant_id,consumer_id,event_id) DO NOTHING
                    """,tenant.toString(),eventId,body);
                com.medslot.infrastructure.observation.Observation.committed(com.medslot.infrastructure.observation.Observation.Operation.INBOX,inserted==1?com.medslot.infrastructure.observation.Observation.Outcome.COMMITTED:com.medslot.infrastructure.observation.Observation.Outcome.DEDUPLICATED);
            });
            // Repeated wake is safe: claim never resets retries, attempts, fencing, or terminal rows.
            wake.accept(tenant,eventId);
            count++;
            if(dropAck) {ch.basicNack(response.getEnvelope().getDeliveryTag(),false,true);break;}
            ch.basicAck(response.getEnvelope().getDeliveryTag(),false);
            }
        }
        return count;
    }
}
