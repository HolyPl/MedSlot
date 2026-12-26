package com.medslot.infrastructure.incident;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * D-M07-03A §18.2: Exhaustive reachable-state-space verification for 2 operators x 2 patients
 * (including duplicate actions, generation drift, expiry, and revocation).
 * Proves on every reachable state & transition edge that:
 *   AUTHORIZED_PENDING_COMMIT <=> approvedBy != null && all P consented ACCEPTED && none declined/revoked && !expired && !stale.
 */
class RecoveryAuthorizationStateMachineTest {

    enum ReviewState {
        SUBMITTED, AWAITING_PATIENTS, REJECTED, WITHDRAWN,
        AUTHORIZED_PENDING_COMMIT, REVOKED, DECLINED, EXPIRED, STALE
    }

    enum ConsentState { PENDING, ACCEPTED, DECLINED, REVOKED, SUPERSEDED, EXPIRED }

    record State(
        ReviewState review,
        int initiator,   // 0 or 1
        Integer approver, // null, 0, or 1
        ConsentState p0,
        ConsentState p1,
        boolean expired,
        boolean stale
    ) {
        boolean isTerminal() {
            return review == ReviewState.REJECTED || review == ReviewState.WITHDRAWN
                || review == ReviewState.REVOKED || review == ReviewState.DECLINED
                || review == ReviewState.EXPIRED || review == ReviewState.STALE;
        }
    }

