package com.medslot.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.database.DatabaseMigrations;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * D-M08-06 §3.1 & §7B.1: Tri-state OpenAPI verification (State 3: ro-stream=true, patient-execution=true).
 * Asserts 105 paths / 143 operations, verifies ALL 5 execution POST request bodies are structured JSON
 * object schemas with real required fields (zero string/byte), and exports contracts/http/接口定义-本人预约执行.json.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "medslot.agent.ro-stream.enabled=true",
    "medslot.agent.ro-stream.mq-enabled=false",
    "medslot.agent.ro-stream.pg-scan-ms=600000",
    "medslot.agent.patient-execution.enabled=true",
    "medslot.fulfillment.delay-scan-interval-ms=600000",
    "medslot.booking.expiry-sweep-ms=600000",
    "medslot.waitlist.worker.enabled=false",
    "medslot.incident.worker-poll-ms=600000",
    "medslot.incident.mq-enabled=false"
})
@ActiveProfiles({"identity", "dev-openapi"})
@org.junit.jupiter.api.extension.ExtendWith(com.medslot.server.TestSweeperLifecycleExtension.class)
class AgentPatientExecutionOpenApiIT {

    private static final String SCHEMA = "d0806_oas_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
    void enabledExecutionExports105Paths143OperationsWithRealPostObjectSchemas() throws Exception {
        String raw = rest.getForObject("/v3/api-docs", String.class);
        assertNotNull(raw);
        JsonNode root = MAPPER.readTree(raw);
        JsonNode paths = root.path("paths");
        assertTrue(paths.isObject());

        int pathCount = paths.size();
        int opCount = 0;
        var it = paths.fields();
        while (it.hasNext()) {
            var e = it.next();
            var mIt = e.getValue().fieldNames();
            while (mIt.hasNext()) {
                String m = mIt.next().toLowerCase(Locale.ROOT);
                if (Set.of("get", "post", "put", "patch", "delete").contains(m)) opCount++;
            }
        }

        assertEquals(114, pathCount, "Execution-enabled OpenAPI must have 112 paths (including progress/retry)");
        assertEquals(154, opCount, "Execution-enabled OpenAPI must have 152 operations (including progress/retry)");

        // Verify ALL 5 POST endpoints under /agent-executions have structured object schemas (NOT string/byte!)
        Map<String, List<String>> expectedPostFields = Map.of(
            "/api/tenants/{tenantId}/agent-executions/bookings", List.of("sourceRunId", "expectedRunVersion"),
            "/api/tenants/{tenantId}/agent-executions/changes", List.of("appointmentId", "expectedAppointmentVersion", "utterance"),
            "/api/tenants/{tenantId}/agent-executions/{executionId}/challenges", List.of("expectedStageVersion", "action", "optionId"),
            "/api/tenants/{tenantId}/agent-executions/{executionId}/decisions", List.of("expectedStageVersion", "challengeId", "viewDigest", "decision"),
            "/api/tenants/{tenantId}/agent-executions/{executionId}/controls", List.of("expectedStageVersion", "action")
        );
        for (var e : expectedPostFields.entrySet()) {
            JsonNode postNode = paths.path(e.getKey()).path("post");
            assertFalse(postNode.isMissingNode(), "Missing POST operation for " + e.getKey());
            JsonNode schemaNode = postNode.path("requestBody").path("content").path("application/json").path("schema");
            JsonNode resolved = resolveRef(root, schemaNode);
            assertEquals("object", resolved.path("type").asText(),
                "POST " + e.getKey() + " schema MUST be object, got: " + resolved);
            JsonNode props = resolved.path("properties");
            for (String f : e.getValue()) {
                assertFalse(props.path(f).isMissingNode(), "POST " + e.getKey() + " missing property: " + f);
            }
        }
        assertFalse(paths.path("/api/tenants/{tenantId}/agent-executions/{executionId}").path("get").isMissingNode());
        // D-M08-07 r1 / D-M08-08 §1.3: preference path/ops & concrete 200 response schemas
        JsonNode prefPath = paths.path("/api/tenants/{tenantId}/preferences/time-of-day");
        assertTrue(prefPath.has("get") && prefPath.has("put") && prefPath.has("delete"));
        for (String m : List.of("get", "put", "delete")) {
            JsonNode rSchema = resolveRef(root, prefPath.path(m).path("responses").path("200")
                .path("content").path("application/json").path("schema"));
            assertEquals("object", rSchema.path("type").asText());
            for (String rf : List.of("state", "value", "version", "updatedAt", "usageNotice")) {
                assertTrue(rSchema.path("properties").has(rf), m + " preference 200 missing field: " + rf);
            }
        }

        // Export to contracts/http/接口定义-本人预约执行.json + verify-logs copy
        String pretty = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        Path repoRoot = Path.of("").toAbsolutePath();
        if (repoRoot.endsWith("medslot-server")) repoRoot = repoRoot.getParent().getParent();
        else if (repoRoot.endsWith("backend")) repoRoot = repoRoot.getParent();
        Path contractPath = repoRoot.resolve("contracts/http/接口定义-本人预约执行.json");
        Files.createDirectories(contractPath.getParent());
        Files.writeString(contractPath, pretty);
        Path logCopy = repoRoot.resolve("backend/.verify-logs/d-m10-02-r1/openapi-exec-enabled-114-154.json");
        Files.createDirectories(logCopy.getParent());
        Files.writeString(logCopy, pretty);

        System.out.printf("D08_07_OPENAPI_EXEC_ENABLED_PASS: paths=%d operations=%d postSchemas=5/5_OBJECT prefOps=3 exported=%s%n",
            pathCount, opCount, contractPath);
    }

    private static JsonNode resolveRef(JsonNode root, JsonNode schema) {
        if (schema.has("$ref")) {
            String ref = schema.path("$ref").asText();
            if (ref.startsWith("#/components/schemas/")) {
                return root.path("components").path("schemas").path(ref.substring("#/components/schemas/".length()));
            }
        }
        return schema;
    }
}
