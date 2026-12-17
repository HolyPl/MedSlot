package com.medslot.server.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.server.TestSweeperLifecycleExtension;
import com.medslot.server.incident.IncidentConfiguration.IncidentBackgroundWorker;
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
 * End-to-end automatic application-driven verification (D-M07-01 §5):
 * Normal Spring Boot startup with {@code medslot.incident.mq-enabled=true} and fast 300ms worker polling.
 * Reports an incident via HTTP and waits for the background worker (Outbox -> RabbitMQ -> Inbox -> Analyzer)
 * to automatically reach {@code INPUT_READY} without any manual pipeline invocation.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class AppDrivenIncidentWorkerIT {
    private static final String SCHEMA = "d07_app_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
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
        r.add("medslot.incident.worker-poll-ms", () -> "300");
        r.add("medslot.incident.mq-enabled", () -> "true");
        String mqHost = System.getenv("MEDSLOT_MQ_HOST");
        if (mqHost != null && !mqHost.isBlank()) r.add("medslot.mq.host", () -> mqHost);
        String mqPort = System.getenv("MEDSLOT_MQ_PORT");
        if (mqPort != null && !mqPort.isBlank()) r.add("medslot.mq.port", () -> mqPort);
        String mqUser = System.getenv("MEDSLOT_MQ_USER");
        if (mqUser != null && !mqUser.isBlank()) r.add("medslot.mq.user", () -> mqUser);
        String mqPass = System.getenv("MEDSLOT_MQ_PASSWORD");
        if (mqPass != null && !mqPass.isBlank()) r.add("medslot.mq.password", () -> mqPass);
    }

    @Autowired TestRestTemplate http;
    @Autowired IdentityService identity;
    @Autowired IncidentBackgroundWorker worker;

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    @Test
    void appDrivenBackgroundWorker_autoReachesInputReady_viaRealMqAndPg() throws Exception {
        String tk = "d07-app-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "App Inc", "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();
        UUID opStaff = identity.createStaff(admin, tid, dept, "op1", "Op 1").id();
        var opAcc = identity.createStaffAccount(admin, tid, opStaff, "op1", PASS);
        identity.replaceAccountRoles(admin, tid, opAcc.principalId(), List.of("OPERATOR"), opAcc.version());
        String tokOp = identity.login(tk, "op1", PASS).token();
        var eq = identity.createEquipment(admin, tid, dept, "ct1", "CT 1", "ct");

        var h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(tokOp);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        var rep = http.exchange("/api/tenants/" + tid + "/incidents", HttpMethod.POST,
            new HttpEntity<>(Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT",
                "resourceId", eq.id().toString(), "reason", "auto worker test"), h),
            JsonNode.class);
        assertEquals(201, rep.getStatusCode().value());
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());

        // Wait up to 10s for automatic background worker (NO manual trigger!) to reach INPUT_READY
        String status = "OPEN";
        String digest = "";
        for (int i = 0; i < 40; i++) {
            var gh = new HttpHeaders();
            gh.setBearerAuth(tokOp);
            var det = http.exchange("/api/tenants/" + tid + "/incidents/" + incId, HttpMethod.GET,
                new HttpEntity<>(gh), JsonNode.class);
            status = det.getBody().path("groupStatus").asText("");
            digest = det.getBody().path("inputDigest").asText("");
            if ("INPUT_READY".equals(status) && digest.length() == 64) break;
            Thread.sleep(250);
        }
        assertEquals("INPUT_READY", status, "Background worker must automatically reach INPUT_READY");
        assertEquals(64, digest.length());
        assertTrue(worker.ticks() >= 1);
        System.out.printf("D07_01_APP_DRIVEN_WORKER_PASS: status=%s digestLen=%d mqPub=%d mqCon=%d ticks=%d%n",
            status, digest.length(), worker.mqPublished(), worker.mqConsumed(), worker.ticks());
    }
}
