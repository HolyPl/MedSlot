package com.medslot.domain.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.AgentRunStateMachine.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * D-M08-02 §2: Pure in-memory AgentRun state machine, pause/resume, irreversible terminals,
 * attempt-signature STOP_NO_PROGRESS, checkpoint chain integrity, and operationKey stability tests.
 */
class AgentRunStateMachineTest {

    private static TrustedContextKey sampleKey() {
        return new TrustedContextKey(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID());
    }

    @Test
    void happyPath_waitingUser_pauseResume_cancel_andTerminalImmutability() {
        var key = sampleKey();
        RunSnapshot s1 = AgentRunStateMachine.initial(key, 1L, "a".repeat(64), "b".repeat(64));
        assertEquals(Phase.CREATED, s1.phase());
        assertEquals(1L, s1.seq());

        // Illegal jump CREATED -> TRIAL_READY rejected
        var illegal = AgentRunStateMachine.validateAndApply(s1, new ProposedTransition(
            Phase.TRIAL_READY, null, 1L, s1.irDigest(), s1.factsDigest(), null, true, s1.budget(), "SKIP"));
        assertFalse(illegal.valid());
        assertTrue(illegal.errorCode().startsWith("ILLEGAL_PHASE_TRANSITION"));

        // CREATED -> RUNNING -> WAITING_TOOL -> VERIFYING -> WAITING_USER
        RunSnapshot s2 = AgentRunStateMachine.validateAndApply(s1, new ProposedTransition(
            Phase.RUNNING, null, 1L, s1.irDigest(), s1.factsDigest(), null, true, s1.budget(), "START")).nextSnapshot();
        RunSnapshot s3 = AgentRunStateMachine.validateAndApply(s2, new ProposedTransition(
            Phase.WAITING_TOOL, null, 2L, "c".repeat(64), s2.factsDigest(), null, true, s2.budget().reserveSolve(false, false), "TOOL")).nextSnapshot();
        RunSnapshot s4 = AgentRunStateMachine.validateAndApply(s3, new ProposedTransition(
            Phase.VERIFYING, null, 2L, s3.irDigest(), s3.factsDigest(), null, true, s3.budget(), "VERIFY")).nextSnapshot();
        RunSnapshot s5 = AgentRunStateMachine.validateAndApply(s4, new ProposedTransition(
            Phase.WAITING_USER, null, 2L, s4.irDigest(), s4.factsDigest(), null, true, s4.budget(), "ASK_CONFIRM")).nextSnapshot();
        assertEquals(5L, s5.seq());
        assertEquals(s4.stateDigest(), s5.previousDigest());

        // PAUSE from WAITING_USER preserves resumeFrom=WAITING_USER
        RunSnapshot s6 = AgentRunStateMachine.validateAndApply(s5, new ProposedTransition(
            Phase.SUSPENDED, Phase.WAITING_USER, 2L, s5.irDigest(), s5.factsDigest(), null, false, s5.budget(), "PAUSE")).nextSnapshot();
        assertEquals(Phase.SUSPENDED, s6.phase());
        assertEquals(Phase.WAITING_USER, s6.resumeFrom());

        // RESUME back to WAITING_USER -> RUNNING -> TRIAL_READY (terminal)
        RunSnapshot s7 = AgentRunStateMachine.validateAndApply(s6, new ProposedTransition(
            Phase.WAITING_USER, null, 2L, s6.irDigest(), s6.factsDigest(), null, true, s6.budget(), "RESUME")).nextSnapshot();
        RunSnapshot s8 = AgentRunStateMachine.validateAndApply(s7, new ProposedTransition(
            Phase.RUNNING, null, 3L, "d".repeat(64), s7.factsDigest(), null, true, s7.budget().withTurnIncrement(), "DECIDE")).nextSnapshot();
        RunSnapshot s9 = AgentRunStateMachine.validateAndApply(s8, new ProposedTransition(
            Phase.TRIAL_READY, null, 3L, s8.irDigest(), s8.factsDigest(), null, true, s8.budget(), "READY")).nextSnapshot();
        assertTrue(s9.phase().isTerminal());

        // Terminal phase CANNOT transition to anything (even CANCELLED or RUNNING!)
        var afterTerm = AgentRunStateMachine.validateAndApply(s9, new ProposedTransition(
            Phase.CANCELLED, null, 3L, s9.irDigest(), s9.factsDigest(), null, false, s9.budget(), "CANCEL"));
        assertFalse(afterTerm.valid());
        assertTrue(afterTerm.errorCode().startsWith("TERMINAL_PHASE_IMMUTABLE"));
    }

    @Test
    void noProgressAttemptSignatureStopsAfterTwoRepeats_andOperationKeyStable() {
        var key = sampleKey();
        RunSnapshot s1 = AgentRunStateMachine.initial(key, 1L, "a".repeat(64), "b".repeat(64));
        RunSnapshot s2 = AgentRunStateMachine.validateAndApply(s1, new ProposedTransition(
            Phase.RUNNING, null, 1L, s1.irDigest(), s1.factsDigest(), null, true, s1.budget(), "GO")).nextSnapshot();
        AttemptSignature sig = new AttemptSignature("b".repeat(64), "a".repeat(64), "primary", "evaluate_read_only");

        RunSnapshot s3 = AgentRunStateMachine.validateAndApply(s2, new ProposedTransition(
            Phase.WAITING_USER, null, 1L, s2.irDigest(), s2.factsDigest(), sig, false, s2.budget(), "TRY1")).nextSnapshot();
        RunSnapshot s4 = AgentRunStateMachine.validateAndApply(s3, new ProposedTransition(
            Phase.RUNNING, null, 1L, s3.irDigest(), s3.factsDigest(), sig, false, s3.budget(), "TRY2")).nextSnapshot();
        assertEquals(1, s4.budget().consecutiveNoProgress());

        // Second consecutive repeat with no progress -> STOP_NO_PROGRESS
        RunSnapshot s5 = AgentRunStateMachine.validateAndApply(s4, new ProposedTransition(
            Phase.WAITING_USER, null, 1L, s4.irDigest(), s4.factsDigest(), sig, false, s4.budget(), "TRY3")).nextSnapshot();
        assertEquals(Phase.STOP_NO_PROGRESS, s5.phase());
        assertTrue(s5.phase().isTerminal());

        // OperationKey is independent of worker/fence/attempt
        String actId = AgentRunStateMachine.canonicalActionId(key.runId(), 1, 1, "primary");
        String opKey1 = AgentRunStateMachine.computeOperationKey(key.tenantId(), key.runId(), actId);
        String opKey2 = AgentRunStateMachine.computeOperationKey(key.tenantId(), key.runId(), actId);
        assertEquals(opKey1, opKey2);
        assertEquals(64, opKey1.length());
    }
}
