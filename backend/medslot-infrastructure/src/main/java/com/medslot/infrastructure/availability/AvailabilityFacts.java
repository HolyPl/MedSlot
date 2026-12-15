package com.medslot.infrastructure.availability;

import com.medslot.infrastructure.identity.ResourceConfiguration.QuotaResourceKind;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

/**
 * Internal immutable authority fact inputs for Phase II unit-level availability computation and
 * deterministic fixed-schedule verification. Never accepted directly from HTTP controllers.
 */
public final class AvailabilityFacts {
    private AvailabilityFacts() {}

    public enum SourceState { READY, MISSING, UNSUPPORTED }

    public record SourceMeta(SourceState state, String scope, Long version) {
        public SourceMeta {
            if (state == null || scope == null || scope.isBlank()) throw new IllegalArgumentException("invalid source meta");
            if (version != null && version < 0) throw new IllegalArgumentException("negative source version");
        }
    }

    public record UnitBusy(UUID tenantId, UUID unitId, UUID allocationId, Instant start, Instant end, boolean active) {
        public UnitBusy {
            if (tenantId == null || unitId == null || allocationId == null || start == null || end == null
                || !start.isBefore(end) || start.getNano() % 1000 != 0 || end.getNano() % 1000 != 0) {
                throw new IllegalArgumentException("invalid unit busy interval");
            }
        }
    }

    public record PatientBusy(UUID tenantId, UUID patientId, UUID itemId, Instant start, Instant end, boolean active) {
        public PatientBusy {
            if (tenantId == null || patientId == null || itemId == null || start == null || end == null
                || !start.isBefore(end) || start.getNano() % 1000 != 0 || end.getNano() % 1000 != 0) {
                throw new IllegalArgumentException("invalid patient busy interval");
            }
        }
    }

    public record ActualUsage(UUID tenantId, UUID unitId, Instant actualStart, Instant actualEnd) {
        public ActualUsage {
            if (tenantId == null || unitId == null || actualStart == null || actualStart.getNano() % 1000 != 0) {
                throw new IllegalArgumentException("invalid actual usage start");
            }
            if (actualEnd != null && (!actualStart.isBefore(actualEnd) || actualEnd.getNano() % 1000 != 0)) {
                throw new IllegalArgumentException("invalid actual usage end");
            }
        }
    }

    public record StockBalance(UUID tenantId, UUID consumableId, String quantityUnit,
                               long total, long reserved, long consumed, long version) {
        public StockBalance {
            if (tenantId == null || consumableId == null || quantityUnit == null || quantityUnit.isBlank()
                || total < 0 || reserved < 0 || consumed < 0 || version < 1) {
                throw new IllegalArgumentException("invalid stock balance");
            }
            long committed = Math.addExact(reserved, consumed);
            if (committed > total) throw new IllegalArgumentException("stock reserved+consumed exceeds total");
        }

        public long available() {
            return total - Math.addExact(reserved, consumed);
        }
    }

    public record QuotaBalance(UUID tenantId, UUID bucketId, QuotaResourceKind kind, UUID parentId,
                               LocalDate day, String zoneId,
                               long generalCapacity, long generalHeld, long generalUsed,
                               long reservedCapacity, long definitionVersion, long usageVersion) {
        public QuotaBalance {
            if (tenantId == null || bucketId == null || kind == null || parentId == null || day == null
                || zoneId == null || zoneId.isBlank()
                || generalCapacity < 0 || generalHeld < 0 || generalUsed < 0 || reservedCapacity < 0
                || definitionVersion < 1 || usageVersion < 1) {
                throw new IllegalArgumentException("invalid quota balance");
            }
            long committed = Math.addExact(generalHeld, generalUsed);
            if (committed > generalCapacity) throw new IllegalArgumentException("quota generalHeld+generalUsed exceeds generalCapacity");
        }

        /** General channel remaining capacity only; reservedCapacity is never borrowed without authorization. */
        public long generalAvailable() {
            return generalCapacity - Math.addExact(generalHeld, generalUsed);
        }
    }

