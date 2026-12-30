package com.medslot.infrastructure.identity;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

public final class IdentityService {
    public record Tenant(UUID id, String key, String name, long version) {}
    public record TenantStatus(UUID id, String key, String name, boolean active, long version) {}
    public record CleanupResult(int sessions, int throttleRows) {}
    public record Actor(UUID id, UUID tenantId, String sessionHash) {}

    /**
     * D-M08-05 r2 §9.1: Strictly scoped, non-serializable lease reference & read-only snapshot context
     * for background read-only Agent workers. NEVER selects {@code auth_session.token_hash} and
     * NEVER constructs a general-purpose {@link Actor}.
     */
    public record LeasedReadOnlyRef(UUID tenantId, UUID runId, String workerOwner, long fence) {}

    public interface LeasedReadOnlyContext {
        JdbcTemplate jdbc();
        java.sql.Connection connection();
        Instant asOf();
        UUID tenantId();
        UUID principalId();
        UUID patientId();
        UUID orderId();
        long deadlineNanos();
    }

    public <T> T withLeasedReadOnlySnapshot(
        LeasedReadOnlyRef lease,
        java.util.function.Function<LeasedReadOnlyContext, T> work
    ) {
        if (lease == null || lease.tenantId() == null || lease.runId() == null
            || lease.workerOwner() == null || lease.workerOwner().isBlank() || work == null) {
            throw new IllegalArgumentException("valid LeasedReadOnlyRef and callback required");
        }
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
            || org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("leased read-only snapshot must own its transaction");
        }
        long deadlineNanos = System.nanoTime() + java.time.Duration.ofSeconds(5).toNanos();
        java.sql.Connection connection = null;
        try {
            final java.sql.Connection opened = dataSource.getConnection();
            connection = opened;
            opened.setAutoCommit(false);
            try (var st = opened.createStatement()) {
                st.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
                st.execute("SET LOCAL statement_timeout = '3000ms'");
            }
            Instant asOf;
            try (var st = opened.createStatement();
                 var rs = st.executeQuery("SELECT current_setting('transaction_isolation'), current_setting('transaction_read_only'), transaction_timestamp()")) {
                if (!rs.next() || !"repeatable read".equals(rs.getString(1)) || !"on".equals(rs.getString(2))) {
                    throw new SnapshotUnavailable(new IllegalStateException("snapshot read-only verification failed"));
                }
                asOf = rs.getObject(3, java.sql.Timestamp.class).toInstant();
            }
            UUID principalId;
            UUID patientId;
            UUID orderId;
            // NEVER selects token_hash! Authoritatively verifies active lease, READ_ONLY run,
            // non-null active origin_auth_session_ref, active principal/tenant/PATIENT role, and order ownership.
            try (var ps = opened.prepareStatement("""
                SELECT r.principal_id, r.patient_id, r.order_id
                FROM agent_run_job j
                JOIN agent_run r ON r.tenant_id = j.tenant_id AND r.id = j.run_id
                JOIN auth_session s ON s.tenant_id = r.tenant_id
                     AND s.principal_id = r.principal_id
                     AND s.session_ref = r.origin_auth_session_ref
                     AND s.revoked_at IS NULL
                     AND s.expires_at > clock_timestamp()
                JOIN principal p ON p.tenant_id = r.tenant_id AND p.id = r.principal_id
                     AND p.patient_id = r.patient_id AND p.active = true
                JOIN tenant t ON t.id = r.tenant_id AND t.active = true
                JOIN principal_role pr ON pr.tenant_id = p.tenant_id AND pr.principal_id = p.id AND pr.role = 'PATIENT'
                JOIN exam_order o ON o.tenant_id = r.tenant_id AND o.id = r.order_id AND o.patient_id = r.patient_id
                WHERE j.tenant_id = ? AND j.run_id = ?
                  AND j.state = 'LEASED' AND j.owner = ? AND j.fence = ? AND j.lease_until > clock_timestamp()
                  AND r.run_kind = 'READ_ONLY'
                  AND r.origin_auth_session_ref IS NOT NULL
                  AND r.phase NOT IN ('TRIAL_READY', 'CANCELLED', 'FAILED', 'EXPIRED', 'BUDGET_EXCEEDED', 'STOP_NO_PROGRESS', 'SUSPENDED')
                LIMIT 1
                """)) {
                ps.setObject(1, lease.tenantId());
                ps.setObject(2, lease.runId());
                ps.setString(3, lease.workerOwner());
                ps.setLong(4, lease.fence());
                try (var rs = ps.executeQuery()) {
                    if (!rs.next()) throw new Denied();
                    principalId = rs.getObject(1, UUID.class);
                    patientId = rs.getObject(2, UUID.class);
                    orderId = rs.getObject(3, UUID.class);
                }
            }
            var single = new org.springframework.jdbc.datasource.SingleConnectionDataSource(opened, true);
            var snapJdbc = new JdbcTemplate(single);
            final Instant snapAsOf = asOf;
            final UUID fPrincipal = principalId, fPatient = patientId, fOrder = orderId;
            var ctx = new LeasedReadOnlyContext() {
                public JdbcTemplate jdbc() { return snapJdbc; }
                public java.sql.Connection connection() { return opened; }
                public Instant asOf() { return snapAsOf; }
                public UUID tenantId() { return lease.tenantId(); }
                public UUID principalId() { return fPrincipal; }
                public UUID patientId() { return fPatient; }
                public UUID orderId() { return fOrder; }
                public long deadlineNanos() { return deadlineNanos; }
            };
            T result = work.apply(ctx);
            opened.rollback();
            return result;
        } catch (RuntimeException ex) {
            if (connection != null) { try { connection.rollback(); } catch (Exception ignored) {} }
            throw ex;
        } catch (java.sql.SQLException ex) {
            if (connection != null) { try { connection.rollback(); } catch (Exception ignored) {} }
            throw new SnapshotUnavailable(ex);
        } finally {
            if (connection != null) { try { connection.close(); } catch (Exception ignored) {} }
        }
    }
    public record Login(String token, long expiresInSeconds) {}
    public record Department(UUID id, UUID tenantId, String code, String name, long version) {}
    public record DepartmentPage(List<Department> items, int limit, int offset, boolean hasMore) {}
    public record ExamRoom(UUID id, UUID tenantId, UUID departmentId, String code, String name, long version) {}
    public record ExamRoomPage(List<ExamRoom> items, int limit, int offset, boolean hasMore) {}
    public record Equipment(UUID id, UUID tenantId, UUID departmentId, String code, String name, String typeCode, long version) {}
    public record EquipmentPage(List<Equipment> items, int limit, int offset, boolean hasMore) {}
    public record StaffMember(UUID id, UUID tenantId, UUID departmentId, String code, String name, long version) {}
    public record StaffMemberPage(List<StaffMember> items, int limit, int offset, boolean hasMore) {}
    public record StaffStatus(UUID id, UUID tenantId, UUID departmentId, boolean active, long version) {}
    public record Patient(UUID id, UUID tenantId, String code, String name, long version) {}
    public record PatientPage(List<Patient> items, int limit, int offset, boolean hasMore) {}
    public record PatientAccount(UUID principalId, UUID tenantId, UUID patientId, String username, List<String> roles, boolean active, long version) {}
    public record AuthEvent(long id, UUID tenantId, String tenantKey, UUID principalId, UUID actorId,
                            String eventType, String outcome, String detail, Instant createdAt) {}
    public record AuthEventPage(List<AuthEvent> items, int limit, int offset, boolean hasMore) {}
    public Patient createPatient(Actor actor, UUID requested, String code, String name) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        departmentCode(code); text(name,120);
        return tx.execute(status -> {
            lockAuthority(actor);
            var rows=jdbc.query("INSERT INTO patient(id,tenant_id,code,name) VALUES (?,?,?,?) ON CONFLICT(tenant_id,code) DO NOTHING RETURNING id,tenant_id,code,name,version",
                (rs,n)->new Patient(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getLong(5)),UUID.randomUUID(),actor.tenantId(),code,name);
            if(rows.isEmpty()) throw new Conflict();
            return rows.getFirst();
        });
    }
    public Patient patient(Actor actor, UUID requested, UUID id) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        var self=currentIdentity(actor);
        if(!self.roles().contains("ADMIN")
            && (!self.roles().contains("PATIENT") || self.patientId()==null || !self.patientId().equals(id))) {
            throw new Denied();
        }
        return patientRow(actor.tenantId(),id);
    }
    public Patient patientMe(Actor actor, UUID requested) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        var self=currentIdentity(actor);
        if(!self.roles().contains("PATIENT") || self.patientId()==null) throw new Denied();
        return patientRow(actor.tenantId(),self.patientId());
    }
    /** A PATIENT changes its own password after proving the current password; all sessions are revoked. */
    public void changePatientPassword(Actor actor, UUID tenantId, String currentPassword, String newPassword) {
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        password(currentPassword); password(newPassword);
        if(currentPassword.equals(newPassword)) throw new IllegalArgumentException();
        var self=currentIdentity(actor);
        if(!self.roles().contains("PATIENT") || self.patientId()==null) throw new Denied();
        var identityRows=jdbc.queryForList("""
                SELECT t.tenant_key,p.username
                FROM tenant t JOIN principal p ON p.tenant_id=t.id
                WHERE p.tenant_id=? AND p.id=?
                """,tenantId,actor.id());
        if(identityRows.isEmpty()) throw new Denied();
        String throttleKey=(String)identityRows.getFirst().get("tenant_key");
        String username=(String)identityRows.getFirst().get("username");
        long retryAfter=loginBlockedSeconds(throttleKey,username,PATIENT_PASSWORD_ACTION);
        if(retryAfter>0) throw new RateLimited(retryAfter);
        var rows=jdbc.queryForList("SELECT password_hash FROM principal WHERE tenant_id=? AND id=? AND patient_id IS NOT NULL",
            tenantId,actor.id());
        if(rows.isEmpty()) throw new Denied();
        String oldHash=(String)rows.getFirst().get("password_hash");
        if(!passwords.matches(currentPassword,oldHash)) {
            recordLoginFailure(throttleKey,username,PATIENT_PASSWORD_ACTION);
            auditQuietly(tenantId,throttleKey,actor.id(),actor.id(),"PATIENT_PASSWORD_FAILED","FAILURE",null);
            throw new InvalidCredentials();
        }
        var encoded=passwords.encode(newPassword);
        tx.execute(status -> {
            var authority=lockSessionIdentity(actor);
            if(!authority.roles().contains("PATIENT") || authority.patientId()==null) throw new Denied();
            var locked=jdbc.queryForList("SELECT password_hash FROM principal WHERE tenant_id=? AND id=? AND patient_id IS NOT NULL FOR UPDATE",
                tenantId,actor.id());
            if(locked.isEmpty()) throw new Denied();
            if(!oldHash.equals(locked.getFirst().get("password_hash"))) throw new InvalidCredentials();
            int changed=jdbc.update("""
                    UPDATE principal SET password_hash=?,version=version+1
                    WHERE tenant_id=? AND id=? AND patient_id IS NOT NULL AND password_hash=?
                    """,encoded,tenantId,actor.id(),oldHash);
            if(changed==0) throw new Conflict();
            jdbc.update("UPDATE auth_session SET revoked_at=clock_timestamp() WHERE tenant_id=? AND principal_id=? AND revoked_at IS NULL",
                tenantId,actor.id());
            jdbc.update("DELETE FROM login_throttle WHERE tenant_key=? AND username=? AND action=?",
                throttleKey,username,PATIENT_PASSWORD_ACTION);
            audit(tenantId,throttleKey,actor.id(),actor.id(),"PATIENT_PASSWORD_SUCCEEDED","SUCCESS",null);
            return null;
        });
    }
    private Patient patientRow(UUID tenantId, UUID id) {
        var rows=jdbc.query("SELECT id,tenant_id,code,name,version FROM patient WHERE tenant_id=? AND id=?",
            (rs,n)->new Patient(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getLong(5)),tenantId,id);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public Patient patientByCode(Actor actor, UUID requested, String code) {
        tenant(actor,requested);departmentCode(code);
        var rows=jdbc.query("SELECT id,tenant_id,code,name,version FROM patient WHERE tenant_id=? AND code=?",
            (rs,n)->new Patient(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getLong(5)),actor.tenantId(),code);
        if(rows.isEmpty()) throw new NotFound();return rows.getFirst();
    }
    public PatientPage patients(Actor actor, UUID requested, int limit, int offset) {
        tenant(actor,requested);
        if(limit<1 || limit>100 || offset<0 || offset>10000) throw new IllegalArgumentException();
        var rows=jdbc.query("SELECT id,tenant_id,code,name,version FROM patient WHERE tenant_id=? ORDER BY code LIMIT ? OFFSET ?",
            (rs,n)->new Patient(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getLong(5)),actor.tenantId(),limit+1,offset);
        return new PatientPage(List.copyOf(rows.subList(0,Math.min(limit,rows.size()))),limit,offset,rows.size()>limit);
    }
    public Patient editPatient(Actor actor, UUID requested, UUID id, String name, Long expectedVersion) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        if(id==null) throw new IllegalArgumentException();
        text(name,120);
        if(expectedVersion==null || expectedVersion<1) throw new IllegalArgumentException();
        return tx.execute(status -> {
            lockAuthority(actor);
            var rows=jdbc.query("UPDATE patient SET name=?,version=version+1 WHERE id=? AND tenant_id=? AND version=? RETURNING id,tenant_id,code,name,version",
                (rs,n)->new Patient(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getLong(5)),name,id,actor.tenantId(),expectedVersion);
            if(rows.isEmpty()) {
                if(jdbc.queryForList("SELECT 1 FROM patient WHERE id=? AND tenant_id=?",id,actor.tenantId()).isEmpty()) throw new NotFound();
                throw new Conflict();
            }
            return rows.getFirst();
        });
    }
    public PatientAccount patientAccount(Actor actor, UUID tenantId, UUID patientId) {
        if(!actor.tenantId().equals(tenantId)) throw new Denied();requireAdmin(actor);
        var rows=jdbc.queryForList("SELECT id,username,active,version FROM principal WHERE tenant_id=? AND patient_id=?",tenantId,patientId);
        if(rows.isEmpty()) throw new NotFound();
        var row=rows.getFirst();var id=(UUID)row.get("id");
        return new PatientAccount(id,tenantId,patientId,(String)row.get("username"),roles(tenantId,id),
            (Boolean)row.get("active"),((Number)row.get("version")).longValue());
    }
    public PatientAccount createPatientAccount(Actor actor, UUID tenantId, UUID patientId, String username, String secret) {
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(patientId==null) throw new IllegalArgumentException();
        requireAdmin(actor);text(username,64);password(secret);
        var encoded=passwords.encode(secret);
        return tx.execute(status -> {
            lockAuthority(actor);
            if(jdbc.queryForList("SELECT id FROM patient WHERE tenant_id=? AND id=? FOR SHARE",tenantId,patientId).isEmpty()) {
                throw new NotFound();
            }
            var id=UUID.randomUUID();
            int inserted=jdbc.update("INSERT INTO principal(id,tenant_id,patient_id,username,password_hash) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING",
                id,tenantId,patientId,username,encoded);
            if(inserted==0) throw new Conflict();
            jdbc.update("INSERT INTO principal_role(tenant_id,principal_id,role) VALUES (?,?,'PATIENT')",tenantId,id);
            audit(tenantId,tenantKey(tenantId),id,actor.id(),"PATIENT_ACCOUNT_CREATED","SUCCESS",null);
            return new PatientAccount(id,tenantId,patientId,username,List.of("PATIENT"),true,1);
        });
    }

    public record Self(UUID principalId, UUID tenantId, UUID staffId, UUID departmentId, UUID patientId, List<String> roles) {}
    public record StaffAccount(UUID principalId, UUID tenantId, UUID staffId, String username, List<String> roles, boolean active, long version) {}
    public Self currentIdentity(Actor actor) {
        var rows=jdbc.queryForList("SELECT p.id,p.tenant_id,p.staff_id,p.patient_id,f.department_id FROM principal p JOIN tenant t ON t.id=p.tenant_id JOIN auth_session s ON s.tenant_id=p.tenant_id AND s.principal_id=p.id LEFT JOIN staff_member f ON f.tenant_id=p.tenant_id AND f.id=p.staff_id WHERE p.id=? AND p.tenant_id=? AND s.token_hash=? AND p.active AND t.active AND s.revoked_at IS NULL AND s.expires_at>clock_timestamp() AND (p.staff_id IS NULL OR f.active)",actor.id(),actor.tenantId(),actor.sessionHash());
        if(rows.isEmpty()) throw new Denied();
        var row=rows.getFirst();var roles=roles(actor.tenantId(),actor.id());if(roles.isEmpty()) throw new Denied();
        return new Self(actor.id(),actor.tenantId(),(UUID)row.get("staff_id"),(UUID)row.get("department_id"),(UUID)row.get("patient_id"),roles);
    }
    private List<String> roles(UUID tenantId, UUID principalId) {
        return List.copyOf(jdbc.queryForList("SELECT role FROM principal_role WHERE tenant_id=? AND principal_id=? ORDER BY role",String.class,tenantId,principalId));
    }
    private int otherEffectiveAdmins(UUID tenantId, UUID excludedPrincipalId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM principal p
                WHERE p.tenant_id=? AND p.id<>? AND p.active
                  AND (p.staff_id IS NULL OR EXISTS (
                      SELECT 1 FROM staff_member f
                      WHERE f.tenant_id=p.tenant_id AND f.id=p.staff_id AND f.active))
                  AND EXISTS (
                      SELECT 1 FROM principal_role r
                      WHERE r.tenant_id=p.tenant_id AND r.principal_id=p.id AND r.role='ADMIN')
                """, Integer.class, tenantId, excludedPrincipalId);
    }
    private String tenantKey(UUID tenantId) {
        var rows=jdbc.queryForList("SELECT tenant_key FROM tenant WHERE id=?",String.class,tenantId);
        return rows.isEmpty()?null:rows.getFirst();
    }
    private void audit(UUID tenantId,String tenantKey,UUID principalId,UUID actorId,
                       String eventType,String outcome,String detail) {
        jdbc.update("""
                INSERT INTO auth_event(tenant_id,tenant_key,principal_id,actor_id,event_type,outcome,detail)
                VALUES (?,?,?,?,?,?,?)
                """,tenantId,tenantKey,principalId,actorId,eventType,outcome,detail);
    }
    private void auditQuietly(UUID tenantId,String tenantKey,UUID principalId,UUID actorId,
                              String eventType,String outcome,String detail) {
        try { audit(tenantId,tenantKey,principalId,actorId,eventType,outcome,detail); }
        catch(RuntimeException ignored) { /* failure auditing must not turn a 401 into 500 */ }
    }
    private void auditLoginFailure(String key,String username,String eventType) {
        try {
            var rows=jdbc.queryForList("""
                    SELECT t.id AS tenant_id,p.id AS principal_id
                    FROM tenant t LEFT JOIN principal p ON p.tenant_id=t.id AND p.username=?
                    WHERE t.tenant_key=?
                    """,username,key);
            if(rows.isEmpty()) {
                auditQuietly(null,key,null,null,eventType,"FAILURE",null);
            } else {
                var row=rows.getFirst();
                auditQuietly((UUID)row.get("tenant_id"),key,(UUID)row.get("principal_id"),null,eventType,"FAILURE",null);
            }
        } catch(RuntimeException ignored) { /* best effort */ }
    }
    private void requireAdmin(Actor actor) {
        if(!currentIdentity(actor).roles().contains("ADMIN")) throw new Denied();
    }
    public StaffAccount staffAccount(Actor actor, UUID tenantId, UUID staffId) {
        if(!actor.tenantId().equals(tenantId)) throw new Denied();requireAdmin(actor);
        var rows=jdbc.queryForList("SELECT id,username,active,version FROM principal WHERE tenant_id=? AND staff_id=?",tenantId,staffId);
        if(rows.isEmpty()) throw new NotFound();var row=rows.getFirst();var id=(UUID)row.get("id");
        return new StaffAccount(id,tenantId,staffId,(String)row.get("username"),roles(tenantId,id),(Boolean)row.get("active"),((Number)row.get("version")).longValue());
    }
    public StaffAccount createStaffAccount(Actor actor, UUID tenantId, UUID staffId, String username, String secret) {
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(staffId==null) throw new IllegalArgumentException();requireAdmin(actor);text(username,64);password(secret);
        var encoded=passwords.encode(secret);
        return tx.execute(status -> {
            lockAuthority(actor);
            if(jdbc.queryForList("SELECT id FROM staff_member WHERE tenant_id=? AND id=? AND active FOR UPDATE",tenantId,staffId).isEmpty()) throw new NotFound();
            var id=UUID.randomUUID();
            int inserted=jdbc.update("INSERT INTO principal(id,tenant_id,staff_id,username,password_hash) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING",id,tenantId,staffId,username,encoded);
            if(inserted==0) throw new Conflict();
            jdbc.update("INSERT INTO principal_role(tenant_id,principal_id,role) VALUES (?,?,'EXAM_STAFF')",tenantId,id);
            audit(tenantId,tenantKey(tenantId),id,actor.id(),"STAFF_ACCOUNT_CREATED","SUCCESS",null);
            return new StaffAccount(id,tenantId,staffId,username,List.of("EXAM_STAFF"),true,1);
        });
    }
    public StaffAccount account(Actor actor, UUID tenantId, UUID principalId) {
        if(!actor.tenantId().equals(tenantId)) throw new Denied();requireAdmin(actor);
        var rows=jdbc.queryForList("SELECT staff_id,username,active,version FROM principal WHERE tenant_id=? AND id=?",tenantId,principalId);
        if(rows.isEmpty()) throw new NotFound();var row=rows.getFirst();
        return new StaffAccount(principalId,tenantId,(UUID)row.get("staff_id"),(String)row.get("username"),roles(tenantId,principalId),(Boolean)row.get("active"),((Number)row.get("version")).longValue());
    }
    public StaffAccount setAccountActive(Actor actor, UUID tenantId, UUID principalId, Boolean active, Long expectedVersion) {
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(principalId==null || active==null || expectedVersion==null || expectedVersion<1) throw new IllegalArgumentException();
        return tx.execute(status -> {
            lockAuthority(actor); // Tenant row serializes all administrator state transitions.
            var target=jdbc.queryForList("SELECT id,version FROM principal WHERE tenant_id=? AND id=? FOR UPDATE",tenantId,principalId);
            if(target.isEmpty()) throw new NotFound();
            if(((Number)target.getFirst().get("version")).longValue()!=expectedVersion) throw new Conflict();
            if(!active && roles(tenantId,principalId).contains("ADMIN")) {
                int remaining=jdbc.queryForObject("SELECT count(*) FROM principal p WHERE p.tenant_id=? AND p.id<>? AND p.active AND (p.staff_id IS NULL OR EXISTS (SELECT 1 FROM staff_member f WHERE f.id=p.staff_id AND f.tenant_id=p.tenant_id AND f.active)) AND EXISTS (SELECT 1 FROM principal_role r WHERE r.tenant_id=p.tenant_id AND r.principal_id=p.id AND r.role='ADMIN')",Integer.class,tenantId,principalId);
                if(remaining==0) throw new Conflict();
            }
            jdbc.update("UPDATE principal SET active=?,version=version+1 WHERE tenant_id=? AND id=? AND version=?",active,tenantId,principalId,expectedVersion);
            jdbc.update("UPDATE auth_session SET revoked_at=clock_timestamp() WHERE tenant_id=? AND principal_id=? AND revoked_at IS NULL",tenantId,principalId);
            audit(tenantId,tenantKey(tenantId),principalId,actor.id(),"ACCOUNT_STATE_CHANGED","SUCCESS","active="+active);
            var row=jdbc.queryForMap("SELECT staff_id,username,active,version FROM principal WHERE tenant_id=? AND id=?",tenantId,principalId);
            return new StaffAccount(principalId,tenantId,(UUID)row.get("staff_id"),(String)row.get("username"),roles(tenantId,principalId),(Boolean)row.get("active"),((Number)row.get("version")).longValue());
        });
    }
    public StaffAccount resetAccountPassword(Actor actor, UUID tenantId, UUID principalId, String secret, Long expectedVersion) {
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        requireAdmin(actor);
        if(principalId==null || expectedVersion==null || expectedVersion<1) throw new IllegalArgumentException();
        password(secret);
        var encoded=passwords.encode(secret); // Expensive hashing stays outside the authority transaction.
        return tx.execute(status -> {
            lockAuthority(actor);
            var targets=jdbc.queryForList("SELECT id,version FROM principal WHERE tenant_id=? AND id=? FOR UPDATE",tenantId,principalId);
            if(targets.isEmpty()) throw new NotFound();
            if(((Number)targets.getFirst().get("version")).longValue()!=expectedVersion) throw new Conflict();
            jdbc.update("UPDATE principal SET password_hash=?,version=version+1 WHERE tenant_id=? AND id=? AND version=?",encoded,tenantId,principalId,expectedVersion);
            jdbc.update("UPDATE auth_session SET revoked_at=clock_timestamp() WHERE tenant_id=? AND principal_id=? AND revoked_at IS NULL",tenantId,principalId);
            var identity=jdbc.queryForMap("SELECT t.tenant_key,p.username FROM tenant t JOIN principal p ON p.tenant_id=t.id WHERE p.tenant_id=? AND p.id=?",tenantId,principalId);
            jdbc.update("DELETE FROM login_throttle WHERE tenant_key=? AND username=? AND action=?",
                identity.get("tenant_key"),identity.get("username"),PATIENT_PASSWORD_ACTION);
            audit(tenantId,(String)identity.get("tenant_key"),principalId,actor.id(),"PASSWORD_RESET","SUCCESS",null);
            var row=jdbc.queryForMap("SELECT staff_id,username,active,version FROM principal WHERE tenant_id=? AND id=?",tenantId,principalId);
            return new StaffAccount(principalId,tenantId,(UUID)row.get("staff_id"),(String)row.get("username"),roles(tenantId,principalId),(Boolean)row.get("active"),((Number)row.get("version")).longValue());
        });
    }
    private static final Set<String> ASSIGNABLE_ROLES = Set.of("ADMIN", "EXAM_STAFF", "OPERATOR");
    public record LoginPolicy(int maxFailures, int windowSeconds, int blockSeconds) {
        public LoginPolicy {
            if (maxFailures < 1 || maxFailures > 100 || windowSeconds < 1 || windowSeconds > 86400
                || blockSeconds < 1 || blockSeconds > 86400) throw new IllegalArgumentException();
        }
        public static LoginPolicy defaults() { return new LoginPolicy(5, 900, 900); }
    }
    private final LoginPolicy loginPolicy;
    private static final String LOGIN_ACTION = "LOGIN";
    private static final String PATIENT_PASSWORD_ACTION = "PATIENT_PASSWORD";

    /** Replaces the complete role set of one account in the current tenant. */
    public StaffAccount replaceAccountRoles(Actor actor, UUID tenantId, UUID principalId, List<String> roles,
                                            Long expectedVersion) {
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (principalId == null || expectedVersion == null || expectedVersion < 1 || roles == null
                || roles.isEmpty() || roles.size() > ASSIGNABLE_ROLES.size()) throw new IllegalArgumentException();
        var proposed = new TreeSet<String>();
        for (String role : roles) {
            if (role == null || !ASSIGNABLE_ROLES.contains(role) || !proposed.add(role)) {
                throw new IllegalArgumentException();
            }
        }
        return tx.execute(status -> {
            lockAuthority(actor);
            var targets = jdbc.queryForList("SELECT staff_id,patient_id,active FROM principal WHERE tenant_id=? AND id=? FOR UPDATE",
                tenantId, principalId);
            if (targets.isEmpty()) throw new NotFound();
            var target = targets.getFirst();
            UUID staffId = (UUID) target.get("staff_id");
            if (target.get("patient_id") != null) throw new IllegalArgumentException();
            if ((proposed.contains("EXAM_STAFF") || proposed.contains("OPERATOR")) && staffId == null) throw new IllegalArgumentException();

            boolean targetActive = Boolean.TRUE.equals(target.get("active"));
            boolean staffActive = staffId == null || Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT active FROM staff_member WHERE tenant_id=? AND id=?", Boolean.class, tenantId, staffId));
            var current = roles(tenantId, principalId);
            if (current.contains("ADMIN") && !proposed.contains("ADMIN") && targetActive && staffActive) {
                if (otherEffectiveAdmins(tenantId, principalId) == 0) throw new Conflict();
            }

            int changed = jdbc.update("UPDATE principal SET version=version+1 WHERE tenant_id=? AND id=? AND version=?",
                tenantId, principalId, expectedVersion);
            if (changed == 0) throw new Conflict();
            jdbc.update("DELETE FROM principal_role WHERE tenant_id=? AND principal_id=?", tenantId, principalId);
            for (String role : proposed) {
                jdbc.update("INSERT INTO principal_role(tenant_id,principal_id,role) VALUES (?,?,?)",
                    tenantId, principalId, role);
            }
            jdbc.update("UPDATE auth_session SET revoked_at=clock_timestamp() WHERE tenant_id=? AND principal_id=? AND revoked_at IS NULL",
                tenantId, principalId);
            audit(tenantId,tenantKey(tenantId),principalId,actor.id(),"ROLES_CHANGED","SUCCESS",String.join(",",proposed));
            var updated = jdbc.queryForMap("SELECT staff_id,username,active,version FROM principal WHERE tenant_id=? AND id=?",
                tenantId, principalId);
            return new StaffAccount(principalId, tenantId, (UUID) updated.get("staff_id"),
                (String) updated.get("username"), roles(tenantId, principalId),
                (Boolean) updated.get("active"), ((Number) updated.get("version")).longValue());
        });
    }

    public static final class Denied extends RuntimeException {}
    public static final class InvalidCredentials extends RuntimeException {}
    public static final class RateLimited extends RuntimeException {
        private final long retryAfterSeconds;
        public RateLimited(long retryAfterSeconds) { this.retryAfterSeconds=Math.max(1,retryAfterSeconds); }
        public long retryAfterSeconds() { return retryAfterSeconds; }
    }
    public static final class Conflict extends RuntimeException {}
    public static final class NotFound extends RuntimeException {}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final DataSource dataSource;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final String dummy = passwords.encode(UUID.randomUUID().toString());
    public IdentityService(DataSource ds) {
        this(ds, LoginPolicy.defaults());
    }
    public IdentityService(DataSource ds, LoginPolicy loginPolicy) {
        if (loginPolicy == null) throw new IllegalArgumentException();
        this.loginPolicy = loginPolicy;
        this.dataSource = ds;
        this.observation = new com.medslot.infrastructure.observation.Observation(ds);
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    }
    private static void text(String s, int max) {
        if (s == null || s.isBlank() || s.length()>max) throw new IllegalArgumentException();
    }
    private static void password(String s) {
        if(s==null || s.length()<12 || s.getBytes(StandardCharsets.UTF_8).length>72) throw new IllegalArgumentException();
    }
    public Tenant bootstrap(String key,String name,String username,String secret) {
        if(key==null || !key.matches("[a-z][a-z0-9-]{2,63}")) throw new IllegalArgumentException();
        text(name,120); text(username,64); password(secret);
        return tx.execute(status -> {
            var id=UUID.randomUUID();
            int inserted=jdbc.update("INSERT INTO tenant(id,tenant_key,name) VALUES (?,?,?) ON CONFLICT(tenant_key) DO NOTHING",id,key,name);
            if(inserted==1) {
                var principalId=UUID.randomUUID();
                jdbc.update("INSERT INTO principal(id,tenant_id,username,password_hash) VALUES (?,?,?,?)",principalId,id,username,passwords.encode(secret));
                jdbc.update("INSERT INTO principal_role(tenant_id,principal_id,role) VALUES (?,?,'ADMIN')",id,principalId);
                return new Tenant(id,key,name,1);
            }
            var existing=jdbc.queryForMap("SELECT t.id,t.name,t.version,p.username,p.password_hash FROM tenant t JOIN principal p ON p.tenant_id=t.id WHERE t.tenant_key=? AND p.staff_id IS NULL AND EXISTS (SELECT 1 FROM principal_role r WHERE r.tenant_id=p.tenant_id AND r.principal_id=p.id AND r.role='ADMIN')",key);
            if(!name.equals(existing.get("name")) || !username.equals(existing.get("username")) ||
                !passwords.matches(secret,(String)existing.get("password_hash"))) throw new Conflict();
            return new Tenant((UUID)existing.get("id"),key,name,((Number)existing.get("version")).longValue());
        });
    }
    public Login login(String key,String username,String secret) {
        text(key,64); text(username,64); password(secret);
        long retryAfter=loginBlockedSeconds(key,username,LOGIN_ACTION);
        if(retryAfter>0) throw new RateLimited(retryAfter);
        try {
            return tx.execute(status -> {
                var rows=jdbc.queryForList("SELECT p.id,p.tenant_id,p.password_hash FROM principal p JOIN tenant t ON t.id=p.tenant_id WHERE t.tenant_key=? AND p.username=? AND t.active AND p.active AND (p.staff_id IS NULL OR EXISTS (SELECT 1 FROM staff_member f WHERE f.tenant_id=p.tenant_id AND f.id=p.staff_id AND f.active)) AND EXISTS (SELECT 1 FROM principal_role r WHERE r.tenant_id=p.tenant_id AND r.principal_id=p.id) FOR SHARE OF p,t",key,username);
                String hash=rows.isEmpty()?dummy:(String)rows.getFirst().get("password_hash");
                if(!passwords.matches(secret,hash) || rows.isEmpty()) throw new Denied();
                byte[] bytes=new byte[32]; new SecureRandom().nextBytes(bytes);
                String token=HexFormat.of().formatHex(bytes);
                var row=rows.getFirst();
                jdbc.update("INSERT INTO auth_session(token_hash,tenant_id,principal_id,expires_at) VALUES (?,?,?,clock_timestamp()+interval '1 hour')",
                    digest(token),row.get("tenant_id"),row.get("id"));
                jdbc.update("DELETE FROM login_throttle WHERE tenant_key=? AND username=? AND action=?",key,username,LOGIN_ACTION);
                audit((UUID)row.get("tenant_id"),key,(UUID)row.get("id"),(UUID)row.get("id"),"LOGIN_SUCCEEDED","SUCCESS",null);
                return new Login(token,3600);
            });
        } catch(Denied denied) {
            recordLoginFailure(key,username,LOGIN_ACTION);
            auditLoginFailure(key,username,"LOGIN_FAILED");
            throw denied;
        }
    }
    private long loginBlockedSeconds(String key,String username,String action) {
        var rows=jdbc.queryForList("""
                SELECT GREATEST(1, CEIL(EXTRACT(EPOCH FROM (blocked_until-clock_timestamp()))))::bigint AS retry_after
                FROM login_throttle
                WHERE tenant_key=? AND username=? AND action=? AND blocked_until IS NOT NULL AND blocked_until>clock_timestamp()
                """,Long.class,key,username,action);
        return rows.isEmpty()?0:rows.getFirst();
    }
    private void recordLoginFailure(String key,String username,String action) {
        tx.execute(status -> {
            int inserted=jdbc.update("""
                    INSERT INTO login_throttle(tenant_key,username,action,failure_count,window_started_at,blocked_until,updated_at)
                    VALUES (?,?,?,1,clock_timestamp(),NULL,clock_timestamp())
                    ON CONFLICT (tenant_key,username,action) DO NOTHING
                    """,key,username,action);
            var row=jdbc.queryForMap("""
                    SELECT failure_count,window_started_at,blocked_until,clock_timestamp() AS now
                    FROM login_throttle WHERE tenant_key=? AND username=? AND action=? FOR UPDATE
                    """,key,username,action);
            java.sql.Timestamp now=(java.sql.Timestamp)row.get("now");
            java.sql.Timestamp window=(java.sql.Timestamp)row.get("window_started_at");
            java.sql.Timestamp blocked=(java.sql.Timestamp)row.get("blocked_until");
            boolean reset=window.before(new java.sql.Timestamp(now.getTime()-loginPolicy.windowSeconds()*1000L))
                || (blocked!=null && !blocked.after(now));
            int count;
            java.sql.Timestamp windowStart;
            java.sql.Timestamp blockedUntil;
            if(inserted==1) {
                count=1;windowStart=now;blockedUntil=null;
            } else {
                count=reset?1:((Number)row.get("failure_count")).intValue()+1;
                windowStart=reset?now:window;
                blockedUntil=reset?null:blocked;
            }
            if(count>=loginPolicy.maxFailures()) blockedUntil=new java.sql.Timestamp(now.getTime()+loginPolicy.blockSeconds()*1000L);
            jdbc.update("""
                    UPDATE login_throttle SET failure_count=?,window_started_at=?,blocked_until=?,updated_at=clock_timestamp()
                    WHERE tenant_key=? AND username=? AND action=?
                    """,count,windowStart,blockedUntil,key,username,action);
            return null;
        });
    }
    /** Deletes expired/old revoked sessions and stale login-throttle rows. */
    public CleanupResult cleanupAuthState(int retentionDays) {
        if(retentionDays<1 || retentionDays>3650) throw new IllegalArgumentException();
        return tx.execute(status -> {
            int sessions=jdbc.update("""
                    DELETE FROM auth_session
                    WHERE expires_at<=clock_timestamp()
                       OR (revoked_at IS NOT NULL AND revoked_at < clock_timestamp() - (? * interval '1 day'))
                    """,retentionDays);
            int throttle=jdbc.update("""
                    DELETE FROM login_throttle
                    WHERE updated_at < clock_timestamp() - interval '1 day'
                      AND (blocked_until IS NULL OR blocked_until < clock_timestamp())
                    """);
            return new CleanupResult(sessions,throttle);
        });
    }
    public Actor authenticate(String token) {
        if(token==null || !token.matches("[0-9a-f]{64}")) throw new Denied();
        var rows=jdbc.query("SELECT p.id,p.tenant_id FROM auth_session s JOIN principal p ON p.id=s.principal_id AND p.tenant_id=s.tenant_id JOIN tenant t ON t.id=p.tenant_id WHERE s.token_hash=? AND s.revoked_at IS NULL AND s.expires_at>clock_timestamp() AND p.active AND t.active AND (p.staff_id IS NULL OR EXISTS (SELECT 1 FROM staff_member f WHERE f.tenant_id=p.tenant_id AND f.id=p.staff_id AND f.active)) AND EXISTS (SELECT 1 FROM principal_role r WHERE r.tenant_id=p.tenant_id AND r.principal_id=p.id)",
            (rs,n)->new Actor(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),digest(token)),digest(token));
        if(rows.isEmpty()) throw new Denied();
        return rows.getFirst();
    }
    public Tenant tenant(Actor actor, UUID requested) {
        // Never use client tenant selectors to establish authority.
        requireAdmin(actor);
        if(!actor.tenantId().equals(requested)) throw new Denied();
        return jdbc.queryForObject("SELECT id,tenant_key,name,version FROM tenant WHERE id=? AND active",
            (rs,n)->new Tenant(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getLong(4)),actor.tenantId());
    }
    public Tenant rename(Actor actor, UUID requested, String name, Long expectedVersion) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        text(name,120);
        if(expectedVersion==null || expectedVersion<1) throw new IllegalArgumentException();
        return tx.execute(status -> {
            lockAuthority(actor);
            var rows=jdbc.query("UPDATE tenant SET name=?,version=version+1 WHERE id=? AND active AND version=? RETURNING id,tenant_key,name,version",
                (rs,n)->new Tenant(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getLong(4)),name,actor.tenantId(),expectedVersion);
            if(rows.isEmpty()) throw new Conflict();
            return rows.getFirst();
        });
    }
    /**
     * Controlled local tenant lifecycle operation. There is deliberately no HTTP self-suspend endpoint:
     * an administrator cannot lock the whole institution out through a browser.
     */
    public TenantStatus setTenantActive(String key, boolean active, long expectedVersion) {
        if(key==null || !key.matches("[a-z][a-z0-9-]{2,63}") || expectedVersion<1) {
            throw new IllegalArgumentException();
        }
        return tx.execute(status -> {
            var rows=jdbc.query("""
                    UPDATE tenant SET active=?,version=version+1
                    WHERE tenant_key=? AND version=?
                    RETURNING id,tenant_key,name,active,version
                    """,(rs,n)->new TenantStatus(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),
                        rs.getBoolean(4),rs.getLong(5)),active,key,expectedVersion);
            if(rows.isEmpty()) {
                if(jdbc.queryForList("SELECT 1 FROM tenant WHERE tenant_key=?",key).isEmpty()) throw new NotFound();
                throw new Conflict();
            }
            var result=rows.getFirst();
            // Both suspend and resume revoke old sessions; a token must not become valid again.
            jdbc.update("UPDATE auth_session SET revoked_at=clock_timestamp() WHERE tenant_id=? AND revoked_at IS NULL",result.id());
            audit(result.id(),result.key(),null,null,"TENANT_STATUS_CHANGED","SUCCESS","active="+active);
            return result;
        });
    }
    public AuthEventPage authEvents(Actor actor, UUID tenantId, int limit, int offset) {
        tenant(actor,tenantId);
        if(limit<1 || limit>100 || offset<0 || offset>10000) throw new IllegalArgumentException();
        var rows=jdbc.query("""
                SELECT id,tenant_id,tenant_key,principal_id,actor_id,event_type,outcome,detail,created_at
                FROM auth_event WHERE tenant_id=? ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?
                """,(rs,n)->new AuthEvent(rs.getLong(1),rs.getObject(2,UUID.class),rs.getString(3),
                    rs.getObject(4,UUID.class),rs.getObject(5,UUID.class),rs.getString(6),rs.getString(7),
                    rs.getString(8),rs.getTimestamp(9).toInstant()),tenantId,limit+1,offset);
        return new AuthEventPage(List.copyOf(rows.subList(0,Math.min(limit,rows.size()))),limit,offset,rows.size()>limit);
    }
    private void lockAuthority(Actor actor) {
        // All current administrator writes use tenant -> principal/session lock order.
        if(jdbc.queryForList("SELECT id FROM tenant WHERE id=? AND active FOR UPDATE",actor.tenantId()).isEmpty()) throw new Denied();
        var authorized=jdbc.queryForList("SELECT p.id FROM principal p JOIN auth_session s ON s.principal_id=p.id AND s.tenant_id=p.tenant_id WHERE p.id=? AND p.tenant_id=? AND p.active AND (p.staff_id IS NULL OR EXISTS (SELECT 1 FROM staff_member f WHERE f.tenant_id=p.tenant_id AND f.id=p.staff_id AND f.active)) AND EXISTS (SELECT 1 FROM principal_role r WHERE r.tenant_id=p.tenant_id AND r.principal_id=p.id AND r.role='ADMIN') AND s.token_hash=? AND s.revoked_at IS NULL AND s.expires_at>clock_timestamp() FOR SHARE OF p,s",
            actor.id(),actor.tenantId(),actor.sessionHash());
        if(authorized.isEmpty()) throw new Denied();
        if(jdbc.queryForObject("SELECT count(*) FROM auth_session WHERE token_hash=? AND revoked_at IS NULL AND expires_at>clock_timestamp()",Integer.class,actor.sessionHash())!=1) throw new Denied();
    }
    private static void departmentCode(String code) {
        if(code==null || !code.matches("[a-z][a-z0-9-]{1,31}")) throw new IllegalArgumentException();
    }
    public Department createDepartment(Actor actor, UUID requested, String code, String name) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        departmentCode(code); text(name,120);
        return tx.execute(status -> {
            lockAuthority(actor);
            var id=UUID.randomUUID();
            var rows=jdbc.query("INSERT INTO department(id,tenant_id,code,name) VALUES (?,?,?,?) ON CONFLICT(tenant_id,code) DO NOTHING RETURNING id,tenant_id,code,name,version",
                (rs,n)->new Department(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getLong(5)),id,actor.tenantId(),code,name);
            if(rows.isEmpty()) throw new Conflict();
            return rows.getFirst();
        });
    }
    public Department department(Actor actor, UUID requested, UUID id) {
        tenant(actor,requested);
        var rows=jdbc.query("SELECT id,tenant_id,code,name,version FROM department WHERE tenant_id=? AND id=?",
            (rs,n)->new Department(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getLong(5)),actor.tenantId(),id);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    /** Read-only department context: ADMIN sees the tenant; EXAM_STAFF only its own department. */
    public Department departmentForActor(Actor actor, UUID requested, UUID id) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        var self=currentIdentity(actor);
        if(!self.roles().contains("ADMIN") && (id==null || !id.equals(self.departmentId()))) throw new Denied();
        var rows=jdbc.query("SELECT id,tenant_id,code,name,version FROM department WHERE tenant_id=? AND id=?",
            (rs,n)->new Department(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getLong(5)),actor.tenantId(),id);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public Department departmentByCode(Actor actor, UUID requested, String code) {
        tenant(actor,requested); departmentCode(code);
        var rows=jdbc.query("SELECT id,tenant_id,code,name,version FROM department WHERE tenant_id=? AND code=?",
            (rs,n)->new Department(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getLong(5)),actor.tenantId(),code);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public DepartmentPage departments(Actor actor, UUID requested, int limit, int offset) {
        tenant(actor,requested);
        if(limit<1 || limit>100 || offset<0 || offset>10000) throw new IllegalArgumentException();
        var rows=jdbc.query("SELECT id,tenant_id,code,name,version FROM department WHERE tenant_id=? ORDER BY code LIMIT ? OFFSET ?",
            (rs,n)->new Department(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getLong(5)),actor.tenantId(),limit+1,offset);
        return new DepartmentPage(List.copyOf(rows.subList(0,Math.min(limit,rows.size()))),limit,offset,rows.size()>limit);
    }
    public Department renameDepartment(Actor actor, UUID requested, UUID id, String name, Long expectedVersion) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        text(name,120);
        if(expectedVersion==null || expectedVersion<1) throw new IllegalArgumentException();
        return tx.execute(status -> {
            lockAuthority(actor);
            var rows=jdbc.query("UPDATE department SET name=?,version=version+1 WHERE id=? AND tenant_id=? AND version=? RETURNING id,tenant_id,code,name,version",
                (rs,n)->new Department(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getString(3),rs.getString(4),rs.getLong(5)),name,id,actor.tenantId(),expectedVersion);
            if(rows.isEmpty()) {
                if(jdbc.queryForList("SELECT 1 FROM department WHERE id=? AND tenant_id=?",id,actor.tenantId()).isEmpty()) throw new NotFound();
                throw new Conflict();
            }
            return rows.getFirst();
        });
    }
    public ExamRoom createRoom(Actor actor, UUID requested, UUID departmentId, String code, String name) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        if(departmentId==null) throw new IllegalArgumentException();
        departmentCode(code); text(name,120);
        return tx.execute(status -> {
            lockAuthority(actor);
            if(jdbc.queryForList("SELECT 1 FROM department WHERE tenant_id=? AND id=?",actor.tenantId(),departmentId).isEmpty()) throw new NotFound();
            var id=UUID.randomUUID();
            var rows=jdbc.query("INSERT INTO exam_room(id,tenant_id,department_id,code,name) VALUES (?,?,?,?,?) ON CONFLICT(tenant_id,code) DO NOTHING RETURNING id,tenant_id,department_id,code,name,version",
                (rs,n)->new ExamRoom(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getLong(6)),id,actor.tenantId(),departmentId,code,name);
            if(rows.isEmpty()) throw new Conflict();
            return rows.getFirst();
        });
    }
    public ExamRoom room(Actor actor, UUID requested, UUID departmentId, UUID id) {
        department(actor,requested,departmentId);
        var rows=jdbc.query("SELECT id,tenant_id,department_id,code,name,version FROM exam_room WHERE tenant_id=? AND department_id=? AND id=?",
            (rs,n)->new ExamRoom(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getLong(6)),actor.tenantId(),departmentId,id);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public ExamRoom roomByCode(Actor actor, UUID requested, UUID departmentId, String code) {
        department(actor,requested,departmentId); departmentCode(code);
        var rows=jdbc.query("SELECT id,tenant_id,department_id,code,name,version FROM exam_room WHERE tenant_id=? AND department_id=? AND code=?",
            (rs,n)->new ExamRoom(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getLong(6)),actor.tenantId(),departmentId,code);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public ExamRoomPage rooms(Actor actor, UUID requested, UUID departmentId, int limit, int offset) {
        department(actor,requested,departmentId);
        if(limit<1 || limit>100 || offset<0 || offset>10000) throw new IllegalArgumentException();
        var rows=jdbc.query("SELECT id,tenant_id,department_id,code,name,version FROM exam_room WHERE tenant_id=? AND department_id=? ORDER BY code LIMIT ? OFFSET ?",
            (rs,n)->new ExamRoom(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getLong(6)),actor.tenantId(),departmentId,limit+1,offset);
        return new ExamRoomPage(List.copyOf(rows.subList(0,Math.min(limit,rows.size()))),limit,offset,rows.size()>limit);
    }
    public StaffMember createStaff(Actor actor, UUID requested, UUID departmentId, String code, String name) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        if(departmentId==null) throw new IllegalArgumentException();
        departmentCode(code); text(name,120);
        return tx.execute(status -> {
            lockAuthority(actor);
            if(jdbc.queryForList("SELECT 1 FROM department WHERE tenant_id=? AND id=?",actor.tenantId(),departmentId).isEmpty()) throw new NotFound();
            var id=UUID.randomUUID();
            var rows=jdbc.query("INSERT INTO staff_member(id,tenant_id,department_id,code,name) VALUES (?,?,?,?,?) ON CONFLICT(tenant_id,code) DO NOTHING RETURNING id,tenant_id,department_id,code,name,version",
                (rs,n)->new StaffMember(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getLong(6)),id,actor.tenantId(),departmentId,code,name);
            if(rows.isEmpty()) throw new Conflict();
            return rows.getFirst();
        });
    }
    public StaffMember staff(Actor actor, UUID requested, UUID departmentId, UUID id) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        var self=currentIdentity(actor);
        if(self.roles().contains("ADMIN")) {
            department(actor,requested,departmentId);
        } else if(self.staffId()==null || self.departmentId()==null || !self.staffId().equals(id) || !self.departmentId().equals(departmentId)) {
            throw new Denied();
        }
        var rows=jdbc.query("SELECT id,tenant_id,department_id,code,name,version FROM staff_member WHERE tenant_id=? AND department_id=? AND id=?",
            (rs,n)->new StaffMember(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getLong(6)),actor.tenantId(),departmentId,id);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public StaffStatus staffStatus(Actor actor, UUID tenantId, UUID departmentId, UUID staffId) {
        department(actor,tenantId,departmentId); // staff lifecycle remains an ADMIN operation.
        var rows=jdbc.query("SELECT id,tenant_id,department_id,active,version FROM staff_member WHERE tenant_id=? AND department_id=? AND id=?",
            (rs,n)->new StaffStatus(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getBoolean(4),rs.getLong(5)),tenantId,departmentId,staffId);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    /** Enables/disables a staff profile and revokes every session of its linked account. */
    public StaffStatus setStaffActive(Actor actor, UUID tenantId, UUID departmentId, UUID staffId, Boolean active,
                                      Long expectedVersion) {
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(departmentId==null || staffId==null || active==null || expectedVersion==null || expectedVersion<1) {
            throw new IllegalArgumentException();
        }
        return tx.execute(status -> {
            lockAuthority(actor);
            var targets=jdbc.queryForList("SELECT active FROM staff_member WHERE tenant_id=? AND department_id=? AND id=? FOR UPDATE",
                tenantId,departmentId,staffId);
            if(targets.isEmpty()) throw new NotFound();
            boolean currentlyActive=Boolean.TRUE.equals(targets.getFirst().get("active"));
            var linked=jdbc.queryForList("SELECT id,active FROM principal WHERE tenant_id=? AND staff_id=? FOR UPDATE",
                tenantId,staffId);
            UUID principalId=null;
            if(!linked.isEmpty()) {
                principalId=(UUID)linked.getFirst().get("id");
                boolean principalActive=Boolean.TRUE.equals(linked.getFirst().get("active"));
                if(!active && currentlyActive && principalActive && roles(tenantId,principalId).contains("ADMIN")
                    && otherEffectiveAdmins(tenantId,principalId)==0) throw new Conflict();
            }
            int changed=jdbc.update("UPDATE staff_member SET active=?,version=version+1 WHERE tenant_id=? AND department_id=? AND id=? AND version=?",
                active,tenantId,departmentId,staffId,expectedVersion);
            if(changed==0) throw new Conflict();
            // Revoke on both disable and enable: an old token must never become valid again.
            if(principalId!=null) jdbc.update("UPDATE auth_session SET revoked_at=clock_timestamp() WHERE tenant_id=? AND principal_id=? AND revoked_at IS NULL",
                tenantId,principalId);
            var updated=jdbc.queryForObject("SELECT id,tenant_id,department_id,active,version FROM staff_member WHERE tenant_id=? AND department_id=? AND id=?",
                (rs,n)->new StaffStatus(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getBoolean(4),rs.getLong(5)),tenantId,departmentId,staffId);
            audit(tenantId,tenantKey(tenantId),principalId,actor.id(),"STAFF_STATE_CHANGED","SUCCESS","staffId="+staffId+",active="+active);
            return updated;
        });
    }
    public StaffMember staffByCode(Actor actor, UUID requested, UUID departmentId, String code) {
        department(actor,requested,departmentId); departmentCode(code);
        var rows=jdbc.query("SELECT id,tenant_id,department_id,code,name,version FROM staff_member WHERE tenant_id=? AND department_id=? AND code=?",
            (rs,n)->new StaffMember(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getLong(6)),actor.tenantId(),departmentId,code);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public StaffMemberPage staffList(Actor actor, UUID requested, UUID departmentId, int limit, int offset) {
        department(actor,requested,departmentId);
        if(limit<1 || limit>100 || offset<0 || offset>10000) throw new IllegalArgumentException();
        var rows=jdbc.query("SELECT id,tenant_id,department_id,code,name,version FROM staff_member WHERE tenant_id=? AND department_id=? ORDER BY code LIMIT ? OFFSET ?",
            (rs,n)->new StaffMember(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getLong(6)),actor.tenantId(),departmentId,limit+1,offset);
        return new StaffMemberPage(List.copyOf(rows.subList(0,Math.min(limit,rows.size()))),limit,offset,rows.size()>limit);
    }
    public Equipment createEquipment(Actor actor, UUID requested, UUID departmentId, String code, String name, String typeCode) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        if(departmentId==null) throw new IllegalArgumentException();
        departmentCode(code); text(name,120); departmentCode(typeCode);
        return tx.execute(status -> {
            lockAuthority(actor);
            if(jdbc.queryForList("SELECT 1 FROM department WHERE tenant_id=? AND id=?",actor.tenantId(),departmentId).isEmpty()) throw new NotFound();
            var id=UUID.randomUUID();
            var rows=jdbc.query("INSERT INTO equipment(id,tenant_id,department_id,code,name,type_code) VALUES (?,?,?,?,?,?) ON CONFLICT(tenant_id,code) DO NOTHING RETURNING id,tenant_id,department_id,code,name,type_code,version",
                (rs,n)->new Equipment(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getString(6),rs.getLong(7)),id,actor.tenantId(),departmentId,code,name,typeCode);
            if(rows.isEmpty()) throw new Conflict();
            return rows.getFirst();
        });
    }
    public Equipment equipment(Actor actor, UUID requested, UUID departmentId, UUID id) {
        department(actor,requested,departmentId);
        var rows=jdbc.query("SELECT id,tenant_id,department_id,code,name,type_code,version FROM equipment WHERE tenant_id=? AND department_id=? AND id=?",
            (rs,n)->new Equipment(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getString(6),rs.getLong(7)),actor.tenantId(),departmentId,id);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public Equipment equipmentByCode(Actor actor, UUID requested, UUID departmentId, String code) {
        department(actor,requested,departmentId); departmentCode(code);
        var rows=jdbc.query("SELECT id,tenant_id,department_id,code,name,type_code,version FROM equipment WHERE tenant_id=? AND department_id=? AND code=?",
            (rs,n)->new Equipment(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getString(6),rs.getLong(7)),actor.tenantId(),departmentId,code);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public EquipmentPage equipmentList(Actor actor, UUID requested, UUID departmentId, int limit, int offset) {
        department(actor,requested,departmentId);
        if(limit<1 || limit>100 || offset<0 || offset>10000) throw new IllegalArgumentException();
        var rows=jdbc.query("SELECT id,tenant_id,department_id,code,name,type_code,version FROM equipment WHERE tenant_id=? AND department_id=? ORDER BY code LIMIT ? OFFSET ?",
            (rs,n)->new Equipment(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getString(6),rs.getLong(7)),actor.tenantId(),departmentId,limit+1,offset);
        return new EquipmentPage(List.copyOf(rows.subList(0,Math.min(limit,rows.size()))),limit,offset,rows.size()>limit);
    }
    public Equipment editEquipment(Actor actor, UUID requested, UUID departmentId, UUID id, String name, String typeCode, Long expectedVersion) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        if(departmentId==null || id==null) throw new IllegalArgumentException();
        text(name,120); departmentCode(typeCode);
        if(expectedVersion==null || expectedVersion<1) throw new IllegalArgumentException();
        return tx.execute(status -> {
            lockAuthority(actor);
            var rows=jdbc.query("UPDATE equipment SET name=?,type_code=?,version=version+1 WHERE id=? AND tenant_id=? AND department_id=? AND version=? RETURNING id,tenant_id,department_id,code,name,type_code,version",
                (rs,n)->new Equipment(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getString(6),rs.getLong(7)),name,typeCode,id,actor.tenantId(),departmentId,expectedVersion);
            if(rows.isEmpty()) {
                if(jdbc.queryForList("SELECT 1 FROM equipment WHERE id=? AND tenant_id=? AND department_id=?",id,actor.tenantId(),departmentId).isEmpty()) throw new NotFound();
                throw new Conflict();
            }
            return rows.getFirst();
        });
    }
    public ExamRoom editRoom(Actor actor, UUID requested, UUID departmentId, UUID id, String name, Long expectedVersion) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        if(departmentId==null || id==null) throw new IllegalArgumentException();
        text(name,120);
        if(expectedVersion==null || expectedVersion<1) throw new IllegalArgumentException();
        return tx.execute(status -> {
            lockAuthority(actor);
            var rows=jdbc.query("UPDATE exam_room SET name=?,version=version+1 WHERE id=? AND tenant_id=? AND department_id=? AND version=? RETURNING id,tenant_id,department_id,code,name,version",
                (rs,n)->new ExamRoom(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getLong(6)),name,id,actor.tenantId(),departmentId,expectedVersion);
            if(rows.isEmpty()) {
                if(jdbc.queryForList("SELECT 1 FROM exam_room WHERE id=? AND tenant_id=? AND department_id=?",id,actor.tenantId(),departmentId).isEmpty()) throw new NotFound();
                throw new Conflict();
            }
            return rows.getFirst();
        });
    }
    public record EquipmentCapabilities(UUID equipmentId, long version, List<String> codes) {}

    public EquipmentCapabilities equipmentCapabilities(Actor actor, UUID tenantId, UUID departmentId, UUID id) { requireAdmin(actor);
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        // One statement snapshot keeps the version and the entire set consistent, including empty sets.
        return jdbc.query("""
                SELECT e.version, c.code FROM equipment e
                LEFT JOIN equipment_capability c ON c.tenant_id=e.tenant_id AND c.equipment_id=e.id
                WHERE e.tenant_id=? AND e.department_id=? AND e.id=?
                ORDER BY c.code COLLATE "C"
                """, rs -> {
            if (!rs.next()) throw new NotFound();
            long version = rs.getLong(1);
            var codes = new ArrayList<String>();
            do {
                String code = rs.getString(2);
                if (code != null) codes.add(code);
            } while (rs.next());
            return new EquipmentCapabilities(id, version, List.copyOf(codes));
        }, actor.tenantId(), departmentId, id);
    }

    public EquipmentCapabilities replaceEquipmentCapabilities(Actor actor, UUID tenantId, UUID departmentId,
                                                               UUID id, long expectedVersion, List<String> codes) {
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (expectedVersion < 1 || codes == null || codes.size() > 100) throw new IllegalArgumentException();
        var unique = new TreeSet<String>();
        for (String code : codes) {
            departmentCode(code);
            if (!unique.add(code)) throw new IllegalArgumentException();
        }
        return tx.execute(status -> {
            lockAuthority(actor);
            int changed = jdbc.update("""
                    UPDATE equipment SET version=version+1
                    WHERE tenant_id=? AND department_id=? AND id=? AND version=?
                    """, actor.tenantId(), departmentId, id, expectedVersion);
            if (changed == 0) {
                equipment(actor, tenantId, departmentId, id); // Distinguish missing equipment from stale edits.
                throw new Conflict();
            }
            jdbc.update("DELETE FROM equipment_capability WHERE tenant_id=? AND equipment_id=?", actor.tenantId(), id);
            if (!unique.isEmpty()) {
                jdbc.batchUpdate("INSERT INTO equipment_capability(tenant_id,equipment_id,code) VALUES (?,?,?)",
                    unique, unique.size(), (ps, code) -> {
                        ps.setObject(1, actor.tenantId());
                        ps.setObject(2, id);
                        ps.setString(3, code);
                    });
            }
            return new EquipmentCapabilities(id, expectedVersion + 1, List.copyOf(unique));
        });
    }

    public StaffMember editStaff(Actor actor, UUID requested, UUID departmentId, UUID id, String name, Long expectedVersion) {
        if(!actor.tenantId().equals(requested)) throw new Denied();
        if(departmentId==null || id==null) throw new IllegalArgumentException();
        text(name,120);
        if(expectedVersion==null || expectedVersion<1) throw new IllegalArgumentException();
        return tx.execute(status -> {
            lockAuthority(actor);
            var rows=jdbc.query("UPDATE staff_member SET name=?,version=version+1 WHERE id=? AND tenant_id=? AND department_id=? AND version=? RETURNING id,tenant_id,department_id,code,name,version",
                (rs,n)->new StaffMember(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5),rs.getLong(6)),name,id,actor.tenantId(),departmentId,expectedVersion);
            if(rows.isEmpty()) {
                if(jdbc.queryForList("SELECT 1 FROM staff_member WHERE id=? AND tenant_id=? AND department_id=?",id,actor.tenantId(),departmentId).isEmpty()) throw new NotFound();
                throw new Conflict();
            }
            return rows.getFirst();
        });
    }
    public enum StaffResourceKind { DOCTOR, TECHNICIAN }
    /** assignable is derived from the staff profile's active flag; the resource row is retained. */
    public record StaffResource(UUID id, UUID tenantId, UUID departmentId, UUID staffId,
                                StaffResourceKind kind, boolean assignable, long version) {}

    public StaffResource staffResource(Actor actor, UUID tenantId, UUID departmentId, UUID staffId) {
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        requireAdmin(actor);
        var rows = jdbc.query("""
                SELECT r.id, r.kind, s.active, r.version FROM staff_resource r
                JOIN staff_member s ON (s.tenant_id,s.id)=(r.tenant_id,r.staff_id)
                WHERE r.tenant_id=? AND s.department_id=? AND r.staff_id=?
                """, (rs,n) -> new StaffResource(rs.getObject("id", UUID.class), actor.tenantId(),
                    departmentId, staffId, StaffResourceKind.valueOf(rs.getString("kind")),
                    rs.getBoolean("active"), rs.getLong("version")),
                actor.tenantId(), departmentId, staffId);
        if (rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }

    private void lockResourceStaff(Actor actor, UUID departmentId, UUID staffId) {
        lockAuthority(actor);
        // Keep the department binding stable until this write commits and reject a disabled profile.
        var staff = jdbc.queryForList("""
                SELECT active FROM staff_member WHERE tenant_id=? AND department_id=? AND id=? FOR SHARE
                """, actor.tenantId(), departmentId, staffId);
        if (staff.isEmpty()) throw new NotFound();
        if (!Boolean.TRUE.equals(staff.getFirst().get("active"))) throw new Conflict();
    }

    public StaffResource createStaffResource(Actor actor, UUID tenantId, UUID departmentId, UUID staffId,
                                             StaffResourceKind kind) {
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (kind == null) throw new IllegalArgumentException();
        return tx.execute(status -> {
            lockResourceStaff(actor, departmentId, staffId);
            int inserted = jdbc.update("""
                    INSERT INTO staff_resource(id,tenant_id,staff_id,kind) VALUES (?,?,?,?)
                    ON CONFLICT (tenant_id,staff_id) DO NOTHING
                    """, UUID.randomUUID(), actor.tenantId(), staffId, kind.name());
            if (inserted == 0) throw new Conflict();
            return staffResource(actor, tenantId, departmentId, staffId);
        });
    }

    public StaffResource editStaffResource(Actor actor, UUID tenantId, UUID departmentId, UUID staffId,
                                           StaffResourceKind kind, long expectedVersion) {
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (kind == null || expectedVersion < 1) throw new IllegalArgumentException();
        return tx.execute(status -> {
            lockResourceStaff(actor, departmentId, staffId);
            int updated = jdbc.update("""
                    UPDATE staff_resource SET kind=?, version=version+1
                    WHERE tenant_id=? AND staff_id=? AND version=?
                    """, kind.name(), actor.tenantId(), staffId, expectedVersion);
            var current = staffResource(actor, tenantId, departmentId, staffId); // Missing binding is 404.
            if (updated == 0) throw new Conflict();
            return current;
        });
    }

    public record RoomEquipment(UUID roomId, long version, List<UUID> equipmentIds) {}

    public RoomEquipment roomEquipment(Actor actor, UUID tenantId, UUID departmentId, UUID id) { requireAdmin(actor);
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        // One statement snapshot keeps the version and the entire set consistent, including empty sets.
        return jdbc.query("""
                SELECT e.version, c.equipment_id FROM exam_room e
                LEFT JOIN room_equipment c ON c.tenant_id=e.tenant_id AND c.room_id=e.id
                WHERE e.tenant_id=? AND e.department_id=? AND e.id=?
                ORDER BY c.equipment_id
                """, rs -> {
            if (!rs.next()) throw new NotFound();
            long version = rs.getLong(1);
            var equipmentIds = new ArrayList<UUID>();
            do {
                UUID code = rs.getObject(2, UUID.class);
                if (code != null) equipmentIds.add(code);
            } while (rs.next());
            return new RoomEquipment(id, version, List.copyOf(equipmentIds));
        }, actor.tenantId(), departmentId, id);
    }

    public RoomEquipment replaceRoomEquipment(Actor actor, UUID tenantId, UUID departmentId,
                                                               UUID id, long expectedVersion, List<UUID> equipmentIds) {
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (expectedVersion < 1 || equipmentIds == null || equipmentIds.size() > 100) throw new IllegalArgumentException();
        var unique = new TreeSet<UUID>();
        for (UUID code : equipmentIds) {
            if (code == null) throw new IllegalArgumentException();
            if (!unique.add(code)) throw new IllegalArgumentException();
        }
        return tx.execute(status -> {
            lockAuthority(actor);
            for (UUID equipmentId : unique) {
                if (jdbc.queryForList("SELECT id FROM equipment WHERE tenant_id=? AND id=? FOR SHARE", actor.tenantId(), equipmentId).isEmpty()) throw new NotFound();
            }
            int changed = jdbc.update("""
                    UPDATE exam_room SET version=version+1
                    WHERE tenant_id=? AND department_id=? AND id=? AND version=?
                    """, actor.tenantId(), departmentId, id, expectedVersion);
            if (changed == 0) {
                room(actor, tenantId, departmentId, id); // Distinguish missing equipment from stale edits.
                throw new Conflict();
            }
            jdbc.update("DELETE FROM room_equipment WHERE tenant_id=? AND room_id=?", actor.tenantId(), id);
            if (!unique.isEmpty()) {
                jdbc.batchUpdate("INSERT INTO room_equipment(tenant_id,room_id,equipment_id) VALUES (?,?,?)",
                    unique, unique.size(), (ps, code) -> {
                        ps.setObject(1, actor.tenantId());
                        ps.setObject(2, id);
                        ps.setObject(3, code);
                    });
            }
            return roomEquipment(actor, tenantId, departmentId, id);
        });
    }

    public record ExamItem(UUID id, UUID tenantId, String code, String name, String categoryCode,
                           String description, long version) {}
    public record ExamItemPage(List<ExamItem> items, int limit, int offset, boolean hasMore) {}

    private static ExamItem mapExamItem(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new ExamItem(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
            rs.getString("code"), rs.getString("name"), rs.getString("category_code"),
            rs.getString("description"), rs.getLong("version"));
    }
    private static void examItemFields(String name, String categoryCode, String description) {
        text(name, 120);
        departmentCode(categoryCode);
        if (description == null || description.length() > 2000) throw new IllegalArgumentException();
    }
    public ExamItem createExamItem(Actor actor, UUID tenantId, String code, String name,
                                    String categoryCode, String description) {
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        departmentCode(code); examItemFields(name, categoryCode, description);
        return tx.execute(status -> {
            lockAuthority(actor);
            var rows = jdbc.query("""
                INSERT INTO exam_item(id,tenant_id,code,name,category_code,description) VALUES (?,?,?,?,?,?)
                ON CONFLICT (tenant_id,code) DO NOTHING RETURNING *
                """, IdentityService::mapExamItem, UUID.randomUUID(), actor.tenantId(), code, name, categoryCode, description);
            if (rows.isEmpty()) throw new Conflict();
            return rows.getFirst();
        });
    }
    public ExamItem examItem(Actor actor, UUID tenantId, UUID id) { requireAdmin(actor);
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        var rows = jdbc.query("SELECT * FROM exam_item WHERE tenant_id=? AND id=?",
            IdentityService::mapExamItem, actor.tenantId(), id);
        if (rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public ExamItem examItemByCode(Actor actor, UUID tenantId, String code) { requireAdmin(actor);
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        departmentCode(code);
        var rows = jdbc.query("SELECT * FROM exam_item WHERE tenant_id=? AND code=?",
            IdentityService::mapExamItem, actor.tenantId(), code);
        if (rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public ExamItemPage examItems(Actor actor, UUID tenantId, int limit, int offset) { requireAdmin(actor);
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (limit < 1 || limit > 100 || offset < 0 || offset > 10000) throw new IllegalArgumentException();
        var rows = jdbc.query("SELECT * FROM exam_item WHERE tenant_id=? ORDER BY code LIMIT ? OFFSET ?",
            IdentityService::mapExamItem, actor.tenantId(), limit + 1, offset);
        return new ExamItemPage(List.copyOf(rows.subList(0,Math.min(limit,rows.size()))), limit, offset, rows.size() > limit);
    }
    public ExamItem editExamItem(Actor actor, UUID tenantId, UUID id, String name, String categoryCode,
                                 String description, long expectedVersion) {
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        examItemFields(name, categoryCode, description);
        if (expectedVersion < 1) throw new IllegalArgumentException();
        return tx.execute(status -> {
            lockAuthority(actor);
            var rows = jdbc.query("""
                UPDATE exam_item SET name=?,category_code=?,description=?,version=version+1
                WHERE tenant_id=? AND id=? AND version=? RETURNING *
                """, IdentityService::mapExamItem, name, categoryCode, description, actor.tenantId(), id, expectedVersion);
            if (rows.isEmpty()) {
                examItem(actor, tenantId, id);
                throw new Conflict();
            }
            return rows.getFirst();
        });
    }

    public record ExamItemDuration(UUID examItemId, long version, Integer serviceDurationSeconds) {}

    public ExamItemDuration examItemDuration(Actor actor, UUID tenantId, UUID id) { requireAdmin(actor);
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        var rows = jdbc.query("SELECT version,service_duration_seconds FROM exam_item WHERE tenant_id=? AND id=?",
            (rs,n) -> new ExamItemDuration(id, rs.getLong("version"),
                rs.getObject("service_duration_seconds", Integer.class)), actor.tenantId(), id);
        if (rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }

    public ExamItemDuration editExamItemDuration(Actor actor, UUID tenantId, UUID id,
                                                 int serviceDurationSeconds, long expectedVersion) {
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (serviceDurationSeconds < 1 || expectedVersion < 1) throw new IllegalArgumentException();
        return tx.execute(status -> {
            lockAuthority(actor);
            var rows = jdbc.query("""
                UPDATE exam_item SET service_duration_seconds=?,version=version+1
                WHERE tenant_id=? AND id=? AND version=? RETURNING version,service_duration_seconds
                """, (rs,n) -> new ExamItemDuration(id, rs.getLong("version"), rs.getInt("service_duration_seconds")),
                serviceDurationSeconds, actor.tenantId(), id, expectedVersion);
            if (rows.isEmpty()) {
                examItem(actor, tenantId, id);
                throw new Conflict();
            }
            return rows.getFirst();
        });
    }

    public record RoomExamItems(UUID roomId, long version, List<UUID> examItemIds) {}

    public RoomExamItems roomExamItems(Actor actor, UUID tenantId, UUID departmentId, UUID id) {
        if (!actor.tenantId().equals(tenantId)) throw new Denied(); requireAdmin(actor);
        // One statement snapshot keeps the version and the entire set consistent, including empty sets.
        return jdbc.query("""
                SELECT e.version, c.exam_item_id FROM exam_room e
                LEFT JOIN room_exam_item c ON c.tenant_id=e.tenant_id AND c.room_id=e.id
                WHERE e.tenant_id=? AND e.department_id=? AND e.id=?
                ORDER BY c.exam_item_id
                """, rs -> {
            if (!rs.next()) throw new NotFound();
            long version = rs.getLong(1);
            var examItemIds = new ArrayList<UUID>();
            do {
                UUID code = rs.getObject(2, UUID.class);
                if (code != null) examItemIds.add(code);
            } while (rs.next());
            return new RoomExamItems(id, version, List.copyOf(examItemIds));
        }, actor.tenantId(), departmentId, id);
    }

    public RoomExamItems replaceRoomExamItems(Actor actor, UUID tenantId, UUID departmentId,
                                                               UUID id, long expectedVersion, List<UUID> examItemIds) {
        if (!actor.tenantId().equals(tenantId)) throw new Denied(); requireAdmin(actor);
        if (expectedVersion < 1 || examItemIds == null || examItemIds.size() > 100) throw new IllegalArgumentException();
        var unique = new TreeSet<UUID>();
        for (UUID code : examItemIds) {
            if (code == null) throw new IllegalArgumentException();
            if (!unique.add(code)) throw new IllegalArgumentException();
        }
        return tx.execute(status -> {
            lockAuthority(actor);
            for (UUID examItemId : unique) {
                if (jdbc.queryForList("SELECT id FROM exam_item WHERE tenant_id=? AND id=? FOR SHARE", actor.tenantId(), examItemId).isEmpty()) throw new NotFound();
            }
            int changed = jdbc.update("""
                    UPDATE exam_room SET version=version+1
                    WHERE tenant_id=? AND department_id=? AND id=? AND version=?
                    """, actor.tenantId(), departmentId, id, expectedVersion);
            if (changed == 0) {
                room(actor, tenantId, departmentId, id); // Distinguish missing equipment from stale edits.
                throw new Conflict();
            }
            jdbc.update("DELETE FROM room_exam_item WHERE tenant_id=? AND room_id=?", actor.tenantId(), id);
            if (!unique.isEmpty()) {
                jdbc.batchUpdate("INSERT INTO room_exam_item(tenant_id,room_id,exam_item_id) VALUES (?,?,?)",
                    unique, unique.size(), (ps, code) -> {
                        ps.setObject(1, actor.tenantId());
                        ps.setObject(2, id);
                        ps.setObject(3, code);
                    });
            }
            return roomExamItems(actor, tenantId, departmentId, id);
        });
    }

    public record StaffQualifications(UUID resourceId, boolean assignable, long version,
                                      List<UUID> examItemIds, List<UUID> equipmentIds) {}

    public StaffQualifications staffQualifications(Actor actor, UUID tenantId, UUID departmentId, UUID staffId) {
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        requireAdmin(actor);
        var rows=jdbc.query("""
            SELECT r.id,s.active,r.version,
                ARRAY(SELECT q.exam_item_id FROM staff_exam_qualification q
                    WHERE q.tenant_id=r.tenant_id AND q.resource_id=r.id ORDER BY q.exam_item_id) AS exams,
                ARRAY(SELECT q.equipment_id FROM staff_equipment_qualification q
                    WHERE q.tenant_id=r.tenant_id AND q.resource_id=r.id ORDER BY q.equipment_id) AS equipment
            FROM staff_resource r JOIN staff_member s ON (s.tenant_id,s.id)=(r.tenant_id,r.staff_id)
            WHERE r.tenant_id=? AND s.department_id=? AND r.staff_id=?
            """, (rs,n)->new StaffQualifications(rs.getObject("id",UUID.class),rs.getBoolean("active"),
                rs.getLong("version"),List.of((UUID[])rs.getArray("exams").getArray()),
                List.of((UUID[])rs.getArray("equipment").getArray())),
            actor.tenantId(),departmentId,staffId);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    private static SortedSet<UUID> qualificationIds(List<UUID> values) {
        if(values==null || values.size()>100 || values.stream().anyMatch(Objects::isNull)) throw new IllegalArgumentException();
        var unique=new TreeSet<>(values);
        if(unique.size()!=values.size()) throw new IllegalArgumentException();
        return unique;
    }
    public StaffQualifications replaceStaffQualifications(Actor actor, UUID tenantId, UUID departmentId, UUID staffId,
                                                          long expectedVersion, List<UUID> examIds, List<UUID> equipmentIds) {
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(expectedVersion<1) throw new IllegalArgumentException();
        var exams=qualificationIds(examIds);var equipment=qualificationIds(equipmentIds);
        return tx.execute(status->{
            lockResourceStaff(actor,departmentId,staffId);
            var resource=staffResource(actor,tenantId,departmentId,staffId);
            for(var id:exams) if(jdbc.queryForList("SELECT id FROM exam_item WHERE tenant_id=? AND id=? FOR SHARE",actor.tenantId(),id).isEmpty()) throw new NotFound();
            for(var id:equipment) if(jdbc.queryForList("SELECT id FROM equipment WHERE tenant_id=? AND id=? FOR SHARE",actor.tenantId(),id).isEmpty()) throw new NotFound();
            if(jdbc.update("UPDATE staff_resource SET version=version+1 WHERE tenant_id=? AND id=? AND version=?",
                actor.tenantId(),resource.id(),expectedVersion)!=1) throw new Conflict();
            jdbc.update("DELETE FROM staff_exam_qualification WHERE tenant_id=? AND resource_id=?",actor.tenantId(),resource.id());
            jdbc.update("DELETE FROM staff_equipment_qualification WHERE tenant_id=? AND resource_id=?",actor.tenantId(),resource.id());
            for(var id:exams) jdbc.update("INSERT INTO staff_exam_qualification VALUES (?,?,?)",actor.tenantId(),resource.id(),id);
            for(var id:equipment) jdbc.update("INSERT INTO staff_equipment_qualification VALUES (?,?,?)",actor.tenantId(),resource.id(),id);
            return staffQualifications(actor,tenantId,departmentId,staffId);
        });
    }

    public record EquipmentNeed(String capabilityCode,int quantity) {}
    public record StaffNeed(StaffResourceKind kind,int quantity) {}
    public record ExamResourceRequirements(UUID examItemId,long version,boolean configured,
        Integer roomQuantity,List<EquipmentNeed> equipment,List<StaffNeed> staff) {}
    public ExamResourceRequirements examResourceRequirements(Actor actor,UUID tenantId,UUID id) {
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        requireAdmin(actor);
        var rows=jdbc.query("""
            SELECT e.version,r.room_quantity,
              ARRAY(SELECT capability_code FROM exam_equipment_need n WHERE n.tenant_id=e.tenant_id AND n.exam_item_id=e.id ORDER BY capability_code) codes,
              ARRAY(SELECT quantity FROM exam_equipment_need n WHERE n.tenant_id=e.tenant_id AND n.exam_item_id=e.id ORDER BY capability_code) eq,
              ARRAY(SELECT kind FROM exam_staff_need n WHERE n.tenant_id=e.tenant_id AND n.exam_item_id=e.id ORDER BY kind) kinds,
              ARRAY(SELECT quantity FROM exam_staff_need n WHERE n.tenant_id=e.tenant_id AND n.exam_item_id=e.id ORDER BY kind) sq
            FROM exam_item e LEFT JOIN exam_resource_requirement r ON (r.tenant_id,r.exam_item_id)=(e.tenant_id,e.id)
            WHERE e.tenant_id=? AND e.id=?
            """,(rs,n)->{
                var codes=(String[])rs.getArray("codes").getArray();var eq=(Integer[])rs.getArray("eq").getArray();
                var kinds=(String[])rs.getArray("kinds").getArray();var sq=(Integer[])rs.getArray("sq").getArray();
                var equipment=new ArrayList<EquipmentNeed>();var staff=new ArrayList<StaffNeed>();
                for(int i=0;i<codes.length;i++) equipment.add(new EquipmentNeed(codes[i],eq[i]));
                for(int i=0;i<kinds.length;i++) staff.add(new StaffNeed(StaffResourceKind.valueOf(kinds[i]),sq[i]));
                Integer room=rs.getObject("room_quantity",Integer.class);
                return new ExamResourceRequirements(id,rs.getLong("version"),room!=null,room,List.copyOf(equipment),List.copyOf(staff));
            },actor.tenantId(),id);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public ExamResourceRequirements replaceExamResourceRequirements(Actor actor,UUID tenantId,UUID id,long version,
            int rooms,List<EquipmentNeed> equipment,List<StaffNeed> staff) {
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(version<1 || rooms<0 || rooms>100 || equipment==null || staff==null || equipment.size()>100 || staff.size()>2)
            throw new IllegalArgumentException();
        var codes=new HashSet<String>();var kinds=new HashSet<StaffResourceKind>();
        for(var need:equipment) {
            if(need==null) throw new IllegalArgumentException();
            departmentCode(need.capabilityCode());
            if(need.quantity()<1 || need.quantity()>100 || !codes.add(need.capabilityCode())) throw new IllegalArgumentException();
        }
        for(var need:staff) if(need==null || need.kind()==null || need.quantity()<1 || need.quantity()>100 || !kinds.add(need.kind()))
            throw new IllegalArgumentException();
        if(rooms==0 && equipment.isEmpty() && staff.isEmpty()) throw new IllegalArgumentException();
        return tx.execute(status->{
            lockAuthority(actor);
            if(jdbc.update("UPDATE exam_item SET version=version+1 WHERE tenant_id=? AND id=? AND version=?",
                actor.tenantId(),id,version)!=1) {examItem(actor,tenantId,id);throw new Conflict();}
            jdbc.update("""
                INSERT INTO exam_resource_requirement(tenant_id,exam_item_id,room_quantity) VALUES (?,?,?)
                ON CONFLICT(tenant_id,exam_item_id) DO UPDATE SET room_quantity=EXCLUDED.room_quantity
                """,actor.tenantId(),id,rooms);
            jdbc.update("DELETE FROM exam_equipment_need WHERE tenant_id=? AND exam_item_id=?",actor.tenantId(),id);
            jdbc.update("DELETE FROM exam_staff_need WHERE tenant_id=? AND exam_item_id=?",actor.tenantId(),id);
            for(var need:equipment) jdbc.update("INSERT INTO exam_equipment_need VALUES (?,?,?,?)",actor.tenantId(),id,need.capabilityCode(),need.quantity());
            for(var need:staff) jdbc.update("INSERT INTO exam_staff_need VALUES (?,?,?,?)",actor.tenantId(),id,need.kind().name(),need.quantity());
            return examResourceRequirements(actor,tenantId,id);
        });
    }

    public enum OccupationResourceKind { EQUIPMENT, STAFF, ROOM, PATIENT }
    public record OccupationOffset(OccupationResourceKind resourceKind,int beforeSeconds,int afterSeconds,int bufferSeconds) {
        public OccupationOffset(OccupationResourceKind resourceKind,int beforeSeconds,int afterSeconds){
            this(resourceKind,beforeSeconds,afterSeconds,0);
        }
        public int plannedAfterSeconds(){ return Math.addExact(afterSeconds, bufferSeconds); }
    }
    public record ExamOccupationOffsets(UUID examItemId,long version,boolean configured,List<OccupationOffset> offsets) {}
    public ExamOccupationOffsets examOccupationOffsets(Actor actor,UUID tenantId,UUID id){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        requireAdmin(actor);
        return jdbc.query("""
            SELECT e.version,o.resource_kind,o.before_seconds,o.after_seconds,o.buffer_seconds
            FROM exam_item e LEFT JOIN exam_occupation_offset o ON (o.tenant_id,o.exam_item_id)=(e.tenant_id,e.id)
            WHERE e.tenant_id=? AND e.id=? ORDER BY o.resource_kind
            """,rs->{
                if(!rs.next()) throw new NotFound();
                long version=rs.getLong("version");var values=new ArrayList<OccupationOffset>();
                do{
                    var kind=rs.getString("resource_kind");
                    if(kind!=null) values.add(new OccupationOffset(OccupationResourceKind.valueOf(kind),
                        rs.getInt("before_seconds"),rs.getInt("after_seconds"),rs.getInt("buffer_seconds")));
                }while(rs.next());
                if(!values.isEmpty() && values.size()!=4) throw new IllegalStateException("Incomplete occupation configuration");
                return new ExamOccupationOffsets(id,version,values.size()==4,List.copyOf(values));
            },actor.tenantId(),id);
    }
    public ExamOccupationOffsets replaceExamOccupationOffsets(Actor actor,UUID tenantId,UUID id,long version,List<OccupationOffset> offsets){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(version<1 || offsets==null || offsets.size()!=4) throw new IllegalArgumentException();
        var kinds=EnumSet.noneOf(OccupationResourceKind.class);
        for(var offset:offsets) if(offset==null || offset.resourceKind()==null || offset.beforeSeconds()<0 ||
            offset.afterSeconds()<0 || offset.bufferSeconds()<0 || !kinds.add(offset.resourceKind())) throw new IllegalArgumentException();
        return tx.execute(status->{
            lockAuthority(actor);
            if(jdbc.update("UPDATE exam_item SET version=version+1 WHERE tenant_id=? AND id=? AND version=?",
                actor.tenantId(),id,version)!=1){examItem(actor,tenantId,id);throw new Conflict();}
            jdbc.update("DELETE FROM exam_occupation_offset WHERE tenant_id=? AND exam_item_id=?",actor.tenantId(),id);
            for(var offset:offsets) jdbc.update("INSERT INTO exam_occupation_offset(tenant_id,exam_item_id,resource_kind,before_seconds,after_seconds,buffer_seconds) VALUES (?,?,?,?,?,?)",
                actor.tenantId(),id,offset.resourceKind().name(),offset.beforeSeconds(),offset.afterSeconds(),offset.bufferSeconds());
            return examOccupationOffsets(actor,tenantId,id);
        });
    }

    public record FulfillmentPolicy(UUID tenantId,long version,boolean reviewed,int lateGraceSeconds,int noShowReviewSeconds) {}
    public static FulfillmentPolicy readFulfillmentPolicyInTx(JdbcTemplate j,UUID tenantId){
        return j.query("""
            SELECT version, reviewed, late_grace_seconds, no_show_review_seconds
            FROM tenant_fulfillment_policy WHERE tenant_id = ?
            """, rs -> rs.next()
                ? new FulfillmentPolicy(tenantId, rs.getLong(1), rs.getBoolean(2), rs.getInt(3), rs.getInt(4))
                : new FulfillmentPolicy(tenantId, 0L, false, 300, 900),
            tenantId);
    }
    public FulfillmentPolicy fulfillmentPolicy(Actor actor,UUID tenantId){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        requireAdmin(actor);
        return readFulfillmentPolicyInTx(jdbc, tenantId);
    }
    public FulfillmentPolicy upsertFulfillmentPolicy(Actor actor,UUID tenantId,long expectedVersion,boolean reviewed,int lateGraceSeconds,int noShowReviewSeconds){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(expectedVersion<0 || lateGraceSeconds<0 || noShowReviewSeconds<lateGraceSeconds) throw new IllegalArgumentException();
        return tx.execute(status->{
            lockAuthority(actor);
            var cur = readFulfillmentPolicyInTx(jdbc, tenantId);
            if(cur.version()!=expectedVersion) throw new Conflict();
            if(cur.version()==0L){
                jdbc.update("""
                    INSERT INTO tenant_fulfillment_policy(tenant_id,version,reviewed,late_grace_seconds,no_show_review_seconds,updated_by)
                    VALUES (?,1,?,?,?,?)
                    """, tenantId, reviewed, lateGraceSeconds, noShowReviewSeconds, actor.id());
            } else {
                int u = jdbc.update("""
                    UPDATE tenant_fulfillment_policy
                    SET version=version+1, reviewed=?, late_grace_seconds=?, no_show_review_seconds=?,
                        updated_by=?, updated_at=clock_timestamp()
                    WHERE tenant_id=? AND version=?
                    """, reviewed, lateGraceSeconds, noShowReviewSeconds, actor.id(), tenantId, expectedVersion);
                if(u!=1) throw new Conflict();
            }
            return readFulfillmentPolicyInTx(jdbc, tenantId);
        });
    }

    public record ExamPrerequisite(UUID prerequisiteExamItemId,int minGapSeconds) {}
    public record ExamDependencies(UUID examItemId,long version,List<ExamPrerequisite> prerequisites) {}
    public ExamDependencies examDependencies(Actor actor,UUID tenantId,UUID id){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        requireAdmin(actor);
        return jdbc.query("""
            SELECT e.version,d.prerequisite_exam_item_id,d.min_gap_seconds FROM exam_item e
            LEFT JOIN exam_item_dependency d ON (d.tenant_id,d.exam_item_id)=(e.tenant_id,e.id)
            WHERE e.tenant_id=? AND e.id=? ORDER BY d.prerequisite_exam_item_id
            """,rs->{
                if(!rs.next()) throw new NotFound();
                long version=rs.getLong(1);var edges=new ArrayList<ExamPrerequisite>();
                do{var source=rs.getObject(2,UUID.class);if(source!=null) edges.add(new ExamPrerequisite(source,rs.getInt(3)));}while(rs.next());
                return new ExamDependencies(id,version,List.copyOf(edges));
            },actor.tenantId(),id);
    }
    public ExamDependencies replaceExamDependencies(Actor actor,UUID tenantId,UUID id,long version,List<ExamPrerequisite> prerequisites){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(version<1 || prerequisites==null || prerequisites.size()>100) throw new IllegalArgumentException();
        var unique=new HashSet<UUID>();
        for(var edge:prerequisites) if(edge==null || edge.prerequisiteExamItemId()==null ||
            edge.minGapSeconds()<0 || edge.prerequisiteExamItemId().equals(id) || !unique.add(edge.prerequisiteExamItemId()))
                throw new IllegalArgumentException();
        return tx.execute(status->{
            lockAuthority(actor); // Tenant lock serializes all graph mutations, including different target projects.
            for(var source:unique) examItem(actor,tenantId,source);
            if(jdbc.update("UPDATE exam_item SET version=version+1 WHERE tenant_id=? AND id=? AND version=?",
                actor.tenantId(),id,version)!=1){examItem(actor,tenantId,id);throw new Conflict();}
            jdbc.update("DELETE FROM exam_item_dependency WHERE tenant_id=? AND exam_item_id=?",actor.tenantId(),id);
            for(var edge:prerequisites) jdbc.update("INSERT INTO exam_item_dependency VALUES (?,?,?,?)",
                actor.tenantId(),id,edge.prerequisiteExamItemId(),edge.minGapSeconds());
            var graph=new HashMap<UUID,List<UUID>>();var degrees=new HashMap<UUID,Integer>();
            jdbc.query("SELECT prerequisite_exam_item_id,exam_item_id FROM exam_item_dependency WHERE tenant_id=?",rs->{
                UUID from=rs.getObject(1,UUID.class),to=rs.getObject(2,UUID.class);
                graph.computeIfAbsent(from,k->new ArrayList<>()).add(to);
                degrees.putIfAbsent(from,0);degrees.merge(to,1,Integer::sum);
            },actor.tenantId());
            var queue=new ArrayDeque<UUID>();degrees.forEach((node,degree)->{if(degree==0)queue.add(node);});
            int visited=0;
            while(!queue.isEmpty()){var node=queue.remove();visited++;for(var next:graph.getOrDefault(node,List.of()))
                if(degrees.merge(next,-1,Integer::sum)==0) queue.add(next);}
            if(visited!=degrees.size()) throw new Conflict();
            return examDependencies(actor,tenantId,id);
        });
    }

    public enum CalendarResourceKind { EQUIPMENT, ROOM, STAFF }
    public record CalendarWindow(Instant start,Instant end) {}
    public record ResourceCalendar(UUID resourceId,CalendarResourceKind resourceKind,java.time.LocalDate date,
        long version,boolean configured,String zoneId,List<CalendarWindow> openWindows,
        List<CalendarWindow> breaks,List<CalendarWindow> workingWindows) {}
    private static String calendarResourceTable(CalendarResourceKind kind){
        if(kind==null) throw new IllegalArgumentException();
        return switch(kind){case EQUIPMENT->"equipment";case ROOM->"exam_room";case STAFF->"staff_resource";};
    }
    private long lockCalendarResource(Actor actor,CalendarResourceKind kind,UUID id,boolean writing){
        String table=calendarResourceTable(kind);
        var rows=jdbc.queryForList("SELECT version FROM "+table+" WHERE tenant_id=? AND id=? FOR UPDATE",actor.tenantId(),id);
        if(rows.isEmpty()) throw new NotFound();
        if(writing && kind==CalendarResourceKind.STAFF && !Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT s.active FROM staff_member s JOIN staff_resource r ON (r.tenant_id,r.staff_id)=(s.tenant_id,s.id)
            WHERE r.tenant_id=? AND r.id=?
            """,Boolean.class,actor.tenantId(),id))) throw new Conflict();
        return ((Number)rows.getFirst().get("version")).longValue();
    }
    private static List<CalendarWindow> calendarWindows(List<CalendarWindow> values,Instant first,Instant last){
        if(values==null || values.size()>100) throw new IllegalArgumentException();
        var result=new ArrayList<>(values);
        for(var w:result) if(w==null || w.start()==null || w.end()==null || !w.start().isBefore(w.end()) ||
            w.start().isBefore(first) || w.end().isAfter(last) ||
            w.start().getNano()%1000!=0 || w.end().getNano()%1000!=0) throw new IllegalArgumentException();
        result.sort(Comparator.comparing(CalendarWindow::start));
        for(int i=1;i<result.size();i++) if(result.get(i).start().isBefore(result.get(i-1).end())) throw new IllegalArgumentException();
        return List.copyOf(result);
    }
    private ResourceCalendar readCalendar(Actor actor,CalendarResourceKind kind,UUID id,java.time.LocalDate day,long version){
        var headers=jdbc.queryForList("SELECT id,zone_id FROM resource_calendar WHERE tenant_id=? AND resource_kind=? AND resource_id=? AND local_date=?",
            actor.tenantId(),kind.name(),id,day);
        if(headers.isEmpty()) return new ResourceCalendar(id,kind,day,version,false,null,List.of(),List.of(),List.of());
        var header=headers.getFirst();var open=new ArrayList<CalendarWindow>();var pauses=new ArrayList<CalendarWindow>();
        jdbc.query("SELECT window_kind,starts_at,ends_at FROM resource_calendar_window WHERE tenant_id=? AND calendar_id=? ORDER BY starts_at",rs->{
            var w=new CalendarWindow(rs.getObject(2,java.time.OffsetDateTime.class).toInstant(),rs.getObject(3,java.time.OffsetDateTime.class).toInstant());
            if(rs.getString(1).equals("OPEN")) open.add(w);else pauses.add(w);
        },actor.tenantId(),header.get("id"));
        var working=new ArrayList<CalendarWindow>();
        for(var w:open){
            Instant cursor=w.start();
            for(var pause:pauses) if(!pause.start().isBefore(w.start()) && !pause.end().isAfter(w.end())){
                if(cursor.isBefore(pause.start())) working.add(new CalendarWindow(cursor,pause.start()));
                cursor=pause.end();
            }
            if(cursor.isBefore(w.end())) working.add(new CalendarWindow(cursor,w.end()));
        }
        return new ResourceCalendar(id,kind,day,version,true,(String)header.get("zone_id"),List.copyOf(open),List.copyOf(pauses),List.copyOf(working));
    }
    public ResourceCalendar resourceCalendar(Actor actor,UUID tenantId,CalendarResourceKind kind,UUID id,java.time.LocalDate day){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(day==null) throw new IllegalArgumentException();
        return tx.execute(status->{lockAuthority(actor);long version=lockCalendarResource(actor,kind,id,false);
            return readCalendar(actor,kind,id,day,version);});
    }
    public ResourceCalendar replaceResourceCalendar(Actor actor,UUID tenantId,CalendarResourceKind kind,UUID id,
        java.time.LocalDate day,long version,String zoneId,List<CalendarWindow> windows,List<CalendarWindow> pauses){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(day==null || version<1 || zoneId==null || !java.time.ZoneId.getAvailableZoneIds().contains(zoneId)) throw new IllegalArgumentException();
        var zone=java.time.ZoneId.of(zoneId);
        var open=calendarWindows(windows,day.atStartOfDay(zone).toInstant(),day.plusDays(1).atStartOfDay(zone).toInstant());
        var rest=calendarWindows(pauses,day.atStartOfDay(zone).toInstant(),day.plusDays(1).atStartOfDay(zone).toInstant());
        for(var pause:rest) if(open.stream().noneMatch(w->!pause.start().isBefore(w.start()) && !pause.end().isAfter(w.end()))) throw new IllegalArgumentException();
        return tx.execute(status->{
            lockAuthority(actor);long current=lockCalendarResource(actor,kind,id,true);
            if(current!=version) throw new Conflict();
            if(!jdbc.queryForList("SELECT id FROM resource_calendar WHERE tenant_id=? AND resource_kind=? AND resource_id=? AND zone_id<>?",
                actor.tenantId(),kind.name(),id,zoneId).isEmpty()) throw new Conflict();
            jdbc.update("UPDATE "+calendarResourceTable(kind)+" SET version=version+1 WHERE tenant_id=? AND id=?",actor.tenantId(),id);
            UUID calendarId=jdbc.queryForObject("""
                INSERT INTO resource_calendar(id,tenant_id,resource_kind,resource_id,local_date,zone_id) VALUES (?,?,?,?,?,?)
                ON CONFLICT(tenant_id,resource_kind,resource_id,local_date) DO UPDATE SET zone_id=EXCLUDED.zone_id RETURNING id
                """,UUID.class,UUID.randomUUID(),actor.tenantId(),kind.name(),id,day,zoneId);
            jdbc.update("DELETE FROM resource_calendar_window WHERE tenant_id=? AND calendar_id=?",actor.tenantId(),calendarId);
            for(var w:open) insertCalendarWindow(actor,calendarId,"OPEN",w);
            for(var w:rest) insertCalendarWindow(actor,calendarId,"BREAK",w);
            return readCalendar(actor,kind,id,day,version+1);
        });
    }
    private void insertCalendarWindow(Actor actor,UUID id,String kind,CalendarWindow w){
        jdbc.update("INSERT INTO resource_calendar_window VALUES (?,?,?,?,?,?)",UUID.randomUUID(),actor.tenantId(),id,kind,
            w.start().atOffset(java.time.ZoneOffset.UTC),w.end().atOffset(java.time.ZoneOffset.UTC));
    }

    private Self lockSessionIdentity(Actor actor) {
        if(jdbc.queryForList("SELECT id FROM tenant WHERE id=? AND active FOR UPDATE",actor.tenantId()).isEmpty()) throw new Denied();
        if(jdbc.queryForList("SELECT id FROM principal WHERE tenant_id=? AND id=? FOR UPDATE",actor.tenantId(),actor.id()).isEmpty()) throw new Denied();
        if(jdbc.queryForList("SELECT token_hash FROM auth_session WHERE tenant_id=? AND principal_id=? AND token_hash=? FOR UPDATE",actor.tenantId(),actor.id(),actor.sessionHash()).isEmpty()) throw new Denied();
        return currentIdentity(actor);
    }
    public record AccountSummary(UUID principalId,UUID tenantId,UUID staffId,UUID patientId,String username,List<String> roles,boolean active,long version) {}
    public record AccountPage(List<AccountSummary> items,int limit,int offset,boolean hasMore) {}
    public AccountPage accounts(Actor actor,UUID tenantId,int limit,int offset) {
        tenant(actor,tenantId);
        if(limit<1 || limit>100 || offset<0 || offset>10000) throw new IllegalArgumentException();
        var rows=jdbc.query("""
            SELECT p.id,p.tenant_id,p.staff_id,p.patient_id,p.username,p.active,p.version,
              ARRAY(SELECT r.role FROM principal_role r WHERE r.tenant_id=p.tenant_id AND r.principal_id=p.id ORDER BY r.role) AS roles
            FROM principal p WHERE p.tenant_id=? ORDER BY p.username,p.id LIMIT ? OFFSET ?
            """,(rs,n)->new AccountSummary(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getObject(4,UUID.class),rs.getString(5),List.of((String[])rs.getArray("roles").getArray()),rs.getBoolean(6),rs.getLong(7)),tenantId,limit+1,offset);
        return new AccountPage(List.copyOf(rows.subList(0,Math.min(limit,rows.size()))),limit,offset,rows.size()>limit);
    }
    public enum ResourceOperatingStatus { AVAILABLE, UNAVAILABLE, MAINTENANCE, RECOVERY_PENDING }
    public record ResourceMaintenance(UUID id,Instant start,Instant end,String reason) {}
    public record ResourceSafety(UUID resourceId,CalendarResourceKind resourceKind,long version,
        ResourceOperatingStatus status,List<ResourceMaintenance> maintenance) {}
    public record AllocationResource(CalendarResourceKind resourceKind,UUID resourceId,long expectedVersion,
        Instant start,Instant end) {}
    private ResourceSafety readResourceSafety(Actor actor,CalendarResourceKind kind,UUID id,long version){
        var state=jdbc.queryForObject("SELECT operating_status FROM "+calendarResourceTable(kind)+" WHERE tenant_id=? AND id=?",
            String.class,actor.tenantId(),id);
        var windows=jdbc.query("""
            SELECT id,starts_at,ends_at,reason FROM resource_maintenance
            WHERE tenant_id=? AND resource_kind=? AND resource_id=? ORDER BY starts_at,id
            """,(rs,n)->new ResourceMaintenance(rs.getObject(1,UUID.class),rs.getObject(2,java.time.OffsetDateTime.class).toInstant(),
                rs.getObject(3,java.time.OffsetDateTime.class).toInstant(),rs.getString(4)),actor.tenantId(),kind.name(),id);
        return new ResourceSafety(id,kind,version,ResourceOperatingStatus.valueOf(state),List.copyOf(windows));
    }
    public ResourceSafety resourceSafety(Actor actor,UUID tenantId,CalendarResourceKind kind,UUID id){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        return tx.execute(status->{lockAuthority(actor);long version=lockCalendarResource(actor,kind,id,false);
            return readResourceSafety(actor,kind,id,version);});
    }
    public ResourceSafety setResourceOperatingStatus(Actor actor,UUID tenantId,CalendarResourceKind kind,UUID id,
        long version,ResourceOperatingStatus next){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(version<1 || next==null) throw new IllegalArgumentException();
        return tx.execute(status->{
            lockAuthority(actor);long current=lockCalendarResource(actor,kind,id,false);
            if(current!=version) throw new Conflict();
            var previous=readResourceSafety(actor,kind,id,current).status();
            boolean allowed=previous==next || switch(previous){
                case AVAILABLE -> next==ResourceOperatingStatus.UNAVAILABLE || next==ResourceOperatingStatus.MAINTENANCE;
                case UNAVAILABLE,MAINTENANCE -> next==ResourceOperatingStatus.RECOVERY_PENDING;
                case RECOVERY_PENDING -> true;
            };
            if(!allowed) throw new Conflict();
            if(next==ResourceOperatingStatus.AVAILABLE){
                Integer activeBlocks=jdbc.queryForObject("""
                    SELECT count(*) FROM incident
                    WHERE tenant_id=? AND resource_kind=? AND resource_id=? AND status IN ('OPEN','RECOVERY_PENDING')
                    """,Integer.class,actor.tenantId(),kind.name(),id);
                if(activeBlocks!=null && activeBlocks>0) throw new Conflict();
            }
            jdbc.update("UPDATE "+calendarResourceTable(kind)+" SET operating_status=?,version=version+1 WHERE tenant_id=? AND id=?",
                next.name(),actor.tenantId(),id);
            return readResourceSafety(actor,kind,id,current+1);
        });
    }
    public ResourceSafety replaceResourceMaintenance(Actor actor,UUID tenantId,CalendarResourceKind kind,UUID id,long version,List<ResourceMaintenance> values){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(version<1 || values==null || values.size()>100) throw new IllegalArgumentException();
        var sorted=new ArrayList<>(values);var ids=new HashSet<UUID>();
        for(var w:sorted) if(w==null || w.id()==null || !ids.add(w.id()) || w.start()==null || w.end()==null ||
            !w.start().isBefore(w.end()) || w.start().getNano()%1000!=0 || w.end().getNano()%1000!=0 ||
            w.reason()==null || w.reason().isBlank() || w.reason().length()>500) throw new IllegalArgumentException();
        sorted.sort(Comparator.comparing(ResourceMaintenance::start));
        for(int i=1;i<sorted.size();i++) if(sorted.get(i).start().isBefore(sorted.get(i-1).end())) throw new IllegalArgumentException();
        return tx.execute(status->{
            lockAuthority(actor);long current=lockCalendarResource(actor,kind,id,false);
            if(current!=version) throw new Conflict();
            jdbc.update("UPDATE "+calendarResourceTable(kind)+" SET version=version+1 WHERE tenant_id=? AND id=?",actor.tenantId(),id);
            jdbc.update("DELETE FROM resource_maintenance WHERE tenant_id=? AND resource_kind=? AND resource_id=?",actor.tenantId(),kind.name(),id);
            for(var w:sorted) jdbc.update("INSERT INTO resource_maintenance(id,tenant_id,resource_kind,resource_id,starts_at,ends_at,reason) VALUES (?,?,?,?,?,?,?)",
                w.id(),actor.tenantId(),kind.name(),id,w.start().atOffset(java.time.ZoneOffset.UTC),w.end().atOffset(java.time.ZoneOffset.UTC),w.reason());
            return readResourceSafety(actor,kind,id,current+1);
        });
    }
    /** Internal Java transaction boundary. The business write must be short, local and use the same data source. */
    public <T> T withAssignableResources(Actor actor,UUID tenantId,List<AllocationResource> resources,java.util.function.Function<JdbcTemplate,T> businessWrite){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        return tx.execute(status->{lockAuthority(actor);return withCheckedResources(actor,resources,businessWrite);});
    }
    /** Caller already holds tenant and trusted identity/owner locks. No standalone or HTTP entry. */
    private <T> T withCheckedResources(Actor actor,List<AllocationResource> resources,java.util.function.Function<JdbcTemplate,T> businessWrite){
        if(resources==null || resources.isEmpty() || resources.size()>100 || businessWrite==null) throw new IllegalArgumentException();
        var selected=new HashSet<String>();
        for(var r:resources) if(r==null || r.resourceKind()==null || r.resourceId()==null || r.expectedVersion()<1 ||
            r.start()==null || r.end()==null || !r.start().isBefore(r.end()) ||
            r.start().getNano()%1000!=0 || r.end().getNano()%1000!=0 ||
            java.time.Duration.between(r.start(),r.end()).compareTo(java.time.Duration.ofDays(31))>0 ||
            !selected.add(r.resourceKind()+"/"+r.resourceId())) throw new IllegalArgumentException();
        var ordered=resources.stream().sorted(Comparator.comparing((AllocationResource r)->r.resourceKind().name()).thenComparing(AllocationResource::resourceId)).toList();
        for(var r:ordered){
            long version=lockCalendarResource(actor,r.resourceKind(),r.resourceId(),true);
            if(version!=r.expectedVersion()) throw new Conflict();
            var safety=readResourceSafety(actor,r.resourceKind(),r.resourceId(),version);
            if(safety.status()!=ResourceOperatingStatus.AVAILABLE || safety.maintenance().stream().anyMatch(w->w.start().isBefore(r.end()) && w.end().isAfter(r.start()))) throw new Conflict();
            var windows=jdbc.query("""
                SELECT w.window_kind,w.starts_at,w.ends_at FROM resource_calendar c
                JOIN resource_calendar_window w ON (w.tenant_id,w.calendar_id)=(c.tenant_id,c.id)
                WHERE c.tenant_id=? AND c.resource_kind=? AND c.resource_id=? AND w.starts_at<? AND w.ends_at>?
                ORDER BY w.starts_at
                """,(rs,n)->new Object[]{rs.getString(1),rs.getObject(2,java.time.OffsetDateTime.class).toInstant(),rs.getObject(3,java.time.OffsetDateTime.class).toInstant()},
                actor.tenantId(),r.resourceKind().name(),r.resourceId(),r.end().atOffset(java.time.ZoneOffset.UTC),r.start().atOffset(java.time.ZoneOffset.UTC));
            Instant cursor=r.start();
            for(var w:windows){
                if(w[0].equals("BREAK")) throw new Conflict();
                Instant start=(Instant)w[1],end=(Instant)w[2];
                if(start.isAfter(cursor)) throw new Conflict();
                if(end.isAfter(cursor)) cursor=end;
            }
            if(cursor.isBefore(r.end())) throw new Conflict();
        }
        return businessWrite.apply(jdbc);
    }

    public record ResourceCombination(UUID id,List<UUID> equipmentIds,List<UUID> staffResourceIds,List<UUID> roomIds) {}
    public record ResourceSubstitution(UUID combinationId,CalendarResourceKind resourceKind,UUID sourceId,UUID targetId) {}
    public record ExamResourcePolicy(UUID examItemId,long version,boolean configured,List<ResourceCombination> combinations,
        List<ResourceSubstitution> substitutions) {}
    public record ResourceVersion(CalendarResourceKind resourceKind,UUID resourceId,long expectedVersion) {}
    public record ResolvedResourceSelection(UUID examItemId,UUID combinationId,Instant serviceStart,Instant serviceEnd,
        CalendarWindow patientOccupation,List<AllocationResource> resources) {}
    public ExamResourcePolicy resourcePolicy(Actor actor,UUID tenantId,UUID examId){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        return tx.execute(status->{lockAuthority(actor);return new ResourcePolicySupport(this,jdbc).read(actor,examId);});
    }
    public ExamResourcePolicy replaceResourcePolicy(Actor actor,UUID tenantId,UUID examId,long version,
        List<ResourceCombination> combinations,List<ResourceSubstitution> substitutions){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        return tx.execute(status->{lockAuthority(actor);return new ResourcePolicySupport(this,jdbc)
            .replace(actor,examId,version,combinations,substitutions);});
    }
    /** Institution policy does not replace patient consent, Plan digest, patient conflict or quota checks. */
    public <T> T withLegalResourceCombination(Actor actor,UUID tenantId,UUID examId,long expectedExamVersion,UUID combinationId,
        List<ResourceSubstitution> substitutions,Instant serviceStart,List<ResourceVersion> versions,
        java.util.function.BiFunction<JdbcTemplate,ResolvedResourceSelection,T> businessWrite){
        if(!actor.tenantId().equals(tenantId)) throw new Denied();
        if(businessWrite==null) throw new IllegalArgumentException();
        return tx.execute(status->{
            lockAuthority(actor);
            var selection=new ResourcePolicySupport(this,jdbc).resolve(actor,examId,expectedExamVersion,combinationId,substitutions,serviceStart,versions);
            return withAssignableResources(actor,tenantId,selection.resources(),sql->businessWrite.apply(sql,selection));
        });
    }

    // D-M02-16. Draft catalog versions and published immutable rules are separate authority facts.
    public record RuleSnapshot(UUID id,UUID examItemId,long sourceVersion,int formatVersion,String payload,String digest,
        UUID publishedBy,Instant effectiveAt,String changeReason) {}
    public record OrderItemInput(UUID id,UUID examItemId,List<UUID> prerequisiteItemIds) {}
    public record OrderDependency(UUID prerequisiteItemId,int minGapSeconds) {}
    public record OrderItem(UUID id,UUID examItemId,RuleSnapshot rule,List<OrderDependency> prerequisites) {}
    public record ExamOrder(UUID id,UUID tenantId,UUID patientId,UUID createdBy,Instant createdAt,long revision,
        UUID revisedBy,Instant revisedAt,boolean currentRules,List<OrderItem> items) {}
    public record OrderRuleExpectation(UUID itemId,UUID ruleRef,String ruleDigest) {}
    private <T> T orderAuthority(Actor actor,UUID tenantId,java.util.function.Function<ExamOrderSupport,T> work){
        if(!actor.tenantId().equals(tenantId))throw new Denied();
        return tx.execute(status->{lockAuthority(actor);return work.apply(new ExamOrderSupport(this,jdbc));});
    }
    public RuleSnapshot publishExamRule(Actor actor,UUID tenantId,UUID exam,long expectedVersion,String reason){
        return orderAuthority(actor,tenantId,s->s.publish(actor,exam,expectedVersion,reason));
    }
    public List<RuleSnapshot> examRuleHistory(Actor actor,UUID tenantId,UUID exam,int limit,int offset){
        return orderAuthority(actor,tenantId,s->s.history(actor,exam,limit,offset));
    }
    public RuleSnapshot examRule(Actor actor,UUID tenantId,UUID ref){
        return orderAuthority(actor,tenantId,s->s.rule(actor,ref));
    }
    public ExamOrder createExamOrder(Actor actor,UUID tenantId,UUID orderId,UUID patient,List<OrderItemInput> items){
        return orderAuthority(actor,tenantId,s->s.create(actor,orderId,patient,items));
    }
    public ExamOrder examOrder(Actor actor,UUID tenantId,UUID order,Long revision){
        return orderAuthority(actor,tenantId,s->s.read(actor,order,revision));
    }
    public ExamOrder refreshExamOrderRules(Actor actor,UUID tenantId,UUID order,long expectedRevision,List<OrderItemInput> items){
        return orderAuthority(actor,tenantId,s->s.refresh(actor,order,expectedRevision,items));
    }
    private <T> T orderConsumer(Actor actor,UUID tenantId,UUID order,java.util.function.Function<ExamOrderSupport,T> work){
        if(!actor.tenantId().equals(tenantId))throw new Denied();
        return tx.execute(status->{
            var identity=lockSessionIdentity(actor); // Reuse A's trusted, transaction-locked identity; never forge an ADMIN actor.
            if(!identity.roles().contains("ADMIN") && !identity.roles().contains("PATIENT"))throw new Denied();
            var support=new ExamOrderSupport(this,jdbc);
            var current=support.read(actor,order,null);
            if(!identity.roles().contains("ADMIN") && !current.patientId().equals(identity.patientId()))throw new Denied();
            return work.apply(support);
        });
    }
    /** Joins the same DataSource transaction, tenant -> authority -> order lock order. Never commits independently.
     * Validates the COMPLETE order/revision/ref/digest set for a new commitment; confirmed historical facts use their stored revision.
     * ADMIN or the order's authenticated PATIENT only; management HTTP stays ADMIN. A must additionally check
     * Plan consent, dependency times, quota, actual conflicts, effective appointment/item status and idempotency. */
    public <T> T withExamOrderRules(Actor actor,UUID tenantId,UUID order,long expectedRevision,List<OrderRuleExpectation> expectations,
        java.util.function.BiFunction<JdbcTemplate,ExamOrder,T> businessWrite){
        if(businessWrite==null)throw new IllegalArgumentException();
        return orderConsumer(actor,tenantId,order,s->businessWrite.apply(jdbc,s.check(actor,order,expectedRevision,expectations)));
    }
    /** Resolves frozen published requirements/policy/offsets, while rechecking CURRENT resource capabilities, qualifications and safety. */
    public <T> T withOrderResourceCombination(Actor actor,UUID tenantId,UUID order,long expectedRevision,List<OrderRuleExpectation> expectations,
        UUID itemId,UUID combination,List<ResourceSubstitution> substitutions,Instant start,List<ResourceVersion> versions,
        java.util.function.BiFunction<JdbcTemplate,ResolvedResourceSelection,T> businessWrite){
        if(businessWrite==null)throw new IllegalArgumentException();
        return orderConsumer(actor,tenantId,order,s->{
            var checked=s.check(actor,order,expectedRevision,expectations);
            var item=checked.items().stream().filter(i->i.id().equals(itemId)).findFirst().orElseThrow(NotFound::new);
            var selection=s.resolve(actor,item,combination,substitutions,start,versions);
            return withCheckedResources(actor,selection.resources(),sql->businessWrite.apply(sql,selection));
        });
    }

    // D-M02-17 management remains ADMIN; none of these definitions is an available balance.
    private <T> T configurationAuthority(Actor actor,UUID tenant,java.util.function.Function<BookingResourceSupport,T> work){
        if(!actor.tenantId().equals(tenant))throw new Denied();
        return tx.execute(status->{lockAuthority(actor);return work.apply(new BookingResourceSupport(this,jdbc));});
    }
    public BookingPolicy bookingPolicy(Actor a,UUID tenant,UUID exam){return configurationAuthority(a,tenant,s->s.policy(a,exam));}
    public BookingPolicy replaceBookingPolicy(Actor a,UUID tenant,UUID exam,long version,BookingRules rules){return configurationAuthority(a,tenant,s->s.replace(a,exam,version,rules));}
    public ResourceCapacity resourceCapacity(Actor a,UUID tenant,CalendarResourceKind kind,UUID resource){
        return configurationAuthority(a,tenant,s->s.capacity(a,kind,resource,lockCalendarResource(a,kind,resource,false)));
    }
    public ResourceCapacity increaseResourceCapacity(Actor a,UUID tenant,CalendarResourceKind kind,UUID resource,long version,int count){
        return configurationAuthority(a,tenant,s->{long current=lockCalendarResource(a,kind,resource,false);if(current!=version)throw new Conflict();
            s.increaseCapacity(a,kind,resource,count,current);
            jdbc.update("UPDATE "+calendarResourceTable(kind)+" SET version=version+1 WHERE tenant_id=? AND id=?",tenant,resource);
            return s.capacity(a,kind,resource,current+1);});
    }
    public Consumable createConsumable(Actor a,UUID tenant,UUID id,UUID department,String code,String name,String unit,int quantity){return configurationAuthority(a,tenant,s->s.create(a,id,department,code,name,unit,quantity));}
    public Consumable consumable(Actor a,UUID tenant,UUID id){return configurationAuthority(a,tenant,s->s.consumable(a,id));}
    public ExamConsumables examConsumables(Actor a,UUID tenant,UUID exam){return configurationAuthority(a,tenant,s->s.consumables(a,exam));}
    public ExamConsumables replaceExamConsumables(Actor a,UUID tenant,UUID exam,long version,List<ConsumableNeed> needs){return configurationAuthority(a,tenant,s->s.replaceConsumables(a,exam,version,needs));}
    public QuotaDefinition resourceQuota(Actor a,UUID tenant,QuotaResourceKind kind,UUID resource,java.time.LocalDate day){
        return configurationAuthority(a,tenant,s->{if(kind==QuotaResourceKind.CONSUMABLE)s.consumable(a,resource);else lockCalendarResource(a,CalendarResourceKind.valueOf(kind.name()),resource,false);return s.quota(a,kind,resource,day);});
    }
    public QuotaDefinition putResourceQuota(Actor a,UUID tenant,QuotaResourceKind kind,UUID resource,java.time.LocalDate day,String zone,int general,int reserved,long expected){
        return configurationAuthority(a,tenant,s->{if(kind!=QuotaResourceKind.CONSUMABLE)lockCalendarResource(a,CalendarResourceKind.valueOf(kind.name()),resource,false);return s.putQuota(a,kind,resource,day,zone,general,reserved,expected);});
    }
    /** Final configuration gate for A's new booking transaction. A MUST debit quotas/stock and create allocations in this callback.
     * No counter or booking is created by this method. One unit per selected physical resource; parent safety applies to every unit. */
    public <T> T withOrderBookingConfiguration(Actor a,UUID tenant,UUID order,long revision,List<OrderRuleExpectation> refs,UUID itemId,
        UUID combination,List<ResourceSubstitution> substitutions,Instant start,List<ResourceVersion> versions,List<ResourceUnitChoice> units,
        List<QuotaExpectation> quotas,java.util.function.BiFunction<JdbcTemplate,BookingConfiguration,T> businessWrite){
        if(businessWrite==null)throw new IllegalArgumentException();
        return withOrderResourceCombination(a,tenant,order,revision,refs,itemId,combination,substitutions,start,versions,(sql,selection)->{
            var support=new BookingResourceSupport(this,jdbc);
            var item=new ExamOrderSupport(this,jdbc).read(a,order,null).items().stream().filter(i->i.id().equals(itemId)).findFirst().orElseThrow(NotFound::new);
            var rules=support.frozenRules(a,item.rule().id());
            support.checkUnits(a,selection,units);
            var needs=support.frozenConsumables(a,item.rule().id());
            var definitions=support.checkQuotas(a,selection,needs,quotas,java.time.ZoneId.of(rules.zoneId()));
            Instant now=jdbc.queryForObject("SELECT clock_timestamp()",java.sql.Timestamp.class).toInstant();
            BookingResourceSupport.validateAction(rules,BookingAction.BOOK,start,now);
            return businessWrite.apply(sql,new BookingConfiguration(now,rules,List.copyOf(units),List.copyOf(needs),definitions));
        });
    }
    /** A must bind historical revision/ref and original start to its actual appointment; this is policy validation, not cancellation.
     * CANCEL/RESCHEDULE_FROM may consume historical bindings; new bookings/target slots must use the current order revision. */
    public <T> T withOrderPolicyAction(Actor a,UUID tenant,UUID order,long revision,UUID itemId,UUID ruleRef,String digest,
        BookingAction action,Instant serviceStart,java.util.function.BiFunction<JdbcTemplate,BookingRules,T> businessWrite){
        if(action==null || businessWrite==null)throw new IllegalArgumentException();
        return orderConsumer(a,tenant,order,s->{
            var o=s.read(a,order,revision);
            if(action!=BookingAction.CANCEL && action!=BookingAction.RESCHEDULE_FROM && !o.currentRules())throw new Conflict();
            var item=o.items().stream().filter(i->i.id().equals(itemId)).findFirst().orElseThrow(NotFound::new);
            if(!item.rule().id().equals(ruleRef) || !item.rule().digest().equals(digest))throw new Conflict();
            var rules=new BookingResourceSupport(this,jdbc).frozenRules(a,ruleRef);
            BookingResourceSupport.validateAction(rules,action,serviceStart,jdbc.queryForObject("SELECT clock_timestamp()",java.sql.Timestamp.class).toInstant());
            return businessWrite.apply(jdbc,rules);
        });
    }

    /**
     * D-M03-01 r3 Phase II internal transaction hooks (ADR-002 limited decision ACCEPTED).
     * Never registered as production HTTP booking endpoints.
     */
    public record PatientHoldContext(JdbcTemplate jdbc, Self identity) {}
    public record ExamStaffContext(JdbcTemplate jdbc, Self identity, UUID staffResourceId) {}
    public record ResolvedItemHoldConfig(ResolvedResourceSelection selection, BookingConfiguration configuration) {}

    public <T> T withExamStaffTransaction(Actor actor, UUID tenantId,
            java.util.function.Function<ExamStaffContext, T> work) {
        if (actor == null || tenantId == null || work == null) throw new IllegalArgumentException();
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("exam staff transaction must own its root READ COMMITTED transaction");
        }
        return tx.execute(status -> {
            var identity = lockSessionIdentity(actor);
            if (!identity.roles().contains("EXAM_STAFF") || identity.staffId() == null || identity.departmentId() == null) {
                throw new Denied();
            }
            var resIds = jdbc.query("SELECT id FROM staff_resource WHERE tenant_id=? AND staff_id=?",
                (r, n) -> r.getObject(1, UUID.class), tenantId, identity.staffId());
            if (resIds.isEmpty()) throw new Denied();
            return work.apply(new ExamStaffContext(jdbc, identity, resIds.getFirst()));
        });
    }

    public <T> T withPatientHoldTransaction(Actor actor, UUID tenantId,
            java.util.function.Function<PatientHoldContext, T> work) {
        if (actor == null || tenantId == null || work == null) throw new IllegalArgumentException();
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("patient hold transaction must own its root READ COMMITTED transaction");
        }
        try {return tx.execute(status -> {
            var identity = lockSessionIdentity(actor);
            if (!identity.roles().contains("PATIENT") || identity.patientId() == null) throw new Denied();
            return work.apply(new PatientHoldContext(jdbc, identity));
        });}catch(RuntimeException failure){
            boolean unknown=failure instanceof org.springframework.transaction.TransactionException||failure instanceof org.springframework.dao.DataAccessResourceFailureException;
            com.medslot.infrastructure.observation.Observation.emit(com.medslot.infrastructure.observation.Observation.Operation.BOOKING,com.medslot.infrastructure.observation.Observation.Stage.RESULT,unknown?com.medslot.infrastructure.observation.Observation.Outcome.UNKNOWN:com.medslot.infrastructure.observation.Observation.Outcome.REJECTED,failure instanceof Denied?com.medslot.infrastructure.observation.Observation.Reason.DENIED:unknown?com.medslot.infrastructure.observation.Observation.Reason.UNAVAILABLE:com.medslot.infrastructure.observation.Observation.Reason.BUSINESS,System.nanoTime(),null);
            throw failure;
        }
    }

    public ExamOrder checkOrderRulesInTx(Actor actor, UUID orderId, long expectedRevision, List<OrderRuleExpectation> expectations) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("requires active hold transaction");
        }
        return new ExamOrderSupport(this, jdbc).check(actor, orderId, expectedRevision, expectations);
    }

    public ResolvedItemHoldConfig resolveOrderItemInTx(Actor actor, OrderItem item, UUID combination,
            List<ResourceSubstitution> substitutions, Instant start, List<ResourceVersion> versions,
            List<ResourceUnitChoice> units, List<QuotaExpectation> quotas) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("requires active hold transaction");
        }
        var selection = new ExamOrderSupport(this, jdbc).resolve(actor, item, combination, substitutions, start, versions);
        return withCheckedResources(actor, selection.resources(), sql -> {
            var support = new BookingResourceSupport(this, jdbc);
            var rules = support.frozenRules(actor, item.rule().id());
            support.checkUnits(actor, selection, units);
            var needs = support.frozenConsumables(actor, item.rule().id());
            var definitions = support.checkQuotas(actor, selection, needs, quotas, java.time.ZoneId.of(rules.zoneId()));
            Instant now = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class).toInstant();
            BookingResourceSupport.validateAction(rules, BookingAction.BOOK, start, now);
            return new ResolvedItemHoldConfig(selection, new BookingConfiguration(now, rules, List.copyOf(units), List.copyOf(needs), definitions));
        });
    }

    public static void validateBookingActionInTx(BookingRules rules, BookingAction action, Instant start, Instant now) {
        BookingResourceSupport.validateAction(rules, action, start, now);
    }

    public record OperatorContext(JdbcTemplate jdbc, Self identity, UUID departmentId) {}
    public record NotificationAdminContext(JdbcTemplate jdbc,Self identity) {}
    /** D-M09-02: existing ADMIN authority, rechecked under the existing session/tenant root locks. */
    public <T> T withNotificationAdminTransaction(Actor actor,UUID tenantId,java.util.function.Function<NotificationAdminContext,T> work) {
        if(actor==null || !actor.tenantId().equals(tenantId))throw new Denied();
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("notification admin transaction owns its root");
        return tx.execute(st->{
            Self self=lockSessionIdentity(actor);
            if(!self.roles().contains("ADMIN"))throw new Denied();
            return work.apply(new NotificationAdminContext(jdbc,self));
        });
    }
    public record IncidentReportContext(JdbcTemplate jdbc, Self identity, UUID departmentId, boolean isOperator, UUID staffResourceId) {}

    /**
     * D-M07-01: Authoritative root transaction for OPERATOR role (explicitly granted to active staff, dept-scoped).
     * ADMIN does NOT automatically receive OPERATOR permission.
     */
    public <T> T withOperatorTransaction(Actor actor, UUID tenantId, java.util.function.Function<OperatorContext, T> work) {
        if (actor == null || tenantId == null || work == null) throw new IllegalArgumentException();
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("operator transaction must own its root READ COMMITTED transaction");
        }
        return tx.execute(status -> {
            var identity = lockSessionIdentity(actor);
            if (!identity.roles().contains("OPERATOR") || identity.staffId() == null || identity.departmentId() == null) {
                throw new Denied();
            }
            return work.apply(new OperatorContext(jdbc, identity, identity.departmentId()));
        });
    }

    /**
     * D-M07-01: Authoritative root transaction for POST /incidents (OPERATOR or scoped EXAM_STAFF).
     */
    public <T> T withIncidentReportTransaction(Actor actor, UUID tenantId, java.util.function.Function<IncidentReportContext, T> work) {
        if (actor == null || tenantId == null || work == null) throw new IllegalArgumentException();
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("incident report transaction must own its root READ COMMITTED transaction");
        }
        return tx.execute(status -> {
            var identity = lockSessionIdentity(actor);
            boolean isOp = identity.roles().contains("OPERATOR");
            boolean isStaff = identity.roles().contains("EXAM_STAFF");
            if ((!isOp && !isStaff) || identity.staffId() == null || identity.departmentId() == null) {
                throw new Denied();
            }
            UUID srId = null;
            if (isStaff) {
                var resIds = jdbc.query("SELECT id FROM staff_resource WHERE tenant_id=? AND staff_id=?",
                    (r, n) -> r.getObject(1, UUID.class), tenantId, identity.staffId());
                if (!resIds.isEmpty()) srId = resIds.getFirst();
            }
            return work.apply(new IncidentReportContext(jdbc, identity, identity.departmentId(), isOp, srId));
        });
    }

    public <T> T withSystemTenantTransaction(UUID tenantId, java.util.function.Function<JdbcTemplate, T> work) {
        if (tenantId == null || work == null) throw new IllegalArgumentException();
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("system expiry transaction must own its short transaction");
        }
        return tx.execute(status -> {
            var locked = jdbc.query("SELECT id FROM tenant WHERE id=? FOR UPDATE", (r, n) -> r.getObject(1, UUID.class), tenantId);
            if (locked.isEmpty()) throw new NotFound();
            return work.apply(jdbc);
        });
    }

    /**
     * D-M05-01 §2: Authoritative server-side transaction for waitlist worker on behalf of a registered PATIENT principal.
     * Acquires tenant root lock FOR UPDATE, locks principal row, and re-verifies tenant active, principal active,
     * PATIENT role, and exact patient_id binding WITHOUT requiring an active HTTP auth_session or forging tokens.
     */
    public <T> T withAuthorizedWaitlistPrincipalTransaction(
        UUID tenantId, UUID principalId, UUID expectedPatientId,
        java.util.function.Function<PatientHoldContext, T> work
    ) {
        if (tenantId == null || principalId == null || expectedPatientId == null || work == null) {
            throw new IllegalArgumentException();
        }
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("waitlist principal transaction must own its root READ COMMITTED transaction");
        }
        return tx.execute(status -> {
            var tenants = jdbc.query("SELECT active FROM tenant WHERE id=? FOR UPDATE",
                (r, n) -> r.getBoolean(1), tenantId);
            if (tenants.isEmpty() || !tenants.getFirst()) throw new Denied();
            var rows = jdbc.queryForList("""
                SELECT p.id, p.tenant_id, p.staff_id, p.patient_id, p.active
                FROM principal p
                WHERE p.tenant_id = ? AND p.id = ?
                FOR UPDATE
                """, tenantId, principalId);
            if (rows.isEmpty()) throw new Denied();
            var row = rows.getFirst();
            if (!Boolean.TRUE.equals(row.get("active"))) throw new Denied();
            UUID boundPatient = (UUID) row.get("patient_id");
            if (!expectedPatientId.equals(boundPatient)) throw new Denied();
            var roles = roles(tenantId, principalId);
            if (!roles.contains("PATIENT")) throw new Denied();
            var self = new Self(principalId, tenantId, (UUID) row.get("staff_id"), null, boundPatient, roles);
            return work.apply(new PatientHoldContext(jdbc, self));
        });
    }

    /**
     * D-M05-01 §2: Read-only REPEATABLE READ snapshot for waitlist worker evaluating a registered PATIENT's order
     * without requiring an active HTTP session, while strictly verifying principal/tenant active, PATIENT role,
     * patient_id binding, and order ownership inside the snapshot.
     */
    public <T> T withAuthorizedWaitlistPrincipalSnapshot(
        UUID tenantId, UUID principalId, UUID expectedPatientId, UUID orderId,
        java.util.function.Function<PatientSnapshotContext, T> work
    ) {
        if (tenantId == null || principalId == null || expectedPatientId == null || orderId == null || work == null) {
            throw new IllegalArgumentException();
        }
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
            || org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("read-only snapshot must own its transaction");
        }
        long startNanos = System.nanoTime();
        long deadlineNanos = Math.addExact(startNanos, java.time.Duration.ofSeconds(5).toNanos());
        java.sql.Connection connection = null;
        try {
            var opened = dataSource.getConnection();
            connection = opened;
            opened.setAutoCommit(false);
            try (var st = opened.createStatement()) {
                st.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
                st.execute("SET LOCAL statement_timeout = '3000ms'");
            }
            Instant asOf;
            try (var st = opened.createStatement();
                 var rs = st.executeQuery("SELECT current_setting('transaction_isolation'), current_setting('transaction_read_only'), transaction_timestamp()")) {
                if (!rs.next() || !"repeatable read".equals(rs.getString(1)) || !"on".equals(rs.getString(2))) {
                    throw new SnapshotUnavailable(new IllegalStateException("snapshot isolation verification failed"));
                }
                asOf = rs.getObject(3, java.sql.Timestamp.class).toInstant();
            }
            try (var ps = opened.prepareStatement("""
                SELECT p.patient_id,
                  EXISTS (SELECT 1 FROM principal_role r
                          WHERE r.tenant_id=p.tenant_id AND r.principal_id=p.id AND r.role='PATIENT') AS is_patient
                FROM principal p JOIN tenant t ON t.id=p.tenant_id
                WHERE p.id=? AND p.tenant_id=? AND p.active AND t.active
                """)) {
                ps.setObject(1, principalId);
                ps.setObject(2, tenantId);
                try (var rs = ps.executeQuery()) {
                    if (!rs.next() || !rs.getBoolean("is_patient")
                        || !expectedPatientId.equals(rs.getObject("patient_id", UUID.class))) {
                        throw new Denied();
                    }
                }
            }
            try (var ps = opened.prepareStatement("SELECT 1 FROM exam_order WHERE tenant_id=? AND id=? AND patient_id=?")) {
                ps.setObject(1, tenantId);
                ps.setObject(2, orderId);
                ps.setObject(3, expectedPatientId);
                try (var rs = ps.executeQuery()) {
                    if (!rs.next()) throw new NotFound();
                }
            }
            Actor workerActor = new Actor(principalId, tenantId, null);
            var single = new org.springframework.jdbc.datasource.SingleConnectionDataSource(opened, true);
            var snapshotJdbc = new JdbcTemplate(single);
            var context = new PatientSnapshotContext() {
                public JdbcTemplate jdbc() { return snapshotJdbc; }
                public java.sql.Connection connection() { return opened; }
                public Instant asOf() { return asOf; }
                public Actor actor() { return workerActor; }
                public UUID tenantId() { return tenantId; }
                public UUID patientId() { return expectedPatientId; }
                public UUID orderId() { return orderId; }
                public long deadlineNanos() { return deadlineNanos; }
                public long remainingNanos() { return Math.max(0L, deadlineNanos - System.nanoTime()); }
            };
            return work.apply(context);
        } catch (Denied | NotFound | SnapshotUnavailable e) {
            throw e;
        } catch (java.sql.SQLException e) {
            throw new SnapshotUnavailable(e);
        } finally {
            if (connection != null) {
                try { connection.rollback(); } catch (java.sql.SQLException ignored) {}
                try { connection.setAutoCommit(true); } catch (java.sql.SQLException ignored) {}
                try { connection.close(); } catch (java.sql.SQLException ignored) {}
            }
        }
    }

    /**
     * D-M03-01 read-only availability snapshot entry. It must own a fresh connection with explicit
     * REPEATABLE READ + READ ONLY; joining an existing Spring transaction or silently downgrading is rejected.
     * No tenant/resource write locks are taken. Trusted identity, ADMIN role and transaction_timestamp are
     * fixed on the same connection before the callback runs.
     */
    private volatile com.medslot.infrastructure.overload.HighCostAdmission admission = new com.medslot.infrastructure.overload.HighCostAdmission();
    public com.medslot.infrastructure.overload.HighCostAdmission admission() { return admission; }
    public void configureAdmission(com.medslot.infrastructure.overload.HighCostAdmission admission) { this.admission=java.util.Objects.requireNonNull(admission); }
    private final com.medslot.infrastructure.observation.Observation observation;
    public com.medslot.infrastructure.observation.Observation observation(){return observation;}
    public DataSource dataSource() { return dataSource; }

    public interface ReadOnlySnapshotContext {
        JdbcTemplate jdbc();
        java.sql.Connection connection();
        Instant asOf();
        Actor actor();
        default UUID tenantId() { return actor().tenantId(); }
        long deadlineNanos();
    }

    public interface PatientSnapshotContext extends ReadOnlySnapshotContext {
        UUID patientId();
        UUID orderId();
    }
    public static final class SnapshotUnavailable extends RuntimeException {
        public SnapshotUnavailable(Throwable cause) { super("read-only snapshot unavailable", cause); }
    }
    public static final class SnapshotDeadlineExceeded extends RuntimeException {
        public SnapshotDeadlineExceeded() { super("read-only snapshot deadline exceeded"); }
    }
    /** Thrown when the highest published source_version has effective_at > clock_timestamp() even after one in-tx re-sample. */
    public static final class ClockUncertain extends RuntimeException {
        private final long sourceVersion;
        private final Instant effectiveAt;
        private final Instant sampledAt;
        private final long diffMicros;
        public ClockUncertain(long sourceVersion, Instant effectiveAt, Instant sampledAt, String phase) {
            super("rule effective_at ahead of database clock_timestamp() in " + phase
                + " (sourceVersion=" + sourceVersion + ", effectiveAt=" + effectiveAt
                + ", sampledAt=" + sampledAt + ", diffMicros=" + java.time.Duration.between(sampledAt, effectiveAt).toNanos() / 1000L + ")");
            this.sourceVersion = sourceVersion;
            this.effectiveAt = effectiveAt;
            this.sampledAt = sampledAt;
            this.diffMicros = java.time.Duration.between(sampledAt, effectiveAt).toNanos() / 1000L;
        }
        public long sourceVersion() { return sourceVersion; }
        public Instant effectiveAt() { return effectiveAt; }
        public Instant sampledAt() { return sampledAt; }
        public long diffMicros() { return diffMicros; }
    }
    public <T> T withReadOnlySnapshot(Actor actor, UUID tenantId,
        java.util.function.Function<ReadOnlySnapshotContext,T> work) {
        return withReadOnlySnapshot(actor, tenantId, java.time.Duration.ofSeconds(3), java.time.Duration.ofSeconds(5), work);
    }

    /**
     * Independent PATIENT-self REPEATABLE READ + READ ONLY snapshot (D-M04-01A §3).
     * Never relaxes ADMIN-only withReadOnlySnapshot; narrows the very first object query by (tenantId, patientId, orderId).
     */
    public <T> T withPatientReadOnlySnapshot(Actor actor, UUID tenantId, UUID orderId,
        java.util.function.Function<PatientSnapshotContext, T> work) {
        return withPatientReadOnlySnapshot(actor, tenantId, orderId,
            java.time.Duration.ofSeconds(3), java.time.Duration.ofSeconds(5), work);
    }

    public <T> T withPatientReadOnlySnapshot(Actor actor, UUID tenantId, UUID orderId,
        java.time.Duration statementTimeout, java.time.Duration transactionTimeout,
        java.util.function.Function<PatientSnapshotContext, T> work) {
        if (actor == null || tenantId == null || orderId == null || work == null
            || statementTimeout == null || transactionTimeout == null
            || statementTimeout.isZero() || statementTimeout.isNegative()
            || transactionTimeout.isZero() || transactionTimeout.isNegative()) throw new IllegalArgumentException();
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
            || org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("read-only snapshot must own its transaction");
        }
        long startNanos = System.nanoTime();
        long deadlineNanos;
        try { deadlineNanos = Math.addExact(startNanos, transactionTimeout.toNanos()); }
        catch (ArithmeticException overflow) { deadlineNanos = Long.MAX_VALUE; }
        String statementMillis = Long.toString(Math.max(1L, statementTimeout.toMillis()));
        String transactionMillis = Long.toString(Math.max(1L, transactionTimeout.toMillis()));
        java.sql.Connection connection = null;
        try {
            final java.sql.Connection opened = dataSource.getConnection();
            connection = opened;
            opened.setAutoCommit(false);
            try (var statement = opened.createStatement()) {
                statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
                statement.execute("SET LOCAL statement_timeout = '" + statementMillis + "ms'");
            }
            var optionalSavepoint = opened.setSavepoint();
            try (var statement = opened.createStatement()) {
                statement.execute("SET LOCAL transaction_timeout = '" + transactionMillis + "ms'");
                opened.releaseSavepoint(optionalSavepoint);
            } catch (java.sql.SQLException ignored) {
                opened.rollback(optionalSavepoint);
            }
            Instant asOf;
            try (var statement = opened.createStatement();
                 var rs = statement.executeQuery("SELECT current_setting('transaction_isolation'), current_setting('transaction_read_only'), transaction_timestamp()")) {
                if (!rs.next()) throw new SnapshotUnavailable(new IllegalStateException("missing snapshot settings"));
                if (!"repeatable read".equals(rs.getString(1)) || !"on".equals(rs.getString(2))) {
                    throw new SnapshotUnavailable(new IllegalStateException("snapshot isolation/read-only verification failed"));
                }
                asOf = rs.getObject(3, java.sql.Timestamp.class).toInstant();
            }
            UUID verifiedPatientId;
            try (var ps = opened.prepareStatement("""
                SELECT p.patient_id,
                  EXISTS (SELECT 1 FROM principal_role r
                          WHERE r.tenant_id=p.tenant_id AND r.principal_id=p.id AND r.role='PATIENT') AS is_patient
                FROM principal p JOIN tenant t ON t.id=p.tenant_id
                JOIN auth_session s ON s.tenant_id=p.tenant_id AND s.principal_id=p.id
                WHERE p.id=? AND p.tenant_id=? AND s.token_hash=? AND p.active AND t.active
                  AND s.revoked_at IS NULL AND s.expires_at>clock_timestamp()
                """)) {
                ps.setObject(1, actor.id());
                ps.setObject(2, actor.tenantId());
                ps.setString(3, actor.sessionHash());
                try (var rs = ps.executeQuery()) {
                    if (!rs.next() || !rs.getBoolean("is_patient")) throw new Denied();
                    verifiedPatientId = rs.getObject("patient_id", UUID.class);
                    if (verifiedPatientId == null) throw new Denied();
                }
            }
            // Narrow the very first object query strictly by (tenant_id, order_id, verifiedPatientId) -> 404 for non-owned/missing!
            try (var ps = opened.prepareStatement(
                "SELECT 1 FROM exam_order WHERE tenant_id=? AND id=? AND patient_id=?")) {
                ps.setObject(1, tenantId);
                ps.setObject(2, orderId);
                ps.setObject(3, verifiedPatientId);
                try (var rs = ps.executeQuery()) {
                    if (!rs.next()) throw new NotFound();
                }
            }
            final Instant snapshotAsOf = asOf;
            final long snapshotDeadlineNanos = deadlineNanos;
            final UUID selfPatientId = verifiedPatientId;
            var single = new org.springframework.jdbc.datasource.SingleConnectionDataSource(opened, true);
            var snapshotJdbc = new JdbcTemplate(single);
            var context = new PatientSnapshotContext() {
                public JdbcTemplate jdbc() { return snapshotJdbc; }
                public java.sql.Connection connection() { return opened; }
                public Instant asOf() { return snapshotAsOf; }
                public Actor actor() { return actor; }
                public long deadlineNanos() { return snapshotDeadlineNanos; }
                public UUID patientId() { return selfPatientId; }
                public UUID orderId() { return orderId; }
            };
            if (System.nanoTime() > snapshotDeadlineNanos) throw new SnapshotDeadlineExceeded();
            T result = work.apply(context);
            if (System.nanoTime() > snapshotDeadlineNanos) throw new SnapshotDeadlineExceeded();
            opened.rollback();
            return result;
        } catch (java.sql.SQLException | org.springframework.dao.DataAccessException failure) {
            rollbackQuietly(connection);
            throw new SnapshotUnavailable(failure);
        } catch (RuntimeException failure) {
            rollbackQuietly(connection);
            throw failure;
        } finally {
            if (connection != null) { try { connection.close(); } catch (Exception ignored) {} }
        }
    }
    public <T> T withReadOnlySnapshot(Actor actor, UUID tenantId, java.time.Duration statementTimeout,
        java.time.Duration transactionTimeout, java.util.function.Function<ReadOnlySnapshotContext,T> work) {
        if (actor == null || tenantId == null || work == null || statementTimeout == null || transactionTimeout == null
            || statementTimeout.isZero() || statementTimeout.isNegative()
            || transactionTimeout.isZero() || transactionTimeout.isNegative()) throw new IllegalArgumentException();
        if (!actor.tenantId().equals(tenantId)) throw new Denied();
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
            || org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("read-only snapshot must own its transaction");
        }
        long startNanos = System.nanoTime();
        long deadlineNanos;
        try { deadlineNanos = Math.addExact(startNanos, transactionTimeout.toNanos()); }
        catch (ArithmeticException overflow) { deadlineNanos = Long.MAX_VALUE; }
        String statementMillis = Long.toString(Math.max(1L, statementTimeout.toMillis()));
        String transactionMillis = Long.toString(Math.max(1L, transactionTimeout.toMillis()));
        java.sql.Connection connection = null;
        try {
            final java.sql.Connection opened = dataSource.getConnection();
            connection = opened;
            opened.setAutoCommit(false);
            try (var statement = opened.createStatement()) {
                statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
                statement.execute("SET LOCAL statement_timeout = '" + statementMillis + "ms'");
            }
            var optionalSavepoint = opened.setSavepoint();
            try (var statement = opened.createStatement()) {
                statement.execute("SET LOCAL transaction_timeout = '" + transactionMillis + "ms'");
                opened.releaseSavepoint(optionalSavepoint);
            } catch (java.sql.SQLException ignored) {
                // PostgreSQL versions without transaction_timeout still get statement_timeout and the Java deadline.
                opened.rollback(optionalSavepoint);
            }
            Instant asOf;
            try (var statement = opened.createStatement();
                 var rs = statement.executeQuery("SELECT current_setting('transaction_isolation'), current_setting('transaction_read_only'), transaction_timestamp()")) {
                if (!rs.next()) throw new SnapshotUnavailable(new IllegalStateException("missing snapshot settings"));
                if (!"repeatable read".equals(rs.getString(1)) || !"on".equals(rs.getString(2))) {
                    throw new SnapshotUnavailable(new IllegalStateException("snapshot isolation/read-only verification failed"));
                }
                asOf = rs.getObject(3, java.sql.Timestamp.class).toInstant();
            }
            try (var ps = opened.prepareStatement("""
                SELECT p.id,p.tenant_id,p.staff_id,p.patient_id,f.department_id,
                  EXISTS (SELECT 1 FROM principal_role r
                          WHERE r.tenant_id=p.tenant_id AND r.principal_id=p.id AND r.role='ADMIN') AS admin
                FROM principal p JOIN tenant t ON t.id=p.tenant_id
                JOIN auth_session s ON s.tenant_id=p.tenant_id AND s.principal_id=p.id
                LEFT JOIN staff_member f ON f.tenant_id=p.tenant_id AND f.id=p.staff_id
                WHERE p.id=? AND p.tenant_id=? AND s.token_hash=? AND p.active AND t.active
                  AND s.revoked_at IS NULL AND s.expires_at>clock_timestamp()
                  AND (p.staff_id IS NULL OR f.active)
                """)) {
                ps.setObject(1, actor.id());
                ps.setObject(2, actor.tenantId());
                ps.setString(3, actor.sessionHash());
                try (var rs = ps.executeQuery()) {
                    if (!rs.next() || !rs.getBoolean("admin")) throw new Denied();
                }
            }
            final Instant snapshotAsOf = asOf;
            final long snapshotDeadlineNanos = deadlineNanos;
            var single = new org.springframework.jdbc.datasource.SingleConnectionDataSource(opened, true);
            var snapshotJdbc = new JdbcTemplate(single);
            var context = new ReadOnlySnapshotContext() {
                public JdbcTemplate jdbc() { return snapshotJdbc; }
                public java.sql.Connection connection() { return opened; }
                public Instant asOf() { return snapshotAsOf; }
                public Actor actor() { return actor; }
                public long deadlineNanos() { return snapshotDeadlineNanos; }
            };
            if (System.nanoTime() > snapshotDeadlineNanos) throw new SnapshotDeadlineExceeded();
            T result = work.apply(context);
            if (System.nanoTime() > snapshotDeadlineNanos) throw new SnapshotDeadlineExceeded();
            opened.rollback();
            return result;
        } catch (java.sql.SQLException | org.springframework.dao.DataAccessException failure) {
            rollbackQuietly(connection);
            throw new SnapshotUnavailable(failure);
        } catch (RuntimeException failure) {
            rollbackQuietly(connection);
            throw failure;
        } finally {
            if (connection != null) {
                try { if (!connection.getAutoCommit()) connection.rollback(); } catch (java.sql.SQLException ignored) {}
                try { connection.close(); } catch (java.sql.SQLException ignored) {}
            }
        }
    }
    private static void rollbackQuietly(java.sql.Connection connection) {
        if (connection == null) return;
        try { if (!connection.getAutoCommit()) connection.rollback(); } catch (java.sql.SQLException ignored) {}
    }

    public void logout(String token) {
        var actor=authenticate(token);
        tx.execute(status->{
            lockSessionIdentity(actor);
            jdbc.update("UPDATE auth_session SET revoked_at=clock_timestamp() WHERE token_hash=? AND revoked_at IS NULL",actor.sessionHash());
            audit(actor.tenantId(),tenantKey(actor.tenantId()),actor.id(),actor.id(),"LOGOUT_SUCCEEDED","SUCCESS",null);
            return null;
        });
    }
    public static String digest(String token) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException e) {throw new IllegalStateException(e);}
    }
}

