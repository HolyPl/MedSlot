package com.medslot.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.ConfirmCommand;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-M08-06 Phase B (§7B) Full End-to-End HTTP Acceptance Suite:
 * - B1: Real HTTP Read-Only (10:00->10:10 ACCEPT) -> POST /bookings (purpose='AGENT', ordinary Hold blocked!)
 *       -> Rank #2 Challenge H -> REJECT (zero hold) -> ACCEPT H -> HELD -> Challenge C -> ACCEPT C -> BOOKED
 *       -> STOP rejected after BOOKED -> Security Matrix + 100-thread Idempotency-Key concurrency.
 * - B2: Ordinary non-Agent appointment (A COMPLETED -> B) -> POST /changes (reschedule, partial cancel clarify,
 *       full remaining cancel preserving A, outbox release).
 * - B3: Fault windows across H / C / G_RESCHEDULE / G_CANCEL including real child JVM halt(99) AFTER TB BEFORE T2
 *       and new-PID HTTP POST /controls RECOVER reconciliation (zero duplicate commits!).
 * - B4: Linux Docker 5-item complex CP-SAT HTTP full chain (Rank #2 -> H -> HELD -> C -> BOOKED, 5 PG exam_tasks).
 */
@org.junit.jupiter.api.extension.ExtendWith(com.medslot.server.TestSweeperLifecycleExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "medslot.agent.ro-stream.enabled=true",
    "medslot.agent.ro-stream.mq-enabled=false",
    "medslot.agent.ro-stream.pg-scan-ms=200",
    "medslot.agent.ro-stream.max-concurrent=2",
    "medslot.agent.patient-execution.enabled=true",
    "medslot.fulfillment.delay-scan-interval-ms=600000",
    "medslot.booking.expiry-sweep-ms=600000",
    "medslot.waitlist.worker.enabled=false",
    "medslot.incident.worker-poll-ms=600000",
    "medslot.incident.mq-enabled=false"
})
@ActiveProfiles({"identity", "dev-openapi"})
class AgentPatientExecution06E2EIT {

    private static final String SCHEMA = "d0806_b_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass0806!";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort int port;
    @Autowired IdentityService identity;
    @Autowired AgentReadOnlyWorker worker;
    @Autowired com.medslot.infrastructure.agent.AgentPatientExecutionService executionService;
    @Autowired com.medslot.infrastructure.agent.RecoverableAgentRuntimeService runtime;

