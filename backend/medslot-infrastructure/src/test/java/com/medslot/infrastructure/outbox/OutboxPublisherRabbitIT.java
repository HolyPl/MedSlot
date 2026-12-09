package com.medslot.infrastructure.outbox;

import com.medslot.infrastructure.database.DatabaseMigrations;
import com.rabbitmq.client.ConnectionFactory;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.postgresql.ds.PGSimpleDataSource;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="medslot.mq.it", matches="true")
class OutboxPublisherRabbitIT {
    PGSimpleDataSource ds;
    JdbcTemplate jdbc;
    String schema, exchange, queue;
    ConnectionFactory factory;
    OutboxDeliveryStore store;
    final Duration lease=Duration.ofSeconds(30);
    @BeforeEach void setup() throws Exception {
        ds=DatabaseMigrations.environmentDataSource();
        schema="it_"+UUID.randomUUID().toString().replace("-", "");
        DatabaseMigrations.configure(ds,schema).migrate();
        ds.setCurrentSchema(schema); jdbc=new JdbcTemplate(ds);
        store=new OutboxDeliveryStore(ds,3);
        factory=new ConnectionFactory();
        factory.setHost(required("MEDSLOT_MQ_HOST"));
        factory.setPort(Integer.parseInt(required("MEDSLOT_MQ_PORT")));
        factory.setUsername(required("MEDSLOT_MQ_USER"));
        factory.setPassword(required("MEDSLOT_MQ_PASSWORD"));
        exchange="it."+UUID.randomUUID(); queue=exchange+".q";
        try(var c=factory.newConnection();var ch=c.createChannel()) {
            ch.exchangeDeclare(exchange,"direct",true);
            ch.queueDeclare(queue,true,false,false,null);
            ch.queueBind(queue,exchange,"event");
        }
    }
    private static String required(String name) {
        var value=System.getenv(name);
        if(value==null||value.isBlank())throw new IllegalStateException("Missing "+name);
        return value;
    }
    @AfterEach void cleanup() throws Exception {
        try {
            if(factory!=null&&queue!=null)try(var c=factory.newConnection();var ch=c.createChannel()) {
                ch.queueDelete(queue);ch.exchangeDelete(exchange);
            }
        } finally {
            if(jdbc!=null)jdbc.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }
    void append(String id) {
        new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(s ->
            new TransactionalOutbox(ds).append("synthetic-t",id,
                "{\"eventId\":\""+id+"\",\"tenantId\":\"synthetic-t\"}"));
        makeDue();
    }
    // Docker Desktop's PG clock_timestamp() can step backwards (observed 0.9-1.8s);
    // advance due time explicitly instead of assuming a monotonic wall clock, same as lease expiry below.
    void makeDue() {
        jdbc.update("UPDATE outbox_event SET next_attempt_at=clock_timestamp()-interval '1 minute'");
    }
    OutboxPublisher publisher(String routingKey) {
        return new OutboxPublisher(store,new RabbitOutboxTransport(factory,exchange,routingKey,Duration.ofSeconds(2)),lease,Duration.ZERO);
    }
    String state(String id) {return jdbc.queryForObject("SELECT delivery_state FROM outbox_event WHERE event_id=?",String.class,id);}
    @Test void committedPendingIsPublishedOnlyAfterRealConfirm() throws Exception {
        append("e1");
        assertEquals("PENDING",state("e1"));
        // New publisher instance discovers durable pending fact without repeating business write.
        assertEquals(1,publisher("event").tick(1));
        assertEquals("PUBLISHED",state("e1"));
        try(var c=factory.newConnection();var ch=c.createChannel()) {
            var msg=ch.basicGet(queue,true);
            assertNotNull(msg);assertEquals("e1",msg.getProps().getMessageId());
            assertEquals(2,msg.getProps().getDeliveryMode());
            assertEquals("synthetic-t",msg.getProps().getHeaders().get("tenantId").toString());
        }
    }
    static final class Crash extends Error {}
    @Test void confirmThenCrashReplaysSameIdentityAndBody() throws Exception {
        append("e1");
        assertThrows(Crash.class,()->publisher("event").tick(1,()->{throw new Crash();}));
        assertEquals("IN_FLIGHT",state("e1"));
        jdbc.update("UPDATE outbox_event SET lease_until=clock_timestamp()-interval '1 second'");
        assertEquals(1,publisher("event").tick(1));
        try(var c=factory.newConnection();var ch=c.createChannel()) {
            var first=ch.basicGet(queue,true);var second=ch.basicGet(queue,true);
            assertNotNull(first);assertNotNull(second);
            assertEquals(first.getProps().getMessageId(),second.getProps().getMessageId());
            assertArrayEquals(first.getBody(),second.getBody());
            assertNull(ch.basicGet(queue,true));
        }
        assertEquals(2,jdbc.queryForObject("SELECT attempt_count FROM outbox_event",Integer.class));
    }
    @Test void returnDespiteConfirmIsRetainedAndRetriesAreBounded() {
        append("e1");
        for(int i=0;i<3;i++) {
            makeDue();
            assertEquals(0,publisher("unbound").tick(1));
        }
        assertEquals("FAILED",state("e1"));
        assertEquals(0,publisher("event").tick(1));
        assertNull(jdbc.queryForObject("SELECT published_at FROM outbox_event",java.sql.Timestamp.class));
        assertEquals(3,jdbc.queryForObject("SELECT attempt_count FROM outbox_event",Integer.class));
    }
    @Test void brokerConnectionFailureRetainsFact() {
        append("e1");
        var unreachable=new ConnectionFactory();unreachable.setHost("127.0.0.1");unreachable.setPort(0);
        var p=new OutboxPublisher(store,new RabbitOutboxTransport(unreachable,exchange,"event",Duration.ofMillis(500)),lease,Duration.ofSeconds(20));
        assertEquals(0,p.tick(1));assertEquals("PENDING",state("e1"));
        assertEquals(0,p.tick(1)); // Not due yet: no hot retry loop.
        assertEquals(1,jdbc.queryForObject("SELECT attempt_count FROM outbox_event",Integer.class));
    }
    @Test void realBrokerConfirmLostOnWireCausesSafeDuplicateRetry() throws Exception {
        append("e1");
        try(var proxy=new LostConfirmProxy(factory.getHost(),factory.getPort())) {
            var viaProxy=new ConnectionFactory();viaProxy.setHost("127.0.0.1");viaProxy.setPort(proxy.port());
            viaProxy.setUsername(required("MEDSLOT_MQ_USER"));viaProxy.setPassword(required("MEDSLOT_MQ_PASSWORD"));
            var p=new OutboxPublisher(store,new RabbitOutboxTransport(viaProxy,exchange,"event",Duration.ofSeconds(1)),lease,Duration.ZERO);
            assertEquals(0,p.tick(1));
            assertTrue(proxy.ackDropped.await(2,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("PENDING",state("e1"));
        }
        makeDue();
        assertEquals(1,publisher("event").tick(1));
        try(var c=factory.newConnection();var ch=c.createChannel()) {
            var first=ch.basicGet(queue,true);var second=ch.basicGet(queue,true);
            assertNotNull(first);assertNotNull(second);
            assertEquals("e1",first.getProps().getMessageId());
            assertEquals(first.getProps().getMessageId(),second.getProps().getMessageId());
            assertArrayEquals(first.getBody(),second.getBody());
        }
    }
    @Test void expiredOwnerCannotMarkOrReleaseNewClaim() {
        append("e1");var old=store.claim(1,lease).getFirst();
        assertTrue(store.claim(1,lease).isEmpty());
        jdbc.update("UPDATE outbox_event SET lease_until=clock_timestamp()-interval '1 second'");
        var fresh=store.claim(1,lease).getFirst();
        assertTrue(fresh.token()>old.token());
        assertFalse(store.published(old));assertFalse(store.failed(old,Duration.ZERO));
        assertTrue(store.published(fresh));
    }
    @Test void exhaustedCrashLeaseBecomesDurableFailure() {
        append("e1");
        for(int i=0;i<3;i++) {
            assertEquals(1,store.claim(1,lease).size());
            jdbc.update("UPDATE outbox_event SET lease_until=clock_timestamp()-interval '1 second'");
        }
        assertTrue(store.claim(1,lease).isEmpty());assertEquals("FAILED",state("e1"));
    }
    @Test void concurrentPublishersClaimDisjointFacts() throws Exception {
        append("e1");append("e2");
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->store.claim(1,lease));var b=pool.submit(()->store.claim(1,lease));
            var left=a.get().getFirst();var right=b.get().getFirst();
            assertNotEquals(left.eventId(),right.eventId());
        }
    }
    @Test void noDatabaseLockSpansBrokerIO() {
        append("e1");
        var realTransport=new RabbitOutboxTransport(factory,exchange,"event",Duration.ofSeconds(2));
        var p=new OutboxPublisher(store,event->{
            try(var c=ds.getConnection()) {
                c.setAutoCommit(false);
                try(var st=c.createStatement();var r=st.executeQuery("SELECT event_id FROM outbox_event FOR UPDATE NOWAIT")) {
                    assertTrue(r.next());
                }
                c.rollback();
            }
            realTransport.publishConfirmed(event);
        },lease,Duration.ZERO);
        assertEquals(1,p.tick(1));
    }
    @Test void callerTransactionCannotWrapNetworkTick() {
        append("e1");
        assertThrows(IllegalStateException.class,()->new TransactionTemplate(new DataSourceTransactionManager(ds))
            .executeWithoutResult(s->publisher("event").tick(1)));
        assertEquals("PENDING",state("e1"));
    }
}
