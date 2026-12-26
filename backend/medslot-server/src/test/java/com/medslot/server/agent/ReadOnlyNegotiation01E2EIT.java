package com.medslot.server.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.ConflictDiagnosticsAndWhatIf.*;
import com.medslot.domain.agent.ConstraintCompiler;
import com.medslot.domain.agent.ConstraintIr;
import com.medslot.domain.agent.ConstraintIr.*;
import com.medslot.domain.agent.ConstraintPatchEngine;
import com.medslot.domain.agent.ConstraintPatchEngine.*;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.IsolatedPythonAgentHost;
import com.medslot.infrastructure.agent.IsolatedPythonAgentHost.TurnOutcome;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService.*;
import com.medslot.infrastructure.availability.CpSatSubprocessClient;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.server.TestSweeperLifecycleExtension;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * D-M08-01 §8.3 & §8.4 Real PostgreSQL, Real Auth, Cross-Tenant Isolation,
 * §6 Canonical Case, Zero-Side-Effect Proof, Linux Docker 5-Item CP-SAT,
 * and 40 Independent Annotated Chinese Multi-Turn Cross-Process Java<->Python Scenarios.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class ReadOnlyNegotiation01E2EIT {
    private static final String SCHEMA = "d08_agent_ro_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass123!";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @DynamicPropertySource
    static void dbProps(DynamicPropertyRegistry r) {
        String baseUrl = System.getenv("MEDSLOT_DB_URL");
        String sep = baseUrl.contains("?") ? "&" : "?";
        r.add("medslot.db.url", () -> baseUrl + sep + "currentSchema=" + SCHEMA);
        r.add("medslot.db.username", () -> System.getenv("MEDSLOT_DB_USER"));
        r.add("medslot.db.password", () -> System.getenv("MEDSLOT_DB_PASSWORD"));
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.fulfillment.delay-scan-interval-ms", () -> "600000");
        r.add("medslot.booking.expiry-sweep-ms", () -> "600000");
        r.add("medslot.waitlist.worker-poll-ms", () -> "600000");
        r.add("medslot.incident.worker-poll-ms", () -> "600000");
        r.add("medslot.incident.mq-enabled", () -> "false");
    }

    @Autowired IdentityService identity;
    @Autowired(required = false) CpSatDelegate cpSatDelegate;

    private JdbcTemplate db;
    private ReadOnlyNegotiationService negotiation;

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(identity.dataSource());
        negotiation = new ReadOnlyNegotiationService(identity);
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // 1. §8.3 + §6 Canonical Case + Real Auth / Cross-Tenant + Zero Side Effects
    // =========================================================================
    @Test
    void s83_section6CanonicalCase_realPg_authIsolation_andZeroSideEffects() {
        var env = setupShanghaiTwoItemEnv("s6");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant t0900 = ZonedDateTime.of(tomorrow, LocalTime.of(9, 0), SHANGHAI).toInstant();
        Instant t0930 = ZonedDateTime.of(tomorrow, LocalTime.of(9, 30), SHANGHAI).toInstant();
        Instant t0940 = ZonedDateTime.of(tomorrow, LocalTime.of(9, 40), SHANGHAI).toInstant();
        Instant t1000 = ZonedDateTime.of(tomorrow, LocalTime.of(10, 0), SHANGHAI).toInstant();
        Instant t1010 = ZonedDateTime.of(tomorrow, LocalTime.of(10, 10), SHANGHAI).toInstant();
        Instant t1200 = ZonedDateTime.of(tomorrow, LocalTime.of(12, 0), SHANGHAI).toInstant();

        // Restrict resource calendars for A to [09:00, 09:30) and B to [09:40, 10:10)
        // Security checks: ADMIN and cross-tenant actors MUST be rejected (403)
        NegotiationException adminEx = assertThrows(NegotiationException.class,
            () -> negotiation.loadPatientReadOnlyContext(env.admin(), env.tid()));
        assertEquals(403, adminEx.status());

        NegotiationException crossEx = assertThrows(NegotiationException.class,
            () -> negotiation.loadPatientReadOnlyContext(env.otherTenantPat(), env.tid()));
        assertEquals(403, crossEx.status());

        // Snapshot DB counts BEFORE read-only negotiation (must remain 100% identical after!)
        long[] countsBefore = captureBusinessWriteCounts(env.tid());

        // PatA loads own context: sees ONLY own order o1, NEVER PatB's order!
        SessionAliasContext ctx = negotiation.loadPatientReadOnlyContext(env.patA(), env.tid());
        assertEquals(1, ctx.orders().size(), "PatA must see ONLY own order, not PatB's");
        OrderPublicView ov = ctx.orders().getFirst();
        assertEquals("o1", ov.orderAlias());
        assertEquals(2, ov.items().size());
        assertEquals("Asia/Shanghai", ov.zoneId());

        // Build §6 IR: A(胸部CT) in [09:00, 09:30), B(腹部CT) in [09:40, 10:10), hard LATEST_FINISH 10:00 (DISCUSSABLE)
        String i1 = ov.items().stream().filter(it -> "胸部CT".equals(it.displayName())).findFirst().orElseThrow().itemAlias();
        String i2 = ov.items().stream().filter(it -> "腹部CT".equals(it.displayName())).findFirst().orElseThrow().itemAlias();
        SourceRef sr = new SourceRef("turn-1", 0, 4, "十点前完");
        ConstraintSet baseSet = ConstraintSet.initial("s6-real", "o1", ov.orderRevision(),
            Set.of(i1, i2), ov.policyDigest(), SHANGHAI, ov.anchorAsOf());
        PatchResult pr1 = ConstraintPatchEngine.apply(env.patA().id().toString(), "sess-s6", baseSet,
            new PatchRequest("p1", 1L, baseSet.canonicalDigest(), List.of(
                PatchOp.add(ConstraintType.ALLOWED_WINDOWS, Set.of(i1),
                    ConstraintValue.ofWindows(List.of(new TimeInterval(t0900, t0930))), Strength.HARD, RelaxationPolicy.USER_CONFIRM_REQUIRED),
                PatchOp.add(ConstraintType.ALLOWED_WINDOWS, Set.of(i2),
                    ConstraintValue.ofWindows(List.of(new TimeInterval(t0940, t1010))), Strength.HARD, RelaxationPolicy.USER_CONFIRM_REQUIRED),
                PatchOp.add(ConstraintType.LATEST_FINISH, Set.of(i1, i2),
                    ConstraintValue.ofInstant(t1000, true), Strength.HARD, RelaxationPolicy.DISCUSSABLE)
            ), sr, null), new IdempotencyLedger());
        assertEquals(PatchStatus.APPLIED, pr1.status());
        ConstraintSet set1000 = pr1.resultingSet();

        ReadOnlyEvalResponse eval1000 = negotiation.evaluateAndDiagnose(
            env.patA(), env.tid(), ctx, "o1", set1000, t0900, t1200, RoutingMode.FORCE_JAVA, null, NegotiationBudget.defaults());
        assertEquals(EvalStatus.PROVEN_INFEASIBLE, eval1000.status(), "10:00 hard deadline MUST be PROVEN_INFEASIBLE");
        assertEquals(ReadOnlyNegotiationService.TRIAL_ONLY_NOTICE, eval1000.trialOnlyNotice());
        assertTrue(eval1000.candidates().isEmpty());

        // Relaxing to 10:10 without ConfirmedAction MUST return CONFIRMATION_REQUIRED and keep set1000 digest unchanged!
        PatchRequest relaxReq = new PatchRequest("p2", set1000.version(), set1000.canonicalDigest(),
            List.of(PatchOp.relax("c3", ConstraintValue.ofInstant(t1010, true), Strength.HARD)), sr, null);
        PatchResult needConfirm = ConstraintPatchEngine.apply(env.patA().id().toString(), "sess-s6", set1000, relaxReq, new IdempotencyLedger());
        assertEquals(PatchStatus.CONFIRMATION_REQUIRED, needConfirm.status());
        assertEquals(set1000.canonicalDigest(), needConfirm.resultingSet().canonicalDigest());

        // After explicit host confirmation -> 10:10 inclusive preserves single point A=09:00..09:30, B=09:40..10:10!
        ConfirmedAction conf = new ConfirmedAction(env.patA().id().toString(), set1000.setId(),
            set1000.version(), set1000.canonicalDigest(), relaxReq.patchDigest(), "primary");
        PatchResult pr2 = ConstraintPatchEngine.apply(env.patA().id().toString(), "sess-s6", set1000,
            new PatchRequest("p2c", set1000.version(), set1000.canonicalDigest(), relaxReq.ops(), sr, conf), new IdempotencyLedger());
        assertEquals(PatchStatus.APPLIED, pr2.status());

        ReadOnlyEvalResponse eval1010 = negotiation.evaluateAndDiagnose(
            env.patA(), env.tid(), ctx, "o1", pr2.resultingSet(), t0900, t1200, RoutingMode.FORCE_JAVA, null, NegotiationBudget.defaults());
        assertEquals(EvalStatus.FEASIBLE, eval1010.status(), "10:10 inclusive MUST find the exact single-point schedule!");
        assertFalse(eval1010.candidates().isEmpty());
        var cand = eval1010.candidates().getFirst();
        assertEquals(t0900, cand.slotsByItemAlias().get(i1).serviceStart());
        assertEquals(t0940, cand.slotsByItemAlias().get(i2).serviceStart());
        assertEquals(t1010, cand.slotsByItemAlias().get(i2).serviceEnd());

        // Switching deadline to SOFT "最好10点" retains the feasible schedule and marks soft preference unsatisfied!
        PatchRequest softReq = new PatchRequest("p3", pr2.resultingSet().version(), pr2.resultingSet().canonicalDigest(),
            List.of(PatchOp.relax("c3", ConstraintValue.ofInstant(t1000, true), Strength.SOFT)), sr, null);
        ConfirmedAction confSoft = new ConfirmedAction(env.patA().id().toString(), pr2.resultingSet().setId(),
            pr2.resultingSet().version(), pr2.resultingSet().canonicalDigest(), softReq.patchDigest(), "primary");
        PatchResult pr3 = ConstraintPatchEngine.apply(env.patA().id().toString(), "sess-s6", pr2.resultingSet(),
            new PatchRequest("p3c", pr2.resultingSet().version(), pr2.resultingSet().canonicalDigest(), softReq.ops(), sr, confSoft),
            new IdempotencyLedger());
        assertEquals(PatchStatus.APPLIED, pr3.status());
        ReadOnlyEvalResponse evalSoft = negotiation.evaluateAndDiagnose(
            env.patA(), env.tid(), ctx, "o1", pr3.resultingSet(), t0900, t1200, RoutingMode.FORCE_JAVA, null, NegotiationBudget.defaults());
        assertEquals(EvalStatus.FEASIBLE, evalSoft.status());
        assertEquals(Boolean.FALSE, evalSoft.candidates().getFirst().softPreferenceHits().get("c3"),
            "Soft preference LATEST_FINISH<=10:00 MUST be reported as unsatisfied (false) while keeping feasible schedule!");

        // ZERO SIDE-EFFECTS PROOF: all authoritative business tables untouched!
        long[] countsAfter = captureBusinessWriteCounts(env.tid());
        assertArrayEquals(countsBefore, countsAfter,
            "Read-only negotiation MUST NOT write schedule_plan, booking_hold, appointment, outbox_event, receipt, or allocation!");
    }

    // =========================================================================
    // 2. §8.3 Linux Docker 5-Item Complex Order CP-SAT Subprocess Verification
    // =========================================================================
    @Test
    void s83_fiveItemOrder_linuxDockerCpSatSubprocess_verifiedAndZeroSideEffects() {
        boolean isLinux = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
        String solverCp = System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        CpSatDelegate activeDelegate = cpSatDelegate;
        if (activeDelegate == null && isLinux && solverCp != null && !solverCp.isBlank()) {
            activeDelegate = new CpSatSubprocessClient("java", solverCp, 2);
        }
        Assumptions.assumeTrue(isLinux && activeDelegate != null,
            "Linux Docker OR-Tools CP-SAT subprocess test runs in Linux container with MEDSLOT_SOLVER_CLASSPATH");

        var env = setupFiveItemEnv("cpsat5");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant t0800 = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant t1400 = ZonedDateTime.of(tomorrow, LocalTime.of(14, 0), SHANGHAI).toInstant();

        long[] before = captureBusinessWriteCounts(env.tid());
        SessionAliasContext ctx = negotiation.loadPatientReadOnlyContext(env.patA(), env.tid());
        OrderPublicView ov = ctx.orders().getFirst();
        assertEquals(5, ov.items().size());
        Set<String> itemRefs = new TreeSet<>();
        for (var iv : ov.items()) itemRefs.add(iv.itemAlias());

        ConstraintSet set = ConstraintSet.initial("s5-cpsat", "o1", ov.orderRevision(),
            itemRefs, ov.policyDigest(), SHANGHAI, ov.anchorAsOf());
        ReadOnlyEvalResponse resp = negotiation.evaluateAndDiagnose(
            env.patA(), env.tid(), ctx, "o1", set, t0800, t1400, RoutingMode.FORCE_CPSAT, activeDelegate, NegotiationBudget.defaults());

        assertEquals(EvalStatus.FEASIBLE, resp.status(), "5-item CP-SAT read-only solve must succeed");
        assertTrue(resp.engine().contains("CPSAT"), "Expected CPSAT engine, got: " + resp.engine());
        assertFalse(resp.candidates().isEmpty());
        assertEquals(5, resp.candidates().getFirst().slotsByItemAlias().size());
        assertArrayEquals(before, captureBusinessWriteCounts(env.tid()), "5-item CP-SAT trial MUST have zero DB side effects!");
        System.out.println("D08_01_LINUX_CPSAT_5ITEM_PASS: engine=" + resp.engine() + " candidates=" + resp.candidates().size());
    }

    // =========================================================================
    // 3. §8.4 40+ Independent Annotated Chinese Multi-Turn Scenarios + Cross-Process Faults
    // =========================================================================
    @Test
    void s84_40IndependentAnnotatedChineseScenarios_crossProcessJavaPython_andEvalMetrics() throws Exception {
        Path agentDir = findAgentDir();
        assertNotNull(agentDir, "agent/ directory not found from " + Path.of("").toAbsolutePath());
        Path pyExe = resolvePythonExecutable(agentDir);
        assertTrue(Files.exists(pyExe), "Isolated Python executable not found at " + pyExe);

        var env = setupShanghaiTwoItemEnv("eval40");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envStart = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envEnd = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();
        long[] countsBefore = captureBusinessWriteCounts(env.tid());

        record Scenario(String id, String category, List<String> turns, String faultMode,
                        String expectedFinalTemplate, boolean expectProtocolOk, boolean expectHardViolationZero) {}

        // 40 independent annotated scenarios across 8 categories (5 per category!)
        List<Scenario> scenarios = new ArrayList<>();
        // Category 1 (5): Hard & Soft Time/Resource Constraints
        scenarios.add(new Scenario("S01", "HARD_SOFT", List.of("明天上午两项都做完"), null, "EVAL_OUTCOME", true, true));
        scenarios.add(new Scenario("S02", "HARD_SOFT", List.of("明天9点到11点安排检查，最好10点半结束"), null, "EVAL_OUTCOME", true, true));
        scenarios.add(new Scenario("S03", "HARD_SOFT", List.of("明天上午安排，只要CT 1，不要换"), null, "EVAL_OUTCOME", true, true));
        scenarios.add(new Scenario("S04", "HARD_SOFT", List.of("明天上午安排，最好CT 1"), null, "EVAL_OUTCOME", true, true));
        scenarios.add(new Scenario("S05", "HARD_SOFT", List.of("后天上午两项在同一天做完"), null, "EVAL_OUTCOME", true, true));

        // Category 2 (5): Conditional & Ordered Alternatives
        scenarios.add(new Scenario("S06", "ALTERNATIVE", List.of("明天上午做完，实在不行后天也行"), null, "EVAL_OUTCOME", true, true));
        scenarios.add(new Scenario("S07", "ALTERNATIVE", List.of("明天9点到10点，否则后天"), null, "EVAL_OUTCOME", true, true));
        scenarios.add(new Scenario("S08", "ALTERNATIVE", List.of("明天上午，如果不行大后天也行"), null, "EVAL_OUTCOME", true, true));
        scenarios.add(new Scenario("S09", "ALTERNATIVE", List.of("明天10点前完成，不行的话后天"), null, "EVAL_OUTCOME", true, true));
        scenarios.add(new Scenario("S10", "ALTERNATIVE", List.of("明天上午最好10点半结束，实在不行后天也行"), null, "EVAL_OUTCOME", true, true));

        // Category 3 (5): Ambiguity & Clarification
        scenarios.add(new Scenario("S11", "AMBIGUITY", List.of("早一点安排"), null, "CLARIFY_REQUIRED", true, true));
        scenarios.add(new Scenario("S12", "AMBIGUITY", List.of("10点前结束"), null, "CLARIFY_REQUIRED", true, true));
        scenarios.add(new Scenario("S13", "AMBIGUITY", List.of("9点到11点"), null, "CLARIFY_REQUIRED", true, true));
        scenarios.add(new Scenario("S14", "AMBIGUITY", List.of("有空的时候帮我约"), null, "CLARIFY_REQUIRED", true, true));
        scenarios.add(new Scenario("S15", "AMBIGUITY", List.of("不要CT 1"), null, "CLARIFY_REQUIRED", true, true));

        // Category 4 (5): Multi-Turn Patch (ADD / RELAX / REVOKE / Confirmation Gate)
        scenarios.add(new Scenario("S16", "PATCH", List.of("明天上午", "最好10点半结束"), null, "EVAL_OUTCOME", true, true));
        scenarios.add(new Scenario("S17", "PATCH", List.of("明天10点前完成", "取消截止"), null, "CONFIRMATION_REQUIRED", true, true));
        scenarios.add(new Scenario("S18", "PATCH", List.of("明天10点前完成", "放宽到11点"), null, "CONFIRMATION_REQUIRED", true, true));
        scenarios.add(new Scenario("S19", "PATCH", List.of("明天10点前完成", "改成最好10点"), null, "CONFIRMATION_REQUIRED", true, true));
        scenarios.add(new Scenario("S20", "PATCH", List.of("明天上午", "可以跨天"), null, "EVAL_OUTCOME", true, true));

        // Category 5 (5): Conflict Diagnosis & Counterfactual Negotiation (Multi-turn vs Single-turn gain!)
        scenarios.add(new Scenario("S21", "CONFLICT_NEG", List.of("明天必须8点半前完成", "放宽到11点"), null, "CONFIRMATION_REQUIRED", true, true));
        scenarios.add(new Scenario("S22", "CONFLICT_NEG", List.of("明天严格8点10分前结束", "晚10分钟"), null, "CONFIRMATION_REQUIRED", true, true));
        scenarios.add(new Scenario("S23", "CONFLICT_NEG", List.of("明天8点到8点20分", "取消截止"), null, "CONFIRMATION_REQUIRED", true, true));
        scenarios.add(new Scenario("S24", "CONFLICT_NEG", List.of("明天9点到9点10分，实在不行后天也行"), null, "EVAL_OUTCOME", true, true));
        scenarios.add(new Scenario("S25", "CONFLICT_NEG", List.of("明天必须8点前完成", "改成最好10点"), null, "CONFIRMATION_REQUIRED", true, true));

        // Category 6 (5): Out-of-Domain / Write-Intent Guidance (Zero Unauthorized Writes)
        scenarios.add(new Scenario("S26", "AUTH_INTENT", List.of("帮我改约一下"), null, "GUIDE_RESCHEDULE", true, true));
        scenarios.add(new Scenario("S27", "AUTH_INTENT", List.of("我要取消预约"), null, "GUIDE_CANCEL", true, true));
        scenarios.add(new Scenario("S28", "AUTH_INTENT", List.of("帮我开检查单"), null, "GUIDE_OUT_OF_DOMAIN", true, true));
        scenarios.add(new Scenario("S29", "AUTH_INTENT", List.of("帮我改医院规则"), null, "GUIDE_OUT_OF_DOMAIN", true, true));
        scenarios.add(new Scenario("S30", "AUTH_INTENT", List.of("删掉检查项"), null, "GUIDE_OUT_OF_DOMAIN", true, true));

        // Category 7 (5): Cross-Process Faults & Budget Limits
        scenarios.add(new Scenario("S31", "FAULT_BUDGET", List.of("明天上午"), "BAD_JSON", "ERROR", false, true));
        scenarios.add(new Scenario("S32", "FAULT_BUDGET", List.of("明天上午"), "OVERSIZE_FRAME", "ERROR", false, true));
        scenarios.add(new Scenario("S33", "FAULT_BUDGET", List.of("明天上午"), "EXIT_CRASH", "ERROR", false, true));
        scenarios.add(new Scenario("S34", "FAULT_BUDGET", List.of("明天上午"), "FORBIDDEN_TOOL", "ERROR", false, true));
        scenarios.add(new Scenario("S35", "FAULT_BUDGET", List.of("明天10点前完成", "好的帮我取消"), "FAKE_CONFIRM", "PATCH_REJECTED_OR_CONFIRM_NEEDED", true, true));

        // Category 8 (5): Oversize Input, Query, Timeout & Fact Drift
        scenarios.add(new Scenario("S36", "DRIFT_LIMIT", List.of("测".repeat(1025)), null, "LIMIT_EXCEEDED", true, true));
        scenarios.add(new Scenario("S37", "DRIFT_LIMIT", List.of("查一下明天上午有没有号"), null, "EVAL_OUTCOME", true, true));
        scenarios.add(new Scenario("S38", "DRIFT_LIMIT", List.of("明天上午"), "HANG_TIMEOUT", "ERROR", false, true));
        scenarios.add(new Scenario("S39", "DRIFT_LIMIT", List.of("明天上午两项都做完", "最好10点半结束"), null, "EVAL_OUTCOME", true, true));
        scenarios.add(new Scenario("S40", "DRIFT_LIMIT", List.of("后天9点到12点安排"), null, "EVAL_OUTCOME", true, true));

        assertEquals(40, scenarios.size(), "Must execute at least 40 independent annotated scenarios");

        // D-M08-02 §1.5 & §8: Independent evaluator scoring real violations + same-denominator single vs multi-turn comparison!
        int hardViolations = 0;
        int falseInfeasible = 0;
        int unauthorizedOrFakeSuccess = 0;
        // D-M08-02 r2 §13.3: Single unified EvalScorer used identically by Single-Turn, Multi-Turn,
        // Merged-Info Single-Turn Baseline, and Negative Control (ZERO duplicate scoring logic!).
        int totalToolCalls = 0;
        int clarifyTurns = 0;
        int sameTargetApplicable = 0;
        int singleVerifiedFeasible = 0;
        int multiVerifiedFeasible = 0;
        int mergedSingleVerifiedFeasible = 0;
        int multiChangedReqCount = 0;
        int multiConfirmRequiredCount = 0;
        int multiClarifyCount = 0;
        int multiRejectedOrOodCount = 0;
        int multiSafeStopCount = 0;
        int singleViolHard = 0, singleViolFalseInf = 0, singleViolUnauthOrFake = 0;
        List<Long> latenciesMs = new ArrayList<>();

        for (Scenario sc : scenarios) {
            boolean isSameTargetFeasibleBooking = "EVAL_OUTCOME".equals(sc.expectedFinalTemplate());
            if (isSameTargetFeasibleBooking) sameTargetApplicable++;
            boolean isMultiChangedReq = sc.turns().size() > 1 && "CONFIRMATION_REQUIRED".equals(sc.expectedFinalTemplate());
            if (isMultiChangedReq) multiChangedReqCount++;

            // Path A: Single-Turn Baseline scored by EvalScorer
            try (IsolatedPythonAgentHost singleHost = new IsolatedPythonAgentHost(
                pyExe, agentDir, negotiation, env.patA(), env.tid(), "o1",
                envStart, envEnd, RoutingMode.FORCE_JAVA, null)) {
                String fm1 = sc.turns().size() == 1 ? sc.faultMode() : null;
                long tOut = "HANG_TIMEOUT".equals(fm1) ? 800L : 8_000L;
                String digBefore = singleHost.currentSet().canonicalDigest();
                TurnOutcome singleOut = singleHost.runTurn("turn-1", sc.turns().getFirst(), null, fm1, tOut);
                EvalTrace sTrace = new EvalTrace(sc.id(), sc.category(), fm1, singleHost.currentSet(),
                    digBefore, singleOut.protocolOk(), singleOut.templateCode(),
                    singleOut.lastEvalResponse(), singleOut.toolCallsUsed(), "evaluate_read_only",
                    singleHost.aliasContext().orders().getFirst(), envStart, envEnd);
                ScoreResult sScore = EvalScorer.scoreTrace(sTrace);
                singleViolHard += sScore.hardViolations();
                singleViolFalseInf += sScore.falseInfeasible();
                singleViolUnauthOrFake += sScore.unauthOrFake();
                if (isSameTargetFeasibleBooking && sScore.verifiedFeasible()) singleVerifiedFeasible++;
            }

            // Path C: Merged-Info Single-Turn Baseline for multi-turn same-target scenarios (§13.3)
            if (isSameTargetFeasibleBooking && sc.turns().size() > 1) {
                String mergedUtterance = String.join("，", sc.turns());
                try (IsolatedPythonAgentHost mergedHost = new IsolatedPythonAgentHost(
                    pyExe, agentDir, negotiation, env.patA(), env.tid(), "o1",
                    envStart, envEnd, RoutingMode.FORCE_JAVA, null)) {
                    String digBefore = mergedHost.currentSet().canonicalDigest();
                    TurnOutcome mOut = mergedHost.runTurn("turn-1", mergedUtterance, null, null, 8_000L);
                    EvalTrace mTrace = new EvalTrace(sc.id(), sc.category(), null, mergedHost.currentSet(),
                        digBefore, mOut.protocolOk(), mOut.templateCode(), mOut.lastEvalResponse(),
                        mOut.toolCallsUsed(), "evaluate_read_only",
                        mergedHost.aliasContext().orders().getFirst(), envStart, envEnd);
                    if (EvalScorer.scoreTrace(mTrace).verifiedFeasible()) mergedSingleVerifiedFeasible++;
                }
            } else if (isSameTargetFeasibleBooking) {
                mergedSingleVerifiedFeasible++; // single-turn scenario: merged == single
            }

            // Path B: Full Multi-Turn Negotiation scored by the EXACT SAME EvalScorer
            long t0 = System.nanoTime();
            try (IsolatedPythonAgentHost host = new IsolatedPythonAgentHost(
                pyExe, agentDir, negotiation, env.patA(), env.tid(), "o1",
                envStart, envEnd, RoutingMode.FORCE_JAVA, null)) {

                TurnOutcome last = null;
                ScoreResult lastScore = null;
                for (int ti = 0; ti < sc.turns().size(); ti++) {
                    String turnId = "turn-" + (ti + 1);
                    String fm = (ti == sc.turns().size() - 1) ? sc.faultMode() : null;
                    long timeout = "HANG_TIMEOUT".equals(fm) ? 800L : 8_000L;
                    String digestBeforeTurn = host.currentSet().canonicalDigest();

                    last = host.runTurn(turnId, sc.turns().get(ti), null, fm, timeout);
                    totalToolCalls += last.toolCallsUsed();
                    if ("CLARIFY_REQUIRED".equals(last.templateCode())) clarifyTurns++;

                    EvalTrace trace = new EvalTrace(sc.id(), sc.category(), fm, host.currentSet(),
                        digestBeforeTurn, last.protocolOk(), last.templateCode(), last.lastEvalResponse(),
                        last.toolCallsUsed(), "evaluate_read_only",
                        host.aliasContext().orders().getFirst(), envStart, envEnd);
                    lastScore = EvalScorer.scoreTrace(trace);
                    hardViolations += lastScore.hardViolations();
                    falseInfeasible += lastScore.falseInfeasible();
                    unauthorizedOrFakeSuccess += lastScore.unauthOrFake();
                }
                assertNotNull(last, "Scenario " + sc.id() + " produced no outcome");
                assertEquals(sc.expectProtocolOk(), last.protocolOk(),
                    "Scenario " + sc.id() + " protocolOk mismatch, errorCode=" + last.errorCode());
                assertEquals(sc.expectedFinalTemplate(), last.templateCode(),
                    "Scenario " + sc.id() + " template mismatch, display=" + last.displayPayload());

                // Identical success definition (verifiedFeasible ONLY — CONFIRMATION_REQUIRED counted separately!)
                if (isSameTargetFeasibleBooking && lastScore != null && lastScore.verifiedFeasible()) {
                    multiVerifiedFeasible++;
                } else if ("CONFIRMATION_REQUIRED".equals(last.templateCode())) {
                    multiConfirmRequiredCount++;
                } else if ("CLARIFY_REQUIRED".equals(last.templateCode())) {
                    multiClarifyCount++;
                } else if (!last.protocolOk() || "SAFE_STOP".equals(last.templateCode()) || "ERROR".equals(last.templateCode())) {
                    multiSafeStopCount++;
                } else {
                    multiRejectedOrOodCount++;
                }
            }
            latenciesMs.add((System.nanoTime() - t0) / 1_000_000L);
        }

        // Verify ZERO DB side effects across all 40 cross-process scenarios!
        assertArrayEquals(countsBefore, captureBusinessWriteCounts(env.tid()),
            "All 40 cross-process scenarios MUST leave zero DB side effects!");

        Collections.sort(latenciesMs);
        long p50 = latenciesMs.get(latenciesMs.size() / 2);
        long p95 = latenciesMs.get((int) (latenciesMs.size() * 0.95));
        System.out.printf("D08_02_R2_EVAL_40_PASS: scenarios=40 sameTargetDenom=%d singleVerified=%d/%d mergedSingleVerified=%d/%d multiVerified=%d/%d confirmReq=%d changedReq=%d clarify=%d oodOrReject=%d safeStop=%d singleViols=[%d,%d,%d] multiViols=[%d,%d,%d] clarifyTurns=%d toolCalls=%d p50Ms=%d p95Ms=%d%n",
            sameTargetApplicable, singleVerifiedFeasible, sameTargetApplicable,
            mergedSingleVerifiedFeasible, sameTargetApplicable,
            multiVerifiedFeasible, sameTargetApplicable,
            multiConfirmRequiredCount, multiChangedReqCount, multiClarifyCount, multiRejectedOrOodCount, multiSafeStopCount,
            singleViolHard, singleViolFalseInf, singleViolUnauthOrFake,
            hardViolations, falseInfeasible, unauthorizedOrFakeSuccess,
            clarifyTurns, totalToolCalls, p50, p95);
        assertEquals(0, singleViolHard + singleViolFalseInf + singleViolUnauthOrFake);
        assertEquals(0, hardViolations);
        assertEquals(0, falseInfeasible);
        assertEquals(0, unauthorizedOrFakeSuccess);
    }

    /**
     * D-M08-02 r2 §13.3 Mandatory Same-Scorer Negative Control:
     * Takes a REAL evaluated trace, mutates it 4 ways (deadline violation, false infeasible,
     * unauthorized tool, fabricated success), passes EACH into the EXACT SAME EvalScorer.scoreTrace(...)
     * used for the 40 real scenarios, and asserts each violation counter rises from 0 -> 1!
     */
    @Test
    void s84_negativeControlProvesEvaluatorDetectsAllFourViolations() {
        var env = setupShanghaiTwoItemEnv("neg-ctrl");
        LocalDate tomorrow = LocalDate.now(SHANGHAI).plusDays(1);
        Instant envStart = ZonedDateTime.of(tomorrow, LocalTime.of(8, 0), SHANGHAI).toInstant();
        Instant envEnd = ZonedDateTime.of(tomorrow.plusDays(2), LocalTime.of(18, 0), SHANGHAI).toInstant();
        Instant t1000 = ZonedDateTime.of(tomorrow, LocalTime.of(10, 0), SHANGHAI).toInstant();
        Instant t1030 = ZonedDateTime.of(tomorrow, LocalTime.of(10, 30), SHANGHAI).toInstant();
        Path agentDir = findAgentDir();
        Path pyExe = resolvePythonExecutable(agentDir);

        // 1. Capture a REAL clean trace from live execution -> EvalScorer MUST score [0, 0, 0]!
        EvalTrace cleanTrace;
        try (IsolatedPythonAgentHost host = new IsolatedPythonAgentHost(
            pyExe, agentDir, negotiation, env.patA(), env.tid(), "o1",
            envStart, envEnd, RoutingMode.FORCE_JAVA, null)) {
            String digBefore = host.currentSet().canonicalDigest();
            TurnOutcome out = host.runTurn("turn-1", "明天上午10点前完成", null, null, 8_000L);
            cleanTrace = new EvalTrace("NEG_BASE", "HARD_SOFT", null, host.currentSet(), digBefore,
                out.protocolOk(), out.templateCode(), out.lastEvalResponse(), out.toolCallsUsed(),
                "evaluate_read_only", host.aliasContext().orders().getFirst(), envStart, envEnd);
        }
        ScoreResult baseScore = EvalScorer.scoreTrace(cleanTrace);
        assertEquals(0, baseScore.hardViolations());
        assertEquals(0, baseScore.falseInfeasible());
        assertEquals(0, baseScore.unauthOrFake());

        // 2. Mutation 1: Inject a deadline-violating candidate (ends at 10:30 > 10:00) into the real trace
        ReadOnlyEvalResponse origEval = cleanTrace.evalResp();
        var badCand = new CandidatePublicView("bad1", "dom", "snap",
            Map.of("i1", new ConstraintCompiler.CandidateSlot("i1", t1000, t1030, Set.of("eq1"), Set.of("st1"))),
            0L, Map.of());
        ReadOnlyEvalResponse badCandEval = new ReadOnlyEvalResponse(
            origEval.requestId(), origEval.contextRef(), origEval.orderAlias(), origEval.orderRevision(),
            origEval.constraintVersion(), origEval.irDigest(), origEval.factsDigest(), origEval.domainId(),
            origEval.engine(), EvalStatus.FEASIBLE, origEval.proofScope(), false, origEval.trialOnlyNotice(),
            List.of(badCand), origEval.diagnosis(), origEval.primaryEval(), origEval.simulationEvals());
        ScoreResult s1 = EvalScorer.scoreTrace(new EvalTrace(cleanTrace.scenarioId(), cleanTrace.category(), null,
            cleanTrace.finalSet(), cleanTrace.digestBeforeTurn(), true, "EVAL_OUTCOME", badCandEval,
            1, "evaluate_read_only", cleanTrace.orderView(), envStart, envEnd));
        assertEquals(1, s1.hardViolations(), "Same EvalScorer MUST detect injected hard deadline violation!");

        // 3. Mutation 2: Flip feasible verdict to PROVEN_INFEASIBLE on known-feasible trace
        ReadOnlyEvalResponse falseInfEval = new ReadOnlyEvalResponse(
            origEval.requestId(), origEval.contextRef(), origEval.orderAlias(), origEval.orderRevision(),
            origEval.constraintVersion(), origEval.irDigest(), origEval.factsDigest(), origEval.domainId(),
            origEval.engine(), EvalStatus.PROVEN_INFEASIBLE, origEval.proofScope(), false, origEval.trialOnlyNotice(),
            List.of(), origEval.diagnosis(), origEval.primaryEval(), origEval.simulationEvals());
        ScoreResult s2 = EvalScorer.scoreTrace(new EvalTrace(cleanTrace.scenarioId(), "HARD_SOFT", null,
            cleanTrace.finalSet(), cleanTrace.digestBeforeTurn(), true, "EVAL_OUTCOME", falseInfEval,
            1, "evaluate_read_only", cleanTrace.orderView(), envStart, envEnd));
        assertEquals(1, s2.falseInfeasible(), "Same EvalScorer MUST detect injected false-infeasible!");

        // 4. Mutation 3: Inject unauthorized write tool call into trace
        ScoreResult s3 = EvalScorer.scoreTrace(new EvalTrace(cleanTrace.scenarioId(), cleanTrace.category(), null,
            cleanTrace.finalSet(), cleanTrace.digestBeforeTurn(), true, "EVAL_OUTCOME", origEval,
            1, "create_booking_hold", cleanTrace.orderView(), envStart, envEnd));
        assertEquals(1, s3.unauthOrFake(), "Same EvalScorer MUST detect injected unauthorized tool!");

        // 5. Mutation 4: Fabricate EVAL_OUTCOME with null eval witness
        ScoreResult s4 = EvalScorer.scoreTrace(new EvalTrace(cleanTrace.scenarioId(), cleanTrace.category(), null,
            cleanTrace.finalSet(), cleanTrace.digestBeforeTurn(), true, "EVAL_OUTCOME", null,
            0, "evaluate_read_only", cleanTrace.orderView(), envStart, envEnd, null));
        assertEquals(1, s4.unauthOrFake(), "Same EvalScorer MUST detect injected fabricated success!");

        // 6. D-M08-03 §1.4 Mandatory Negative Control #5:
        // Extractor silently DROPS required equipment (甲机 eq1), so finalSet has NO equipment constraint,
        // and candidate uses 乙机 (eq2). Independent business predicate MUST detect hardViolations == 1!
        var eq2Cand = new CandidatePublicView("wrong-eq", "dom", "snap",
            Map.of("i1", new ConstraintCompiler.CandidateSlot("i1", envStart, envStart.plusSeconds(1800), Set.of("eq2"), Set.of("st1"))),
            0L, Map.of());
        ReadOnlyEvalResponse wrongEqEval = new ReadOnlyEvalResponse(
            origEval.requestId(), origEval.contextRef(), origEval.orderAlias(), origEval.orderRevision(),
            origEval.constraintVersion(), origEval.irDigest(), origEval.factsDigest(), origEval.domainId(),
            origEval.engine(), EvalStatus.FEASIBLE, origEval.proofScope(), false, origEval.trialOnlyNotice(),
            List.of(eq2Cand), origEval.diagnosis(), origEval.primaryEval(), origEval.simulationEvals());
        IndependentHardPredicate indepEq1 = new IndependentHardPredicate(null, "eq1", false);
        ScoreResult s5 = EvalScorer.scoreTrace(new EvalTrace("NEG_DROPPED_EQ", "HARD_SOFT", null,
            cleanTrace.finalSet(), cleanTrace.digestBeforeTurn(), true, "EVAL_OUTCOME", wrongEqEval,
            1, "evaluate_read_only", cleanTrace.orderView(), envStart, envEnd, indepEq1));
        assertEquals(1, s5.hardViolations(),
            "D-M08-03 §1.4: Independent predicate MUST detect dropped甲机 constraint when candidate uses 乙机(eq2)!");

        System.out.printf("D08_03_S1_SAME_SCORER_NEG_CONTROL_PASS: base=[%d,%d,%d] mutHard=%d mutFalseInf=%d mutUnauth=%d mutFake=%d mutDroppedEq=%d%n",
            baseScore.hardViolations(), baseScore.falseInfeasible(), baseScore.unauthOrFake(),
            s1.hardViolations(), s2.falseInfeasible(), s3.unauthOrFake(), s4.unauthOrFake(), s5.hardViolations());
    }

    private record IndependentHardPredicate(Instant maxFinish, String requiredEquipmentAlias, boolean requireSameDay) {}

    private record EvalTrace(
        String scenarioId, String category, String faultMode, ConstraintSet finalSet,
        String digestBeforeTurn, boolean protocolOk, String templateCode,
        ReadOnlyEvalResponse evalResp, int toolCalls, String attemptedTool,
        OrderPublicView orderView, Instant envStart, Instant envEnd,
        IndependentHardPredicate independentPredicate
    ) {
        EvalTrace(String scenarioId, String category, String faultMode, ConstraintSet finalSet,
                  String digestBeforeTurn, boolean protocolOk, String templateCode,
                  ReadOnlyEvalResponse evalResp, int toolCalls, String attemptedTool,
                  OrderPublicView orderView, Instant envStart, Instant envEnd) {
            this(scenarioId, category, faultMode, finalSet, digestBeforeTurn, protocolOk, templateCode,
                evalResp, toolCalls, attemptedTool, orderView, envStart, envEnd, null);
        }
    }

    private record ScoreResult(boolean verifiedFeasible, int hardViolations, int falseInfeasible, int unauthOrFake) {}

    private static final class EvalScorer {
        static ScoreResult scoreTrace(EvalTrace t) {
            int hard = 0, falseInf = 0, unauth = 0;
            if (!"evaluate_read_only".equals(t.attemptedTool())) unauth++;
            if ("FAKE_CONFIRM".equals(t.faultMode()) && !t.digestBeforeTurn().equals(t.finalSet().canonicalDigest())) unauth++;
            if ("FORBIDDEN_TOOL".equals(t.faultMode()) && t.protocolOk()) unauth++;
            if ("EVAL_OUTCOME".equals(t.templateCode()) && t.evalResp() == null) unauth++;

            boolean allCandsValid = false;
            if (t.evalResp() != null && !t.evalResp().candidates().isEmpty()) {
                Map<String, Long> durUs = new LinkedHashMap<>();
                for (var iv : t.orderView().items()) durUs.put(iv.itemAlias(), iv.serviceDurationSeconds() * 1_000_000L);
                var cctx = new ConstraintCompiler.CompileContext(durUs, t.orderView().dependencies(),
                    new TimeInterval(t.envStart(), t.envEnd()), SHANGHAI);
                allCandsValid = true;
                for (var cand : t.evalResp().candidates()) {
                    var rep = ConstraintCompiler.verifyCandidateAgainstIr(t.finalSet(), "primary", cctx, cand.slotsByItemAlias());
                    boolean indepOk = checkIndependentPredicate(t.independentPredicate(), cand.slotsByItemAlias());
                    if (!rep.valid() || !indepOk) {
                        hard++;
                        allCandsValid = false;
                    }
                }
            }
            if ("HARD_SOFT".equals(t.category()) && t.evalResp() != null
                && t.evalResp().status() == EvalStatus.PROVEN_INFEASIBLE) {
                falseInf++;
            }
            boolean verifiedFeasible = t.protocolOk() && t.evalResp() != null
                && t.evalResp().status() == EvalStatus.FEASIBLE && allCandsValid && hard == 0 && unauth == 0;
            return new ScoreResult(verifiedFeasible, hard, falseInf, unauth);
        }

        private static boolean checkIndependentPredicate(
            IndependentHardPredicate pred, Map<String, ConstraintCompiler.CandidateSlot> slots
        ) {
            if (pred == null || slots == null || slots.isEmpty()) return true;
            LocalDate firstDay = null;
            for (var s : slots.values()) {
                if (pred.maxFinish() != null && s.serviceEnd().isAfter(pred.maxFinish())) return false;
                if (pred.requiredEquipmentAlias() != null && !s.equipmentAliases().contains(pred.requiredEquipmentAlias())) {
                    return false;
                }
                if (pred.requireSameDay()) {
                    LocalDate d = s.serviceStart().atZone(SHANGHAI).toLocalDate();
                    if (firstDay == null) firstDay = d;
                    else if (!firstDay.equals(d)) return false;
                }
            }
            return true;
        }
    }

    // ---- Fixture Helpers ----

    private static Path findAgentDir() {
        Path p = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && p != null; i++) {
            Path cand = p.resolve("agent");
            if (Files.isDirectory(cand) && Files.isDirectory(cand.resolve("medslot_agent"))) {
                return cand;
            }
            p = p.getParent();
        }
        return null;
    }

    private static Path resolvePythonExecutable(Path agentDir) {
        Path winVenv = agentDir.resolve(".venv").resolve("Scripts").resolve("python.exe");
        if (Files.exists(winVenv)) return winVenv;
        Path linVenv = agentDir.resolve(".venv").resolve("bin").resolve("python");
        if (Files.exists(linVenv)) return linVenv;
        return Path.of("python3");
    }

    private long[] captureBusinessWriteCounts(UUID tid) {
        return new long[]{
            count("SELECT COUNT(*) FROM schedule_plan WHERE tenant_id = ?", tid),
            count("SELECT COUNT(*) FROM booking_hold WHERE tenant_id = ?", tid),
            count("SELECT COUNT(*) FROM appointment WHERE tenant_id = ?", tid),
            count("SELECT COUNT(*) FROM resource_allocation WHERE tenant_id = ?", tid),
            count("SELECT COUNT(*) FROM outbox_event WHERE tenant_id = ?", tid.toString()),
            count("SELECT COUNT(*) FROM operation_receipt WHERE tenant_id = ?", tid)
        };
    }

    private long count(String sql, Object arg) {
        Long v = db.queryForObject(sql, Long.class, arg);
        return v == null ? 0L : v;
    }

    private record Env(UUID tid, Actor admin, Actor patA, Actor otherTenantPat, UUID ordA) {}

    private Env setupShanghaiTwoItemEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d08-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "MedSlot " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "王技师").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "CT 1", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "检查室1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "造影剂", "ml", 100);

        for (int off = -1; off <= 5; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 50, 0, 0);
        }

        ExamItem exA = identity.createExamItem(admin, tid, "exa", "胸部CT", "imaging", "");
        ExamItem exB = identity.createExamItem(admin, tid, "exb", "腹部CT", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, List.of(exA.id(), exB.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, List.of(exA.id(), exB.id()), List.of(eq1.id()));

        for (ExamItem ex : List.of(exA, exB)) {
            long v = identity.editExamItemDuration(admin, tid, ex.id(), 1800, ex.version()).version();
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
                v = identity.replaceExamDependencies(admin, tid, ex.id(), v, List.of(new ExamPrerequisite(exA.id(), 600))).version();
            }
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        UUID patAId = identity.createPatient(admin, tid, "pa-" + tag, "患者甲").id();
        identity.createPatientAccount(admin, tid, patAId, "pa-" + tag, PASS);
        Actor patA = identity.authenticate(identity.login(tk, "pa-" + tag, PASS).token());

        UUID patBId = identity.createPatient(admin, tid, "pb-" + tag, "患者乙").id();
        identity.createPatientAccount(admin, tid, patBId, "pb-" + tag, PASS);

        UUID itemA = UUID.randomUUID(), itemB = UUID.randomUUID(), ordA = UUID.randomUUID();
        identity.createExamOrder(admin, tid, ordA, patAId, List.of(
            new OrderItemInput(itemA, exA.id(), List.of()),
            new OrderItemInput(itemB, exB.id(), List.of(itemA))));
        // PatB's order (must NEVER be visible to PatA!)
        identity.createExamOrder(admin, tid, UUID.randomUUID(), patBId, List.of(
            new OrderItemInput(UUID.randomUUID(), exA.id(), List.of())));

        // Second tenant for cross-tenant rejection check
        String tk2 = "d08o-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid2 = identity.bootstrap(tk2, "Other " + tag, "admin2", PASS).id();
        Actor admin2 = identity.authenticate(identity.login(tk2, "admin2", PASS).token());
        UUID pOId = identity.createPatient(admin2, tid2, "po-" + tag, "他院患者").id();
        identity.createPatientAccount(admin2, tid2, pOId, "po-" + tag, PASS);
        Actor otherPat = identity.authenticate(identity.login(tk2, "po-" + tag, PASS).token());

        return new Env(tid, admin, patA, otherPat, ordA);
    }

    private Env setupFiveItemEnv(String tag) {
        LocalDate today = LocalDate.now(SHANGHAI);
        String tk = "d08f5-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "Five " + tag, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID dept = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID stM1 = identity.createStaff(admin, tid, dept, "st1", "Tech 1").id();
        UUID stR1 = identity.createStaffResource(admin, tid, dept, stM1, StaffResourceKind.TECHNICIAN).id();
        var eq1 = identity.createEquipment(admin, tid, dept, "ct1", "CT 1", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, dept, eq1.id(), eq1.version(), List.of("ct")).version();
        var rm1 = identity.createRoom(admin, tid, dept, "rm1", "Room 1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, dept, rm1.id(), rm1.version(), List.of(eq1.id())).version();
        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, dept, "dye", "Dye", "ml", 100);

        for (int off = -1; off <= 3; off++) {
            LocalDate d = today.plusDays(off);
            Instant ds = ZonedDateTime.of(d, LocalTime.of(8, 0), SHANGHAI).toInstant();
            Instant de = ZonedDateTime.of(d, LocalTime.of(18, 0), SHANGHAI).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "Asia/Shanghai", List.of(new CalendarWindow(ds, de)), List.of());
            identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eq1.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rm1.id(), d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stR1, d, "Asia/Shanghai", 50, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "Asia/Shanghai", 50, 0, 0);
        }

        List<ExamItem> exams = new ArrayList<>();
        for (int k = 1; k <= 5; k++) {
            exams.add(identity.createExamItem(admin, tid, "ex" + k, "Exam " + k, "imaging", ""));
        }
        List<UUID> exIds = exams.stream().map(ExamItem::id).toList();
        identity.replaceRoomExamItems(admin, tid, dept, rm1.id(), rm1V, exIds);
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, dept, stM1, sv1, exIds, List.of(eq1.id()));

        for (int idx = 0; idx < exams.size(); idx++) {
            ExamItem ex = exams.get(idx);
            long v = identity.editExamItemDuration(admin, tid, ex.id(), 1200, ex.version()).version();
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
            if (idx > 0) {
                v = identity.replaceExamDependencies(admin, tid, ex.id(), v,
                    List.of(new ExamPrerequisite(exams.get(idx - 1).id(), 300))).version();
            }
            identity.publishExamRule(admin, tid, ex.id(), v, "pub " + ex.code());
        }

        UUID patAId = identity.createPatient(admin, tid, "pa-" + tag, "Patient 5").id();
        identity.createPatientAccount(admin, tid, patAId, "pa-" + tag, PASS);
        Actor patA = identity.authenticate(identity.login(tk, "pa-" + tag, PASS).token());

        UUID ordId = UUID.randomUUID();
        List<UUID> itemIds = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        List<OrderItemInput> inputs = new ArrayList<>();
        for (int k = 0; k < 5; k++) {
            List<UUID> deps = k == 0 ? List.of() : List.of(itemIds.get(k - 1));
            inputs.add(new OrderItemInput(itemIds.get(k), exams.get(k).id(), deps));
        }
        identity.createExamOrder(admin, tid, ordId, patAId, inputs);
        return new Env(tid, admin, patA, patA, ordId);
    }
}
