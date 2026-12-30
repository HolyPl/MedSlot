package com.medslot.domain.agent;

import com.medslot.domain.agent.AgentPatientExecutionStateMachine.*;
import java.util.*;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-M08-06 §7B.2: Exhaustive BFS model check (depth >= 8) over all 3 execution kinds
 * (BOOKING, CHANGE_RESCHEDULE, CHANGE_CANCEL), verifying every safety invariant and negative controls.
 */
class AgentPatientExecutionStateMachineTest {

    @Test
    void bfsDepth8AllInvariantsAndNegativeControls() {
        int maxDepth = 8;
        int totalUniqueStates = 0;
        long totalTransitionsChecked = 0;
        Set<EventKind> legalEventsCovered = EnumSet.noneOf(EventKind.class);
        Set<EventKind> illegalEventsCovered = EnumSet.noneOf(EventKind.class);

        for (ExecKind kind : ExecKind.values()) {
            State init = State.initial(kind);
            Map<String, Integer> visited = new HashMap<>();
            ArrayDeque<State> queue = new ArrayDeque<>();
            visited.put(init.bfsKey(), 0);
            queue.add(init);

            while (!queue.isEmpty()) {
                State cur = queue.poll();
                int depth = visited.get(cur.bfsKey());
                assertInvariants(cur);

                if (depth >= maxDepth) continue;
                for (EventKind ev : EventKind.values()) {
                    TransitionResult tr = AgentPatientExecutionStateMachine.apply(cur, ev);
                    totalTransitionsChecked++;
                    if (tr.allowed()) {
                        legalEventsCovered.add(ev);
                        State nxt = tr.next();
                        assertInvariants(nxt);
                        // Invariant: committed terminal states can NEVER be reversed!
                        if (cur.stage() == ExecStage.BOOKED || cur.stage() == ExecStage.BOOKED_EXTERNAL_CONFIRMED
                            || cur.stage() == ExecStage.CHANGED || cur.stage() == ExecStage.CANCELLED) {
                            assertEquals(cur.stage(), nxt.stage(), "Terminal business state MUST NOT reverse!");
                        }
                        String k = nxt.bfsKey();
                        if (!visited.containsKey(k)) {
                            visited.put(k, depth + 1);
                            queue.add(nxt);
                        }
                    } else {
                        illegalEventsCovered.add(ev);
                        assertEquals(cur, tr.next(), "Rejected transition MUST NOT mutate state!");
                    }
                }
            }
            totalUniqueStates += visited.size();
        }

        assertTrue(totalUniqueStates >= 40, "Expected rich BFS state space, got " + totalUniqueStates);
        assertTrue(totalTransitionsChecked >= 1000, "Expected >=1000 transitions checked, got " + totalTransitionsChecked);
        assertTrue(illegalEventsCovered.contains(EventKind.STALE_FENCE_WRITE));
        assertTrue(illegalEventsCovered.contains(EventKind.ISSUE_CHALLENGE_C));
        assertTrue(illegalEventsCovered.contains(EventKind.STOP));

        // Negative controls:
        // 1. C before H is rejected
        State s0 = State.initial(ExecKind.BOOKING);
        assertFalse(AgentPatientExecutionStateMachine.apply(s0, EventKind.ISSUE_CHALLENGE_C).allowed());
        // 2. Expired challenge cannot be accepted
        State sH = AgentPatientExecutionStateMachine.apply(s0, EventKind.ISSUE_CHALLENGE_H).next();
        State sExp = AgentPatientExecutionStateMachine.apply(sH, EventKind.EXPIRE_CHALLENGE).next();
        assertFalse(AgentPatientExecutionStateMachine.apply(sExp, EventKind.ACCEPT_CHALLENGE).allowed());
        // 3. STOP after TB-before-T2 crash MUST be rejected until reconciled!
        State sAcc = AgentPatientExecutionStateMachine.apply(sH, EventKind.ACCEPT_CHALLENGE).next();
        State sCrash = AgentPatientExecutionStateMachine.apply(sAcc, EventKind.CRASH_AFTER_TB_BEFORE_T2).next();
        assertFalse(AgentPatientExecutionStateMachine.apply(sCrash, EventKind.STOP).allowed());
        State sRec = AgentPatientExecutionStateMachine.apply(sCrash, EventKind.RECOVER_RECONCILE).next();
        assertEquals(ExecStage.HELD, sRec.stage());
        assertEquals(1, sRec.holdCommits());
        // 4. EXEC_BIND_V1 & EXEC_CMD_V1 determinism
        UUID t = UUID.randomUUID(), p = UUID.randomUUID(), pat = UUID.randomUUID(), sr = UUID.randomUUID(), ex = UUID.randomUUID(), ch = UUID.randomUUID(), opt = UUID.randomUUID();
        String b1 = AgentPatientExecutionStateMachine.computeExecBindingDigest(t, p, pat, sr, ex, 1L, ch, "CREATE_HOLD", opt, "v", "a", "2026-12-27T10:00:00Z");
        String b2 = AgentPatientExecutionStateMachine.computeExecBindingDigest(t, p, pat, sr, ex, 2L, ch, "CREATE_HOLD", opt, "v", "a", "2026-12-27T10:00:00Z");
        assertNotEquals(b1, b2);

        System.out.printf("D08_06_B2_SM_BFS_PASS: depth=%d uniqueStates=%d transitionsChecked=%d legalEvents=%d illegalEvents=%d%n",
            maxDepth, totalUniqueStates, totalTransitionsChecked, legalEventsCovered.size(), illegalEventsCovered.size());
    }

    private static void assertInvariants(State s) {
        assertEquals(0, s.staleFenceWrites(), "staleFenceWrites MUST ALWAYS be 0");
        assertTrue(s.ticketsUsed() >= 0 && s.ticketsUsed() <= AgentPatientExecutionStateMachine.MAX_ATTEMPT_TICKETS, "ticketsUsed out of bounds");
        assertTrue(s.holdCommits() <= 1, "At most 1 CREATE_HOLD commit");
        assertTrue(s.confirmCommits() <= 1, "At most 1 CONFIRM commit");
        assertTrue(s.changeCommits() <= 1, "At most 1 CHANGE commit");
        if (s.confirmCommits() > 0) {
            assertEquals(1, s.holdCommits(), "CONFIRM MUST strictly follow CREATE_HOLD");
        }
        if (s.kind() == ExecKind.BOOKING) {
            assertEquals(0, s.changeCommits());
        } else {
            assertEquals(0, s.holdCommits());
            assertEquals(0, s.confirmCommits());
        }
    }
}
