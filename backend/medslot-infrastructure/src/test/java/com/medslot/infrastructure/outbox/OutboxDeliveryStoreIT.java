package com.medslot.infrastructure.outbox;

import com.medslot.infrastructure.database.DatabaseMigrations;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.postgresql.ds.PGSimpleDataSource;
import static org.junit.jupiter.api.Assertions.*;

/** Real PG-only store tests. These do not claim any broker delivery occurred. */
class OutboxDeliveryStoreIT {
    PGSimpleDataSource ds; JdbcTemplate jdbc; String schema; OutboxDeliveryStore store;
    final Duration lease=Duration.ofSeconds(10);
    @BeforeEach void setup() {
        ds=DatabaseMigrations.environmentDataSource();schema="it_"+UUID.randomUUID().toString().replace("-", "");
        DatabaseMigrations.configure(ds,schema).migrate();ds.setCurrentSchema(schema);
        jdbc=new JdbcTemplate(ds);store=new OutboxDeliveryStore(ds,2);
    }
    @AfterEach void cleanup(){if(jdbc!=null)jdbc.execute("DROP SCHEMA "+schema+" CASCADE");}
    void append(String id) {
        new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(s->
            new TransactionalOutbox(ds).append("synthetic-t",id,"{\"eventId\":\""+id+"\",\"tenantId\":\"synthetic-t\"}"));
    }
    void expire(){jdbc.update("UPDATE outbox_event SET lease_until=clock_timestamp()-interval '1 second' WHERE delivery_state='IN_FLIGHT'");}
    @Test void claimFailureBackoffAndExhaustion() {
        append("e1");var first=store.claim(1,lease).getFirst();
        assertTrue(store.failed(first,Duration.ofMinutes(1)));
        assertTrue(store.claim(1,lease).isEmpty());
        jdbc.update("UPDATE outbox_event SET next_attempt_at=clock_timestamp()-interval '1 second'");
        var second=store.claim(1,lease).getFirst();assertTrue(second.token()>first.token());
        assertTrue(store.failed(second,Duration.ZERO));
        assertEquals("FAILED",jdbc.queryForObject("SELECT delivery_state FROM outbox_event",String.class));
        assertTrue(store.claim(1,lease).isEmpty());
        assertEquals(2,jdbc.queryForObject("SELECT attempt_count FROM outbox_event",Integer.class));
    }
    @Test void expiredClaimsRejectStaleMarksAndRecoverExhaustedLease() {
        append("e1");var old=store.claim(1,lease).getFirst();expire();
        assertFalse(store.published(old));assertFalse(store.failed(old,Duration.ZERO));
        var fresh=store.claim(1,lease).getFirst();
        assertFalse(store.published(old));assertTrue(store.published(fresh));
        assertTrue(store.claim(1,lease).isEmpty());
        append("e2");store.claim(1,lease);expire();store.claim(1,lease);expire();
        assertTrue(store.claim(1,lease).isEmpty());
        assertEquals("FAILED",jdbc.queryForObject("SELECT delivery_state FROM outbox_event WHERE event_id='e2'",String.class));
    }
    @Test void concurrentClaimsAreDisjointAndNoDatabaseLockSpansDelivery() throws Exception {
        append("e1");append("e2");
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->store.claim(1,lease));var b=pool.submit(()->store.claim(1,lease));
            assertNotEquals(a.get().getFirst().eventId(),b.get().getFirst().eventId());
        }
        try(var c=ds.getConnection();var st=c.createStatement()) {
            c.setAutoCommit(false);
            try(var result=st.executeQuery("SELECT event_id FROM outbox_event FOR UPDATE NOWAIT")){assertTrue(result.next());}
            c.rollback();
        }
        assertThrows(IllegalStateException.class,()->new TransactionTemplate(new DataSourceTransactionManager(ds))
            .executeWithoutResult(s->store.claim(1,lease)));
        assertThrows(IllegalArgumentException.class,()->store.claim(0,lease));
        assertThrows(IllegalArgumentException.class,()->store.claim(1,Duration.ofNanos(1)));
    }
}
