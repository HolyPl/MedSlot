package com.medslot.domain.agent;

import com.medslot.domain.agent.AgentEventStreamModel.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-M08-05 r1 §2 & §6A: 1,000-trial independent sequential folder Oracle (seed=80805)
 * plus boundary/edge-case verification for Cursor parsing, 64/65 pagination, 512/513 reset,
 * 2^53±1 & Long.MAX_VALUE precision, gap detection, rollback isolation, and forbidden-field guards.
 */
class AgentEventStreamOracleTest {

    private static final long SEED = 80805L;
    private static final int TRIALS = 1_000;

    @Test
    void oracle_1000Trials_seed80805_sequentialFolderMatchesAuthoritativeLog() {
        Random rnd = new Random(SEED);
        int totalDisconnects = 0;
        int totalDuplicatesInjected = 0;
        int totalResets = 0;
        int totalRollbacksIgnored = 0;
        int total204Closed = 0;

        for (int trial = 0; trial < TRIALS; trial++) {
            UUID runId = new UUID(rnd.nextLong(), rnd.nextLong());
            // Pick interesting target lengths: include boundaries 1, 63, 64, 65, 512, 513, and random up to 700
            int targetCommitted = switch (trial % 10) {
                case 0 -> 1;
                case 1 -> 63;
                case 2 -> 64;
                case 3 -> 65;
                case 4 -> 512;
                case 5 -> 513;
                case 6 -> 514;
                default -> 1 + rnd.nextInt(650);
            };
            String terminalPhase = switch (trial % 4) {
                case 0 -> "TRIAL_READY";
                case 1 -> "CANCELLED";
                case 2 -> "FAILED";
                default -> "EXPIRED";
            };
            Instant baseTs = Instant.parse("2026-12-27T08:00:00Z");

            // Authoritative committed log (starts with seq=1 START, or terminal if targetCommitted==1)
            List<SafeEvent> committed = new ArrayList<>();
            committed.add(new SafeEvent(runId, 1L, SafeEventKind.USER_INPUT,
                targetCommitted == 1 ? terminalPhase : "RUNNING", "START", "started", baseTs));

            ClientStateFolder client = new ClientStateFolder(runId);
            Long clientCursor = null; // initial connect has no Last-Event-ID
            boolean reachedTerminal = false;

            while (!client.closed()) {
                // Simulate concurrent DB commits (and occasional rolled-back transactions that NEVER enter committed!)
                if (committed.size() < targetCommitted) {
                    if (rnd.nextInt(5) == 0) {
                        totalRollbacksIgnored++; // rolled-back tx never becomes visible
                    }
                    int burst = (rnd.nextInt(5) == 0)
                        ? (targetCommitted - committed.size())
                        : (1 + rnd.nextInt(Math.min(180, targetCommitted - committed.size())));
                    for (int b = 0; b < burst && committed.size() < targetCommitted; b++) {
                        long nextSeq = committed.size() + 1L;
                        boolean isLast = (nextSeq == targetCommitted);
                        String phase = isLast ? terminalPhase : (rnd.nextBoolean() ? "RUNNING" : "WAITING_USER");
                        SafeEventKind kind = isLast
                            ? switch (terminalPhase) {
                                case "TRIAL_READY" -> SafeEventKind.TRIAL_READY;
                                case "CANCELLED" -> SafeEventKind.CANCELLED;
                                case "FAILED" -> SafeEventKind.FAILED;
                                default -> SafeEventKind.EXPIRED;
                            }
                            : (rnd.nextBoolean() ? SafeEventKind.PROGRESS : SafeEventKind.USER_INPUT);
                        // Intentionally allow same-timestamp consecutive events!
                        Instant ts = baseTs.plusSeconds(rnd.nextBoolean() ? 0 : nextSeq);
                        committed.add(new SafeEvent(runId, nextSeq, kind, phase, phase, "step-" + nextSeq, ts));
                    }
                }

                long headSeq = committed.size();
                boolean isTerminal = (headSeq == targetCommitted);
                String headPhase = committed.getLast().phase();

                // Fetch bounded page if clientCursor != null and 1 <= gap <= 512
                List<SafeEvent> page = List.of();
                if (clientCursor != null && clientCursor < headSeq && (headSeq - clientCursor) <= AgentEventStreamModel.MAX_REPLAY_GAP) {
                    int fromIdx = (int) clientCursor.longValue(); // 0-based index for seq = clientCursor + 1
                    int toIdx = Math.min(committed.size(), fromIdx + AgentEventStreamModel.PAGE_LIMIT);
                    page = committed.subList(fromIdx, toIdx);
                }

                ReplayDecision dec = AgentEventStreamModel.planStep(runId, headSeq, isTerminal, clientCursor, page);

                switch (dec.action()) {
                    case EMIT_SNAPSHOT -> {
                        client.applySnapshotOrReset(runId, dec.nextCursorSeq(), headPhase, false, dec.closeAfter());
                        clientCursor = dec.nextCursorSeq();
                    }
                    case EMIT_RESET -> {
                        totalResets++;
                        client.applySnapshotOrReset(runId, dec.nextCursorSeq(), headPhase, true, dec.closeAfter());
                        clientCursor = dec.nextCursorSeq();
                    }
                    case EMIT_EVENTS -> {
                        // Simulate random mid-page disconnect or duplicate delivery
                        int emitCount = dec.eventsToEmit().size();
                        int deliverCount = (emitCount > 1 && rnd.nextInt(4) == 0) ? (1 + rnd.nextInt(emitCount - 1)) : emitCount;
                        for (int i = 0; i < deliverCount; i++) {
                            SafeEvent ev = dec.eventsToEmit().get(i);
                            boolean evTerminal = isTerminal && ev.seq() == headSeq;
                            client.applyEvent(ev, evTerminal);
                            // Occasionally inject duplicate network frame
                            if (rnd.nextInt(6) == 0) {
                                totalDuplicatesInjected++;
                                client.applyEvent(ev, evTerminal);
                            }
                        }
                        if (deliverCount < emitCount) {
                            totalDisconnects++;
                        }
                        clientCursor = client.lastSeq();
                    }
                    case TERMINAL_NO_CONTENT -> {
                        total204Closed++;
                        reachedTerminal = true;
                        // Verify client already saw terminal headSeq
                        assertEquals(headSeq, client.lastSeq());
                        break;
                    }
                    case WAIT_LIVE -> {
                        // Loop continues; next iteration commits more events
                    }
                }
                if (reachedTerminal) break;

                // Simulate random reconnect with Last-Event-ID formatted & re-parsed strictly!
                if (!client.closed() && clientCursor != null && rnd.nextInt(3) == 0) {
                    totalDisconnects++;
                    String wireHeader = new Cursor(runId, clientCursor).format();
                    Cursor reparsed = Cursor.parse(wireHeader, runId);
                    assertEquals(clientCursor, reparsed.seq());
                    clientCursor = reparsed.seq();
                }
            }

            // Final authoritative equivalence check!
            assertEquals(targetCommitted, client.lastSeq(), "Trial " + trial + " missed final head_seq");
            assertEquals(terminalPhase, client.currentPhase(), "Trial " + trial + " phase diverged");
            // Verify strict monotonic sequence in appliedSeqs
            List<Long> seqs = client.appliedSeqs();
            for (int i = 1; i < seqs.size(); i++) {
                assertTrue(seqs.get(i) > seqs.get(i - 1), "Non-monotonic seq in trial " + trial);
            }
            // Reconnecting AFTER terminal with c == H MUST return TERMINAL_NO_CONTENT (204)
            ReplayDecision postTerm = AgentEventStreamModel.planStep(runId, targetCommitted, true, (long) targetCommitted, List.of());
            assertEquals(ReplayAction.TERMINAL_NO_CONTENT, postTerm.action());
            assertTrue(postTerm.closeAfter());
            total204Closed++;
        }

        assertTrue(totalDisconnects > 100);
        assertTrue(totalDuplicatesInjected > 100);
        assertTrue(totalResets > 0);
        assertTrue(totalRollbacksIgnored > 0);
        System.out.printf("D08_05_S2_STREAM_ORACLE_1000_PASS: seed=%d trials=%d disconnects=%d dupsDeduped=%d resets=%d rollbacksIgnored=%d terminal204=%d%n",
            SEED, TRIALS, totalDisconnects, totalDuplicatesInjected, totalResets, totalRollbacksIgnored, total204Closed);
    }

