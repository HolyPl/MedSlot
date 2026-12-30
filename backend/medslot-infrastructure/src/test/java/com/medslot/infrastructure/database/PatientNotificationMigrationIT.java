package com.medslot.infrastructure.database;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class PatientNotificationMigrationIT {
    @Test void v60ToV61BaselineRecoveryAndTransactionalProgress() {
        var ds=DatabaseMigrations.environmentDataSource();String schema="progress_"+UUID.randomUUID().toString().replace("-","");ds.setCurrentSchema(schema);
        var j=new JdbcTemplate(ds);
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema).locations("classpath:db/migration","classpath:db/outbox").target("60").load().migrate();
            UUID t=UUID.randomUUID(),g=UUID.randomUUID(),job=UUID.randomUUID();
            j.update("INSERT INTO tenant(id,tenant_key,name) VALUES (?,'progress-upgrade','Synthetic')",t);
            j.update("INSERT INTO incident_group(tenant_id,id) VALUES (?,?)",t,g);
            j.update("INSERT INTO recovery_solve_job(tenant_id,id,group_id,generation,state) VALUES (?,?,?,1,'QUEUED')",t,job,g);
            String e="{\"schemaVersion\":1,\"tenantId\":\""+t+"\",\"eventId\":\"upgrade-notice\",\"eventType\":\"AppointmentConfirmed\"}";
            j.update("INSERT INTO outbox_event(event_id,tenant_id,envelope) VALUES ('upgrade-notice',?,?::jsonb)",t.toString(),e);
            DatabaseMigrations.configure(ds,schema).migrate();
            assertNotNull(j.queryForObject("SELECT job_ref FROM notification_job",UUID.class));assertEquals(0,j.queryForObject("SELECT count(*) FROM patient_notification",Integer.class));
            assertEquals(1,j.queryForObject("SELECT head_seq FROM solve_progress",Integer.class));assertEquals("BASELINE",j.queryForObject("SELECT safe_code FROM solve_progress_event",String.class));
            var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
            tx.executeWithoutResult(st->{j.update("UPDATE recovery_solve_job SET state='RUNNING',fence=1 WHERE tenant_id=? AND id=?",t,job);assertEquals(2,j.queryForObject("SELECT head_seq FROM solve_progress",Integer.class));st.setRollbackOnly();});
            assertEquals(1,j.queryForObject("SELECT head_seq FROM solve_progress",Integer.class));
            j.update("UPDATE recovery_solve_job SET state='RUNNING',fence=1 WHERE tenant_id=? AND id=?",t,job);
            j.update("UPDATE recovery_solve_job SET fence=2 WHERE tenant_id=? AND id=?",t,job);
            assertEquals("TAKEOVER",j.queryForObject("SELECT safe_code FROM solve_progress_event ORDER BY seq DESC LIMIT 1",String.class));
            j.update("UPDATE recovery_solve_job SET state='UNKNOWN' WHERE tenant_id=? AND id=?",t,job);
            assertEquals(4,j.queryForObject("SELECT head_seq FROM solve_progress",Integer.class));
            assertThrows(org.springframework.dao.DataAccessException.class,()->j.update("UPDATE recovery_solve_job SET state='RUNNING' WHERE tenant_id=? AND id=?",t,job));
            assertEquals("UNKNOWN",j.queryForObject("SELECT state FROM recovery_solve_job",String.class));
            assertEquals(4,j.queryForObject("SELECT count(*) FROM solve_progress_event",Integer.class));
            System.out.println("D0902_V60_V61_EXISTING_JOB_BASELINE_ATOMIC_ROLLBACK_TAKEOVER_TERMINAL_PASS");
        } finally {j.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
    }
    @Test void registrationIsAtomicAndHistoricalEventsAreNotBackfilled() {
        var ds=DatabaseMigrations.environmentDataSource();
        String schema="notice_"+UUID.randomUUID().toString().replace("-","");
        ds.setCurrentSchema(schema);
        var jdbc=new JdbcTemplate(ds);
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration","classpath:db/outbox").target("59").load().migrate();
            UUID tenant=UUID.randomUUID();
            jdbc.update("INSERT INTO tenant(id,tenant_key,name) VALUES (?,'notice-test','Synthetic')",tenant);
            String body="{\"schemaVersion\":1,\"eventType\":\"AppointmentConfirmed\",\"tenantId\":\""+tenant+"\",\"eventId\":\"old\"}";
            jdbc.update("INSERT INTO outbox_event(event_id,tenant_id,envelope) VALUES ('old',?,?::jsonb)",tenant.toString(),body);
            DatabaseMigrations.configure(ds,schema).migrate();
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM notification_job",Integer.class));
            var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
            tx.executeWithoutResult(st -> {
                jdbc.update("INSERT INTO outbox_event(event_id,tenant_id,envelope) VALUES ('rollback',?,?::jsonb)",tenant.toString(),body.replace("old","rollback"));
                assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM notification_job",Integer.class));
                st.setRollbackOnly();
            });
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM notification_job",Integer.class));
            jdbc.update("INSERT INTO outbox_event(event_id,tenant_id,envelope) VALUES ('new',?,?::jsonb)",tenant.toString(),body.replace("old","new"));
            assertEquals("READY",jdbc.queryForObject("SELECT state FROM notification_job",String.class));
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM patient_notification",Integer.class));
            var jobs=new com.medslot.infrastructure.notification.NotificationJobStore(ds);
            var old=jobs.claim("old-worker",1).getFirst();
            var entered=new java.util.concurrent.CountDownLatch(1);
            var release=new java.util.concurrent.CountDownLatch(1);
            var pool=java.util.concurrent.Executors.newSingleThreadExecutor();
            var stale=pool.submit(()->assertThrows(com.medslot.infrastructure.notification.NotificationJobStore.StaleClaim.class,()->
                jobs.complete(old,j->{
                    j.update("UPDATE tenant SET name='must-roll-back' WHERE id=?",tenant);
                    entered.countDown();
                    try {if(!release.await(10,java.util.concurrent.TimeUnit.SECONDS))throw new IllegalStateException("timeout");}
                    catch(InterruptedException e){throw new IllegalStateException(e);}
                    return tenant;
                },(j,t)->j.update("UPDATE tenant SET name='stale' WHERE id=?",t),com.medslot.infrastructure.notification.NotificationJobStore.Terminal.DONE)));
            try {assertTrue(entered.await(10,java.util.concurrent.TimeUnit.SECONDS));}
            catch(InterruptedException e){throw new IllegalStateException(e);}
            // Independent PG connection takes over while the old T2 is still open.
            jdbc.update("UPDATE notification_job SET lease_until=clock_timestamp()-interval '1 second' WHERE tenant_id=?",tenant);
            var current=jobs.claim("new-worker",1).getFirst();
            release.countDown();
            try {stale.get(10,java.util.concurrent.TimeUnit.SECONDS);}
            catch(Exception e){throw new IllegalStateException(e);}
            finally {pool.shutdownNow();}
            assertTrue(current.fence()>old.fence());
            assertEquals(2,current.attempt());
            assertThrows(com.medslot.infrastructure.notification.NotificationJobStore.StaleClaim.class,()->
                jobs.complete(old,j->tenant,(j,t)->j.update("UPDATE tenant SET name='stale' WHERE id=?",t),
                    com.medslot.infrastructure.notification.NotificationJobStore.Terminal.DONE));
            assertEquals("Synthetic",jdbc.queryForObject("SELECT name FROM tenant WHERE id=?",String.class,tenant));
            assertThrows(com.medslot.infrastructure.notification.NotificationJobStore.StaleClaim.class,()->
                jobs.complete(current,j->tenant,(j,t)->{
                    j.update("UPDATE tenant SET name='rollback' WHERE id=?",t);
                    j.update("UPDATE notification_job SET lease_until=clock_timestamp()-interval '1 second' WHERE tenant_id=?",t);
                },com.medslot.infrastructure.notification.NotificationJobStore.Terminal.DONE));
            assertEquals("Synthetic",jdbc.queryForObject("SELECT name FROM tenant WHERE id=?",String.class,tenant));
            jobs.complete(current,j->tenant,(j,t)->{},com.medslot.infrastructure.notification.NotificationJobStore.Terminal.SUPPRESSED);
            assertEquals("SUPPRESSED",jdbc.queryForObject("SELECT state FROM notification_job",String.class));
            assertFalse(jobs.retry(old));
            jdbc.update("INSERT INTO outbox_event(event_id,tenant_id,envelope) VALUES ('retry',?,?::jsonb)",tenant.toString(),body.replace("old","retry"));
            for(int n=1;n<=3;n++) {
                var attempt=jobs.claim("retry-worker",1).getFirst();assertEquals(n,attempt.attempt());
                assertTrue(jobs.retry(attempt));
                if(n<3)jdbc.update("UPDATE notification_job SET due_at=clock_timestamp() WHERE event_id='retry'");
            }
            assertEquals("DEAD",jdbc.queryForObject("SELECT state FROM notification_job WHERE event_id='retry'",String.class));
            assertTrue(jobs.claim("late-worker",1).isEmpty());
            System.out.println("NOTICE_UPGRADE_ROLLBACK_TWO_CONNECTION_FENCE_BOUNDED_RETRY_PASS");
        } finally {jdbc.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");}
    }
}
