package com.medslot.solver;

import com.google.ortools.Loader;
import com.google.ortools.sat.*;
import com.medslot.domain.incident.RecoveryModel;
import com.medslot.domain.incident.RecoveryModel.*;
import java.time.LocalDate;
import java.util.*;

/**
 * Multi-appointment minimum-perturbation CP-SAT recovery solver (D-M07-02 §8, ADR-004 #recovery-solve).
 *
 * <p>Features:
 * <ul>
 *   <li>Joint multi-patient, multi-appointment optimization with explicit unresolved original-state sentinels.</li>
 *   <li>Half-open sweep-line maximal cliques per concrete unitId &amp; patientId (delete-before-add at equal endpoints,
 *       bounded by maxCliqueMembers; original sentinel-to-sentinel overlaps preserved without false infeasibility).</li>
 *   <li>Joint inventory &amp; daily-quota bucket conservation: {@code sum(demand_ikq * x_ik) <= B_q + O_q}.</li>
 *   <li>Strict 7-layer lexicographic minimization (only locks a layer when proven OPTIMAL; presolve=false).</li>
 *   <li>Top-K (up to 3) exclusion cuts, canonical change-signature deduplication, and mandatory independent
 *       {@link RecoveryModel#verify} on every returned solution.</li>
 * </ul>
 */
public final class CpSatRecoverySolver {
    public static final int DEFAULT_SEED = 20261217;

    private CpSatRecoverySolver() {}

