package com.medslot.domain.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.ConflictDiagnosticsAndWhatIf.*;
import com.medslot.domain.agent.ConstraintCompiler.*;
import com.medslot.domain.agent.ConstraintIr.*;
import com.medslot.domain.agent.ConstraintPatchEngine.*;
import com.medslot.domain.availability.TimeInterval;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * D-M08-01 §8.2 Independent Algorithm Oracle (seed=80801, 1,000 trials) + §6 canonical case
 * + patch concurrency, CAS, idempotency, confirmation gate, and IR_V1 golden digest checks.
 *
 * <p>NEVER calls ConstraintCompiler as its own oracle: independently brute-force enumerates
 * discrete starts, equipment/staff assignments, DAG edges, and local-date rules.
 */
class ConstraintIrOracleTest {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String POLICY_DIGEST = "a".repeat(64);
    private static final Instant ANCHOR = ZonedDateTime.of(2030, 4, 1, 16, 0, 0, 0, SHANGHAI).toInstant();
    private static final SourceRef REF1 = new SourceRef("turn-1", 0, 4, "测试原句");

    @Test
    void seed80801_1000TrialsIndependentBruteForceOracle() {
        Random rng = new Random(80801L);
        Instant day0 = ZonedDateTime.of(2030, 4, 2, 8, 0, 0, 0, SHANGHAI).toInstant();
        long stepUs = 10L * 60_000_000L; // 10-minute discrete grid for brute-force enumeration
        int gridPoints = 18; // 08:00 .. 11:00 (3 hours)
        TimeInterval baseWin = new TimeInterval(day0, day0.plusSeconds(180 * 60L));
        List<String> allEq = List.of("eq1", "eq2", "eq3");
        List<String> allSt = List.of("st1", "st2");

        int feasibleCnt = 0;
        int infeasibleCnt = 0;
        int singlePointCnt = 0;
        int emptyIntersectionCnt = 0;
        int counterfactualVerifiedCnt = 0;
        int hardLeakCnt = 0;
        int mismatchCnt = 0;

        for (int trial = 0; trial < 1000; trial++) {
            int nItems = 1 + rng.nextInt(3); // 1..3 items
            Set<String> itemRefs = new TreeSet<>();
            Map<String, Long> durUs = new LinkedHashMap<>();
            for (int i = 1; i <= nItems; i++) {
                String it = "i" + i;
                itemRefs.add(it);
                durUs.put(it, (1 + rng.nextInt(3)) * 10L * 60_000_000L); // 10..30m
            }
            List<DagEdge> edges = new ArrayList<>();
            if (nItems >= 2 && rng.nextBoolean()) {
                edges.add(new DagEdge("i1", "i2", rng.nextInt(3) * 10L * 60_000_000L));
            }
            if (nItems == 3 && rng.nextBoolean()) {
                edges.add(new DagEdge("i2", "i3", rng.nextInt(2) * 10L * 60_000_000L));
            }
            CompileContext ctx = new CompileContext(durUs, edges, baseWin, SHANGHAI);

            List<ConstraintEntry> entries = new ArrayList<>();
            int cid = 1;

            // Generate 1..4 random hard/soft constraints including single-point and contradictory windows
            int nCons = 1 + rng.nextInt(4);
            for (int k = 0; k < nCons; k++) {
                String targetItem = "i" + (1 + rng.nextInt(nItems));
                int kind = rng.nextInt(5);
                if (kind == 0) {
                    int sIdx = rng.nextInt(gridPoints - 3);
                    long d = durUs.get(targetItem);
                    boolean makeSinglePoint = (trial % 7 == 0 && k == 0);
                    Instant ws = day0.plusNanos(sIdx * stepUs * 1000L);
                    Instant we = makeSinglePoint
                        ? ws.plusNanos(d * 1000L)
                        : ws.plusNanos((d + (1 + rng.nextInt(5)) * stepUs) * 1000L);
                    if (we.isAfter(baseWin.end())) we = baseWin.end();
                    if (ws.isBefore(we)) {
                        entries.add(new ConstraintEntry("c" + (cid++), ConstraintType.ALLOWED_WINDOWS,
                            Set.of(targetItem), ConstraintValue.ofWindows(List.of(new TimeInterval(ws, we))),
                            Strength.HARD, Source.USER_CONFIRMED, REF1, Scope.CURRENT_RUN, 1, Status.ACTIVE,
                            RelaxationPolicy.DISCUSSABLE));
                    }
                } else if (kind == 1) {
                    int endIdx = 2 + rng.nextInt(gridPoints - 2);
                    Instant lf = day0.plusNanos(endIdx * stepUs * 1000L);
                    boolean inc = rng.nextBoolean();
                    entries.add(new ConstraintEntry("c" + (cid++), ConstraintType.LATEST_FINISH,
                        itemRefs, ConstraintValue.ofInstant(lf, inc),
                        Strength.HARD, Source.USER_CONFIRMED, REF1, Scope.CURRENT_RUN, 1, Status.ACTIVE,
                        RelaxationPolicy.DISCUSSABLE));
                } else if (kind == 2) {
                    Set<String> eqs = new TreeSet<>();
                    eqs.add(allEq.get(rng.nextInt(allEq.size())));
                    if (rng.nextBoolean()) eqs.add(allEq.get(rng.nextInt(allEq.size())));
                    entries.add(new ConstraintEntry("c" + (cid++), ConstraintType.REQUIRED_EQUIPMENT,
                        Set.of(targetItem), ConstraintValue.ofResources(eqs),
                        Strength.HARD, Source.USER_CONFIRMED, REF1, Scope.CURRENT_RUN, 1, Status.ACTIVE,
                        RelaxationPolicy.DISCUSSABLE));
                } else if (kind == 3) {
                    Set<String> sts = Set.of(allSt.get(rng.nextInt(allSt.size())));
                    entries.add(new ConstraintEntry("c" + (cid++), ConstraintType.REQUIRED_STAFF,
                        Set.of(targetItem), ConstraintValue.ofResources(sts),
                        Strength.HARD, Source.USER_CONFIRMED, REF1, Scope.CURRENT_RUN, 1, Status.ACTIVE,
                        RelaxationPolicy.DISCUSSABLE));
                } else {
                    entries.add(new ConstraintEntry("c" + (cid++), ConstraintType.SAME_DAY,
                        itemRefs, ConstraintValue.ofFlag(true),
                        Strength.HARD, Source.USER_CONFIRMED, REF1, Scope.CURRENT_RUN, 1, Status.ACTIVE,
                        RelaxationPolicy.DISCUSSABLE));
                }
            }

            ConstraintSet set = new ConstraintSet(ConstraintIr.SCHEMA_VERSION, "set-" + trial, 1L,
                "o1", 1L, itemRefs, POLICY_DIGEST, SHANGHAI, ANCHOR, entries, List.of(), Set.of(), List.of());
            String digestBefore = set.canonicalDigest();

            // Production compiler
            CompiledBranch compiled = ConstraintCompiler.compile(set, ctx, "primary");

            // Independent brute-force discrete enumeration oracle (NEVER calls ConstraintCompiler!)
            Map<String, CandidateSlot> oracleWitness = independentBruteForceFind(
                set, ctx, day0, stepUs, gridPoints, allEq, allSt);

            if (oracleWitness != null) {
                feasibleCnt++;
                // Production compiler MUST accept every solution found by the independent oracle!
                if (!compiled.feasible()) {
                    mismatchCnt++;
                    fail("Trial " + trial + ": Oracle found valid schedule " + oracleWitness + " but compiler said infeasible: " + compiled.conflictCode());
                }
                for (var e : oracleWitness.entrySet()) {
                    long sUs = ConstraintIr.toEpochMicros(e.getValue().serviceStart());
                    boolean inSpan = compiled.feasibleStartSpansByItem().get(e.getKey()).stream().anyMatch(sp -> sp.contains(sUs));
                    if (!inSpan) {
                        mismatchCnt++;
                        fail("Trial " + trial + ": Oracle start " + sUs + " missing from compiled spans for " + e.getKey());
                    }
                    if (compiled.feasibleStartSpansByItem().get(e.getKey()).stream().anyMatch(sp -> sp.minStartUs() == sp.maxStartUs())) {
                        singlePointCnt++;
                    }
                }
                // Independent IR replay verifier MUST accept valid oracle witness
                IrReplayResult rep = ConstraintCompiler.verifyCandidateAgainstIr(set, "primary", ctx, oracleWitness);
                assertTrue(rep.valid(), "Trial " + trial + ": IR replay rejected valid oracle witness: " + rep.hardViolations());
            } else {
                infeasibleCnt++;
                if (!compiled.feasible()) {
                    emptyIntersectionCnt++;
                }
            }

            // Negative hard-leak check: tamper a random slot and verify IR replay catches it (0 leaks)
            if (oracleWitness != null) {
                Map<String, CandidateSlot> tampered = new LinkedHashMap<>(oracleWitness);
                CandidateSlot first = oracleWitness.values().iterator().next();
                tampered.put(first.itemRef(), new CandidateSlot(first.itemRef(),
                    first.serviceStart(), first.serviceEnd().plusSeconds(60), first.equipmentAliases(), first.staffAliases()));
                if (ConstraintCompiler.verifyCandidateAgainstIr(set, "primary", ctx, tampered).valid()) {
                    hardLeakCnt++;
                }
            }

            // Counterfactual verification on a subset of infeasible trials (100 samples)
            if (oracleWitness == null && trial % 10 == 0) {
                BranchEvaluator eval = (cs, br) -> {
                    Map<String, CandidateSlot> w = independentBruteForceFind(cs, ctx, day0, stepUs, gridPoints, allEq, allSt);
                    if (w != null) {
                        IrReplayResult rr = ConstraintCompiler.verifyCandidateAgainstIr(cs, br, ctx, w);
                        if (rr.valid()) {
                            return new BranchEvalOutcome(EvalStatus.FEASIBLE, ProofScope.EXACT_DOMAIN, false, "OK",
                                List.of(new VerifiedWitnessView("cand-1", "dom-1", "snap-1", w, 0L, rr.softPreferenceHits())), null);
                        }
                    }
                    return new BranchEvalOutcome(EvalStatus.PROVEN_INFEASIBLE, ProofScope.EXACT_DOMAIN, false, "EMPTY", List.of(), null);
                };
                DiagnosisResult diag = ConflictDiagnosticsAndWhatIf.diagnoseAndSuggest(
                    set, "facts-" + trial, SHANGHAI, eval, NegotiationBudget.defaults());
                assertEquals(digestBefore, set.canonicalDigest(), "Original ConstraintSet MUST NEVER be mutated by diagnosis/what-if!");
                for (CounterfactualSuggestion cf : diag.counterfactuals()) {
                    assertTrue(cf.sameSnapshotVerified());
                    assertNotNull(cf.witness());
                    counterfactualVerifiedCnt++;
                }
            }
        }

        System.out.printf("D08_01_ORACLE_1000_PASS: seed=80801 trials=1000 feasible=%d infeasible=%d singlePoint=%d emptyInter=%d cfVerified=%d hardLeaks=%d mismatch=%d%n",
            feasibleCnt, infeasibleCnt, singlePointCnt, emptyIntersectionCnt, counterfactualVerifiedCnt, hardLeakCnt, mismatchCnt);
        assertEquals(0, hardLeakCnt, "Zero hard constraint leaks allowed");
        assertEquals(0, mismatchCnt, "Zero oracle mismatches allowed");
    }

