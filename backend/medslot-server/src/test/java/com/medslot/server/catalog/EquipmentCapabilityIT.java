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
class EquipmentCapabilityIT {
    static final String SCHEMA = "cap_" + UUID.randomUUID().toString().replace("-", "");
    static final String PASSWORD = "Synthetic-password-91";
    @Autowired IdentityService service;
    @Autowired TestRestTemplate http;
    HttpHeaders headers = new HttpHeaders();
    String path;
    String token;
    IdentityService.Actor actor;
    IdentityService.Equipment device;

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
        var tenant = service.bootstrap("cap-" + UUID.randomUUID().toString().substring(0,8), "Center", "admin", PASSWORD);
        token = service.login(tenant.key(), "admin", PASSWORD).token();
        headers.setBearerAuth(token);
        actor = service.authenticate(token);
        var dept = service.createDepartment(actor, tenant.id(), "demo", "Demo");
        device = service.createEquipment(actor, tenant.id(), dept.id(), "eq-01", "Demo", "ct");
        path = "/api/tenants/" + tenant.id() + "/departments/" + dept.id() + "/equipment/" + device.id() + "/capabilities";
    }
    int put(int version, String... codes) {
        var body = Map.of("expectedVersion", version, "codes", Arrays.asList(codes));
        return http.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, headers), String.class).getStatusCode().value();
    }
    Map<?,?> read() {
        var result = http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(200, result.getStatusCode().value());
        return result.getBody();
    }

    @Test void replaceAndClearUseEquipmentVersion() {
        assertEquals(List.of(), read().get("codes"));
        assertEquals(400, put(0, "aa"));
        assertEquals(400, put(1, "aa", "aa"));
        assertEquals(400, put(1, "BAD"));
        assertEquals(400, put(1, (String)null));
        for (var body : List.of(Map.of("expectedVersion", 1), Map.of("expectedVersion", 1.5, "codes", List.of()),
                Map.of("expectedVersion", 1, "codes", List.of("aa"), "tenantId", actor.tenantId()),
                Map.of("expectedVersion", 1, "codes", java.util.stream.IntStream.range(0,101).mapToObj(i -> "c"+i).toList()))) {
            assertEquals(400, http.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, headers), String.class).getStatusCode().value());
        }
        var result = http.exchange(path, HttpMethod.PUT, new HttpEntity<>(
            Map.of("expectedVersion", 1, "codes", List.of("zz", "aa")), headers), Map.class);
        assertEquals(200, result.getStatusCode().value());
        assertEquals(Map.of("equipmentId", device.id().toString(), "version", 2, "codes", List.of("aa", "zz")), result.getBody());
        assertEquals(List.of("aa", "zz"), read().get("codes"));
        assertEquals(409, put(1, "bb"));
        service.editEquipment(actor, actor.tenantId(), device.departmentId(), device.id(), "Edited", "ct", 2L);
        assertEquals(409, put(2));
        assertEquals(200, put(3));
        assertEquals(List.of(), read().get("codes"));
        assertEquals(4, read().get("version"));
    }

    @Test void rejectForeignAndRevokedAccess() {
        var b = service.bootstrap("foreign-cap", "Foreign", "admin", PASSWORD);
        var other = service.authenticate(service.login(b.key(), "admin", PASSWORD).token());
        var dept = service.createDepartment(other, b.id(), "demo", "Demo");
        var foreign = service.createEquipment(other, b.id(), dept.id(), "eq-01", "Other", "ct");
        var original = path;
        assertEquals(401, http.getForEntity(path, String.class).getStatusCode().value());
        var sibling = service.createDepartment(actor, actor.tenantId(), "other", "Other");
        path = original.replace(device.departmentId().toString(), sibling.id().toString());
        assertEquals(404, put(1, "aa"));
        path = original.replace(actor.tenantId().toString(), b.id().toString());
        assertEquals(403, put(1, "aa"));
        path = original.replace(device.id().toString(), foreign.id().toString());
        assertEquals(404, put(1, "aa"));
        assertEquals(404, http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class).getStatusCode().value());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> jdbc().update(
            "INSERT INTO equipment_capability(tenant_id,equipment_id,code) VALUES (?,?,?)", b.id(), device.id(), "aa"));
        path = original;
        assertEquals(1, read().get("version"));
        service.logout(token);
        assertEquals(401, put(1, "aa"));
        assertThrows(IdentityService.Denied.class, () -> service.replaceEquipmentCapabilities(
            actor, actor.tenantId(), device.departmentId(), device.id(), 1, List.of("aa")));
    }

    @Test void concurrentWritersAndRollback() throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return put(1, "aa", "bb"); });
            var b = pool.submit(() -> { start.await(); return put(1, "cc", "dd"); });
            start.countDown();
            int first = a.get(15, TimeUnit.SECONDS);
            assertEquals(Set.of(200,409), Set.of(first, b.get(15, TimeUnit.SECONDS)));
            assertEquals(first == 200 ? List.of("aa","bb") : List.of("cc","dd"), read().get("codes"));
        }
        var before = read();
        assertEquals(2, before.get("version"));
        jdbc().execute("ALTER TABLE equipment_capability ADD CONSTRAINT synthetic_failure CHECK (code <> 'fail')");
        try { assertEquals(500, put(2, "ee", "fail")); }
        finally { jdbc().execute("ALTER TABLE equipment_capability DROP CONSTRAINT synthetic_failure"); }
        assertEquals(before, read());
    }
}