    public static RecoverySolveResult solve(RecoveryProblem problem, int topK, long timeoutMillis) {
        long t0 = System.nanoTime();
        if (problem == null || problem.tasks().isEmpty()) {
            return new RecoverySolveResult(problem == null ? "" : problem.domainId(),
                RecoveryStatus.DOMAIN_INFEASIBLE, true, 0, System.nanoTime() - t0, "EMPTY_RECOVERY_PROBLEM", List.of(), 0, 0);
        }
        int kLim = Math.max(1, Math.min(3, topK));
        int maxCand = problem.maxTotalCandidates() > 0 ? problem.maxTotalCandidates() : RecoveryModel.DEFAULT_MAX_TOTAL_CANDIDATES;
        int maxCliqMem = problem.maxCliqueMembers() > 0 ? problem.maxCliqueMembers() : RecoveryModel.DEFAULT_MAX_CLIQUE_MEMBERS;

        int totalCandidates = 0;
        for (var t : problem.tasks()) {
            if (t.options().isEmpty()) {
                return new RecoverySolveResult(problem.domainId(), RecoveryStatus.DOMAIN_INFEASIBLE, true,
                    0, System.nanoTime() - t0, "EMPTY_TASK_DOMAIN:" + t.taskId(), List.of(), 0, 0);
            }
            totalCandidates += t.options().size();
        }
        if (totalCandidates > maxCand) {
            return new RecoverySolveResult(problem.domainId(), RecoveryStatus.TRUNCATED, false,
                0, System.nanoTime() - t0, "CANDIDATE_BUDGET_EXCEEDED:" + totalCandidates + ">" + maxCand, List.of(), 0, 0);
        }

        Loader.loadNativeLibraries();

        long deadlineNanos = t0 + Math.max(500L, timeoutMillis) * 1_000_000L;
        var solutions = new ArrayList<RecoverySolution>(kLim);
        var seenSigs = new HashSet<String>();
        var excludedAssignments = new ArrayList<int[]>();
        boolean allOptimal = true;
        int minLayersOpt = 7;
        int lastCliqueCount = 0;
        int lastCliqueMembers = 0;

        for (int rank = 0; rank < kLim; rank++) {
            if (System.nanoTime() >= deadlineNanos - 50_000_000L) {
                allOptimal = false;
                break;
            }
            BuiltRecoveryModel built = buildModel(problem, excludedAssignments, maxCliqMem);
            if (built.errorReason != null) {
                RecoveryStatus st = built.errorReason.startsWith("CLIQUE_BUDGET") ? RecoveryStatus.TRUNCATED : RecoveryStatus.UNKNOWN;
                return new RecoverySolveResult(problem.domainId(), st, false, 0, System.nanoTime() - t0,
                    built.errorReason, List.copyOf(solutions), built.cliqueCount, built.totalCliqueMembers);
            }
            lastCliqueCount = built.cliqueCount;
            lastCliqueMembers = built.totalCliqueMembers;

            IntVar[] layers = {
                built.objUnresAppts, built.objUnresTasks, built.objChangedPatients,
                built.objTotalShiftUs, built.objChangedSlots, built.objSameDayWaitUs, built.objSoftPenalty
            };

            CpSolver lastFeasible = null;
            boolean infeasible = false;
            int layersOptThisRank = 0;

            for (int layer = 0; layer < layers.length; layer++) {
                long remNs = deadlineNanos - System.nanoTime();
                if (remNs <= 30_000_000L) {
                    allOptimal = false;
                    break;
                }
                double secLimit = Math.max(0.05, remNs / 1e9);
                built.model.minimize(layers[layer]);
                CpSolver solver = new CpSolver();
                solver.getParameters().setNumSearchWorkers(1);
                solver.getParameters().setRandomSeed(DEFAULT_SEED);
                solver.getParameters().setMaxTimeInSeconds(secLimit);
                solver.getParameters().setCpModelPresolve(false); // ADR-004 / oracle-54 guard

                CpSolverStatus st = solver.solve(built.model);
                if (st == CpSolverStatus.INFEASIBLE) {
                    infeasible = true;
                    break;
                }
                if (st == CpSolverStatus.OPTIMAL) {
                    long optVal = solver.value(layers[layer]);
                    built.model.addEquality(layers[layer], optVal);
                    lastFeasible = solver;
                    layersOptThisRank = layer + 1;
                } else if (st == CpSolverStatus.FEASIBLE) {
                    lastFeasible = solver;
                    allOptimal = false;
                    break;
                } else {
                    allOptimal = false;
                    break;
                }
            }

            if (infeasible) {
                break;
            }
            if (lastFeasible == null) {
                allOptimal = false;
                break;
            }
            minLayersOpt = Math.min(minLayersOpt, layersOptThisRank);

            // Extract witness
            var chosenMap = new LinkedHashMap<String, String>(problem.tasks().size());
            int[] chosenIdx = new int[problem.tasks().size()];
            for (int i = 0; i < problem.tasks().size(); i++) {
                RecoveryTask t = problem.tasks().get(i);
                int sel = -1;
                for (int k = 0; k < t.options().size(); k++) {
                    if (lastFeasible.booleanValue(built.x[i][k])) {
                        sel = k;
                        break;
                    }
                }
                if (sel < 0) {
                    return new RecoverySolveResult(problem.domainId(), RecoveryStatus.SOLVER_FAULT, false,
                        0, System.nanoTime() - t0, "MISSING_SELECTED_OPTION:" + t.taskId(), List.copyOf(solutions),
                        lastCliqueCount, lastCliqueMembers);
                }
                chosenIdx[i] = sel;
                chosenMap.put(t.taskId(), t.options().get(sel).choiceId());
            }
            var unresSet = new TreeSet<String>();
            for (int a = 0; a < problem.appointments().size(); a++) {
                if (lastFeasible.booleanValue(built.u[a])) {
                    unresSet.add(problem.appointments().get(a).appointmentId());
                }
            }
            var reportedObj = new RecoveryObjective(
                (int) lastFeasible.value(built.objUnresAppts),
                (int) lastFeasible.value(built.objUnresTasks),
                (int) lastFeasible.value(built.objChangedPatients),
                lastFeasible.value(built.objTotalShiftUs),
                (int) lastFeasible.value(built.objChangedSlots),
                lastFeasible.value(built.objSameDayWaitUs),
                lastFeasible.value(built.objSoftPenalty));
            String sig = RecoveryModel.computeChangeSignature(chosenMap, unresSet);
            var candidateSol = new RecoverySolution(Map.copyOf(chosenMap), Set.copyOf(unresSet), reportedObj, sig);

            // Mandatory independent RecoveryVerifier check!
            VerificationResult vr = RecoveryModel.verify(problem, candidateSol);
            if (!vr.valid()) {
                return new RecoverySolveResult(problem.domainId(), RecoveryStatus.SOLVER_FAULT, false,
                    0, System.nanoTime() - t0, "VERIFIER_REJECTED:" + vr.reason(), List.copyOf(solutions),
                    lastCliqueCount, lastCliqueMembers);
            }
            excludedAssignments.add(chosenIdx);
            if (seenSigs.add(sig)) {
                solutions.add(candidateSol);
            }
        }

        long elapsed = System.nanoTime() - t0;
        if (solutions.isEmpty()) {
            RecoveryStatus st = allOptimal ? RecoveryStatus.DOMAIN_INFEASIBLE : RecoveryStatus.UNKNOWN;
            return new RecoverySolveResult(problem.domainId(), st, allOptimal, 0, elapsed,
                allOptimal ? "DOMAIN_INFEASIBLE" : "TIMEOUT_OR_UNKNOWN", List.of(), lastCliqueCount, lastCliqueMembers);
        }
        RecoveryStatus finalSt = allOptimal ? RecoveryStatus.OPTIMAL : RecoveryStatus.FEASIBLE;
        return new RecoverySolveResult(problem.domainId(), finalSt, allOptimal, minLayersOpt, elapsed,
            allOptimal ? "OPTIMAL" : "FEASIBLE_BUDGET_BOUNDED", List.copyOf(solutions), lastCliqueCount, lastCliqueMembers);
    }

