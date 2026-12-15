package com.medslot.server.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.database.DatabaseMigrations;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
class CatalogOpenApiIT {
    static final String SCHEMA = "catalog_doc_" + UUID.randomUUID().toString().replace("-", "");
    @Autowired TestRestTemplate http;

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
    }
    static JdbcTemplate jdbc() {
        var ds = DatabaseMigrations.environmentDataSource();
        ds.setCurrentSchema(SCHEMA + ",public");
        return new JdbcTemplate(ds);
    }
    @AfterAll static void clean() { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }
    @AfterEach void clearThreadSecurityContext() { SecurityContextHolder.clearContext(); }

    @Test void staffResourceAssignableIsDocumentedFromStaffLifecycle() {
        var response = http.getForEntity("/v3/api-docs", JsonNode.class);
        assertEquals(200, response.getStatusCode().value());
        var doc = response.getBody();
        for (var schemaName : java.util.List.of("StaffResource", "StaffQualifications")) {
            var property = doc.path("components").path("schemas").path(schemaName)
                .path("properties").path("assignable");
            assertFalse(property.isMissingNode(), schemaName + ".assignable missing");
            var description = property.path("description").asText();
            assertTrue(description.contains("active"), schemaName + " description=" + description);
            assertTrue(description.contains("409"), schemaName + " description=" + description);
        }
        assertTrue(doc.path("paths").has("/api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource"));
        assertTrue(doc.path("paths").has("/api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource/qualifications"));
    }
    @Test void examDependenciesHaveUniqueRequestSchemaAndGapUnits() {
        var doc=http.getForObject("/v3/api-docs",JsonNode.class);
        var operation=doc.path("paths").path("/api/tenants/{tenantId}/exam-items/{id}/dependencies").path("put");
        assertFalse(operation.isMissingNode());
        assertTrue(operation.path("requestBody").toString().contains("ExamDependenciesReplace"));
        var schemas=doc.path("components").path("schemas");
        assertEquals(0,schemas.path("ExamDependencyInput").path("properties").path("minGapSeconds").path("minimum").asInt(-1));
        assertTrue(schemas.path("ExamDependenciesReplace").path("required").toString().contains("prerequisites"));
    }
    @Test void resourceCalendarHasUniqueSchemaAndTruthfulAvailabilityDescription(){
        var doc=http.getForObject("/v3/api-docs",JsonNode.class);
        var operation=doc.path("paths").path("/api/tenants/{tenantId}/resources/{kind}/{id}/calendar/{date}").path("put");
        assertTrue(operation.path("requestBody").toString().contains("ResourceCalendarReplace"));
        assertEquals(100,doc.path("components").path("schemas").path("ResourceCalendarReplace").path("properties").path("openWindows").path("maxItems").asInt());
        assertEquals(false,doc.path("components").path("schemas").path("ResourceCalendarReplace").path("additionalProperties").asBoolean(true));
        assertTrue(doc.path("components").path("schemas").path("ResourceCalendar").path("properties").path("zoneId").path("nullable").asBoolean());
        assertTrue(doc.path("components").path("schemas").path("ResourceCalendar").path("properties").path("workingWindows").path("description").asText().contains("不是最终"));
    }
    @Test void resourceSafetyDocumentsLimitsAndOperationalBoundary(){
        var doc=http.getForObject("/v3/api-docs",JsonNode.class);
        var path="/api/tenants/{tenantId}/resources/{kind}/{id}";
        assertTrue(doc.path("paths").has(path+"/safety"));
        assertTrue(doc.path("paths").has(path+"/operating-status"));
        assertTrue(doc.path("paths").has(path+"/maintenance"));
        var schemas=doc.path("components").path("schemas");
        assertEquals(100,schemas.path("ResourceMaintenanceReplace").path("properties").path("windows").path("maxItems").asInt());
        assertTrue(schemas.path("ResourceStatusReplace").path("properties").path("status").path("enum").toString().contains("RECOVERY_PENDING"));
        assertTrue(schemas.path("ResourceSafety").path("properties").path("status").path("description").asText().contains("不替代"));
    }
    @Test void legalOrderDocumentsImmutableReferencesAndStrictInputs(){
        var doc=http.getForObject("/v3/api-docs",JsonNode.class);
        var paths=doc.path("paths");
        assertTrue(paths.path("/api/tenants/{tenantId}/exam-orders").path("post").path("description").asText().contains("仅ADMIN"));
        assertTrue(paths.path("/api/tenants/{tenantId}/exam-orders/{orderId}/rule-refresh").path("post").path("responses").has("409"));
        assertTrue(paths.path("/api/tenants/{tenantId}/exam-items/{examId}/rules").path("post").path("responses").has("201"));
        var schemas=doc.path("components").path("schemas");
        assertEquals(100,schemas.path("LegalExamOrderCreate").path("properties").path("items").path("maxItems").asInt());
        assertFalse(schemas.path("LegalExamOrderCreate").path("additionalProperties").asBoolean(true));
        assertTrue(schemas.path("LegalExamOrderCreate").path("required").toString().contains("id"));
        assertTrue(schemas.path("LegalOrderItemInput").path("properties").path("prerequisiteItemIds").path("uniqueItems").asBoolean());
        assertTrue(schemas.path("LegalExamOrder").path("properties").path("currentRules").path("description").asText().contains("不是"));
        assertTrue(schemas.path("PublishedExamRule").path("properties").path("payload").path("oneOf").toString().contains("PublishedExamRulePayloadV1"));
        assertTrue(schemas.path("PublishedExamRulePayloadV1").path("properties").has("dependencies"));
    }
    @Test void remainingConfigurationDocumentsMissingAndZeroWithoutInventingBalances(){
        var doc=http.getForObject("/v3/api-docs",JsonNode.class);var schemas=doc.path("components").path("schemas");
        assertTrue(doc.path("paths").path("/api/tenants/{tenantId}/resources/{kind}/{resourceId}/daily-quotas/{date}").path("get").path("description").asText().contains("无配置404"));
        assertTrue(doc.path("paths").path("/api/tenants/{tenantId}/exam-items/{examId}/booking-policy").path("put").path("description").asText().contains("仅ADMIN"));
        assertFalse(schemas.path("ExamBookingPolicyReplace").path("additionalProperties").asBoolean(true));
        assertEquals(14,schemas.path("BookingRules").path("required").size());
        assertTrue(schemas.path("BookingPolicy").path("properties").path("rules").path("nullable").asBoolean());
        assertEquals(100,schemas.path("ExamConsumablesReplace").path("properties").path("needs").path("maxItems").asInt());
        assertTrue(schemas.path("Consumable").path("properties").path("initialQuantity").path("description").asText().contains("不能"));
        assertTrue(schemas.path("PublishedExamRulePayloadV2").path("properties").has("consumableNeeds"));
        assertTrue(schemas.path("PublishedExamBookingPolicyV2").path("nullable").asBoolean());
        assertTrue(schemas.path("PublishedExamRule").path("properties").path("payload").path("oneOf").toString().contains("PublishedExamRulePayloadV2"));
    }
    @Test void resourcePolicyHasUniqueBoundedSchemas(){
        var doc=http.getForObject("/v3/api-docs",JsonNode.class);
        var path="/api/tenants/{tenantId}/exam-items/{id}/resource-policy";
        assertTrue(doc.path("paths").path(path).has("get"));
        assertTrue(doc.path("paths").path(path).path("put").path("requestBody").toString().contains("ExamResourcePolicyReplace"));
        var schemas=doc.path("components").path("schemas");
        assertEquals(100,schemas.path("ExamResourcePolicyReplace").path("properties").path("combinations").path("maxItems").asInt());
        assertTrue(schemas.path("ExamResourceCombinationInput").path("properties").path("staffResourceIds").path("uniqueItems").asBoolean());
        assertTrue(schemas.path("ExamResourceSubstitutionInput").path("required").toString().contains("combinationId"));
        assertTrue(schemas.path("ExamResourcePolicy").path("properties").path("substitutions").path("description").asText().contains("不是用户同意"));
    }
}
