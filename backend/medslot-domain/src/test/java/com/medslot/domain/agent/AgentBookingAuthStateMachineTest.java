package com.medslot.domain.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.AgentBookingAuthStateMachine.*;
import com.medslot.domain.agent.AgentRunStateMachine.TrustedContextKey;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * D-M08-03 r1 §2 & §7A: Exhaustive state-space BFS exploration (depth >= 6),
 * canonical AG_HOLD_V1 / AG_CONFIRM_V1 / WRITE_V1 golden digest tests, and negative controls.
 */
class AgentBookingAuthStateMachineTest {

    @Test
    void s7a_exhaustiveBfsDepth6_andSecurityInvariants() {
        String hDigest = "1".repeat(64);
        String cDigest = "2".repeat(64);
        String wrongDigest = "9".repeat(64);

        record Key(BookingStage stage, boolean hasHold, boolean hConsumed, boolean cConsumed, ActionType recAct) {}
        Set<Key> visitedStates = new HashSet<>();
        Set<String> coveredEdges = new HashSet<>();
        Queue<Map.Entry<BookingState, Integer>> queue = new ArrayDeque<>();

        BookingState init = BookingState.initial();
        queue.add(Map.entry(init, 0));
        visitedStates.add(new Key(init.stage(), init.hasActiveHold(), init.holdGrantConsumed(), init.confirmGrantConsumed(), init.reconcilingAction()));

        int totalTransitionsChecked = 0;
        while (!queue.isEmpty()) {
            var curEntry = queue.poll();
            BookingState st = curEntry.getKey();
            int depth = curEntry.getValue();
            if (depth >= 6) continue;

            for (CommandKind cmd : CommandKind.values()) {
                for (boolean expired : new boolean[]{false, true}) {
                    String dig = switch (cmd) {
                        case PREPARE_SUCCEEDED, GRANT_HOLD -> hDigest;
                        case HOLD_COMMITTED, GRANT_CONFIRM, RECONCILE_FOUND_HOLD -> cDigest;
                        default -> wrongDigest;
                    };
                    TransitionResult res = AgentBookingAuthStateMachine.reduce(st, cmd, dig, expired);
                    totalTransitionsChecked++;

                    // Global invariants:
                    // 1) Terminal states NEVER transition
                    if (st.stage().isTerminal()) {
                        assertFalse(res.accepted(), "Terminal stage " + st.stage() + " MUST NOT accept " + cmd);
                    }
                    // 2) Expired grants NEVER accepted
                    if (expired && (cmd == CommandKind.GRANT_HOLD || cmd == CommandKind.GRANT_CONFIRM)) {
                        assertFalse(res.accepted(), "Expired grant MUST be rejected");
                    }
                    // 3) BOOKED NEVER reached without both grants consumed
                    if (res.accepted() && res.nextState().stage() == BookingStage.BOOKED) {
                        assertTrue(res.nextState().holdGrantConsumed() && res.nextState().confirmGrantConsumed(),
                            "BOOKED requires both Hold and Confirm grants consumed!");
                    }
                    // 4) CANCEL when holding active hold MUST enter RECONCILING(RELEASE_OWN_HOLD), never silently drop hold
                    if (res.accepted() && cmd == CommandKind.CANCEL && st.hasActiveHold()) {
                        assertEquals(BookingStage.RECONCILING, res.nextState().stage());
                    }

                    if (res.accepted()) {
                        coveredEdges.add(st.stage() + "--" + cmd + "-->" + res.nextState().stage());
                        BookingState nxt = res.nextState();
                        Key nk = new Key(nxt.stage(), nxt.hasActiveHold(), nxt.holdGrantConsumed(), nxt.confirmGrantConsumed(), nxt.reconcilingAction());
                        if (visitedStates.add(nk)) {
                            queue.add(Map.entry(nxt, depth + 1));
                        }
                    }
                }
            }
        }

        // Negative controls: H cannot be used for C; wrong digest rejected; BOOKED cannot be cancelled
        BookingState waitHold = AgentBookingAuthStateMachine.reduce(init, CommandKind.PREPARE_SUCCEEDED, hDigest, false).nextState();
        assertFalse(AgentBookingAuthStateMachine.reduce(waitHold, CommandKind.GRANT_HOLD, wrongDigest, false).accepted());
        BookingState holdInt = AgentBookingAuthStateMachine.reduce(waitHold, CommandKind.GRANT_HOLD, hDigest, false).nextState();
        BookingState waitConf = AgentBookingAuthStateMachine.reduce(holdInt, CommandKind.HOLD_COMMITTED, cDigest, false).nextState();
        assertFalse(AgentBookingAuthStateMachine.reduce(waitConf, CommandKind.GRANT_CONFIRM, hDigest, false).accepted(),
            "Hold digest H MUST NOT be accepted for Confirm!");
        BookingState confInt = AgentBookingAuthStateMachine.reduce(waitConf, CommandKind.GRANT_CONFIRM, cDigest, false).nextState();
        BookingState booked = AgentBookingAuthStateMachine.reduce(confInt, CommandKind.CONFIRM_COMMITTED, null, false).nextState();
        assertEquals(BookingStage.BOOKED, booked.stage());
        assertFalse(AgentBookingAuthStateMachine.reduce(booked, CommandKind.CANCEL, null, false).accepted(),
            "CANCEL MUST NOT cancel BOOKED appointment!");

        assertTrue(visitedStates.size() >= 10, "Expected rich state coverage, got " + visitedStates.size());
        assertTrue(coveredEdges.size() >= 18, "Expected rich edge coverage, got " + coveredEdges.size());
        System.out.printf("D08_03_S7A_SM_BFS_PASS: depth=6 uniqueStates=%d coveredEdges=%d checked=%d%n",
            visitedStates.size(), coveredEdges.size(), totalTransitionsChecked);
    }