    private static final class BuiltRecoveryModel {
        CpModel model;
        Literal[][] x;
        Literal[] u;
        IntVar objUnresAppts, objUnresTasks, objChangedPatients, objTotalShiftUs, objChangedSlots, objSameDayWaitUs, objSoftPenalty;
        int cliqueCount, totalCliqueMembers;
        String errorReason;
    }

    private static BuiltRecoveryModel buildModel(RecoveryProblem problem, List<int[]> excludedAssignments, int maxCliqueMembers) {
        var bm = new BuiltRecoveryModel();
        CpModel model = new CpModel();
        bm.model = model;

        int numAppts = problem.appointments().size();
        int numTasks = problem.tasks().size();
        var apptIdxById = new HashMap<String, Integer>(numAppts * 2);
        var taskIdxById = new HashMap<String, Integer>(numTasks * 2);

        bm.u = new Literal[numAppts];
        for (int a = 0; a < numAppts; a++) {
            var appt = problem.appointments().get(a);
            apptIdxById.put(appt.appointmentId(), a);
            bm.u[a] = model.newBoolVar("u_" + a);
            if (appt.forceUnresolved()) {
                model.addEquality(bm.u[a], 1);
            } else if (!appt.allowUnresolved()) {
                model.addEquality(bm.u[a], 0);
            }
        }

        bm.x = new Literal[numTasks][];
        var patChangedLits = new LinkedHashMap<String, List<Literal>>();
        var bucketTerms = new HashMap<String, List<Map.Entry<Literal, Long>>>();
        var unitSpans = new HashMap<String, List<SpanLit>>();
        var patSpans = new HashMap<String, List<SpanLit>>();

        // Normalize time coordinates relative to minStartUs to avoid int64 overflow
        long minTimeUs = Long.MAX_VALUE, maxTimeUs = Long.MIN_VALUE;
        for (var t : problem.tasks()) {
            for (var o : t.options()) {
                minTimeUs = Math.min(minTimeUs, o.startUs());
                maxTimeUs = Math.max(maxTimeUs, o.endUs());
            }
        }
        long horizonSpanUs = Math.max(1L, maxTimeUs - minTimeUs);

        IntVar[] taskStartRel = new IntVar[numTasks];
        IntVar[] taskEndRel = new IntVar[numTasks];
        long sumMaxShift = 0L;
        int sumMaxSlots = 0;
        long sumMaxSoft = 0L;

        for (int i = 0; i < numTasks; i++) {
            var t = problem.tasks().get(i);
            taskIdxById.put(t.taskId(), i);
            int aIdx = apptIdxById.get(t.appointmentId());
            int m = t.options().size();
            bm.x[i] = new Literal[m];

            long tMinS = Long.MAX_VALUE, tMaxS = Long.MIN_VALUE;
            long tMinE = Long.MAX_VALUE, tMaxE = Long.MIN_VALUE;
            long tMaxShift = 0L;
            int tMaxSlots = 0;
            int tMaxSoft = 0;
            boolean hasSentinel = false;

            for (int k = 0; k < m; k++) {
                var o = t.options().get(k);
                Literal lit = model.newBoolVar("x_" + i + "_" + k);
                bm.x[i][k] = lit;
                if (t.frozen()) {
                    if (!o.originalSentinel() || o.changedFromOriginal()) {
                        model.addEquality(lit, 0);
                    }
                } else {
                    if (o.originalSentinel()) {
                        hasSentinel = true;
                        // x[i][sentinel] == u[a]
                        model.addEquality(lit, bm.u[aIdx]);
                    }
                }
                tMinS = Math.min(tMinS, o.startUs() - minTimeUs);
                tMaxS = Math.max(tMaxS, o.startUs() - minTimeUs);
                tMinE = Math.min(tMinE, o.endUs() - minTimeUs);
                tMaxE = Math.max(tMaxE, o.endUs() - minTimeUs);
                if (!o.originalSentinel() && o.changedFromOriginal()) {
                    tMaxShift = Math.max(tMaxShift, o.absTimeShiftUs());
                    tMaxSlots = Math.max(tMaxSlots, o.changedResourceSlots());
                    patChangedLits.computeIfAbsent(t.patientId(), key -> new ArrayList<>()).add(lit);
                }
                tMaxSoft = Math.max(tMaxSoft, o.softPenalty());

                patSpans.computeIfAbsent(t.patientId(), key -> new ArrayList<>())
                    .add(new SpanLit(o.patientSpan().startUs(), o.patientSpan().endUs(), lit, o.originalSentinel()));
                for (var ue : o.unitSpans().entrySet()) {
                    unitSpans.computeIfAbsent(ue.getKey(), key -> new ArrayList<>())
                        .add(new SpanLit(ue.getValue().startUs(), ue.getValue().endUs(), lit, o.originalSentinel()));
                }
                for (var qe : o.quantityDemands().entrySet()) {
                    bucketTerms.computeIfAbsent(qe.getKey(), key -> new ArrayList<>())
                        .add(Map.entry(lit, qe.getValue()));
                }
            }
            if (!t.frozen() && !hasSentinel) {
                // No sentinel available -> appointment cannot be marked unresolved
                model.addEquality(bm.u[aIdx], 0);
            }
            // Exactly one option per task
            model.addExactlyOne(bm.x[i]);

            taskStartRel[i] = model.newIntVar(tMinS, tMaxS, "s_" + i);
            taskEndRel[i] = model.newIntVar(tMinE, tMaxE, "e_" + i);
            LinearExprBuilder sb = LinearExpr.newBuilder();
            LinearExprBuilder eb = LinearExpr.newBuilder();
            for (int k = 0; k < m; k++) {
                var o = t.options().get(k);
                sb.addTerm(bm.x[i][k], o.startUs() - minTimeUs);
                eb.addTerm(bm.x[i][k], o.endUs() - minTimeUs);
            }
            model.addEquality(taskStartRel[i], sb);
            model.addEquality(taskEndRel[i], eb);

            if (sumMaxShift > Long.MAX_VALUE / 4 - tMaxShift) {
                bm.errorReason = "INT64_SHIFT_OVERFLOW";
                return bm;
            }
            sumMaxShift += tMaxShift;
            sumMaxSlots += tMaxSlots;
            sumMaxSoft += tMaxSoft;
        }

        // Sweep-line maximal cliques for concrete units and patients (delete-before-add at equal endpoints)
        int[] stats = {0, 0}; // [cliqueCount, totalCliqueMembers]
        if (!addSweepLineCliques(model, unitSpans, maxCliqueMembers, stats)
            || !addSweepLineCliques(model, patSpans, maxCliqueMembers, stats)) {
            bm.cliqueCount = stats[0];
            bm.totalCliqueMembers = stats[1];
            bm.errorReason = "CLIQUE_BUDGET_EXCEEDED:" + stats[1] + ">" + maxCliqueMembers;
            return bm;
        }
        bm.cliqueCount = stats[0];
        bm.totalCliqueMembers = stats[1];

        // DAG precedence constraints (enforced whenever v's appointment is NOT unresolved)
        for (var e : problem.edges()) {
            Integer ui = taskIdxById.get(e.fromTaskId());
            Integer vi = taskIdxById.get(e.toTaskId());
            if (ui == null || vi == null) continue;
            int vApptIdx = apptIdxById.get(problem.tasks().get(vi).appointmentId());
            LinearExpr lhs = LinearExpr.newBuilder().add(taskStartRel[vi]).addTerm(taskEndRel[ui], -1).build();
            var ct = model.addGreaterOrEqual(lhs, e.minGapUs());
            if (problem.appointments().get(vApptIdx).allowUnresolved()) {
                ct.onlyEnforceIf(bm.u[vApptIdx].not());
            }
        }

        // Joint inventory & daily-quota bucket conservation: sum(demand_ikq * x_ik) <= B_q + O_q
        for (var be : bucketTerms.entrySet()) {
            long cap = problem.totalBucketCapacityByKey().getOrDefault(be.getKey(), 0L);
            LinearExprBuilder qb = LinearExpr.newBuilder();
            for (var term : be.getValue()) {
                qb.addTerm(term.getKey(), term.getValue());
            }
            model.addLessOrEqual(qb, cap);
        }

        // Top-K exclusion cuts
        for (int[] ex : excludedAssignments) {
            LinearExprBuilder cut = LinearExpr.newBuilder();
            for (int i = 0; i < numTasks; i++) {
                cut.add(bm.x[i][ex[i]]);
            }
            model.addLessOrEqual(cut, numTasks - 1);
        }

        // --- 7-Layer Objective Variables ---
        // L1: sum(u_a) for damaged appointments
        int maxDamagedAppts = 0, maxDamagedTasks = 0;
        LinearExprBuilder l1 = LinearExpr.newBuilder();
        LinearExprBuilder l2 = LinearExpr.newBuilder();
        for (int a = 0; a < numAppts; a++) {
            var appt = problem.appointments().get(a);
            if (appt.damaged()) {
                maxDamagedAppts++;
                maxDamagedTasks += appt.targetTaskCountInR();
                l1.add(bm.u[a]);
                l2.addTerm(bm.u[a], appt.targetTaskCountInR());
            }
        }
        bm.objUnresAppts = model.newIntVar(0, maxDamagedAppts, "obj_L1_unres_appts");
        model.addEquality(bm.objUnresAppts, l1);

        // L2: sum(|R ∩ a| * u_a)
        bm.objUnresTasks = model.newIntVar(0, maxDamagedTasks, "obj_L2_unres_tasks");
        model.addEquality(bm.objUnresTasks, l2);

        // L3: sum(m_p) deduplicated per patient
        LinearExprBuilder l3 = LinearExpr.newBuilder();
        int pIdx = 0;
        for (var pe : patChangedLits.entrySet()) {
            Literal mp = model.newBoolVar("mp_" + (pIdx++));
            var lits = pe.getValue();
            LinearExprBuilder sumChg = LinearExpr.newBuilder();
            for (Literal cl : lits) {
                model.addGreaterOrEqual(mp, cl);
                sumChg.add(cl);
            }
            model.addLessOrEqual(mp, sumChg);
            l3.add(mp);
        }
        bm.objChangedPatients = model.newIntVar(0, patChangedLits.size(), "obj_L3_changed_pats");
        model.addEquality(bm.objChangedPatients, l3);

        // L4: sum(|s_i - s_i^orig|), L5: sum(changedResourceSlots), L7: sum(softPenalty)
        LinearExprBuilder l4 = LinearExpr.newBuilder();
        LinearExprBuilder l5 = LinearExpr.newBuilder();
        LinearExprBuilder l7 = LinearExpr.newBuilder();
        for (int i = 0; i < numTasks; i++) {
            var t = problem.tasks().get(i);
            for (int k = 0; k < t.options().size(); k++) {
                var o = t.options().get(k);
                if (!o.originalSentinel() && o.changedFromOriginal()) {
                    if (o.absTimeShiftUs() > 0) l4.addTerm(bm.x[i][k], o.absTimeShiftUs());
                    if (o.changedResourceSlots() > 0) l5.addTerm(bm.x[i][k], o.changedResourceSlots());
                }
                if (o.softPenalty() > 0) l7.addTerm(bm.x[i][k], o.softPenalty());
            }
        }
        bm.objTotalShiftUs = model.newIntVar(0, Math.max(0L, sumMaxShift), "obj_L4_shift_us");
        model.addEquality(bm.objTotalShiftUs, l4);

        bm.objChangedSlots = model.newIntVar(0, Math.max(0, sumMaxSlots), "obj_L5_slots");
        model.addEquality(bm.objChangedSlots, l5);

        // L6: same-day patient waiting (dayMaxEnd - dayMinStart - sum(dayDur)) per (patient, localDay)
        record PatDay(String patientId, LocalDate day) {}
        record DayOpt(Literal lit, long startRel, long endRel, long dur) {}
        var patDayOpts = new LinkedHashMap<PatDay, List<DayOpt>>();
        for (int i = 0; i < numTasks; i++) {
            var t = problem.tasks().get(i);
            for (int k = 0; k < t.options().size(); k++) {
                var o = t.options().get(k);
                patDayOpts.computeIfAbsent(new PatDay(t.patientId(), o.localServiceDay()), key -> new ArrayList<>())
                    .add(new DayOpt(bm.x[i][k], o.startUs() - minTimeUs, o.endUs() - minTimeUs, o.durationUs()));
            }
        }
        LinearExprBuilder l6 = LinearExpr.newBuilder();
        long maxTotalWait = 0L;
        int pdIdx = 0;
        for (var pde : patDayOpts.entrySet()) {
            var opts = pde.getValue();
            if (opts.size() < 2) continue;
            long dMin = Long.MAX_VALUE, dMax = Long.MIN_VALUE, sumDurMax = 0L;
            for (var o : opts) {
                dMin = Math.min(dMin, o.startRel());
                dMax = Math.max(dMax, o.endRel());
                sumDurMax += o.dur();
            }
            long spanBound = Math.max(0L, dMax - dMin);
            if (spanBound == 0L) continue;

            // Count active tasks on this (patient, day)
            Literal hasAny = model.newBoolVar("pd_any_" + pdIdx);
            LinearExprBuilder cntB = LinearExpr.newBuilder();
            LinearExprBuilder durB = LinearExpr.newBuilder();
            for (var o : opts) {
                cntB.add(o.lit());
                durB.addTerm(o.lit(), o.dur());
                model.addGreaterOrEqual(hasAny, o.lit());
            }
            model.addLessOrEqual(hasAny, cntB);

            IntVar minS = model.newIntVar(dMin, dMax, "pd_minS_" + pdIdx);
            IntVar maxE = model.newIntVar(dMin, dMax, "pd_maxE_" + pdIdx);
            LinearExprBuilder sumIsMin = LinearExpr.newBuilder();
            LinearExprBuilder sumIsMax = LinearExpr.newBuilder();
            for (int j = 0; j < opts.size(); j++) {
                var o = opts.get(j);
                Literal isMin = model.newBoolVar("pd_isMin_" + pdIdx + "_" + j);
                Literal isMax = model.newBoolVar("pd_isMax_" + pdIdx + "_" + j);
                model.addImplication(isMin, o.lit());
                model.addImplication(isMax, o.lit());
                model.addEquality(minS, o.startRel()).onlyEnforceIf(isMin);
                model.addEquality(maxE, o.endRel()).onlyEnforceIf(isMax);
                model.addLessOrEqual(minS, o.startRel()).onlyEnforceIf(o.lit());
                model.addGreaterOrEqual(maxE, o.endRel()).onlyEnforceIf(o.lit());
                sumIsMin.add(isMin);
                sumIsMax.add(isMax);
            }
            model.addEquality(sumIsMin, hasAny);
            model.addEquality(sumIsMax, hasAny);
            IntVar waitDay = model.newIntVar(0, spanBound, "pd_wait_" + pdIdx);
            LinearExpr gapExpr = LinearExpr.newBuilder().add(maxE).addTerm(minS, -1).addTerm(durB.build(), -1).build();
            model.addEquality(waitDay, gapExpr).onlyEnforceIf(hasAny);
            model.addEquality(waitDay, 0).onlyEnforceIf(hasAny.not());
            l6.add(waitDay);
            maxTotalWait += spanBound;
            pdIdx++;
        }
        bm.objSameDayWaitUs = model.newIntVar(0, Math.max(0L, maxTotalWait), "obj_L6_wait_us");
        model.addEquality(bm.objSameDayWaitUs, l6);

        bm.objSoftPenalty = model.newIntVar(0, Math.max(0L, sumMaxSoft), "obj_L7_soft");
        model.addEquality(bm.objSoftPenalty, l7);

        return bm;
    }

