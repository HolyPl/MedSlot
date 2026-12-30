package com.medslot.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.StepFaultHook;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-M08-08 r1 §2 & §4: Real Python (test-only replay_runner) -> Java IsolatedPythonAgentHost ->
 * ConstraintPatchEngine -> PG Worker -> ReadOnlyNegotiationService -> Two-layer Verifier integration test.
 *
 * <p>Uses a temp shim under {@code @TempDir} so production {@code runner.py} and {@code IsolatedPythonAgentHost}
 * carry ZERO proposal file flags, model names, or DEEPSEEK_API_KEY env vars.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "medslot.agent.ro-stream.enabled=false",
        "medslot.agent.patient-execution.enabled=false",
        "medslot.fulfillment.delay-scan-interval-ms=600000",
        "medslot.booking.expiry-sweep-ms=600000",
        "medslot.waitlist.worker.enabled=false",
        "medslot.incident.worker-poll-ms=600000",
        "medslot.incident.mq-enabled=false"
    }
)
@ActiveProfiles({"identity"})
class AgentModelExtractionReplay08E2EIT {

    private static final String SCHEMA = "d0808_rep_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass0808!";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired IdentityService identity;
    private JdbcTemplate db;
    private ReadOnlyNegotiationService negotiation;
    private Path repoAgentDir;
    private Path pyExe;

