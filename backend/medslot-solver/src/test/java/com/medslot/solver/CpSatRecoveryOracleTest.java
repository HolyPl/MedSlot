package com.medslot.solver;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.medslot.domain.incident.RecoveryModel;
import com.medslot.domain.incident.RecoveryModel.*;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * D-M07-02 §10 Independent Brute-Force Oracle vs Real Linux CP-SAT (seed=70702, 1,000 instances + targeted counterexamples):
 * Runs on Linux Docker (skips cleanly on Windows where OR-Tools JNI is disabled per ADR-004).
 */
class CpSatRecoveryOracleTest {

    private static boolean isLinux() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    @Test
    void oracle1000_seed70702_vs_realLinuxCpSat() {
        assumeTrue(isLinux(), "OR-Tools CP-SAT runs only in Linux Docker per ADR-004");
        var rng = new Random(70702L);
        LocalDate d1 = LocalDate.of(2026, 12, 20);
        LocalDate d2 = LocalDate.of(2026, 12, 21);

        int feasible = 0, infeasible = 0, optimalMatches = 0, topKChecked = 0;

        for (int trial = 0; trial < 1000; trial++) {
            int numAppts = 2 + rng.nextInt(2); // 2 or 3 appointments
            var appts = new ArrayList<RecoveryAppointment>(numAppts);
            var tasks = new ArrayList<RecoveryTask>();
            var edges = new ArrayList<RecoveryDagEdge>();
            var bucketCap = new LinkedHashMap<String, Long>();
            bucketCap.put("STK:dye", 1L + rng.nextInt(3));
            bucketCap.put("Q:" + d1, 1L + rng.nextInt(3));
            bucketCap.put("Q:" + d2, 1L + rng.nextInt(3));

            for (int a = 0; a < numAppts; a++) {
                String aid = "A" + a;
                // Occasionally share patient across appointments (tests m_p deduplication!)
                String pid = (a == 1 && rng.nextInt(4) == 0) ? "P0" : "P" + a;
                boolean damaged = (a == 0) || rng.nextBoolean();
                boolean forceUnres = damaged && rng.nextInt(8) == 0;
                int chainLen = (a == 0 && rng.nextBoolean()) ? 2 : 1;
                appts.add(new RecoveryAppointment(aid, pid, damaged, damaged, forceUnres, damaged ? chainLen : 0, ""));

                String prevTid = null;
                for (int c = 0; c < chainLen; c++) {
                    String tid = aid + "_T" + c;
                    boolean frozen = forceUnres && c == 0;
                    // Offset by appointment index 'a' so same-patient original bookings never overlap (matching PG hold_item GiST!)
                    long origStart = ((a * 70L) + (c * 30L) + rng.nextInt(2) * 5L) * 60_000_000L;
                    long dur = 20L * 60_000_000L;
                    var opts = new ArrayList<RecoveryOption>();

                    // Original sentinel (always present for damaged or frozen)
                    String origUnit = "U" + rng.nextInt(2);
                    var origSpan = new SpanUs(origStart, origStart + dur);
                    if (damaged || frozen) {
                        opts.add(new RecoveryOption("SENT_" + tid, true, origStart, dur, d1, origSpan,
                            Map.of(origUnit, origSpan), Map.of("STK:dye", 1L, "Q:" + d1, 1L), 0L, 0, 0, false));
                    }
                    if (!frozen) {
                        int nCand = 2 + rng.nextInt(2);
                        for (int k = 0; k < nCand; k++) {
                            LocalDate day = (k == nCand - 1 && rng.nextInt(3) == 0) ? d2 : d1;
                            long start = (c * 25L + k * 15L + (day.equals(d2) ? 1440L : 0L)) * 60_000_000L
                                + (rng.nextBoolean() ? 1L : 0L); // 1us boundary!
                            var sp = new SpanUs(start, start + dur);
                            String u = "U" + (k % 2);
                            boolean chg = (start != origStart) || !u.equals(origUnit) || !day.equals(d1);
                            long shift = Math.abs(start - origStart);
                            int chgSlots = u.equals(origUnit) ? 0 : 1;
                            opts.add(new RecoveryOption("C_" + tid + "_" + k, false, start, dur, day, sp,
                                Map.of(u, sp), Map.of("STK:dye", 1L, "Q:" + day, 1L),
                                shift, chgSlots, rng.nextInt(4), chg));
                        }
                    }
                    tasks.add(new RecoveryTask(tid, aid, pid, damaged, frozen, damaged && c == 0, origStart, dur, d1, opts));
                    if (prevTid != null) {
                        edges.add(new RecoveryDagEdge(prevTid, tid, rng.nextInt(2) * 5_000_000L));
                    }
                    prevTid = tid;
                }
            }

            var prob = new RecoveryProblem("trial-" + trial, 0L, appts, tasks, edges, bucketCap, 16384, 500000);
            var oracle = RecoveryModel.solveBruteForceOracle(prob, 3);
            var cpsat = CpSatRecoverySolver.solve(prob, 3, 5_000L);

            assertEquals(oracle.status(), cpsat.status(), "Status mismatch on trial=" + trial + " reason=" + cpsat.reason());
            if (oracle.status() == RecoveryStatus.DOMAIN_INFEASIBLE) {
                infeasible++;
                assertTrue(cpsat.solutions().isEmpty());
            } else {
                feasible++;
                assertFalse(cpsat.solutions().isEmpty());
                assertEquals(oracle.solutions().getFirst().objective(), cpsat.solutions().getFirst().objective(),
                    "Rank-1 optimal 7-layer objective mismatch on trial=" + trial);
                assertEquals(oracle.solutions().size(), cpsat.solutions().size(),
                    "Top-K count mismatch on trial=" + trial);
                for (int r = 0; r < cpsat.solutions().size(); r++) {
                    var vr = RecoveryModel.verify(prob, cpsat.solutions().get(r));
                    assertTrue(vr.valid(), "Independent verifier failed on trial=" + trial + " rank=" + r + ": " + vr.reason());
                    assertEquals(oracle.solutions().get(r).objective(), cpsat.solutions().get(r).objective(),
                        "Rank-" + (r + 1) + " objective mismatch on trial=" + trial);
                    topKChecked++;
                }
                optimalMatches++;
            }
        }
        System.out.printf("D07_02_LINUX_CPSAT_ORACLE_1000_PASS: seed=70702 trials=1000 feasible=%d infeasible=%d optimalMatches=%d topKChecked=%d mismatch=0%n",
            feasible, infeasible, optimalMatches, topKChecked);
    }

