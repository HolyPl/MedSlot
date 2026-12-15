package com.medslot.server.catalog;

import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("identity")
class StaffResourceIT {
    static final String SCHEMA = "staff_res_" + UUID.randomUUID().toString().replace("-", "");
    static final String PASSWORD = "Synthetic-password-91";
    @Autowired IdentityService service;
    @Autowired TestRestTemplate http;
    HttpHeaders headers = new HttpHeaders();
    String path;
    String token;
    IdentityService.Actor actor;
    IdentityService.StaffMember staff;

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
    }
    static JdbcTemplate jdbc() {
        var ds = DatabaseMigrations.environmentDataSource();
        ds.setCurrentSchema(SCHEMA + ",public");
        return new JdbcTemplate(ds);
    }
    @AfterAll static void clean() { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }

    @BeforeEach void setup() {
        var tenant = service.bootstrap("res-" + UUID.randomUUID(), "Demo", "admin", PASSWORD);
        token = service.login(tenant.key(), "admin", PASSWORD).token();
        actor = service.authenticate(token);
        headers.setBearerAuth(token);
        var dept = service.createDepartment(actor, tenant.id(), "imaging", "Imaging");
        staff = service.createStaff(actor, tenant.id(), dept.id(), "staff-01", "Demo");
        path = "/api/tenants/" + tenant.id() + "/departments/" + dept.id() + "/staff/" + staff.id() + "/resource";
    }

    int status(HttpMethod method, Object body) {
        return http.exchange(path, method, new HttpEntity<>(body, headers), String.class).getStatusCode().value();
    }

    Map<?,?> read() {
        var response = http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(200, response.getStatusCode().value());
        return response.getBody();
    }

    static final Map<String,String> DOCTOR = Map.of("kind", "DOCTOR");
    static final Map<String,String> TECH = Map.of("kind", "TECHNICIAN");

    @Test void resourceHasIndependentIdentityAndVersion() {
        assertEquals(404, status(HttpMethod.GET, null));
        assertEquals(404, status(HttpMethod.PUT, Map.of("kind","DOCTOR","expectedVersion",1)));
        assertEquals(400, status(HttpMethod.POST, Map.of("kind","ADMIN")));
        assertEquals(400, status(HttpMethod.POST, Map.of("kind","DOCTOR","staffId",UUID.randomUUID())));
        var response = http.exchange(path, HttpMethod.POST, new HttpEntity<>(DOCTOR, headers), Map.class);
        assertEquals(201, response.getStatusCode().value());
        assertEquals(path, response.getHeaders().getLocation().getPath());
        var before = read();
        assertEquals(response.getBody(), before);
        UUID id = UUID.fromString((String) before.get("id"));
        assertNotEquals(staff.id(), id);
        assertEquals(Map.of("id",id.toString(),"staffId",staff.id().toString(),"tenantId",actor.tenantId().toString(),
            "departmentId",staff.departmentId().toString(),"kind","DOCTOR","assignable",true,"version",1), before);
        assertEquals(409, status(HttpMethod.POST, TECH));
        assertEquals(400, status(HttpMethod.PUT, TECH));
        for (var invalid : List.of(0, -1, 1.5, "1")) {
            assertEquals(400, status(HttpMethod.PUT, Map.of("kind","TECHNICIAN","expectedVersion",invalid)));
        }
        assertEquals(200, status(HttpMethod.PUT, Map.of("kind","TECHNICIAN","expectedVersion",1)));
        assertEquals(409, status(HttpMethod.PUT, Map.of("kind","DOCTOR","expectedVersion",1)));
        var after = read();
        assertEquals("TECHNICIAN", after.get("kind"));
        assertEquals(2, after.get("version"));
        assertEquals(before.get("id"), after.get("id"));
        assertEquals(staff, service.staff(actor, actor.tenantId(), staff.departmentId(), staff.id()));
        assertEquals(1, jdbc().queryForObject("SELECT count(*) FROM principal WHERE tenant_id=?", Integer.class, actor.tenantId()));
    }

    @Test void tenantDepartmentAndSessionBoundaries() {
        var b = service.bootstrap("foreign-res", "Foreign", "admin", PASSWORD);
        var other = service.authenticate(service.login(b.key(), "admin", PASSWORD).token());
        var dept = service.createDepartment(other, b.id(), "imaging", "Imaging");
        var foreign = service.createStaff(other, b.id(), dept.id(), staff.code(), staff.name());
        var sibling = service.createDepartment(actor, actor.tenantId(), "other", "Other");
        var original = path;
        assertEquals(401, http.postForEntity(path, DOCTOR, String.class).getStatusCode().value());
        path = original.replace(actor.tenantId().toString(), b.id().toString());
        assertEquals(403, status(HttpMethod.POST, DOCTOR));
        assertEquals(403, status(HttpMethod.GET, null));
        path = original.replace(staff.id().toString(), foreign.id().toString());
        assertEquals(404, status(HttpMethod.POST, DOCTOR));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> jdbc().update(
            "INSERT INTO staff_resource(id,tenant_id,staff_id,kind) VALUES (?,?,?,'DOCTOR')", UUID.randomUUID(), actor.tenantId(), foreign.id()));
        path = original;
        assertEquals(201, status(HttpMethod.POST, TECH));
        path = original.replace(staff.departmentId().toString(), sibling.id().toString());
        assertEquals(404, status(HttpMethod.POST, TECH));
        assertEquals(404, status(HttpMethod.GET, null));
        assertEquals(404, status(HttpMethod.PUT, Map.of("kind","DOCTOR","expectedVersion",1)));
        path = original;
        assertEquals(1, read().get("version"));
        service.logout(token);
        assertEquals(401, status(HttpMethod.GET, null));
        assertEquals(401, status(HttpMethod.PUT, Map.of("kind","DOCTOR","expectedVersion",1)));
        assertThrows(IdentityService.Denied.class, () -> service.staffResource(actor, actor.tenantId(),
            staff.departmentId(), staff.id()));
        assertThrows(IdentityService.Denied.class, () -> service.editStaffResource(actor, actor.tenantId(),
            staff.departmentId(), staff.id(), IdentityService.StaffResourceKind.DOCTOR, 1));
        assertThrows(IdentityService.Denied.class, () -> service.createStaffResource(actor, actor.tenantId(),
            staff.departmentId(), sibling.id(), IdentityService.StaffResourceKind.DOCTOR));
        assertEquals(1L, jdbc().queryForObject("SELECT version FROM staff_resource WHERE staff_id=?", Long.class, staff.id()));
    }

    private List<Integer> race(HttpMethod method, Object first, Object second) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return status(method, first); });
            var b = pool.submit(() -> { start.await(); return status(method, second); });
            start.countDown();
            return List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
        }
    }

    @Test void concurrentCreateAndEditHaveOneWinner() throws Exception {
        var created = race(HttpMethod.POST, DOCTOR, TECH);
        assertEquals(List.of(201,409), created.stream().sorted().toList());
        var before = read();
        assertEquals(created.getFirst() == 201 ? "DOCTOR" : "TECHNICIAN", before.get("kind"));
        var edited = race(HttpMethod.PUT, Map.of("kind","DOCTOR","expectedVersion",1),
            Map.of("kind","TECHNICIAN","expectedVersion",1));
        assertEquals(List.of(200,409), edited.stream().sorted().toList());
        var after = read();
        assertEquals(edited.getFirst() == 200 ? "DOCTOR" : "TECHNICIAN", after.get("kind"));
        assertEquals(before.get("id"), after.get("id"));
        assertEquals(2, after.get("version"));
        assertEquals(1, jdbc().queryForObject("SELECT count(*) FROM staff_resource WHERE staff_id=?", Integer.class, staff.id()));
    }

    @Test void staffRenameAndSessionExpiryDoNotChangeResource() {
        assertEquals(201, status(HttpMethod.POST, TECH));
        var before = read();
        service.editStaff(actor, actor.tenantId(), staff.departmentId(), staff.id(), "Renamed", 1L);
        assertEquals(before, read());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
            jdbc().update("DELETE FROM staff_member WHERE id=?", staff.id()));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
            jdbc().update("UPDATE staff_resource SET version=0 WHERE staff_id=?", staff.id()));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
            jdbc().update("UPDATE staff_resource SET kind='ADMIN' WHERE staff_id=?", staff.id()));
        jdbc().update("UPDATE auth_session SET expires_at=clock_timestamp() WHERE token_hash=?", actor.sessionHash());
        assertEquals(401, status(HttpMethod.POST, DOCTOR));
        assertThrows(IdentityService.Denied.class, () -> service.editStaffResource(actor, actor.tenantId(),
            staff.departmentId(), staff.id(), IdentityService.StaffResourceKind.DOCTOR, 1));
        assertEquals(1L, jdbc().queryForObject("SELECT version FROM staff_resource WHERE staff_id=?", Long.class, staff.id()));
    }

    @Test void staffDeactivationBumpsResourceAndBlocksConfiguration() {
        assertEquals(201, status(HttpMethod.POST, TECH));
        assertEquals(1, read().get("version"));
        assertEquals(true, read().get("assignable"));
        service.setStaffActive(actor, actor.tenantId(), staff.departmentId(), staff.id(), false, 1L);
        var disabled = read();
        assertEquals(2, disabled.get("version"));
        assertEquals(false, disabled.get("assignable"));
        assertEquals(409, status(HttpMethod.PUT, Map.of("kind", "DOCTOR", "expectedVersion", 2)));
        var qualificationPath = path + "/qualifications";
        assertEquals(409, http.exchange(qualificationPath, HttpMethod.PUT,
            new HttpEntity<>(Map.of("expectedVersion", 2, "examItemIds", List.of(), "equipmentIds", List.of()), headers),
            String.class).getStatusCode().value());
        var disabledQualifications = http.exchange(qualificationPath, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(200, disabledQualifications.getStatusCode().value());
        assertEquals(false, disabledQualifications.getBody().get("assignable"));
        assertEquals(2, disabledQualifications.getBody().get("version"));
        service.setStaffActive(actor, actor.tenantId(), staff.departmentId(), staff.id(), true, 2L);
        assertEquals(3, read().get("version"));
        assertEquals(true, read().get("assignable"));
        jdbc().update("UPDATE staff_member SET active=true WHERE id=?", staff.id());
        assertEquals(3, read().get("version"));
        assertEquals(200, status(HttpMethod.PUT, Map.of("kind", "DOCTOR", "expectedVersion", 3)));
    }

    @Test void inactiveStaffCannotCreateResource() {
        var other = service.createStaff(actor, actor.tenantId(), staff.departmentId(), "staff-02", "Disabled");
        service.setStaffActive(actor, actor.tenantId(), staff.departmentId(), other.id(), false, 1L);
        var original = path;
        path = original.replace(staff.id().toString(), other.id().toString());
        assertEquals(409, status(HttpMethod.POST, TECH));
        path = original;
        assertEquals(0, jdbc().queryForObject("SELECT count(*) FROM staff_resource WHERE tenant_id=? AND staff_id=?", Integer.class,
            actor.tenantId(), other.id()));
    }

    @Test void databaseFailureRollsBackCreateAndEdit() {
        jdbc().execute("CREATE FUNCTION fail_resource() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'synthetic'; END $$");
        jdbc().execute("CREATE TRIGGER fail_resource AFTER INSERT OR UPDATE ON staff_resource FOR EACH ROW WHEN (NEW.kind='DOCTOR') EXECUTE FUNCTION fail_resource()");
        try {
            assertEquals(500, status(HttpMethod.POST, DOCTOR));
            assertEquals(404, status(HttpMethod.GET, null));
            assertEquals(201, status(HttpMethod.POST, TECH));
            var before = read();
            assertEquals(500, status(HttpMethod.PUT, Map.of("kind","DOCTOR","expectedVersion",1)));
            assertEquals(before, read());
        } finally {
            jdbc().execute("DROP TRIGGER fail_resource ON staff_resource");
            jdbc().execute("DROP FUNCTION fail_resource()");
        }
    }
}