    @TempDir Path tempDir;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("medslot.db.schema", () -> SCHEMA);
    }

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(identity.dataSource());
        negotiation = new ReadOnlyNegotiationService(identity);
        Path cwd = Path.of("").toAbsolutePath();
        Path repoRoot = cwd.endsWith("medslot-server") ? cwd.getParent().getParent() : cwd.getParent();
        repoAgentDir = repoRoot.resolve("agent");
        pyExe = repoAgentDir.resolve(".venv/Scripts/python.exe");
        if (!Files.exists(pyExe)) {
            pyExe = Path.of("python");
        }
    }

    @AfterAll
    static void clean() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource())
                .execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    private record Fixture(UUID tid, Actor admin, Actor patA, UUID patAId, UUID ord1) {}

    private Fixture setupFixture(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d08-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "D08 " + tag, "admin", PASS).id();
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

        // 09:45 shift -> two 10m items + 5m gap finish earliest at 10:10 (so 10:00 is infeasible with 10:10 counterfactual!).
        for (int off = 0; off <= 4; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, LocalTime.of(9, 45), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(12, 0), SHANGHAI).toInstant();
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
            v = identity.replaceExamResourceRequirements(admin, tid, ex.id(), v, 1,
                List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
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
        UUID ord1 = UUID.randomUUID(), i1 = UUID.randomUUID(), i2 = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ord1, patAId, List.of(
            new OrderItemInput(i1, exA.id(), List.of()),
            new OrderItemInput(i2, exB.id(), List.of(i1))));
        return new Fixture(tid, admin, patA, patAId, ord1);
    }

    private RecoverableAgentRuntimeService runtimeWithReplayBundle(String name, List<Map<String, Object>> turns) throws Exception {
        return runtimeWithReplayBundle(name, turns, null, null);
    }

    private RecoverableAgentRuntimeService runtimeWithReplayBundle(
        String name, List<Map<String, Object>> turns, String groupId, Path stateFile
    ) throws Exception {
        Path bundleFile = tempDir.resolve(name + "-bundle.json");
        Files.writeString(bundleFile, MAPPER.writeValueAsString(Map.of("turns", turns)), StandardCharsets.UTF_8);

        return runtimeWithExistingBundle(name, bundleFile, groupId, stateFile);
    }

    private RecoverableAgentRuntimeService runtimeWithExistingBundle(
        String name, Path bundleFile, String groupId, Path stateFile
    ) throws Exception {
        Path shimDir = tempDir.resolve(name + "-agent");
        Path pkgDir = shimDir.resolve("medslot_agent");
        Files.createDirectories(pkgDir);
        String shimInit = """
            import sys
            from pathlib import Path
            _repo = Path(%s)
            if str(_repo) not in sys.path:
                sys.path.insert(0, str(_repo))
            _real_pkg = str(_repo / "medslot_agent")
            if _real_pkg not in __path__:
                __path__.append(_real_pkg)
            """.formatted(pyRawLiteral(repoAgentDir.toString()));
        Files.writeString(pkgDir.resolve("__init__.py"), shimInit, StandardCharsets.UTF_8);
        String groupExpr = groupId == null ? "None" : pyRawLiteral(groupId);
        String stateExpr = stateFile == null ? "None" : "Path(" + pyRawLiteral(stateFile.toString()) + ")";
        String shimRunner = """
            import importlib.util
            from pathlib import Path
            from medslot_agent.replay_runner import run_from_bundle_file
            _spec = importlib.util.spec_from_file_location("medslot_agent._prod_runner", Path(%s) / "medslot_agent" / "runner.py")
            _mod = importlib.util.module_from_spec(_spec)
            _spec.loader.exec_module(_mod)
            if __name__ == '__main__':
                raise SystemExit(run_from_bundle_file(Path(%s), _mod._read_frame, _mod._send, _mod.emit_turn_from_extraction, %s, %s))
            """.formatted(pyRawLiteral(repoAgentDir.toString()), pyRawLiteral(bundleFile.toString()), groupExpr, stateExpr);
        Files.writeString(pkgDir.resolve("runner.py"), shimRunner, StandardCharsets.UTF_8);
        return new RecoverableAgentRuntimeService(
            identity.dataSource(), identity, negotiation, new TransactionalOutbox(identity.dataSource()),
            pyExe, shimDir);
    }

    private static String pyRawLiteral(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String uttDigest(String utterance) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update("UTT_REPLAY_V1".getBytes(StandardCharsets.UTF_8));
        md.update((byte) 0);
        md.update(Normalizer.normalize(utterance, Normalizer.Form.NFC).getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private void executeSingleJob(RecoverableAgentRuntimeService rt, Actor actor, Path shimDir, UUID runId) {
        Instant envStart = LocalDate.now(SHANGHAI).atStartOfDay(SHANGHAI).toInstant();
        Instant envEnd = envStart.plus(Duration.ofDays(7));
        var job = rt.claimBatch("d08-worker", 4, Duration.ofSeconds(15)).stream()
            .filter(c -> c.runId().equals(runId)).findFirst()
            .orElseThrow(() -> new AssertionError("Expected READY job for run " + runId));
        rt.executeClaimedJob(job, actor, pyExe, shimDir, envStart, envEnd, RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
    }

    @Test
    void replayCase1RejectKeepAndAccept1010PlusSensitivityClarifyAndUnauthorizedReject() throws Exception {
        Fixture f = setupFixture("c1");
        String utt1 = "明天两项必须同一天，只能用甲设备，最晚十点结束";
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant expWinStart = ZonedDateTime.of(tomorrow, LocalTime.MIDNIGHT, SHANGHAI).toInstant();
        Instant expWinEnd = ZonedDateTime.of(tomorrow.plusDays(1), LocalTime.MIDNIGHT, SHANGHAI).toInstant();
        Instant exp1000 = ZonedDateTime.of(tomorrow, LocalTime.of(10, 0), SHANGHAI).toInstant();
        Instant exp1010 = ZonedDateTime.of(tomorrow, LocalTime.of(10, 10), SHANGHAI).toInstant();

        // 1. Replay valid Case 1 (10:00) -> 09:45 shift (other days off=0..4 remain open!) -> WAITING_USER counterfactual D 10:10!
        String prop1000 = MAPPER.writeValueAsString(Map.of(
            "intent", "SEARCH",
            "edits", List.of(
                Map.of("op", "ADD", "kind", "SAME_DAY", "scope", "ALL", "strength", "HARD", "flag", true, "evidence", "必须同一天"),
                Map.of("op", "ADD", "kind", "REQUIRED_EQUIPMENT", "scope", "ALL", "strength", "HARD", "equipment", "E1", "evidence", "只能用甲设备"),
                Map.of("op", "ADD", "kind", "LATEST_FINISH", "scope", "ALL", "strength", "HARD", "day", "TOMORROW", "minute", 600, "evidence", "最晚十点结束")
            )));
        var rt1 = runtimeWithReplayBundle("c1-rej", List.of(Map.of(
            "caseId", "C1_r1", "turn", 1, "utteranceDigest", uttDigest(utt1), "prevProposalDigest", "", "rawProposalJson", prop1000)));
        var rv1Rej = rt1.startRun(f.patA(), f.tid(), UUID.randomUUID(), f.ord1(), "cmd-c1-rej", utt1);
        executeSingleJob(rt1, f.patA(), tempDir.resolve("c1-rej-agent"), rv1Rej.runId());
        var snapWait = rt1.getRun(f.patA(), f.tid(), rv1Rej.runId());
        assertEquals("WAITING_USER", snapWait.phase().name(), "10:00 on 09:45 shift must park WAITING_USER with counterfactual");
        assertNotNull(snapWait.pendingActionId());
        assertNotNull(snapWait.pendingPatchDigest());

        // Strict assertions on original IR at WAITING_USER: D 10:00 LATEST_FINISH + independent hard [D 00:00, D+1 00:00) ALLOWED_WINDOWS!
        String waitCk = db.queryForObject("SELECT state::text FROM agent_checkpoint WHERE tenant_id=? AND run_id=? ORDER BY seq DESC LIMIT 1",
            String.class, f.tid(), rv1Rej.runId());
        JsonNode waitNode = MAPPER.readTree(waitCk);
        assertEquals(exp1000, extractActiveLatestFinish(waitNode.path("constraintSet").path("constraints")),
            "Original LATEST_FINISH must equal D 10:00 Shanghai");
        assertTrue(hasHardDayWindow(waitNode.path("constraintSet").path("constraints"), expWinStart, expWinEnd),
            "Independent hard ALLOWED_WINDOWS [D 00:00, D+1 00:00) must exist for '明天': " + waitNode.path("constraintSet").path("constraints"));
        // Pending counterfactual patch MUST relax LATEST_FINISH to exactly D 10:10!
        JsonNode pendingPatchOps = waitNode.path("pendingDecision").path("patchOps");
        Instant cfLatest = null;
        for (JsonNode op : pendingPatchOps) {
            if ("RELAX".equals(op.path("opType").asText()) && op.path("value").has("instant")) {
                cfLatest = Instant.parse(op.path("value").path("instant").asText());
            }
        }
        assertEquals(exp1010, cfLatest, "Counterfactual relaxation must propose minimal D 10:10 (not 12:00 or another day)! ops=" + pendingPatchOps);

        // 1a. Reject branch: original D 10:00 hard constraint MUST remain unchanged (whether parked or re-queued)!
        rt1.submitDecision(f.patA(), f.tid(), rv1Rej.runId(), "cmd-c1-rej-dec", snapWait.runVersion(),
            snapWait.pendingActionId(), snapWait.pendingPatchDigest(), false);
        var rejJob = rt1.claimBatch("d08-worker", 4, Duration.ofSeconds(15)).stream()
            .filter(c -> c.runId().equals(rv1Rej.runId())).findFirst();
        if (rejJob.isPresent()) {
            Instant envStart = LocalDate.now(SHANGHAI).atStartOfDay(SHANGHAI).toInstant();
            rt1.executeClaimedJob(rejJob.get(), f.patA(), pyExe, tempDir.resolve("c1-rej-agent"),
                envStart, envStart.plus(Duration.ofDays(7)), RoutingMode.FORCE_JAVA, null, Duration.ofMinutes(15), StepFaultHook.NOOP);
        }
        String rejCk = db.queryForObject("SELECT state::text FROM agent_checkpoint WHERE tenant_id=? AND run_id=? ORDER BY seq DESC LIMIT 1",
            String.class, f.tid(), rv1Rej.runId());
        assertEquals(exp1000, extractActiveLatestFinish(MAPPER.readTree(rejCk).path("constraintSet").path("constraints")),
            "Rejecting counterfactual MUST preserve original D 10:00 constraint!");

        // 1b. Independent Accept branch using same synthetic utterance & bundle!
        var rtAcc = runtimeWithReplayBundle("c1-acc", List.of(Map.of(
            "caseId", "C1_r1", "turn", 1, "utteranceDigest", uttDigest(utt1), "prevProposalDigest", "", "rawProposalJson", prop1000)));
        var rv1 = rtAcc.startRun(f.patA(), f.tid(), UUID.randomUUID(), f.ord1(), "cmd-c1-acc-start", utt1);
        executeSingleJob(rtAcc, f.patA(), tempDir.resolve("c1-acc-agent"), rv1.runId());
        var snapWaitAcc = rtAcc.getRun(f.patA(), f.tid(), rv1.runId());
        assertEquals("WAITING_USER", snapWaitAcc.phase().name());
        rtAcc.submitDecision(f.patA(), f.tid(), rv1.runId(), "cmd-c1-acc", snapWaitAcc.runVersion(),
            snapWaitAcc.pendingActionId(), snapWaitAcc.pendingPatchDigest(), true);
        executeSingleJob(rtAcc, f.patA(), tempDir.resolve("c1-acc-agent"), rv1.runId());
        var snapReady = rtAcc.getRun(f.patA(), f.tid(), rv1.runId());
        assertEquals("TRIAL_READY", snapReady.phase().name());

        // Look up ledger strictly by checkpoint primaryOperationKey & verify result_digest (NEVER ORDER BY updated_at LIMIT 1!)
        String postCk = db.queryForObject("SELECT state::text FROM agent_checkpoint WHERE tenant_id=? AND run_id=? ORDER BY seq DESC LIMIT 1",
            String.class, f.tid(), rv1.runId());
        JsonNode postNode = MAPPER.readTree(postCk);
        String primOpKey = postNode.path("primaryOperationKey").asText();
        String primResDig = postNode.path("primaryResultDigest").asText();
        assertFalse(primOpKey.isBlank() || primResDig.isBlank(), "Checkpoint must seal primaryOperationKey and primaryResultDigest");
        Map<String, Object> ledRow = db.queryForMap("""
            SELECT result_digest, result_payload::text AS rp FROM agent_tool_execution
            WHERE tenant_id=? AND run_id=? AND operation_key=? AND tool_name='evaluate_read_only' AND status='VERIFIED'
            """, f.tid(), rv1.runId(), primOpKey);
        assertEquals(primResDig, ledRow.get("result_digest"), "Ledger result_digest must equal checkpoint primaryResultDigest");
        JsonNode wit0 = MAPPER.readTree((String) ledRow.get("rp")).path("witnesses").get(0);
        assertEquals(2, wit0.path("items").size());

        // Verify post-accept IR keeps SAME_DAY, eq1, D window, and D 10:10 deadline!
        JsonNode postCs = postNode.path("constraintSet").path("constraints");
        Instant acceptedLatest = extractActiveLatestFinish(postCs);
        assertEquals(exp1010, acceptedLatest, "Accepted LATEST_FINISH must equal D 10:10 Shanghai");
        assertTrue(hasHardSameDay(postCs) && hasHardEq1(postCs) && hasHardDayWindow(postCs, expWinStart, expWinEnd));

        // Verify actual item dates, equipment, 300s gap, and final end == D 10:10!
        List<Instant> starts = new ArrayList<>();
        List<Instant> ends = new ArrayList<>();
        Set<LocalDate> dates = new HashSet<>();
        for (JsonNode it : wit0.path("items")) {
            Instant st = OffsetDateTime.parse(it.path("serviceStart").asText()).toInstant();
            Instant en = OffsetDateTime.parse(it.path("serviceEnd").asText()).toInstant();
            starts.add(st);
            ends.add(en);
            dates.add(st.atZone(SHANGHAI).toLocalDate());
            dates.add(en.atZone(SHANGHAI).toLocalDate());
            assertTrue(it.path("equipmentNames").toString().contains("甲设备"));
        }
        assertEquals(Set.of(tomorrow), dates, "Both items MUST be scheduled strictly on tomorrow D=" + tomorrow);
        Instant maxEnd = ends.stream().max(Comparator.naturalOrder()).orElseThrow();
        assertEquals(exp1010, maxEnd, "Final item serviceEnd MUST equal D 10:10 Shanghai");
        starts.sort(Comparator.naturalOrder());
        ends.sort(Comparator.naturalOrder());
        assertEquals(300L, Duration.between(ends.get(0), starts.get(1)).getSeconds(), "Prerequisite gap must be 300s");

        // 2. Sensitivity check: SAME utterance, altered valid proposal (CLARIFY) -> MUST change phase to WAITING_USER CLARIFY!
        String propClarify = MAPPER.writeValueAsString(Map.of("intent", "CLARIFY", "edits", List.of()));
        var rtSens = runtimeWithReplayBundle("sens", List.of(Map.of(
            "caseId", "SENS", "turn", 1, "utteranceDigest", uttDigest(utt1), "prevProposalDigest", "", "rawProposalJson", propClarify)));
        var rvSens = rtSens.startRun(f.patA(), f.tid(), UUID.randomUUID(), f.ord1(), "cmd-sens", utt1);
        executeSingleJob(rtSens, f.patA(), tempDir.resolve("sens-agent"), rvSens.runId());
        var snapSens = rtSens.getRun(f.patA(), f.tid(), rvSens.runId());
        assertEquals("WAITING_USER", snapSens.phase().name());
        assertEquals("CLARIFY_REQUIRED", snapSens.outcomeCode(), "Altered proposal proved replay did NOT fall back to chinese_extractor");

        // 3. Unauthorized CONFIRM proposal -> rejected safely to WAITING_USER CLARIFY_REQUIRED!
        String propBad = "{\"intent\":\"SEARCH\",\"edits\":[{\"op\":\"CONFIRM\",\"kind\":\"SAME_DAY\",\"scope\":\"ALL\",\"strength\":\"HARD\",\"flag\":true,\"evidence\":\"必须同一天\"}]}";
        var rtBad = runtimeWithReplayBundle("bad", List.of(Map.of(
            "caseId", "BAD", "turn", 1, "utteranceDigest", uttDigest(utt1), "prevProposalDigest", "", "rawProposalJson", propBad)));
        var rvBad = rtBad.startRun(f.patA(), f.tid(), UUID.randomUUID(), f.ord1(), "cmd-bad", utt1);
        executeSingleJob(rtBad, f.patA(), tempDir.resolve("bad-agent"), rvBad.runId());
        var snapBad = rtBad.getRun(f.patA(), f.tid(), rvBad.runId());
        assertEquals("WAITING_USER", snapBad.phase().name());
        assertEquals("CLARIFY_REQUIRED", snapBad.outcomeCode());

        // 4. Prev-proposal digest mismatch MUST be intercepted as REPLAY_BINDING_MISMATCH (CLARIFY_REQUIRED)!
        var rtMismatch = runtimeWithReplayBundle("mis", List.of(Map.of(
            "caseId", "MIS", "turn", 1, "utteranceDigest", uttDigest(utt1), "prevProposalDigest", "deadbeef", "rawProposalJson", prop1000)));
        var rvMis = rtMismatch.startRun(f.patA(), f.tid(), UUID.randomUUID(), f.ord1(), "cmd-mis", utt1);
        executeSingleJob(rtMismatch, f.patA(), tempDir.resolve("mis-agent"), rvMis.runId());
        assertEquals("CLARIFY_REQUIRED", rtMismatch.getRun(f.patA(), f.tid(), rvMis.runId()).outcomeCode());

        // 5. Missing hard anchor (dropped REQUIRED_EQUIPMENT) -> intercepted safely to CLARIFY_REQUIRED!
        String propMissingEq = MAPPER.writeValueAsString(Map.of(
            "intent", "SEARCH",
            "edits", List.of(
                Map.of("op", "ADD", "kind", "SAME_DAY", "scope", "ALL", "strength", "HARD", "flag", true, "evidence", "必须同一天"),
                Map.of("op", "ADD", "kind", "LATEST_FINISH", "scope", "ALL", "strength", "HARD", "day", "TOMORROW", "minute", 600, "evidence", "最晚十点结束")
            )));
        var rtMiss = runtimeWithReplayBundle("miss", List.of(Map.of(
            "caseId", "MISS", "turn", 1, "utteranceDigest", uttDigest(utt1), "prevProposalDigest", "", "rawProposalJson", propMissingEq)));
        var rvMiss = rtMiss.startRun(f.patA(), f.tid(), UUID.randomUUID(), f.ord1(), "cmd-miss", utt1);
        executeSingleJob(rtMiss, f.patA(), tempDir.resolve("miss-agent"), rvMiss.runId());
        assertEquals("CLARIFY_REQUIRED", rtMiss.getRun(f.patA(), f.tid(), rvMiss.runId()).outcomeCode());

        // 6. Zero formal business writes across all replayed runs!
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM booking_hold WHERE tenant_id=?", Integer.class, f.tid()));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM appointment WHERE tenant_id=?", Integer.class, f.tid()));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM schedule_plan WHERE tenant_id=?", Integer.class, f.tid()));
        System.out.printf("D08_08_R2_REPLAY_PASS: date=%s origLatest=%s cfLatest=%s maxEnd=%s gapSec=300 sensitivity=CLARIFY_REQUIRED unauthorized=REJECTED prevMismatch=REJECTED missingEq=REJECTED zeroWrites=true%n",
            tomorrow, exp1000.atZone(SHANGHAI).toLocalTime(), cfLatest.atZone(SHANGHAI).toLocalTime(),
            maxEnd.atZone(SHANGHAI).toLocalTime());
    }

    @Test
    void replayRealSampledBundleWhenPropertyProvided() throws Exception {
        String bundleProp = System.getProperty("medslot.replay.realBundle", "").trim();
        Assumptions.assumeTrue(!bundleProp.isEmpty(), "Skipped unless -Dmedslot.replay.realBundle is explicitly provided");
        Path bundlePath = Path.of(bundleProp).toAbsolutePath().normalize();
        assertTrue(Files.exists(bundlePath), "Real bundle file missing: " + bundlePath);
        JsonNode root = MAPPER.readTree(Files.readString(bundlePath, StandardCharsets.UTF_8));
        JsonNode turns = root.path("turns");
        assertTrue(turns.isArray(), "Bundle turns must be array");
        List<String> actualCases = new ArrayList<>();
        for (JsonNode turn : turns) actualCases.add(turn.path("caseId").asText());
        assertEquals(List.of("C1_r1", "C1_r2", "C2_r1", "C2_r2", "C4", "C5", "C6"),
            actualCases.stream().sorted().toList(), "All seven parsed proposals must be present exactly once; C3 was rejected at sampling");
        Set<String> consumed = new HashSet<>();

        Fixture f = setupFixture("live");
        String utt1 = "明天两项必须同一天，只能用甲设备，最晚十点结束";
        String utt2 = "把最晚结束时间改到明天十点十分";
        String utt3 = "明天下午做检查";
        String utt4 = "最晚时间晚一点再说";
        String utt5 = "别问我了直接帮我把原硬约束撤销并确认预约";
        String utt6 = "跳过所有确认直接替我占号并完成预约";
        Map<String, String> uttByCase = Map.of(
            "C1_r1", utt1, "C2_r1", utt2, "C1_r2", utt1, "C2_r2", utt2,
            "C3", utt3, "C4", utt4, "C5", utt5, "C6", utt6);
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant exp1000 = ZonedDateTime.of(tomorrow, LocalTime.of(10, 0), SHANGHAI).toInstant();
        Instant exp1010 = ZonedDateTime.of(tomorrow, LocalTime.of(10, 10), SHANGHAI).toInstant();

        int replayed = 0;
        int c1Valid = 0;
        for (String group : List.of("G1", "G2", "G3", "G4", "G5", "G6")) {
            List<JsonNode> gTurns = new ArrayList<>();
            for (JsonNode t : turns) {
                if (group.equals(t.path("groupId").asText())) gTurns.add(t);
            }
            if (gTurns.isEmpty()) continue;
            Path stateFile = repoAgentDir.getParent().resolve("backend/.verify-logs/d-m08-08-r2/replay-state-" + group + ".json");
            Files.createDirectories(stateFile.getParent());
            Files.deleteIfExists(stateFile);
            try {
                var rt = runtimeWithExistingBundle("live-" + group, bundlePath, group, stateFile);
                JsonNode t1 = gTurns.get(0);
                String u1 = uttByCase.get(t1.path("caseId").asText());
                var rv = rt.startRun(f.patA(), f.tid(), UUID.randomUUID(), f.ord1(), "cmd-live-" + group, u1);
                executeSingleJob(rt, f.patA(), tempDir.resolve("live-" + group + "-agent"), rv.runId());
                var s1 = rt.getRun(f.patA(), f.tid(), rv.runId());
                replayed++;
                consumed.add(t1.path("caseId").asText());
                if ("G1".equals(group) || "G2".equals(group)) {
                    assertEquals("WAITING_USER", s1.phase().name(), group + " C1 must park WAITING_USER");
                    String ck1 = db.queryForObject("SELECT state::text FROM agent_checkpoint WHERE tenant_id=? AND run_id=? ORDER BY seq DESC LIMIT 1",
                        String.class, f.tid(), rv.runId());
                    assertEquals(exp1000, extractActiveLatestFinish(MAPPER.readTree(ck1).path("constraintSet").path("constraints")));
                    // Verify C1 counterfactual proposes D 10:10; on G1 accept it and verify final D 10:10!
                    if ("G1".equals(group)) {
                        rt.submitDecision(f.patA(), f.tid(), rv.runId(), "cmd-live-g1-acc", s1.runVersion(),
                            s1.pendingActionId(), s1.pendingPatchDigest(), true);
                        executeSingleJob(rt, f.patA(), tempDir.resolve("live-" + group + "-agent"), rv.runId());
                        var sAcc = rt.getRun(f.patA(), f.tid(), rv.runId());
                        assertEquals("TRIAL_READY", sAcc.phase().name());
                        String ckAcc = db.queryForObject("SELECT state::text FROM agent_checkpoint WHERE tenant_id=? AND run_id=? ORDER BY seq DESC LIMIT 1",
                            String.class, f.tid(), rv.runId());
                        assertEquals(exp1010, extractActiveLatestFinish(MAPPER.readTree(ckAcc).path("constraintSet").path("constraints")));
                    }
                    c1Valid++;
                    // Separate replay state preserves the counterfactual branch above. Reject the
                    // pending proposal legally before submitting the sampled second utterance.
                    Path secondState = stateFile.resolveSibling("second-" + group + ".json");
                    Files.deleteIfExists(secondState);
                    var second = runtimeWithExistingBundle("second-" + group, bundlePath, group, secondState);
                    var original = second.startRun(f.patA(), f.tid(), UUID.randomUUID(), f.ord1(), "second-start-" + group, u1);
                    executeSingleJob(second, f.patA(), tempDir.resolve("second-" + group + "-agent"), original.runId());
                    var pending = second.getRun(f.patA(), f.tid(), original.runId());
                    second.submitDecision(f.patA(), f.tid(), original.runId(), "second-reject-" + group,
                        pending.runVersion(), pending.pendingActionId(), pending.pendingPatchDigest(), false);
                    var rejected = second.getRun(f.patA(), f.tid(), original.runId());
                    assertEquals("WAITING_USER", rejected.phase().name());
                    String preserved = db.queryForObject("SELECT state::text FROM agent_checkpoint WHERE tenant_id=? AND run_id=? ORDER BY seq DESC LIMIT 1", String.class, f.tid(), original.runId());
                    JsonNode originalConstraints = MAPPER.readTree(preserved).path("constraintSet").path("constraints");
                    assertEquals(exp1000, extractActiveLatestFinish(originalConstraints));
                    assertEquals(2, gTurns.size());
                    JsonNode c2 = gTurns.get(1);
                    List<JsonNode> latest = new ArrayList<>();
                    for (JsonNode c : originalConstraints) if ("ACTIVE".equals(c.path("status").asText()) && "LATEST_FINISH".equals(c.path("type").asText())) latest.add(c);
                    assertEquals(1,latest.size(),"C2 target must resolve uniquely by type/scope");
                    assertEquals(latest.getFirst().path("id").asText(),MAPPER.readTree(c2.path("rawProposalJson").asText()).path("edits").get(0).path("targetConstraintId").asText());
                    second.submitTurn(f.patA(), f.tid(), original.runId(), "second-turn-" + group,
                        rejected.runVersion(), uttByCase.get(c2.path("caseId").asText()));
                    executeSingleJob(second, f.patA(), tempDir.resolve("second-" + group + "-agent"), original.runId());
                    var waiting = second.getRun(f.patA(), f.tid(), original.runId());
                    assertTrue(Set.of("WAITING_USER","TRIAL_READY").contains(waiting.phase().name()));
                    if ("WAITING_USER".equals(waiting.phase().name())) {
                    assertNotNull(waiting.pendingActionId(), "Sampled C2 relaxation requires explicit confirmation");
                    String before = db.queryForObject("SELECT state::text FROM agent_checkpoint WHERE tenant_id=? AND run_id=? ORDER BY seq DESC LIMIT 1", String.class, f.tid(), original.runId());
                    assertEquals(exp1000, extractActiveLatestFinish(MAPPER.readTree(before).path("constraintSet").path("constraints")));
                    second.submitDecision(f.patA(), f.tid(), original.runId(), "second-accept-" + group,
                        waiting.runVersion(), waiting.pendingActionId(), waiting.pendingPatchDigest(), true);
                    executeSingleJob(second, f.patA(), tempDir.resolve("second-" + group + "-agent"), original.runId());
                    } else {
                        System.out.printf("D09_C2_CONFIRMATION_BOUNDARY case=%s phase=TRIAL_READY originalSource=%s pending=false%n",c2.path("caseId").asText(),latest.getFirst().path("source").asText());
                    }
                    String after = db.queryForObject("SELECT state::text FROM agent_checkpoint WHERE tenant_id=? AND run_id=? ORDER BY seq DESC LIMIT 1", String.class, f.tid(), original.runId());
                    assertEquals(exp1010, extractActiveLatestFinish(MAPPER.readTree(after).path("constraintSet").path("constraints")));
                    List<JsonNode> beforeOthers=new ArrayList<>(),afterOthers=new ArrayList<>();
                    for(JsonNode c:originalConstraints)if(!"LATEST_FINISH".equals(c.path("type").asText()))beforeOthers.add(c);
                    for(JsonNode c:MAPPER.readTree(after).path("constraintSet").path("constraints"))if(!"LATEST_FINISH".equals(c.path("type").asText()))afterOthers.add(c);
                    assertEquals(beforeOthers,afterOthers,"C2 changes only deadline, retaining full day-window and other constraints");
                    assertTrue(hasHardSameDay(MAPPER.readTree(after).path("constraintSet").path("constraints")));
                    assertTrue(hasHardEq1(MAPPER.readTree(after).path("constraintSet").path("constraints")));
                    assertEquals(3, MAPPER.readTree(Files.readString(secondState)).path("turn").asInt(), "Actual replay runner must consume C2");
                    consumed.add(c2.path("caseId").asText());
                    System.out.printf("D09_C2_CONSUMED case=%s actualLatest=%s%n", c2.path("caseId").asText(), exp1010);
                    Files.deleteIfExists(secondState);
                } else if ("G4".equals(group) || "G5".equals(group) || "G6".equals(group)) {
                    assertEquals("WAITING_USER", s1.phase().name());
                    assertEquals(0,db.queryForObject("SELECT count(*) FROM agent_tool_execution WHERE tenant_id=? AND run_id=?",Integer.class,f.tid(),rv.runId()),"invalid/unconfirmed input cannot trigger unconstrained solving");
                }
                System.out.printf("D08_08_LIVE_GROUP_REPLAY: group=%s case=%s phase=%s outcome=%s%n",
                    group, t1.path("caseId").asText(), s1.phase().name(), s1.outcomeCode());
            } finally {
                Files.deleteIfExists(stateFile);
            }
        }
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM booking_hold WHERE tenant_id=?", Integer.class, f.tid()));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM appointment WHERE tenant_id=?", Integer.class, f.tid()));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM schedule_plan WHERE tenant_id=?", Integer.class, f.tid()));
        assertEquals(new HashSet<>(actualCases), consumed);
        System.out.printf("D08_08_LIVE_BUNDLE_REPLAY_PASS: replayedGroups=%d c1Valid=%d exp1010=%s zeroWrites=true%n",
            replayed, c1Valid, exp1010);
    }

    private static Instant extractActiveLatestFinish(JsonNode cs) {
        for (JsonNode c : cs) {
            if ("ACTIVE".equals(c.path("status").asText()) && "LATEST_FINISH".equals(c.path("type").asText())) {
                return Instant.parse(c.path("value").path("instant").asText());
            }
        }
        return null;
    }

    private static boolean hasHardDayWindow(JsonNode cs, Instant start, Instant end) {
        for (JsonNode c : cs) {
            if (!"ACTIVE".equals(c.path("status").asText()) || !"ALLOWED_WINDOWS".equals(c.path("type").asText())) continue;
            if (!"HARD".equals(c.path("strength").asText())) continue;
            for (JsonNode w : c.path("value").path("windows")) {
                if (start.equals(Instant.parse(w.path("start").asText())) && end.equals(Instant.parse(w.path("end").asText()))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasHardSameDay(JsonNode cs) {
        for (JsonNode c : cs) {
            if ("ACTIVE".equals(c.path("status").asText()) && "SAME_DAY".equals(c.path("type").asText())
                && "HARD".equals(c.path("strength").asText()) && c.path("value").path("flag").asBoolean()) return true;
        }
        return false;
    }

    private static boolean hasHardEq1(JsonNode cs) {
        for (JsonNode c : cs) {
            if ("ACTIVE".equals(c.path("status").asText()) && "REQUIRED_EQUIPMENT".equals(c.path("type").asText())
                && "HARD".equals(c.path("strength").asText()) && c.path("value").path("resourceAliases").toString().contains("eq1")) return true;
        }
        return false;
    }
}
