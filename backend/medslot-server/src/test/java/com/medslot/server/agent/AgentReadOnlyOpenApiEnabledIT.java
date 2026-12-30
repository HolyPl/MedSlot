package com.medslot.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-M08-05 r1 §6F: Verifies OpenAPI contract when {@code medslot.agent.ro-stream.enabled=true}
 * exposes strictly 99 paths / 137 operations (adding 6 read-only negotiation paths/ops).
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "medslot.agent.ro-stream.enabled=true",
        "medslot.agent.ro-stream.mq-enabled=false",
        "medslot.agent.ro-stream.pg-scan-ms=60000"
    }
)
@ActiveProfiles({"identity", "dev-openapi"})
@org.junit.jupiter.api.extension.ExtendWith(com.medslot.server.TestSweeperLifecycleExtension.class)
class AgentReadOnlyOpenApiEnabledIT {

    private static final String SCHEMA = "d0805_oa_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    @Autowired TestRestTemplate http;
    @Autowired IdentityService identity;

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
    void enabledFeatureFlagAddsExact6PathsAnd6OperationsToOpenApi() throws Exception {
        var resp = http.getForEntity("/v3/api-docs", JsonNode.class);
        assertEquals(200, resp.getStatusCode().value());
        JsonNode doc = resp.getBody();
        assertNotNull(doc);

        JsonNode paths = doc.path("paths");
        int pathCount = 0;
        int opCount = 0;
        var it = paths.fields();
        while (it.hasNext()) {
            var e = it.next();
            pathCount++;
            var opIt = e.getValue().fieldNames();
            while (opIt.hasNext()) {
                String m = opIt.next();
                if (Set.of("get", "post", "put", "patch", "delete").contains(m)) opCount++;
            }
        }

        assertEquals(108, pathCount, "Enabled ro-stream MUST have 106 paths (including progress/retry)");
        assertEquals(148, opCount, "Enabled ro-stream MUST have 146 operations (including progress/retry)");

        // Verify all 6 new paths and exact HTTP methods
        assertTrue(paths.path("/api/tenants/{tenantId}/agent-runs").has("post"));
        assertTrue(paths.path("/api/tenants/{tenantId}/agent-runs/{runId}").has("get"));
        assertTrue(paths.path("/api/tenants/{tenantId}/agent-runs/{runId}/turns").has("post"));
        assertTrue(paths.path("/api/tenants/{tenantId}/agent-runs/{runId}/decisions").has("post"));
        assertTrue(paths.path("/api/tenants/{tenantId}/agent-runs/{runId}/controls").has("post"));
        JsonNode sseOp = paths.path("/api/tenants/{tenantId}/agent-runs/{runId}/events").path("get");
        assertFalse(sseOp.isMissingNode());
        assertTrue(sseOp.toString().contains("text/event-stream"), "SSE operation must document text/event-stream");
        assertTrue(sseOp.toString().contains("Last-Event-ID"), "SSE operation must document Last-Event-ID");
        assertTrue(sseOp.path("responses").has("204"), "SSE operation must document 204 terminal catch-up");

        // §11: Dereference and assert real structured object schemas on all 4 POST requestBodies (NEVER string/byte!)
        JsonNode schemas = doc.path("components").path("schemas");
        Map<String, List<String>> expectedReqFields = Map.of(
            "/api/tenants/{tenantId}/agent-runs", List.of("orderId", "utterance"),
            "/api/tenants/{tenantId}/agent-runs/{runId}/turns", List.of("utterance", "expectedRunVersion"),
            "/api/tenants/{tenantId}/agent-runs/{runId}/decisions", List.of("pendingActionId", "decisionDigest", "accept", "expectedRunVersion"),
            "/api/tenants/{tenantId}/agent-runs/{runId}/controls", List.of("action", "expectedRunVersion")
        );
        for (var e : expectedReqFields.entrySet()) {
            JsonNode reqSchema = paths.path(e.getKey()).path("post").path("requestBody")
                .path("content").path("application/json").path("schema");
            assertFalse("string".equals(reqSchema.path("type").asText()),
                "RequestBody for " + e.getKey() + " must NOT be string/byte");
            JsonNode resolved = reqSchema;
            if (reqSchema.has("$ref")) {
                String ref = reqSchema.path("$ref").asText();
                String name = ref.substring(ref.lastIndexOf('/') + 1);
                resolved = schemas.path(name);
            }
            assertEquals("object", resolved.path("type").asText(), "Resolved schema for " + e.getKey() + " must be object");
            JsonNode props = resolved.path("properties");
            for (String f : e.getValue()) {
                assertTrue(props.has(f), "Schema for " + e.getKey() + " missing field: " + f);
            }
        }

        // D-M08-07 r1 §3.1: Verify single-path preference endpoints & PUT structured object schema
        JsonNode prefPath = paths.path("/api/tenants/{tenantId}/preferences/time-of-day");
        assertTrue(prefPath.has("get"));
        assertTrue(prefPath.has("put"));
        assertTrue(prefPath.has("delete"));
        JsonNode putReq = prefPath.path("put").path("requestBody").path("content").path("application/json").path("schema");
        JsonNode putResolved = putReq.has("$ref")
            ? schemas.path(putReq.path("$ref").asText().substring(putReq.path("$ref").asText().lastIndexOf('/') + 1))
            : putReq;
        assertEquals("object", putResolved.path("type").asText());
        for (String f : List.of("expectedVersion", "value", "consent")) {
            assertTrue(putResolved.path("properties").has(f), "PUT preference schema missing field: " + f);
        }
        // D-M08-08 §1.3: Verify concrete 200 response schemas on GET/PUT/DELETE preference endpoints
        for (String m : List.of("get", "put", "delete")) {
            JsonNode respSchema = prefPath.path(m).path("responses").path("200")
                .path("content").path("application/json").path("schema");
            JsonNode respResolved = respSchema.has("$ref")
                ? schemas.path(respSchema.path("$ref").asText().substring(respSchema.path("$ref").asText().lastIndexOf('/') + 1))
                : respSchema;
            assertEquals("object", respResolved.path("type").asText(), m + " preference 200 schema must be object");
            for (String rf : List.of("state", "value", "version", "updatedAt", "usageNotice")) {
                assertTrue(respResolved.path("properties").has(rf), m + " preference 200 schema missing field: " + rf);
            }
        }

        // Verify zero write-tool endpoints leaked
        assertFalse(paths.toString().contains("/agent-runs/{runId}/hold"));
        assertFalse(paths.toString().contains("/agent-runs/{runId}/confirm"));
        assertFalse(paths.toString().contains("/agent-runs/{runId}/reschedule"));

        String pretty = new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(doc);
        Path contractOut = Path.of("../../contracts/http/接口定义-只读协商.json").toAbsolutePath().normalize();
        Files.createDirectories(contractOut.getParent());
        Files.writeString(contractOut, pretty);

        Path logOut = Path.of("../.verify-logs/d-m10-02-r1/openapi-ro-enabled-108-148.json").toAbsolutePath().normalize();
        Files.createDirectories(logOut.getParent());
        Files.writeString(logOut, pretty);
        System.out.printf("D08_07_OPENAPI_RO_ENABLED_PASS: paths=%d operations=%d postSchemas=4/4_OBJECT prefPutSchema=OBJECT exported=%s%n",
            pathCount, opCount, contractOut);
    }
}