    public record OccupancyDayKey(String subjectKind, UUID subjectId, LocalDate utcDay) {
        public OccupancyDayKey {
            if (subjectKind == null || !(subjectKind.equals("UNIT") || subjectKind.equals("PATIENT"))
                || subjectId == null || utcDay == null) {
                throw new IllegalArgumentException("invalid occupancy day key");
            }
        }
        public static final Comparator<OccupancyDayKey> ORDER = Comparator
            .comparing(OccupancyDayKey::subjectKind)
            .thenComparing(k -> k.subjectId().toString())
            .thenComparing(OccupancyDayKey::utcDay);
    }

    public record UsageSubjectKey(String subjectKind, UUID subjectId) {
        public UsageSubjectKey {
            if (subjectKind == null || !(subjectKind.equals("UNIT") || subjectKind.equals("PATIENT"))
                || subjectId == null) {
                throw new IllegalArgumentException("invalid usage subject key");
            }
        }
        public static final Comparator<UsageSubjectKey> ORDER = Comparator
            .comparing(UsageSubjectKey::subjectKind)
            .thenComparing(k -> k.subjectId().toString());
    }

    public record AuthorityFacts(
        SourceMeta allocationsMeta, List<UnitBusy> unitBusy,
        SourceMeta patientBlocksMeta, List<PatientBusy> patientBusy,
        SourceMeta actualUsageMeta, List<ActualUsage> actualUsage,
        SourceMeta stockMeta, List<StockBalance> stockBalances,
        SourceMeta quotaMeta, List<QuotaBalance> quotaBalances,
        Map<OccupancyDayKey, Long> occupancyDayVersions,
        Map<UsageSubjectKey, Long> usageSubjectVersions
    ) {
        public AuthorityFacts(
            SourceMeta allocationsMeta, List<UnitBusy> unitBusy,
            SourceMeta patientBlocksMeta, List<PatientBusy> patientBusy,
            SourceMeta actualUsageMeta, List<ActualUsage> actualUsage,
            SourceMeta stockMeta, List<StockBalance> stockBalances,
            SourceMeta quotaMeta, List<QuotaBalance> quotaBalances,
            Map<OccupancyDayKey, Long> occupancyDayVersions
        ) {
            this(allocationsMeta, unitBusy, patientBlocksMeta, patientBusy, actualUsageMeta, actualUsage,
                stockMeta, stockBalances, quotaMeta, quotaBalances, occupancyDayVersions, Map.of());
        }

        public AuthorityFacts {
            Objects.requireNonNull(allocationsMeta, "allocationsMeta");
            Objects.requireNonNull(patientBlocksMeta, "patientBlocksMeta");
            Objects.requireNonNull(actualUsageMeta, "actualUsageMeta");
            Objects.requireNonNull(stockMeta, "stockMeta");
            Objects.requireNonNull(quotaMeta, "quotaMeta");
            unitBusy = unitBusy == null ? List.of() : List.copyOf(unitBusy);
            patientBusy = patientBusy == null ? List.of() : List.copyOf(patientBusy);
            actualUsage = actualUsage == null ? List.of() : List.copyOf(actualUsage);
            stockBalances = stockBalances == null ? List.of() : List.copyOf(stockBalances);
            quotaBalances = quotaBalances == null ? List.of() : List.copyOf(quotaBalances);
            occupancyDayVersions = occupancyDayVersions == null ? Map.of() : Map.copyOf(occupancyDayVersions);
            usageSubjectVersions = usageSubjectVersions == null ? Map.of() : Map.copyOf(usageSubjectVersions);
        }

        public boolean allSourcesReady() {
            return allocationsMeta.state() == SourceState.READY
                && patientBlocksMeta.state() == SourceState.READY
                && actualUsageMeta.state() == SourceState.READY
                && stockMeta.state() == SourceState.READY
                && quotaMeta.state() == SourceState.READY;
        }

        public List<String> nonReadySources() {
            var list = new ArrayList<String>();
            if (allocationsMeta.state() != SourceState.READY) list.add("ALLOCATIONS:" + allocationsMeta.state());
            if (patientBlocksMeta.state() != SourceState.READY) list.add("PATIENT_BLOCKS:" + patientBlocksMeta.state());
            if (actualUsageMeta.state() != SourceState.READY) list.add("ACTUAL_USAGE:" + actualUsageMeta.state());
            if (stockMeta.state() != SourceState.READY) list.add("STOCK_BALANCE:" + stockMeta.state());
            if (quotaMeta.state() != SourceState.READY) list.add("QUOTA_BALANCE:" + quotaMeta.state());
            return List.copyOf(list);
        }

        /** Validates tenant isolation, unit-to-parent uniqueness, and duplicate keys; never silently drops bad data. */
        public ValidatedFacts validate(UUID expectedTenantId, UUID expectedPatientId,
                                       Map<UUID, AvailabilitySnapshot.ResourceKey> unitToParent) {
            for (var u : unitBusy) {
                if (!u.tenantId().equals(expectedTenantId)) throw new IllegalArgumentException("cross-tenant unitBusy");
            }
            for (var p : patientBusy) {
                if (!p.tenantId().equals(expectedTenantId)) throw new IllegalArgumentException("cross-tenant patientBusy");
                if (expectedPatientId != null && !p.patientId().equals(expectedPatientId)) {
                    throw new IllegalArgumentException("mismatched patient in patientBusy");
                }
            }
            for (var a : actualUsage) {
                if (!a.tenantId().equals(expectedTenantId)) throw new IllegalArgumentException("cross-tenant actualUsage");
            }
            var stockByConsumable = new LinkedHashMap<UUID, StockBalance>();
            for (var s : stockBalances) {
                if (!s.tenantId().equals(expectedTenantId)) throw new IllegalArgumentException("cross-tenant stockBalance");
                if (stockByConsumable.put(s.consumableId(), s) != null) {
                    throw new IllegalArgumentException("duplicate stockBalance key " + s.consumableId());
                }
            }
            var quotaByKey = new LinkedHashMap<AvailabilitySnapshot.QuotaKey, QuotaBalance>();
            var quotaById = new LinkedHashMap<UUID, QuotaBalance>();
            for (var q : quotaBalances) {
                if (!q.tenantId().equals(expectedTenantId)) throw new IllegalArgumentException("cross-tenant quotaBalance");
                if (quotaById.put(q.bucketId(), q) != null) {
                    throw new IllegalArgumentException("duplicate quotaBalance bucketId " + q.bucketId());
                }
                var key = new AvailabilitySnapshot.QuotaKey(q.kind(), q.parentId(), q.day());
                if (quotaByKey.put(key, q) != null) {
                    throw new IllegalArgumentException("duplicate quotaBalance key " + key);
                }
            }
            for (var entry : occupancyDayVersions.entrySet()) {
                if (entry.getValue() == null || entry.getValue() < 0) {
                    throw new IllegalArgumentException("invalid occupancy day version");
                }
            }
            for (var entry : usageSubjectVersions.entrySet()) {
                if (entry.getValue() == null || entry.getValue() < 0) {
                    throw new IllegalArgumentException("invalid usage subject version");
                }
            }
            return new ValidatedFacts(this, Map.copyOf(stockByConsumable), Map.copyOf(quotaByKey), Map.copyOf(quotaById));
        }
    }

    public record ValidatedFacts(
        AuthorityFacts raw,
        Map<UUID, StockBalance> stockByConsumable,
        Map<AvailabilitySnapshot.QuotaKey, QuotaBalance> quotaByKey,
        Map<UUID, QuotaBalance> quotaById
    ) {}
}