    private record SpanLit(long startUs, long endUs, Literal lit, boolean sentinel) {}

    private static boolean addSweepLineCliques(CpModel model, Map<String, List<SpanLit>> bySubject,
                                               int maxCliqueMembers, int[] stats) {
        record Ev(long timeUs, int type, SpanLit item) {} // type: 0 = END (delete first!), 1 = START (add second!)
        for (var list : bySubject.values()) {
            if (list.size() < 2) continue;
            var events = new ArrayList<Ev>(list.size() * 2);
            for (var s : list) {
                events.add(new Ev(s.startUs(), 1, s));
                events.add(new Ev(s.endUs(), 0, s));
            }
            // At equal endpoints: END (0) strictly BEFORE START (1) for half-open [start, end)
            events.sort(Comparator.comparingLong(Ev::timeUs).thenComparingInt(Ev::type));

            var active = new ArrayList<SpanLit>();
            boolean addedSinceEmit = false;
            int idx = 0;
            while (idx < events.size()) {
                long t = events.get(idx).timeUs();
                // Process all END events at time t first
                boolean sawEnd = false;
                while (idx < events.size() && events.get(idx).timeUs() == t && events.get(idx).type() == 0) {
                    if (addedSinceEmit && active.size() >= 2) {
                        if (!emitMaximalClique(model, active, maxCliqueMembers, stats)) return false;
                        addedSinceEmit = false;
                    }
                    active.remove(events.get(idx).item());
                    sawEnd = true;
                    idx++;
                }
                // Process all START events at time t
                while (idx < events.size() && events.get(idx).timeUs() == t && events.get(idx).type() == 1) {
                    active.add(events.get(idx).item());
                    addedSinceEmit = true;
                    idx++;
                }
            }
            if (addedSinceEmit && active.size() >= 2) {
                if (!emitMaximalClique(model, active, maxCliqueMembers, stats)) return false;
            }
        }
        return true;
    }

