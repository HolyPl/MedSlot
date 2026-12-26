package com.medslot.domain.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.agent.ConflictDiagnosticsAndWhatIf.*;
import com.medslot.domain.agent.ConstraintCompiler.*;
import com.medslot.domain.agent.ConstraintIr.*;
import com.medslot.domain.agent.ConstraintPatchEngine.*;
import com.medslot.domain.availability.TimeInterval;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * D-M08-02 §1 Red-Baseline & Verification Suite for the 5 D-M08-01 review findings:
 * 1. Confirmation provenance: Proposal ADD/REPLACE MUST NOT self-mint USER_CONFIRMED;
 *    CONFIRM without host ConfirmedAction MUST return CONFIRMATION_REQUIRED;
 *    retried confirmation on same patchId MUST NOT be permanently stuck on CONFIRMATION_REQUIRED replay.
 * 2. Alternative branch application MUST NOT delete shared constraints of the same type across items
 *    (e.g. shared REQUIRED_EQUIPMENT or non-overridden item windows when switching to alt0).
 * 3. Tightening check MUST verify item scope + type + value domain.
 * 4. Shared negotiation budget MUST be respected across repeated tool evaluations.
 */
class M08S1ReviewRedTest {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String POLICY = "a".repeat(64);
    private static final Instant ANCHOR = ZonedDateTime.of(2030, 4, 1, 16, 0, 0, 0, SHANGHAI).toInstant();
    private static final SourceRef REF1 = new SourceRef("turn-1", 0, 4, "明天上午");

    @Test
    void s1_1_proposalCannotSelfConfirm_andConfirmOpRequiresHostConfirmedAction_andRetryWorks() {
        Instant t1000 = ZonedDateTime.of(2030, 4, 2, 10, 0, 0, 0, SHANGHAI).toInstant();
        ConstraintSet base = ConstraintSet.initial("s1-conf", "o1", 1L, Set.of("i1", "i2"), POLICY, SHANGHAI, ANCHOR);
        IdempotencyLedger ledger = new IdempotencyLedger();

        // 1a. ADD without host ConfirmedAction MUST create USER_DRAFT (NOT USER_CONFIRMED!)
        PatchRequest addReq = new PatchRequest("p-add", 1L, base.canonicalDigest(),
            List.of(PatchOp.add(ConstraintType.LATEST_FINISH, Set.of("i1", "i2"),
                ConstraintValue.ofInstant(t1000, true), Strength.PENDING, RelaxationPolicy.USER_CONFIRM_REQUIRED)),
            REF1, null);
        PatchResult rAdd = ConstraintPatchEngine.apply("actorA", "sess1", base, addReq, ledger);
        assertEquals(PatchStatus.APPLIED, rAdd.status());
        assertEquals(Source.USER_DRAFT, rAdd.resultingSet().constraints().getFirst().source(),
            "Proposal ADD must produce USER_DRAFT");

        // 1b. CONFIRM without host ConfirmedAction MUST return CONFIRMATION_REQUIRED (NOT APPLIED!)
        ConstraintSet v2 = rAdd.resultingSet();
        PatchRequest fakeConfirm = new PatchRequest("p-conf", v2.version(), v2.canonicalDigest(),
            List.of(PatchOp.confirm("c1")), REF1, null);
        PatchResult rFake = ConstraintPatchEngine.apply("actorA", "sess1", v2, fakeConfirm, ledger);
        assertEquals(PatchStatus.CONFIRMATION_REQUIRED, rFake.status(),
            "S1-1 VIOLATION: CONFIRM op without host ConfirmedAction MUST return CONFIRMATION_REQUIRED!");

        // 1c. Retrying the SAME patchId WITH valid host ConfirmedAction MUST SUCCEED (never permanently cached as CONFIRMATION_REQUIRED!)
        ConfirmedAction hostConf = new ConfirmedAction("actorA", v2.setId(), v2.version(),
            v2.canonicalDigest(), fakeConfirm.patchDigest(), "primary");
        PatchRequest realConfirm = new PatchRequest("p-conf", v2.version(), v2.canonicalDigest(),
            List.of(PatchOp.confirm("c1")), REF1, hostConf);
        PatchResult rReal = ConstraintPatchEngine.apply("actorA", "sess1", v2, realConfirm, ledger);
        assertEquals(PatchStatus.APPLIED, rReal.status(),
            "S1-1 VIOLATION: Retrying same patchId with host ConfirmedAction must succeed!");
        assertEquals(Source.USER_CONFIRMED, rReal.resultingSet().constraints().getFirst().source());
    }

