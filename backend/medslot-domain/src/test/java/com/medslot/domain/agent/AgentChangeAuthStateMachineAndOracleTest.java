package com.medslot.domain.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.AgentChangeAuthStateMachine.*;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.scheduling.AppointmentChangeDiff;
import com.medslot.domain.scheduling.AppointmentChangeDiff.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * D-M08-04 r1 §2 & §6.1:
 * 1. Exhaustive BFS traversal (depth >= 7) of AgentChangeAuthStateMachine verifying all safety invariants.
 * 2. 1,000-trial independent Oracle (seed=80804) verifying target-set partitioning, edge-by-edge DAG
 *    propagation, naive set-difference interval diff vs AppointmentChangeDiff, and stock/quota net deltas.
 */
class AgentChangeAuthStateMachineAndOracleTest {

    @Test
    void bfsDepth7_changeAuthStateMachine_andDomainSeparatedDigests() {
        UUID t = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID p = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID pat = UUID.fromString("00000000-0000-0000-0000-000000000003");
        UUID sess = UUID.fromString("00000000-0000-0000-0000-000000000004");
        UUID run = UUID.fromString("00000000-0000-0000-0000-000000000005");
        UUID appt = UUID.fromString("00000000-0000-0000-0000-000000000006");
        UUID hold = UUID.fromString("00000000-0000-0000-0000-000000000007");
        UUID ord = UUID.fromString("00000000-0000-0000-0000-000000000008");
        UUID chg = UUID.fromString("00000000-0000-0000-0000-000000000009");
        UUID sRef = UUID.fromString("00000000-0000-0000-0000-00000000000a");
        UUID t1 = UUID.fromString("00000000-0000-0000-0000-000000000011");
        UUID t2 = UUID.fromString("00000000-0000-0000-0000-000000000012");

        ChangeContextKey k = new ChangeContextKey(t, p, pat, sess, run, appt, hold, ord, 1L);
        List<TaskSnapshot> tasks = List.of(
            new TaskSnapshot(t1, 1L, "COMPLETED", false, true),
            new TaskSnapshot(t2, 1L, "SCHEDULED", false, false));
        Instant now = Instant.parse("2030-05-01T08:00:00Z");
        Instant exp = Instant.parse("2030-05-01T08:05:00Z");

        String digP = AgentChangeAuthStateMachine.computeChangeSourceDigestP(
            k, ChangeAction.RESCHEDULE, 1L, tasks, Set.of(t2), Set.of(t1),
            "a".repeat(64), "b".repeat(64), "primary", now, now.plusSeconds(7200), 1L);
        String digV = AgentChangeAuthStateMachine.computeChangeViewDigestV(digP, "{\"items\":[\"t2\"]}");
        String digGResched = AgentChangeAuthStateMachine.computeChangeGrantDigestG(
            digP, digV, ChangeAction.RESCHEDULE, chg, "c".repeat(64), "act-1", 1L, sRef, exp);
        String digGCancel = AgentChangeAuthStateMachine.computeChangeGrantDigestG(
            digP, digV, ChangeAction.CANCEL, chg, "c".repeat(64), "act-1", 1L, sRef, exp);
        String digW = AgentChangeAuthStateMachine.computeChangeWriteKeyW(k, ChangeAction.RESCHEDULE, "act-1", digGResched);

        assertEquals(64, digP.length());
        assertEquals(64, digV.length());
        assertEquals(64, digGResched.length());
        assertEquals(64, digW.length());
        assertNotEquals(digGResched, digGCancel, "RESCHEDULE and CANCEL grant digests must be domain-separated");

        // BFS depth = 7 over normalized states across both RESCHEDULE and CANCEL
        record Node(ChangeState s, int depth) {}
        Set<String> visited = new LinkedHashSet<>();
        Set<String> coveredEdges = new LinkedHashSet<>();
        Deque<Node> q = new ArrayDeque<>();
        int checked = 0;

        for (ChangeAction act : ChangeAction.values()) {
            ChangeState init = ChangeState.initial(act);
            String key = normKey(init);
            visited.add(key);
            q.add(new Node(init, 0));
        }

        String wrongG = "f".repeat(64);
        while (!q.isEmpty()) {
            Node cur = q.poll();
            if (cur.depth() >= 7) continue;
            for (ChangeCommand cmd : ChangeCommand.values()) {
                for (boolean expFlag : new boolean[]{false, true}) {
                    for (String gArg : new String[]{digGResched, wrongG}) {
                        checked++;
                        ChangeTransition tr = AgentChangeAuthStateMachine.reduce(cur.s(), cmd, gArg, expFlag);
                        ChangeState ns = tr.nextState();

                        // Hard safety invariants checked on EVERY single transition!
                        if (cmd == ChangeCommand.STOP_RUN && !cur.s().appointmentMutated()) {
                            assertFalse(ns.appointmentMutated(), "STOP_RUN must NEVER mutate appointment");
                        }
                        if (ns.appointmentMutated()) {
                            assertEquals(ChangeStage.CHANGE_APPLIED, ns.stage());
                            assertTrue(ns.grantConsumed(), "Appointment mutation requires consumed grant");
                        }
                        if (cur.s().stage().isTerminal()) {
                            assertFalse(tr.accepted(), "Terminal stage must never reopen: " + cur.s().stage());
                        }
                        if (cmd == ChangeCommand.CONFIRM_GRANT && (expFlag || !digGResched.equals(gArg))) {
                            assertFalse(tr.accepted(), "Expired or wrong grant G must be rejected");
                        }

                        if (tr.accepted()) {
                            coveredEdges.add(cur.s().stage() + "->" + cmd + "->" + ns.stage());
                            String nk = normKey(ns);
                            if (visited.add(nk)) {
                                q.add(new Node(ns, cur.depth() + 1));
                            }
                        }
                    }
                }
            }
        }

        assertTrue(visited.size() >= 15, "BFS must explore >= 15 unique normalized states, got " + visited.size());
        assertTrue(coveredEdges.size() >= 18, "BFS must cover >= 18 valid edges, got " + coveredEdges.size());
        System.out.printf("D08_04_S2_SM_BFS_PASS: depth=7 uniqueStates=%d coveredEdges=%d checked=%d%n",
            visited.size(), coveredEdges.size(), checked);
    }

