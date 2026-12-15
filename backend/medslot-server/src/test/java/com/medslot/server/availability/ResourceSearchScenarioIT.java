package com.medslot.server.availability;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.time.*;
import java.time.zone.ZoneOffsetTransition;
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
class ResourceSearchScenarioIT {
    static final String SCHEMA = "search_scene_" + UUID.randomUUID().toString().replace("-", "");
    static final String PASSWORD = "Synthetic-password-91";
    @Autowired IdentityService service;
    @Autowired TestRestTemplate http;

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) { r.add("medslot.db.schema", () -> SCHEMA); }
    static JdbcTemplate jdbc() { var ds = DatabaseMigrations.environmentDataSource(); ds.setCurrentSchema(SCHEMA + ",public"); return new JdbcTemplate(ds); }
    @AfterAll static void clean() { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }

    Actor actor; String token; HttpHeaders headers; String base; UUID tenantId; UUID department; UUID patient;

    @BeforeEach
    void world() {
        var t = service.bootstrap("scene-" + UUID.randomUUID().toString().substring(0, 8), "Demo", "admin", PASSWORD);
        tenantId = t.id();
        token = service.login(t.key(), "admin", PASSWORD).token();
        actor = service.authenticate(token);
        headers = new HttpHeaders(); headers.setBearerAuth(token);
        base = "/api/tenants/" + tenantId;
        department = service.createDepartment(actor, tenantId, "imaging", "Imaging").id();
        patient = service.createPatient(actor, tenantId, "patient-01", "Synthetic Patient").id();
    }

    static BookingRules rules(String zone, LocalDate first, LocalDate last) {
        return new BookingRules(zone, first, last, 0, 2_147_483_647, true, 0, true, 0, true, true, 600, 0,
            WaitlistOrder.REGISTRATION_ORDER);
    }
    static List<OccupationOffset> offsets(OccupationOffset... specified) {
        var map = new EnumMap<OccupationResourceKind, OccupationOffset>(OccupationResourceKind.class);
        for (var o : specified) map.put(o.resourceKind(), o);
        return Arrays.stream(OccupationResourceKind.values())
            .map(k -> map.getOrDefault(k, new OccupationOffset(k, 0, 0))).toList();
    }
    record StaffRef(UUID member, UUID resource) {}
    record RuleRef(UUID ruleRef, String digest) {}

    UUID roomResource(String code, UUID exam) {
        UUID id = service.createRoom(actor, tenantId, department, "room-" + code, "Room").id();
        service.replaceRoomExamItems(actor, tenantId, department, id, 1, List.of(exam));
        return id;
    }
    UUID equipmentResource(String code, List<String> capabilities) {
        UUID id = service.createEquipment(actor, tenantId, department, "eq-" + code, "Equipment", "ct").id();
        service.replaceEquipmentCapabilities(actor, tenantId, department, id, 1, capabilities);
        return id;
    }
    StaffRef staffResource(String code, List<UUID> exams, List<UUID> equipmentIds) {
        UUID member = service.createStaff(actor, tenantId, department, "staff-" + code, "Staff").id();
        UUID resource = service.createStaffResource(actor, tenantId, department, member, StaffResourceKind.TECHNICIAN).id();
        service.replaceStaffQualifications(actor, tenantId, department, member, 1, exams, equipmentIds);
        return new StaffRef(member, resource);
    }
    UUID examWith(String code, int durationSeconds, List<OccupationOffset> offsets, int roomQuantity,
                  List<EquipmentNeed> equipmentNeeds, List<StaffNeed> staffNeeds,
                  List<ResourceCombination> combinations, List<ResourceSubstitution> substitutions, BookingRules rules) {
        UUID exam = service.createExamItem(actor, tenantId, "exam-" + code, "Synthetic", "imaging", "").id();
        service.replaceExamResourceRequirements(actor, tenantId, exam, 1, roomQuantity, equipmentNeeds, staffNeeds);
        service.editExamItemDuration(actor, tenantId, exam, durationSeconds, 2);
        service.replaceExamOccupationOffsets(actor, tenantId, exam, 3, offsets);
        return exam;
    }
    RuleRef publishAndOrder(UUID exam, UUID itemId, UUID orderId) {
        var snapshot = service.publishExamRule(actor, tenantId, exam, service.examItem(actor, tenantId, exam).version(), "Synthetic publish");
        service.createExamOrder(actor, tenantId, orderId, patient, List.of(new OrderItemInput(itemId, exam, List.of())));
        return new RuleRef(snapshot.id(), snapshot.digest());
    }
    void calendar(CalendarResourceKind kind, UUID id, LocalDate day, String zone, List<CalendarWindow> opens, List<CalendarWindow> breaks) {
        long version = service.resourceSafety(actor, tenantId, kind, id).version();
        service.replaceResourceCalendar(actor, tenantId, kind, id, day, version, zone, opens, breaks);
    }
    void quota(QuotaResourceKind kind, UUID id, LocalDate day, String zone) {
        service.putResourceQuota(actor, tenantId, kind, id, day, zone, 10, 0, 0);
    }
    Map<String, Object> item(UUID itemId, RuleRef ref) {
        var item = new LinkedHashMap<String, Object>();
        item.put("itemId", itemId); item.put("ruleRef", ref.ruleRef()); item.put("ruleDigest", ref.digest());
        return item;
    }
    Map<String, Object> body(UUID orderId, UUID itemId, RuleRef ref, Instant start, Instant end) {
        var b = new LinkedHashMap<String, Object>();
        b.put("orderId", orderId); b.put("expectedRevision", 1); b.put("items", List.of(item(itemId, ref)));
        b.put("windowStart", start.toString()); b.put("windowEnd", end.toString());
        return b;
    }
    static Map<String, Object> subObj(ResourceSubstitution s) {
        var m = new LinkedHashMap<String, Object>();
        m.put("combinationId", s.combinationId()); m.put("resourceKind", s.resourceKind().name());
        m.put("sourceId", s.sourceId()); m.put("targetId", s.targetId());
        return m;
    }
    ResponseEntity<JsonNode> post(Map<String, Object> body) {
        return http.exchange(base + "/resource-search", HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }
    JsonNode ok(Map<String, Object> body) {
        var response = post(body);
        assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
        return response.getBody();
    }

    @Test
    void offsetsIntersectAtPreciseBoundariesAndKeepSinglePointStart() {
        LocalDate day = LocalDate.parse("2030-01-15");
        Instant ws = Instant.parse("2030-01-15T09:00:00Z"), we = Instant.parse("2030-01-15T10:00:00Z");
        UUID eq = equipmentResource("ct", List.of("ct"));
        StaffRef staff = staffResource("tech", List.of(), List.of(eq));
        UUID exam = examWith("offset", 1800,
            offsets(new OccupationOffset(OccupationResourceKind.EQUIPMENT, 300, 600),
                new OccupationOffset(OccupationResourceKind.PATIENT, 600, 300)),
            1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1)),
            List.of(), List.of(), null);
        long staffVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.STAFF, staff.resource()).version();
        service.replaceStaffQualifications(actor, tenantId, department, staff.member(), staffVersion, List.of(exam), List.of(eq));
        UUID room = roomResource("offset", exam);
        service.replaceRoomEquipment(actor, tenantId, department, room, 2, List.of(eq));
        UUID combo = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, exam, 4,
            List.of(new ResourceCombination(combo, List.of(eq), List.of(staff.resource()), List.of(room))), List.of());
        service.replaceBookingPolicy(actor, tenantId, exam, 5, rules("UTC", day, day));
        calendar(CalendarResourceKind.EQUIPMENT, eq, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        calendar(CalendarResourceKind.STAFF, staff.resource(), day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        calendar(CalendarResourceKind.ROOM, room, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        quota(QuotaResourceKind.EQUIPMENT, eq, day, "UTC");
        quota(QuotaResourceKind.STAFF, staff.resource(), day, "UTC");
        quota(QuotaResourceKind.ROOM, room, day, "UTC");
        UUID itemId = UUID.randomUUID(), orderId = UUID.randomUUID();
        RuleRef ref = publishAndOrder(exam, itemId, orderId);
        var result = ok(body(orderId, itemId, ref, ws, we));
        var candidate = result.path("configurationCandidates").get(0);
        var domain = candidate.path("startDomains").get(0);
        assertEquals("2030-01-15T09:10:00Z", domain.path("earliest").asText());
        assertEquals("2030-01-15T09:20:00Z", domain.path("latest").asText());
        assertEquals(3, candidate.path("units").size());

        // Exactly one legal service start must survive as earliest == latest.
        UUID roomOnly = service.createExamItem(actor, tenantId, "exam-single", "Single", "imaging", "").id();
        UUID room2 = roomResource("single", roomOnly);
        service.replaceExamResourceRequirements(actor, tenantId, roomOnly, 1, 1, List.of(), List.of());
        service.editExamItemDuration(actor, tenantId, roomOnly, 600, 2);
        service.replaceExamOccupationOffsets(actor, tenantId, roomOnly, 3,
            offsets(new OccupationOffset(OccupationResourceKind.ROOM, 300, 600)));
        UUID combo2 = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, roomOnly, 4,
            List.of(new ResourceCombination(combo2, List.of(), List.of(), List.of(room2))), List.of());
        service.replaceBookingPolicy(actor, tenantId, roomOnly, 5, rules("UTC", day, day));
        calendar(CalendarResourceKind.ROOM, room2, day, "UTC",
            List.of(new CalendarWindow(Instant.parse("2030-01-15T09:00:00Z"), Instant.parse("2030-01-15T09:25:00Z"))), List.of());
        quota(QuotaResourceKind.ROOM, room2, day, "UTC");
        UUID item2 = UUID.randomUUID(), order2 = UUID.randomUUID();
        RuleRef ref2 = publishAndOrder(roomOnly, item2, order2);
        var single = ok(body(order2, item2, ref2, Instant.parse("2030-01-15T09:00:00Z"), Instant.parse("2030-01-15T09:25:00Z")));
        var singleDomain = single.path("configurationCandidates").get(0).path("startDomains").get(0);
        assertEquals("2030-01-15T09:05:00Z", singleDomain.path("earliest").asText());
        assertEquals("2030-01-15T09:05:00Z", singleDomain.path("latest").asText());
        assertEquals(1, single.path("configurationCandidates").get(0).path("startDomains").size());
    }

    @Test
    void adjacentOpenMergeAndSemiOpenBreakGapMaintenanceBoundaries() {
        LocalDate day = LocalDate.parse("2030-02-10");
        Instant ws = Instant.parse("2030-02-10T09:00:00Z"), we = Instant.parse("2030-02-10T10:00:00Z");
        // Adjacent OPEN intervals merge; BREAK end exactly at next boundary splits cleanly.
        UUID exam1 = examWith("merge", 600, offsets(), 1, List.of(), List.of(),
            List.of(), List.of(), null);
        UUID room1 = roomResource("merge", exam1);
        UUID combo1 = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, exam1, 4,
            List.of(new ResourceCombination(combo1, List.of(), List.of(), List.of(room1))), List.of());
        service.replaceBookingPolicy(actor, tenantId, exam1, 5, rules("UTC", day, day));
        calendar(CalendarResourceKind.ROOM, room1, day, "UTC",
            List.of(new CalendarWindow(Instant.parse("2030-02-10T09:00:00Z"), Instant.parse("2030-02-10T09:30:00Z")),
                new CalendarWindow(Instant.parse("2030-02-10T09:30:00Z"), we)),
            List.of(new CalendarWindow(Instant.parse("2030-02-10T09:20:00Z"), Instant.parse("2030-02-10T09:30:00Z"))));
        quota(QuotaResourceKind.ROOM, room1, day, "UTC");
        UUID item1 = UUID.randomUUID(), order1 = UUID.randomUUID();
        RuleRef ref1 = publishAndOrder(exam1, item1, order1);
        var merged = ok(body(order1, item1, ref1, ws, we));
        var domains1 = merged.path("configurationCandidates").get(0).path("startDomains");
        assertEquals(2, domains1.size());
        assertEquals("2030-02-10T09:00:00Z", domains1.get(0).path("earliest").asText());
        assertEquals("2030-02-10T09:10:00Z", domains1.get(0).path("latest").asText());
        assertEquals("2030-02-10T09:30:00Z", domains1.get(1).path("earliest").asText());
        assertEquals("2030-02-10T09:50:00Z", domains1.get(1).path("latest").asText());

        // A one-microsecond gap between opens is never bridged; break and maintenance adjacent union block together.
        UUID exam2 = examWith("gap", 600, offsets(), 1, List.of(), List.of(),
            List.of(), List.of(), null);
        UUID room2 = roomResource("gap", exam2);
        UUID combo2 = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, exam2, 4,
            List.of(new ResourceCombination(combo2, List.of(), List.of(), List.of(room2))), List.of());
        service.replaceBookingPolicy(actor, tenantId, exam2, 5, rules("UTC", day, day));
        calendar(CalendarResourceKind.ROOM, room2, day, "UTC",
            List.of(new CalendarWindow(Instant.parse("2030-02-10T09:00:00Z"), Instant.parse("2030-02-10T09:25:00Z")),
                new CalendarWindow(Instant.parse("2030-02-10T09:25:00.000001Z"), we)),
            List.of(new CalendarWindow(Instant.parse("2030-02-10T09:05:00Z"), Instant.parse("2030-02-10T09:10:00Z"))));
        long maintVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room2).version();
        service.replaceResourceMaintenance(actor, tenantId, CalendarResourceKind.ROOM, room2, maintVersion,
            List.of(new ResourceMaintenance(UUID.randomUUID(), Instant.parse("2030-02-10T09:10:00Z"),
                Instant.parse("2030-02-10T09:12:00Z"), "Synthetic maintenance")));
        quota(QuotaResourceKind.ROOM, room2, day, "UTC");
        UUID item2 = UUID.randomUUID(), order2 = UUID.randomUUID();
        RuleRef ref2 = publishAndOrder(exam2, item2, order2);
        var gap = ok(body(order2, item2, ref2, ws, we));
        var domains2 = gap.path("configurationCandidates").get(0).path("startDomains");
        assertEquals(2, domains2.size());
        assertEquals("2030-02-10T09:12:00Z", domains2.get(0).path("earliest").asText());
        assertEquals("2030-02-10T09:15:00Z", domains2.get(0).path("latest").asText());
        assertEquals("2030-02-10T09:25:00.000001Z", domains2.get(1).path("earliest").asText());
        assertEquals("2030-02-10T09:50:00Z", domains2.get(1).path("latest").asText());
        assertEquals("UTC", gap.path("configurationCandidates").get(0).path("startDomains").get(0).path("zoneId").asText());
    }

    @Test
    void crossDayHaloIncludesEarlierMaintenanceAndNonUtcBusinessDateDrivesQuota() {
        LocalDate day = LocalDate.parse("2030-01-16");
        Instant ws = Instant.parse("2030-01-16T00:15:00Z"), we = Instant.parse("2030-01-16T00:45:00Z");
        UUID exam = examWith("halo", 600, offsets(new OccupationOffset(OccupationResourceKind.ROOM, 900, 0)),
            1, List.of(), List.of(), List.of(), List.of(), null);
        UUID room = roomResource("halo", exam);
        UUID combo = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, exam, 4,
            List.of(new ResourceCombination(combo, List.of(), List.of(), List.of(room))), List.of());
        service.replaceBookingPolicy(actor, tenantId, exam, 5,
            rules("UTC", LocalDate.parse("2030-01-15"), LocalDate.parse("2030-01-16")));
        calendar(CalendarResourceKind.ROOM, room, LocalDate.parse("2030-01-15"), "UTC",
            List.of(new CalendarWindow(Instant.parse("2030-01-15T23:00:00Z"), Instant.parse("2030-01-16T00:00:00Z"))), List.of());
        calendar(CalendarResourceKind.ROOM, room, day, "UTC",
            List.of(new CalendarWindow(Instant.parse("2030-01-16T00:00:00Z"), Instant.parse("2030-01-16T01:00:00Z"))), List.of());
        long maintVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.replaceResourceMaintenance(actor, tenantId, CalendarResourceKind.ROOM, room, maintVersion,
            List.of(new ResourceMaintenance(UUID.randomUUID(), Instant.parse("2030-01-16T00:00:00Z"),
                Instant.parse("2030-01-16T00:07:00Z"), "Synthetic halo maintenance")));
        quota(QuotaResourceKind.ROOM, room, day, "UTC");
        UUID itemId = UUID.randomUUID(), orderId = UUID.randomUUID();
        RuleRef ref = publishAndOrder(exam, itemId, orderId);
        var result = ok(body(orderId, itemId, ref, ws, we));
        var candidate = result.path("configurationCandidates").get(0);
        var domain = candidate.path("startDomains").get(0);
        assertEquals("2030-01-16T00:22:00Z", domain.path("earliest").asText());
        assertEquals("2030-01-16T00:35:00Z", domain.path("latest").asText());
        assertEquals("2030-01-16", candidate.path("businessDates").get(0).asText());

    }

    @Test
    void nonUtcBusinessDateIsUsedForQuotaAndZoneMismatchIsDiagnostic() {
        LocalDate localDay = LocalDate.parse("2030-01-16");
        Instant ws = Instant.parse("2030-01-15T17:15:00Z"), we = Instant.parse("2030-01-15T17:45:00Z");
        UUID exam = examWith("nonutc", 600, offsets(), 1, List.of(), List.of(), List.of(), List.of(), null);
        UUID room = roomResource("nonutc", exam);
        UUID combo = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, exam, 4,
            List.of(new ResourceCombination(combo, List.of(), List.of(), List.of(room))), List.of());
        service.replaceBookingPolicy(actor, tenantId, exam, 5, rules("Asia/Shanghai", localDay, localDay));
        Instant localStart = localDay.atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
        calendar(CalendarResourceKind.ROOM, room, localDay, "Asia/Shanghai",
            List.of(new CalendarWindow(localStart, localStart.plusSeconds(3 * 3600))), List.of());
        quota(QuotaResourceKind.ROOM, room, localDay, "Asia/Shanghai");
        UUID itemId = UUID.randomUUID(), orderId = UUID.randomUUID();
        RuleRef ref = publishAndOrder(exam, itemId, orderId);
        var result = ok(body(orderId, itemId, ref, ws, we));
        assertEquals("NONEMPTY", result.path("configurationOutcome").asText());
        var candidate = result.path("configurationCandidates").get(0);
        assertEquals("2030-01-15T17:15:00Z", candidate.path("startDomains").get(0).path("earliest").asText());
        assertEquals("2030-01-15T17:35:00Z", candidate.path("startDomains").get(0).path("latest").asText());
        assertEquals("2030-01-16", candidate.path("startDomains").get(0).path("localDate").asText());
        assertEquals("Asia/Shanghai", candidate.path("startDomains").get(0).path("zoneId").asText());
        assertFalse(result.path("reasons").toString().contains("MISSING_QUOTA_DEFINITION"));

        // Bucket zone mismatch is an explicit diagnostic, not silently accepted.
        UUID exam2 = examWith("zonemismatch", 600, offsets(), 1, List.of(), List.of(), List.of(), List.of(), null);
        UUID room2 = roomResource("zonemismatch", exam2);
        UUID combo2 = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, exam2, 4,
            List.of(new ResourceCombination(combo2, List.of(), List.of(), List.of(room2))), List.of());
        service.replaceBookingPolicy(actor, tenantId, exam2, 5, rules("Asia/Shanghai", localDay, localDay));
        calendar(CalendarResourceKind.ROOM, room2, localDay, "Asia/Shanghai",
            List.of(new CalendarWindow(localStart, localStart.plusSeconds(3 * 3600))), List.of());
        quota(QuotaResourceKind.ROOM, room2, localDay, "UTC");
        UUID item2 = UUID.randomUUID(), order2 = UUID.randomUUID();
        RuleRef ref2 = publishAndOrder(exam2, item2, order2);
        var mismatch = ok(body(order2, item2, ref2, ws, we));
        assertEquals("INCOMPLETE", mismatch.path("configurationOutcome").asText());
        assertTrue(mismatch.path("reasons").toString().contains("QUOTA_ZONE_MISMATCH"));
        assertFalse(mismatch.path("completeWithinRequest").asBoolean());
    }

    @Test
    void dstSpringAndFallKeepRealDayLengthRepeatedHoursAndMicrosecondUpperBound() {
        var zone = ZoneId.of("America/New_York");
        LocalDate spring = LocalDate.of(2030, 3, 1);
        while (spring.getDayOfWeek() != DayOfWeek.SUNDAY) spring = spring.plusDays(1);
        spring = spring.plusWeeks(1); // second Sunday of March
        LocalDate fall = LocalDate.of(2030, 11, 1);
        while (fall.getDayOfWeek() != DayOfWeek.SUNDAY) fall = fall.plusDays(1); // first Sunday of November
        assertEquals(23, Duration.between(spring.atStartOfDay(zone).toInstant(),
            spring.plusDays(1).atStartOfDay(zone).toInstant()).toHours());
        assertEquals(25, Duration.between(fall.atStartOfDay(zone).toInstant(),
            fall.plusDays(1).atStartOfDay(zone).toInstant()).toHours());
        for (var pair : List.of(new LocalDate[]{spring}, new LocalDate[]{fall})) {
            LocalDate date = pair[0];
            Instant dayStart = date.atStartOfDay(zone).toInstant();
            Instant nextStart = date.plusDays(1).atStartOfDay(zone).toInstant();
            Instant nextNext = date.plusDays(2).atStartOfDay(zone).toInstant();
            UUID exam = examWith("dst-" + date, 3600, offsets(), 1, List.of(), List.of(), List.of(), List.of(), null);
            UUID room = roomResource("dst-" + date, exam);
            UUID combo = UUID.randomUUID();
            service.replaceResourcePolicy(actor, tenantId, exam, 4,
                List.of(new ResourceCombination(combo, List.of(), List.of(), List.of(room))), List.of());
            service.replaceBookingPolicy(actor, tenantId, exam, 5, rules("America/New_York", date, date));
            calendar(CalendarResourceKind.ROOM, room, date, "America/New_York",
                List.of(new CalendarWindow(dayStart, nextStart)), List.of());
            calendar(CalendarResourceKind.ROOM, room, date.plusDays(1), "America/New_York",
                List.of(new CalendarWindow(nextStart, nextNext)), List.of());
            quota(QuotaResourceKind.ROOM, room, date, "America/New_York");
            UUID itemId = UUID.randomUUID(), orderId = UUID.randomUUID();
            RuleRef ref = publishAndOrder(exam, itemId, orderId);
            Instant windowEnd = nextStart.plusSeconds(6 * 3600);
            var result = ok(body(orderId, itemId, ref, dayStart, windowEnd));
            var domain = result.path("configurationCandidates").get(0).path("startDomains").get(0);
            assertEquals(dayStart, Instant.parse(domain.path("earliest").asText()));
            assertEquals(nextStart.minusNanos(1000), Instant.parse(domain.path("latest").asText()));
            assertEquals(date.toString(), domain.path("localDate").asText());
            if (date.equals(fall)) {
                LocalDateTime repeated = date.atTime(1, 30);
                var validOffsets = zone.getRules().getValidOffsets(repeated);
                assertEquals(2, validOffsets.size(), "fall-back 01:30 must have two valid offsets");
                Instant first = repeated.toInstant(validOffsets.get(0));
                Instant second = repeated.toInstant(validOffsets.get(1));
                assertNotEquals(first, second);
                Instant earliest = Instant.parse(domain.path("earliest").asText());
                Instant latest = Instant.parse(domain.path("latest").asText());
                assertFalse(first.isBefore(earliest) || first.isAfter(latest));
                assertFalse(second.isBefore(earliest) || second.isAfter(latest));
            }
        }
    }

    @Test
    void microsecondPrecisionIsPreservedWithoutFiveMinuteRounding() {
        LocalDate day = LocalDate.parse("2030-01-20");
        Instant ws = Instant.parse("2030-01-20T09:00:00.123456Z");
        Instant we = Instant.parse("2030-01-20T11:00:00.654321Z");
        UUID exam = examWith("micro", 1800, offsets(new OccupationOffset(OccupationResourceKind.ROOM, 31, 61)),
            1, List.of(), List.of(), List.of(), List.of(), null);
        UUID room = roomResource("micro", exam);
        UUID combo = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, exam, 4,
            List.of(new ResourceCombination(combo, List.of(), List.of(), List.of(room))), List.of());
        service.replaceBookingPolicy(actor, tenantId, exam, 5, rules("UTC", day, day));
        calendar(CalendarResourceKind.ROOM, room, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        quota(QuotaResourceKind.ROOM, room, day, "UTC");
        UUID itemId = UUID.randomUUID(), orderId = UUID.randomUUID();
        RuleRef ref = publishAndOrder(exam, itemId, orderId);
        var result = ok(body(orderId, itemId, ref, ws, we));
        var domain = result.path("configurationCandidates").get(0).path("startDomains").get(0);
        assertEquals("2030-01-20T09:00:31.123456Z", domain.path("earliest").asText());
        assertEquals("2030-01-20T10:28:59.654321Z", domain.path("latest").asText());
    }

    @Test
    void multiCapabilityMatchingAndCurrentQualificationRoomStatusCounterexamples() {
        LocalDate day = LocalDate.parse("2030-01-15");
        Instant ws = Instant.parse("2030-01-15T09:00:00Z"), we = Instant.parse("2030-01-15T11:00:00Z");
        UUID exam = service.createExamItem(actor, tenantId, "exam-multi", "Multi", "imaging", "").id();
        UUID e1 = equipmentResource("multi1", List.of("ct", "mri"));
        UUID e2 = equipmentResource("multi2", List.of("ct"));
        StaffRef staff = staffResource("multi", List.of(), List.of(e1, e2));
        long initialStaffVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.STAFF, staff.resource()).version();
        service.replaceStaffQualifications(actor, tenantId, department, staff.member(), initialStaffVersion, List.of(exam), List.of(e1, e2));
        UUID room = roomResource("multi", exam);
        service.replaceRoomEquipment(actor, tenantId, department, room, 2, List.of(e1, e2));
        service.replaceExamResourceRequirements(actor, tenantId, exam, 1, 1,
            List.of(new EquipmentNeed("ct", 1), new EquipmentNeed("mri", 1)),
            List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1)));
        service.editExamItemDuration(actor, tenantId, exam, 1800, 2);
        service.replaceExamOccupationOffsets(actor, tenantId, exam, 3, offsets());
        UUID combo = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, exam, 4,
            List.of(new ResourceCombination(combo, List.of(e1, e2), List.of(staff.resource()), List.of(room))), List.of());
        service.replaceBookingPolicy(actor, tenantId, exam, 5, rules("UTC", day, day));
        calendar(CalendarResourceKind.EQUIPMENT, e1, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        calendar(CalendarResourceKind.EQUIPMENT, e2, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        calendar(CalendarResourceKind.STAFF, staff.resource(), day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        calendar(CalendarResourceKind.ROOM, room, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        quota(QuotaResourceKind.EQUIPMENT, e1, day, "UTC");
        quota(QuotaResourceKind.EQUIPMENT, e2, day, "UTC");
        quota(QuotaResourceKind.STAFF, staff.resource(), day, "UTC");
        quota(QuotaResourceKind.ROOM, room, day, "UTC");
        UUID itemId = UUID.randomUUID(), orderId = UUID.randomUUID();
        RuleRef ref = publishAndOrder(exam, itemId, orderId);
        var request = body(orderId, itemId, ref, ws, we);
        var valid = ok(request);
        assertEquals("NONEMPTY", valid.path("configurationOutcome").asText());
        assertEquals(4, valid.path("configurationCandidates").get(0).path("units").size());

        long e1Version = service.resourceSafety(actor, tenantId, CalendarResourceKind.EQUIPMENT, e1).version();
        service.replaceEquipmentCapabilities(actor, tenantId, department, e1, e1Version, List.of("ct"));
        assertEquals("EMPTY", ok(request).path("configurationOutcome").asText());
        e1Version = service.resourceSafety(actor, tenantId, CalendarResourceKind.EQUIPMENT, e1).version();
        service.replaceEquipmentCapabilities(actor, tenantId, department, e1, e1Version, List.of("ct", "mri"));
        assertEquals("NONEMPTY", ok(request).path("configurationOutcome").asText());

        long staffVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.STAFF, staff.resource()).version();
        service.replaceStaffQualifications(actor, tenantId, department, staff.member(), staffVersion, List.of(), List.of(e1, e2));
        assertEquals("EMPTY", ok(request).path("configurationOutcome").asText());
        staffVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.STAFF, staff.resource()).version();
        service.replaceStaffQualifications(actor, tenantId, department, staff.member(), staffVersion, List.of(exam), List.of(e1, e2));
        assertEquals("NONEMPTY", ok(request).path("configurationOutcome").asText());

        long roomVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.replaceRoomExamItems(actor, tenantId, department, room, roomVersion, List.of());
        assertEquals("EMPTY", ok(request).path("configurationOutcome").asText());
        roomVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.replaceRoomExamItems(actor, tenantId, department, room, roomVersion, List.of(exam));
        assertEquals("NONEMPTY", ok(request).path("configurationOutcome").asText());
        roomVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.replaceRoomEquipment(actor, tenantId, department, room, roomVersion, List.of());
        assertEquals("EMPTY", ok(request).path("configurationOutcome").asText());
        roomVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.replaceRoomEquipment(actor, tenantId, department, room, roomVersion, List.of(e1, e2));
        assertEquals("NONEMPTY", ok(request).path("configurationOutcome").asText());

        long staffStatusVersion = service.staffStatus(actor, tenantId, department, staff.member()).version();
        service.setStaffActive(actor, tenantId, department, staff.member(), false, staffStatusVersion);
        assertEquals("EMPTY", ok(request).path("configurationOutcome").asText());
        long currentStatusVersion = service.staffStatus(actor, tenantId, department, staff.member()).version();
        service.setStaffActive(actor, tenantId, department, staff.member(), true, currentStatusVersion);
        assertEquals("NONEMPTY", ok(request).path("configurationOutcome").asText());
    }

    @Test
    void directedSubstitutionsRecheckJointCombinationAndRejectReverseOrTransitive() {
        LocalDate day = LocalDate.parse("2030-01-15");
        Instant ws = Instant.parse("2030-01-15T09:00:00Z"), we = Instant.parse("2030-01-15T11:00:00Z");
        UUID exam = service.createExamItem(actor, tenantId, "exam-sub", "Sub", "imaging", "").id();
        UUID e1 = equipmentResource("sub1", List.of("ct"));
        UUID e2 = equipmentResource("sub2", List.of("ct"));
        UUID e3 = equipmentResource("sub3", List.of("ct"));
        StaffRef tech1 = staffResource("sub1", List.of(), List.of(e1, e2, e3));
        StaffRef tech2 = staffResource("sub2", List.of(), List.of(e1));
        long tech1Version = service.resourceSafety(actor, tenantId, CalendarResourceKind.STAFF, tech1.resource()).version();
        long tech2Version = service.resourceSafety(actor, tenantId, CalendarResourceKind.STAFF, tech2.resource()).version();
        service.replaceStaffQualifications(actor, tenantId, department, tech1.member(), tech1Version, List.of(exam), List.of(e1, e2, e3));
        service.replaceStaffQualifications(actor, tenantId, department, tech2.member(), tech2Version, List.of(exam), List.of(e1));
        UUID room = roomResource("sub", exam);
        service.replaceRoomEquipment(actor, tenantId, department, room, 2, List.of(e1, e2, e3));
        service.replaceExamResourceRequirements(actor, tenantId, exam, 1, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1)));
        service.editExamItemDuration(actor, tenantId, exam, 1800, 2);
        service.replaceExamOccupationOffsets(actor, tenantId, exam, 3, offsets());
        UUID combo = UUID.randomUUID();
        var s1 = new ResourceSubstitution(combo, CalendarResourceKind.EQUIPMENT, e1, e2);
        var s2 = new ResourceSubstitution(combo, CalendarResourceKind.STAFF, tech1.resource(), tech2.resource());
        service.replaceResourcePolicy(actor, tenantId, exam, 4,
            List.of(new ResourceCombination(combo, List.of(e1), List.of(tech1.resource()), List.of(room))),
            List.of(s1, s2));
        service.replaceBookingPolicy(actor, tenantId, exam, 5, rules("UTC", day, day));
        calendar(CalendarResourceKind.EQUIPMENT, e1, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        calendar(CalendarResourceKind.EQUIPMENT, e2, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        calendar(CalendarResourceKind.EQUIPMENT, e3, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        calendar(CalendarResourceKind.STAFF, tech1.resource(), day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        calendar(CalendarResourceKind.STAFF, tech2.resource(), day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        calendar(CalendarResourceKind.ROOM, room, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        for (var id : List.of(e1, e2, tech1.resource(), tech2.resource(), room)) {
            quota(id.equals(e1) || id.equals(e2) ? QuotaResourceKind.EQUIPMENT
                : id.equals(tech1.resource()) || id.equals(tech2.resource()) ? QuotaResourceKind.STAFF : QuotaResourceKind.ROOM,
                id, day, "UTC");
        }
        UUID itemId = UUID.randomUUID(), orderId = UUID.randomUUID();
        RuleRef ref = publishAndOrder(exam, itemId, orderId);
        // Joint permission: s1 and s2 are each individually valid, but applying both leaves tech2 operating e2
        // without equipment qualification, so the combined configuration must not be listed.
        var both = body(orderId, itemId, ref, ws, we);
        both.put("allowedSubstitutions", List.of(subObj(s1), subObj(s2)));
        var bothResult = ok(both);
        assertEquals("NONEMPTY", bothResult.path("configurationOutcome").asText());
        var candidates = bothResult.path("configurationCandidates");
        assertEquals(3, candidates.size());
        assertEquals(0, candidates.get(0).path("substitutions").size());
        assertEquals(1, candidates.get(1).path("substitutions").size());
        assertEquals("EQUIPMENT", candidates.get(1).path("substitutions").get(0).path("resourceKind").asText());
        assertEquals(e2.toString(), units(candidates.get(1)).get("EQUIPMENT").toString());
        assertEquals(1, candidates.get(2).path("substitutions").size());
        assertEquals("STAFF", candidates.get(2).path("substitutions").get(0).path("resourceKind").asText());
        assertEquals(tech2.resource().toString(), units(candidates.get(2)).get("STAFF").toString());
        for (var candidate : candidates) {
            assertEquals(combo.toString(), candidate.path("combinationId").asText());
            assertTrue(candidate.path("substitutions").toString().split("sourceId", -1).length <= 3);
        }

        // No user permission: only original combination, no automatic substitution.
        var originalOnly = ok(body(orderId, itemId, ref, ws, we));
        assertEquals(1, originalOnly.path("configurationCandidates").size());
        assertEquals(0, originalOnly.path("configurationCandidates").get(0).path("substitutions").size());

        // Reverse and transitive permissions are not inferred and are rejected as not in the frozen policy.
        var reverse = body(orderId, itemId, ref, ws, we);
        reverse.put("allowedSubstitutions", List.of(Map.of("combinationId", combo, "resourceKind", "EQUIPMENT",
            "sourceId", e2, "targetId", e1)));
        assertEquals(409, post(reverse).getStatusCode().value());
        var transitive = body(orderId, itemId, ref, ws, we);
        transitive.put("allowedSubstitutions", List.of(Map.of("combinationId", combo, "resourceKind", "EQUIPMENT",
            "sourceId", e2, "targetId", e3)));
        assertEquals(409, post(transitive).getStatusCode().value());

        // Optional per-item designated resource sets restrict to reachable combinations.
        var designated = body(orderId, itemId, ref, ws, we);
        var item = (Map<String, Object>) ((List<?>) designated.get("items")).get(0);
        item.put("equipmentIds", List.of(e2));
        designated.put("allowedSubstitutions", List.of(subObj(s1), subObj(s2)));
        var designatedResult = ok(designated);
        assertEquals(1, designatedResult.path("configurationCandidates").size());
        assertEquals("EQUIPMENT", designatedResult.path("configurationCandidates").get(0).path("substitutions").get(0).path("resourceKind").asText());
        var unreachable = body(orderId, itemId, ref, ws, we);
        ((Map<String, Object>) ((List<?>) unreachable.get("items")).get(0)).put("equipmentIds", List.of(e3));
        unreachable.put("allowedSubstitutions", List.of(subObj(s1)));
        assertEquals(409, post(unreachable).getStatusCode().value());
    }

    static Map<String, Object> units(JsonNode candidate) {
        var map = new LinkedHashMap<String, Object>();
        for (var unit : candidate.path("units")) map.put(unit.path("resourceKind").asText(), unit.path("resourceId").asText());
        return map;
    }

    @Test
    void capacityUnitsStayDistinctAndParentSafetyBlocksEveryUnit() {
        LocalDate day = LocalDate.parse("2030-01-15");
        Instant ws = Instant.parse("2030-01-15T09:00:00Z"), we = Instant.parse("2030-01-15T11:00:00Z");
        UUID exam = examWith("units", 1800, offsets(), 1, List.of(), List.of(), List.of(), List.of(), null);
        UUID room = roomResource("units", exam);
        UUID combo = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, exam, 4,
            List.of(new ResourceCombination(combo, List.of(), List.of(), List.of(room))), List.of());
        service.replaceBookingPolicy(actor, tenantId, exam, 5, rules("UTC", day, day));
        calendar(CalendarResourceKind.ROOM, room, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        quota(QuotaResourceKind.ROOM, room, day, "UTC");
        long roomVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.increaseResourceCapacity(actor, tenantId, CalendarResourceKind.ROOM, room, roomVersion, 2);
        UUID itemId = UUID.randomUUID(), orderId = UUID.randomUUID();
        RuleRef ref = publishAndOrder(exam, itemId, orderId);
        var request = body(orderId, itemId, ref, ws, we);
        var result = ok(request);
        assertEquals("UNKNOWN", result.path("status").asText());
        assertEquals("CONFIGURATION_ONLY", result.path("coverage").asText());
        var candidates = result.path("configurationCandidates");
        assertEquals(2, candidates.size());
        var unitIds = new HashSet<String>();
        for (var candidate : candidates) {
            assertEquals(combo.toString(), candidate.path("combinationId").asText());
            assertEquals(room.toString(), candidate.path("units").get(0).path("resourceId").asText());
            unitIds.add(candidate.path("units").get(0).path("unitId").asText());
            assertEquals("2030-01-15T09:00:00Z", candidate.path("startDomains").get(0).path("earliest").asText());
            assertEquals("2030-01-15T10:30:00Z", candidate.path("startDomains").get(0).path("latest").asText());
        }
        assertEquals(2, unitIds.size());
        assertTrue(unitIds.contains(room.toString()));
        long expectedVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        assertEquals(expectedVersion, result.path("sourceVersions").path("resources").get(0).path("parentVersion").asLong());

        // Parent maintenance applies to both unit mappings; it cannot silently erase or duplicate a unit.
        long maintenanceVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.replaceResourceMaintenance(actor, tenantId, CalendarResourceKind.ROOM, room, maintenanceVersion,
            List.of(new ResourceMaintenance(UUID.randomUUID(), Instant.parse("2030-01-15T09:15:00Z"),
                Instant.parse("2030-01-15T09:30:00Z"), "Synthetic parent maintenance")));
        var withMaintenance = ok(request);
        assertEquals(2, withMaintenance.path("configurationCandidates").size());
        for (var candidate : withMaintenance.path("configurationCandidates")) {
            var domains = candidate.path("startDomains");
            assertEquals(1, domains.size());
            assertEquals("2030-01-15T09:30:00Z", domains.get(0).path("earliest").asText());
            assertEquals("2030-01-15T10:30:00Z", domains.get(0).path("latest").asText());
        }

        // RECOVERY_PENDING (and UNAVAILABLE) cannot be assigned for new configuration candidates.
        long statusVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.setResourceOperatingStatus(actor, tenantId, CalendarResourceKind.ROOM, room, statusVersion, ResourceOperatingStatus.UNAVAILABLE);
        assertEquals("EMPTY", ok(request).path("configurationOutcome").asText());
        long recoveryVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.setResourceOperatingStatus(actor, tenantId, CalendarResourceKind.ROOM, room, recoveryVersion, ResourceOperatingStatus.RECOVERY_PENDING);
        assertEquals("EMPTY", ok(request).path("configurationOutcome").asText());
        long availableVersion = service.resourceSafety(actor, tenantId, CalendarResourceKind.ROOM, room).version();
        service.setResourceOperatingStatus(actor, tenantId, CalendarResourceKind.ROOM, room, availableVersion, ResourceOperatingStatus.AVAILABLE);
        assertEquals(2, ok(request).path("configurationCandidates").size());
    }

    @Test
    void consumableNeedsRequireQuotaDefinitionsAndExposeSourceVersions() {
        LocalDate day = LocalDate.parse("2030-01-25");
        Instant ws = Instant.parse("2030-01-25T09:00:00Z"), we = Instant.parse("2030-01-25T11:00:00Z");
        UUID exam = service.createExamItem(actor, tenantId, "exam-cons", "Consumable", "imaging", "").id();
        UUID room = roomResource("cons", exam);
        service.replaceExamResourceRequirements(actor, tenantId, exam, 1, 1, List.of(), List.of());
        service.editExamItemDuration(actor, tenantId, exam, 1800, 2);
        service.replaceExamOccupationOffsets(actor, tenantId, exam, 3, offsets());
        UUID consumableId = UUID.randomUUID();
        service.createConsumable(actor, tenantId, consumableId, department, "cons-01", "Synthetic supply", "piece", 10);
        service.replaceExamConsumables(actor, tenantId, exam, 4, List.of(new ConsumableNeed(consumableId, 2)));
        UUID combo = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, exam, 5,
            List.of(new ResourceCombination(combo, List.of(), List.of(), List.of(room))), List.of());
        service.replaceBookingPolicy(actor, tenantId, exam, 6, rules("UTC", day, day));
        calendar(CalendarResourceKind.ROOM, room, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        quota(QuotaResourceKind.ROOM, room, day, "UTC");
        quota(QuotaResourceKind.CONSUMABLE, consumableId, day, "UTC");
        UUID itemId = UUID.randomUUID(), orderId = UUID.randomUUID();
        RuleRef ref = publishAndOrder(exam, itemId, orderId);
        var result = ok(body(orderId, itemId, ref, ws, we));
        assertEquals("NONEMPTY", result.path("configurationOutcome").asText());
        assertTrue(result.path("completeWithinRequest").asBoolean());
        assertFalse(result.path("reasons").toString().contains("MISSING_QUOTA_DEFINITION"));
        assertEquals(consumableId.toString(), result.path("sourceVersions").path("consumables").get(0).path("consumableId").asText());
        assertEquals(1, result.path("sourceVersions").path("consumables").get(0).path("version").asInt());
        assertTrue(result.path("sourceVersions").path("quotaDefinitions").toString().contains("CONSUMABLE"));

        // A missing consumable quota definition is diagnostic; it does not silently pass as unlimited.
        UUID exam2 = service.createExamItem(actor, tenantId, "exam-cons2", "Consumable2", "imaging", "").id();
        UUID room2 = roomResource("cons2", exam2);
        service.replaceExamResourceRequirements(actor, tenantId, exam2, 1, 1, List.of(), List.of());
        service.editExamItemDuration(actor, tenantId, exam2, 1800, 2);
        service.replaceExamOccupationOffsets(actor, tenantId, exam2, 3, offsets());
        UUID consumable2 = UUID.randomUUID();
        service.createConsumable(actor, tenantId, consumable2, department, "cons-02", "Synthetic supply 2", "piece", 5);
        service.replaceExamConsumables(actor, tenantId, exam2, 4, List.of(new ConsumableNeed(consumable2, 1)));
        UUID combo2 = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenantId, exam2, 5,
            List.of(new ResourceCombination(combo2, List.of(), List.of(), List.of(room2))), List.of());
        service.replaceBookingPolicy(actor, tenantId, exam2, 6, rules("UTC", day, day));
        calendar(CalendarResourceKind.ROOM, room2, day, "UTC", List.of(new CalendarWindow(ws, we)), List.of());
        quota(QuotaResourceKind.ROOM, room2, day, "UTC");
        UUID item2 = UUID.randomUUID(), order2 = UUID.randomUUID();
        RuleRef ref2 = publishAndOrder(exam2, item2, order2);
        var missing = ok(body(order2, item2, ref2, ws, we));
        assertEquals("INCOMPLETE", missing.path("configurationOutcome").asText());
        assertFalse(missing.path("completeWithinRequest").asBoolean());
        assertTrue(missing.path("reasons").toString().contains("MISSING_QUOTA_DEFINITION"));
        assertEquals(1, missing.path("configurationCandidates").size());
        assertTrue(missing.path("limitations").toString().contains("CONSUMABLE"));
        assertTrue(missing.path("limitations").toString().contains(consumable2.toString()));
    }
}