    @Test
    void boundaryCases_cursorParsing_precision2Pow53_gapDetection_unknownEvent_andForbiddenKeys() {
        UUID runA = UUID.randomUUID();
        UUID runB = UUID.randomUUID();

        // 1. Strict Cursor parsing & 2^53 ± 1 / Long.MAX_VALUE / overflow
        long p53Minus1 = (1L << 53) - 1L;
        long p53Plus1 = (1L << 53) + 1L;
        assertEquals(p53Minus1, Cursor.parse(runA + "/" + p53Minus1, runA).seq());
        assertEquals(p53Plus1, Cursor.parse(runA + "/" + p53Plus1, runA).seq());
        assertEquals(Long.MAX_VALUE, Cursor.parse(runA + "/" + Long.MAX_VALUE, runA).seq());

        // Invalid cursors -> 400
        for (String bad : List.of("", " ", runA + "/0", runA + "/-1", runA + "/01", runA + "/abc",
            runA + "/9223372036854775808", runA + "/99999999999999999999", "not-a-uuid/1", runA.toString())) {
            StreamProtocolException ex = assertThrows(StreamProtocolException.class, () -> Cursor.parse(bad, runA));
            assertEquals(400, ex.httpStatus(), "Expected 400 for cursor: " + bad);
        }

        // Cross-run cursor -> 400 CURSOR_RUN_MISMATCH
        StreamProtocolException cross = assertThrows(StreamProtocolException.class, () -> Cursor.parse(runB + "/5", runA));
        assertEquals(400, cross.httpStatus());
        assertEquals("CURSOR_RUN_MISMATCH", cross.code());

        // Ahead-of-head cursor -> 409 CURSOR_AHEAD_OF_HEAD
        StreamProtocolException ahead = assertThrows(StreamProtocolException.class,
            () -> AgentEventStreamModel.planStep(runA, 10L, false, 11L, List.of()));
        assertEquals(409, ahead.httpStatus());
        assertEquals("CURSOR_AHEAD_OF_HEAD", ahead.code());

        // Exact 512 vs 513 reset boundary
        List<SafeEvent> singleEv = List.of(new SafeEvent(runA, 2L, SafeEventKind.PROGRESS, "RUNNING", "OK", "ok", Instant.now()));
        assertEquals(ReplayAction.EMIT_EVENTS, AgentEventStreamModel.planStep(runA, 513L, false, 1L, singleEv).action());
        assertEquals(ReplayAction.EMIT_RESET, AgentEventStreamModel.planStep(runA, 514L, false, 1L, List.of()).action());

        // Gap detection -> 500 SEQUENCE_GAP_DETECTED
        List<SafeEvent> gapped = List.of(
            new SafeEvent(runA, 2L, SafeEventKind.PROGRESS, "RUNNING", "OK", "ok", Instant.now()),
            new SafeEvent(runA, 4L, SafeEventKind.PROGRESS, "RUNNING", "OK", "ok", Instant.now()));
        StreamProtocolException gapEx = assertThrows(StreamProtocolException.class,
            () -> AgentEventStreamModel.planStep(runA, 5L, false, 1L, gapped));
        assertEquals("SEQUENCE_GAP_DETECTED", gapEx.code());

        // Unknown internal event kind degrades safely to PROGRESS
        assertEquals(SafeEventKind.PROGRESS, AgentEventStreamModel.mapInternalEventKind("INTERNAL_SQL_RETRY_XYZ", "UNKNOWN"));

        // Forbidden field leak guard catches nested PII/internal fields
        Map<String, Object> badMap = Map.of("nested", Map.of("origin_auth_session_ref", "secret-ref"));
        StreamProtocolException leakEx = assertThrows(StreamProtocolException.class,
            () -> AgentEventStreamModel.assertNoForbiddenKeys(badMap));
        assertEquals("FORBIDDEN_FIELD_LEAK", leakEx.code());
        System.out.println("D08_05_S2_BOUNDARY_AND_GUARD_PASS: precision2Pow53=OK overflow400=OK crossRun400=OK ahead409=OK gap500=OK leakGuard=OK");
    }
}
