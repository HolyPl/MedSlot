package com.medslot.solver;

import com.google.ortools.Loader;
import com.google.ortools.sat.*;
import com.medslot.domain.scheduling.DagConstraintPropagator;
import com.medslot.domain.scheduling.FiniteOrderModel.*;
import com.medslot.domain.scheduling.IndependentScheduleVerifier;
import java.time.LocalDate;
import java.util.*;

/**
 * OR-Tools Java CP-SAT lexicographic (D, P, W, H) finite-candidate order solver (D-M03-04 §5, ADR-004 r1).
 *
 * <p>Single search thread, fixed seed 20261215, bounded wall-clock timeout, hierarchical optimal fixing
 * (only locks a layer when proven OPTIMAL), top-K exclusion cuts, and mandatory {@link IndependentScheduleVerifier}
 * verification on every returned witness.
 */
public final class CpSatOrderSolver {
    public static final int DEFAULT_SEED = 20261215;

    private CpSatOrderSolver() {}

    public static SolveReport solve(OrderProblem rawProblem, int topK, double perSolveSeconds) {
        return solveInternal(rawProblem, topK, perSolveSeconds, false, false);
    }

    /** Package-private 2x2 diagnostic entrypoint for oracle-54 attribution (D-M04-01B §2). */
    static SolveReport solveDiagnostic(OrderProblem rawProblem, int topK, double perSolveSeconds,
                                       boolean presolve, boolean legacyDayMaxEquality) {
        return solveInternal(rawProblem, topK, perSolveSeconds, presolve, legacyDayMaxEquality);
    }

