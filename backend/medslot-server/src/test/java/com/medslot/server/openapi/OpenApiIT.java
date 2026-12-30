package com.medslot.server.openapi;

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
@ActiveProfiles({"identity","dev-openapi"})
@org.junit.jupiter.api.extension.ExtendWith(com.medslot.server.TestSweeperLifecycleExtension.class)
class OpenApiIT {
    static final String SCHEMA = "room_eq_" + UUID.randomUUID().toString().replace("-", "");
    static final String PASSWORD = "Synthetic-password-91";
    @Autowired IdentityService service;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping") org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping mappings;
    @Autowired TestRestTemplate http;
    @org.springframework.boot.test.web.server.LocalServerPort int port;
    HttpHeaders headers = new HttpHeaders();
    String path;
    String token;
    IdentityService.Actor actor;
    IdentityService.ExamRoom device;

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
    }
    static JdbcTemplate jdbc() {
        var ds = DatabaseMigrations.environmentDataSource();
        ds.setCurrentSchema(SCHEMA + ",public");
        return new JdbcTemplate(ds);
    }
    @AfterAll static void clean() { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }

    UUID equipmentId;
    @Test void generatedContractAndSecurity() throws Exception {
        var r=http.getForEntity("/v3/api-docs",com.fasterxml.jackson.databind.JsonNode.class);
        assertEquals(200,r.getStatusCode().value());
        var doc=r.getBody();
        for(String suffix:List.of("summary","events")){
            var operation=doc.path("paths").path("/api/tenants/{tenantId}/operations/"+suffix).path("get");
            assertFalse(operation.path("responses").has("429"));
            assertTrue(operation.path("responses").path("503").path("description").asText().contains("SOURCE_UNAVAILABLE"));
            assertEquals("#/components/schemas/TenantOperationError",operation.path("responses").path("400").path("content").path("application/json").path("schema").path("$ref").asText());
            for(var parameter:operation.path("parameters"))if("cursor".equals(parameter.path("name").asText()))assertEquals(2048,parameter.path("schema").path("maxLength").asInt());
        }
        var cooldown=doc.path("paths").path("/api/tenants/{tenantId}/holds").path("post").path("responses").path("429");
        assertTrue(cooldown.path("description").asText().contains("HOLD_COOLDOWN"));assertTrue(cooldown.path("headers").has("Retry-After"));
        assertTrue(doc.path("components").path("schemas").path("BookingErrorResponse").path("properties").has("retryAt"));
        var overload=doc.path("paths").path("/api/tenants/{tenantId}/exam-orders/{orderId}/plans").path("post").path("responses");
        for(String streamPath:java.util.List.of("/api/tenants/{tenantId}/exam-orders/{orderId}/plan-progress/{progressId}/events","/api/tenants/{tenantId}/incidents/{incidentId}/recovery-plans/{jobId}/events")){
            var responses=doc.path("paths").path(streamPath).path("get").path("responses");assertTrue(responses.path("429").path("headers").has("Retry-After"));assertTrue(responses.path("503").path("description").asText().contains("ADMISSION_CAPACITY"));
        }
        assertTrue(overload.path("429").path("headers").has("Retry-After"));assertTrue(overload.path("503").path("description").asText().contains("COMPUTE_BUSY"));

        assertEquals(101,doc.path("paths").size());
        var notice=doc.path("paths").path("/api/tenants/{tenantId}/notifications").path("get");
        var read=doc.path("paths").path("/api/tenants/{tenantId}/notifications/{id}/read").path("put");
        assertFalse(notice.path("security").isEmpty());assertFalse(read.path("security").isEmpty());
        assertFalse(read.has("requestBody"));
        for(var parameter:notice.path("parameters"))if("limit".equals(parameter.path("name").asText()))assertEquals(50,parameter.path("schema").path("maximum").asInt());
        for(String code:List.of("400","404","503"))assertTrue(notice.path("responses").path(code).path("content").path("application/json").path("schema").path("$ref").asText().endsWith("/PatientNoticeError"));
        for(String code:List.of("200","400","401","403","404","503")) {assertTrue(notice.path("responses").has(code));assertTrue(read.path("responses").has(code));}
        assertEquals("string",doc.path("components").path("schemas").path("PatientNoticeItem").path("properties").path("objectVersion").path("type").asText());
        assertTrue(doc.path("components").path("schemas").path("PatientNoticePage").path("properties").has("unreadCount"));
        var retry=doc.path("paths").path("/api/tenants/{tenantId}/notification-jobs/{jobRef}/retry").path("post");
        var retrySchema=retry.path("requestBody").path("content").path("application/json").path("schema");
        assertTrue(retrySchema.path("$ref").asText().endsWith("/NotificationRetryRequest"));
        assertEquals("string",doc.path("components").path("schemas").path("NotificationRetryRequest").path("properties").path("expectedFence").path("type").asText());
        for(String code:List.of("200","202","400","401","403","404","409","503"))assertTrue(retry.path("responses").has(code));
        var progress=doc.path("paths").path("/api/tenants/{tenantId}/exam-orders/{orderId}/plan-progress/{progressId}/events").path("get");
        assertTrue(progress.path("responses").path("200").path("content").has("text/event-stream"));assertTrue(progress.path("responses").has("204"));assertTrue(progress.path("responses").has("429"));
        assertTrue(progress.path("description").asText().contains("PATIENT"));assertFalse(retry.path("security").isEmpty());
        var accounts=doc.path("paths").path("/api/tenants/{tenantId}/accounts").path("get");
        assertEquals("分页查询本机构全部账号",accounts.path("summary").asText());
        assertTrue(accounts.path("description").asText().contains("仅ADMIN"));
        assertTrue(doc.path("components").path("schemas").path("AccountSummary").path("properties").path("patientId").path("nullable").asBoolean());
        assertTrue(doc.path("openapi").asText().startsWith("3.0."));
        assertTrue(doc.path("components").path("schemas").path("Self").path("properties").path("staffId").path("nullable").asBoolean());
        assertTrue(doc.path("components").path("schemas").path("Self").path("properties").path("patientId").path("nullable").asBoolean());
        assertTrue(doc.path("paths").has("/api/tenants/{tenantId}/patients/me"));
        assertTrue(doc.path("paths").path("/api/tenants/{tenantId}/patients/{id}").path("get").path("description").asText().contains("PATIENT"));
        var newPatientAccount=doc.path("components").path("schemas").path("NewPatientAccount");
        assertTrue(newPatientAccount.path("required").toString().contains("username"));
        assertTrue(newPatientAccount.path("required").toString().contains("password"));
        assertTrue(doc.path("paths").path("/api/tenants/{tenantId}/patients/{patientId}/account").path("post").path("responses").has("409"));
        var passwordChange=doc.path("components").path("schemas").path("PatientPasswordChange");
        assertTrue(passwordChange.path("required").toString().contains("currentPassword"));
        assertTrue(passwordChange.path("required").toString().contains("newPassword"));
        assertTrue(passwordChange.path("properties").path("currentPassword").path("writeOnly").asBoolean());
        assertTrue(doc.path("paths").path("/api/tenants/{tenantId}/patients/me/password").path("put").path("responses").has("204"));
        assertTrue(doc.path("paths").path("/api/tenants/{tenantId}/patients/me/password").path("put").path("responses").has("429"));
        assertTrue(doc.path("paths").has("/api/tenants/{tenantId}/auth-events"));
        var authEvent=doc.path("components").path("schemas").path("AuthEvent");
        assertFalse(authEvent.toString().toLowerCase().contains("password"));
        assertFalse(authEvent.toString().toLowerCase().contains("token"));
        assertTrue(doc.path("components").path("schemas").path("Credentials").path("properties").path("password").path("description").asText().contains("不得记录"));
        assertTrue(doc.path("paths").has("/api/auth/login"));
        assertTrue(doc.path("paths").path("/api/auth/login").path("post").path("responses").has("429"));
        assertTrue(doc.path("paths").path("/api/tenants/{tenantId}/departments/{id}").path("get").path("description").asText().contains("EXAM_STAFF"));
        assertTrue(doc.path("paths").path("/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}").path("get").path("description").asText().contains("EXAM_STAFF"));
        var duration=doc.path("paths").path("/api/tenants/{tenantId}/exam-items/{id}/service-duration");
        assertEquals(1,duration.path("put").path("requestBody").path("content").path("application/json")
            .path("schema").path("properties").path("serviceDurationSeconds").path("minimum").asInt());
        assertTrue(doc.path("components").path("securitySchemes").has("bearerAuth"));
        mappings.getHandlerMethods().forEach((mapping,handler)->mapping.getPatternValues().stream().filter(p->p.startsWith("/api/")).forEach(p->{
            assertTrue(doc.path("paths").has(p),"Missing API path "+p);
            for(var method:mapping.getMethodsCondition().getMethods()) assertTrue(doc.path("paths").path(p).has(method.name().toLowerCase()),"Missing method "+p+method);
        }));
        assertEquals(1,doc.path("components").path("schemas").path("AccountState").path("properties").path("expectedVersion").path("minimum").asInt());
        assertTrue(doc.path("paths").path("/api/tenants/{tenantId}/accounts/{id}").path("patch").path("responses").has("409"));
        assertTrue(doc.path("paths").path("/api/tenants/{tenantId}/patients").path("post").path("responses").has("201"));
        assertTrue(doc.path("paths").path("/api/auth/logout").path("post").path("responses").has("204"));
        assertFalse(doc.toString().contains("sessionHash"));
        assertFalse(doc.toString().contains("password_hash"));
        var reset=doc.path("paths").path("/api/tenants/{tenantId}/accounts/{id}/password").path("put");
        assertTrue(reset.path("responses").has("409"));
        var resetSchema=doc.path("components").path("schemas").path("ResetPassword");
        assertTrue(resetSchema.path("properties").path("password").path("writeOnly").asBoolean());
        assertTrue(resetSchema.path("required").toString().contains("expectedVersion"));
        var roleSet=doc.path("components").path("schemas").path("RoleSet");
        assertTrue(roleSet.path("required").toString().contains("roles"));
        assertTrue(roleSet.path("required").toString().contains("expectedVersion"));
        assertEquals(2,roleSet.path("properties").path("roles").path("maxItems").asInt());
        assertEquals(1,roleSet.path("properties").path("roles").path("minItems").asInt());
        assertTrue(roleSet.path("properties").path("roles").path("uniqueItems").asBoolean());
        assertTrue(doc.path("paths").path("/api/tenants/{tenantId}/accounts/{id}/roles").path("put").path("responses").has("409"));
        var staffStatus=doc.path("components").path("schemas").path("StaffStatus");
        assertTrue(staffStatus.path("properties").path("active").path("description").asText().contains("工作人员"));
        assertTrue(staffStatus.path("properties").path("version").path("description").asText().contains("工作人员档案"));
        var staffStatusUpdate=doc.path("components").path("schemas").path("StaffStatusUpdate");
        assertTrue(staffStatusUpdate.path("properties").path("active").path("description").asText().contains("工作人员"));
        assertTrue(staffStatusUpdate.path("required").toString().contains("active"));
        assertTrue(staffStatusUpdate.path("required").toString().contains("expectedVersion"));
        assertTrue(doc.path("paths").path("/api/tenants/{tenantId}/departments/{departmentId}/staff/{id}/status").path("patch").path("responses").has("409"));
        var requirements=doc.path("paths").path("/api/tenants/{tenantId}/exam-items/{id}/resource-requirements").path("put").path("requestBody").path("content").path("application/json").path("schema");
        assertEquals(2,requirements.path("properties").path("staff").path("maxItems").asInt());
        var requirementResult=doc.path("components").path("schemas").path("ExamResourceRequirements");
        assertTrue(requirementResult.path("properties").path("roomQuantity").path("nullable").asBoolean());
        assertTrue(requirementResult.path("properties").path("configured").path("description").asText().contains("尚未配置"));
        assertTrue(requirementResult.path("properties").path("version").path("description").asText().contains("共享exam_item"));
        assertEquals(401,http.getForEntity("/api/tenants/me",String.class).getStatusCode().value());
        assertEquals(200,http.getForEntity("/swagger-ui/index.html",String.class).getStatusCode().value());
        var output=java.nio.file.Path.of(System.getenv().getOrDefault("MEDSLOT_OPENAPI_OUTPUT","../../contracts/http/接口定义.json"));
        java.nio.file.Files.createDirectories(output.getParent());
        java.nio.file.Files.writeString(output,doc.toPrettyString());
        var script=System.getenv("MEDSLOT_OPENAPI_EXPORT_SCRIPT");
        if(script!=null) {
            var process=new ProcessBuilder("powershell.exe","-NoProfile","-ExecutionPolicy","Bypass","-File",script,"-BaseUri","http://127.0.0.1:"+port,"-OutputPath",output.toAbsolutePath().toString()).redirectErrorStream(true).start();
            try {
                assertTrue(process.waitFor(40,TimeUnit.SECONDS),"Export script timeout");
                assertEquals(0,process.exitValue(),new String(process.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));
                var exported=new com.fasterxml.jackson.databind.ObjectMapper().readTree(output.toFile());
                assertEquals(doc,exported,"Export must preserve all fields and UTF-8 text exactly");
            } finally {if(process.isAlive())process.destroyForcibly();}
        }
    }
}