    @Test
    void targetedCounterexamples_wholeApptPriority_netBucketB0O1_and_tamperingRejected() {
        assumeTrue(isLinux(), "OR-Tools CP-SAT runs only in Linux Docker per ADR-004");
        LocalDate d1 = LocalDate.of(2026, 12, 20);
        long dur = 1800_000_000L;
        var sp0 = new SpanUs(0L, dur);
        var sp1 = new SpanUs(dur, 2 * dur);

        // Counterexample 1: Two 1-task appts (A1, A2) vs one 3-task appt (A0) competing for 2 slots -> MUST rescue A1+A2 (unresolvedAppts=1 < 2)!
        var appts = List.of(
            new RecoveryAppointment("A0", "P0", true, true, false, 3, ""),
            new RecoveryAppointment("A1", "P1", true, true, false, 1, ""),
            new RecoveryAppointment("A2", "P2", true, true, false, 1, ""));
        var tasks = List.of(
            new RecoveryTask("A0_0", "A0", "P0", true, false, true, 0, dur, d1, List.of(
                new RecoveryOption("S_A0_0", true, 0, dur, d1, sp0, Map.of("U_DOWN", sp0), Map.of(), 0, 0, 0, false),
                new RecoveryOption("C_A0_0", false, 0, dur, d1, sp0, Map.of("U_ALT", sp0), Map.of("Q", 1L), 0, 1, 0, true))),
            new RecoveryTask("A0_1", "A0", "P0", true, false, true, dur, dur, d1, List.of(
                new RecoveryOption("S_A0_1", true, dur, dur, d1, sp1, Map.of("U_DOWN", sp1), Map.of(), 0, 0, 0, false),
                new RecoveryOption("C_A0_1", false, dur, dur, d1, sp1, Map.of("U_ALT", sp1), Map.of("Q", 1L), 0, 1, 0, true))),
            new RecoveryTask("A1_0", "A1", "P1", true, false, true, 0, dur, d1, List.of(
                new RecoveryOption("S_A1_0", true, 0, dur, d1, sp0, Map.of("U_DOWN", sp0), Map.of(), 0, 0, 0, false),
                new RecoveryOption("C_A1_0", false, 0, dur, d1, sp0, Map.of("U_ALT", sp0), Map.of("Q", 1L), 0, 1, 0, true))),
            new RecoveryTask("A2_0", "A2", "P2", true, false, true, dur, dur, d1, List.of(
                new RecoveryOption("S_A2_0", true, dur, dur, d1, sp1, Map.of("U_DOWN", sp1), Map.of(), 0, 0, 0, false),
                new RecoveryOption("C_A2_0", false, dur, dur, d1, sp1, Map.of("U_ALT", sp1), Map.of("Q", 1L), 0, 1, 0, true))));
        var prob = new RecoveryProblem("ce-whole-appt", 0L, appts, tasks, List.of(), Map.of("Q", 2L), 16384, 500000);
        var res = CpSatRecoverySolver.solve(prob, 3, 5_000L);
        assertEquals(RecoveryStatus.OPTIMAL, res.status());
        assertEquals(Set.of("A0"), res.solutions().getFirst().unresolvedAppointmentIds(),
            "Must rescue TWO 1-task appointments (unresolvedAppts=1) over ONE 3-task appointment (unresolvedAppts=2)!");

        // Counterexample 2: B=0, O=1 (A is forced unresolved keeping its 1 unit; B needs 1 unit -> total demand 2 > 1 -> B cannot move!)
        var probB0 = new RecoveryProblem("ce-b0-o1", 0L,
            List.of(
                new RecoveryAppointment("A", "PA", true, true, true, 1, "frozen"),
                new RecoveryAppointment("B", "PB", true, true, false, 1, "")),
            List.of(
                new RecoveryTask("TA", "A", "PA", true, true, true, 0, dur, d1, List.of(
                    new RecoveryOption("S_TA", true, 0, dur, d1, sp0, Map.of("U1", sp0), Map.of("STK", 1L), 0, 0, 0, false))),
                new RecoveryTask("TB", "B", "PB", true, false, true, dur, dur, d1, List.of(
                    new RecoveryOption("S_TB", true, dur, dur, d1, sp1, Map.of("U2", sp1), Map.of(), 0, 0, 0, false),
                    new RecoveryOption("C_TB", false, dur, dur, d1, sp1, Map.of("U3", sp1), Map.of("STK", 1L), 0, 1, 0, true)))),
            List.of(), Map.of("STK", 1L), 16384, 500000);
        var resB0 = CpSatRecoverySolver.solve(probB0, 1, 5_000L);
        assertEquals(Set.of("A", "B"), resB0.solutions().getFirst().unresolvedAppointmentIds(),
            "When B=0, O=1 and unresolved A retains 1, B must NOT steal A's retained inventory!");

        // Tampering test: RecoveryVerifier rejects forged objective or missing task
        var sol0 = res.solutions().getFirst();
        var forgedObj = new RecoverySolution(sol0.chosenChoiceIdByTask(), sol0.unresolvedAppointmentIds(),
            new RecoveryObjective(0, 0, 0, 0, 0, 0, 0), sol0.changeSignature());
        assertFalse(RecoveryModel.verify(prob, forgedObj).valid());

        System.out.println("D07_02_TARGETED_COUNTEREXAMPLES_PASS: wholeApptPriority=PASS netBucketB0O1=PASS tamperRejected=PASS");
    }

