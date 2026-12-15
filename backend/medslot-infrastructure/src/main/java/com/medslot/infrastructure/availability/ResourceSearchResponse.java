package com.medslot.infrastructure.availability;

import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

/** Read-only configuration diagnostic result. Never a Plan, Hold, booking success or production availability claim. */
public final class ResourceSearchResponse {
    private ResourceSearchResponse() {}

    public record ResourceSearchResult(
        UUID snapshotId,
        Instant asOf,
        ResourceSearchScope scope,
        ResourceSearchOrderRef order,
        List<ResourceSearchRuleRef> refs,
        ResourceSearchSourceVersions sourceVersions,
        String coverage,
        Map<String, ResourceSearchSourceStatus> sourceCoverage,
        List<ResourceSearchCandidate> configurationCandidates,
        String configurationOutcome,
        String status,
        List<String> reasons,
        boolean completeWithinRequest,
        List<ResourceSearchLimitation> limitations
    ) {}

    public record ResourceSearchScope(UUID tenantId, UUID patientId, Instant windowStart, Instant windowEnd) {}
    public record ResourceSearchOrderRef(UUID orderId, long revision) {}
    public record ResourceSearchRuleRef(UUID itemId, UUID examItemId, UUID ruleRef, String ruleDigest,
                                        long sourceVersion, int formatVersion, Instant effectiveAt) {}
    public record ResourceSearchSourceStatus(String status, String scope) {}
    public record ResourceSearchSourceVersions(
        List<ResourceSearchResourceVersion> resources,
        List<ResourceSearchConsumableVersion> consumables,
        List<ResourceSearchQuotaDefinition> quotaDefinitions
    ) {}
    public record ResourceSearchResourceVersion(String resourceKind, UUID resourceId, long parentVersion,
                                                UUID staffMemberId, Long staffMemberVersion) {}
    public record ResourceSearchConsumableVersion(UUID consumableId, long version) {}
    public record ResourceSearchQuotaDefinition(UUID bucketId, String resourceKind, UUID resourceId,
                                                LocalDate businessDate, String zoneId, long version) {}
    public record ResourceSearchCandidate(
        UUID itemId,
        UUID examItemId,
        UUID combinationId,
        List<ResourceSearchAppliedSubstitution> substitutions,
        List<ResourceSearchUnit> units,
        List<ResourceSearchStartDomain> startDomains,
        List<LocalDate> businessDates
    ) {}
    public record ResourceSearchAppliedSubstitution(UUID combinationId, String resourceKind, UUID sourceId, UUID targetId) {}
    public record ResourceSearchUnit(String resourceKind, UUID resourceId, UUID unitId) {}
    public record ResourceSearchStartDomain(Instant earliest, Instant latest, LocalDate localDate, String zoneId) {}
    public record ResourceSearchLimitation(String code, String dimension, String detail, Long limit, Long observed) {}
}