    @Test
    void s1_3_alternativeBranchMustNotDeleteSharedConstraintsOfSameType() {
        // Primary: c1 = ALLOWED_WINDOWS on i1 (tomorrow 09:00-10:00), c2 = ALLOWED_WINDOWS on i2 (shared all-day),
        //          c3 = REQUIRED_EQUIPMENT eq1 (shared!)
        // Alternative alt0 explicitly replaces ONLY c1 (tomorrow -> day-after-tomorrow 15:00-17:00), MUST keep c2 & c3!
        Instant d1s = ZonedDateTime.of(2030, 4, 2, 9, 0, 0, 0, SHANGHAI).toInstant();
        Instant d1e = ZonedDateTime.of(2030, 4, 2, 10, 0, 0, 0, SHANGHAI).toInstant();
        Instant d2s = ZonedDateTime.of(2030, 4, 3, 15, 0, 0, 0, SHANGHAI).toInstant();
        Instant d2e = ZonedDateTime.of(2030, 4, 3, 17, 0, 0, 0, SHANGHAI).toInstant();
        Instant allEnd = ZonedDateTime.of(2030, 4, 4, 0, 0, 0, 0, SHANGHAI).toInstant();

        ConstraintEntry c1 = new ConstraintEntry("c1", ConstraintType.ALLOWED_WINDOWS, Set.of("i1"),
            ConstraintValue.ofWindows(List.of(new TimeInterval(d1s, d1e))),
            Strength.HARD, Source.USER_CONFIRMED, REF1, Scope.CURRENT_RUN, 1, Status.ACTIVE, RelaxationPolicy.DISCUSSABLE);
        ConstraintEntry c2 = new ConstraintEntry("c2", ConstraintType.ALLOWED_WINDOWS, Set.of("i2"),
            ConstraintValue.ofWindows(List.of(new TimeInterval(d1s, allEnd))),
            Strength.HARD, Source.USER_CONFIRMED, REF1, Scope.CURRENT_RUN, 1, Status.ACTIVE, RelaxationPolicy.USER_CONFIRM_REQUIRED);
        ConstraintEntry c3 = new ConstraintEntry("c3", ConstraintType.REQUIRED_EQUIPMENT, Set.of("i1", "i2"),
            ConstraintValue.ofResources(Set.of("eq1")),
            Strength.HARD, Source.USER_CONFIRMED, REF1, Scope.CURRENT_RUN, 1, Status.ACTIVE, RelaxationPolicy.USER_CONFIRM_REQUIRED);

        ConstraintEntry altC = new ConstraintEntry("c90", ConstraintType.ALLOWED_WINDOWS, Set.of("i1"),
            ConstraintValue.ofWindows(List.of(new TimeInterval(d2s, d2e))),
            Strength.HARD, Source.USER_DRAFT, REF1, Scope.CURRENT_RUN, 1, Status.ACTIVE, RelaxationPolicy.USER_CONFIRM_REQUIRED);
        OrderedAlternative alt0 = new OrderedAlternative("alt0", 0, "后天下午三点以后", List.of(altC), true);

        ConstraintSet set = new ConstraintSet(ConstraintIr.SCHEMA_VERSION, "s1-alt", 1L, "o1", 1L,
            Set.of("i1", "i2"), POLICY, SHANGHAI, ANCHOR, List.of(c1, c2, c3), List.of(alt0), Set.of(), List.of());

        List<ConstraintSet> evaluatedSets = new ArrayList<>();
        BranchEvaluator spyEval = (cs, br) -> {
            evaluatedSets.add(cs);
            // Only c1 (tomorrow 09:00-10:00) is infeasible; H alone and alt0 (c90) are feasible!
            boolean hasC1 = cs.constraints().stream().anyMatch(c -> "c1".equals(c.id()));
            if (hasC1) {
                return new BranchEvalOutcome(EvalStatus.PROVEN_INFEASIBLE, ProofScope.EXACT_DOMAIN, false, "NO_SLOT", List.of(), null);
            }
            boolean hasC90 = cs.constraints().stream().anyMatch(c -> "c90".equals(c.id()));
            if (hasC90) {
                boolean keptC2 = cs.constraints().stream().anyMatch(c -> "c2".equals(c.id()));
                boolean keptC3 = cs.constraints().stream().anyMatch(c -> "c3".equals(c.id()));
                assertTrue(keptC2, "S1-3 VIOLATION: Alternative branch deleted unrelated ALLOWED_WINDOWS c2 by type!");
                assertTrue(keptC3, "S1-3 VIOLATION: Alternative branch lost shared REQUIRED_EQUIPMENT c3!");
            }
            Map<String, CandidateSlot> slots = Map.of(
                "i1", new CandidateSlot("i1", d2s, d2s.plusSeconds(1800), Set.of("eq1"), Set.of("st1")),
                "i2", new CandidateSlot("i2", d2s.plusSeconds(2400), d2s.plusSeconds(4200), Set.of("eq1"), Set.of("st1")));
            return new BranchEvalOutcome(EvalStatus.FEASIBLE, ProofScope.EXACT_DOMAIN, false, "OK",
                List.of(new VerifiedWitnessView("cand-1", "dom-alt", "snap-1", slots, 0L, Map.of())), null);
        };

        DiagnosisResult diag = ConflictDiagnosticsAndWhatIf.diagnoseAndSuggest(
            set, "facts-alt", SHANGHAI, spyEval, NegotiationBudget.defaults());
        assertEquals(1, diag.counterfactuals().size(), "Alternative branch should produce verified counterfactual keeping c2 and c3");
    }
}