    private JdbcTemplate db;
    private HttpClient http;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
    }

    @BeforeEach
    void init() {
        db = new JdbcTemplate(identity.dataSource());
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        worker.setPgScanEnabled(true);
        worker.setLocalTriggerEnabled(true);
    }

    @AfterAll
    static void clean() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    private record Env(
        UUID tid, String tk, Actor admin, Actor patA, String patATok, UUID patAId,
        Actor patB, String patBTok, UUID patBId, UUID exA, UUID exB, UUID order1,
        UUID deptId, UUID rm1Id, UUID stM1, UUID stR1, UUID eq1Id, UUID consId
    ) {}

    private Env setupEnv(String tag, LocalTime shiftStart, LocalTime shiftEnd) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "p6b-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "P6B " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "放射科").id();
        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "王技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "甲设备", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "检查室1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "造影剂", "ml", 500);

        for (int off = 0; off <= 4; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, shiftStart, SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, shiftEnd, SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 200, 0, 0);
        }

        ExamItem exA = identity.createExamItem(admin, tid, "exa", "胸部CT", "imaging", "");
        ExamItem exB = identity.createExamItem(admin, tid, "exb", "腹部CT", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, List.of(exA.id(), exB.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, List.of(exA.id(), exB.id()), List.of(eq1.id()));

        for (ExamItem ex : List.of(exA, exB)) {
            long v = identity.editExamItemDuration(admin, tid, ex.id(), 600, ex.version()).version();
            v = identity.replaceExamResourceRequirements(admin, tid, ex.id(), v, 1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamConsumables(admin, tid, ex.id(), v, List.of(new ConsumableNeed(consId, 1))).version();
            v = identity.replaceExamOccupationOffsets(admin, tid, ex.id(), v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
            v = identity.replaceResourcePolicy(admin, tid, ex.id(), v, List.of(
                new ResourceCombination(UUID.randomUUID(), List.of(eq1.id()), List.of(stR1), List.of(rm1.id()))), List.of()).version();
            v = identity.replaceBookingPolicy(admin, tid, ex.id(), v,
                new BookingRules("Asia/Shanghai", today.minusDays(1), today.plusDays(30), 0, 86400 * 3650,
                    true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            if (ex.id().equals(exB.id())) {
                v = identity.replaceExamDependencies(admin, tid, ex.id(), v, List.of(new ExamPrerequisite(exA.id(), 300))).version();
            }
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        UUID patAId = identity.createPatient(admin, tid, "pa", "患者甲").id();
        identity.createPatientAccount(admin, tid, patAId, "pa", PASS);
        String patATok = identity.login(tk, "pa", PASS).token();
        Actor patA = identity.authenticate(patATok);

        UUID patBId = identity.createPatient(admin, tid, "pb", "患者乙").id();
        identity.createPatientAccount(admin, tid, patBId, "pb", PASS);
        String patBTok = identity.login(tk, "pb", PASS).token();
        Actor patB = identity.authenticate(patBTok);

        UUID ord1 = createTwoItemOrder(admin, tid, patAId, exA.id(), exB.id());
        return new Env(tid, tk, admin, patA, patATok, patAId, patB, patBTok, patBId, exA.id(), exB.id(), ord1,
            dept, rm1.id(), stM1, stR1, eq1.id(), consId);
    }

    private UUID createTwoItemOrder(Actor admin, UUID tid, UUID patId, UUID exA, UUID exB) {
        UUID ord = UUID.randomUUID(), i1 = UUID.randomUUID(), i2 = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ord, patId, List.of(
            new OrderItemInput(i1, exA, List.of()),
            new OrderItemInput(i2, exB, List.of(i1))));
        return ord;
    }

    private String roUrl(UUID tid) { return "http://127.0.0.1:" + port + "/api/tenants/" + tid + "/agent-runs"; }
    private String exUrl(UUID tid) { return "http://127.0.0.1:" + port + "/api/tenants/" + tid + "/agent-executions"; }

    private HttpResponse<String> postJson(String url, String token, String idem, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + token)
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (idem != null) b.header("Idempotency-Key", idem);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String url, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url))
            .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode pollRoPhase(UUID tid, UUID runId, String token, Set<String> targets) throws Exception {
        long dl = System.currentTimeMillis() + 25_000L;
        JsonNode last = null;
        while (System.currentTimeMillis() < dl) {
            last = MAPPER.readTree(get(roUrl(tid) + "/" + runId, token).body());
            if (targets.contains(last.path("phase").asText())) return last;
            Thread.sleep(150);
        }
        fail("Timed out waiting for " + targets + ", last=" + last);
        return last;
    }

    private JsonNode negotiateReadOnlyToTrialReady(Env env, UUID orderId, String utterance) throws Exception {
        var r = postJson(roUrl(env.tid()), env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", orderId.toString(), "utterance", utterance)));
        assertEquals(202, r.statusCode());
        UUID rid = UUID.fromString(MAPPER.readTree(r.body()).path("run").path("runId").asText());
        JsonNode snap = pollRoPhase(env.tid(), rid, env.patATok(), Set.of("TRIAL_READY", "WAITING_USER"));
        if ("WAITING_USER".equals(snap.path("phase").asText()) && !snap.path("pendingDecision").isNull()) {
            var acc = postJson(roUrl(env.tid()) + "/" + rid + "/decisions", env.patATok(), UUID.randomUUID().toString(),
                MAPPER.writeValueAsString(Map.of(
                    "pendingActionId", snap.path("pendingDecision").path("pendingActionId").asText(),
                    "decisionDigest", snap.path("pendingDecision").path("decisionDigest").asText(),
                    "accept", true,
                    "expectedRunVersion", Long.parseLong(snap.path("runVersion").asText()))));
            assertEquals(202, acc.statusCode());
            snap = pollRoPhase(env.tid(), rid, env.patATok(), Set.of("TRIAL_READY"));
        }
        assertEquals("TRIAL_READY", snap.path("phase").asText());
        assertEquals("VALID", snap.path("validityState").asText());
        return snap;
    }

    // =========================================================================
    // B1: Full Booking Chain (Rank #2, H -> HELD -> C -> BOOKED), Purpose Isolation, Security, 100-Conc
    // =========================================================================

    private JsonNode prepareR2(Env env) throws Exception {
        JsonNode ro = negotiateReadOnlyToTrialReady(env, env.order1(), "明天上午，两项必须同一天完成，只能用甲设备");
        var response = postJson(exUrl(env.tid()) + "/bookings", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("sourceRunId", ro.path("runId").asText(), "expectedRunVersion", ro.path("runVersion").asText())));
        assertEquals(201, response.statusCode(), response.body());
        return MAPPER.readTree(response.body()).path("execution");
    }

    private JsonNode challengeR2(Env env, JsonNode snap, String action, String optionId, String key) throws Exception {
        var response = postJson(exUrl(env.tid()) + "/" + snap.path("executionId").asText() + "/challenges", env.patATok(), key,
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", snap.path("stageVersion").asText(), "action", action, "optionId", optionId)));
        assertEquals(201, response.statusCode(), response.body());
        return MAPPER.readTree(response.body()).path("challenge");
    }

    private HttpResponse<String> acceptR2(Env env, JsonNode snap, JsonNode challenge, String key) throws Exception {
        return postJson(exUrl(env.tid()) + "/" + snap.path("executionId").asText() + "/decisions", env.patATok(), key,
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", snap.path("stageVersion").asText(),
                "challengeId", challenge.path("challengeId").asText(), "viewDigest", challenge.path("viewDigest").asText(), "decision", "ACCEPT")));
    }

    private void assertExactAuthorization(UUID tenant, JsonNode challenge) {
        var c = db.queryForMap("SELECT * FROM agent_execution_challenge WHERE tenant_id=? AND id=?", tenant,
            UUID.fromString(challenge.path("challengeId").asText()));
        var a = db.queryForMap("SELECT * FROM agent_booking_action WHERE tenant_id=? AND run_id=? AND action_type=?", tenant,
            c.get("run_id"), "CANCEL".equals(c.get("action"))?"CANCEL_APPOINTMENT":c.get("action"));
        assertAll("patient confirmation equals persisted authorization",
            () -> assertEquals(c.get("id").toString(), a.get("action_id")),
            () -> assertEquals(c.get("view_digest"), a.get("view_digest")),
            () -> assertEquals(c.get("action_digest"), a.get("binding_digest")),
            () -> assertEquals(c.get("expires_at"), a.get("expires_at")),
            () -> assertEquals(c.get("id"), c.get("booking_action_id")),
            () -> { if ("CREATE_HOLD".equals(c.get("action"))) assertEquals(c.get("plan_id"), a.get("plan_id")); },
            () -> { if ("CONFIRM".equals(c.get("action"))) {
                assertEquals(c.get("hold_id"),a.get("hold_id"));
                assertEquals(c.get("object_version"),a.get("expected_hold_version"));
            } },
            () -> assertEquals(c.get("change_id"),a.get("change_id")),
            () -> assertEquals(c.get("stage_version"),a.get("stage_version")),
            () -> { if ("CHANGE".equals(c.get("option_kind"))) {
                JsonNode display=MAPPER.readTree(c.get("display_view").toString());
                assertFalse(display.path("oldSchedule").isEmpty());
                assertEquals(display.path("affectedTaskIds").size(),display.path("oldSchedule").size());
                if ("RESCHEDULE".equals(c.get("action"))) assertEquals(display.path("oldSchedule").size(),display.path("newSchedule").size());
                else assertTrue(display.path("newSchedule").isEmpty());
            } });
    }

    @Test
    void observationAgentRunToolResultAndCrossRunIsolation()throws Exception {
        Env e=setupEnv("observation",LocalTime.of(8,0),LocalTime.of(18,0));
        JsonNode ready=negotiateReadOnlyToTrialReady(e,e.order1(),"明天上午，两项必须同一天完成，只能用甲设备");
        UUID run=UUID.fromString(ready.path("runId").asText());
        for(int n=0;n<32&&identity.observation().queued()>0;n++)identity.observation().flush();
        var tool=db.queryForMap("SELECT status,operation_key FROM agent_tool_execution WHERE tenant_id=? AND run_id=? AND status='VERIFIED' ORDER BY updated_at DESC LIMIT 1",e.tid(),run);assertEquals("VERIFIED",tool.get("status"));
        var traces=db.queryForList("SELECT DISTINCT trace_id FROM operation_observation WHERE tenant_id=? AND correlation_id=? AND operation='TOOL' AND outcome IN ('COMMITTED','REPLAY')",UUID.class,e.tid(),run);assertFalse(traces.isEmpty());
        for(var trace:traces){assertTrue(db.queryForObject("SELECT count(*) FROM operation_observation WHERE tenant_id=? AND trace_id=? AND operation='AGENT'",Integer.class,e.tid(),trace)>0);}
        assertEquals(0,db.queryForObject("SELECT count(*) FROM operation_observation WHERE correlation_id=? AND tenant_id<>?",Integer.class,run,e.tid()));
        assertNull(com.medslot.infrastructure.observation.Observation.current());assertNull(org.slf4j.MDC.get("traceId"));
        System.out.println("D1002_AGENT_TRACE realPython=true tool=VERIFIED result=COMMITTED tenantIsolation=PASS contextCleared=true");
    }

    @Test
    void overloadCooldownSharedFormAgentAndDefinitiveRejection() throws Exception {
        Env env=setupEnv("cooldown",LocalTime.of(8,0),LocalTime.of(18,0));
        var plans=new com.medslot.infrastructure.booking.SchedulePlanService(identity.dataSource(),identity,null);
        UUID ordinaryOrder=createTwoItemOrder(env.admin(),env.tid(),env.patAId(),env.exA(),env.exB());
        Instant ws=LocalDate.now(SHANGHAI).plusDays(1).atTime(8,0).atZone(SHANGHAI).toInstant();
        var cs=new com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput(Map.of(),Map.of(),Map.of(),Map.of(),Map.of(),Map.of(),null,false,true,SHANGHAI,3,List.of());
        var formPlan=plans.generatePlans(env.patA(),env.tid(),ordinaryOrder,1,ws,ws.plusSeconds(36000),cs,RoutingMode.FORCE_JAVA).plans().getFirst();
        var hc=new com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldCommand(formPlan.planId(),formPlan.planDigest(),UUID.randomUUID());
        var formHold=plans.holdService().createHold(env.patA(),env.tid(),hc);
        db.update("UPDATE booking_hold SET created_at=clock_timestamp()-interval '180 seconds',expires_at=clock_timestamp()-interval '60 seconds' WHERE tenant_id=? AND id=?",env.tid(),formHold.holdId());assertTrue(plans.sweepDueHolds(16)>0);
        for(int n=0;n<2;n++){
            UUID order=n==0?env.order1():createTwoItemOrder(env.admin(),env.tid(),env.patAId(),env.exA(),env.exB());
            JsonNode ro=negotiateReadOnlyToTrialReady(env,order,"明天上午，两项必须同一天完成，只能用甲设备");
            var pr=postJson(exUrl(env.tid())+"/bookings",env.patATok(),UUID.randomUUID().toString(),MAPPER.writeValueAsString(Map.of("sourceRunId",ro.path("runId").asText(),"expectedRunVersion",ro.path("runVersion").asText())));assertEquals(201,pr.statusCode(),pr.body());
            JsonNode snap=MAPPER.readTree(pr.body()).path("execution");var ch=challengeR2(env,snap,"CREATE_HOLD",snap.path("options").get(0).path("optionId").asText(),UUID.randomUUID().toString());
            var accepted=acceptR2(env,snap,ch,UUID.randomUUID().toString());assertEquals(200,accepted.statusCode(),accepted.body());JsonNode held=MAPPER.readTree(accepted.body()).path("execution");assertEquals("HELD",held.path("stage").asText());
            UUID hid=UUID.fromString(held.path("activeHoldId").asText());db.update("UPDATE booking_hold SET created_at=clock_timestamp()-interval '180 seconds',expires_at=clock_timestamp()-interval '60 seconds' WHERE tenant_id=? AND id=?",env.tid(),hid);assertTrue(plans.sweepDueHolds(16)>0);
            var stop=postJson(exUrl(env.tid())+"/"+snap.path("executionId").asText()+"/controls",env.patATok(),UUID.randomUUID().toString(),MAPPER.writeValueAsString(Map.of("action","STOP","expectedStageVersion",held.path("stageVersion").asText())));assertTrue(stop.statusCode()<300,stop.body());
        }
        assertEquals(3,db.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=? AND state='EXPIRED'",Integer.class,env.tid()));
        assertEquals(2,db.queryForObject("SELECT count(*) FROM booking_hold h JOIN schedule_plan p ON p.tenant_id=h.tenant_id AND p.id=h.plan_id WHERE h.tenant_id=? AND p.purpose='AGENT'",Integer.class,env.tid()));
        JsonNode snap=prepareR2(env);var ch=challengeR2(env,snap,"CREATE_HOLD",snap.path("options").get(0).path("optionId").asText(),UUID.randomUUID().toString());String key=UUID.randomUUID().toString();
        var denied=acceptR2(env,snap,ch,key);assertEquals(200,denied.statusCode(),denied.body());UUID run=UUID.fromString(snap.path("executionId").asText());
        assertEquals("REJECTED",db.queryForObject("SELECT booking_stage FROM agent_run WHERE tenant_id=? AND id=?",String.class,env.tid(),run));assertEquals("HOLD_COOLDOWN",db.queryForObject("SELECT outcome_code FROM agent_run WHERE tenant_id=? AND id=?",String.class,env.tid(),run));
        var tool=db.queryForMap("SELECT status,result_payload::text payload FROM agent_tool_execution WHERE tenant_id=? AND run_id=? AND tool_name='CREATE_HOLD'",env.tid(),run);assertEquals("STALE",tool.get("status"));assertTrue(tool.get("payload").toString().contains("retryAt"));assertTrue(tool.get("payload").toString().contains("OFFLINE_SERVICE_DESK"));
        assertEquals("DONE",db.queryForObject("SELECT state FROM agent_run_job WHERE tenant_id=? AND run_id=?",String.class,env.tid(),run));assertEquals(200,acceptR2(env,snap,ch,key).statusCode());assertEquals(3,db.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=?",Integer.class,env.tid()));assertEquals(0L,db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?",Long.class,env.tid(),env.consId()));
        assertEquals(formHold.holdId(),plans.holdService().createHold(env.patA(),env.tid(),hc).holdId());
        var next=plans.generatePlans(env.patA(),env.tid(),ordinaryOrder,1,ws,ws.plusSeconds(36000),cs,RoutingMode.FORCE_JAVA).plans().getFirst();
        var failure=assertThrows(com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldException.class,()->plans.holdService().createHold(env.patA(),env.tid(),new com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldCommand(next.planId(),next.planDigest(),UUID.randomUUID())));assertEquals("HOLD_COOLDOWN",failure.code().name());
        System.out.println("D1001_AGENT_COOLDOWN form=1 agent=2 denial=REJECTED job=DONE replay=unique balances=0");
    }

    @Test
    void overloadWorkerTenantSlotsSkipBusyTenantWithoutLeasingOrAttempting() throws Exception {
        Env a=setupEnv("tenanta",LocalTime.of(8,0),LocalTime.of(18,0)),b=setupEnv("tenantb",LocalTime.of(8,0),LocalTime.of(18,0));worker.setPgScanEnabled(false);worker.setLocalTriggerEnabled(false);

        for(var e:List.of(a,a,a,b)){
            var started=postJson(roUrl(e.tid()),e.patATok(),UUID.randomUUID().toString(),MAPPER.writeValueAsString(Map.of("orderId",e.order1().toString(),"utterance","明天上午")));assertEquals(202,started.statusCode(),started.body());
        }
        var first=runtime.claimBatchOnline("f19-tenant",4,Duration.ofSeconds(30),Map.of());assertEquals(3,first.size());assertEquals(2,first.stream().filter(j->j.tenantId().equals(a.tid())).count());assertEquals(1,first.stream().filter(j->j.tenantId().equals(b.tid())).count());
        assertEquals(1,db.queryForObject("SELECT count(*) FROM agent_run_job WHERE tenant_id=? AND state='READY' AND attempt=0",Integer.class,a.tid()));
        assertTrue(runtime.claimBatchOnline("f19-tenant",1,Duration.ofSeconds(30),Map.of(a.tid(),2,b.tid(),1)).isEmpty());
        assertEquals(1,runtime.claimBatchOnline("f19-tenant",1,Duration.ofSeconds(30),Map.of(a.tid(),1,b.tid(),1)).size());
        var foregrounds=java.util.concurrent.Executors.newFixedThreadPool(2);var ready=new java.util.concurrent.CountDownLatch(2);var release=new java.util.concurrent.CountDownLatch(1);var activeComputations=new java.util.ArrayList<java.util.concurrent.Future<?>>();
        try {
            for(int i=0;i<2;i++)activeComputations.add(foregrounds.submit(()->{try(var permit=com.medslot.infrastructure.overload.ComputeAdmission.SHARED.acquire(a.tid())){ready.countDown();assertTrue(release.await(25,java.util.concurrent.TimeUnit.SECONDS));}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new RuntimeException(interrupted);}}));
            assertTrue(ready.await(5,java.util.concurrent.TimeUnit.SECONDS));
            db.update("UPDATE agent_run_job SET lease_until=clock_timestamp()-interval '1 second' WHERE owner='f19-tenant' AND tenant_id IN (?,?)",a.tid(),b.tid());
            worker.setPgScanEnabled(true);worker.setLocalTriggerEnabled(true);worker.triggerLocalScanSoon();
            long until=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20);int remaining;
            do {
                assertTrue(worker.activeByTenant().values().stream().allMatch(n->n<=2));
                remaining=db.queryForObject("SELECT count(*) FROM agent_run_job WHERE tenant_id IN (?,?) AND state IN ('READY','LEASED')",Integer.class,a.tid(),b.tid());
                if(remaining==0)break;Thread.sleep(50);
            }while(System.nanoTime()<until);
            assertEquals(0,remaining,"bounded Worker must finish despite saturated frontend tenant slots");
            assertEquals(4,db.queryForObject("SELECT count(*) FROM agent_run WHERE tenant_id IN (?,?) AND phase IN ('TRIAL_READY','WAITING_USER')",Integer.class,a.tid(),b.tid()));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM agent_run_job WHERE tenant_id IN (?,?) AND attempt>2",Integer.class,a.tid(),b.tid()));
        }finally{release.countDown();for(var f:activeComputations)f.get(5,java.util.concurrent.TimeUnit.SECONDS);foregrounds.shutdownNow();}
        assertEquals(0,com.medslot.infrastructure.overload.ComputeAdmission.SHARED.inUse());
        System.out.println("D1001_AGENT_TENANT limit=2 otherTenant=claimed busyAttempt=0 resumed=1 frontendFull=workerCompleted extraRetries=0");
    }

    @Test
    void r2_exactHoldConfirmationBinding() throws Exception {
        Env env = setupEnv("r2bind", LocalTime.of(8, 0), LocalTime.of(18, 0));
        JsonNode snap = prepareR2(env);
        JsonNode c = challengeR2(env, snap, "CREATE_HOLD", snap.path("options").get(1).path("optionId").asText(), UUID.randomUUID().toString());
        var accepted = acceptR2(env, snap, c, UUID.randomUUID().toString());
        assertEquals(200, accepted.statusCode(), accepted.body());
        assertExactAuthorization(env.tid(), c);
    }

    @Test
    void r2_authorizationInsertFailureRollsBackAcceptedChallenge() throws Exception {
        Env env = setupEnv("r2rollback", LocalTime.of(8, 0), LocalTime.of(18, 0));
        JsonNode snap = prepareR2(env);
        JsonNode c = challengeR2(env, snap, "CREATE_HOLD", snap.path("options").get(1).path("optionId").asText(), UUID.randomUUID().toString());
        // Real PG failure precisely after OPEN -> ACCEPTED and before the authorization insert.
        db.execute("CREATE OR REPLACE FUNCTION r2_fail_auth() RETURNS trigger AS $$ BEGIN IF NEW.action_type='CREATE_HOLD' THEN RAISE EXCEPTION 'R2_T1_INJECTED'; END IF; RETURN NEW; END $$ LANGUAGE plpgsql");
        db.execute("CREATE TRIGGER r2_fail_auth BEFORE INSERT ON agent_booking_action FOR EACH ROW EXECUTE FUNCTION r2_fail_auth()");
        String key = UUID.randomUUID().toString();
        try {
            assertTrue(acceptR2(env, snap, c, key).statusCode() >= 500);
        } finally { db.execute("DROP TRIGGER r2_fail_auth ON agent_booking_action"); }
        UUID cid = UUID.fromString(c.path("challengeId").asText());
        assertEquals("OPEN", db.queryForObject("SELECT state FROM agent_execution_challenge WHERE tenant_id=? AND id=?", String.class, env.tid(), cid));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM agent_execution_command WHERE tenant_id=? AND idempotency_key=?", Integer.class, env.tid(), UUID.fromString(key)));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=?", Integer.class, env.tid()));
        assertEquals(200, acceptR2(env, snap, c, key).statusCode());
    }

    private static final class InjectedR2Failure extends RuntimeException {}

    private JsonNode prepareChangeR2(Env env, String appt, String action) throws Exception {
        long version = db.queryForObject("SELECT version FROM appointment WHERE tenant_id=? AND id=?", Long.class, env.tid(), UUID.fromString(appt));
        var response = postJson(exUrl(env.tid()) + "/changes", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("appointmentId", appt, "expectedAppointmentVersion", Long.toString(version),
                "utterance", "RESCHEDULE".equals(action) ? "把全部检查改到明天下午" : "取消这次全部预约")));
        assertEquals(201, response.statusCode(), response.body());
        return MAPPER.readTree(response.body()).path("execution");
    }

    private int receiptsForChallenge(UUID tenant, JsonNode c) {
        return db.queryForObject("""
            SELECT count(*) FROM agent_booking_action a JOIN operation_receipt r
              ON r.tenant_id=a.tenant_id AND r.principal_id=a.principal_id
              AND r.operation_type=CASE WHEN a.action_type='CANCEL_APPOINTMENT' THEN 'CANCEL' ELSE a.action_type END AND r.idempotency_key=a.booking_key
            WHERE a.tenant_id=? AND a.action_id=?
            """, Integer.class, tenant, c.path("challengeId").asText());
    }

    private List<Map<String,Object>> businessStateR2(UUID tenant) {
        // Include complete rows, not only counts: rollback must retain versions, quantities and intervals too.
        return db.queryForList("""
            SELECT name, data FROM (
              SELECT 'hold' name,to_jsonb(x)::text data FROM booking_hold x WHERE tenant_id::text=?::text
              UNION ALL SELECT 'appointment',to_jsonb(x)::text FROM appointment x WHERE tenant_id::text=?::text
              UNION ALL SELECT 'task',to_jsonb(x)::text FROM exam_task x WHERE tenant_id::text=?::text
              UNION ALL SELECT 'allocation',to_jsonb(x)::text FROM resource_allocation x WHERE tenant_id::text=?::text
              UNION ALL SELECT 'stock',to_jsonb(x)::text FROM stock_balance x WHERE tenant_id::text=?::text
              UNION ALL SELECT 'quota',to_jsonb(x)::text FROM quota_balance x WHERE tenant_id::text=?::text
              UNION ALL SELECT 'outbox',to_jsonb(x)::text FROM outbox_event x WHERE tenant_id::text=?::text
              UNION ALL SELECT 'timer',to_jsonb(x)::text FROM durable_timer x WHERE tenant_id::text=?::text
            ) q ORDER BY name,data
            """, tenant,tenant,tenant,tenant,tenant,tenant,tenant,tenant);
    }

    private void auditBalancesR2(Env env) {
        long reserved = db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?", Long.class, env.tid(), env.consId());
        long expected = db.queryForObject("""
            SELECT coalesce(sum(sr.quantity),0) FROM stock_reservation sr
            JOIN booking_hold h ON h.tenant_id=sr.tenant_id AND h.id=sr.hold_id
            WHERE sr.tenant_id=? AND sr.consumable_id=? AND sr.released_at IS NULL AND sr.consumed_at IS NULL
              AND (h.state='HELD' OR (h.state='CONFIRMED' AND h.commitment_ended_at IS NULL))
            """, Long.class, env.tid(), env.consId());
        assertEquals(expected,reserved);
        assertEquals(0,db.queryForObject("""
            SELECT count(*) FROM quota_balance b WHERE tenant_id=? AND general_held <>
              (SELECT coalesce(sum(r.quantity),0) FROM quota_reservation r JOIN booking_hold h ON h.tenant_id=r.tenant_id AND h.id=r.hold_id
               WHERE r.tenant_id=b.tenant_id AND r.bucket_id=b.bucket_id AND r.released_at IS NULL AND r.consumed_at IS NULL
                 AND (h.state='HELD' OR (h.state='CONFIRMED' AND h.commitment_ended_at IS NULL)))
            """,Integer.class,env.tid()));
        assertEquals(0,db.queryForObject("""
            WITH expected AS (
              SELECT r.hold_id,'UNIT'::text subject_kind,r.unit_id subject_id,r.span
              FROM resource_allocation r JOIN booking_hold h ON h.tenant_id=r.tenant_id AND h.id=r.hold_id
              WHERE r.tenant_id=? AND r.active AND h.state IN ('HELD','CONFIRMED') AND h.commitment_ended_at IS NULL
              UNION ALL
              SELECT i.hold_id,'PATIENT'::text,h.patient_id,i.patient_span FROM hold_item i
              JOIN booking_hold h ON h.tenant_id=i.tenant_id AND h.id=i.hold_id
              WHERE i.tenant_id=? AND h.state IN ('HELD','CONFIRMED') AND h.commitment_ended_at IS NULL
            ), actual AS (SELECT hold_id,subject_kind,subject_id,span FROM booking_span_guard WHERE tenant_id=?)
            SELECT (SELECT count(*) FROM (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected) a)
                 + (SELECT count(*) FROM (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual) b)
            """,Integer.class,env.tid(),env.tid(),env.tid()));
    }

    private void failCommandR2(String kind) {
        db.execute("CREATE OR REPLACE FUNCTION r2_command_failure() RETURNS trigger AS $$ BEGIN IF NEW.command_kind='"+kind+"' THEN RAISE EXCEPTION 'R2_COMMAND_FAILURE'; END IF; RETURN NEW; END $$ LANGUAGE plpgsql");
        db.execute("CREATE TRIGGER r2_command_failure BEFORE INSERT ON agent_execution_command FOR EACH ROW EXECUTE FUNCTION r2_command_failure()");
    }

    @Test
    void r2_commandPersistenceFailureRollsBackEachFirstEffect() throws Exception {
        Env env=setupEnv("r2commands",LocalTime.of(8,0),LocalTime.of(18,0));
        JsonNode ro=negotiateReadOnlyToTrialReady(env,env.order1(),"明天上午，两项必须同一天完成，只能用甲设备");
        String prepKey=UUID.randomUUID().toString();
        String prepBody=MAPPER.writeValueAsString(Map.of("sourceRunId",ro.path("runId").asText(),"expectedRunVersion",ro.path("runVersion").asText()));
        failCommandR2("PREPARE_BOOKING");
        try {assertTrue(postJson(exUrl(env.tid())+"/bookings",env.patATok(),prepKey,prepBody).statusCode()>=500);}
        finally {db.execute("DROP TRIGGER r2_command_failure ON agent_execution_command");}
        assertEquals(0,db.queryForObject("SELECT count(*) FROM agent_run WHERE tenant_id=? AND run_kind='BOOKING_EXECUTION'",Integer.class,env.tid()));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM schedule_plan WHERE tenant_id=? AND purpose='AGENT'",Integer.class,env.tid()));
        var prep=postJson(exUrl(env.tid())+"/bookings",env.patATok(),prepKey,prepBody);
        assertEquals(201,prep.statusCode(),prep.body());
        JsonNode snap=MAPPER.readTree(prep.body()).path("execution");
        String issueKey=UUID.randomUUID().toString(), run=snap.path("executionId").asText();
        String issueBody=MAPPER.writeValueAsString(Map.of("expectedStageVersion",snap.path("stageVersion").asText(),"action","CREATE_HOLD","optionId",snap.path("options").get(1).path("optionId").asText()));
        failCommandR2("ISSUE_CHALLENGE");
        try {assertTrue(postJson(exUrl(env.tid())+"/"+run+"/challenges",env.patATok(),issueKey,issueBody).statusCode()>=500);}
        finally {db.execute("DROP TRIGGER r2_command_failure ON agent_execution_command");}
        assertEquals(0,db.queryForObject("SELECT count(*) FROM agent_execution_challenge WHERE tenant_id=?",Integer.class,env.tid()));
        var issued=postJson(exUrl(env.tid())+"/"+run+"/challenges",env.patATok(),issueKey,issueBody);
        assertEquals(201,issued.statusCode(),issued.body());
        JsonNode c=MAPPER.readTree(issued.body()).path("challenge");
        for (String kind:List.of("DECIDE_CHALLENGE","CONTROL_STOP","CONTROL_RECOVER")) {
            String key=UUID.randomUUID().toString();
            var before=businessStateR2(env.tid());
            failCommandR2(kind);
            try {
                var failed="DECIDE_CHALLENGE".equals(kind)?acceptR2(env,snap,c,key):postJson(exUrl(env.tid())+"/"+run+"/controls",env.patATok(),key,
                    MAPPER.writeValueAsString(Map.of("expectedStageVersion",snap.path("stageVersion").asText(),"action","CONTROL_STOP".equals(kind)?"STOP":"RECOVER")));
                assertTrue(failed.statusCode()>=500,failed.body());
            } finally {db.execute("DROP TRIGGER r2_command_failure ON agent_execution_command");}
            assertEquals(before,businessStateR2(env.tid()));
            assertEquals("OPEN",db.queryForObject("SELECT state FROM agent_execution_challenge WHERE tenant_id=? AND id=?",String.class,env.tid(),UUID.fromString(c.path("challengeId").asText())));
            assertEquals("WAIT_HOLD_AUTH",db.queryForObject("SELECT booking_stage FROM agent_run WHERE tenant_id=? AND id=?",String.class,env.tid(),UUID.fromString(run)));
            assertEquals("PARKED",db.queryForObject("SELECT state FROM agent_run_job WHERE tenant_id=? AND run_id=?",String.class,env.tid(),UUID.fromString(run)));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM agent_booking_action WHERE tenant_id=? AND action_type='CREATE_HOLD'",Integer.class,env.tid()));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM agent_tool_execution WHERE tenant_id=? AND tool_name='CREATE_HOLD'",Integer.class,env.tid()));
        }
        var held=acceptR2(env,snap,c,UUID.randomUUID().toString());
        assertEquals(200,held.statusCode(),held.body());
        snap=MAPPER.readTree(held.body()).path("execution");
        c=challengeR2(env,snap,"CONFIRM",snap.path("activeHoldId").asText(),UUID.randomUUID().toString());
        var confirmed=acceptR2(env,snap,c,UUID.randomUUID().toString());
        assertEquals(200,confirmed.statusCode(),confirmed.body());
        String appt=MAPPER.readTree(confirmed.body()).path("execution").path("bookedAppointmentId").asText();
        String changeKey=UUID.randomUUID().toString();
        String changeBody=MAPPER.writeValueAsString(Map.of("appointmentId",appt,"expectedAppointmentVersion","1","utterance","把全部检查改到明天下午"));
        failCommandR2("PREPARE_CHANGE");
        try {assertTrue(postJson(exUrl(env.tid())+"/changes",env.patATok(),changeKey,changeBody).statusCode()>=500);}
        finally {db.execute("DROP TRIGGER r2_command_failure ON agent_execution_command");}
        assertEquals(0,db.queryForObject("SELECT count(*) FROM agent_run WHERE tenant_id=? AND run_kind='CHANGE_EXECUTION'",Integer.class,env.tid()));
        var change=postJson(exUrl(env.tid())+"/changes",env.patATok(),changeKey,changeBody);
        assertEquals(201,change.statusCode(),change.body());
        var replay=postJson(exUrl(env.tid())+"/changes",env.patATok(),changeKey,changeBody);
        assertEquals(201,replay.statusCode(),replay.body());
        assertEquals(MAPPER.readTree(change.body()).path("execution").path("executionId"),MAPPER.readTree(replay.body()).path("execution").path("executionId"));
        assertEquals(409,postJson(exUrl(env.tid())+"/changes",env.patATok(),changeKey,changeBody.replace("把全部检查改到明天下午","取消这次全部预约")).statusCode());
        System.out.println("R2_COMMAND_FIRST_EFFECT_ROLLBACK kinds=PREPARE_BOOKING,PREPARE_CHANGE,ISSUE_CHALLENGE,DECIDE_CHALLENGE,CONTROL_STOP,CONTROL_RECOVER");
    }

    private JsonNode faultAndRecoverR2(Env env, JsonNode snap, String action, String option, String window, int trial) throws Exception {
        JsonNode c=challengeR2(env,snap,action,option,UUID.randomUUID().toString());
        UUID run=UUID.fromString(snap.path("executionId").asText()), key=UUID.randomUUID();
        var before=businessStateR2(env.tid());
        assertThrows(InjectedR2Failure.class, () -> executionService.submitDecisionWithFaultHook(
            env.patA(),env.tid(),key,run,Long.parseLong(snap.path("stageVersion").asText()),
            UUID.fromString(c.path("challengeId").asText()),c.path("viewDigest").asText(),"ACCEPT",
            point -> { if (point.name().equals(window)) throw new InjectedR2Failure(); },
            point -> { if (point.name().equals(window)) throw new InjectedR2Failure(); }));
        boolean rolledBack="BEFORE_AUTHORIZATION".equals(window);
        boolean submitted=Set.of("AFTER_TB_BEFORE_T2","AFTER_T2").contains(window);
        int receiptsBefore=receiptsForChallenge(env.tid(),c);
        assertEquals(submitted?1:0,receiptsBefore);
        if (!submitted) assertEquals(before,businessStateR2(env.tid()),"No business residue at "+action+"/"+window);
        if (rolledBack) {
            assertEquals("OPEN",db.queryForObject("SELECT state FROM agent_execution_challenge WHERE tenant_id=? AND id=?",String.class,env.tid(),UUID.fromString(c.path("challengeId").asText())));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM agent_execution_command WHERE tenant_id=? AND idempotency_key=?",Integer.class,env.tid(),key));
        } else {
            assertExactAuthorization(env.tid(),c);
            assertEquals(1,db.queryForObject("SELECT count(*) FROM agent_execution_command WHERE tenant_id=? AND idempotency_key=?",Integer.class,env.tid(),key));
            int attempts=db.queryForObject("SELECT business_attempts FROM agent_booking_action WHERE tenant_id=? AND action_id=?",Integer.class,env.tid(),c.path("challengeId").asText());
            assertEquals("AFTER_AUTHORIZATION".equals(window)?0:1,attempts);
            db.update("UPDATE agent_run_job SET lease_until=clock_timestamp()-interval '1 second' WHERE tenant_id=? AND run_id=? AND state='LEASED'",env.tid(),run);
        }
        var replay=acceptR2(env,snap,c,key.toString());
        assertTrue(Set.of(200,202).contains(replay.statusCode()),replay.body());
        if (replay.statusCode()==202) {
            assertEquals(0,receiptsForChallenge(env.tid(),c),"Replay without receipt must not execute");
            var current=MAPPER.readTree(get(exUrl(env.tid())+"/"+run,env.patATok()).body());
            String recoverKey=UUID.randomUUID().toString();
            String body=MAPPER.writeValueAsString(Map.of("expectedStageVersion",current.path("stageVersion").asText(),"action","RECOVER"));
            var recovered=postJson(exUrl(env.tid())+"/"+run+"/controls",env.patATok(),recoverKey,body);
            assertEquals(200,recovered.statusCode(),recovered.body());
            assertEquals(200,postJson(exUrl(env.tid())+"/"+run+"/controls",env.patATok(),recoverKey,body).statusCode());
        }
        assertExactAuthorization(env.tid(),c);
        assertEquals(1,receiptsForChallenge(env.tid(),c));
        auditBalancesR2(env);
        var done=MAPPER.readTree(get(exUrl(env.tid())+"/"+run,env.patATok()).body());
        var finalState=businessStateR2(env.tid());
        assertEquals(200,acceptR2(env,snap,c,key.toString()).statusCode());
        assertEquals(finalState,businessStateR2(env.tid()),"Repeated result lookup must preserve all business rows");
        System.out.printf("R2_WINDOW action=%s window=%s trial=%d run=%s receiptsBefore=%d receiptsAfter=%d authRows=%d holds=%d appointments=%d%n",
            action,window,trial,run,receiptsBefore,receiptsForChallenge(env.tid(),c),
            db.queryForObject("SELECT count(*) FROM agent_booking_action WHERE tenant_id=? AND action_id=?",Integer.class,env.tid(),c.path("challengeId").asText()),
            db.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=?",Integer.class,env.tid()),
            db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=?",Integer.class,env.tid()));
        return done;
    }

    @Test
    void r2_fourActionsFiveWindowsThreeTrials() throws Exception {
        for (String window:List.of("BEFORE_AUTHORIZATION","AFTER_AUTHORIZATION","BEFORE_TB_COMMIT","AFTER_TB_BEFORE_T2","AFTER_T2")) {
            for (int trial=1;trial<=3;trial++) {
                Env env=setupEnv("r2matrix"+trial,LocalTime.of(8,0),LocalTime.of(18,0));
                JsonNode snap=prepareR2(env);
                snap=faultAndRecoverR2(env,snap,"CREATE_HOLD",snap.path("options").get(1).path("optionId").asText(),window,trial);
                snap=faultAndRecoverR2(env,snap,"CONFIRM",snap.path("activeHoldId").asText(),window,trial);
                String appt=snap.path("bookedAppointmentId").asText();
                snap=prepareChangeR2(env,appt,"RESCHEDULE");
                snap=faultAndRecoverR2(env,snap,"RESCHEDULE",snap.path("options").get(0).path("optionId").asText(),window,trial);
                assertEquals("CHANGED",snap.path("stage").asText());
                snap=prepareChangeR2(env,appt,"CANCEL");
                snap=faultAndRecoverR2(env,snap,"CANCEL",snap.path("options").get(0).path("optionId").asText(),window,trial);
                assertEquals("CANCELLED",snap.path("stage").asText());
                assertEquals(0,db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?",Integer.class,env.tid(),env.consId()));
            }
        }
    }

    @Test
    void r2_originalChallengeReplayAndViewMismatch() throws Exception {
        Env env=setupEnv("r2views",LocalTime.of(8,0),LocalTime.of(18,0));
        JsonNode snap=prepareR2(env);
        String key=UUID.randomUUID().toString(), option=snap.path("options").get(0).path("optionId").asText();
        JsonNode first=challengeR2(env,snap,"CREATE_HOLD",option,key);
        JsonNode second=challengeR2(env,snap,"CREATE_HOLD",snap.path("options").get(1).path("optionId").asText(),UUID.randomUUID().toString());
        JsonNode replay=challengeR2(env,snap,"CREATE_HOLD",option,key);
        assertEquals(first.path("challengeId"),replay.path("challengeId"));
        assertEquals("SUPERSEDED",replay.path("state").asText());
        assertEquals(first.path("expiresAt"),replay.path("expiresAt"));
        assertEquals(409,acceptR2(env,snap,first,UUID.randomUUID().toString()).statusCode());
        var mismatched=((com.fasterxml.jackson.databind.node.ObjectNode)second.deepCopy());
        mismatched.put("viewDigest",first.path("viewDigest").asText());
        assertNotEquals(first.path("viewDigest"),second.path("viewDigest"));
        assertEquals(409,acceptR2(env,snap,mismatched,UUID.randomUUID().toString()).statusCode());
        assertEquals(0,db.queryForObject("SELECT count(*) FROM agent_booking_action WHERE tenant_id=? AND action_type='CREATE_HOLD'",Integer.class,env.tid()));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=?",Integer.class,env.tid()));
        assertEquals(200,acceptR2(env,snap,second,UUID.randomUUID().toString()).statusCode());
        assertExactAuthorization(env.tid(),second);
    }

    private int waitForBlockedR2() throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime()<end) {
            int count=db.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid))>0 AND query NOT LIKE '%pg_stat_activity%'",Integer.class);
            if (count>0) return count;
            Thread.sleep(20);
        }
        fail("Expected a real PostgreSQL lock waiter");
        return 0;
    }

    @Test
    void r2_crossRunDifferentBodiesSameKeyAndSameChallengeDifferentKeys() throws Exception {
        Env env=setupEnv("r2race",LocalTime.of(8,0),LocalTime.of(18,0));
        JsonNode a=prepareR2(env);
        UUID order2=createTwoItemOrder(env.admin(),env.tid(),env.patAId(),env.exA(),env.exB());
        JsonNode ro2=negotiateReadOnlyToTrialReady(env,order2,"后天上午，两项必须同一天完成，只能用甲设备");
        var prepared=postJson(exUrl(env.tid())+"/bookings",env.patATok(),UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("sourceRunId",ro2.path("runId").asText(),"expectedRunVersion",ro2.path("runVersion").asText())));
        assertEquals(201,prepared.statusCode(),prepared.body());
        JsonNode b=MAPPER.readTree(prepared.body()).path("execution");
        String shared=UUID.randomUUID().toString();
        var pool=Executors.newFixedThreadPool(2);
        try (var lock=identity.dataSource().getConnection()) {
            lock.setAutoCommit(false);
            try (var ps=lock.prepareStatement("SELECT id FROM tenant WHERE id=? FOR UPDATE")) {ps.setObject(1,env.tid());ps.executeQuery().close();}
            List<Future<HttpResponse<String>>> futures=new ArrayList<>();
            for (JsonNode snap:List.of(a,b)) futures.add(pool.submit(() -> postJson(exUrl(env.tid())+"/"+snap.path("executionId").asText()+"/challenges",env.patATok(),shared,
                MAPPER.writeValueAsString(Map.of("expectedStageVersion",snap.path("stageVersion").asText(),"action","CREATE_HOLD","optionId",snap.path("options").get(0).path("optionId").asText())))));
            int blocked=waitForBlockedR2();
            lock.commit();
            List<HttpResponse<String>> results=List.of(futures.get(0).get(20,TimeUnit.SECONDS),futures.get(1).get(20,TimeUnit.SECONDS));
            assertEquals(List.of(201,409),results.stream().map(HttpResponse::statusCode).sorted().toList());
            var winner=MAPPER.readTree(results.stream().filter(r -> r.statusCode()==201).findFirst().orElseThrow().body());
            JsonNode snap=winner.path("execution"), c=winner.path("challenge");
            assertEquals(1,db.queryForObject("SELECT count(*) FROM agent_execution_challenge WHERE tenant_id=?",Integer.class,env.tid()));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM agent_execution_command WHERE tenant_id=? AND idempotency_key=?",Integer.class,env.tid(),UUID.fromString(shared)));
            lock.setAutoCommit(false);
            try (var ps=lock.prepareStatement("SELECT id FROM tenant WHERE id=? FOR UPDATE")) {ps.setObject(1,env.tid());ps.executeQuery().close();}
            Future<HttpResponse<String>> x=pool.submit(() -> acceptR2(env,snap,c,UUID.randomUUID().toString()));
            Future<HttpResponse<String>> y=pool.submit(() -> acceptR2(env,snap,c,UUID.randomUUID().toString()));
            blocked+=waitForBlockedR2();
            lock.commit();
            var xr=x.get(20,TimeUnit.SECONDS); var yr=y.get(20,TimeUnit.SECONDS);
            assertTrue(List.of(List.of(200,409),List.of(202,409)).contains(List.of(xr.statusCode(),yr.statusCode()).stream().sorted().toList()),xr.body()+" | "+yr.body());
            if (xr.statusCode()==202 || yr.statusCode()==202) {
                var cur=MAPPER.readTree(get(exUrl(env.tid())+"/"+snap.path("executionId").asText(),env.patATok()).body());
                var rec=postJson(exUrl(env.tid())+"/"+snap.path("executionId").asText()+"/controls",env.patATok(),UUID.randomUUID().toString(),MAPPER.writeValueAsString(Map.of("expectedStageVersion",cur.path("stageVersion").asText(),"action","RECOVER")));
                assertEquals(200,rec.statusCode(),rec.body());
            }
            assertExactAuthorization(env.tid(),c);
            assertEquals(1,receiptsForChallenge(env.tid(),c));
            auditBalancesR2(env);
            System.out.printf("R2_COMMAND_RACES crossRunWinner=%s pgBlockedObserved=%d challenges=%d receipts=%d%n",snap.path("executionId").asText(),blocked,
                db.queryForObject("SELECT count(*) FROM agent_execution_challenge WHERE tenant_id=?",Integer.class,env.tid()),receiptsForChallenge(env.tid(),c));
        } finally {pool.shutdownNow();}
    }

    private void awaitBlockedCountR2(int expected) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime()<end) {
            if (db.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid))>0 AND query NOT LIKE '%pg_stat_activity%'",Integer.class)>=expected) return;
            Thread.sleep(20);
        }
        fail("Expected "+expected+" actual PG blocked backends");
    }

    @Test
    void r2_authorizationStopLogoutAndExpiryRealLockCompetition() throws Exception {
        var pool=Executors.newFixedThreadPool(3);
        try {
            for (String rival:List.of("STOP","LOGOUT")) {
                Env env=setupEnv("r2first"+rival.toLowerCase(Locale.ROOT),LocalTime.of(8,0),LocalTime.of(18,0));
                JsonNode snap=prepareR2(env), c=challengeR2(env,snap,"CREATE_HOLD",snap.path("options").get(1).path("optionId").asText(),UUID.randomUUID().toString());
                // Test-only transaction barrier INSIDE the real STOP/logout statement. No simulated result.
                String table="STOP".equals(rival)?"agent_run":"auth_session";
                String condition="STOP".equals(rival)?"NEW.booking_stage='CANCELLED' AND OLD.booking_stage<>'CANCELLED'":"NEW.revoked_at IS NOT NULL AND OLD.revoked_at IS NULL";
                db.execute("CREATE OR REPLACE FUNCTION r2_competitor_barrier() RETURNS trigger AS $$ BEGIN IF "+condition+" THEN PERFORM pg_advisory_xact_lock(8060602); END IF; RETURN NEW; END $$ LANGUAGE plpgsql");
                db.execute("CREATE TRIGGER r2_competitor_barrier AFTER UPDATE ON "+table+" FOR EACH ROW EXECUTE FUNCTION r2_competitor_barrier()");
                try (var barrier=identity.dataSource().getConnection()) {
                    barrier.createStatement().execute("SELECT pg_advisory_lock(8060602)");
                    Future<HttpResponse<String>> first=pool.submit(() -> "STOP".equals(rival)
                        ?postJson(exUrl(env.tid())+"/"+snap.path("executionId").asText()+"/controls",env.patATok(),UUID.randomUUID().toString(),MAPPER.writeValueAsString(Map.of("expectedStageVersion",snap.path("stageVersion").asText(),"action","STOP")))
                        :postJson("http://127.0.0.1:"+port+"/api/auth/logout",env.patATok(),null,"{}"));
                    awaitBlockedCountR2(1);
                    Future<HttpResponse<String>> decision=pool.submit(() -> acceptR2(env,snap,c,UUID.randomUUID().toString()));
                    awaitBlockedCountR2(2);
                    barrier.createStatement().execute("SELECT pg_advisory_unlock(8060602)");
                    assertEquals("STOP".equals(rival)?200:204,first.get(20,TimeUnit.SECONDS).statusCode());
                    var rejected=decision.get(20,TimeUnit.SECONDS);
                    assertTrue(Set.of(401,403,409).contains(rejected.statusCode()),rejected.body());
                } finally {db.execute("DROP TRIGGER r2_competitor_barrier ON "+table);}
                assertEquals(0,receiptsForChallenge(env.tid(),c));
                assertEquals(0,db.queryForObject("SELECT count(*) FROM agent_booking_action WHERE tenant_id=? AND action_type='CREATE_HOLD'",Integer.class,env.tid()));
                assertEquals(0,db.queryForObject("SELECT count(*) FROM booking_hold WHERE tenant_id=?",Integer.class,env.tid()));
                System.out.printf("R2_LOCK_RACE rival=%s winner=RIVAL receipts=%d%n",rival,receiptsForChallenge(env.tid(),c));
            }
            for (String rival:List.of("STOP","LOGOUT")) {
                Env env=setupEnv("r2tbfirst"+rival.toLowerCase(Locale.ROOT),LocalTime.of(8,0),LocalTime.of(18,0));
                JsonNode snap=prepareR2(env), c=challengeR2(env,snap,"CREATE_HOLD",snap.path("options").get(1).path("optionId").asText(),UUID.randomUUID().toString());
                var tb=new CountDownLatch(1); var release=new CountDownLatch(1);
                Future<?> decision=pool.submit(() -> {
                    try {
                        executionService.submitDecisionWithFaultHook(env.patA(),env.tid(),UUID.randomUUID(),UUID.fromString(snap.path("executionId").asText()),Long.parseLong(snap.path("stageVersion").asText()),
                            UUID.fromString(c.path("challengeId").asText()),c.path("viewDigest").asText(),"ACCEPT",point -> {
                                if (point==com.medslot.infrastructure.agent.AgentBookingExecutionService.ExecFaultPoint.BEFORE_TB_COMMIT) {
                                    tb.countDown();
                                    try {assertTrue(release.await(15,TimeUnit.SECONDS));} catch (InterruptedException e) {throw new RuntimeException(e);}
                                }
                            },null);
                    } catch (com.medslot.infrastructure.agent.AgentPatientExecutionService.ExecutionException e) {
                        assertTrue(Set.of(401,403,409).contains(e.status())); // rival may win T2 after the irrevocable TB
                    }
                });
                assertTrue(tb.await(15,TimeUnit.SECONDS));
                String version=db.queryForObject("SELECT stage_version FROM agent_run WHERE tenant_id=? AND id=?",Long.class,env.tid(),UUID.fromString(snap.path("executionId").asText())).toString();
                Future<HttpResponse<String>> competitor=pool.submit(() -> "STOP".equals(rival)
                    ?postJson(exUrl(env.tid())+"/"+snap.path("executionId").asText()+"/controls",env.patATok(),UUID.randomUUID().toString(),MAPPER.writeValueAsString(Map.of("expectedStageVersion",version,"action","STOP")))
                    :postJson("http://127.0.0.1:"+port+"/api/auth/logout",env.patATok(),null,"{}"));
                waitForBlockedR2(); release.countDown(); decision.get(20,TimeUnit.SECONDS);
                var rivalResponse=competitor.get(20,TimeUnit.SECONDS);
                assertTrue(("STOP".equals(rival)?Set.of(200,409):Set.of(204)).contains(rivalResponse.statusCode()),rivalResponse.body());
                assertEquals(1,receiptsForChallenge(env.tid(),c));
                assertExactAuthorization(env.tid(),c); auditBalancesR2(env);
                System.out.printf("R2_LOCK_RACE rival=%s winner=TB receipts=%d%n",rival,receiptsForChallenge(env.tid(),c));
            }
            Env env=setupEnv("r2expiry",LocalTime.of(8,0),LocalTime.of(18,0));
            JsonNode snap=prepareR2(env);
            JsonNode h=challengeR2(env,snap,"CREATE_HOLD",snap.path("options").get(1).path("optionId").asText(),UUID.randomUUID().toString());
            snap=MAPPER.readTree(acceptR2(env,snap,h,UUID.randomUUID().toString()).body()).path("execution");
            db.update("UPDATE auth_session SET expires_at=clock_timestamp()+interval '3 seconds' WHERE tenant_id=? AND token_hash=?",env.tid(),env.patA().sessionHash());
            JsonNode c=challengeR2(env,snap,"CONFIRM",snap.path("activeHoldId").asText(),UUID.randomUUID().toString());
            JsonNode finalSnap=snap;
            try (var lock=identity.dataSource().getConnection()) {
                lock.setAutoCommit(false);
                try(var ps=lock.prepareStatement("SELECT id FROM tenant WHERE id=? FOR UPDATE")) {ps.setObject(1,env.tid());ps.executeQuery().close();}
                Future<HttpResponse<String>> decision=pool.submit(() -> acceptR2(env,finalSnap,c,UUID.randomUUID().toString()));
                waitForBlockedR2();
                while (db.queryForObject("SELECT clock_timestamp() < ?::timestamptz",Boolean.class,c.path("expiresAt").asText())) Thread.sleep(20);
                lock.commit();
                assertTrue(Set.of(401,403).contains(decision.get(20,TimeUnit.SECONDS).statusCode()));
            }
            assertEquals(0,receiptsForChallenge(env.tid(),c));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=?",Integer.class,env.tid()));
            auditBalancesR2(env);
            System.out.println("R2_LOCK_EXPIRY confirmReceipts="+receiptsForChallenge(env.tid(),c));
        } finally {pool.shutdownNow();}
    }

    @Test
    void r2_formAndAgentConfirmationBothDirections() throws Exception {
        for (boolean formFirst:List.of(true,false)) {
            Env env=setupEnv(formFirst?"r2formfirst":"r2agentfirst",LocalTime.of(8,0),LocalTime.of(18,0));
            JsonNode ready=prepareR2(env);
            JsonNode h=challengeR2(env,ready,"CREATE_HOLD",ready.path("options").get(1).path("optionId").asText(),UUID.randomUUID().toString());
            var accepted=acceptR2(env,ready,h,UUID.randomUUID().toString());
            assertEquals(200,accepted.statusCode(),accepted.body());
            JsonNode held=MAPPER.readTree(accepted.body()).path("execution");
            String hold=held.path("activeHoldId").asText(),run=held.path("executionId").asText();
            JsonNode c=challengeR2(env,held,"CONFIRM",hold,UUID.randomUUID().toString());
            var hr=db.queryForMap("SELECT plan_digest,version FROM booking_hold WHERE tenant_id=? AND id=?",env.tid(),UUID.fromString(hold));
            String formBody=MAPPER.writeValueAsString(Map.of("expectedHoldVersion",hr.get("version"),"planDigest",hr.get("plan_digest")));
            String formUrl="http://127.0.0.1:"+port+"/api/tenants/"+env.tid()+"/holds/"+hold+"/confirm";
            UUID decisionKey=UUID.randomUUID();
            var pool=Executors.newFixedThreadPool(2);
            try {
                var inside=new CountDownLatch(1); var release=new CountDownLatch(1);
                if (formFirst) {
                    assertThrows(InjectedR2Failure.class,() -> executionService.submitDecisionWithFaultHook(env.patA(),env.tid(),decisionKey,
                        UUID.fromString(run),Long.parseLong(held.path("stageVersion").asText()),UUID.fromString(c.path("challengeId").asText()),c.path("viewDigest").asText(),"ACCEPT",
                        point -> {if(point==com.medslot.infrastructure.agent.AgentBookingExecutionService.ExecFaultPoint.AFTER_AUTHORIZATION) throw new InjectedR2Failure();},null));
                    var form=postJson(formUrl,env.patATok(),UUID.randomUUID().toString(),formBody);
                    assertEquals(201,form.statusCode(),form.body());
                    var current=MAPPER.readTree(get(exUrl(env.tid())+"/"+run,env.patATok()).body());
                    var recovered=postJson(exUrl(env.tid())+"/"+run+"/controls",env.patATok(),UUID.randomUUID().toString(),MAPPER.writeValueAsString(Map.of("expectedStageVersion",current.path("stageVersion").asText(),"action","RECOVER")));
                    assertEquals(200,recovered.statusCode(),recovered.body());
                    assertEquals("BOOKED_EXTERNAL_CONFIRMED",MAPPER.readTree(recovered.body()).path("execution").path("stage").asText());
                    assertEquals(0,receiptsForChallenge(env.tid(),c),"An external confirmation cannot become an Agent receipt");
                } else {
                    Future<?> agent=pool.submit(() -> executionService.submitDecisionWithFaultHook(env.patA(),env.tid(),decisionKey,
                        UUID.fromString(run),Long.parseLong(held.path("stageVersion").asText()),UUID.fromString(c.path("challengeId").asText()),c.path("viewDigest").asText(),"ACCEPT",
                        point -> {if(point==com.medslot.infrastructure.agent.AgentBookingExecutionService.ExecFaultPoint.BEFORE_TB_COMMIT) {
                            inside.countDown();try {assertTrue(release.await(15,TimeUnit.SECONDS));}catch(InterruptedException e){throw new RuntimeException(e);}
                        }},null));
                    assertTrue(inside.await(15,TimeUnit.SECONDS));
                    Future<HttpResponse<String>> form=pool.submit(() -> postJson(formUrl,env.patATok(),UUID.randomUUID().toString(),formBody));
                    waitForBlockedR2();release.countDown();agent.get(20,TimeUnit.SECONDS);
                    assertEquals(409,form.get(20,TimeUnit.SECONDS).statusCode());
                    assertEquals(1,receiptsForChallenge(env.tid(),c));
                }
                assertEquals(1,db.queryForObject("SELECT count(*) FROM appointment WHERE tenant_id=? AND hold_id=?",Integer.class,env.tid(),UUID.fromString(hold)));
                assertEquals(2,db.queryForObject("SELECT count(*) FROM exam_task WHERE tenant_id=?",Integer.class,env.tid()));
                auditBalancesR2(env);
                System.out.printf("R2_FORM_AGENT winner=%s agentConfirmReceipts=%d%n",formFirst?"FORM":"AGENT",receiptsForChallenge(env.tid(),c));
            } finally {pool.shutdownNow();}
        }
    }

    @Test
    void r2_businessCutoffCapsTheDisplayedAndAuthorizedExpiry() throws Exception {
        Env env=setupEnv("r2cutoff",LocalTime.of(8,0),LocalTime.of(18,0));
        LocalDate today=LocalDate.now(SHANGHAI);
        Instant tomorrowEight=today.plusDays(1).atTime(8,0).atZone(SHANGHAI).toInstant();
        int minAdvance=Math.toIntExact(Duration.between(Instant.now(),tomorrowEight).toSeconds()-45);
        for(UUID exam:List.of(env.exA(),env.exB())) {
            long version=db.queryForObject("SELECT version FROM exam_item WHERE tenant_id=? AND id=?",Long.class,env.tid(),exam);
            version=identity.replaceBookingPolicy(env.admin(),env.tid(),exam,version,
                new BookingRules("Asia/Shanghai",today.minusDays(1),today.plusDays(30),minAdvance,86400*3650,true,0,true,0,true,true,120,0,WaitlistOrder.REGISTRATION_ORDER)).version();
            identity.publishExamRule(env.admin(),env.tid(),exam,version,"r2-cutoff");
        }
        UUID order=createTwoItemOrder(env.admin(),env.tid(),env.patAId(),env.exA(),env.exB());
        JsonNode ro=negotiateReadOnlyToTrialReady(env,order,"明天上午，两项必须同一天完成，只能用甲设备");
        var prepared=postJson(exUrl(env.tid())+"/bookings",env.patATok(),UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("sourceRunId",ro.path("runId").asText(),"expectedRunVersion",ro.path("runVersion").asText())));
        assertEquals(201,prepared.statusCode(),prepared.body());
        JsonNode snap=MAPPER.readTree(prepared.body()).path("execution");
        JsonNode c=challengeR2(env,snap,"CREATE_HOLD",snap.path("options").get(0).path("optionId").asText(),UUID.randomUUID().toString());
        Instant expected=tomorrowEight.minusSeconds(minAdvance);
        assertEquals(expected,Instant.parse(c.path("expiresAt").asText()));
        assertTrue(Duration.between(Instant.now(),expected).toSeconds()<60,"Business cutoff must shorten the 120-second challenge");
        assertEquals(200,acceptR2(env,snap,c,UUID.randomUUID().toString()).statusCode());
        assertExactAuthorization(env.tid(),c);
    }

    @Test
    void b1_fullHttpBookingRank2PurposeIsolationSecurityAnd100ConcurrentIdempotency() throws Exception {
        Env env = setupEnv("bk1", LocalTime.of(8, 0), LocalTime.of(14, 0));

        // 1. Real HTTP Read-Only negotiation -> VALID TRIAL_READY (multiple candidates -> Rank #2 available!)
        JsonNode roReady = negotiateReadOnlyToTrialReady(env, env.order1(), "明天上午，两项必须同一天完成，只能用甲设备");
        UUID roId = UUID.fromString(roReady.path("runId").asText());
        String roVer = roReady.path("runVersion").asText();

        // 2. 100-thread concurrent same Idempotency-Key POST /bookings -> 1 created (or all 201 with 99 replayed!)
        String prepKey = UUID.randomUUID().toString();
        String prepBody = MAPPER.writeValueAsString(Map.of("sourceRunId", roId.toString(), "expectedRunVersion", roVer));
        // First do 100 concurrent calls
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futs = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            futs.add(pool.submit(() -> {
                go.await();
                return postJson(exUrl(env.tid()) + "/bookings", env.patATok(), prepKey, prepBody);
            }));
        }
        go.countDown();
        Set<UUID> createdExecIds = new HashSet<>();
        int ok201 = 0;
        for (var f : futs) {
            var resp = f.get(30, TimeUnit.SECONDS);
            if (resp.statusCode() == 201) {
                ok201++;
                createdExecIds.add(UUID.fromString(MAPPER.readTree(resp.body()).path("execution").path("executionId").asText()));
            }
        }
        pool.shutdownNow();
        assertTrue(ok201 >= 1, "At least 1 concurrent prepare MUST succeed");
        assertEquals(1, createdExecIds.size(), "All 100 same-key requests MUST converge to 1 executionId!");
        UUID execId = createdExecIds.iterator().next();

        // Same key + DIFFERENT body -> 409 IDEMPOTENCY_KEY_REUSED
        assertEquals(409, postJson(exUrl(env.tid()) + "/bookings", env.patATok(), prepKey,
            MAPPER.writeValueAsString(Map.of("sourceRunId", UUID.randomUUID().toString(), "expectedRunVersion", "99"))).statusCode());

        // 3. GET /{executionId} (strictly read-only!) -> pick Rank #2 planId
        JsonNode snap1 = MAPPER.readTree(get(exUrl(env.tid()) + "/" + execId, env.patATok()).body());
        assertEquals("WAIT_HOLD_AUTH", snap1.path("stage").asText());
        assertTrue(snap1.path("options").size() >= 2, "Need >=2 formal plans to pick Rank #2");
        UUID rank2PlanId = UUID.fromString(snap1.path("options").get(1).path("optionId").asText());
        String rank2Digest = snap1.path("options").get(1).path("digest").asText();

        // Purpose isolation: ordinary Module 4 Hold MUST reject this AGENT-purpose plan!
        var planSvc = new SchedulePlanService(identity.dataSource(), identity, null);
        assertThrows(HoldException.class, () ->
            planSvc.holdService().createHold(env.patA(), env.tid(), new HoldCommand(rank2PlanId, rank2Digest, UUID.randomUUID())),
            "Ordinary Hold MUST NOT consume purpose='AGENT' plan!");
        assertEquals("AGENT", db.queryForObject("SELECT purpose FROM schedule_plan WHERE tenant_id=? AND id=?", String.class, env.tid(), rank2PlanId));

        // Security matrix: cross-patient 404, same-patient different login 403, ?token= 400, unknown field 400, >16KiB 413
        assertEquals(404, get(exUrl(env.tid()) + "/" + execId, env.patBTok()).statusCode());
        String patAOtherLogin = identity.login(env.tk(), "pa", PASS).token();
        assertEquals(403, get(exUrl(env.tid()) + "/" + execId, patAOtherLogin).statusCode());
        assertEquals(400, get(exUrl(env.tid()) + "/" + execId + "?token=abc", env.patATok()).statusCode());
        assertEquals(400, postJson(exUrl(env.tid()) + "/" + execId + "/challenges", env.patATok(), UUID.randomUUID().toString(),
            "{\"expectedStageVersion\":\"1\",\"action\":\"CREATE_HOLD\",\"optionId\":\"" + rank2PlanId + "\",\"extra\":1}").statusCode());
        assertEquals(413, postJson(exUrl(env.tid()) + "/changes", env.patATok(), UUID.randomUUID().toString(),
            "{\"appointmentId\":\"" + UUID.randomUUID() + "\",\"expectedAppointmentVersion\":\"1\",\"utterance\":\"" + "a".repeat(17000) + "\"}").statusCode());

        // 4. Issue Challenge H for Rank #2 -> REJECT (zero holds!) -> Re-issue Challenge H -> ACCEPT H -> HELD!
        String sv1 = snap1.path("stageVersion").asText();
        var chH1 = postJson(exUrl(env.tid()) + "/" + execId + "/challenges", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", sv1, "action", "CREATE_HOLD", "optionId", rank2PlanId.toString())));
        assertEquals(201, chH1.statusCode());
        JsonNode chH1Node = MAPPER.readTree(chH1.body()).path("challenge");
        var rejH = postJson(exUrl(env.tid()) + "/" + execId + "/decisions", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of(
                "expectedStageVersion", sv1,
                "challengeId", chH1Node.path("challengeId").asText(),
                "viewDigest", chH1Node.path("viewDigest").asText(),
                "decision", "REJECT")));
        assertEquals(200, rejH.statusCode());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM booking_hold WHERE tenant_id=? AND order_id=?", Integer.class, env.tid(), env.order1()));

        var chH2 = postJson(exUrl(env.tid()) + "/" + execId + "/challenges", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", sv1, "action", "CREATE_HOLD", "optionId", rank2PlanId.toString())));
        assertEquals(201, chH2.statusCode());
        JsonNode chH2Node = MAPPER.readTree(chH2.body()).path("challenge");
        var accH = postJson(exUrl(env.tid()) + "/" + execId + "/decisions", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of(
                "expectedStageVersion", sv1,
                "challengeId", chH2Node.path("challengeId").asText(),
                "viewDigest", chH2Node.path("viewDigest").asText(),
                "decision", "ACCEPT")));
        assertEquals(200, accH.statusCode());
        JsonNode heldSnap = MAPPER.readTree(accH.body()).path("execution");
        assertEquals("HELD", heldSnap.path("stage").asText());
        UUID holdId = UUID.fromString(heldSnap.path("activeHoldId").asText());
        assertNotNull(heldSnap.path("activeHoldExpiresAt").asText());

        // 5. Issue Challenge C for holdId -> ACCEPT C -> BOOKED!
        String sv2 = heldSnap.path("stageVersion").asText();
        var chC = postJson(exUrl(env.tid()) + "/" + execId + "/challenges", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", sv2, "action", "CONFIRM", "optionId", holdId.toString())));
        assertEquals(201, chC.statusCode());
        JsonNode chCNode = MAPPER.readTree(chC.body()).path("challenge");
        var accC = postJson(exUrl(env.tid()) + "/" + execId + "/decisions", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of(
                "expectedStageVersion", sv2,
                "challengeId", chCNode.path("challengeId").asText(),
                "viewDigest", chCNode.path("viewDigest").asText(),
                "decision", "ACCEPT")));
        assertEquals(200, accC.statusCode());
        JsonNode bookedSnap = MAPPER.readTree(accC.body()).path("execution");
        assertEquals("BOOKED", bookedSnap.path("stage").asText());
        UUID apptId = UUID.fromString(bookedSnap.path("bookedAppointmentId").asText());

        // STOP after BOOKED MUST NOT cancel confirmed appointment!
        var stopAfter = postJson(exUrl(env.tid()) + "/" + execId + "/controls", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", bookedSnap.path("stageVersion").asText(), "action", "STOP")));
        assertTrue(stopAfter.statusCode() == 200 || stopAfter.statusCode() == 409);
        assertEquals("CONFIRMED", db.queryForObject("SELECT status FROM appointment WHERE tenant_id=? AND id=?", String.class, env.tid(), apptId));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM exam_task WHERE tenant_id=? AND appointment_id=?", Integer.class, env.tid(), apptId));
        System.out.printf("D08_06_B1_HTTP_BOOKING_RANK2_PASS: execId=%s rank2Plan=%s holdId=%s apptId=%s conc100Ok=%d%n",
            execId, rank2PlanId, holdId, apptId, ok201);
    }

    // =========================================================================
    // B2: Ordinary Appointment Change (Reschedule, Partial Cancel Clarify, Full Remaining Cancel)
    // =========================================================================

    @Test
    void b2_httpChangeReschedulePartialCancelClarifyAndFullRemainingCancel() throws Exception {
        Env env = setupEnv("chg2", LocalTime.of(8, 0), LocalTime.of(18, 0));
        // Create ordinary (non-Agent) appointment with 2 tasks: mark Task A COMPLETED!
        var planSvc = new SchedulePlanService(identity.dataSource(), identity, null);
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant wS = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant wE = ZonedDateTime.of(tomorrow, LocalTime.of(12, 0), SHANGHAI).toInstant();
        var gen = planSvc.generatePlans(env.patA(), env.tid(), env.order1(), 1L, wS, wE,
            new PatientConstraintInput(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), null, false, true, SHANGHAI, 5, List.of()),
            RoutingMode.FORCE_JAVA);
        var p1 = gen.plans().getFirst();
        var hr = planSvc.holdService().createHold(env.patA(), env.tid(), new HoldCommand(p1.planId(), p1.planDigest(), UUID.randomUUID()));
        var cf = planSvc.confirmService().confirm(env.patA(), env.tid(), new ConfirmCommand(hr.holdId(), 1L, p1.planDigest(), UUID.randomUUID()));
        UUID apptId = cf.appointmentId();
        UUID taskA = db.queryForObject("""
            SELECT t.id FROM exam_task t
            JOIN exam_order_item i ON i.tenant_id = t.tenant_id AND i.id = t.item_id
            WHERE t.tenant_id = ? AND t.appointment_id = ? AND i.exam_item_id = ?
            LIMIT 1
            """, UUID.class, env.tid(), apptId, env.exA());
        db.update("""
            UPDATE exam_task
            SET status = 'COMPLETED',
                checked_in_at = clock_timestamp() - interval '20 minutes',
                started_at = clock_timestamp() - interval '15 minutes',
                ended_at = clock_timestamp() - interval '5 minutes',
                patient_protected_until = clock_timestamp(),
                started_by = ?, completed_by = ?
            WHERE tenant_id=? AND id=?
            """, env.admin().id(), env.admin().id(), env.tid(), taskA);

        // 1. Reschedule remaining task B to afternoon via HTTP!
        var rPrep = postJson(exUrl(env.tid()) + "/changes", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("appointmentId", apptId.toString(), "expectedAppointmentVersion", "1", "utterance", "把腹部CT改到明天下午")));
        assertEquals(201, rPrep.statusCode());
        JsonNode chgSnap = MAPPER.readTree(rPrep.body()).path("execution");
        UUID chgExecId = UUID.fromString(chgSnap.path("executionId").asText());
        assertEquals("PREVIEW_READY", chgSnap.path("stage").asText());
        UUID chgOptId = UUID.fromString(chgSnap.path("options").get(0).path("optionId").asText());
        String sv1 = chgSnap.path("stageVersion").asText();

        var chG = postJson(exUrl(env.tid()) + "/" + chgExecId + "/challenges", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", sv1, "action", "RESCHEDULE", "optionId", chgOptId.toString())));
        assertEquals(201, chG.statusCode(),chG.body());
        JsonNode chGNode = MAPPER.readTree(chG.body()).path("challenge");
        var accG = postJson(exUrl(env.tid()) + "/" + chgExecId + "/decisions", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of(
                "expectedStageVersion", sv1,
                "challengeId", chGNode.path("challengeId").asText(),
                "viewDigest", chGNode.path("viewDigest").asText(),
                "decision", "ACCEPT")));
        assertEquals(200, accG.statusCode());
        assertEquals("CHANGED", MAPPER.readTree(accG.body()).path("execution").path("stage").asText());
        assertEquals("COMPLETED", db.queryForObject("SELECT status FROM exam_task WHERE tenant_id=? AND id=?", String.class, env.tid(), taskA));

        // 2. Partial cancel utterance -> 200 NEEDS_CLARIFICATION (ZERO challenge created!)
        var rPart = postJson(exUrl(env.tid()) + "/changes", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("appointmentId", apptId.toString(), "expectedAppointmentVersion", "2", "utterance", "只取消胸部CT")));
        assertEquals(200, rPart.statusCode());
        assertEquals("NEEDS_CLARIFICATION", MAPPER.readTree(rPart.body()).path("execution").path("stage").asText());

        // 3. Full remaining cancel -> 201 -> Challenge CANCEL -> ACCEPT -> CANCELLED (Task A still COMPLETED!)
        var rCan = postJson(exUrl(env.tid()) + "/changes", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("appointmentId", apptId.toString(), "expectedAppointmentVersion", "2", "utterance", "取消这次全部预约")));
        assertEquals(201, rCan.statusCode());
        JsonNode canSnap = MAPPER.readTree(rCan.body()).path("execution");
        UUID canExecId = UUID.fromString(canSnap.path("executionId").asText());
        UUID canOptId = UUID.fromString(canSnap.path("options").get(0).path("optionId").asText());
        String canSv = canSnap.path("stageVersion").asText();

        var chCan = postJson(exUrl(env.tid()) + "/" + canExecId + "/challenges", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", canSv, "action", "CANCEL", "optionId", canOptId.toString())));
        assertEquals(201, chCan.statusCode());
        JsonNode chCanNode = MAPPER.readTree(chCan.body()).path("challenge");
        var accCan = postJson(exUrl(env.tid()) + "/" + canExecId + "/decisions", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of(
                "expectedStageVersion", canSv,
                "challengeId", chCanNode.path("challengeId").asText(),
                "viewDigest", chCanNode.path("viewDigest").asText(),
                "decision", "ACCEPT")));
        assertEquals(200, accCan.statusCode());
        assertEquals("CANCELLED", MAPPER.readTree(accCan.body()).path("execution").path("stage").asText());
        assertEquals("COMPLETED", db.queryForObject("SELECT status FROM exam_task WHERE tenant_id=? AND id=?", String.class, env.tid(), taskA));
        System.out.printf("D08_06_B2_HTTP_CHANGE_CANCEL_PASS: apptId=%s reschedExec=%s cancelExec=%s completedPreserved=true%n",
            apptId, chgExecId, canExecId);
    }

    // =========================================================================
    // B3: Child JVM halt(99) AFTER TB BEFORE T2 + New-PID HTTP POST /controls RECOVER (H, C, G_RESCHED, G_CANCEL)
    // =========================================================================

    @Test
    void b3_childJvmHaltAfterTbBeforeT2AndNewPidHttpRecoverAllFourActions() throws Exception {
        Env env = setupEnv("hlt3", LocalTime.of(8, 0), LocalTime.of(18, 0));
        long parentPid = ProcessHandle.current().pid();

        // Prepare booking -> halt(99) on CREATE_HOLD -> HTTP RECOVER -> HELD -> halt(99) on CONFIRM -> HTTP RECOVER -> BOOKED!
        JsonNode ro = negotiateReadOnlyToTrialReady(env, env.order1(), "明天上午");
        var prepResp = postJson(exUrl(env.tid()) + "/bookings", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("sourceRunId", ro.path("runId").asText(), "expectedRunVersion", ro.path("runVersion").asText())));
        assertEquals(201, prepResp.statusCode());
        JsonNode bkSnap = MAPPER.readTree(prepResp.body()).path("execution");
        UUID bkExecId = UUID.fromString(bkSnap.path("executionId").asText());
        UUID planId = UUID.fromString(bkSnap.path("options").get(0).path("optionId").asText());

        // Action 1: CREATE_HOLD child halt(99)
        var chH = MAPPER.readTree(postJson(exUrl(env.tid()) + "/" + bkExecId + "/challenges", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", bkSnap.path("stageVersion").asText(), "action", "CREATE_HOLD", "optionId", planId.toString()))).body()).path("challenge");
        long hChildPid = runChildHaltAfterTb(env.tid(), env.patATok(), bkExecId, bkSnap.path("stageVersion").asText(),
            chH.path("challengeId").asText(), chH.path("viewDigest").asText(), "BOOKING");
        assertNotEquals(parentPid, hChildPid);

        // Parent (new PID!) calls HTTP POST /controls RECOVER -> reconciles HELD without duplicate hold!
        JsonNode beforeRecH = MAPPER.readTree(get(exUrl(env.tid()) + "/" + bkExecId, env.patATok()).body());
        var recH = postJson(exUrl(env.tid()) + "/" + bkExecId + "/controls", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", beforeRecH.path("stageVersion").asText(), "action", "RECOVER")));
        assertEquals(200, recH.statusCode());
        JsonNode heldSnap = MAPPER.readTree(recH.body()).path("execution");
        assertEquals("HELD", heldSnap.path("stage").asText());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM booking_hold WHERE tenant_id=? AND order_id=?", Integer.class, env.tid(), env.order1()));

        // Action 2: CONFIRM child halt(99)
        UUID holdId = UUID.fromString(heldSnap.path("activeHoldId").asText());
        var chC = MAPPER.readTree(postJson(exUrl(env.tid()) + "/" + bkExecId + "/challenges", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", heldSnap.path("stageVersion").asText(), "action", "CONFIRM", "optionId", holdId.toString()))).body()).path("challenge");
        long cChildPid = runChildHaltAfterTb(env.tid(), env.patATok(), bkExecId, heldSnap.path("stageVersion").asText(),
            chC.path("challengeId").asText(), chC.path("viewDigest").asText(), "BOOKING");
        assertNotEquals(parentPid, cChildPid);

        JsonNode beforeRecC = MAPPER.readTree(get(exUrl(env.tid()) + "/" + bkExecId, env.patATok()).body());
        var recC = postJson(exUrl(env.tid()) + "/" + bkExecId + "/controls", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", beforeRecC.path("stageVersion").asText(), "action", "RECOVER")));
        assertEquals(200, recC.statusCode());
        JsonNode bookedSnap = MAPPER.readTree(recC.body()).path("execution");
        assertEquals("BOOKED", bookedSnap.path("stage").asText());
        UUID apptId = UUID.fromString(bookedSnap.path("bookedAppointmentId").asText());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM appointment WHERE tenant_id=? AND order_id=?", Integer.class, env.tid(), env.order1()));

        // Action 3: G_RESCHEDULE child halt(99) -> HTTP RECOVER -> CHANGED
        var rResResp = postJson(exUrl(env.tid()) + "/changes", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("appointmentId", apptId.toString(), "expectedAppointmentVersion", "1", "utterance", "把全部检查改到明天下午")));
        assertEquals(201, rResResp.statusCode(), "Reschedule prepare failed: " + rResResp.body());
        var rRes = MAPPER.readTree(rResResp.body()).path("execution");
        UUID resExecId = UUID.fromString(rRes.path("executionId").asText());
        var chR = MAPPER.readTree(postJson(exUrl(env.tid()) + "/" + resExecId + "/challenges", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", rRes.path("stageVersion").asText(), "action", "RESCHEDULE", "optionId", rRes.path("options").get(0).path("optionId").asText()))).body()).path("challenge");
        long rChildPid = runChildHaltAfterTb(env.tid(), env.patATok(), resExecId, rRes.path("stageVersion").asText(),
            chR.path("challengeId").asText(), chR.path("viewDigest").asText(), "CHANGE");
        assertNotEquals(parentPid, rChildPid);

        JsonNode beforeRecR = MAPPER.readTree(get(exUrl(env.tid()) + "/" + resExecId, env.patATok()).body());
        var recR = postJson(exUrl(env.tid()) + "/" + resExecId + "/controls", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", beforeRecR.path("stageVersion").asText(), "action", "RECOVER")));
        assertEquals(200, recR.statusCode());
        assertEquals("CHANGED", MAPPER.readTree(recR.body()).path("execution").path("stage").asText());

        // Action 4: G_CANCEL child halt(99) -> HTTP RECOVER -> CANCELLED
        long verAfterRes = db.queryForObject("SELECT version FROM appointment WHERE tenant_id=? AND id=?", Long.class, env.tid(), apptId);
        var rCanResp = postJson(exUrl(env.tid()) + "/changes", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("appointmentId", apptId.toString(), "expectedAppointmentVersion", Long.toString(verAfterRes), "utterance", "取消这次全部预约")));
        assertEquals(201, rCanResp.statusCode(), "Cancel prepare failed: " + rCanResp.body());
        var rCan = MAPPER.readTree(rCanResp.body()).path("execution");
        UUID canExecId = UUID.fromString(rCan.path("executionId").asText());
        var chCan = MAPPER.readTree(postJson(exUrl(env.tid()) + "/" + canExecId + "/challenges", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", rCan.path("stageVersion").asText(), "action", "CANCEL", "optionId", rCan.path("options").get(0).path("optionId").asText()))).body()).path("challenge");
        long canChildPid = runChildHaltAfterTb(env.tid(), env.patATok(), canExecId, rCan.path("stageVersion").asText(),
            chCan.path("challengeId").asText(), chCan.path("viewDigest").asText(), "CHANGE");
        assertNotEquals(parentPid, canChildPid);

        JsonNode beforeRecCan = MAPPER.readTree(get(exUrl(env.tid()) + "/" + canExecId, env.patATok()).body());
        var recCan = postJson(exUrl(env.tid()) + "/" + canExecId + "/controls", env.patATok(), UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", beforeRecCan.path("stageVersion").asText(), "action", "RECOVER")));
        assertEquals(200, recCan.statusCode());
        assertEquals("CANCELLED", MAPPER.readTree(recCan.body()).path("execution").path("stage").asText());

        assertExactAuthorization(env.tid(),chH);
        assertExactAuthorization(env.tid(),chC);
        assertExactAuthorization(env.tid(),chR);
        assertExactAuthorization(env.tid(),chCan);
        for (var challenge : List.of(chH,chC,chR,chCan)) assertEquals(1,receiptsForChallenge(env.tid(),challenge));
        int duplicateCommits=db.queryForObject("""
            SELECT count(*) FROM (
              SELECT a.action_id FROM agent_booking_action a JOIN operation_receipt r
                ON r.tenant_id=a.tenant_id AND r.principal_id=a.principal_id AND r.idempotency_key=a.booking_key
                AND r.operation_type=CASE WHEN a.action_type='CANCEL_APPOINTMENT' THEN 'CANCEL' ELSE a.action_type END
              WHERE a.tenant_id=? GROUP BY a.action_id HAVING count(*)>1
            ) d
            """,Integer.class,env.tid());
        assertEquals(0,duplicateCommits);
        System.out.printf("D08_06_B3_ALL4_CHILD_HALT_HTTP_RECOVER_PASS: parentPid=%d childPids=[H:%d,C:%d,G_RES:%d,G_CAN:%d] dupCommits=%d%n",
            parentPid, hChildPid, cChildPid, rChildPid, canChildPid, duplicateCommits);
    }

    private long runChildHaltAfterTb(UUID tid, String tok, UUID execId, String stageVer, String chalId, String viewDigest, String kind) throws Exception {
        String javaBin = System.getProperty("java.home") + "/bin/java";
        String cp = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(
            javaBin, "-cp", cp, AgentPatientExecChildMain.class.getName(),
            SCHEMA, tid.toString(), tok, execId.toString(), stageVer, chalId, viewDigest, UUID.randomUUID().toString(), kind);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        long childPid = -1L;
        StringBuilder out = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                out.append(line).append('\n');
                if (line.startsWith("CHILD_EXEC_PID=")) childPid = Long.parseLong(line.substring("CHILD_EXEC_PID=".length()).trim());
            }
        }
        assertTrue(proc.waitFor(30, TimeUnit.SECONDS), "Child JVM timed out: " + out);
        assertEquals(99, proc.exitValue(), "Child JVM MUST halt(99) after TB before T2! Output:\n" + out);
        assertTrue(childPid > 0, "Child PID must be captured");
        // Child OS process is confirmed dead (exit 99); advance its lease_until so parent can immediately take over & reconcile!
        db.update("UPDATE agent_run_job SET lease_until = clock_timestamp() - interval '1 second' WHERE tenant_id=? AND run_id=?",
            tid, execId);
        return childPid;
    }

    // =========================================================================
    // B4: Linux Docker 5-Item Complex CP-SAT HTTP Full Chain (Rank #2 -> H -> C -> BOOKED)
    // =========================================================================

    @Test
    void b4_linuxDockerCpSatFiveItemHttpRank2HoldAndConfirm() throws Exception {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String solverCp = System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        Assumptions.assumeTrue(!os.contains("win") && solverCp != null && !solverCp.isBlank(),
            "Linux Docker OR-Tools CP-SAT test skipped on Windows");

        Env env = setupEnv("cpsat5", LocalTime.of(8, 0), LocalTime.of(18, 0));
        LocalDate today = LocalDate.now(SHANGHAI);
        UUID tid = env.tid();
        String tok = env.patATok();
        long rm1V = db.queryForObject("SELECT version FROM exam_room WHERE tenant_id=? AND id=?", Long.class, tid, env.rm1Id());
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, env.stR1());

        var eq2 = identity.createEquipment(env.admin(), tid, env.deptId(), "ct2", "乙设备", "ct");
        long eq2V = identity.replaceEquipmentCapabilities(env.admin(), tid, env.deptId(), eq2.id(), eq2.version(), List.of("ct")).version();
        for (int off = 0; off <= 4; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq2V = identity.replaceResourceCalendar(env.admin(), tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            identity.putResourceQuota(env.admin(), tid, QuotaResourceKind.EQUIPMENT, eq2.id(), d, "Asia/Shanghai", 200, 0, 0);
        }
        rm1V = identity.replaceRoomEquipment(env.admin(), tid, env.deptId(), env.rm1Id(), rm1V, List.of(env.eq1Id(), eq2.id())).version();

        ExamItem exC = identity.createExamItem(env.admin(), tid, "exc", "头部CT", "imaging", "");
        ExamItem exD = identity.createExamItem(env.admin(), tid, "exd", "颈部CT", "imaging", "");
        ExamItem exE = identity.createExamItem(env.admin(), tid, "exe", "盆腔CT", "imaging", "");
        List<UUID> all5Ex = List.of(env.exA(), env.exB(), exC.id(), exD.id(), exE.id());
        identity.replaceRoomExamItems(env.admin(), tid, env.deptId(), env.rm1Id(), rm1V, all5Ex);
        identity.replaceStaffQualifications(env.admin(), tid, env.deptId(), env.stM1(), sv1, all5Ex, List.of(env.eq1Id(), eq2.id()));
        for (UUID exId : List.of(env.exA(), env.exB())) {
            long v = db.queryForObject("SELECT version FROM exam_item WHERE tenant_id=? AND id=?", Long.class, tid, exId);
            v = identity.replaceResourcePolicy(env.admin(), tid, exId, v, List.of(
                new ResourceCombination(UUID.randomUUID(), List.of(env.eq1Id()), List.of(env.stR1()), List.of(env.rm1Id())),
                new ResourceCombination(UUID.randomUUID(), List.of(eq2.id()), List.of(env.stR1()), List.of(env.rm1Id()))), List.of()).version();
            identity.publishExamRule(env.admin(), tid, exId, v, "pub with eq2");
        }
        for (ExamItem ex : List.of(exC, exD, exE)) {
            long v = identity.editExamItemDuration(env.admin(), tid, ex.id(), 600, ex.version()).version();
            v = identity.replaceExamResourceRequirements(env.admin(), tid, ex.id(), v, 1,
                List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamConsumables(env.admin(), tid, ex.id(), v, List.of(new ConsumableNeed(env.consId(), 1))).version();
            v = identity.replaceExamOccupationOffsets(env.admin(), tid, ex.id(), v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
            v = identity.replaceResourcePolicy(env.admin(), tid, ex.id(), v, List.of(
                new ResourceCombination(UUID.randomUUID(), List.of(env.eq1Id()), List.of(env.stR1()), List.of(env.rm1Id())),
                new ResourceCombination(UUID.randomUUID(), List.of(eq2.id()), List.of(env.stR1()), List.of(env.rm1Id()))), List.of()).version();
            v = identity.replaceBookingPolicy(env.admin(), tid, ex.id(), v,
                new BookingRules("Asia/Shanghai", today.minusDays(1), today.plusDays(30), 0, 86400 * 3650,
                    true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            identity.publishExamRule(env.admin(), tid, ex.id(), v, "pub " + ex.code());
        }

        UUID ord5 = UUID.randomUUID();
        UUID i1 = UUID.randomUUID(), i2 = UUID.randomUUID(), i3 = UUID.randomUUID(), i4 = UUID.randomUUID(), i5 = UUID.randomUUID();
        identity.createExamOrder(env.admin(), tid, ord5, env.patAId(), List.of(
            new OrderItemInput(i1, env.exA(), List.of()),
            new OrderItemInput(i2, env.exB(), List.of(i1)),
            new OrderItemInput(i3, exC.id(), List.of()),
            new OrderItemInput(i4, exD.id(), List.of()),
            new OrderItemInput(i5, exE.id(), List.of())));

        // 1. Read-Only HTTP -> CP-SAT TRIAL_READY
        var rStart = postJson(roUrl(tid), tok, UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("orderId", ord5.toString(), "utterance", "明天上午，必须同一天完成")));
        assertEquals(202, rStart.statusCode());
        UUID roId = UUID.fromString(MAPPER.readTree(rStart.body()).path("run").path("runId").asText());
        JsonNode roReady = pollRoPhase(tid, roId, tok, Set.of("TRIAL_READY"));
        assertEquals("CPSAT", roReady.path("solverEngine").asText());
        assertEquals("VALID", roReady.path("validityState").asText());

        // 2. Formal Prepare -> Rank #2 -> H -> HELD -> C -> BOOKED!
        var prep = postJson(exUrl(tid) + "/bookings", tok, UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("sourceRunId", roId.toString(), "expectedRunVersion", roReady.path("runVersion").asText())));
        assertEquals(201, prep.statusCode());
        JsonNode exSnap = MAPPER.readTree(prep.body()).path("execution");
        UUID exId = UUID.fromString(exSnap.path("executionId").asText());
        assertTrue(exSnap.path("options").size() >= 2);
        UUID rank2 = UUID.fromString(exSnap.path("options").get(1).path("optionId").asText());

        var chH = MAPPER.readTree(postJson(exUrl(tid) + "/" + exId + "/challenges", tok, UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", exSnap.path("stageVersion").asText(), "action", "CREATE_HOLD", "optionId", rank2.toString()))).body()).path("challenge");
        var accH = MAPPER.readTree(postJson(exUrl(tid) + "/" + exId + "/decisions", tok, UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", exSnap.path("stageVersion").asText(), "challengeId", chH.path("challengeId").asText(), "viewDigest", chH.path("viewDigest").asText(), "decision", "ACCEPT"))).body()).path("execution");
        assertEquals("HELD", accH.path("stage").asText());

        var chC = MAPPER.readTree(postJson(exUrl(tid) + "/" + exId + "/challenges", tok, UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", accH.path("stageVersion").asText(), "action", "CONFIRM", "optionId", accH.path("activeHoldId").asText()))).body()).path("challenge");
        var accC = MAPPER.readTree(postJson(exUrl(tid) + "/" + exId + "/decisions", tok, UUID.randomUUID().toString(),
            MAPPER.writeValueAsString(Map.of("expectedStageVersion", accH.path("stageVersion").asText(), "challengeId", chC.path("challengeId").asText(), "viewDigest", chC.path("viewDigest").asText(), "decision", "ACCEPT"))).body()).path("execution");
        assertEquals("BOOKED", accC.path("stage").asText());
        UUID apptId = UUID.fromString(accC.path("bookedAppointmentId").asText());
        assertEquals(5, db.queryForObject("SELECT COUNT(*) FROM exam_task WHERE tenant_id=? AND appointment_id=?", Integer.class, tid, apptId));
        System.out.printf("D08_06_B4_LINUX_CPSAT_5ITEM_HTTP_RANK2_BOOKED_PASS: engine=CPSAT rank2=%s apptId=%s tasks=5%n", rank2, apptId);
    }
}
