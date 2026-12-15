package com.medslot.server.availability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.availability.ResourceSearchRequest;
import com.medslot.infrastructure.availability.ResourceSearchResponse.ResourceSearchResult;
import com.medslot.infrastructure.availability.ResourceSearchService;
import com.medslot.infrastructure.availability.SearchBudgets;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("identity")
class ResourceSearchIT {
    static final String SCHEMA = "search_" + UUID.randomUUID().toString().replace("-", "");
    static final String PASSWORD = "Synthetic-password-91";
    static final Instant START = Instant.parse("2030-01-15T09:00:00Z");
    static final Instant END = Instant.parse("2030-01-15T11:00:00Z");
    static final LocalDate DAY = LocalDate.parse("2030-01-15");
    @Autowired IdentityService service;
    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper objectMapper;

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) { r.add("medslot.db.schema", () -> SCHEMA); }
    static JdbcTemplate jdbc() { var ds = DatabaseMigrations.environmentDataSource(); ds.setCurrentSchema(SCHEMA + ",public"); return new JdbcTemplate(ds); }
    @AfterAll static void clean() { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }

    Actor actor; String token; HttpHeaders headers; String base; UUID tenantId; UUID department; UUID patient;
    UUID exam; UUID room; UUID combination; UUID orderId; UUID itemId; UUID ruleRef; String ruleDigest;

    static BookingRules rules(String zone, LocalDate day) {
        return new BookingRules(zone, day, day, 0, 2_147_483_647, true, 0, true, 0, true, true, 600, 0,
            WaitlistOrder.REGISTRATION_ORDER);
    }

    @BeforeEach
    void setup() {
        var t = service.bootstrap("search-" + UUID.randomUUID().toString().substring(0, 8), "Demo", "admin", PASSWORD);
        tenantId = t.id();
        token = service.login(t.key(), "admin", PASSWORD).token();
        actor = service.authenticate(token);
        headers = new HttpHeaders(); headers.setBearerAuth(token);
        base = "/api/tenants/" + tenantId;
        department = service.createDepartment(actor, tenantId, "imaging", "Imaging").id();
        patient = service.createPatient(actor, tenantId, "patient-01", "Synthetic Patient").id();
        exam = service.createExamItem(actor, tenantId, "exam-01", "Synthetic exam", "imaging", "").id();
        room = service.createRoom(actor, tenantId, department, "room-01", "Room 1").id();
        service.replaceRoomExamItems(actor, tenantId, department, room, 1, List.of(exam));
        service.replaceExamResourceRequirements(actor, tenantId, exam, 1, 1, List.of(), List.of());
        service.editExamItemDuration(actor, tenantId, exam, 1800, 2);
        service.replaceExamOccupationOffsets(actor, tenantId, exam, 3,
            Arrays.stream(OccupationResourceKind.values()).map(k -> new OccupationOffset(k, 0, 0)).toList());
        combination = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, exam, 4,
            List.of(new ResourceCombination(combination, List.of(), List.of(), List.of(room))), List.of());
        service.replaceResourceCalendar(actor, tenantId, CalendarResourceKind.ROOM, room, DAY,
            service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version(), "UTC",
            List.of(new CalendarWindow(START, END)), List.of());
        service.replaceBookingPolicy(actor, tenantId, exam, 5, rules("UTC", DAY));
        service.putResourceQuota(actor, tenantId, QuotaResourceKind.ROOM, room, DAY, "UTC", 10, 0, 0);
        var snapshot = service.publishExamRule(actor, tenantId, exam, 6, "Synthetic published rule");
        ruleRef = snapshot.id(); ruleDigest = snapshot.digest();
        itemId = UUID.randomUUID(); orderId = UUID.randomUUID();
        service.createExamOrder(actor, tenantId, orderId, patient, List.of(new OrderItemInput(itemId, exam, List.of())));
    }

    Map<String, Object> request() {
        var item = new LinkedHashMap<String, Object>();
        item.put("itemId", itemId); item.put("ruleRef", ruleRef); item.put("ruleDigest", ruleDigest);
        var body = new LinkedHashMap<String, Object>();
        body.put("orderId", orderId); body.put("expectedRevision", 1);
        body.put("items", List.of(item));
        body.put("windowStart", START.toString()); body.put("windowEnd", END.toString());
        return body;
    }

    ResourceSearchRequest.Request modelRequest() {
        return new ResourceSearchRequest.Request(orderId, 1,
            List.of(new ResourceSearchRequest.Item(itemId, ruleRef, ruleDigest, null, null)),
            START, END, List.of());
    }

    ResponseEntity<JsonNode> search(Object body) {
        return http.exchange(base + "/resource-search", HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    static SearchBudgets budgets(int maxEnum, int maxUnits, int maxRows, int maxDomains, int maxBytes, Duration compute) {
        return new SearchBudgets(20, Duration.ofHours(168), maxEnum, maxUnits, maxRows, maxDomains, maxBytes,
            Duration.ofSeconds(3), Duration.ofSeconds(5), compute);
    }
    static SearchBudgets normalBudgets() { return budgets(2000, 20000, 200000, 50000, 8 * 1024 * 1024, Duration.ofSeconds(5)); }

    record Simple(UUID exam, UUID room, UUID combination, UUID ruleRef, String digest, UUID orderId, UUID itemId) {}

    Simple simple(String code, boolean withPolicy, boolean withQuota, boolean publish, int durationSeconds, String zone, LocalDate day) {
        UUID newExam = service.createExamItem(actor, tenantId, "exam-" + code, "Synthetic", "imaging", "").id();
        UUID newRoom = service.createRoom(actor, tenantId, department, "room-" + code, "Room").id();
        service.replaceRoomExamItems(actor, tenantId, department, newRoom, 1, List.of(newExam));
        service.replaceExamResourceRequirements(actor, tenantId, newExam, 1, 1, List.of(), List.of());
        service.editExamItemDuration(actor, tenantId, newExam, durationSeconds, 2);
        service.replaceExamOccupationOffsets(actor, tenantId, newExam, 3,
            Arrays.stream(OccupationResourceKind.values()).map(k -> new OccupationOffset(k, 0, 0)).toList());
        UUID combo = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, newExam, 4,
            List.of(new ResourceCombination(combo, List.of(), List.of(), List.of(newRoom))), List.of());
        if (withPolicy) service.replaceBookingPolicy(actor, tenantId, newExam, 5, rules(zone, day));
        service.replaceResourceCalendar(actor, tenantId, CalendarResourceKind.ROOM, newRoom, day,
            service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, newRoom).version(), zone,
            List.of(new CalendarWindow(day.atStartOfDay(ZoneId.of(zone)).toInstant().plusSeconds(9 * 3600),
                day.atStartOfDay(ZoneId.of(zone)).toInstant().plusSeconds(11 * 3600))), List.of());
        if (withQuota) service.putResourceQuota(actor, tenantId, QuotaResourceKind.ROOM, newRoom, day, zone, 10, 0, 0);
        UUID ref = null; String digest = null; UUID newOrder = null; UUID newItem = null;
        if (publish) {
            var snapshot = service.publishExamRule(actor, tenantId, newExam, service.examItem(actor, tenantId, newExam).version(), "Synthetic publish");
            ref = snapshot.id(); digest = snapshot.digest();
            newItem = UUID.randomUUID(); newOrder = UUID.randomUUID();
            service.createExamOrder(actor, tenantId, newOrder, patient, List.of(new OrderItemInput(newItem, newExam, List.of())));
        }
        return new Simple(newExam, newRoom, combo, ref, digest, newOrder, newItem);
    }

    Map<String, Object> simpleRequest(Simple s, Object windowStart, Object windowEnd) {
        var item = new LinkedHashMap<String, Object>();
        item.put("itemId", s.itemId()); item.put("ruleRef", s.ruleRef()); item.put("ruleDigest", s.digest());
        var body = new LinkedHashMap<String, Object>();
        body.put("orderId", s.orderId()); body.put("expectedRevision", 1); body.put("items", List.of(item));
        body.put("windowStart", windowStart.toString()); body.put("windowEnd", windowEnd.toString());
        return body;
    }

    @Test
    void configurationOnlySnapshotReturnsUnknownWithoutInventingAvailability() {
        var response = search(request());
        assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
        var body = response.getBody();
        assertNotNull(body);
        assertEquals("CONFIGURATION_ONLY", body.path("coverage").asText());
        assertEquals("UNKNOWN", body.path("status").asText());
        assertEquals("NONEMPTY", body.path("configurationOutcome").asText(), body.toPrettyString());
        assertTrue(body.path("reasons").toString().contains("AUTHORITY_SOURCE_NOT_READY"));
        assertTrue(body.path("limitations").toString().contains("GLOBAL_DATE_VERSION"));
        assertEquals("READY", body.path("sourceCoverage").path("CONFIGURATION").path("status").asText());
        for (var source : List.of("ALLOCATIONS", "PATIENT_BLOCKS", "ACTUAL_USAGE", "STOCK_BALANCE", "QUOTA_BALANCE")) {
            assertEquals("MISSING", body.path("sourceCoverage").path(source).path("status").asText(), source);
            assertFalse(body.path("sourceCoverage").path(source).path("scope").asText().isEmpty());
        }
        assertFalse(body.has("availableSlots"));
        assertFalse(body.has("plan"));
        assertFalse(body.has("hold"));
        assertFalse(body.toString().contains("sessionHash"));
        var candidates = body.path("configurationCandidates");
        assertEquals(1, candidates.size());
        var candidate = candidates.get(0);
        assertEquals(itemId.toString(), candidate.path("itemId").asText());
        assertEquals(combination.toString(), candidate.path("combinationId").asText());
        assertEquals(room.toString(), candidate.path("units").get(0).path("unitId").asText());
        var domains = candidate.path("startDomains");
        assertEquals(1, domains.size());
        assertEquals("2030-01-15T09:00:00Z", domains.get(0).path("earliest").asText());
        assertEquals("2030-01-15T10:30:00Z", domains.get(0).path("latest").asText());
        assertEquals("2030-01-15", domains.get(0).path("localDate").asText());
        assertEquals("UTC", domains.get(0).path("zoneId").asText());
        assertTrue(body.path("completeWithinRequest").asBoolean());
        assertEquals("2030-01-15", candidate.path("businessDates").get(0).asText());
        assertEquals(1, body.path("sourceVersions").path("resources").size());
        assertEquals(1, body.path("sourceVersions").path("quotaDefinitions").size());
    }

    @Test
    void permissionsTenantScopeUnknownObjectsAndRevokedSession() {
        var body = request();
        var noAuth = http.exchange(base + "/resource-search", HttpMethod.POST, new HttpEntity<>(body, new HttpHeaders()), JsonNode.class);
        assertEquals(401, noAuth.getStatusCode().value());

        service.createPatientAccount(actor, tenantId, patient, "search-patient", PASSWORD);
        String patientToken = service.login(service.tenant(actor, tenantId).key(), "search-patient", PASSWORD).token();
        HttpHeaders patientHeaders = new HttpHeaders(); patientHeaders.setBearerAuth(patientToken);
        var patientCall = http.exchange(base + "/resource-search", HttpMethod.POST, new HttpEntity<>(body, patientHeaders), JsonNode.class);
        assertEquals(403, patientCall.getStatusCode().value());

        UUID staff = service.createStaff(actor, tenantId, department, "staff-01", "Staff").id();
        service.createStaffAccount(actor, tenantId, staff, "search-staff", PASSWORD);
        String staffToken = service.login(service.tenant(actor, tenantId).key(), "search-staff", PASSWORD).token();
        HttpHeaders staffHeaders = new HttpHeaders(); staffHeaders.setBearerAuth(staffToken);
        var staffCall = http.exchange(base + "/resource-search", HttpMethod.POST, new HttpEntity<>(body, staffHeaders), JsonNode.class);
        assertEquals(403, staffCall.getStatusCode().value());

        var other = service.bootstrap("other-" + UUID.randomUUID().toString().substring(0, 8), "Other", "admin", PASSWORD);
        String otherToken = service.login(other.key(), "admin", PASSWORD).token();
        HttpHeaders otherHeaders = new HttpHeaders(); otherHeaders.setBearerAuth(otherToken);
        var crossTenant = http.exchange(base + "/resource-search", HttpMethod.POST, new HttpEntity<>(body, otherHeaders), JsonNode.class);
        assertEquals(403, crossTenant.getStatusCode().value());

        var unknownOrder = request();
        unknownOrder.put("orderId", UUID.randomUUID());
        assertEquals(404, search(unknownOrder).getStatusCode().value());

        var unknownItem = request();
        var itemUnknown = new LinkedHashMap<String, Object>();
        itemUnknown.put("itemId", UUID.randomUUID()); itemUnknown.put("ruleRef", ruleRef); itemUnknown.put("ruleDigest", ruleDigest);
        unknownItem.put("items", List.of(itemUnknown));
        assertEquals(404, search(unknownItem).getStatusCode().value());

        // Complete item set is required; omitting an order item cannot bypass item/budget limits.
        UUID order2 = UUID.randomUUID(), itemA = UUID.randomUUID(), itemB = UUID.randomUUID();
        service.createExamOrder(actor, tenantId, order2, patient,
            List.of(new OrderItemInput(itemA, exam, List.of()), new OrderItemInput(itemB, exam, List.of())));
        var incomplete = request();
        incomplete.put("orderId", order2);
        var onlyA = new LinkedHashMap<String, Object>();
        onlyA.put("itemId", itemA); onlyA.put("ruleRef", ruleRef); onlyA.put("ruleDigest", ruleDigest);
        incomplete.put("items", List.of(onlyA));
        assertEquals(400, search(incomplete).getStatusCode().value());

        String secondToken = service.login(service.tenant(actor, tenantId).key(), "admin", PASSWORD).token();
        service.logout(secondToken);
        HttpHeaders revoked = new HttpHeaders(); revoked.setBearerAuth(secondToken);
        assertEquals(401, http.exchange(base + "/resource-search", HttpMethod.POST, new HttpEntity<>(body, revoked), JsonNode.class).getStatusCode().value());
    }

    @Test
    void inputValidationIsStrict400() {
        List<java.util.function.Consumer<Map<String, Object>>> mutations = new ArrayList<>();
        mutations.add(b -> b.put("extra", true));
        mutations.add(b -> b.remove("orderId"));
        mutations.add(b -> b.put("expectedRevision", 0));
        mutations.add(b -> b.put("expectedRevision", 1.5));
        mutations.add(b -> b.put("expectedRevision", "1"));
        mutations.add(b -> b.put("windowStart", END.toString()));
        mutations.add(b -> { b.put("windowStart", "2030-01-15T10:00:00Z"); b.put("windowEnd", "2030-01-15T09:00:00Z"); });
        mutations.add(b -> b.put("windowStart", "2030-01-15T09:00:00.0000001Z"));
        mutations.add(b -> b.put("windowEnd", "2030-01-22T09:00:01Z"));
        mutations.add(b -> ((List<Map<String, Object>>) b.get("items")).get(0).put("extra", 1));
        mutations.add(b -> ((List<Map<String, Object>>) b.get("items")).get(0).put("ruleDigest", "abc"));
        mutations.add(b -> ((List<Map<String, Object>>) b.get("items")).get(0).put("equipmentIds", "not-array"));
        mutations.add(b -> ((List<Map<String, Object>>) b.get("items")).get(0).put("staffResourceIds", null));
        mutations.add(b -> {
            var item = (Map<String, Object>) ((List<?>) b.get("items")).get(0);
            item.put("equipmentIds", List.of(UUID.randomUUID(), UUID.randomUUID()));
            item.put("staffResourceIds", List.of(UUID.randomUUID()));
            b.put("allowedSubstitutions", List.of(Map.of("combinationId", combination, "resourceKind", "ROOM",
                "sourceId", UUID.randomUUID(), "targetId", UUID.randomUUID())));
        });
        mutations.add(b -> b.put("allowedSubstitutions", List.of(Map.of("combinationId", combination, "resourceKind", "EQUIPMENT",
            "sourceId", UUID.randomUUID(), "targetId", UUID.randomUUID(), "extra", 1))));
        mutations.add(b -> {
            UUID same = UUID.randomUUID();
            b.put("allowedSubstitutions", List.of(Map.of("combinationId", combination, "resourceKind", "EQUIPMENT",
                "sourceId", same, "targetId", same)));
        });
        for (int i = 0; i < mutations.size(); i++) {
            var body = request();
            mutations.get(i).accept(body);
            assertEquals(400, search(body).getStatusCode().value(), "mutation " + i);
        }
        var duplicateItem = request();
        var item = new LinkedHashMap<String, Object>();
        item.put("itemId", itemId); item.put("ruleRef", ruleRef); item.put("ruleDigest", ruleDigest);
        duplicateItem.put("items", List.of(item, item));
        assertEquals(400, search(duplicateItem).getStatusCode().value());
        var tooMany = request();
        var many = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < 21; i++) {
            var entry = new LinkedHashMap<String, Object>();
            entry.put("itemId", UUID.randomUUID()); entry.put("ruleRef", ruleRef); entry.put("ruleDigest", ruleDigest);
            many.add(entry);
        }
        tooMany.put("items", many);
        assertEquals(400, search(tooMany).getStatusCode().value());
    }

    @Test
    void staleRevisionRefDigestNewPublicationAndOrderRefresh() {
        var stale = request(); stale.put("expectedRevision", 2);
        assertEquals(409, search(stale).getStatusCode().value());
        var wrongRef = request();
        ((Map<String, Object>) ((List<?>) wrongRef.get("items")).get(0)).put("ruleRef", UUID.randomUUID());
        assertEquals(409, search(wrongRef).getStatusCode().value());
        var wrongDigest = request();
        ((Map<String, Object>) ((List<?>) wrongDigest.get("items")).get(0)).put("ruleDigest", "0".repeat(64));
        assertEquals(409, search(wrongDigest).getStatusCode().value());

        // Changing the mutable draft after publication is legal and does not change the frozen rule.
        service.editExamItemDuration(actor, tenantId, exam, 3600, 6);
        var draftResponse = search(request());
        assertEquals(200, draftResponse.getStatusCode().value());
        var draftBody = draftResponse.getBody();
        assertEquals("2030-01-15T10:30:00Z", draftBody.path("configurationCandidates").get(0)
            .path("startDomains").get(0).path("latest").asText());
        assertEquals(6, draftBody.path("refs").get(0).path("sourceVersion").asInt());
        assertEquals("UNKNOWN", draftBody.path("status").asText());

        var second = service.publishExamRule(actor, tenantId, exam, 7, "Second publication");
        // New effective publication makes the old bound reference stale for new commitments/diagnostics.
        assertEquals(409, search(request()).getStatusCode().value());

        var refreshedOrder = service.refreshExamOrderRules(actor, tenantId, orderId, 1,
            List.of(new OrderItemInput(itemId, exam, List.of())));
        assertEquals(2, refreshedOrder.revision());
        var refreshedItem = new LinkedHashMap<String, Object>();
        refreshedItem.put("itemId", itemId); refreshedItem.put("ruleRef", second.id()); refreshedItem.put("ruleDigest", second.digest());
        var refreshedRequest = request();
        refreshedRequest.put("expectedRevision", 2); refreshedRequest.put("items", List.of(refreshedItem));
        var refreshedResponse = search(refreshedRequest);
        assertEquals(200, refreshedResponse.getStatusCode().value(), String.valueOf(refreshedResponse.getBody()));
        assertEquals("2030-01-15T10:00:00Z", refreshedResponse.getBody().path("configurationCandidates").get(0)
            .path("startDomains").get(0).path("latest").asText());
        var oldRevision = new LinkedHashMap<>(refreshedRequest); oldRevision.put("expectedRevision", 1);
        assertEquals(409, search(oldRevision).getStatusCode().value());
        refreshedRequest.put("items", List.of(refreshedItem));
        ((Map<String, Object>) ((List<?>) refreshedRequest.get("items")).get(0)).put("ruleRef", ruleRef);
        ((Map<String, Object>) ((List<?>) refreshedRequest.get("items")).get(0)).put("ruleDigest", ruleDigest);
        assertEquals(409, search(refreshedRequest).getStatusCode().value());
    }

    @Test
    void missingPolicyFormatOneMissingQuotaAndExplicitEmptyOpenAreTruthful() {
        var noPolicy = simple("nopolicy", false, true, true, 1800, "UTC", DAY);
        var noPolicyResponse = search(simpleRequest(noPolicy, START, END));
        assertEquals(200, noPolicyResponse.getStatusCode().value());
        var np = noPolicyResponse.getBody();
        assertEquals("INCOMPLETE", np.path("configurationOutcome").asText());
        assertEquals("UNKNOWN", np.path("status").asText());
        assertTrue(np.path("reasons").toString().contains("MISSING_POLICY"));
        assertFalse(np.path("completeWithinRequest").asBoolean());
        assertEquals(0, np.path("configurationCandidates").size());
        assertFalse(np.toString().contains("NO_SOLUTION"));

        var noQuota = simple("noquota", true, false, true, 1800, "UTC", DAY);
        var noQuotaBody = search(simpleRequest(noQuota, START, END)).getBody();
        assertEquals("INCOMPLETE", noQuotaBody.path("configurationOutcome").asText());
        assertTrue(noQuotaBody.path("reasons").toString().contains("MISSING_QUOTA_DEFINITION"));
        assertFalse(noQuotaBody.path("completeWithinRequest").asBoolean());
        assertEquals(1, noQuotaBody.path("configurationCandidates").size());
        assertTrue(noQuotaBody.path("limitations").toString().contains("QUOTA_DEFINITION"));

        // Historical format 1 payload lacks bookingPolicy and must report MISSING_POLICY, not auto-fill infinity.
        var legacy = simple("legacy", false, false, false, 1800, "UTC", DAY);
        String offsetsJson = "[{\"resource_kind\":\"EQUIPMENT\",\"before_seconds\":0,\"after_seconds\":0},"
            + "{\"resource_kind\":\"STAFF\",\"before_seconds\":0,\"after_seconds\":0},"
            + "{\"resource_kind\":\"ROOM\",\"before_seconds\":0,\"after_seconds\":0},"
            + "{\"resource_kind\":\"PATIENT\",\"before_seconds\":0,\"after_seconds\":0}]";
        String rawPayload = "{\"formatVersion\":1,\"exam\":{\"service_duration_seconds\":1800},\"roomQuantity\":1,"
            + "\"equipment\":[],\"staff\":[],\"offsets\":" + offsetsJson + ",\"dependencies\":[],"
            + "\"combinations\":[{\"id\":\"" + legacy.combination() + "\",\"equipmentIds\":[],\"staffResourceIds\":[],\"roomIds\":[\"" + legacy.room() + "\"]}],"
            + "\"substitutions\":[]}";
        String canonical = jdbc().queryForObject("SELECT (?::jsonb)::text", String.class, rawPayload);
        String digest = IdentityService.digest(canonical);
        UUID legacyRef = UUID.randomUUID();
        jdbc().update("""
            INSERT INTO exam_rule_snapshot(tenant_id,id,exam_item_id,source_version,format_version,payload,digest,published_by,change_reason)
            VALUES (?,?,?,1,1,?::jsonb,?,?,'Synthetic legacy format 1')
            """, tenantId, legacyRef, legacy.exam(), payloadForInsert(canonical), digest, actor.id());
        UUID legacyItem = UUID.randomUUID(), legacyOrder = UUID.randomUUID();
        service.createExamOrder(actor, tenantId, legacyOrder, patient, List.of(new OrderItemInput(legacyItem, legacy.exam(), List.of())));
        var legacyItemNode = new LinkedHashMap<String, Object>();
        legacyItemNode.put("itemId", legacyItem); legacyItemNode.put("ruleRef", legacyRef); legacyItemNode.put("ruleDigest", digest);
        var legacyBody = new LinkedHashMap<String, Object>();
        legacyBody.put("orderId", legacyOrder); legacyBody.put("expectedRevision", 1); legacyBody.put("items", List.of(legacyItemNode));
        legacyBody.put("windowStart", START.toString()); legacyBody.put("windowEnd", END.toString());
        var legacyResponse = search(legacyBody);
        assertEquals(200, legacyResponse.getStatusCode().value(), String.valueOf(legacyResponse.getBody()));
        assertEquals("INCOMPLETE", legacyResponse.getBody().path("configurationOutcome").asText());
        assertTrue(legacyResponse.getBody().path("reasons").toString().contains("MISSING_POLICY"));

        // Explicit empty OPEN is configuration EMPTY, not infinite availability and not global infeasible.
        long version = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.replaceResourceCalendar(actor, tenantId, CalendarResourceKind.ROOM, room, DAY, version, "UTC", List.of(), List.of());
        var emptyResponse = search(request());
        assertEquals(200, emptyResponse.getStatusCode().value());
        var emptyBody = emptyResponse.getBody();
        assertEquals("EMPTY", emptyBody.path("configurationOutcome").asText());
        assertTrue(emptyBody.path("completeWithinRequest").asBoolean());
        assertEquals(0, emptyBody.path("configurationCandidates").size());
        assertTrue(emptyBody.path("reasons").toString().contains("AUTHORITY_SOURCE_NOT_READY"));
        assertFalse(emptyBody.toString().contains("NO_SOLUTION"));
        assertFalse(emptyBody.toString().contains("availableSlots"));
    }

    // Helper keeps the SQL parameter as text so canonical jsonb text is stored unchanged.
    private static String payloadForInsert(String canonical) { return canonical; }

    @Test
    void budgetCutoffsAreExplicitIncompleteUnknownAndResponseBudgetTrimsPrefix() throws Exception {
        long version = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.increaseResourceCapacity(actor, tenantId, CalendarResourceKind.ROOM, room, version, 2);
        var req = modelRequest();
        var defaultService = new ResourceSearchService(service, normalBudgets(), objectMapper);
        var full = defaultService.search(actor, tenantId, req);
        assertEquals("NONEMPTY", full.configurationOutcome());
        assertEquals(2, full.configurationCandidates().size());

        var enumeration = new ResourceSearchService(service, budgets(1, 20000, 200000, 50000, 8 * 1024 * 1024, Duration.ofSeconds(5)), objectMapper)
            .search(actor, tenantId, req);
        assertEquals("INCOMPLETE", enumeration.configurationOutcome());
        assertFalse(enumeration.completeWithinRequest());
        assertTrue(enumeration.reasons().contains("BUDGET_EXHAUSTED"));
        assertTrue(enumeration.limitations().stream().anyMatch(l -> l.dimension().equals("CONFIGURATION_ENUMERATION")
            && l.limit() == 1L && l.observed() == 2L));
        assertEquals(1, enumeration.configurationCandidates().size());

        var units = new ResourceSearchService(service, budgets(2000, 1, 200000, 50000, 8 * 1024 * 1024, Duration.ofSeconds(5)), objectMapper)
            .search(actor, tenantId, req);
        assertEquals("INCOMPLETE", units.configurationOutcome());
        assertTrue(units.limitations().stream().anyMatch(l -> l.dimension().equals("SELECTED_UNITS")
            && l.limit() == 1L && l.observed() == 2L));

        var domains = new ResourceSearchService(service, budgets(2000, 20000, 200000, 1, 8 * 1024 * 1024, Duration.ofSeconds(5)), objectMapper)
            .search(actor, tenantId, req);
        assertEquals("INCOMPLETE", domains.configurationOutcome());
        assertTrue(domains.limitations().stream().anyMatch(l -> l.dimension().equals("OUTPUT_START_DOMAINS")
            && l.limit() == 1L && l.observed() == 2L));
        assertEquals(1, domains.configurationCandidates().size());

        var computation = new ResourceSearchService(service, budgets(2000, 20000, 200000, 50000, 8 * 1024 * 1024, Duration.ofNanos(1)), objectMapper)
            .search(actor, tenantId, req);
        assertEquals("INCOMPLETE", computation.configurationOutcome());
        assertTrue(computation.reasons().contains("BUDGET_EXHAUSTED"));
        assertTrue(computation.limitations().stream().anyMatch(l -> l.dimension().equals("COMPUTATION_TIME")));
        assertFalse(computation.completeWithinRequest());

        int initialBytes = objectMapper.writeValueAsBytes(full).length;
        int responseLimit = initialBytes - 1;
        var trimmed = new ResourceSearchService(service, budgets(2000, 20000, 200000, 50000, responseLimit, Duration.ofSeconds(5)), objectMapper)
            .search(actor, tenantId, req);
        assertEquals("INCOMPLETE", trimmed.configurationOutcome());
        assertEquals("UNKNOWN", trimmed.status());
        assertFalse(trimmed.completeWithinRequest());
        assertTrue(trimmed.reasons().contains("BUDGET_EXHAUSTED"));
        assertTrue(trimmed.limitations().stream().anyMatch(l -> l.dimension().equals("RESPONSE_BYTES")
            && l.limit() == (long) responseLimit && l.observed() == (long) initialBytes));
        assertTrue(trimmed.configurationCandidates().size() < full.configurationCandidates().size());
        assertTrue(objectMapper.writeValueAsBytes(trimmed).length <= responseLimit);

        // Row limit probe: two interval rows exceed a budget of one.
        long roomVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.replaceResourceCalendar(actor, tenantId, CalendarResourceKind.ROOM, room, DAY, roomVersion, "UTC",
            List.of(new CalendarWindow(START, Instant.parse("2030-01-15T10:00:00Z")),
                new CalendarWindow(Instant.parse("2030-01-15T10:00:00Z"), END)), List.of());
        var rows = new ResourceSearchService(service, budgets(2000, 20000, 1, 50000, 8 * 1024 * 1024, Duration.ofSeconds(5)), objectMapper)
            .search(actor, tenantId, req);
        assertEquals("INCOMPLETE", rows.configurationOutcome());
        assertTrue(rows.reasons().contains("BUDGET_EXHAUSTED"));
        assertTrue(rows.limitations().stream().anyMatch(l -> l.dimension().equals("INTERVAL_ROWS")
            && l.limit() == 1L && l.observed() == 2L));
        assertEquals(0, rows.configurationCandidates().size());
    }

    @Test
    void responseBudgetBoundaryRejectsOversizedMinimalBodyAndNeverReturnsOversized200() throws Exception {
        var req = modelRequest();
        // Tiny budget cannot fit even a minimal valid response -> must fail with ResourceSearchUnavailable (503), never oversized 200.
        assertThrows(com.medslot.infrastructure.availability.ResourceSearchUnavailable.class, () ->
            new ResourceSearchService(service, budgets(2000, 20000, 200000, 50000, 64, Duration.ofSeconds(5)), objectMapper)
                .search(actor, tenantId, req));

        // Measure the minimal valid response when candidates and source versions are empty, then test exact and minus-1 byte.
        var full = new ResourceSearchService(service, normalBudgets(), objectMapper).search(actor, tenantId, req);
        int fullBytes = objectMapper.writeValueAsBytes(full).length;
        // Exact budget for full response must succeed and fit exactly.
        var exactFull = new ResourceSearchService(service, budgets(2000, 20000, 200000, 50000, fullBytes, Duration.ofSeconds(5)), objectMapper)
            .search(actor, tenantId, req);
        assertEquals("NONEMPTY", exactFull.configurationOutcome());
        assertEquals(fullBytes, objectMapper.writeValueAsBytes(exactFull).length);

        // Find minimal valid INCOMPLETE body size by shrinking until unavailable.
        int lo = 1, hi = fullBytes;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            try {
                var r = new ResourceSearchService(service, budgets(2000, 20000, 200000, 50000, mid, Duration.ofSeconds(5)), objectMapper)
                    .search(actor, tenantId, req);
                assertTrue(objectMapper.writeValueAsBytes(r).length <= mid, "returned oversized response for limit " + mid);
                hi = mid;
            } catch (com.medslot.infrastructure.availability.ResourceSearchUnavailable expected) {
                lo = mid + 1;
            }
        }
        int minimalLimit = lo;
        assertTrue(minimalLimit > 64 && minimalLimit <= fullBytes, "minimalLimit=" + minimalLimit);
        var exactMin = new ResourceSearchService(service, budgets(2000, 20000, 200000, 50000, minimalLimit, Duration.ofSeconds(5)), objectMapper)
            .search(actor, tenantId, req);
        assertTrue(objectMapper.writeValueAsBytes(exactMin).length <= minimalLimit);
        assertEquals("INCOMPLETE", exactMin.configurationOutcome());
        assertEquals("UNKNOWN", exactMin.status());
        assertThrows(com.medslot.infrastructure.availability.ResourceSearchUnavailable.class, () ->
            new ResourceSearchService(service, budgets(2000, 20000, 200000, 50000, minimalLimit - 1, Duration.ofSeconds(5)), objectMapper)
                .search(actor, tenantId, req));

        // Real controller maps ResourceSearchUnavailable to empty-body 503 (never oversized 200 or truncated JSON).
        var tinyController = new AvailabilityController(
            new ResourceSearchService(service, budgets(2000, 20000, 200000, 50000, minimalLimit - 1, Duration.ofSeconds(5)), objectMapper));
        var mockMvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(tinyController)
            .setCustomArgumentResolvers(new org.springframework.web.method.support.HandlerMethodArgumentResolver() {
                @Override public boolean supportsParameter(org.springframework.core.MethodParameter p) {
                    return p.getParameterType().equals(Actor.class);
                }
                @Override public Object resolveArgument(org.springframework.core.MethodParameter p,
                    org.springframework.web.method.support.ModelAndViewContainer m,
                    org.springframework.web.context.request.NativeWebRequest w,
                    org.springframework.web.bind.support.WebDataBinderFactory f) { return actor; }
            }).build();
        var mvcResult = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
            .post(base + "/resource-search")
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(request())))
            .andReturn();
        assertEquals(503, mvcResult.getResponse().getStatus());
        assertEquals(0, mvcResult.getResponse().getContentAsByteArray().length);

        // Many limitations (missing quota across multiple days) exceeding byte budget must also fail with 503.
        var manyLimit = simple("manylim", false, false, true, 1800, "UTC", DAY);
        long exVer = service.examItem(actor, tenantId, manyLimit.exam()).version();
        exVer = service.replaceBookingPolicy(actor, tenantId, manyLimit.exam(), exVer,
            new BookingRules("UTC", DAY, DAY.plusDays(5), 0, 365 * 86400 * 10, true, 0, true, 0, false, false, 600, 0,
                WaitlistOrder.REGISTRATION_ORDER)).version();
        var manyRule = service.publishExamRule(actor, tenantId, manyLimit.exam(), exVer, "Multi-day policy");
        var refreshedMany = service.refreshExamOrderRules(actor, tenantId, manyLimit.orderId(), 1,
            List.of(new OrderItemInput(manyLimit.itemId(), manyLimit.exam(), List.of())));
        long rVer = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, manyLimit.room()).version();
        for (int d = 1; d <= 5; d++) {
            LocalDate day = DAY.plusDays(d);
            service.replaceResourceCalendar(actor, tenantId, CalendarResourceKind.ROOM, manyLimit.room(), day, rVer++, "UTC",
                List.of(new CalendarWindow(day.atTime(9, 0).toInstant(ZoneOffset.UTC), day.atTime(11, 0).toInstant(ZoneOffset.UTC))), List.of());
        }
        var wideReq = new ResourceSearchRequest.Request(manyLimit.orderId(), refreshedMany.revision(),
            List.of(new ResourceSearchRequest.Item(manyLimit.itemId(), manyRule.id(), manyRule.digest(), null, null)),
            START, DAY.plusDays(5).atTime(11, 0).toInstant(ZoneOffset.UTC), List.of());
        var manyFull = new ResourceSearchService(service, normalBudgets(), objectMapper).search(actor, tenantId, wideReq);
        assertTrue(manyFull.limitations().size() >= 6, "limitations=" + manyFull.limitations().size());
        assertThrows(com.medslot.infrastructure.availability.ResourceSearchUnavailable.class, () ->
            new ResourceSearchService(service, budgets(2000, 20000, 200000, 50000, minimalLimit, Duration.ofSeconds(5)), objectMapper)
                .search(actor, tenantId, wideReq));
    }

    @Test
    void sqlFailureReturns503AndNeverBecomesEmptyReady() {
        try {
            jdbc().execute("ALTER TABLE resource_calendar_window RENAME TO resource_calendar_window_hidden");
            var failure = search(request());
            assertEquals(503, failure.getStatusCode().value(), String.valueOf(failure.getBody()));
        } finally {
            jdbc().execute("ALTER TABLE resource_calendar_window_hidden RENAME TO resource_calendar_window");
        }
        var recovered = search(request());
        assertEquals(200, recovered.getStatusCode().value());
        assertEquals("NONEMPTY", recovered.getBody().path("configurationOutcome").asText());
    }
}