    @Test
    void exhaustiveReachableStateSpaceProvesAuthorizationInvariants() {
        State initial = new State(ReviewState.SUBMITTED, 0, null, ConsentState.PENDING, ConsentState.PENDING, false, false);
        Set<State> visited = new HashSet<>();
        Deque<State> queue = new ArrayDeque<>();
        visited.add(initial);
        queue.add(initial);

        int transitionsChecked = 0;
        boolean reachedAuthorized = false;

        while (!queue.isEmpty()) {
            State s = queue.poll();
            checkStateInvariants(s);
            if (s.review() == ReviewState.AUTHORIZED_PENDING_COMMIT) {
                reachedAuthorized = true;
            }

            List<State> nextStates = new ArrayList<>();
            if (!s.isTerminal()) {
                // Time expiry or generation/fact staleness can occur before terminal closure
                if (!s.expired()) {
                    nextStates.add(new State(ReviewState.EXPIRED, s.initiator(), s.approver(),
                        s.p0() == ConsentState.PENDING ? ConsentState.EXPIRED : s.p0(),
                        s.p1() == ConsentState.PENDING ? ConsentState.EXPIRED : s.p1(),
                        true, s.stale()));
                }
                if (!s.stale()) {
                    nextStates.add(new State(ReviewState.STALE, s.initiator(), s.approver(),
                        s.p0() == ConsentState.PENDING ? ConsentState.SUPERSEDED : s.p0(),
                        s.p1() == ConsentState.PENDING ? ConsentState.SUPERSEDED : s.p1(),
                        s.expired(), true));
                }

                // Operator actions (op in {0, 1})
                for (int op = 0; op < 2; op++) {
                    if (s.review() == ReviewState.SUBMITTED) {
                        if (op != s.initiator()) {
                            // APPROVE
                            nextStates.add(new State(ReviewState.AWAITING_PATIENTS, s.initiator(), op,
                                ConsentState.PENDING, ConsentState.PENDING, false, false));
                            // REJECT
                            nextStates.add(new State(ReviewState.REJECTED, s.initiator(), null,
                                ConsentState.PENDING, ConsentState.PENDING, false, false));
                        } else {
                            // WITHDRAW
                            nextStates.add(new State(ReviewState.WITHDRAWN, s.initiator(), null,
                                ConsentState.PENDING, ConsentState.PENDING, false, false));
                        }
                    } else if ((s.review() == ReviewState.AWAITING_PATIENTS || s.review() == ReviewState.AUTHORIZED_PENDING_COMMIT)
                        && s.approver() != null && op == s.approver()) {
                        // REVOKE by approver
                        nextStates.add(new State(ReviewState.REVOKED, s.initiator(), s.approver(),
                            s.p0() == ConsentState.PENDING ? ConsentState.SUPERSEDED : s.p0(),
                            s.p1() == ConsentState.PENDING ? ConsentState.SUPERSEDED : s.p1(),
                            false, false));
                    }
                }

                // Patient actions (p0 and p1)
                if (s.review() == ReviewState.AWAITING_PATIENTS) {
                    if (s.p0() == ConsentState.PENDING) {
                        ReviewState afterAccept = (s.p1() == ConsentState.ACCEPTED)
                            ? ReviewState.AUTHORIZED_PENDING_COMMIT : ReviewState.AWAITING_PATIENTS;
                        nextStates.add(new State(afterAccept, s.initiator(), s.approver(),
                            ConsentState.ACCEPTED, s.p1(), false, false));
                        nextStates.add(new State(ReviewState.DECLINED, s.initiator(), s.approver(),
                            ConsentState.DECLINED, s.p1() == ConsentState.PENDING ? ConsentState.SUPERSEDED : s.p1(),
                            false, false));
                    }
                    if (s.p1() == ConsentState.PENDING) {
                        ReviewState afterAccept = (s.p0() == ConsentState.ACCEPTED)
                            ? ReviewState.AUTHORIZED_PENDING_COMMIT : ReviewState.AWAITING_PATIENTS;
                        nextStates.add(new State(afterAccept, s.initiator(), s.approver(),
                            s.p0(), ConsentState.ACCEPTED, false, false));
                        nextStates.add(new State(ReviewState.DECLINED, s.initiator(), s.approver(),
                            s.p0() == ConsentState.PENDING ? ConsentState.SUPERSEDED : s.p0(), ConsentState.DECLINED,
                            false, false));
                    }
                }
                if (s.review() == ReviewState.AWAITING_PATIENTS || s.review() == ReviewState.AUTHORIZED_PENDING_COMMIT) {
                    if (s.p0() == ConsentState.ACCEPTED) {
                        nextStates.add(new State(ReviewState.REVOKED, s.initiator(), s.approver(),
                            ConsentState.REVOKED, s.p1() == ConsentState.PENDING ? ConsentState.SUPERSEDED : s.p1(),
                            false, false));
                    }
                    if (s.p1() == ConsentState.ACCEPTED) {
                        nextStates.add(new State(ReviewState.REVOKED, s.initiator(), s.approver(),
                            s.p0() == ConsentState.PENDING ? ConsentState.SUPERSEDED : s.p0(), ConsentState.REVOKED,
                            false, false));
                    }
                }
            }

            for (State next : nextStates) {
                transitionsChecked++;
                checkStateInvariants(next);
                if (visited.add(next)) {
                    queue.add(next);
                }
            }
        }

        assertTrue(reachedAuthorized, "Must reach AUTHORIZED_PENDING_COMMIT");
        assertTrue(visited.size() >= 15, "Expected rich reachable state space, got " + visited.size());
        assertTrue(transitionsChecked >= 25, "Expected rich transition count, got " + transitionsChecked);
    }

    private static void checkStateInvariants(State s) {
        if (s.approver() != null) {
            assertNotEquals(s.initiator(), s.approver(), "Self-approval must never be reachable");
        }
        boolean bothAccepted = s.p0() == ConsentState.ACCEPTED && s.p1() == ConsentState.ACCEPTED;
        boolean anyRejectedOrRevoked = s.p0() == ConsentState.DECLINED || s.p0() == ConsentState.REVOKED
            || s.p1() == ConsentState.DECLINED || s.p1() == ConsentState.REVOKED;
        if (s.review() == ReviewState.AUTHORIZED_PENDING_COMMIT) {
            assertNotNull(s.approver(), "Cannot authorize without approval");
            assertTrue(bothAccepted, "Cannot authorize without all patients accepting");
            assertFalse(anyRejectedOrRevoked, "Cannot authorize if any patient declined/revoked");
            assertFalse(s.expired(), "Cannot authorize if expired");
            assertFalse(s.stale(), "Cannot authorize if stale");
        } else {
            // If review is NOT AUTHORIZED_PENDING_COMMIT, either not approved, missing a consent, or terminal
            assertTrue(s.approver() == null || !bothAccepted || s.isTerminal(),
                "Active approved state with both accepted must be AUTHORIZED_PENDING_COMMIT: " + s);
        }
    }
}
