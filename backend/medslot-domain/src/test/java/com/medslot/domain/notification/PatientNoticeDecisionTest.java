package com.medslot.domain.notification;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.medslot.domain.notification.PatientNoticeDecision.*;

class PatientNoticeDecisionTest {
    private final Instant now = Instant.parse("2026-12-28T08:00:00Z");

    @Test void lateSourcesResolveToCurrentFactAndSuppressDuplicates() {
        var current = new Fact("cancel-change-3", null);
        assertEquals(Action.DELIVER, decide(true, true, current, null, now).action());
        for (String ignoredSource : new String[]{"v2", "v3", "v1", "v3"}) {
            assertEquals(Action.SUPPRESS, decide(true, true, current, "cancel-change-3", now).action(), ignoredSource);
        }
    }
    @Test void deliveredOldFactGetsOneCorrectionAndReturnToEarlierContentIsAllowed() {
        assertEquals(Action.CORRECT, decide(true, true, new Fact("change-B", null), "confirm-A", now).action());
        assertEquals(Action.CORRECT, decide(true, true, new Fact("change-A-again", null), "change-B", now).action());
    }
    @Test void invitationAtExactDeadlineCannotBeDelivered() {
        assertEquals(Reason.EXPIRED, decide(true, true, new Fact("offer-1", now), null, now).reason());
        assertEquals(Action.DELIVER, decide(true, true, new Fact("offer-1", now.plusNanos(1000)), null, now).action());
    }
    @Test void invalidAuthorityAndTemporaryFailureCannotBecomePatientMessages() {
        assertEquals(Action.DEAD, decide(false, true, null, null, now).action());
        assertEquals(Action.RETRY, decide(true, false, null, null, now).action());
        assertEquals(Reason.SUPERSEDED, decide(true, true, null, null, now).reason());
    }
}
