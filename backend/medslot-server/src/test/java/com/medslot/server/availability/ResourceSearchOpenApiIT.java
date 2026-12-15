package com.medslot.server.availability;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.database.DatabaseMigrations;
import java.util.UUID;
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
class ResourceSearchOpenApiIT {
    static final String SCHEMA = "search_doc_" + UUID.randomUUID().toString().replace("-", "");
    @Autowired TestRestTemplate http;

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) { r.add("medslot.db.schema", () -> SCHEMA); }
    static JdbcTemplate jdbc() { var ds = DatabaseMigrations.environmentDataSource(); ds.setCurrentSchema(SCHEMA + ",public"); return new JdbcTemplate(ds); }
    @AfterAll static void clean() { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }

    @Test
    void generatedDocumentDescribesStrictInputAndUnknownConfigurationOnlyOutput() {
        var response = http.getForEntity("/v3/api-docs", JsonNode.class);
        assertEquals(200, response.getStatusCode().value());
        var doc = response.getBody();
        var paths = doc.path("paths");
        var operation = paths.path("/api/tenants/{tenantId}/resource-search").path("post");
        assertFalse(operation.isMissingNode());
        var description = operation.path("description").asText();
        assertTrue(description.contains("仅ADMIN"));
        assertTrue(description.contains("CONFIGURATION_ONLY"));
        assertTrue(description.contains("UNKNOWN"));
        assertTrue(description.contains("不是availableSlots"));
        assertTrue(description.contains("无写入副作用"));
        assertTrue(operation.path("requestBody").toString().contains("ResourceSearchInput"));
        for (var status : java.util.List.of("200", "400", "401", "403", "404", "409", "503")) {
            assertTrue(operation.path("responses").has(status), "missing response " + status + " in " + operation.path("responses"));
        }
        var unavailableDesc = operation.path("responses").path("503").path("description").asText();
        assertTrue(unavailableDesc.contains("最小合法响应"), "503 description missing budget semantics: " + unavailableDesc);
        var schemas = doc.path("components").path("schemas");
        var input = schemas.path("ResourceSearchInput");
        assertFalse(input.path("additionalProperties").asBoolean(true));
        assertEquals(java.util.Set.of("orderId", "expectedRevision", "items", "windowStart", "windowEnd"),
            new java.util.HashSet<>(textValues(input.path("required"))));
        assertEquals(20, input.path("properties").path("items").path("maxItems").asInt());
        assertEquals(1, input.path("properties").path("items").path("minItems").asInt());
        assertEquals(100, input.path("properties").path("allowedSubstitutions").path("maxItems").asInt());
        var item = schemas.path("ResourceSearchItemInput");
        assertFalse(item.path("additionalProperties").asBoolean(true));
        assertEquals(java.util.Set.of("itemId", "ruleRef", "ruleDigest"),
            new java.util.HashSet<>(textValues(item.path("required"))));
        assertEquals("^[0-9a-f]{64}$", item.path("properties").path("ruleDigest").path("pattern").asText());
        for (var field : java.util.List.of("equipmentIds", "staffResourceIds")) {
            assertEquals(100, item.path("properties").path(field).path("maxItems").asInt());
            assertTrue(item.path("properties").path(field).path("uniqueItems").asBoolean());
            assertTrue(item.path("properties").path(field).path("nullable").asBoolean());
        }
        var substitution = schemas.path("ResourceSearchSubstitutionInput");
        assertFalse(substitution.path("additionalProperties").asBoolean(true));
        assertTrue(textValues(substitution.path("required")).containsAll(
            java.util.List.of("combinationId", "resourceKind", "sourceId", "targetId")));
        assertEquals("[\"EQUIPMENT\",\"STAFF\"]", substitution.path("properties").path("resourceKind").path("enum").toString());

        var result = schemas.path("ResourceSearchResult");
        assertFalse(result.path("additionalProperties").asBoolean(true));
        for (var field : java.util.List.of("snapshotId", "asOf", "scope", "order", "refs", "sourceVersions",
            "coverage", "sourceCoverage", "configurationCandidates", "configurationOutcome", "status",
            "reasons", "completeWithinRequest", "limitations")) {
            assertTrue(result.path("properties").has(field), "missing response field " + field);
        }
        assertTrue(result.path("properties").path("coverage").path("description").asText().contains("CONFIGURATION_ONLY"));
        assertTrue(result.path("properties").path("status").path("description").asText().contains("UNKNOWN"));
        assertTrue(result.path("properties").path("configurationCandidates").path("description").asText().contains("availableSlots"));
        assertTrue(result.path("properties").path("completeWithinRequest").path("description").asText().contains("权威事实"));
        var resultText = result.toString();
        assertFalse(resultText.contains("\"availableSlots\""));
        assertFalse(resultText.contains("\"plan\""));
        assertFalse(resultText.contains("\"hold\""));
        assertFalse(doc.path("components").path("schemas").toString().contains("sessionHash"));

        var domain = schemas.path("ResourceSearchStartDomain");
        assertTrue(domain.path("properties").path("earliest").path("description").asText().contains("包含"));
        assertTrue(domain.path("properties").path("latest").path("description").asText().contains("单点"));
        var candidate = schemas.path("ResourceSearchCandidate");
        assertTrue(candidate.path("properties").has("combinationId"));
        assertTrue(candidate.path("properties").has("substitutions"));
        assertTrue(candidate.path("properties").has("units"));
        assertTrue(candidate.path("properties").has("startDomains"));
    }

    private static java.util.List<String> textValues(JsonNode array) {
        var values = new java.util.ArrayList<String>();
        for (var node : array) values.add(node.asText());
        return values;
    }
}
