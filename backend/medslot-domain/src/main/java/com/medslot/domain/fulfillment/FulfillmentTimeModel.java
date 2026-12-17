package com.medslot.domain.fulfillment;

import com.medslot.domain.availability.TimeInterval;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Pure domain time model for Module 6 onsite fulfillment, independent fixed buffer absorption,
 * overrun extension intervals, attendance evaluation, and combined appointment progress (D-M06-01 §2, §4, §5).
 *
 * Key invariants:
 * - Cleanup tail {@code c} is mandatory physical/safety protection and NEVER consumed as buffer.
 * - Independent fixed buffer {@code b >= 0} is reserved only in planned span {@code [s - p, s + d + c + b)}.
 * - For each subject {@code j} with current occupied upper bound {@code Uj} and cleanup {@code cj}:
 *   {@code Bj = Uj - cj}, {@code B = min_j Bj}, extension {@code xj = max(0, P - Bj)}.
 *   When {@code P + cj <= Uj}, delay is fully absorbed by fixed buffer; when {@code P + cj > Uj},
 *   the exact half-open downstream impact extension is {@code [Uj, P + cj)}.
 * - Microsecond precision; negative elapsed/actual duration is NEVER silently clamped to 0.
 */
public final class FulfillmentTimeModel {
    private FulfillmentTimeModel() {}

    public record SubjectBound(String subjectKind, UUID subjectId, Instant occupiedUpper, int cleanupSeconds) {
        public SubjectBound {
            Objects.requireNonNull(subjectKind, "subjectKind");
            Objects.requireNonNull(subjectId, "subjectId");
            Objects.requireNonNull(occupiedUpper, "occupiedUpper");
            if (cleanupSeconds < 0) throw new IllegalArgumentException("cleanupSeconds must be >= 0");
            occupiedUpper = truncMicros(occupiedUpper);
        }

        /** {@code Bj = Uj - cj}: latest service end for subject j before cleanup tail exceeds Uj. */
        public Instant latestServiceEnd() {
            return occupiedUpper.minusSeconds(cleanupSeconds);
        }
    }

    public record SubjectExtension(
        String subjectKind,
        UUID subjectId,
        Instant occupiedUpper,
        int cleanupSeconds,
        Instant subjectLatestServiceEnd,
        long extensionMicros,
        TimeInterval extensionInterval
    ) {}

    public record TimeDerivation(
        Instant plannedStart,
        Instant plannedEnd,
        Instant expectedStart,
        Instant expectedEnd,
        Instant latestAllowedEnd,
        long predictedOverrunMicros,
        long absorbableBufferMicros,
        Long actualDurationMicros,
        Long elapsedMicros,
        boolean prereqBlocked,
        boolean exceedsBuffer,
        List<SubjectExtension> extensions
    ) {}

    public enum AttendanceStatus {
        UNCONFIGURED,
        PENDING_CHECK_IN,
        ON_TIME,
        LATE,
        NO_SHOW_REVIEW_REQUIRED
    }

    public enum CombinedProgressStatus {
        ALL_CANCELLED,
        FULLY_COMPLETED,
        PARTIALLY_COMPLETED_REMAINING_CANCELLED,
        IN_SERVICE,
        CHECKED_IN_WAITING,
        SCHEDULED_PENDING
    }

    public record CombinedProgress(
        int totalTasks,
        int completedTasks,
        int cancelledTasks,
        int pendingTasks,
        int inServiceTasks,
        int waitingTasks,
        CombinedProgressStatus status
    ) {}

    public static Instant truncMicros(Instant t) {
        return t == null ? null : t.truncatedTo(ChronoUnit.MICROS);
    }

    public static long microsBetween(Instant a, Instant b) {
        Duration d = Duration.between(truncMicros(a), truncMicros(b));
        return Math.addExact(Math.multiplyExact(d.getSeconds(), 1_000_000L), d.getNano() / 1_000L);
    }