    private static SolveReport solveInternal(OrderProblem rawProblem, int topK, double perSolveSeconds,
                                             boolean presolve, boolean legacyDayMaxEquality) {
        long t0 = System.nanoTime();
        if (topK < 1) throw new IllegalArgumentException("topK must be >= 1");
        Loader.loadNativeLibraries();

        OrderProblem problem = DagConstraintPropagator.prune(rawProblem);
        int n = problem.tasks().size();
        if (n == 0) {
            return new SolveReport(SolveStatus.UNKNOWN, List.of(), false, 0, System.nanoTime() - t0, "EMPTY_ORDER_REJECTED");
        }
        long totalBudgetNanos = (long) (Math.max(0.5, perSolveSeconds * 4.0 * topK) * 1_000_000_000L);
        long deadlineNanos = t0 + Math.min(totalBudgetNanos, 5_000_000_000L);
        for (TaskSpec t : problem.tasks()) {
            if (t.options().isEmpty()) {
                return new SolveReport(SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN, List.of(), true,
                    0, System.nanoTime() - t0, "EMPTY_DOMAIN:" + t.taskId());
            }
        }

        var solutions = new ArrayList<ScheduleWitness>();
        var excludedSets = new ArrayList<List<String>>(); // list of chosen choiceIds per excluded witness
        boolean allOptimal = true;
        long totalBranches = 0;

        for (int rank = 0; rank < topK; rank++) {
            var built = buildBaseModel(problem, excludedSets, legacyDayMaxEquality);
            if (built == null) {
                return new SolveReport(SolveStatus.UNKNOWN, List.copyOf(solutions), false,
                    totalBranches, System.nanoTime() - t0, "INT64_RANGE_OVERFLOW");
            }

            // Hierarchical lexicographic minimization: D -> P -> W -> H
            IntVar[] objectives = {built.varD, built.varP, built.varW, built.varH};
            CpSolver lastFeasibleSolver = null;
            boolean provedInfeasible = false;

            for (int layer = 0; layer < objectives.length; layer++) {
                long remNanos = deadlineNanos - System.nanoTime();
                if (remNanos <= 10_000_000L) {
                    allOptimal = false;
                    break;
                }
                double layerLimit = Math.min(perSolveSeconds, remNanos / 1e9);
                built.model.minimize(objectives[layer]);
                CpSolver solver = new CpSolver();
                solver.getParameters().setNumSearchWorkers(1);
                solver.getParameters().setRandomSeed(DEFAULT_SEED);
                solver.getParameters().setMaxTimeInSeconds(layerLimit);
                // Guard against OR-Tools 9.15.6755 presolve mis-reduction on large microsecond (1e11) reified equality/circuit
                // constraints discovered by Group F independent oracle (oracle-54: presolve=true OPTIMAL D=2 vs presolve=false OPTIMAL D=1).
                solver.getParameters().setCpModelPresolve(presolve);

                CpSolverStatus status = solver.solve(built.model);
                totalBranches += solver.numBranches();
                if (status == CpSolverStatus.INFEASIBLE) {
                    provedInfeasible = true;
                    break;
                }
                if (status == CpSolverStatus.OPTIMAL) {
                    lastFeasibleSolver = solver;
                    // Exact integer value (never Math.round(double)!)
                    long optVal = solver.value(objectives[layer]);
                    built.model.addEquality(objectives[layer], optVal);
                } else if (status == CpSolverStatus.FEASIBLE) {
                    lastFeasibleSolver = solver;
                    allOptimal = false;
                    break; // Cannot fix non-optimal layer!
                } else {
                    allOptimal = false;
                    break;
                }
            }

            if (provedInfeasible || lastFeasibleSolver == null) {
                if (solutions.isEmpty()) {
                    return new SolveReport(
                        provedInfeasible ? SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN : SolveStatus.UNKNOWN,
                        List.of(), provedInfeasible, totalBranches, System.nanoTime() - t0,
                        provedInfeasible ? "CPSAT_INFEASIBLE" : "CPSAT_TIMEOUT_NO_WITNESS");
                }
                break;
            }

            // Extract witness and independently verify!
            var chosen = new LinkedHashMap<String, CandidateOption>();
            var chosenChoiceIds = new ArrayList<String>(n);
            for (int i = 0; i < n; i++) {
                TaskSpec t = problem.tasks().get(i);
                for (CandidateOption opt : t.options()) {
                    if (lastFeasibleSolver.booleanValue(built.xVars.get(opt.choiceId()))) {
                        chosen.put(t.taskId(), opt);
                        chosenChoiceIds.add(opt.choiceId());
                        break;
                    }
                }
            }
            var ver = IndependentScheduleVerifier.verify(rawProblem, chosen);
            if (!ver.valid()) {
                return new SolveReport(SolveStatus.UNKNOWN, List.of(), false, totalBranches,
                    System.nanoTime() - t0, "VERIFIER_REJECTED_CPSAT:" + String.join(";", ver.violations()));
            }
            solutions.add(new ScheduleWitness(chosen, ver.objective()));
            excludedSets.add(chosenChoiceIds);
        }

        return new SolveReport(SolveStatus.FEASIBLE, List.copyOf(solutions), allOptimal,
            totalBranches, System.nanoTime() - t0, allOptimal ? "CPSAT_OPTIMAL" : "CPSAT_FEASIBLE");
    }

    private record BuiltModel(
        CpModel model,
        Map<String, BoolVar> xVars,
        IntVar varD,
        IntVar varP,
        IntVar varW,
        IntVar varH
    ) {}