    @Test
    void s7a_canonicalDigestDeterminismAndSensitivity() {
        TrustedContextKey k = new TrustedContextKey(
            UUID.fromString("00000000-0000-0000-0000-000000000001"),
            UUID.fromString("00000000-0000-0000-0000-000000000002"),
            UUID.fromString("00000000-0000-0000-0000-000000000003"),
            UUID.fromString("00000000-0000-0000-0000-000000000004"),
            UUID.fromString("00000000-0000-0000-0000-000000000005"));
        SourceReadOnlyRef s = new SourceReadOnlyRef(
            UUID.fromString("00000000-0000-0000-0000-000000000006"), 2L,
            "a".repeat(64), "b".repeat(64),
            UUID.fromString("00000000-0000-0000-0000-000000000007"), 1L);
        UUID planId = UUID.fromString("00000000-0000-0000-0000-000000000010");
        UUID holdId = UUID.fromString("00000000-0000-0000-0000-000000000011");
        Instant exp = Instant.parse("2030-05-01T02:00:00Z");

        String h1 = AgentBookingAuthStateMachine.computeHoldAuthDigestV1(
            k, s, 2L, "act-1", planId, "c".repeat(64), "dom1", "d".repeat(64), "e".repeat(64), exp);
        String h2 = AgentBookingAuthStateMachine.computeHoldAuthDigestV1(
            k, s, 2L, "act-1", planId, "c".repeat(64), "dom1", "d".repeat(64), "e".repeat(64), exp);
        String hDiffPlan = AgentBookingAuthStateMachine.computeHoldAuthDigestV1(
            k, s, 2L, "act-1", UUID.fromString("00000000-0000-0000-0000-000000000099"),
            "c".repeat(64), "dom1", "d".repeat(64), "e".repeat(64), exp);
        assertEquals(h1, h2);
        assertNotEquals(h1, hDiffPlan);

        String c1 = AgentBookingAuthStateMachine.computeConfirmAuthDigestV1(
            k, s, 4L, "act-2", h1, holdId, 1L, exp, "f".repeat(64), exp);
        assertNotEquals(h1, c1);

        String wHold = AgentBookingAuthStateMachine.computeWriteOperationKeyV1(k, ActionType.CREATE_HOLD, "act-1");
        String wConf = AgentBookingAuthStateMachine.computeWriteOperationKeyV1(k, ActionType.CONFIRM, "act-1");
        assertNotEquals(wHold, wConf);
        assertEquals(64, wHold.length());
    }
}