    /**
     * Derives expected start/end, latest allowed end {@code B = min Bj}, predicted overrun,
     * per-subject buffer absorption and exact half-open extension intervals {@code [Uj, P + cj)}.
     */
    public static TimeDerivation derive(
        Instant plannedStart,
        int durationSeconds,
        Instant checkedInAt,
        Instant startedAt,
        Instant endedAt,
        Instant prereqReadyAt,
        boolean prereqBlocked,
        Instant asOf,
        List<SubjectBound> subjectBounds
    ) {
        Objects.requireNonNull(plannedStart, "plannedStart");
        Objects.requireNonNull(asOf, "asOf");
        if (durationSeconds <= 0) throw new IllegalArgumentException("durationSeconds must be > 0");
        if (subjectBounds == null || subjectBounds.isEmpty()) {
            throw new IllegalArgumentException("subjectBounds must not be empty");
        }

        Instant s = truncMicros(plannedStart);
        Instant e = s.plusSeconds(durationSeconds);
        Instant now = truncMicros(asOf);
        Instant ci = truncMicros(checkedInAt);
        Instant st = truncMicros(startedAt);
        Instant en = truncMicros(endedAt);
        Instant pr = truncMicros(prereqReadyAt);

        // B = min_j (Uj - cj)
        Instant latestAllowedEnd = null;
        for (SubjectBound sb : subjectBounds) {
            Instant bj = sb.latestServiceEnd();
            if (latestAllowedEnd == null || bj.isBefore(latestAllowedEnd)) {
                latestAllowedEnd = bj;
            }
        }
        long absorbableBufferMicros = Math.max(0L, microsBetween(e, latestAllowedEnd));

        Long actualDurationMicros = null;
        Long elapsedMicros = null;
        if (st != null && en != null) {
            long dur = microsBetween(st, en);
            if (dur <= 0) {
                throw new IllegalStateException("endedAt " + en + " must be strictly after startedAt " + st);
            }
            actualDurationMicros = dur;
        } else if (st != null) {
            long el = microsBetween(st, now);
            if (el < 0) {
                throw new IllegalStateException("asOf " + now + " is before startedAt " + st);
            }
            elapsedMicros = el;
        }

        Instant expectedStart;
        Instant expectedEnd;
        if (st != null) {
            expectedStart = st;
            if (en != null) {
                expectedEnd = en;
            } else {
                Instant nominalEnd = st.plusSeconds(durationSeconds);
                expectedEnd = nominalEnd.isAfter(now) ? nominalEnd : now;
            }
        } else if (prereqBlocked) {
            expectedStart = null;
            expectedEnd = null;
        } else {
            Instant es = s;
            if (ci != null && ci.isAfter(es)) es = ci;
            if (pr != null && pr.isAfter(es)) es = pr;
            expectedStart = es;
            Instant earliestStart = es.isAfter(now) ? es : now;
            expectedEnd = earliestStart.plusSeconds(durationSeconds);
        }

        long predictedOverrunMicros = 0L;
        var extensions = new ArrayList<SubjectExtension>();
        if (expectedEnd != null) {
            predictedOverrunMicros = Math.max(0L, microsBetween(e, expectedEnd));
            for (SubjectBound sb : subjectBounds) {
                Instant bj = sb.latestServiceEnd();
                Instant protectedEnd = expectedEnd.plusSeconds(sb.cleanupSeconds());
                if (protectedEnd.isAfter(sb.occupiedUpper())) {
                    long extMicros = microsBetween(bj, expectedEnd);
                    extensions.add(new SubjectExtension(
                        sb.subjectKind(), sb.subjectId(), sb.occupiedUpper(), sb.cleanupSeconds(),
                        bj, extMicros, new TimeInterval(sb.occupiedUpper(), protectedEnd)));
                }
            }
        }

        return new TimeDerivation(
            s, e, expectedStart, expectedEnd, latestAllowedEnd,
            predictedOverrunMicros, absorbableBufferMicros,
            actualDurationMicros, elapsedMicros,
            prereqBlocked && st == null,
            !extensions.isEmpty(),
            List.copyOf(extensions));
    }

    /**
     * Evaluates attendance status using reviewed institutional demo rules (D-M06-01 §5):
     * - Unreviewed/missing policy -> UNCONFIGURED (never inferred).
     * - Once checked in -> ON_TIME or LATE (never NO_SHOW_REVIEW_REQUIRED).
     * - Not checked in -> NO_SHOW_REVIEW_REQUIRED iff asOf >= plannedStart + noShowReviewSeconds (never auto-cancels).
     */
    public static AttendanceStatus evaluateAttendance(
        Instant plannedStart,
        Instant checkedInAt,
        Instant asOf,
        boolean policyReviewed,
        int lateGraceSeconds,
        int noShowReviewSeconds
    ) {
        if (!policyReviewed) return AttendanceStatus.UNCONFIGURED;
        Objects.requireNonNull(plannedStart, "plannedStart");
        Objects.requireNonNull(asOf, "asOf");
        if (lateGraceSeconds < 0 || noShowReviewSeconds < lateGraceSeconds) {
            throw new IllegalArgumentException("invalid attendance thresholds");
        }
        Instant s = truncMicros(plannedStart);
        if (checkedInAt != null) {
            Instant ci = truncMicros(checkedInAt);
            return ci.isAfter(s.plusSeconds(lateGraceSeconds))
                ? AttendanceStatus.LATE
                : AttendanceStatus.ON_TIME;
        }
        Instant now = truncMicros(asOf);
        return !now.isBefore(s.plusSeconds(noShowReviewSeconds))
            ? AttendanceStatus.NO_SHOW_REVIEW_REQUIRED
            : AttendanceStatus.PENDING_CHECK_IN;
    }

    /**
     * Derives combined appointment progress strictly distinguishing full completion (C == N)
     * from partial completion with remaining cancelled (0 < C < N, U == 0) (D-M06-01 §2).
     */
    public static CombinedProgress deriveCombinedProgress(
        int totalTasks, int completedTasks, int cancelledTasks, int inServiceTasks, int waitingTasks
    ) {
        if (totalTasks < 0 || completedTasks < 0 || cancelledTasks < 0 || inServiceTasks < 0 || waitingTasks < 0) {
            throw new IllegalArgumentException("negative task counts");
        }
        int pending = totalTasks - completedTasks - cancelledTasks;
        if (pending < 0 || inServiceTasks + waitingTasks > pending) {
            throw new IllegalArgumentException("inconsistent task counts");
        }
        CombinedProgressStatus status;
        if (totalTasks > 0 && cancelledTasks == totalTasks) {
            status = CombinedProgressStatus.ALL_CANCELLED;
        } else if (totalTasks > 0 && completedTasks == totalTasks) {
            status = CombinedProgressStatus.FULLY_COMPLETED;
        } else if (completedTasks > 0 && pending == 0) {
            status = CombinedProgressStatus.PARTIALLY_COMPLETED_REMAINING_CANCELLED;
        } else if (inServiceTasks > 0) {
            status = CombinedProgressStatus.IN_SERVICE;
        } else if (waitingTasks > 0) {
            status = CombinedProgressStatus.CHECKED_IN_WAITING;
        } else {
            status = CombinedProgressStatus.SCHEDULED_PENDING;
        }
        return new CombinedProgress(totalTasks, completedTasks, cancelledTasks, pending, inServiceTasks, waitingTasks, status);
    }
}
