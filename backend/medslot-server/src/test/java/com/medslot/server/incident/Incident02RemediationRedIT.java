package com.medslot.server.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.incident.IncidentRecoveryAnalyzer;
import com.medslot.server.TestSweeperLifecycleExtension;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * D-M07-02 §6.1 Audit Remediation Verification (Red Baseline -> Green):
 * 1. Cross-operator / cross-department same Idempotency-Key MUST NOT replay another actor's receipt body.
 * 2. Long version >= 128 (e.g. fact_version = 128, 1000) MUST NOT falsely fail equality check (!= on boxed Long).
 * 3. Occupancy-day / usage-subject / resource version drift (including absent 0 -> 1) MUST mark inputStale=true
 *    even when incident.fact_version and appointment.version did not change.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class Incident02RemediationRedIT {
    private static final String SCHEMA = "d07_02_rem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private static final String PASS = "StrongPass123!";

    @DynamicPropertySource
    static void dbProps(DynamicPropertyRegistry r) {
        String baseUrl = System.getenv("MEDSLOT_DB_URL");
        String sep = baseUrl.contains("?") ? "&" : "?";
        r.add("medslot.db.url", () -> baseUrl + sep + "currentSchema=" + SCHEMA);
        r.add("medslot.db.username", () -> System.getenv("MEDSLOT_DB_USER"));
        r.add("medslot.db.password", () -> System.getenv("MEDSLOT_DB_PASSWORD"));
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.fulfillment.delay-scan-interval-ms", () -> "60000");
        r.add("medslot.booking.expiry-sweep-ms", () -> "60000");
        r.add("medslot.waitlist.worker-poll-ms", () -> "60000");
        r.add("medslot.incident.worker-poll-ms", () -> "60000");
        r.add("medslot.incident.mq-enabled", () -> "false");
    }

    @Autowired TestRestTemplate http;
    @Autowired IdentityService identity;
    @Autowired IncidentRecoveryAnalyzer analyzer;
    private JdbcTemplate db;

    @BeforeEach
    void initDb() {
        db = new JdbcTemplate(identity.dataSource());
        db.update("UPDATE recovery_work SET state = 'COMPLETED', lease_until = NULL WHERE state IN ('READY', 'RUNNING')");
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    @Test
    void section61_receiptActorIsolation_longVersion128_and_fullVersionStaleness() {
        String tk = "s61-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "S61", "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept1 = identity.createDepartment(admin, tid, "rad", "Radiology").id();
        UUID dept2 = identity.createDepartment(admin, tid, "card", "Cardiology").id();

        UUID opS1 = identity.createStaff(admin, tid, dept1, "op1", "Op1").id();
        var opA1 = identity.createStaffAccount(admin, tid, opS1, "op1", PASS);
        identity.replaceAccountRoles(admin, tid, opA1.principalId(), List.of("OPERATOR"), opA1.version());
        String tokOp1 = identity.login(tk, "op1", PASS).token();

        UUID opS1b = identity.createStaff(admin, tid, dept1, "op1b", "Op1b").id();
        var opA1b = identity.createStaffAccount(admin, tid, opS1b, "op1b", PASS);
        identity.replaceAccountRoles(admin, tid, opA1b.principalId(), List.of("OPERATOR"), opA1b.version());
        String tokOp1b = identity.login(tk, "op1b", PASS).token();

        UUID opS2 = identity.createStaff(admin, tid, dept2, "op2", "Op2").id();
        var opA2 = identity.createStaffAccount(admin, tid, opS2, "op2", PASS);
        identity.replaceAccountRoles(admin, tid, opA2.principalId(), List.of("OPERATOR"), opA2.version());
        String tokOp2 = identity.login(tk, "op2", PASS).token();

        var eq1 = identity.createEquipment(admin, tid, dept1, "ct1", "CT 1", "ct");
        UUID eq1Unit = db.queryForObject(
            "SELECT id FROM resource_capacity_unit WHERE tenant_id=? AND resource_kind='EQUIPMENT' AND resource_id=?",
            UUID.class, tid, eq1.id());

        // 1. Op1 reports incident with key K; Op2 (cross-dept) AND Op1b (same-dept different actor) reuse key K -> MUST NOT replay Op1's receipt!
        String sharedKey = UUID.randomUUID().toString();
        var body = Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", eq1.id().toString(), "reason", "tube fault");
        var r1 = postJson("/api/tenants/" + tid + "/incidents", tokOp1, sharedKey, body);
        assertEquals(201, r1.getStatusCode().value());
        UUID incId = UUID.fromString(r1.getBody().path("incidentId").asText());

        var rCrossDept = postJson("/api/tenants/" + tid + "/incidents", tokOp2, sharedKey, body);
        assertEquals(403, rCrossDept.getStatusCode().value(),
            "Cross-department operator reusing another operator's Idempotency-Key must get 403, NOT replay receipt!");

        var rSameDeptOther = postJson("/api/tenants/" + tid + "/incidents", tokOp1b, sharedKey, body);
        assertEquals(409, rSameDeptOther.getStatusCode().value(),
            "Same-department DIFFERENT operator reusing another actor's Idempotency-Key must get 409 without leaking body!");

        // 2. Bump incident.fact_version to 128 (outside Java Long cache -128..127!) -> analyzer MUST still reach INPUT_READY!
        db.update("UPDATE incident SET fact_version = 128 WHERE tenant_id = ? AND id = ?", tid, incId);
        var tick = analyzer.runOneTick();
        assertEquals(1, tick.completed(), "fact_version=128 must NOT falsely fail Long != Long equality check!");

        var detOk = getJson("/api/tenants/" + tid + "/incidents/" + incId, tokOp1);
        assertEquals("INPUT_READY", detOk.getBody().path("groupStatus").asText());
        assertFalse(detOk.getBody().path("inputStale").asBoolean());

        // 3. Insert a brand-new occupancy_day_version row (0 -> 1) without touching incident or appointment versions -> MUST mark inputStale=true!
        LocalDate effDay = LocalDate.now(ZoneOffset.UTC);
        db.update("""
            INSERT INTO occupancy_day_version(tenant_id, subject_kind, subject_id, utc_day, version)
            VALUES (?, 'UNIT', ?, ?, 1)
            ON CONFLICT (tenant_id, subject_kind, subject_id, utc_day) DO UPDATE SET version = occupancy_day_version.version + 1
            """, tid, eq1Unit, effDay);
        var detDrifted = getJson("/api/tenants/" + tid + "/incidents/" + incId, tokOp1);
        assertTrue(detDrifted.getBody().path("inputStale").asBoolean(),
            "New occupancy_day_version (0 -> 1) must mark inputStale=true even when incident & appointment versions are unchanged!");

        System.out.println("D07_02_S61_REMEDIATION_PASS: crossDept403=PASS sameDeptOther409=PASS longVer128=PASS occDayDriftStale=true");
    }

    private ResponseEntity<JsonNode> postJson(String path, String token, String idemKey, Object body) {
        var h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.setBearerAuth(token);
        if (idemKey != null) h.set("Idempotency-Key", idemKey);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    private ResponseEntity<JsonNode> getJson(String path, String token) {
        var h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(h), JsonNode.class);
    }
}
