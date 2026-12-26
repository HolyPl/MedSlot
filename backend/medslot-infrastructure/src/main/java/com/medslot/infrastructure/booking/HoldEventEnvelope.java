package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;

/**
 * K4-compatible v1 event envelopes for Hold, Appointment, and ExamTask lifecycle events (r3 §8.5, r4 §9.3).
 * Payloads contain ONLY aggregate IDs, versions, and necessary timestamps; no patient PII is ever included.
 */
public final class HoldEventEnvelope {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HoldEventEnvelope() {}

    public static String createdEventId(UUID holdId) { return "hold-created:" + holdId; }
    public static String expiryDueEventId(UUID holdId) { return "hold-expiry-due:" + holdId; }
    public static String expiredEventId(UUID holdId) { return "hold-expired:" + holdId; }
    public static String expiryTimerKey(UUID holdId) { return "hold-expire:" + holdId; }

    public static String appointmentConfirmedEventId(UUID tenantId, UUID appointmentId, long version) {
        return "appt-confirmed:" + tenantId + ":" + appointmentId + ":v" + version;
    }
    public static String appointmentCompletedEventId(UUID tenantId, UUID appointmentId, long version) {
        return "appt-completed:" + tenantId + ":" + appointmentId + ":v" + version;
    }
    public static String taskCheckedInEventId(UUID tenantId, UUID taskId, long version) {
        return "task-checked-in:" + tenantId + ":" + taskId + ":v" + version;
    }
    public static String taskStartedEventId(UUID tenantId, UUID taskId, long version) {
        return "task-started:" + tenantId + ":" + taskId + ":v" + version;
    }
    public static String taskCompletedEventId(UUID tenantId, UUID taskId, long version) {
        return "task-completed:" + tenantId + ":" + taskId + ":v" + version;
    }
    public static String appointmentCancelledEventId(UUID tenantId, UUID appointmentId, long version) {
        return "appt-cancelled:" + tenantId + ":" + appointmentId + ":v" + version;
    }
    public static String appointmentRescheduledEventId(UUID tenantId, UUID appointmentId, long version) {
        return "appt-rescheduled:" + tenantId + ":" + appointmentId + ":v" + version;
    }
    public static String resourcesReleasedEventId(UUID tenantId, UUID appointmentId, UUID changeId) {
        return "resources-released:" + tenantId + ":" + appointmentId + ":" + changeId;
    }

    public static String recoverySolveQueuedEventId(UUID tenantId, UUID jobId) {
        return "recovery-solve-queued:" + tenantId + ":" + jobId;
    }

    public static String recoverySolveQueued(UUID tenantId, UUID jobId, UUID groupId, long generation, Instant occurredAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("jobId", jobId.toString());
        payload.put("groupId", groupId.toString());
        payload.put("generation", generation);
        payload.put("occurredAt", occurredAt.toString());
        return build(tenantId, recoverySolveQueuedEventId(tenantId, jobId),
            "RecoverySolveQueued", "RecoverySolveJob", jobId, generation, payload);
    }

    public static String incidentChangedEventId(UUID tenantId, UUID groupId, long generation, String changeKind) {
        return "incident-changed:" + tenantId + ":" + groupId + ":g" + generation + ":" + changeKind;
    }

    public static String incidentChanged(UUID tenantId, UUID incidentId, UUID groupId, long factVersion,
                                         long generation, String changeKind, Instant occurredAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("incidentId", incidentId.toString());
        payload.put("groupId", groupId.toString());
        payload.put("factVersion", factVersion);
        payload.put("generation", generation);
        payload.put("changeKind", changeKind);
        payload.put("occurredAt", occurredAt.toString());
        return build(tenantId, incidentChangedEventId(tenantId, groupId, generation, changeKind),
            "IncidentChanged", "IncidentGroup", groupId, generation, payload);
    }

    public static String holdCreated(UUID tenantId, UUID holdId, Instant expiresAt) {
        return build(tenantId, createdEventId(holdId), "HoldCreated", "Hold", holdId, 1L,
            Map.of("holdId", holdId.toString(), "version", 1L, "expiresAt", expiresAt.toString()));
    }

    public static String holdExpiryDue(UUID tenantId, UUID holdId, long expectedVersion, Instant expiresAt) {
        return build(tenantId, expiryDueEventId(holdId), "HoldExpiryDue", "Hold", holdId, expectedVersion,
            Map.of("holdId", holdId.toString(), "version", expectedVersion, "expiresAt", expiresAt.toString()));
    }

