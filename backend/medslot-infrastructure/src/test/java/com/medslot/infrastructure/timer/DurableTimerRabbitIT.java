package com.medslot.infrastructure.timer;

import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.inbox.TransactionalInbox;
import com.medslot.infrastructure.outbox.*;
import com.rabbitmq.client.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="medslot.mq.it",matches="true")
class DurableTimerRabbitIT {
    @Test void dueTimerPublishesStableEventAndDuplicateDeliveryAppliesOneSyntheticEffect() throws Exception {
        var ds=DatabaseMigrations.environmentDataSource();
        String schema="it_"+UUID.randomUUID().toString().replace("-", "");
        var admin=new JdbcTemplate(ds);
        String queue="it.timer."+UUID.randomUUID();Connection connection=null;
        try {
            DatabaseMigrations.configure(ds,schema).migrate();ds.setCurrentSchema(schema);var jdbc=new JdbcTemplate(ds);
            jdbc.execute("CREATE TABLE timer_effect_fixture(id integer)");
            var factory=new ConnectionFactory();factory.setHost(required("MEDSLOT_MQ_HOST"));
            factory.setPort(Integer.parseInt(required("MEDSLOT_MQ_PORT")));factory.setUsername(required("MEDSLOT_MQ_USER"));factory.setPassword(required("MEDSLOT_MQ_PASSWORD"));
            factory.setConnectionTimeout(3000);factory.setHandshakeTimeout(3000);factory.setAutomaticRecoveryEnabled(false);
            connection=factory.newConnection();
            try(var ch=connection.createChannel()){ch.queueDeclare(queue,true,false,false,null);}
            String json="{\"schemaVersion\":1,\"tenantId\":\"t1\",\"eventId\":\"timer-event\",\"eventType\":\"SyntheticTimerDue\",\"payload\":{\"targetRef\":\"synthetic\"}}";
            var timer=new DurableTimer(ds);
            new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(s->timer.create("t1","one-shot",Instant.parse("2000-01-01T00:00:00Z"),"timer-event",json));
            assertEquals(1,timer.scan(10));assertEquals(0,new DurableTimer(ds).scan(10));
            jdbc.update("UPDATE outbox_event SET next_attempt_at=clock_timestamp()-interval '1 minute'");
            var publisher=new OutboxPublisher(new OutboxDeliveryStore(ds,3),new RabbitOutboxTransport(factory,"",queue,Duration.ofSeconds(3)),Duration.ofSeconds(30),Duration.ofSeconds(1));
            assertEquals(1,publisher.tick(10));
            // Explicit broker duplicate of the same persisted fact, not a second timer firing.
            String persisted=jdbc.queryForObject("SELECT envelope::text FROM outbox_event",String.class);
            try(var ch=connection.createChannel()) {
                ch.confirmSelect();ch.basicPublish("",queue,true,new AMQP.BasicProperties.Builder().messageId("timer-event").contentType("application/json")
                    .deliveryMode(2).headers(java.util.Map.of("tenantId","t1")).build(),persisted.getBytes(StandardCharsets.UTF_8));
                ch.waitForConfirmsOrDie(3000);
            }
            var inbox=new TransactionalInbox(ds,"t1","synthetic-timer-handler","SyntheticTimerDue",3,(j,e)->j.update("INSERT INTO timer_effect_fixture VALUES(1)"));
            try(var ch=connection.createChannel()) {
                assertEquals(TransactionalInbox.Result.APPLIED,inbox.consumeOne(ch,queue));
                assertEquals(TransactionalInbox.Result.DUPLICATE,inbox.consumeOne(ch,queue));
            }
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM outbox_event",Integer.class));
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM inbox_event",Integer.class));
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM timer_effect_fixture",Integer.class));
            assertEquals("FIRED",jdbc.queryForObject("SELECT state FROM durable_timer",String.class));
        } finally {
            try {if(connection!=null){try(var ch=connection.createChannel()){ch.queueDelete(queue);}finally{connection.close();}}}
            finally{admin.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
        }
    }
    private static String required(String key){var value=System.getenv(key);if(value==null||value.isBlank())throw new IllegalStateException("Missing "+key);return value;}
}
