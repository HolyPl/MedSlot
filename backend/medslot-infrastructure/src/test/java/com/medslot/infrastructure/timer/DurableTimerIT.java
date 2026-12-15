package com.medslot.infrastructure.timer;

import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class DurableTimerIT {
    PGSimpleDataSource ds; JdbcTemplate jdbc; String schema; TransactionTemplate tx; DurableTimer timer;
    final Instant past=Instant.parse("2000-01-01T00:00:00Z"),future=Instant.parse("2100-01-01T00:00:00Z");
    @BeforeEach void setup() {
        ds=DatabaseMigrations.environmentDataSource();schema="it_"+UUID.randomUUID().toString().replace("-", "");
        DatabaseMigrations.configure(ds,schema).migrate();ds.setCurrentSchema(schema);jdbc=new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE timer_business_fixture(id text PRIMARY KEY)");
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));timer=new DurableTimer(ds);
    }
    @AfterEach void cleanup(){if(jdbc!=null)jdbc.execute("DROP SCHEMA "+schema+" CASCADE");}
    String envelope(String tenant,String event){return "{\"schemaVersion\":1,\"tenantId\":\""+tenant+"\",\"eventId\":\""+event+"\",\"eventType\":\"SyntheticTimerDue\",\"payload\":{\"targetRef\":\"synthetic-target\"}}";}
    DurableTimer.State create(String tenant,String key,String event,Instant due){return tx.execute(s->timer.create(tenant,key,due,event,envelope(tenant,event)));}
    int count(String table){return jdbc.queryForObject("SELECT count(*) FROM "+table,Integer.class);}
    String state(String key){return jdbc.queryForObject("SELECT state FROM durable_timer WHERE timer_key=?",String.class,key);}
    @Test void createCommitsAndRollsBackWithBusiness() {
        tx.executeWithoutResult(s->{jdbc.update("INSERT INTO timer_business_fixture VALUES ('ok')");timer.create("t1","k1",past,"e1",envelope("t1","e1"));});
        assertEquals(1,count("timer_business_fixture"));assertEquals(1,count("durable_timer"));
        assertThrows(IllegalStateException.class,()->tx.executeWithoutResult(s->{
            jdbc.update("INSERT INTO timer_business_fixture VALUES ('rollback')");timer.create("t1","k2",past,"e2",envelope("t1","e2"));throw new IllegalStateException("synthetic business failure");}));
        assertEquals(1,count("timer_business_fixture"));assertEquals(1,count("durable_timer"));
        assertThrows(IllegalStateException.class,()->timer.create("t1","outside",past,"e3",envelope("t1","e3")));
    }
    @Test void dueAndNotDueRemainDiscoverableAfterNewScannerInstance() {
        create("t1","due","e1",past);create("t1","future","e2",future);
        assertEquals(1,new DurableTimer(ds).scan(10));assertEquals("FIRED",state("due"));assertEquals("WAITING",state("future"));
        assertEquals(0,new DurableTimer(ds).scan(10));assertEquals(1,count("outbox_event"));
        assertEquals("e1",jdbc.queryForObject("SELECT event_id FROM outbox_event",String.class));
    }
    @Test void idempotentKeyReturnsCurrentStateButChangedRequestIsRejected() {
        assertEquals(DurableTimer.State.WAITING,create("t1","k1","e1",past));
        assertEquals(DurableTimer.State.WAITING,create("t1","k1","e1",past));
        assertThrows(RuntimeException.class,()->create("t1","k1","e1",future));
        assertThrows(RuntimeException.class,()->create("t1","k1","e2",past));
        assertThrows(RuntimeException.class,()->tx.executeWithoutResult(s->timer.create("t1","k1",past,"e1",envelope("t1","e1").replace("synthetic-target","different-target"))));
        timer.scan(1);assertEquals(DurableTimer.State.FIRED,create("t1","k1","e1",past));
        assertEquals(1,count("outbox_event"));assertEquals(1,count("durable_timer"));
    }
    @Test void caughtInvalidTimerFailureCannotCommitPartialBusiness() {
        assertThrows(RuntimeException.class,()->tx.executeWithoutResult(s->{
            jdbc.update("INSERT INTO timer_business_fixture VALUES ('bad')");
            try{timer.create("t1","k1",past,"e1",envelope("t2","e1"));}catch(RuntimeException expected){};
        }));
        assertEquals(0,count("durable_timer"));assertEquals(0,count("timer_business_fixture"));
    }
    @Test void outboxFailureRollsBackEverySelectedTimerAndEarlierOutboxInsert() {
        create("t1","first","e1",past.minusSeconds(1));create("t1","conflict","e2",past);
        tx.executeWithoutResult(s->new TransactionalOutbox(ds).append("t1","e2",envelope("t1","e2")));
        assertThrows(RuntimeException.class,()->timer.scan(10));
        assertEquals("WAITING",state("first"));assertEquals("WAITING",state("conflict"));assertEquals(1,count("outbox_event"));
        jdbc.update("DELETE FROM outbox_event WHERE event_id='e2'"); // test-owned injected conflicting fixture only
        assertEquals(2,timer.scan(10));assertEquals(2,count("outbox_event"));
    }
    @Test void cancellationCannotUndoAlreadyFiredEventOrReviveCancelledTimer() {
        create("t1","k1","e1",past);create("t1","k2","e2",past);
        assertEquals(DurableTimer.State.CANCELLED,tx.execute(s->timer.cancel("t1","k1").orElseThrow()));
        assertEquals(DurableTimer.State.CANCELLED,create("t1","k1","e1",past));
        assertTrue(tx.execute(s->timer.cancel("t2","k1")).isEmpty());
        assertEquals(1,timer.scan(10));assertEquals(DurableTimer.State.FIRED,tx.execute(s->timer.cancel("t1","k2").orElseThrow()));
        assertEquals(1,count("outbox_event"));assertEquals("CANCELLED",state("k1"));
    }
    @Test void concurrentScansCreateOneOutboxFact() throws Exception {
        create("t1","k1","e1",past);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var start=new CountDownLatch(1);
            var a=pool.submit(()->{start.await();return new DurableTimer(ds).scan(1);});
            var b=pool.submit(()->{start.await();return new DurableTimer(ds).scan(1);});start.countDown();
            assertEquals(1,a.get(10,TimeUnit.SECONDS)+b.get(10,TimeUnit.SECONDS));
        }
        assertEquals(1,count("outbox_event"));assertEquals("FIRED",state("k1"));
    }
    @Test void cancelAndScanRaceHasOnlyLegalOutcomes() throws Exception {
        try(var pool=Executors.newFixedThreadPool(2)) {
            for(int i=0;i<12;i++) {
                String key="k"+i;create("t1",key,"e"+i,past);
                var start=new CountDownLatch(1);
                var a=pool.submit(()->{start.await();return timer.scan(1);});
                var b=pool.submit(()->{start.await();return tx.execute(s->timer.cancel("t1",key).orElseThrow());});start.countDown();
                int fired=a.get(10,TimeUnit.SECONDS);var cancelled=b.get(10,TimeUnit.SECONDS);
                assertEquals(cancelled==DurableTimer.State.FIRED?1:0,fired);
                assertEquals(fired,jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE event_id=?",Integer.class,"e"+i));
            }
        }
    }
    @Test void concurrentIdempotentCreatorsBindOneStableTimer() throws Exception {
        try(var pool=Executors.newFixedThreadPool(2)) {
            var start=new CountDownLatch(1);
            var a=pool.submit(()->{start.await();return create("t1","same","e1",past);});
            var b=pool.submit(()->{start.await();return create("t1","same","e1",past);});start.countDown();
            assertEquals(DurableTimer.State.WAITING,a.get(10,TimeUnit.SECONDS));
            assertEquals(DurableTimer.State.WAITING,b.get(10,TimeUnit.SECONDS));
        }
        assertEquals(1,count("durable_timer"));assertEquals(1,timer.scan(10));assertEquals(1,count("outbox_event"));
    }
    @Test void timerInsertFailureRollsBackEarlierBusinessEvenIfCaught() {
        create("t1","first","same-event",future);
        assertThrows(RuntimeException.class,()->tx.executeWithoutResult(s->{
            jdbc.update("INSERT INTO timer_business_fixture VALUES ('bad-identity')");
            try{timer.create("t2","other",past,"same-event",envelope("t2","same-event"));}catch(RuntimeException expected){};
        }));
        assertEquals(0,count("timer_business_fixture"));assertEquals(1,count("durable_timer"));
    }
    @Test void tenantQualifiedKeysDoNotCollideAndScanBatchIsBounded() {
        create("t1","same","e1",past);create("t2","same","e2",past);
        assertEquals(1,timer.scan(1));assertEquals(1,timer.scan(1));assertEquals(0,timer.scan(1));
        assertEquals(2,count("outbox_event"));
        assertThrows(IllegalArgumentException.class,()->timer.scan(0));assertThrows(IllegalArgumentException.class,()->timer.scan(101));
        assertThrows(IllegalStateException.class,()->tx.executeWithoutResult(s->timer.scan(1)));
    }
    @Test void invalidPrecisionIdentityAndEnvelopeAreRejected() {
        for(String body:new String[]{"not-json","{}",envelope("t1","e1").replace("\"eventId\":\"e1\"","\"eventId\":\"e1\",\"eventId\":\"e1\""),envelope("t1","e2"),envelope("t2","e1"),envelope("t1","e1").replace("\"payload\":{}","\"payload\":{}")+" trailing"}) {
            assertThrows(RuntimeException.class,()->tx.executeWithoutResult(s->timer.create("t1","k1",past,"e1",body)));
        }
        assertThrows(IllegalArgumentException.class,()->create("t1","k1","e1",past.plusNanos(1)));
        assertEquals(0,count("durable_timer"));
    }
}