    public static String holdExpired(UUID tenantId, UUID holdId, long version, Instant expiresAt) {
        return build(tenantId, expiredEventId(holdId), "HoldExpired", "Hold", holdId, version,
            Map.of("holdId", holdId.toString(), "version", version, "expiresAt", expiresAt.toString()));
    }

    /** D-M05-01: HoldExpired carrying exact net released unit intervals, quantities, watermark, and waitlistOwned flag. */
    public static String holdExpiredWithRelease(UUID tenantId, UUID holdId, long version, Instant expiresAt,
                                                List<Map<String, Object>> releasedUnitIntervals,
                                                List<Map<String, Object>> releasedQuantities,
                                                boolean waitlistOwned, long registrationWatermark) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("holdId", holdId.toString());
        payload.put("version", version);
        payload.put("expiresAt", expiresAt.toString());
        payload.put("releasedUnitIntervals", releasedUnitIntervals == null ? List.of() : releasedUnitIntervals);
        payload.put("releasedQuantities", releasedQuantities == null ? List.of() : releasedQuantities);
        payload.put("waitlistOwned", waitlistOwned);
        payload.put("registrationWatermark", registrationWatermark);
        return build(tenantId, expiredEventId(holdId), "HoldExpired", "Hold", holdId, version, payload);
    }

    public static String waitlistOfferCreatedEventId(UUID tenantId, UUID offerId) {
        return "waitlist-offer-created:" + tenantId + ":" + offerId;
    }

    public static String waitlistOfferTerminalEventId(UUID tenantId, UUID offerId, long version) {
        return "waitlist-offer-terminal:" + tenantId + ":" + offerId + ":v" + version;
    }

    public static String waitlistOfferCreated(UUID tenantId, UUID offerId, UUID entryId, UUID chainId,
                                              UUID holdId, Instant expiresAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("offerId", offerId.toString());
        payload.put("entryId", entryId.toString());
        payload.put("chainId", chainId.toString());
        if (holdId != null) payload.put("holdId", holdId.toString());
        payload.put("expiresAt", expiresAt.toString());
        return build(tenantId, waitlistOfferCreatedEventId(tenantId, offerId),
            "WaitlistOfferCreated", "WaitlistOffer", offerId, 1L, payload);
    }

    public static String waitlistOfferTerminal(UUID tenantId, UUID offerId, UUID entryId, UUID chainId,
                                               long version, String state, String reason, Instant occurredAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("offerId", offerId.toString());
        payload.put("entryId", entryId.toString());
        payload.put("chainId", chainId.toString());
        payload.put("version", version);
        payload.put("state", state);
        if (reason != null) payload.put("reason", reason);
        payload.put("occurredAt", occurredAt.toString());
        return build(tenantId, waitlistOfferTerminalEventId(tenantId, offerId, version),
            "WaitlistOfferTerminal", "WaitlistOffer", offerId, version, payload);
    }

    public static String appointmentConfirmed(UUID tenantId, UUID appointmentId, UUID holdId, long version, Instant confirmedAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("appointmentId", appointmentId.toString());
        payload.put("holdId", holdId.toString());
        payload.put("version", version);
        payload.put("confirmedAt", confirmedAt.toString());
        return build(tenantId, appointmentConfirmedEventId(tenantId, appointmentId, version),
            "AppointmentConfirmed", "Appointment", appointmentId, version, payload);
    }

    public static String appointmentCompleted(UUID tenantId, UUID appointmentId, long version, Instant completedAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("appointmentId", appointmentId.toString());
        payload.put("version", version);
        payload.put("completedAt", completedAt.toString());
        return build(tenantId, appointmentCompletedEventId(tenantId, appointmentId, version),
            "AppointmentCompleted", "Appointment", appointmentId, version, payload);
    }

    public static String taskCheckedIn(UUID tenantId, UUID taskId, UUID appointmentId, long version, Instant checkedInAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("taskId", taskId.toString());
        payload.put("appointmentId", appointmentId.toString());
        payload.put("version", version);
        payload.put("checkedInAt", checkedInAt.toString());
        return build(tenantId, taskCheckedInEventId(tenantId, taskId, version),
            "TaskCheckedIn", "ExamTask", taskId, version, payload);
    }

    public static String taskStarted(UUID tenantId, UUID taskId, UUID appointmentId, long version, Instant startedAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("taskId", taskId.toString());
        payload.put("appointmentId", appointmentId.toString());
        payload.put("version", version);
        payload.put("startedAt", startedAt.toString());
        return build(tenantId, taskStartedEventId(tenantId, taskId, version),
            "TaskStarted", "ExamTask", taskId, version, payload);
    }

    public static String taskCompleted(UUID tenantId, UUID taskId, UUID appointmentId, long version, Instant endedAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("taskId", taskId.toString());
        payload.put("appointmentId", appointmentId.toString());
        payload.put("version", version);
        payload.put("endedAt", endedAt.toString());
        return build(tenantId, taskCompletedEventId(tenantId, taskId, version),
            "TaskCompleted", "ExamTask", taskId, version, payload);
    }

    public static String appointmentCancelled(UUID tenantId, UUID appointmentId, UUID changeId,
                                              long version, String finalStatus, List<UUID> cancelledTaskIds, Instant occurredAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("appointmentId", appointmentId.toString());
        payload.put("changeId", changeId.toString());
        payload.put("version", version);
        payload.put("status", finalStatus);
        payload.put("cancelledTaskIds", cancelledTaskIds.stream().map(UUID::toString).toList());
        payload.put("occurredAt", occurredAt.toString());
        return build(tenantId, appointmentCancelledEventId(tenantId, appointmentId, version),
            "AppointmentCancelled", "Appointment", appointmentId, version, payload);
    }

    public static String appointmentRescheduled(UUID tenantId, UUID appointmentId, UUID changeId,
                                                long version, List<UUID> changedTaskIds, Instant occurredAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("appointmentId", appointmentId.toString());
        payload.put("changeId", changeId.toString());
        payload.put("version", version);
        payload.put("changedTaskIds", changedTaskIds.stream().map(UUID::toString).toList());
        payload.put("occurredAt", occurredAt.toString());
        return build(tenantId, appointmentRescheduledEventId(tenantId, appointmentId, version),
            "AppointmentRescheduled", "Appointment", appointmentId, version, payload);
    }

    /** Emitted ONLY when real released unit intervals or real released stock/quota quantities are non-empty (no PII). */
    public static String resourcesReleased(UUID tenantId, UUID appointmentId, UUID changeId, long version,
                                           List<Map<String, Object>> releasedUnitIntervals,
                                           List<Map<String, Object>> releasedQuantities,
                                           Instant occurredAt) {
        return resourcesReleased(tenantId, appointmentId, changeId, version, releasedUnitIntervals, releasedQuantities, 0L, occurredAt);
    }

    public static String resourcesReleased(UUID tenantId, UUID appointmentId, UUID changeId, long version,
                                           List<Map<String, Object>> releasedUnitIntervals,
                                           List<Map<String, Object>> releasedQuantities,
                                           long registrationWatermark, Instant occurredAt) {
        return resourcesReleased(tenantId, appointmentId, changeId, version, releasedUnitIntervals,
            releasedQuantities, registrationWatermark, null, null, occurredAt);
    }

    public static String resourcesReleased(UUID tenantId, UUID appointmentId, UUID changeId, long version,
                                           List<Map<String, Object>> releasedUnitIntervals,
                                           List<Map<String, Object>> releasedQuantities,
                                           long registrationWatermark, UUID waitlistChainId, UUID waitlistOfferId,
                                           Instant occurredAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("appointmentId", appointmentId.toString());
        payload.put("changeId", changeId.toString());
        payload.put("version", version);
        payload.put("releasedUnitIntervals", releasedUnitIntervals);
        payload.put("releasedQuantities", releasedQuantities);
        payload.put("registrationWatermark", registrationWatermark);
        if (waitlistChainId != null && waitlistOfferId != null) {
            payload.put("waitlistManaged", true);
            payload.put("waitlistChainId", waitlistChainId.toString());
            payload.put("waitlistOfferId", waitlistOfferId.toString());
        }
        payload.put("occurredAt", occurredAt.toString());
        return build(tenantId, resourcesReleasedEventId(tenantId, appointmentId, changeId),
            "ResourcesReleased", "Appointment", appointmentId, version, payload);
    }

    public static String waitlistChangeOfferExpiryDueEventId(UUID tenantId, UUID offerId, long version) {
        return "waitlist-change-offer-expiry-due:" + tenantId + ":" + offerId + ":v" + version;
    }

    public static String waitlistChangeOfferExpiryDue(UUID tenantId, UUID offerId, long version, Instant expiresAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("offerId", offerId.toString());
        payload.put("version", version);
        payload.put("expiresAt", expiresAt.toString());
        return build(tenantId, waitlistChangeOfferExpiryDueEventId(tenantId, offerId, version),
            "WaitlistChangeOfferExpiryDue", "WaitlistOffer", offerId, version, payload);
    }

    public static String delayImpactDetectedEventId(UUID tenantId, UUID sourceTaskId, long sourceVersion, UUID targetTaskId, String impactKind) {
        return UUID.nameUUIDFromBytes(("DelayImpactDetected:" + tenantId + ":" + sourceTaskId + ":" + sourceVersion
            + ":" + targetTaskId + ":" + impactKind).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    public static String delayImpactDetected(
        UUID tenantId, UUID sourceTaskId, long sourceVersion, UUID targetTaskId, String impactKind,
        Instant extensionStart, Instant extensionEnd, Instant detectionCutoff, List<String> subjects
    ) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("sourceTaskId", sourceTaskId.toString());
        payload.put("sourceTaskVersion", sourceVersion);
        payload.put("targetTaskId", targetTaskId.toString());
        payload.put("impactKind", impactKind);
        payload.put("extensionStart", extensionStart.toString());
        payload.put("extensionEnd", extensionEnd.toString());
        payload.put("detectionCutoff", detectionCutoff.toString());
        payload.put("subjects", subjects);
        return build(tenantId, delayImpactDetectedEventId(tenantId, sourceTaskId, sourceVersion, targetTaskId, impactKind),
            "DelayImpactDetected", "ExamTask", targetTaskId, sourceVersion, payload);
    }

    public static String unitDayPlanChangedEventId(UUID tenantId, UUID unitId, java.time.LocalDate utcDay, long version) {
        return "unit-day-changed:" + tenantId + ":" + unitId + ":" + utcDay + ":v" + version;
    }

    public static String unitDayPlanChanged(UUID tenantId, UUID unitId, java.time.LocalDate utcDay, long version, Instant occurredAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("unitId", unitId.toString());
        payload.put("utcDay", utcDay.toString());
        payload.put("version", version);
        payload.put("occurredAt", occurredAt.toString());
        return build(tenantId, unitDayPlanChangedEventId(tenantId, unitId, utcDay, version),
            "UnitDayPlanChanged", "ResourceCapacityUnit", unitId, version, payload);
    }

    public static String recoveryBatchCommittedEventId(UUID tenantId, UUID commitId) {
        return "recovery-batch-committed:" + tenantId + ":" + commitId;
    }

    public static String recoveryBatchCommitted(UUID tenantId, UUID commitId, UUID reviewId, long generation,
                                                long reviewVersion, int appointmentCount, Instant occurredAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("commitId", commitId.toString());
        payload.put("reviewId", reviewId.toString());
        payload.put("generation", generation);
        payload.put("reviewVersion", reviewVersion);
        payload.put("appointmentCount", appointmentCount);
        payload.put("occurredAt", occurredAt.toString());
        return build(tenantId, recoveryBatchCommittedEventId(tenantId, commitId),
            "RecoveryBatchCommitted", "RecoveryReview", reviewId, reviewVersion, payload);
    }

    public static String incidentResolvedEventId(UUID tenantId, UUID incidentId, long factVersion) {
        return "incident-resolved:" + tenantId + ":" + incidentId + ":v" + factVersion;
    }

    public static String incidentResolved(UUID tenantId, UUID incidentId, long factVersion, Instant resolvedAt) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("incidentId", incidentId.toString());
        payload.put("factVersion", factVersion);
        payload.put("resolvedAt", resolvedAt.toString());
        return build(tenantId, incidentResolvedEventId(tenantId, incidentId, factVersion),
            "IncidentResolved", "Incident", incidentId, factVersion, payload);
    }

    private static String build(UUID tenantId, String eventId, String eventType, String aggregateType,
                                UUID aggregateId, long version, Map<String, Object> payload) {
        var envelope = new LinkedHashMap<String, Object>();
        envelope.put("schemaVersion", 1);
        envelope.put("tenantId", tenantId.toString());
        envelope.put("eventId", eventId);
        envelope.put("eventType", eventType);
        envelope.put("aggregateType", aggregateType);
        envelope.put("aggregateId", aggregateId.toString());
        envelope.put("aggregateVersion", version);
        envelope.put("payload", payload);
        try {
            return MAPPER.writeValueAsString(envelope);
        } catch (Exception e) {
            throw new IllegalStateException("failed to serialize hold event envelope", e);
        }
    }
}