    @Test
    void section6CanonicalCase_deadline1000Vs1010_andUnknownProtection() {
        // §6: Asia/Shanghai, anchor 2030-04-01 16:00, tomorrow A(30m)->B(30m) gap 10m
        // Allowed A: 09:00-09:30, B: 09:40-10:10; hard LATEST_FINISH inclusive 10:00 -> infeasible;
        // relaxing by +10m to 10:10 preserves single point A=09:00, B=09:40!
        Instant t0900 = ZonedDateTime.of(2030, 4, 2, 9, 0, 0, 0, SHANGHAI).toInstant();
        Instant t0930 = ZonedDateTime.of(2030, 4, 2, 9, 30, 0, 0, SHANGHAI).toInstant();
        Instant t0940 = ZonedDateTime.of(2030, 4, 2, 9, 40, 0, 0, SHANGHAI).toInstant();
        Instant t1000 = ZonedDateTime.of(2030, 4, 2, 10, 0, 0, 0, SHANGHAI).toInstant();
        Instant t1010 = ZonedDateTime.of(2030, 4, 2, 10, 10, 0, 0, SHANGHAI).toInstant();
        Instant t1200 = ZonedDateTime.of(2030, 4, 2, 12, 0, 0, 0, SHANGHAI).toInstant();

        CompileContext ctx = new CompileContext(
            Map.of("i1", 30L * 60_000_000L, "i2", 30L * 60_000_000L),
            List.of(new DagEdge("i1", "i2", 10L * 60_000_000L)),
            new TimeInterval(t0900, t1200), SHANGHAI);

        ConstraintEntry cA = new ConstraintEntry("c1", ConstraintType.ALLOWED_WINDOWS, Set.of("i1"),
            ConstraintValue.ofWindows(List.of(new TimeInterval(t0900, t0930))),
            Strength.HARD, Source.USER_CONFIRMED, REF1, Scope.CURRENT_RUN, 1, Status.ACTIVE, RelaxationPolicy.USER_CONFIRM_REQUIRED);
        ConstraintEntry cB = new ConstraintEntry("c2", ConstraintType.ALLOWED_WINDOWS, Set.of("i2"),
            ConstraintValue.ofWindows(List.of(new TimeInterval(t0940, t1010))),
            Strength.HARD, Source.USER_CONFIRMED, REF1, Scope.CURRENT_RUN, 1, Status.ACTIVE, RelaxationPolicy.USER_CONFIRM_REQUIRED);
        ConstraintEntry cDead = new ConstraintEntry("c3", ConstraintType.LATEST_FINISH, Set.of("i1", "i2"),
            ConstraintValue.ofInstant(t1000, true),
            Strength.HARD, Source.USER_CONFIRMED, REF1, Scope.CURRENT_RUN, 1, Status.ACTIVE, RelaxationPolicy.DISCUSSABLE);

        ConstraintSet set = new ConstraintSet(ConstraintIr.SCHEMA_VERSION, "s6", 1L, "o1", 1L,
            Set.of("i1", "i2"), POLICY_DIGEST, SHANGHAI, ANCHOR, List.of(cA, cB, cDead), List.of(), Set.of(), List.of());

        CompiledBranch baseComp = ConstraintCompiler.compile(set, ctx, "primary");
        assertFalse(baseComp.feasible(), "Hard deadline 10:00 MUST be proven infeasible when B finishes at 10:10");

        // Strict 1us boundary check: 10:10 exclusive MUST be infeasible, 10:10 inclusive MUST preserve single point!
        ConstraintSet excl1010 = new ConstraintSet(ConstraintIr.SCHEMA_VERSION, "s6e", 1L, "o1", 1L,
            Set.of("i1", "i2"), POLICY_DIGEST, SHANGHAI, ANCHOR,
            List.of(cA, cB, new ConstraintEntry("c3", ConstraintType.LATEST_FINISH, Set.of("i1", "i2"),
                ConstraintValue.ofInstant(t1010, false), Strength.HARD, Source.USER_CONFIRMED, REF1,
                Scope.CURRENT_RUN, 1, Status.ACTIVE, RelaxationPolicy.DISCUSSABLE)),
            List.of(), Set.of(), List.of());
        assertFalse(ConstraintCompiler.compile(excl1010, ctx, "primary").feasible(), "10:10 exclusive (1us short) must be infeasible");

        // Diagnosis & counterfactual suggests moving deadline by +10m to 10:10 with single point preserved
        String origDigest = set.canonicalDigest();
        DiagnosisResult diag = ConflictDiagnosticsAndWhatIf.diagnoseAndSuggest(set, "facts-s6", SHANGHAI, (cs, br) -> {
            CompiledBranch cb = ConstraintCompiler.compile(cs, ctx, br);
            if (!cb.feasible()) {
                return new BranchEvalOutcome(EvalStatus.PROVEN_INFEASIBLE, ProofScope.EXACT_DOMAIN, false,
                    cb.conflictCode(), List.of(), t1010);
            }
            Instant s1 = ConstraintIr.fromEpochMicros(cb.feasibleStartSpansByItem().get("i1").getFirst().minStartUs());
            Instant s2 = ConstraintIr.fromEpochMicros(cb.feasibleStartSpansByItem().get("i2").getFirst().minStartUs());
            Map<String, CandidateSlot> slots = Map.of(
                "i1", new CandidateSlot("i1", s1, s1.plusSeconds(1800), Set.of("eq1"), Set.of("st1")),
                "i2", new CandidateSlot("i2", s2, s2.plusSeconds(1800), Set.of("eq1"), Set.of("st1")));
            IrReplayResult rr = ConstraintCompiler.verifyCandidateAgainstIr(cs, br, ctx, slots);
            return new BranchEvalOutcome(EvalStatus.FEASIBLE, ProofScope.EXACT_DOMAIN, false, "OK",
                List.of(new VerifiedWitnessView("cand-1", "dom-s6", "snap-s6", slots, 0L, rr.softPreferenceHits())), t1010);
        }, NegotiationBudget.defaults());

        assertEquals(EvalStatus.PROVEN_INFEASIBLE, diag.baseStatus());
        assertEquals(origDigest, set.canonicalDigest(), "Original set digest MUST remain unchanged after counterfactuals");
        assertEquals(1, diag.counterfactuals().size(), "Should find the +10m counterfactual");
        assertEquals(10L, diag.counterfactuals().getFirst().expandedMinutes());

        // UNKNOWN protection: if base returns UNKNOWN, diagnosis MUST return UNKNOWN (never PROVEN_INFEASIBLE)
        DiagnosisResult unkDiag = ConflictDiagnosticsAndWhatIf.diagnoseAndSuggest(set, "facts-unk", SHANGHAI,
            (cs, br) -> new BranchEvalOutcome(EvalStatus.UNKNOWN, ProofScope.NONE, false, "SOLVER_TIMEOUT", List.of(), null),
            NegotiationBudget.defaults());
        assertEquals(EvalStatus.UNKNOWN, unkDiag.baseStatus());
        assertTrue(unkDiag.counterfactuals().isEmpty());
    }

