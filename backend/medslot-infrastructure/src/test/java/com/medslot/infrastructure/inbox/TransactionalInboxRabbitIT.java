package com.medslot.infrastructure.inbox;

import com.medslot.infrastructure.database.DatabaseMigrations;
import com.rabbitmq.client.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="medslot.mq.it",matches="true")
class TransactionalInboxRabbitIT {
    org.postgresql.ds.PGSimpleDataSource ds;
    JdbcTemplate jdbc;String schema,queue;Connection connection;
    @BeforeEach void setup() throws Exception {
        ds=DatabaseMigrations.environmentDataSource();schema="it_"+UUID.randomUUID().toString().replace("-", "");
        DatabaseMigrations.configure(ds,schema).migrate();ds.setCurrentSchema(schema);jdbc=new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE effect_fixture(id bigint GENERATED ALWAYS AS IDENTITY, tenant_id text, consumer_id text)");
        var factory=new ConnectionFactory();factory.setHost(required("MEDSLOT_MQ_HOST"));
        factory.setPort(Integer.parseInt(required("MEDSLOT_MQ_PORT")));factory.setUsername(required("MEDSLOT_MQ_USER"));
        factory.setPassword(required("MEDSLOT_MQ_PASSWORD"));factory.setAutomaticRecoveryEnabled(false);
        factory.setConnectionTimeout(3000);factory.setHandshakeTimeout(3000);
        connection=factory.newConnection();queue="it.inbox."+UUID.randomUUID();
        try(var ch=connection.createChannel()){ch.queueDeclare(queue,true,false,false,null);}
    }
    static String required(String key){var v=System.getenv(key);if(v==null||v.isBlank())throw new IllegalStateException("Missing "+key);return v;}
    @AfterEach void cleanup() throws Exception {
        try {if(connection!=null){try(var ch=connection.createChannel()){ch.queueDelete(queue);}finally{connection.close();}}}
        finally {if(jdbc!=null)jdbc.execute("DROP SCHEMA "+schema+" CASCADE");}
    }
    String json(String tenant,String id,int version){return "{\"schemaVersion\":1,\"eventType\":\"SyntheticEffectRecorded\",\"tenantId\":\""+tenant+"\",\"eventId\":\""+id+"\",\"aggregateVersion\":"+version+",\"payload\":{}}";}
    void send(String tenant,String id,String body) throws Exception {
        try(var ch=connection.createChannel()) {
            ch.confirmSelect();ch.basicPublish("",queue,true,new AMQP.BasicProperties.Builder().messageId(id)
                .contentType("application/json").deliveryMode(2).headers(java.util.Map.of("tenantId",tenant)).build(),body.getBytes(StandardCharsets.UTF_8));
            ch.waitForConfirmsOrDie(3000);
        }
    }
    TransactionalInbox inbox(String tenant,String consumer){return inbox(tenant,consumer,(j,e)->j.update("INSERT INTO effect_fixture(tenant_id,consumer_id) VALUES (?,?)",tenant,consumer));}
    TransactionalInbox inbox(String tenant,String consumer,TransactionalInbox.Effect effect){return new TransactionalInbox(ds,tenant,consumer,"SyntheticEffectRecorded",3,effect);}
    int count(String table){return jdbc.queryForObject("SELECT count(*) FROM "+table,Integer.class);}
    TransactionalInbox.Result consume(TransactionalInbox handler) throws Exception {try(var ch=connection.createChannel()){return handler.consumeOne(ch,queue);}}
    @Test void committedEffectAndInboxThenAckDuplicateOnlyOnce() throws Exception {
        send("t1","e1",json("t1","e1",1));send("t1","e1",json("t1","e1",1));
        var handler=inbox("t1","c1");assertEquals(TransactionalInbox.Result.APPLIED,consume(handler));
        assertEquals(TransactionalInbox.Result.DUPLICATE,consume(handler));
        assertEquals(1,count("effect_fixture"));assertEquals(1,count("inbox_event"));
        assertEquals(TransactionalInbox.Result.EMPTY,consume(handler));
    }
    @Test void realOutboxPublisherFeedsInboxWithoutPretendingBusinessIsImplemented() throws Exception {
        new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(s->
            new com.medslot.infrastructure.outbox.TransactionalOutbox(ds).append("t1","e1",json("t1","e1",1)));
        jdbc.update("UPDATE outbox_event SET next_attempt_at=clock_timestamp()-interval '1 minute'");
        var factory=new ConnectionFactory();factory.setHost(required("MEDSLOT_MQ_HOST"));
        factory.setPort(Integer.parseInt(required("MEDSLOT_MQ_PORT")));factory.setUsername(required("MEDSLOT_MQ_USER"));factory.setPassword(required("MEDSLOT_MQ_PASSWORD"));
        var store=new com.medslot.infrastructure.outbox.OutboxDeliveryStore(ds,3);
        var transport=new com.medslot.infrastructure.outbox.RabbitOutboxTransport(factory,"",queue,java.time.Duration.ofSeconds(3));
        assertEquals(1,new com.medslot.infrastructure.outbox.OutboxPublisher(store,transport,java.time.Duration.ofSeconds(30),java.time.Duration.ofSeconds(1)).tick(1));
        assertEquals(TransactionalInbox.Result.APPLIED,consume(inbox("t1","c1")));
        assertEquals("PUBLISHED",jdbc.queryForObject("SELECT delivery_state FROM outbox_event",String.class));
        assertEquals(1,count("inbox_event"));assertEquals(1,count("effect_fixture"));
    }
    @Test void invalidUtf8OversizeAndMissingMessageIdentityAreRejected() throws Exception {
        try(var ch=connection.createChannel()) {
            ch.confirmSelect();
            var props=new AMQP.BasicProperties.Builder().messageId("e1").contentType("application/json")
                .headers(java.util.Map.of("tenantId","t1")).build();
            for(byte[] bytes:new byte[][]{new byte[]{(byte)0xc3,(byte)0x28},new byte[65537]}) {
                ch.basicPublish("",queue,true,props,bytes);ch.waitForConfirmsOrDie(3000);
                assertEquals(TransactionalInbox.Result.REJECTED,consume(inbox("t1","c1")));
            }
            ch.basicPublish("",queue,true,new AMQP.BasicProperties.Builder().build(),"{}".getBytes(StandardCharsets.UTF_8));ch.waitForConfirmsOrDie(3000);
            assertEquals(TransactionalInbox.Result.REJECTED,consume(inbox("t1","c1")));
        }
        assertEquals(0,count("effect_fixture"));assertEquals(3,count("inbox_delivery_failure"));
    }
    @Test void handlerFailureRollsBackBothThenRedeliveryCanSucceed() throws Exception {
        send("t1","e1",json("t1","e1",1));
        var failing=inbox("t1","c1",(j,e)->{j.update("INSERT INTO effect_fixture VALUES (DEFAULT,'t1','c1')");throw new IllegalStateException("synthetic failure");});
        assertEquals(TransactionalInbox.Result.RETRY,consume(failing));
        assertEquals(0,count("effect_fixture"));assertEquals(0,count("inbox_event"));assertEquals(1,count("inbox_delivery_failure"));
        assertEquals(TransactionalInbox.Result.APPLIED,consume(inbox("t1","c1")));assertEquals(1,count("effect_fixture"));
    }
    static final class Crash extends Error {}
    @Test void commitThenCrashBeforeAckRedeliversWithoutRepeatingEffect() throws Exception {
        send("t1","e1",json("t1","e1",1));
        try(var ch=connection.createChannel()) {
            assertThrows(Crash.class,()->inbox("t1","c1").consumeOne(ch,queue,()->{throw new Crash();}));
            assertEquals(1,count("effect_fixture"));assertEquals(1,count("inbox_event"));
        }
        try(var ch=connection.createChannel()) {
            var redelivery=ch.basicGet(queue,false);assertNotNull(redelivery);assertTrue(redelivery.getEnvelope().isRedeliver());
            ch.basicNack(redelivery.getEnvelope().getDeliveryTag(),false,true);
        }
        assertEquals(TransactionalInbox.Result.DUPLICATE,consume(inbox("t1","c1")));
        assertEquals(1,count("effect_fixture"));
    }
    @Test void sameIdentityDifferentContentIsDurablyRejected() throws Exception {
        send("t1","e1",json("t1","e1",1));assertEquals(TransactionalInbox.Result.APPLIED,consume(inbox("t1","c1")));
        send("t1","e1",json("t1","e1",2));assertEquals(TransactionalInbox.Result.REJECTED,consume(inbox("t1","c1")));
        assertEquals(1,count("effect_fixture"));assertEquals(1,count("inbox_event"));
        assertEquals("EVENT_CONTENT_CONFLICT",jdbc.queryForObject("SELECT reason FROM inbox_delivery_failure",String.class));
    }
    @Test void semanticJsonEqualityIgnoresFormattingAndObjectOrder() throws Exception {
        send("t1","e1",json("t1","e1",1));consume(inbox("t1","c1"));
        send("t1","e1","{ \"payload\":{},\"aggregateVersion\":1,\"eventId\":\"e1\",\"tenantId\":\"t1\",\"eventType\":\"SyntheticEffectRecorded\",\"schemaVersion\":1 }");
        assertEquals(TransactionalInbox.Result.DUPLICATE,consume(inbox("t1","c1")));assertEquals(1,count("effect_fixture"));
    }
    @Test void tenantAndConsumerScopesAreIndependent() throws Exception {
        for(var pair:new String[][]{{"t1","c1"},{"t1","c2"},{"t2","c1"}}) {
            send(pair[0],"e1",json(pair[0],"e1",1));assertEquals(TransactionalInbox.Result.APPLIED,consume(inbox(pair[0],pair[1])));
        }
        assertEquals(3,count("inbox_event"));assertEquals(3,count("effect_fixture"));
    }
    @Test void malformedUnknownTypeAndTenantMismatchNeverReachEffect() throws Exception {
        for(String body:new String[]{"not-json", "{}",json("t2","e1",1),json("t1","e1",1).replace("SyntheticEffectRecorded","UnknownEvent"),
                json("t1","e1",1).replace("\"payload\":{}","\"payload\":{},\"payload\":{}")}) {
            send("t1","e1",body);assertEquals(TransactionalInbox.Result.REJECTED,consume(inbox("t1","c1")));
        }
        send("t2","e1",json("t1","e1",1));assertEquals(TransactionalInbox.Result.REJECTED,consume(inbox("t1","c1")));
        assertEquals(0,count("inbox_event"));assertEquals(0,count("effect_fixture"));assertEquals(6,count("inbox_delivery_failure"));
    }
    @Test void eventTypeMustBeJsonStringNotOnlyMatchingText() throws Exception {
        send("t1","e1",json("t1","e1",1).replace("\"SyntheticEffectRecorded\"","123"));
        var handler=new TransactionalInbox(ds,"t1","c1","123",3,(j,e)->j.update("INSERT INTO effect_fixture VALUES(DEFAULT,'t1','c1')"));
        assertEquals(TransactionalInbox.Result.REJECTED,consume(handler));
        assertEquals(0,count("effect_fixture"));
    }
    @Test void repeatedTransientFailureStopsRequeueAtBudget() throws Exception {
        send("t1","e1",json("t1","e1",1));
        var failing=inbox("t1","c1",(j,e)->{throw new IllegalStateException("synthetic handler failure");});
        assertEquals(TransactionalInbox.Result.RETRY,consume(failing));assertEquals(TransactionalInbox.Result.RETRY,consume(failing));
        assertEquals(TransactionalInbox.Result.REJECTED,consume(failing));assertEquals(TransactionalInbox.Result.EMPTY,consume(failing));
        assertEquals(0,count("inbox_event"));assertEquals(3,jdbc.queryForObject("SELECT failure_count FROM inbox_delivery_failure",Integer.class));
    }
    @Test void concurrentDuplicatesExecuteOneProtectedEffect() throws Exception {
        send("t1","e1",json("t1","e1",1));send("t1","e1",json("t1","e1",1));
        try(var pool=Executors.newFixedThreadPool(2)) {
            var start=new CountDownLatch(1);
            var a=pool.submit(()->{start.await();return consume(inbox("t1","c1"));});
            var b=pool.submit(()->{start.await();return consume(inbox("t1","c1"));});start.countDown();
            var results=java.util.List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS));
            assertTrue(results.contains(TransactionalInbox.Result.APPLIED));assertTrue(results.contains(TransactionalInbox.Result.DUPLICATE));
        }
        assertEquals(1,count("effect_fixture"));assertEquals(1,count("inbox_event"));
    }
    @Test void outOfOrderDistinctEventsAreNotDiscardedByAggregateVersion() throws Exception {
        send("t1","newer",json("t1","newer",9));send("t1","older",json("t1","older",2));
        assertEquals(TransactionalInbox.Result.APPLIED,consume(inbox("t1","c1")));assertEquals(TransactionalInbox.Result.APPLIED,consume(inbox("t1","c1")));
        assertEquals(2,count("effect_fixture"));
    }
    @Test void cannotAckInsideCallersUncommittedTransaction() throws Exception {
        send("t1","e1",json("t1","e1",1));
        try(var ch=connection.createChannel()) {
            assertThrows(IllegalStateException.class,()->new TransactionTemplate(new DataSourceTransactionManager(ds))
                .executeWithoutResult(s->{try{inbox("t1","c1").consumeOne(ch,queue);}catch(RuntimeException e){throw e;}catch(Exception e){throw new IllegalStateException(e);}}));
        }
        assertEquals(TransactionalInbox.Result.APPLIED,consume(inbox("t1","c1")));
    }
    @Test void failureLedgerWriteFailureLeavesDeliveryUnackedForRecovery() throws Exception {
        send("t1","e1","not-json");jdbc.execute("ALTER TABLE inbox_delivery_failure RENAME TO hidden_failure");
        try(var ch=connection.createChannel()){assertThrows(RuntimeException.class,()->inbox("t1","c1").consumeOne(ch,queue));}
        finally{jdbc.execute("ALTER TABLE hidden_failure RENAME TO inbox_delivery_failure");}
        assertEquals(TransactionalInbox.Result.REJECTED,consume(inbox("t1","c1")));assertEquals(1,count("inbox_delivery_failure"));
        assertEquals(0,count("effect_fixture"));
    }
}