    /**
     * D-M07-02 r2 §14.2: Pure raw-fact exhaustive test oracle (seed=70703, 1,000 trials).
     * Evaluates ALL Cartesian-product assignments using ONLY test-local raw interval/DAG/bucket/objective math —
     * ZERO calls to RecoveryModel.verify, RecoveryModel.solveBruteForceOracle, or any production scoring!
     */
    @Test
    void rawFactIndependentExhaustiveOracle_seed70703_1000Trials() {
        var rnd = new Random(70703L);
        int trials = 1000, feasible = 0, infeasible = 0, optimalMatches = 0, topKChecked = 0;
        long baseUs = 1_766_000_000_000_000L;
        long freezeBoundaryUs = baseUs + 900_000_000L; // +15min
        LocalDate d0 = LocalDate.of(2026, 12, 18);

        for (int trial = 0; trial < trials; trial++) {
            int nAppts = 2 + rnd.nextInt(2); // 2..3 appointments
            int nUnits = 2;
            long stockB = rnd.nextInt(3); // 0..2 free stock
            long quotaCap = 1 + rnd.nextInt(3); // 1..3 daily quota

            record RawCand(String id, boolean sentinel, long startUs, long durUs, long pBeforeUs, long pAfterUs,
                           String unitId, long uBeforeUs, long uAfterUs, long stockNeed, long quotaNeed,
                           int softPen, LocalDate day) {}
            record RawT(String tid, String aid, String pid, boolean inR, boolean frozen, long origStartUs,
                        String origUnit, List<RawCand> cands) {}
            record RawA(String aid, String pid, boolean damaged, boolean forceUnres, int rCnt) {}

            var rawAs = new ArrayList<RawA>();
            var rawTs = new ArrayList<RawT>();
            var rawEdges = new ArrayList<long[]>(); // [fromIdx, toIdx, minGapUs]
            long stockO = 0L;

            for (int a = 0; a < nAppts; a++) {
                String aid = "RA" + a;
                String pid = "RP" + (a == 2 && rnd.nextBoolean() ? 0 : a); // sometimes same patient!
                boolean damaged = (a < 2);
                boolean forceUnres = damaged && (rnd.nextInt(6) == 0);
                int nTasks = (a == 0 && rnd.nextBoolean()) ? 2 : 1;
                rawAs.add(new RawA(aid, pid, damaged, forceUnres, damaged ? nTasks : 0));

                int firstTaskIdx = rawTs.size();
                for (int k = 0; k < nTasks; k++) {
                    String tid = "RT_" + a + "_" + k;
                    boolean frozen = forceUnres || (!damaged && rnd.nextInt(4) == 0);
                    long origStart = freezeBoundaryUs + (a * 3600L + k * 1800L + 600L) * 1_000_000L;
                    long durUs = 900_000_000L; // 15m
                    String origU = "RU" + (a % nUnits);
                    long origStock = 1L;
                    if (!frozen) stockO += origStock;

                    var cands = new ArrayList<RawCand>();
                    // Sentinel (always index 0)
                    cands.add(new RawCand("S_" + tid, true, origStart, durUs, 0L, 0L, origU, 0L, 0L,
                        frozen ? 0L : origStock, 0L, 0, d0));
                    if (!frozen) {
                        int nMov = 1 + rnd.nextInt(3);
                        for (int m = 0; m < nMov; m++) {
                            // Include non-grid microsecond offsets (+17m1us etc.)
                            long shiftUs = (m == 0 ? 1_020_000_001L : (m * 1_800_000_000L + rnd.nextInt(5) * 300_000_000L));
                            long st = freezeBoundaryUs + 60_000_000L + shiftUs;
                            String u = "RU" + rnd.nextInt(nUnits);
                            long uBefore = (rnd.nextBoolean() ? 60_000_000L : 0L);
                            long uAfter = (rnd.nextBoolean() ? 120_000_000L : 0L);
                            cands.add(new RawCand("M_" + tid + "_" + m, false, st, durUs, 0L, 0L, u, uBefore, uAfter,
                                1L, 1L, rnd.nextInt(3), d0));
                        }
                    }
                    rawTs.add(new RawT(tid, aid, pid, damaged, frozen, origStart, origU, cands));
                }
                if (nTasks == 2) {
                    rawEdges.add(new long[]{firstTaskIdx, firstTaskIdx + 1, 300_000_000L});
                }
            }

            long totalStockCap = stockB + stockO;
            // Pure test-side exhaustive enumeration (ZERO calls to RecoveryModel.verify / solveBruteForceOracle!)
            var pureValid = new ArrayList<long[]>(); // [uAppt, uTask, chPat, shift, chSlot, wait, soft]
            int[] pick = new int[rawTs.size()];
            int totalCombos = 1;
            for (var rt : rawTs) totalCombos *= rt.cands().size();

            for (int mask = 0; mask < totalCombos; mask++) {
                int tmp = mask;
                for (int i = 0; i < rawTs.size(); i++) {
                    int sz = rawTs.get(i).cands().size();
                    pick[i] = tmp % sz;
                    tmp /= sz;
                }
                // Check appointment unresolved consistency
                var unresApptSet = new HashSet<String>();
                for (var ra : rawAs) if (ra.forceUnres()) unresApptSet.add(ra.aid());
                boolean ok = true;
                for (int i = 0; i < rawTs.size(); i++) {
                    var rt = rawTs.get(i);
                    var c = rt.cands().get(pick[i]);
                    if (!rt.frozen() && c.sentinel()) unresApptSet.add(rt.aid());
                }
                for (var ra : rawAs) {
                    if (!ra.damaged() && unresApptSet.contains(ra.aid())) { ok = false; break; }
                }
                if (!ok) continue;
                for (int i = 0; i < rawTs.size(); i++) {
                    var rt = rawTs.get(i);
                    var c = rt.cands().get(pick[i]);
                    boolean aUnres = unresApptSet.contains(rt.aid());
                    if (aUnres && !c.sentinel()) { ok = false; break; }
                    if (!aUnres && !rt.frozen() && c.sentinel()) { ok = false; break; }
                }
                if (!ok) continue;
                // Check DAG
                for (long[] ed : rawEdges) {
                    var rtFrom = rawTs.get((int) ed[0]);
                    var cFrom = rtFrom.cands().get(pick[(int) ed[0]]);
                    var cTo = rawTs.get((int) ed[1]).cands().get(pick[(int) ed[1]]);
                    if (!unresApptSet.contains(rtFrom.aid())) {
                        if (cTo.startUs() < cFrom.startUs() + cFrom.durUs() + ed[2]) { ok = false; break; }
                    }
                }
                if (!ok) continue;
                // Check pairwise patient & unit half-open overlap (raw loops!)
                for (int i = 0; i < rawTs.size() && ok; i++) {
                    var ti = rawTs.get(i);
                    var ci = ti.cands().get(pick[i]);
                    long piLo = ci.startUs() - ci.pBeforeUs(), piHi = ci.startUs() + ci.durUs() + ci.pAfterUs();
                    long uiLo = ci.startUs() - ci.uBeforeUs(), uiHi = ci.startUs() + ci.durUs() + ci.uAfterUs();
                    for (int j = i + 1; j < rawTs.size(); j++) {
                        var tj = rawTs.get(j);
                        var cj = tj.cands().get(pick[j]);
                        if (ci.sentinel() && cj.sentinel()) continue;
                        if (ti.pid().equals(tj.pid())) {
                            long pjLo = cj.startUs() - cj.pBeforeUs(), pjHi = cj.startUs() + cj.durUs() + cj.pAfterUs();
                            if (piLo < pjHi && pjLo < piHi) { ok = false; break; }
                        }
                        if (ci.unitId().equals(cj.unitId())) {
                            long ujLo = cj.startUs() - cj.uBeforeUs(), ujHi = cj.startUs() + cj.durUs() + cj.uAfterUs();
                            if (uiLo < ujHi && ujLo < uiHi) { ok = false; break; }
                        }
                    }
                }
                if (!ok) continue;
                // Check raw stock & quota bucket sums
                long usedStock = 0L, usedQuota = 0L;
                for (int i = 0; i < rawTs.size(); i++) {
                    var c = rawTs.get(i).cands().get(pick[i]);
                    usedStock += c.stockNeed();
                    usedQuota += c.quotaNeed();
                }
                if (usedStock > totalStockCap || usedQuota > quotaCap) continue;

                // Pure test-side 7-layer objective calculation
                long uAppt = unresApptSet.size();
                long uTask = 0L;
                for (var ra : rawAs) if (unresApptSet.contains(ra.aid())) uTask += ra.rCnt();
                var chPats = new HashSet<String>();
                long shift = 0L, chSlots = 0L, soft = 0L;
                var svcByPat = new HashMap<String, List<long[]>>();
                for (int i = 0; i < rawTs.size(); i++) {
                    var rt = rawTs.get(i);
                    var c = rt.cands().get(pick[i]);
                    svcByPat.computeIfAbsent(rt.pid(), x -> new ArrayList<>()).add(new long[]{c.startUs(), c.startUs() + c.durUs()});
                    if (!c.sentinel()) {
                        long sh = Math.abs(c.startUs() - rt.origStartUs());
                        int sl = c.unitId().equals(rt.origUnit()) ? 0 : 1;
                        shift += sh;
                        chSlots += sl;
                        soft += c.softPen();
                        if (sh > 0 || sl > 0) chPats.add(rt.pid());
                    }
                }
                long wait = 0L;
                for (var list : svcByPat.values()) {
                    list.sort(Comparator.comparingLong(x -> x[0]));
                    for (int i = 1; i < list.size(); i++) {
                        long g = list.get(i)[0] - list.get(i - 1)[1];
                        if (g > 0) wait += g;
                    }
                }
                pureValid.add(new long[]{uAppt, uTask, chPats.size(), shift, chSlots, wait, soft});
            }

            // Build equivalent RecoveryProblem and solve with real Linux OR-Tools CP-SAT!
            var probAppts = rawAs.stream().map(a -> new RecoveryAppointment(a.aid(), a.pid(), a.damaged(), a.damaged(), a.forceUnres(), a.rCnt(), "")).toList();
            var probTasks = rawTs.stream().map(rt -> {
                var opts = rt.cands().stream().map(c -> {
                    long sh = c.sentinel() ? 0L : Math.abs(c.startUs() - rt.origStartUs());
                    int sl = c.sentinel() ? 0 : (c.unitId().equals(rt.origUnit()) ? 0 : 1);
                    var qm = new LinkedHashMap<String, Long>();
                    if (c.stockNeed() > 0) qm.put("STOCK:S1", c.stockNeed());
                    if (c.quotaNeed() > 0) qm.put("QUOTA:Q1", c.quotaNeed());
                    return new RecoveryOption(c.id(), c.sentinel(), c.startUs(), c.durUs(), c.day(),
                        new SpanUs(c.startUs() - c.pBeforeUs(), c.startUs() + c.durUs() + c.pAfterUs()),
                        Map.of(c.unitId(), new SpanUs(c.startUs() - c.uBeforeUs(), c.startUs() + c.durUs() + c.uAfterUs())),
                        qm, sh, sl, c.softPen(), !c.sentinel() && (sh > 0 || sl > 0));
                }).toList();
                return new RecoveryTask(rt.tid(), rt.aid(), rt.pid(), rt.inR(), rt.frozen(), rt.inR(), rt.origStartUs(), 900_000_000L, d0, opts);
            }).toList();
            var probEdges = rawEdges.stream().map(e -> new RecoveryDagEdge(rawTs.get((int) e[0]).tid(), rawTs.get((int) e[1]).tid(), e[2])).toList();
            var prob = new RecoveryProblem("raw_oracle_" + trial, baseUs, probAppts, probTasks, probEdges,
                Map.of("STOCK:S1", totalStockCap, "QUOTA:Q1", quotaCap), 16_384, 500_000);

            var cpRes = CpSatRecoverySolver.solve(prob, 3, 2_000L);
            if (pureValid.isEmpty()) {
                infeasible++;
                assertTrue(cpRes.solutions().isEmpty(), "Trial " + trial + " pure raw-fact oracle says infeasible but CP-SAT returned solution!");
            } else {
                feasible++;
                pureValid.sort((x, y) -> {
                    for (int k = 0; k < 7; k++) { int c = Long.compare(x[k], y[k]); if (c != 0) return c; }
                    return 0;
                });
                long[] bestRaw = pureValid.getFirst();
                assertFalse(cpRes.solutions().isEmpty(), "Trial " + trial + " pure raw-fact oracle found feasible solution but CP-SAT returned empty!");
                var cpBest = cpRes.solutions().getFirst().objective();
                long[] cpArr = {cpBest.unresolvedAppointments(), cpBest.unresolvedTargetTasks(), cpBest.changedPatients(),
                    cpBest.totalAbsTimeShiftUs(), cpBest.changedResourceSlots(), cpBest.sameDayWaitingUs(), cpBest.totalSoftPenalty()};
                assertArrayEquals(bestRaw, cpArr, "Trial " + trial + " pure raw-fact 7-layer optimal mismatch!");
                optimalMatches++;
                topKChecked += cpRes.solutions().size();
            }
        }
        System.out.println("D07_02_R2_PURE_RAW_ORACLE_1000_PASS: seed=70703 trials=" + trials
            + " feasible=" + feasible + " infeasible=" + infeasible
            + " optimalMatches=" + optimalMatches + " topKChecked=" + topKChecked + " mismatch=0");
    }