    private static boolean emitMaximalClique(CpModel model, List<SpanLit> active, int maxCliqueMembers, int[] stats) {
        // Partition into moved candidates vs original sentinels:
        // - Moved candidates cannot overlap each other OR any sentinel.
        // - Original sentinels MAY overlap each other (existing incident overlap preserved as-is).
        var moved = new ArrayList<Literal>();
        var sentinels = new ArrayList<Literal>();
        for (var s : active) {
            if (s.sentinel()) sentinels.add(s.lit());
            else moved.add(s.lit());
        }
        if (moved.isEmpty()) return true;

        if (sentinels.isEmpty()) {
            if (moved.size() >= 2) {
                stats[0]++;
                stats[1] += moved.size();
                if (stats[1] > maxCliqueMembers) return false;
                model.addAtMostOne(moved.toArray(new Literal[0]));
            }
        } else {
            // For each sentinel s_j, moved + {s_j} is at most one (allows multiple sentinels together, forbids any moved with any sentinel!)
            for (Literal sLit : sentinels) {
                var group = new ArrayList<Literal>(moved.size() + 1);
                group.addAll(moved);
                group.add(sLit);
                stats[0]++;
                stats[1] += group.size();
                if (stats[1] > maxCliqueMembers) return false;
                model.addAtMostOne(group.toArray(new Literal[0]));
            }
        }
        return true;
    }
}