    private static BuiltModel buildBaseModel(OrderProblem problem, List<List<String>> excludedSets, boolean legacyDayMaxEquality) {
        CpModel model = new CpModel();
        int n = problem.tasks().size();
        var xVars = new LinkedHashMap<String, BoolVar>();
        var taskIndex = new HashMap<String, Integer>();
        var sVars = new IntVar[n];
        var eVars = new IntVar[n];
        var startDayVars = new IntVar[n];
        var endDayVars = new IntVar[n];

        // Collect all distinct dates and compute safe integer time bounds (including BETTER fixed spans if present)
        WaitlistSolveSpec ws = problem.waitlistSpec();
        ImprovementSpec impSpec = ws == null ? null : ws.improvement();
        var allDays = new TreeSet<LocalDate>();
        long globalMinStart = Long.MAX_VALUE, globalMaxEnd = Long.MIN_VALUE;
        for (TaskSpec t : problem.tasks()) {
            for (CandidateOption opt : t.options()) {
                allDays.add(opt.serviceStartDay());
                allDays.add(opt.serviceEndDay());
                globalMinStart = Math.min(globalMinStart, Math.min(opt.startUs(), opt.patientSpan().startUs()));
                globalMaxEnd = Math.max(globalMaxEnd, Math.max(opt.endUs(), opt.patientSpan().endUs()));
            }
        }
        if (impSpec != null && impSpec.mode() == ImprovementMode.BETTER) {
            if (impSpec.fixedMaxServiceEndUs() != Long.MIN_VALUE) {
                globalMinStart = Math.min(globalMinStart, impSpec.fixedMaxServiceEndUs());
                globalMaxEnd = Math.max(globalMaxEnd, impSpec.fixedMaxServiceEndUs());
            }
            for (IntervalMicros fp : impSpec.fixedPatientSpans()) {
                globalMinStart = Math.min(globalMinStart, fp.startUs());
                globalMaxEnd = Math.max(globalMaxEnd, fp.endUs());
            }
            globalMaxEnd = Math.max(globalMaxEnd, impSpec.oldMaxServiceEndUsH0());
        }
        // Guard int64 range for CP-SAT (keep shifted times within safe 1e14 bound)
        long timeBase = globalMinStart;
        long maxSpan = globalMaxEnd - timeBase;
        if (maxSpan < 0 || maxSpan > 100_000_000_000_000L) return null;

        var dayToId = new HashMap<LocalDate, Integer>();
        int dIdx = 0;
        for (LocalDate d : allDays) dayToId.put(d, dIdx++);
        var dayChoices = new HashMap<LocalDate, List<BoolVar>>();
        for (LocalDate d : allDays) dayChoices.put(d, new ArrayList<>());

        // 1. Binary x_c variables, sum(x_c) = 1, S_i, E_i, startDay_i, endDay_i
        for (int i = 0; i < n; i++) {
            TaskSpec t = problem.tasks().get(i);
            taskIndex.put(t.taskId(), i);
            var taskBools = new ArrayList<Literal>(t.options().size());
            var sExpr = LinearExpr.newBuilder();
            var eExpr = LinearExpr.newBuilder();
            var sdExpr = LinearExpr.newBuilder();
            var edExpr = LinearExpr.newBuilder();

            for (CandidateOption opt : t.options()) {
                BoolVar x = model.newBoolVar("x_" + i + "_" + opt.choiceId());
                xVars.put(opt.choiceId(), x);
                taskBools.add(x);
                sExpr.addTerm(x, opt.startUs() - timeBase);
                eExpr.addTerm(x, opt.endUs() - timeBase);
                sdExpr.addTerm(x, dayToId.get(opt.serviceStartDay()));
                edExpr.addTerm(x, dayToId.get(opt.serviceEndDay()));
                dayChoices.get(opt.serviceStartDay()).add(x);
            }
            model.addExactlyOne(taskBools);
            sVars[i] = model.newIntVar(0, maxSpan, "S_" + i);
            eVars[i] = model.newIntVar(0, maxSpan, "E_" + i);
            startDayVars[i] = model.newIntVar(0, Math.max(0, dIdx - 1), "sd_" + i);
            endDayVars[i] = model.newIntVar(0, Math.max(0, dIdx - 1), "ed_" + i);
            model.addEquality(sVars[i], sExpr);
            model.addEquality(eVars[i], eExpr);
            model.addEquality(startDayVars[i], sdExpr);
            model.addEquality(endDayVars[i], edExpr);
        }

        // 2. DAG prerequisite edges: E_i + g_ij <= S_j
        for (DagEdge edge : problem.edges()) {
            int i = taskIndex.get(edge.fromTaskId());
            int j = taskIndex.get(edge.toTaskId());
            model.addLessOrEqual(LinearExpr.newBuilder().add(eVars[i]).add(edge.minGapUs()), sVars[j]);
        }

        // 3. Sweep-line conflict cliques for PATIENT and every concrete unitId
        var spansBySubject = new HashMap<String, List<SubjectSpan>>();
        for (TaskSpec t : problem.tasks()) {
            for (CandidateOption opt : t.options()) {
                spansBySubject.computeIfAbsent("PATIENT", k -> new ArrayList<>())
                    .add(new SubjectSpan(opt.choiceId(), opt.patientSpan().startUs(), opt.patientSpan().endUs()));
                for (var ue : opt.unitSpans().entrySet()) {
                    spansBySubject.computeIfAbsent("UNIT:" + ue.getKey(), k -> new ArrayList<>())
                        .add(new SubjectSpan(opt.choiceId(), ue.getValue().startUs(), ue.getValue().endUs()));
                }
            }
        }
        for (var list : spansBySubject.values()) {
            addSweepLineCliques(model, xVars, list);
        }

        // 4. Joint stock & general quota balances
        var demandByBucket = new HashMap<String, LinearExprBuilder>();
        for (TaskSpec t : problem.tasks()) {
            for (CandidateOption opt : t.options()) {
                BoolVar x = xVars.get(opt.choiceId());
                for (var q : opt.quantityDemands().entrySet()) {
                    if (!problem.quantityBalances().containsKey(q.getKey())) return null;
                    demandByBucket.computeIfAbsent(q.getKey(), k -> LinearExpr.newBuilder()).addTerm(x, q.getValue());
                }
            }
        }
        for (var e : demandByBucket.entrySet()) {
            model.addLessOrEqual(e.getValue(), problem.quantityBalances().get(e.getKey()));
        }

        // 5. Strict same-day constraint
        if (problem.strictSameDay() && n > 1) {
            for (int i = 1; i < n; i++) {
                model.addEquality(startDayVars[i], startDayVars[0]);
            }
        }

        // 6. Top-K exclusion cuts: sum_{c in prev} x_c <= n - 1
        for (var excl : excludedSets) {
            var cut = LinearExpr.newBuilder();
            for (String cid : excl) cut.add(xVars.get(cid));
            model.addLessOrEqual(cut, n - 1);
        }

        // 7. Objective D (distinct service-start days)
        var yDays = new ArrayList<BoolVar>();
        for (var e : dayChoices.entrySet()) {
            if (e.getValue().isEmpty()) continue;
            BoolVar yd = model.newBoolVar("y_" + e.getKey());
            if (legacyDayMaxEquality) {
                model.addMaxEquality(yd, e.getValue().toArray(new BoolVar[0]));
            } else {
                for (BoolVar x : e.getValue()) model.addImplication(x, yd);
                model.addLessOrEqual(yd, LinearExpr.sum(e.getValue().toArray(new BoolVar[0])));
            }
            yDays.add(yd);
        }
        IntVar varD = model.newIntVar(0, yDays.size(), "obj_D");
        model.addEquality(varD, LinearExpr.sum(yDays.toArray(new BoolVar[0])));

        // 8. Objective P (sum of soft penalties)
        long maxP = 0;
        var pExpr = LinearExpr.newBuilder();
        for (TaskSpec t : problem.tasks()) {
            int taskMax = 0;
            for (CandidateOption opt : t.options()) {
                if (opt.softPenalty() > 0) pExpr.addTerm(xVars.get(opt.choiceId()), opt.softPenalty());
                taskMax = Math.max(taskMax, opt.softPenalty());
            }
            maxP += taskMax;
        }
        IntVar varP = model.newIntVar(0, maxP, "obj_P");
        model.addEquality(varP, pExpr);

        // 9. Objective W (same-day adjacent service idle via AddCircuit on nodes 0..n)
        IntVar varW;
        if (n <= 1) {
            varW = model.newConstant(0);
        } else {
            CircuitConstraint circuit = model.addCircuit();
            var wTerms = new ArrayList<IntVar>();
            for (int i = 0; i < n; i++) {
                BoolVar from0 = model.newBoolVar("z_0_" + (i + 1));
                BoolVar to0 = model.newBoolVar("z_" + (i + 1) + "_0");
                circuit.addArc(0, i + 1, from0);
                circuit.addArc(i + 1, 0, to0);
            }
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    if (i == j) continue;
                    BoolVar zij = model.newBoolVar("z_" + (i + 1) + "_" + (j + 1));
                    circuit.addArc(i + 1, j + 1, zij);
                    // Real adjacency implies E_i <= S_j
                    model.addLessOrEqual(eVars[i], sVars[j]).onlyEnforceIf(zij);

                    BoolVar sameDay = model.newBoolVar("sd_" + i + "_" + j);
                    model.addEquality(endDayVars[i], startDayVars[j]).onlyEnforceIf(sameDay);
                    model.addDifferent(endDayVars[i], startDayVars[j]).onlyEnforceIf(sameDay.not());

                    BoolVar tij = model.newBoolVar("t_" + i + "_" + j);
                    model.addBoolAnd(new Literal[]{zij, sameDay}).onlyEnforceIf(tij);
                    model.addBoolOr(new Literal[]{zij.not(), sameDay.not(), tij});

                    IntVar wij = model.newIntVar(0, maxSpan, "w_" + i + "_" + j);
                    model.addEquality(wij, LinearExpr.newBuilder().add(sVars[j]).addTerm(eVars[i], -1)).onlyEnforceIf(tij);
                    model.addEquality(wij, 0).onlyEnforceIf(tij.not());
                    wTerms.add(wij);
                }
            }
            varW = model.newIntVar(0, maxSpan, "obj_W");
            model.addEquality(varW, LinearExpr.sum(wTerms.toArray(new IntVar[0])));
        }

        // 10. Objective H (makespan = max E_i - min S_i)
        IntVar minS = model.newIntVar(0, maxSpan, "minS");
        IntVar maxE = model.newIntVar(0, maxSpan, "maxE");
        model.addMinEquality(minS, sVars);
        model.addMaxEquality(maxE, eVars);
        IntVar varH = model.newIntVar(0, maxSpan, "obj_H");
        model.addEquality(varH, LinearExpr.newBuilder().add(maxE).addTerm(minS, -1));

        // 11. Waitlist release-touch witness and strict improvement constraints (§8.2, §8.4)
        if (ws != null) {
            var touchLits = new ArrayList<Literal>();
            var unitWitnessExpr = LinearExpr.newBuilder();
            boolean hasUnitWitnessVar = false;
            for (String cid : ws.witnessChoiceIds()) {
                BoolVar x = xVars.get(cid);
                if (x != null) {
                    unitWitnessExpr.add(x);
                    hasUnitWitnessVar = true;
                }
            }
            if (hasUnitWitnessVar) {
                BoolVar wUnit = model.newBoolVar("wl_touch_unit");
                model.addGreaterOrEqual(unitWitnessExpr, 1L).onlyEnforceIf(wUnit);
                touchLits.add(wUnit);
            }
            int rbIdx = 0;
            for (var be : ws.releaseBucketThresholds().entrySet()) {
                LinearExprBuilder bExpr = demandByBucket.get(be.getKey());
                if (bExpr != null) {
                    BoolVar wB = model.newBoolVar("wl_touch_b_" + (rbIdx++));
                    model.addGreaterOrEqual(bExpr, be.getValue()).onlyEnforceIf(wB);
                    touchLits.add(wB);
                }
            }
            // Empty BoolOr is UNSAT (correctly proves infeasible when no witness exists)
            model.addBoolOr(touchLits.toArray(new Literal[0]));

            if (impSpec != null && impSpec.mode() == ImprovementMode.EARLIER) {
                var earlyLits = new ArrayList<Literal>();
                for (var oe : impSpec.oldStartUsByTask().entrySet()) {
                    Integer ti = taskIndex.get(oe.getKey());
                    if (ti == null) continue;
                    long oldShifted = oe.getValue() - timeBase;
                    if (oldShifted < 0L) {
                        model.addBoolOr(new Literal[0]); // impossible: every option start >= timeBase > oldStart
                    } else {
                        model.addLessOrEqual(sVars[ti], oldShifted);
                        if (oldShifted >= 1L) {
                            BoolVar ei = model.newBoolVar("wl_early_" + ti);
                            model.addLessOrEqual(sVars[ti], oldShifted - 1L).onlyEnforceIf(ei);
                            earlyLits.add(ei);
                        }
                    }
                }
                model.addBoolOr(earlyLits.toArray(new Literal[0]));
            } else if (impSpec != null && impSpec.mode() == ImprovementMode.BETTER) {
                // Compute complete comparable maxEndTotal (movable + fixed)
                IntVar maxEndTotal;
                if (impSpec.fixedMaxServiceEndUs() != Long.MIN_VALUE) {
                    long fixedEndShifted = impSpec.fixedMaxServiceEndUs() - timeBase;
                    maxEndTotal = model.newIntVar(0, maxSpan, "wl_maxEndTotal");
                    IntVar[] allEnds = new IntVar[n + 1];
                    System.arraycopy(eVars, 0, allEnds, 0, n);
                    allEnds[n] = model.newConstant(fixedEndShifted);
                    model.addMaxEquality(maxEndTotal, allEnds);
                } else {
                    maxEndTotal = maxE;
                }

                // Compute complete comparable patient gap W over (movable + fixed) via AddCircuit
                int fCount = impSpec.fixedPatientSpans().size();
                int m = n + fCount;
                IntVar varPatGap;
                if (m <= 1) {
                    varPatGap = model.newConstant(0);
                } else {
                    IntVar[] pS = new IntVar[m];
                    IntVar[] pE = new IntVar[m];
                    for (int i = 0; i < n; i++) {
                        TaskSpec t = problem.tasks().get(i);
                        var psExpr = LinearExpr.newBuilder();
                        var peExpr = LinearExpr.newBuilder();
                        for (CandidateOption opt : t.options()) {
                            BoolVar x = xVars.get(opt.choiceId());
                            psExpr.addTerm(x, opt.patientSpan().startUs() - timeBase);
                            peExpr.addTerm(x, opt.patientSpan().endUs() - timeBase);
                        }
                        pS[i] = model.newIntVar(0, maxSpan, "wl_pS_" + i);
                        pE[i] = model.newIntVar(0, maxSpan, "wl_pE_" + i);
                        model.addEquality(pS[i], psExpr);
                        model.addEquality(pE[i], peExpr);
                    }
                    for (int f = 0; f < fCount; f++) {
                        IntervalMicros iv = impSpec.fixedPatientSpans().get(f);
                        pS[n + f] = model.newConstant(iv.startUs() - timeBase);
                        pE[n + f] = model.newConstant(iv.endUs() - timeBase);
                    }
                    CircuitConstraint pCircuit = model.addCircuit();
                    var pgTerms = new ArrayList<IntVar>();
                    for (int i = 0; i < m; i++) {
                        pCircuit.addArc(0, i + 1, model.newBoolVar("wl_pz_0_" + (i + 1)));
                        pCircuit.addArc(i + 1, 0, model.newBoolVar("wl_pz_" + (i + 1) + "_0"));
                    }
                    for (int i = 0; i < m; i++) {
                        for (int j = 0; j < m; j++) {
                            if (i == j) continue;
                            BoolVar zij = model.newBoolVar("wl_pz_" + (i + 1) + "_" + (j + 1));
                            pCircuit.addArc(i + 1, j + 1, zij);
                            model.addLessOrEqual(pE[i], pS[j]).onlyEnforceIf(zij);
                            IntVar gij = model.newIntVar(0, maxSpan, "wl_pg_" + i + "_" + j);
                            model.addEquality(gij, LinearExpr.newBuilder().add(pS[j]).addTerm(pE[i], -1)).onlyEnforceIf(zij);
                            model.addEquality(gij, 0).onlyEnforceIf(zij.not());
                            pgTerms.add(gij);
                        }
                    }
                    varPatGap = model.newIntVar(0, maxSpan, "wl_patGap");
                    model.addEquality(varPatGap, LinearExpr.sum(pgTerms.toArray(new IntVar[0])));
                }

                // 3-branch strict lexicographic decrease: (P, H, W) < (P0, H0, W0)
                long p0 = impSpec.oldSoftPenaltyP0();
                long h0Shifted = impSpec.oldMaxServiceEndUsH0() - timeBase;
                long w0 = impSpec.oldPatientGapUsW0();
                var betterBranches = new ArrayList<Literal>();
                if (p0 >= 1L) {
                    BoolVar b1 = model.newBoolVar("wl_better_P");
                    model.addLessOrEqual(varP, p0 - 1L).onlyEnforceIf(b1);
                    betterBranches.add(b1);
                }
                if (h0Shifted >= 1L) {
                    BoolVar b2 = model.newBoolVar("wl_better_H");
                    model.addEquality(varP, p0).onlyEnforceIf(b2);
                    model.addLessOrEqual(maxEndTotal, h0Shifted - 1L).onlyEnforceIf(b2);
                    betterBranches.add(b2);
                }
                if (h0Shifted >= 0L && w0 >= 1L) {
                    BoolVar b3 = model.newBoolVar("wl_better_W");
                    model.addEquality(varP, p0).onlyEnforceIf(b3);
                    model.addEquality(maxEndTotal, h0Shifted).onlyEnforceIf(b3);
                    model.addLessOrEqual(varPatGap, w0 - 1L).onlyEnforceIf(b3);
                    betterBranches.add(b3);
                }
                model.addBoolOr(betterBranches.toArray(new Literal[0]));
            }
        }

        return new BuiltModel(model, xVars, varD, varP, varW, varH);
    }

    private record SubjectSpan(String choiceId, long startUs, long endUs) {}
    private record SweepEvent(long timeUs, boolean isStart, String choiceId) {}

    /** Sweep-line maximal conflict cliques: remove ends before starts at equal timestamp (§4). */
    private static void addSweepLineCliques(CpModel model, Map<String, BoolVar> xVars, List<SubjectSpan> spans) {
        if (spans.size() <= 1) return;
        var events = new ArrayList<SweepEvent>(spans.size() * 2);
        for (SubjectSpan sp : spans) {
            events.add(new SweepEvent(sp.startUs(), true, sp.choiceId()));
            events.add(new SweepEvent(sp.endUs(), false, sp.choiceId()));
        }
        events.sort(Comparator.comparingLong(SweepEvent::timeUs)
            .thenComparing(e -> e.isStart() ? 1 : 0)); // ends (0) BEFORE starts (1) at equal time!

        var active = new LinkedHashSet<String>();
        boolean grewSinceEmit = false;
        for (SweepEvent ev : events) {
            if (ev.isStart()) {
                active.add(ev.choiceId());
                grewSinceEmit = true;
            } else {
                if (grewSinceEmit && active.size() > 1) {
                    var clique = new ArrayList<Literal>(active.size());
                    for (String cid : active) clique.add(xVars.get(cid));
                    model.addAtMostOne(clique);
                    grewSinceEmit = false;
                }
                active.remove(ev.choiceId());
            }
        }
    }
}