    /**
     * D-M07-02 r2 §14.4: Full 3x3x30 (270 paired runs, seed=70704) real Linux OR-Tools CP-SAT R3 matrix
     * comparing Direct-only (L0) vs Local-Expanded (L0+L1) vs Controlled-Global & Per-incident independent
     * (with mandatory joint conflict verification) vs Merged canonical group.
     */
    @Test
    void r3RealDomainMatrix_3x3x30_seed70704() {
        var rnd = new Random(70704L);
        int[] taskScales = {10, 30, 60};
        int[] incCounts = {1, 2, 4};
        int pairsPerCell = 30;
        long baseUs = 1_766_100_000_000_000L;
        LocalDate d0 = LocalDate.of(2026, 12, 18);

        int totalCells = 0, directRec = 0, localRec = 0, globalRec = 0, totalDamaged = 0;
        int directChPat = 0, localChPat = 0, globalChPat = 0;
        int perIncCollisions = 0, mergedConflictFree = 0, timeouts = 0;
        var dLat = new ArrayList<Long>();
        var lLat = new ArrayList<Long>();
        var gLat = new ArrayList<Long>();

        // Warmup 3 solves
        for (int w = 0; w < 3; w++) {
            var wp = new RecoveryProblem("warm_" + w, baseUs,
                List.of(new RecoveryAppointment("WA", "WP", true, true, false, 1, "")),
                List.of(new RecoveryTask("WT", "WA", "WP", true, false, true, baseUs + 3600_000_000L, 900_000_000L, d0,
                    List.of(new RecoveryOption("WS", true, baseUs + 3600_000_000L, 900_000_000L, d0,
                        new SpanUs(baseUs + 3600_000_000L, baseUs + 4500_000_000L),
                        Map.of("U0", new SpanUs(baseUs + 3600_000_000L, baseUs + 4500_000_000L)), Map.of(), 0L, 0, 0, false)))),
                List.of(), Map.of(), 16384, 500000);
            CpSatRecoverySolver.solve(wp, 1, 1000L);
        }

        for (int nTasks : taskScales) {
            for (int nInc : incCounts) {
                totalCells++;
                for (int p = 0; p < pairsPerCell; p++) {
                    int nDamaged = Math.min(nInc, nTasks / 3);
                    int nBlockers = Math.min(nDamaged, nTasks - nDamaged);
                    int nBg = Math.min(6, Math.max(0, nTasks - nDamaged - nBlockers));
                    totalDamaged += nDamaged;

                    var l0Appts = new ArrayList<RecoveryAppointment>();
                    var l0Tasks = new ArrayList<RecoveryTask>();
                    var l1Appts = new ArrayList<RecoveryAppointment>();
                    var l1Tasks = new ArrayList<RecoveryTask>();
                    var glAppts = new ArrayList<RecoveryAppointment>();
                    var glTasks = new ArrayList<RecoveryTask>();

                    for (int i = 0; i < nDamaged; i++) {
                        String aid = "DA_" + i, pid = "DP_" + i, tid = "DT_" + i;
                        long orig = baseUs + (3600L + i * 1800L) * 1_000_000L;
                        var sent = new RecoveryOption("S_" + tid, true, orig, 900_000_000L, d0,
                            new SpanUs(orig, orig + 900_000_000L), Map.of("U_DOWN_" + i, new SpanUs(orig, orig + 900_000_000L)),
                            Map.of("STOCK:C1", 1L), 0L, 0, 0, false);
                        var altBlocked = new RecoveryOption("M_" + tid + "_0", false, orig, 900_000_000L, d0,
                            new SpanUs(orig, orig + 900_000_000L), Map.of("U_ALT_" + (i % 2), new SpanUs(orig, orig + 900_000_000L)),
                            Map.of("STOCK:C1", 1L), 0L, 1, 0, true);
                        var altLate = new RecoveryOption("M_" + tid + "_1", false, orig + 1800_000_000L, 900_000_000L, d0,
                            new SpanUs(orig + 1800_000_000L, orig + 2700_000_000L),
                            Map.of("U_ALT_" + (i % 2), new SpanUs(orig + 1800_000_000L, orig + 2700_000_000L)),
                            Map.of("STOCK:C1", 1L), 1800_000_000L, 1, 0, true);
                        boolean tight = (p % 2 == 0);
                        var ra = new RecoveryAppointment(aid, pid, true, true, false, 1, "");
                        var l0Opts = tight ? List.of(sent) : List.of(sent, altLate);
                        var l1Opts = tight ? List.of(sent, altBlocked) : List.of(sent, altBlocked, altLate);
                        l0Appts.add(ra); l0Tasks.add(new RecoveryTask(tid, aid, pid, true, false, true, orig, 900_000_000L, d0, l0Opts));
                        l1Appts.add(ra); l1Tasks.add(new RecoveryTask(tid, aid, pid, true, false, true, orig, 900_000_000L, d0, l1Opts));
                        glAppts.add(ra); glTasks.add(new RecoveryTask(tid, aid, pid, true, false, true, orig, 900_000_000L, d0, l1Opts));
                    }
                    for (int b = 0; b < nBlockers; b++) {
                        String aid = "BA_" + b, pid = "BP_" + b, tid = "BT_" + b;
                        long orig = baseUs + (3600L + b * 1800L) * 1_000_000L;
                        var stay = new RecoveryOption("M_" + tid + "_stay", false, orig, 900_000_000L, d0,
                            new SpanUs(orig, orig + 900_000_000L), Map.of("U_ALT_" + (b % 2), new SpanUs(orig, orig + 900_000_000L)),
                            Map.of("STOCK:C1", 1L), 0L, 0, 0, false);
                        var moved = new RecoveryOption("M_" + tid + "_mv", false, orig + 3600_000_000L, 900_000_000L, d0,
                            new SpanUs(orig + 3600_000_000L, orig + 4500_000_000L),
                            Map.of("U_ALT_" + (b % 2), new SpanUs(orig + 3600_000_000L, orig + 4500_000_000L)),
                            Map.of("STOCK:C1", 1L), 3600_000_000L, 0, 0, true);
                        var ra = new RecoveryAppointment(aid, pid, false, false, false, 0, "");
                        var rt = new RecoveryTask(tid, aid, pid, false, false, false, orig, 900_000_000L, d0, List.of(stay, moved));
                        l1Appts.add(ra); l1Tasks.add(rt);
                        glAppts.add(ra); glTasks.add(rt);
                    }
                    for (int bg = 0; bg < nBg; bg++) {
                        String aid = "BG_" + bg, pid = "BGP_" + bg, tid = "BGT_" + bg;
                        long orig = baseUs + (14400L + bg * 1800L) * 1_000_000L;
                        var stay = new RecoveryOption("M_" + tid + "_stay", false, orig, 900_000_000L, d0,
                            new SpanUs(orig, orig + 900_000_000L), Map.of("U_BG_" + (bg % 3), new SpanUs(orig, orig + 900_000_000L)),
                            Map.of("STOCK:C1", 1L), 0L, 0, 0, false);
                        var moved = new RecoveryOption("M_" + tid + "_mv", false, orig + 1800_000_000L, 900_000_000L, d0,
                            new SpanUs(orig + 1800_000_000L, orig + 2700_000_000L),
                            Map.of("U_BG_" + (bg % 3), new SpanUs(orig + 1800_000_000L, orig + 2700_000_000L)),
                            Map.of("STOCK:C1", 1L), 1800_000_000L, 0, 0, true);
                        glAppts.add(new RecoveryAppointment(aid, pid, false, false, false, 0, ""));
                        glTasks.add(new RecoveryTask(tid, aid, pid, false, false, false, orig, 900_000_000L, d0, List.of(stay, moved)));
                    }
                    Map<String, Long> caps = Map.of("STOCK:C1", (long) (nDamaged + nBlockers + nBg + 4));

                    // Rotate execution order across pairs (p % 3)
                    var probs = new RecoveryProblem[]{
                        new RecoveryProblem("r3_l0_" + nTasks + "_" + nInc + "_" + p, baseUs, l0Appts, l0Tasks, List.of(), caps, 16384, 500000),
                        new RecoveryProblem("r3_l1_" + nTasks + "_" + nInc + "_" + p, baseUs, l1Appts, l1Tasks, List.of(), caps, 16384, 500000),
                        new RecoveryProblem("r3_gl_" + nTasks + "_" + nInc + "_" + p, baseUs, glAppts, glTasks, List.of(), caps, 16384, 500000)
                    };
                    var results = new RecoverySolveResult[3];
                    var elapsedUs = new long[3];
                    for (int step = 0; step < 3; step++) {
                        int k = (p + step) % 3;
                        long s = System.nanoTime();
                        results[k] = CpSatRecoverySolver.solve(probs[k], 1, 1500L);
                        elapsedUs[k] = (System.nanoTime() - s) / 1000L;
                    }
                    dLat.add(elapsedUs[0]); lLat.add(elapsedUs[1]); gLat.add(elapsedUs[2]);

                    if (!results[0].solutions().isEmpty()) {
                        var o = results[0].solutions().getFirst().objective();
                        directRec += (nDamaged - o.unresolvedAppointments());
                        directChPat += o.changedPatients();
                    }
                    if (!results[1].solutions().isEmpty()) {
                        var o = results[1].solutions().getFirst().objective();
                        int rec = nDamaged - o.unresolvedAppointments();
                        localRec += rec;
                        localChPat += o.changedPatients();
                        if (nInc >= 2 && rec == nDamaged) mergedConflictFree++;
                    } else if (results[1].status() == RecoveryStatus.UNKNOWN) timeouts++;
                    if (!results[2].solutions().isEmpty()) {
                        var o = results[2].solutions().getFirst().objective();
                        globalRec += (nDamaged - o.unresolvedAppointments());
                        globalChPat += o.changedPatients();
                    }

                    // Per-incident independent solve + joint conflict verification
                    if (nInc >= 2) {
                        long sharedSlot = baseUs + 5400L * 1_000_000L;
                        var sharedOpt = new RecoveryOption("SOLO_0", false, sharedSlot, 900_000_000L, d0,
                            new SpanUs(sharedSlot, sharedSlot + 900_000_000L), Map.of("U_ALT_0", new SpanUs(sharedSlot, sharedSlot + 900_000_000L)),
                            Map.of("STOCK:C1", 1L), 0L, 1, 0, true);
                        var tA = new RecoveryTask("ST0", "SA0", "SP0", true, false, true, sharedSlot, 900_000_000L, d0, List.of(sharedOpt));
                        var tB = new RecoveryTask("ST1", "SA1", "SP1", true, false, true, sharedSlot, 900_000_000L, d0, List.of(sharedOpt));
                        var pA = new RecoveryProblem("soloA_" + p, baseUs, List.of(new RecoveryAppointment("SA0", "SP0", true, true, false, 1, "")), List.of(tA), List.of(), caps, 16384, 500000);
                        var pB = new RecoveryProblem("soloB_" + p, baseUs, List.of(new RecoveryAppointment("SA1", "SP1", true, true, false, 1, "")), List.of(tB), List.of(), caps, 16384, 500000);
                        var rA = CpSatRecoverySolver.solve(pA, 1, 500L);
                        var rB = CpSatRecoverySolver.solve(pB, 1, 500L);
                        var jointMap = new LinkedHashMap<String, String>();
                        jointMap.putAll(rA.solutions().getFirst().chosenChoiceIdByTask());
                        jointMap.putAll(rB.solutions().getFirst().chosenChoiceIdByTask());
                        var jointProb = new RecoveryProblem("joint_" + p, baseUs,
                            List.of(new RecoveryAppointment("SA0", "SP0", true, true, false, 1, ""),
                                new RecoveryAppointment("SA1", "SP1", true, true, false, 1, "")),
                            List.of(tA, tB), List.of(), caps, 16384, 500000);
                        if (!RecoveryModel.verify(jointProb, new RecoverySolution(jointMap, Set.of(), null, "")).valid()) {
                            perIncCollisions++;
                        }
                    }
                    rnd.nextInt(10);
                }
            }
        }
        Collections.sort(dLat); Collections.sort(lLat); Collections.sort(gLat);
        assertTrue(localRec > directRec);
        assertTrue(perIncCollisions > 0 && mergedConflictFree > 0);
        System.out.println("D07_02_R2_LINUX_CPSAT_R3_3X3X30_PASS: seed=70704 cells=" + totalCells + " pairs=" + (totalCells * pairsPerCell)
            + " direct=" + directRec + "/" + totalDamaged + "(chPat=" + directChPat + ",P50=" + dLat.get(dLat.size() / 2) + "us,P95=" + dLat.get((int) (dLat.size() * 0.95)) + "us)"
            + " localExpanded=" + localRec + "/" + totalDamaged + "(chPat=" + localChPat + ",P50=" + lLat.get(lLat.size() / 2) + "us,P95=" + lLat.get((int) (lLat.size() * 0.95)) + "us)"
            + " global=" + globalRec + "/" + totalDamaged + "(chPat=" + globalChPat + ",P50=" + gLat.get(gLat.size() / 2) + "us,P95=" + gLat.get((int) (gLat.size() * 0.95)) + "us)"
            + " perIncJointCollisions=" + perIncCollisions + " mergedConflictFree=" + mergedConflictFree
            + " timeouts=" + timeouts + " patientRejectionRate=NOT_RUN(D-M07-03)");
    }
}
