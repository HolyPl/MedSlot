package com.medslot.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.database.DatabaseMigrations;
import java.util.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-M08-06 §3.1 & §7B.1: Feature-flag dependency guard verification:
 * When patient-execution=true but ro-stream=false, ALL write routes MUST stay disabled (93 paths / 131 operations).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "medslot.agent.ro-stream.enabled=false",
    "medslot.agent.patient-execution.enabled=true",
    "medslot.fulfillment.delay-scan-interval-ms=600000",
    "medslot.booking.expiry-sweep-ms=600000",
    "medslot.waitlist.worker.enabled=false",
    "medslot.incident.worker-poll-ms=600000",
    "medslot.incident.mq-enabled=false"
})
@ActiveProfiles({"identity", "dev-openapi"})
@org.junit.jupiter.api.extension.ExtendWith(com.medslot.server.TestSweeperLifecycleExtension.class)
class AgentPatientExecutionDepGuardIT {

    private static final String SCHEMA = "d0806_dep_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired TestRestTemplate rest;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
    }

    @AfterAll
    static void clean() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    @Test
    void executionFlagWithoutReadOnlyFlagExposesZeroAgentRoutes() throws Exception {
        String raw = rest.getForObject("/v3/api-docs", String.class);
        assertNotNull(raw);
        JsonNode paths = MAPPER.readTree(raw).path("paths");
        int pathCount = paths.size();
        int opCount = 0;
        var it = paths.fields();
        while (it.hasNext()) {
            var e = it.next();
            assertFalse(e.getKey().contains("agent-executions"), "Write route MUST NOT exist when ro-stream=false!");
            assertFalse(e.getKey().contains("agent-runs"), "Read-only route MUST NOT exist when ro-stream=false!");
            var mIt = e.getValue().fieldNames();
            while (mIt.hasNext()) {
                if (Set.of("get", "post", "put", "patch", "delete").contains(mIt.next().toLowerCase(Locale.ROOT))) opCount++;
            }
        }
        assertEquals(101, pathCount);
        assertEquals(139, opCount);
        System.out.printf("D08_06_DEP_GUARD_PASS: roStream=false exec=true -> paths=%d operations=%d%n", pathCount, opCount);
    }
}
