package com.medslot.infrastructure.identity;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

public final class IdentityService {
    public record Tenant(UUID id, String key, String name, long version) {}
    public record Actor(UUID id, UUID tenantId, String sessionHash) {}
    public record Login(String token, long expiresInSeconds) {}
    public record Department(UUID id, UUID tenantId, String code, String name, long version) {}
    public record DepartmentPage(List<Department> items, int limit, int offset, boolean hasMore) {}
    public record ExamRoom(UUID id, UUID tenantId, UUID departmentId, String code, String name) {}
    public record ExamRoomPage(List<ExamRoom> items, int limit, int offset, boolean hasMore) {}
    public static final class Denied extends RuntimeException {}
    public static final class Conflict extends RuntimeException {}
    public static final class NotFound extends RuntimeException {}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final String dummy = passwords.encode(UUID.randomUUID().toString());
    public IdentityService(DataSource ds) {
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
                jdbc.update("INSERT INTO principal(id,tenant_id,username,password_hash,role) VALUES (?,?,?,?,'ADMIN')",
                    UUID.randomUUID(),id,username,passwords.encode(secret));
                return new Tenant(id,key,name,1);
            }
            var existing=jdbc.queryForMap("SELECT t.id,t.name,t.version,p.username,p.password_hash FROM tenant t JOIN principal p ON p.tenant_id=t.id WHERE t.tenant_key=?",key);
            if(!name.equals(existing.get("name")) || !username.equals(existing.get("username")) ||
                !passwords.matches(secret,(String)existing.get("password_hash"))) throw new Conflict();
            return new Tenant((UUID)existing.get("id"),key,name,((Number)existing.get("version")).longValue());
        });
    }
    public Login login(String key,String username,String secret) {
        text(key,64); text(username,64); password(secret);
        return tx.execute(status -> {
            var rows=jdbc.queryForList("SELECT p.id,p.tenant_id,p.password_hash FROM principal p JOIN tenant t ON t.id=p.tenant_id WHERE t.tenant_key=? AND p.username=? AND t.active AND p.active FOR SHARE OF p,t",key,username);
            String hash=rows.isEmpty()?dummy:(String)rows.getFirst().get("password_hash");
            if(!passwords.matches(secret,hash) || rows.isEmpty()) throw new Denied();
            byte[] bytes=new byte[32]; new SecureRandom().nextBytes(bytes);
            String token=HexFormat.of().formatHex(bytes);
            var row=rows.getFirst();
            jdbc.update("INSERT INTO auth_session(token_hash,tenant_id,principal_id,expires_at) VALUES (?,?,?,clock_timestamp()+interval '1 hour')",
                digest(token),row.get("tenant_id"),row.get("id"));
            return new Login(token,3600);
        });
    }
    public Actor authenticate(String token) {
        if(token==null || !token.matches("[0-9a-f]{64}")) throw new Denied();
        var rows=jdbc.query("SELECT p.id,p.tenant_id FROM auth_session s JOIN principal p ON p.id=s.principal_id AND p.tenant_id=s.tenant_id JOIN tenant t ON t.id=p.tenant_id WHERE s.token_hash=? AND s.revoked_at IS NULL AND s.expires_at>clock_timestamp() AND p.active AND t.active",
            (rs,n)->new Actor(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),digest(token)),digest(token));
        if(rows.isEmpty()) throw new Denied();
        return rows.getFirst();
    }
    public Tenant tenant(Actor actor, UUID requested) {
        // Never use client tenant selectors to establish authority.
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
    private void lockAuthority(Actor actor) {
        // All current administrator writes use tenant -> principal/session lock order.
        if(jdbc.queryForList("SELECT id FROM tenant WHERE id=? AND active FOR UPDATE",actor.tenantId()).isEmpty()) throw new Denied();
        var authorized=jdbc.queryForList("SELECT p.id FROM principal p JOIN auth_session s ON s.principal_id=p.id AND s.tenant_id=p.tenant_id WHERE p.id=? AND p.tenant_id=? AND p.active AND p.role='ADMIN' AND s.token_hash=? AND s.revoked_at IS NULL AND s.expires_at>clock_timestamp() FOR SHARE OF p,s",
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
            var rows=jdbc.query("INSERT INTO exam_room(id,tenant_id,department_id,code,name) VALUES (?,?,?,?,?) ON CONFLICT(tenant_id,code) DO NOTHING RETURNING id,tenant_id,department_id,code,name",
                (rs,n)->new ExamRoom(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5)),id,actor.tenantId(),departmentId,code,name);
            if(rows.isEmpty()) throw new Conflict();
            return rows.getFirst();
        });
    }
    public ExamRoom room(Actor actor, UUID requested, UUID departmentId, UUID id) {
        department(actor,requested,departmentId);
        var rows=jdbc.query("SELECT id,tenant_id,department_id,code,name FROM exam_room WHERE tenant_id=? AND department_id=? AND id=?",
            (rs,n)->new ExamRoom(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5)),actor.tenantId(),departmentId,id);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public ExamRoom roomByCode(Actor actor, UUID requested, UUID departmentId, String code) {
        department(actor,requested,departmentId); departmentCode(code);
        var rows=jdbc.query("SELECT id,tenant_id,department_id,code,name FROM exam_room WHERE tenant_id=? AND department_id=? AND code=?",
            (rs,n)->new ExamRoom(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5)),actor.tenantId(),departmentId,code);
        if(rows.isEmpty()) throw new NotFound();
        return rows.getFirst();
    }
    public ExamRoomPage rooms(Actor actor, UUID requested, UUID departmentId, int limit, int offset) {
        department(actor,requested,departmentId);
        if(limit<1 || limit>100 || offset<0 || offset>10000) throw new IllegalArgumentException();
        var rows=jdbc.query("SELECT id,tenant_id,department_id,code,name FROM exam_room WHERE tenant_id=? AND department_id=? ORDER BY code LIMIT ? OFFSET ?",
            (rs,n)->new ExamRoom(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),rs.getObject(3,UUID.class),rs.getString(4),rs.getString(5)),actor.tenantId(),departmentId,limit+1,offset);
        return new ExamRoomPage(List.copyOf(rows.subList(0,Math.min(limit,rows.size()))),limit,offset,rows.size()>limit);
    }
    public void logout(String token) {
        jdbc.update("UPDATE auth_session SET revoked_at=clock_timestamp() WHERE token_hash=? AND revoked_at IS NULL",digest(token));
    }
    public static String digest(String token) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException e) {throw new IllegalStateException(e);}
    }
}