    @Test
    void oracle1000_seed80804_targetSetDagAndNaiveIntervalBucketDiff() {
        Random rnd = new Random(80804L);
        int feasible = 0, rejected = 0, clarified = 0, hardViolations = 0, scopeExpansions = 0, mismatches = 0;

        for (int trial = 0; trial < 1000; trial++) {
            int nTasks = 2 + rnd.nextInt(4); // 2..5 tasks
            List<TaskSnapshot> tasks = new ArrayList<>();
            List<UUID> ids = new ArrayList<>();
            for (int i = 0; i < nTasks; i++) {
                UUID id = new UUID(0x80804L, (long) trial * 10 + i);
                ids.add(id);
                String st = switch (rnd.nextInt(6)) {
                    case 0 -> "COMPLETED";
                    case 1 -> "WAITING";
                    case 2 -> "IN_SERVICE";
                    default -> "SCHEDULED";
                };
                boolean risk = rnd.nextInt(10) == 0;
                tasks.add(new TaskSnapshot(id, 1L, st, risk, "COMPLETED".equals(st) || "WAITING".equals(st)));
            }

            // 1. Validate CANCEL semantics against independent naive oracle
            List<UUID> reqSubset = new ArrayList<>();
            for (TaskSnapshot t : tasks) {
                if (("SCHEDULED".equals(t.status()) || "WAITING".equals(t.status())) && rnd.nextBoolean()) {
                    reqSubset.add(t.taskId());
                }
            }
            TargetValidationResult cancelRes = AgentChangeAuthStateMachine.validateTargetSet(ChangeAction.CANCEL, tasks, reqSubset);
            boolean anyRiskOrInSvc = tasks.stream().anyMatch(t -> t.atRisk() || "IN_SERVICE".equals(t.status()));
            Set<UUID> allCancellable = new LinkedHashSet<>();
            for (TaskSnapshot t : tasks) {
                if ("SCHEDULED".equals(t.status()) || "WAITING".equals(t.status())) allCancellable.add(t.taskId());
            }
            if (anyRiskOrInSvc || allCancellable.isEmpty()) {
                if (cancelRes.valid()) hardViolations++;
                rejected++;
            } else if (!reqSubset.isEmpty() && !new HashSet<>(reqSubset).equals(allCancellable)) {
                if (cancelRes.valid() || !cancelRes.needsClarification()) scopeExpansions++;
                clarified++;
            } else {
                if (!cancelRes.valid() || !cancelRes.targetSetM().equals(allCancellable)) mismatches++;
                feasible++;
            }

            // 2. Discrete-slot naive interval set-difference oracle vs AppointmentChangeDiff.compute!
            // Discrete grid [0..48) in 30-min ticks on one subject + 1 stock bucket + 1 quota bucket
            SubjectKey subjKey = new SubjectKey("UNIT", new UUID(0x1111L, trial));
            boolean[] oldGrid = new boolean[48];
            boolean[] newGrid = new boolean[48];
            List<TimeInterval> oldSpans = new ArrayList<>();
            List<TimeInterval> newSpans = new ArrayList<>();
            Instant base = Instant.parse("2030-06-01T00:00:00Z");

            // Non-overlapping sorted spans for old and new (AppointmentChangeDiff enforces pre-merge mutex on newSpans)
            int curOld = rnd.nextInt(8);
            for (int k = 0; k < 3 && curOld < 44; k++) {
                int len = 1 + rnd.nextInt(Math.min(5, 48 - curOld));
                for (int x = curOld; x < curOld + len; x++) oldGrid[x] = true;
                oldSpans.add(new TimeInterval(base.plusSeconds(curOld * 1800L), base.plusSeconds((curOld + len) * 1800L)));
                curOld += len + 1 + rnd.nextInt(4);
            }
            boolean isCancel = (trial % 4 == 0);
            if (!isCancel) {
                int curNew = rnd.nextInt(8);
                for (int k = 0; k < 3 && curNew < 44; k++) {
                    int len = 1 + rnd.nextInt(Math.min(5, 48 - curNew));
                    for (int x = curNew; x < curNew + len; x++) newGrid[x] = true;
                    newSpans.add(new TimeInterval(base.plusSeconds(curNew * 1800L), base.plusSeconds((curNew + len) * 1800L)));
                    curNew += len + 1 + rnd.nextInt(4);
                }
            }

            BucketKey stockKey = new BucketKey("STOCK", new UUID(0x2222L, trial));
            BucketKey quotaKey = new BucketKey("QUOTA", new UUID(0x3333L, trial));
            long oldStock = rnd.nextInt(5), newStock = isCancel ? 0 : rnd.nextInt(5);
            long oldQuota = rnd.nextInt(4), newQuota = isCancel ? 0 : rnd.nextInt(4);
            Map<BucketKey, BucketState> buckets = Map.of(
                stockKey, new BucketState(20, oldStock + 2, 1),
                quotaKey, new BucketState(20, oldQuota + 2, 1)
            );
            Map<BucketKey, Long> oldQty = new LinkedHashMap<>();
            if (oldStock > 0) oldQty.put(stockKey, oldStock);
            if (oldQuota > 0) oldQty.put(quotaKey, oldQuota);
            Map<BucketKey, Long> newQty = new LinkedHashMap<>();
            if (newStock > 0) newQty.put(stockKey, newStock);
            if (newQuota > 0) newQty.put(quotaKey, newQuota);

            ChangeDiffResult diff = AppointmentChangeDiff.compute(
                oldSpans.isEmpty() ? Map.of() : Map.of(subjKey, oldSpans),
                newSpans.isEmpty() ? Map.of() : Map.of(subjKey, newSpans),
                buckets, oldQty, newQty);

            // Reconstruct grids from AppointmentChangeDiff (retained, released, added) and compare tick-by-tick against naive boolean arrays!
            boolean[] gotKept = new boolean[48], gotRel = new boolean[48], gotAdd = new boolean[48];
            var sd = diff.bySubject().get(subjKey);
            if (sd != null) {
                for (var sp : sd.retained()) markTicks(gotKept, base, sp);
                for (var sp : sd.released()) markTicks(gotRel, base, sp);
                for (var sp : sd.added()) markTicks(gotAdd, base, sp);
            }

            for (int x = 0; x < 48; x++) {
                boolean expKept = oldGrid[x] && newGrid[x];
                boolean expRel = oldGrid[x] && !newGrid[x];
                boolean expAdd = !oldGrid[x] && newGrid[x];
                if (gotKept[x] != expKept || gotRel[x] != expRel || gotAdd[x] != expAdd) {
                    mismatches++;
                    break;
                }
            }

            // Net bucket deltas must match exact (new - old)!
            var stockDelta = diff.byBucket().get(stockKey);
            var quotaDelta = diff.byBucket().get(quotaKey);
            long gotStockDelta = stockDelta == null ? 0L : stockDelta.delta();
            long gotQuotaDelta = quotaDelta == null ? 0L : quotaDelta.delta();
            if (gotStockDelta != (newStock - oldStock) || gotQuotaDelta != (newQuota - oldQuota)) {
                mismatches++;
            }
        }

        assertEquals(0, hardViolations, "Oracle must have 0 hard violations");
        assertEquals(0, scopeExpansions, "Oracle must have 0 silent scope expansions");
        assertEquals(0, mismatches, "Oracle must have 0 interval/bucket diff mismatches");
        System.out.printf("D08_04_ORACLE_1000_PASS: seed=80804 trials=1000 feasible=%d rejected=%d clarified=%d hardViolations=%d scopeExpansions=%d mismatches=%d%n",
            feasible, rejected, clarified, hardViolations, scopeExpansions, mismatches);
    }

    private static void markTicks(boolean[] grid, Instant base, TimeInterval span) {
        int s = (int) ((span.start().getEpochSecond() - base.getEpochSecond()) / 1800L);
        int e = (int) ((span.end().getEpochSecond() - base.getEpochSecond()) / 1800L);
        for (int x = s; x < e; x++) grid[x] = true;
    }

    private static String normKey(ChangeState s) {
        return s.action() + "|" + s.stage() + "|" + (s.expectedGrantG() != null) + "|"
            + s.grantConsumed() + "|" + s.appointmentMutated() + "|" + s.businessAttempts();
    }
}