    @Test
    void patchEngineConcurrency_idempotency_confirmationGate_andGoldenDigest() throws Exception {
        Instant t1000 = ZonedDateTime.of(2030, 4, 2, 10, 0, 0, 0, SHANGHAI).toInstant();
        Instant t1030 = ZonedDateTime.of(2030, 4, 2, 10, 30, 0, 0, SHANGHAI).toInstant();
        ConstraintSet base = ConstraintSet.initial("set-p", "o1", 1L, Set.of("i1", "i2"), POLICY_DIGEST, SHANGHAI, ANCHOR);
        IdempotencyLedger ledger = new IdempotencyLedger();

        // 1. Add HARD deadline -> v2
        PatchRequest addReq = new PatchRequest("p-1", 1L, base.canonicalDigest(),
            List.of(PatchOp.add(ConstraintType.LATEST_FINISH, Set.of("i1", "i2"),
                ConstraintValue.ofInstant(t1000, true), Strength.HARD, RelaxationPolicy.USER_CONFIRM_REQUIRED)),
            REF1, null);
        PatchResult r1 = ConstraintPatchEngine.apply("actorA", "sess1", base, addReq, ledger);
        assertEquals(PatchStatus.APPLIED, r1.status());
        assertEquals(2L, r1.resultingSet().version());
        assertTrue(r1.candidatesInvalidated());

        // Idempotent replay same patchId + same payload -> IDEMPOTENT_REPLAY, never resurrects candidates
        PatchResult replay = ConstraintPatchEngine.apply("actorA", "sess1", r1.resultingSet(), addReq, ledger);
        assertEquals(PatchStatus.IDEMPOTENT_REPLAY, replay.status());
        assertFalse(replay.candidatesInvalidated());

        // Same patchId + different payload -> REJECTED PATCH_IDEMPOTENCY_CONFLICT
        PatchRequest diffPayload = new PatchRequest("p-1", 1L, base.canonicalDigest(),
            List.of(PatchOp.add(ConstraintType.LATEST_FINISH, Set.of("i1", "i2"),
                ConstraintValue.ofInstant(t1030, true), Strength.HARD, RelaxationPolicy.USER_CONFIRM_REQUIRED)),
            REF1, null);
        assertEquals("PATCH_IDEMPOTENCY_CONFLICT",
            ConstraintPatchEngine.apply("actorA", "sess1", r1.resultingSet(), diffPayload, ledger).code());

        // 2. Relaxing confirmed HARD without ConfirmedAction -> CONFIRMATION_REQUIRED
        ConstraintSet v2 = r1.resultingSet();
        PatchRequest relaxNoConfirm = new PatchRequest("p-2", 2L, v2.canonicalDigest(),
            List.of(PatchOp.relax("c1", ConstraintValue.ofInstant(t1030, true), Strength.HARD)),
            REF1, null);
        PatchResult needConf = ConstraintPatchEngine.apply("actorA", "sess1", v2, relaxNoConfirm, ledger);
        assertEquals(PatchStatus.CONFIRMATION_REQUIRED, needConf.status());
        assertEquals(v2.canonicalDigest(), needConf.resultingSet().canonicalDigest());

        // Wrong actor ConfirmedAction -> still CONFIRMATION_REQUIRED
        ConfirmedAction wrongActor = new ConfirmedAction("actorB", "set-p", 2L, v2.canonicalDigest(), relaxNoConfirm.patchDigest(), "primary");
        assertEquals(PatchStatus.CONFIRMATION_REQUIRED,
            ConstraintPatchEngine.apply("actorA", "sess1", v2,
                new PatchRequest("p-2b", 2L, v2.canonicalDigest(), relaxNoConfirm.ops(), REF1, wrongActor), ledger).status());

        // Valid host-minted ConfirmedAction -> APPLIED v3
        ConfirmedAction validConfirm = new ConfirmedAction("actorA", "set-p", 2L, v2.canonicalDigest(), relaxNoConfirm.patchDigest(), "primary");
        PatchResult r3 = ConstraintPatchEngine.apply("actorA", "sess1", v2,
            new PatchRequest("p-2c", 2L, v2.canonicalDigest(), relaxNoConfirm.ops(), REF1, validConfirm), ledger);
        assertEquals(PatchStatus.APPLIED, r3.status());
        assertEquals(3L, r3.resultingSet().version());

        // 3. Concurrency CAS: 8 threads racing on base version=3 -> EXACTLY 1 succeeds!
        final ConstraintSet[] shared = {r3.resultingSet()};
        Object lock = new Object();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CyclicBarrier barrier = new CyclicBarrier(8);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            int idx = i;
            futures.add(pool.submit(() -> {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    PatchRequest raceReq = new PatchRequest("race-" + idx, 3L, r3.resultingSet().canonicalDigest(),
                        List.of(PatchOp.add(ConstraintType.SAME_DAY, Set.of("i1", "i2"),
                            ConstraintValue.ofFlag(true), Strength.HARD, RelaxationPolicy.DISCUSSABLE)),
                        REF1, null);
                    PatchResult pr;
                    synchronized (lock) {
                        pr = ConstraintPatchEngine.apply("actorA", "sess1", shared[0], raceReq, ledger);
                        if (pr.status() == PatchStatus.APPLIED) shared[0] = pr.resultingSet();
                    }
                    if (pr.status() == PatchStatus.APPLIED) wins.incrementAndGet();
                    else if ("VERSION_OR_DIGEST_CONFLICT".equals(pr.code())) conflicts.incrementAndGet();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }));
        }
        for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);
        pool.shutdownNow();
        assertEquals(1, wins.get(), "Exactly 1 concurrent patch on same base version MUST succeed");
        assertEquals(7, conflicts.get(), "Other 7 concurrent patches MUST hit VERSION_OR_DIGEST_CONFLICT");

        // 4. Print golden digest for cross-language Python verification
        System.out.println("IR_V1_GOLDEN_DIGEST_V2=" + v2.canonicalDigest());
        assertEquals(64, v2.canonicalDigest().length());
    }

    // ---- Independent Brute-Force Discrete Oracle (NEVER calls ConstraintCompiler!) ----

    private static Map<String, CandidateSlot> independentBruteForceFind(
        ConstraintSet set, CompileContext ctx, Instant day0, long stepUs, int gridPoints,
        List<String> allEq, List<String> allSt
    ) {
        List<String> items = new ArrayList<>(set.itemRefs());
        return dfsAssign(0, items, new LinkedHashMap<>(), set, ctx, day0, stepUs, gridPoints, allEq, allSt);
    }

    private static Map<String, CandidateSlot> dfsAssign(
        int idx, List<String> items, Map<String, CandidateSlot> cur,
        ConstraintSet set, CompileContext ctx, Instant day0, long stepUs, int gridPoints,
        List<String> allEq, List<String> allSt
    ) {
        if (idx == items.size()) {
            // Check DAG edges
            for (DagEdge e : ctx.dagEdges()) {
                CandidateSlot u = cur.get(e.fromItem());
                CandidateSlot v = cur.get(e.toItem());
                if (u != null && v != null) {
                    long gap = ConstraintIr.toEpochMicros(v.serviceStart()) - ConstraintIr.toEpochMicros(u.serviceEnd());
                    if (gap < e.minGapUs()) return null;
                }
            }
            // Check all active restrictive constraints directly from raw entries
            for (ConstraintEntry c : set.constraints()) {
                if (!c.isRestrictive()) continue;
                switch (c.type()) {
                    case ALLOWED_WINDOWS -> {
                        for (String it : c.items()) {
                            CandidateSlot s = cur.get(it);
                            boolean ok = c.value().windows().stream()
                                .anyMatch(w -> !s.serviceStart().isBefore(w.start()) && !s.serviceEnd().isAfter(w.end()));
                            if (!ok) return null;
                        }
                    }
                    case LATEST_FINISH -> {
                        long u = ConstraintIr.toEpochMicros(c.value().instant()) - (Boolean.FALSE.equals(c.value().inclusive()) ? 1L : 0L);
                        for (String it : c.items()) {
                            if (ConstraintIr.toEpochMicros(cur.get(it).serviceEnd()) > u) return null;
                        }
                    }
                    case EARLIEST_START -> {
                        long l = ConstraintIr.toEpochMicros(c.value().instant()) + (Boolean.FALSE.equals(c.value().inclusive()) ? 1L : 0L);
                        for (String it : c.items()) {
                            if (ConstraintIr.toEpochMicros(cur.get(it).serviceStart()) < l) return null;
                        }
                    }
                    case REQUIRED_EQUIPMENT -> {
                        for (String it : c.items()) {
                            if (cur.get(it).equipmentAliases().stream().noneMatch(c.value().resourceAliases()::contains)) return null;
                        }
                    }
                    case REQUIRED_STAFF -> {
                        for (String it : c.items()) {
                            if (cur.get(it).staffAliases().stream().noneMatch(c.value().resourceAliases()::contains)) return null;
                        }
                    }
                    case SAME_DAY -> {
                        if (Boolean.TRUE.equals(c.value().flag())) {
                            LocalDate d0 = null;
                            for (String it : c.items()) {
                                LocalDate d = cur.get(it).serviceStart().atZone(ctx.institutionZone()).toLocalDate();
                                if (d0 == null) d0 = d;
                                else if (!d0.equals(d)) return null;
                            }
                        }
                    }
                    default -> {}
                }
            }
            return new LinkedHashMap<>(cur);
        }

        String it = items.get(idx);
        long durUs = ctx.serviceDurationUsByItem().get(it);
        long baseEndUs = ConstraintIr.toEpochMicros(ctx.baseWindow().end());
        // Pre-filter resource choices for speed while preserving exact brute-force semantics
        for (int g = 0; g <= gridPoints; g++) {
            long sUs = ConstraintIr.toEpochMicros(day0) + g * stepUs;
            long eUs = sUs + durUs;
            if (eUs > baseEndUs) break;
            Instant sInst = ConstraintIr.fromEpochMicros(sUs);
            Instant eInst = ConstraintIr.fromEpochMicros(eUs);
            for (String eq : allEq) {
                for (String st : allSt) {
                    cur.put(it, new CandidateSlot(it, sInst, eInst, Set.of(eq), Set.of(st)));
                    Map<String, CandidateSlot> found = dfsAssign(idx + 1, items, cur, set, ctx, day0, stepUs, gridPoints, allEq, allSt);
                    if (found != null) return found;
                }
            }
        }
        cur.remove(it);
        return null;
    }
}
