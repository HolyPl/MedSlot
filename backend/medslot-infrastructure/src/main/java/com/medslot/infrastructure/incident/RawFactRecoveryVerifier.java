package com.medslot.infrastructure.incident;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.incident.RecoveryModel.*;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.*;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import com.medslot.infrastructure.identity.IdentityService.OccupationResourceKind;
import com.medslot.infrastructure.identity.ResourceConfiguration.QuotaResourceKind;
import com.medslot.infrastructure.incident.RecoveryDomainBuilder.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

/**
 * Independent raw-fact recovery verifier (D-M07-02 r2 §13).
 *
 * <p>Reconstructs EVERY hard constraint, resource legality, calendar containment, external busy exclusion,
 * pairwise sweep-line conflict, DAG precedence, cross-patient net bucket conservation (B_q + O_q),
 * and all 7 objective layers directly from {@link RawFacts} — NEVER trusting solver-supplied flags
 * ({@code changedFromOriginal}, {@code absTimeShiftUs}, {@code changedResourceSlots}, {@code quantityDemands},
 * {@code softPenalty}) or model cliques.
 */
public final class RawFactRecoveryVerifier {
    private RawFactRecoveryVerifier() {}

    private record SpanEntry(UUID taskId, boolean sentinel, long lo, long hi) {}

    public static VerificationResult verifyAgainstRawFacts(CompiledDomain compiled, RecoverySolution solution) {
        if (compiled == null || solution == null || solution.chosenChoiceIdByTask() == null) {
            return VerificationResult.fail("RAW_NULL_INPUT");
        }
        RawFacts facts = compiled.rawFacts();
        if (facts.malformedRuleDetected()) {
            return VerificationResult.fail("RAW_MALFORMED_RULE:" + facts.malformedRuleReason());
        }

        // Map all raw tasks and verify exact task completeness
        var rawTaskById = new LinkedHashMap<UUID, RawTaskFact>();
        var rawApptById = new LinkedHashMap<UUID, RawAppointmentFact>();
        for (var a : facts.appointments().values()) {
            rawApptById.put(a.appointmentId(), a);
            for (var t : a.tasks()) rawTaskById.put(t.taskId(), t);
        }
        if (solution.chosenChoiceIdByTask().size() != rawTaskById.size()) {
            return VerificationResult.fail("RAW_TASK_COUNT_MISMATCH:expected=" + rawTaskById.size()
                + ",got=" + solution.chosenChoiceIdByTask().size());
        }

        // Lookup RecoveryOption for timing (startUs/endUs) and OptionMeta for concrete unit bindings
        var optByKey = new HashMap<String, RecoveryOption>();
        for (var t : compiled.problem().tasks()) {
            for (var o : t.options()) optByKey.put(t.taskId() + "|" + o.choiceId(), o);
        }

        Set<String> unresSet = solution.unresolvedAppointmentIds() == null ? Set.of() : solution.unresolvedAppointmentIds();
        for (String u : unresSet) {
            UUID aid;
            try { aid = UUID.fromString(u); } catch (Exception ex) { return VerificationResult.fail("RAW_UNKNOWN_UNRES_APPT:" + u); }
            var a = rawApptById.get(aid);
            if (a == null || !a.damaged()) return VerificationResult.fail("RAW_NONDAMAGED_UNRES:" + u);
        }

        var patSpans = new HashMap<UUID, List<SpanEntry>>();
        var unitSpans = new HashMap<UUID, List<SpanEntry>>();
        var bucketUsage = new HashMap<String, Long>();
        var chosenStartEndByTask = new HashMap<UUID, long[]>();

        int unresAppts = 0;
        int unresTargetTasks = 0;
        var changedPatients = new HashSet<UUID>();
        long totalShiftUs = 0L;
        int totalChangedSlots = 0;
        long totalSoftPen = 0L;
        record DaySvc(long startUs, long endUs) {}
        var dayServices = new HashMap<String, List<DaySvc>>();

        for (var appt : rawApptById.values()) {
            boolean isUnres = unresSet.contains(appt.appointmentId().toString());
            if (appt.forceUnresolved() && !isUnres) {
                return VerificationResult.fail("RAW_FORCED_UNRES_VIOLATED:" + appt.appointmentId());
            }
            if (isUnres) {
                unresAppts++;
                unresTargetTasks += appt.targetTaskCountInR();
            }
            var constraints = appt.decodedConstraints().constraints();
            boolean allowCrossDay = constraints == null || (!constraints.sameDayRequired() && constraints.allowCrossDay());
            LocalDate apptOrigDay = appt.tasks().isEmpty() ? null
                : appt.tasks().getFirst().originalStart().atZone(facts.institutionZone()).toLocalDate();

            for (var t : appt.tasks()) {
                String choiceId = solution.chosenChoiceIdByTask().get(t.taskId().toString());
                if (choiceId == null) return VerificationResult.fail("RAW_MISSING_TASK:" + t.taskId());
                String key = t.taskId() + "|" + choiceId;
                RecoveryOption opt = optByKey.get(key);
                OptionMeta meta = compiled.optionMetaByTaskAndChoice().get(key);
                if (opt == null || meta == null) return VerificationResult.fail("RAW_UNKNOWN_CHOICE:" + key);

                if (t.frozen() && !meta.originalSentinel()) {
                    return VerificationResult.fail("RAW_FROZEN_TASK_MOVED:" + t.taskId());
                }
                if (isUnres && !meta.originalSentinel()) {
                    return VerificationResult.fail("RAW_UNRES_APPT_TASK_MOVED:" + t.taskId());
                }
                if (!isUnres && !t.frozen() && meta.originalSentinel()) {
                    return VerificationResult.fail("RAW_RECOVERED_TASK_USED_SENTINEL:" + t.taskId());
                }

                long origStartUs = RecoveryDomainBuilder.instantToMicros(t.originalStart());
                long origEndUs = RecoveryDomainBuilder.instantToMicros(t.originalEnd());

                if (meta.originalSentinel()) {
                    // Sentinel: retain exact original spans, quantities, and 0 shift/change
                    long ps = RecoveryDomainBuilder.instantToMicros(t.originalPatientStart());
                    long pe = RecoveryDomainBuilder.instantToMicros(t.originalPatientEnd());
                    patSpans.computeIfAbsent(appt.patientId(), k -> new ArrayList<>())
                        .add(new SpanEntry(t.taskId(), true, ps, pe));
                    for (var u : t.originalUnits()) {
                        unitSpans.computeIfAbsent(u.unitId(), k -> new ArrayList<>())
                            .add(new SpanEntry(t.taskId(), true, u.span().startUs(), u.span().endUs()));
                    }
                    if (!t.frozen()) {
                        for (var q : t.originalUnconsumedQuantities().entrySet()) {
                            bucketUsage.merge(q.getKey(), q.getValue(), Long::sum);
                        }
                    }
                    long effEndUs = t.actualEndedAt() != null ? RecoveryDomainBuilder.instantToMicros(t.actualEndedAt()) : origEndUs;
                    chosenStartEndByTask.put(t.taskId(), new long[]{origStartUs, effEndUs});
                    LocalDate origLocalDay = t.originalStart().atZone(facts.institutionZone()).toLocalDate();
                    dayServices.computeIfAbsent(appt.patientId() + "|" + origLocalDay, k -> new ArrayList<>())
                        .add(new DaySvc(origStartUs, origEndUs));
                    continue;
                }

                // Non-sentinel choice: independently verify EVERY business & physical constraint from raw facts!
                FrozenRule rule = t.frozenRule();
                if (rule == null || !rule.problems().isEmpty() || rule.durationSeconds() == null) {
                    return VerificationResult.fail("RAW_INVALID_RULE:" + t.taskId());
                }
                Instant propStart = RecoveryDomainBuilder.microsToInstant(opt.startUs());
                if (!propStart.isAfter(facts.freezeBoundary())) {
                    return VerificationResult.fail("RAW_START_IN_FREEZE_ZONE:" + t.taskId());
                }
                long durSec = rule.durationSeconds();
                long durUs = durSec * 1_000_000L;
                Instant propEnd = propStart.plusSeconds(durSec);
                long propStartUs = opt.startUs();
                long propEndUs = propStartUs + durUs;
                LocalDate localDay = propStart.atZone(facts.institutionZone()).toLocalDate();

                // Verify patient hard constraints independently
                if (constraints != null) {
                    if (constraints.latestServiceEnd() != null && propEnd.isAfter(constraints.latestServiceEnd())) {
                        return VerificationResult.fail("RAW_EXCEEDS_LATEST_END:" + t.taskId());
                    }
                    if (!allowCrossDay && apptOrigDay != null && !localDay.equals(apptOrigDay)) {
                        return VerificationResult.fail("RAW_CROSS_DAY_FORBIDDEN:" + t.taskId());
                    }
                    if (constraints.perItemAllowedWindows().containsKey(t.itemId())) {
                        boolean inWin = constraints.perItemAllowedWindows().get(t.itemId()).stream()
                            .anyMatch(w -> !propStart.isBefore(w.start()) && !propEnd.isAfter(w.end()));
                        if (!inWin) return VerificationResult.fail("RAW_OUTSIDE_ALLOWED_WINDOW:" + t.taskId());
                    }
                    Set<UUID> reqEq = constraints.requiredEquipmentIds().getOrDefault(t.itemId(), Set.of());
                    if (!reqEq.isEmpty()) {
                        var chosenEqs = new HashSet<UUID>();
                        for (var u : meta.unitBindings()) if ("EQUIPMENT".equals(u.resourceKind())) chosenEqs.add(u.parentId());
                        if (!chosenEqs.containsAll(reqEq)) return VerificationResult.fail("RAW_MISSING_REQUIRED_EQ:" + t.taskId());
                    }
                    Set<UUID> reqSt = constraints.requiredStaffIds().getOrDefault(t.itemId(), Set.of());
                    if (!reqSt.isEmpty()) {
                        var chosenSts = new HashSet<UUID>();
                        for (var u : meta.unitBindings()) if ("STAFF".equals(u.resourceKind())) chosenSts.add(u.parentId());
                        if (!chosenSts.containsAll(reqSt)) return VerificationResult.fail("RAW_MISSING_REQUIRED_STAFF:" + t.taskId());
                    }
                }

                // Verify resource legality (combination / substitution, AVAILABLE status, qualifications, room compat, unit membership)
                String resErr = verifyUnitBindingsLegality(facts, t, rule, constraints, meta.unitBindings());
                if (resErr != null) return VerificationResult.fail(resErr);

                // Recompute exact patient span from raw offsets and verify zero overlap with externalPatientBusy
                var patOff = rule.offsets().get(OccupationResourceKind.PATIENT);
                long pLo = propStartUs - (patOff == null ? 0 : patOff.beforeSeconds()) * 1_000_000L;
                long pHi = propEndUs + (patOff == null ? 0 : patOff.afterSeconds() + patOff.bufferSeconds()) * 1_000_000L;
                Instant pLoInst = RecoveryDomainBuilder.microsToInstant(pLo);
                Instant pHiInst = RecoveryDomainBuilder.microsToInstant(pHi);
                if (overlapsAny(pLoInst, pHiInst, facts.externalPatientBusy().getOrDefault(appt.patientId(), List.of()))) {
                    return VerificationResult.fail("RAW_EXT_PATIENT_CONFLICT:" + t.taskId());
                }
                patSpans.computeIfAbsent(appt.patientId(), k -> new ArrayList<>())
                    .add(new SpanEntry(t.taskId(), false, pLo, pHi));

                // Recompute exact unit spans from raw offsets, verify calendar containment & external unit busy!
                var origUnitIds = new HashSet<UUID>();
                for (var ou : t.originalUnits()) origUnitIds.add(ou.unitId());
                int recomputedChangedSlots = 0;
                for (var ub : meta.unitBindings()) {
                    var off = rule.offsets().get(OccupationResourceKind.valueOf(ub.resourceKind()));
                    long uLo = propStartUs - (off == null ? 0 : off.beforeSeconds()) * 1_000_000L;
                    long uHi = propEndUs + (off == null ? 0 : off.afterSeconds() + off.bufferSeconds()) * 1_000_000L;
                    Instant uLoInst = RecoveryDomainBuilder.microsToInstant(uLo);
                    Instant uHiInst = RecoveryDomainBuilder.microsToInstant(uHi);

                    var rKey = new ResourceKey(CalendarResourceKind.valueOf(ub.resourceKind()), ub.parentId());
                    if (!containedInAny(uLoInst, uHiInst, facts.configWindows().getOrDefault(rKey, List.of()))) {
                        return VerificationResult.fail("RAW_OUTSIDE_CALENDAR:" + t.taskId() + ":" + ub.unitId());
                    }
                    if (overlapsAny(uLoInst, uHiInst, facts.externalUnitBusy().getOrDefault(ub.unitId(), List.of()))) {
                        return VerificationResult.fail("RAW_EXT_UNIT_CONFLICT:" + t.taskId() + ":" + ub.unitId());
                    }
                    unitSpans.computeIfAbsent(ub.unitId(), k -> new ArrayList<>())
                        .add(new SpanEntry(t.taskId(), false, uLo, uHi));
                    if (!origUnitIds.contains(ub.unitId())) recomputedChangedSlots++;
                }

                // Recompute exact stock & quota demands from raw facts (NEVER trusting opt.quantityDemands()!)
                if (rule.policy() == null || rule.policy().zoneId() == null) {
                    return VerificationResult.fail("RAW_MISSING_POLICY_ZONE:" + t.taskId());
                }
                String expectedZone = rule.policy().zoneId();
                LocalDate bizDay = propStart.atZone(java.time.ZoneId.of(expectedZone)).toLocalDate();
                for (var cn : rule.consumableNeeds()) {
                    if (cn.quantity() <= 0) continue;
                    if (!facts.stockAvailableB().containsKey(cn.consumableId())) {
                        return VerificationResult.fail("RAW_MISSING_STOCK_BUCKET:" + cn.consumableId());
                    }
                    bucketUsage.merge("STOCK:" + cn.consumableId(), (long) cn.quantity(), Long::sum);
                    var cqb = facts.quotaBucketsByKey().get(new QuotaKey(QuotaResourceKind.CONSUMABLE, cn.consumableId(), bizDay));
                    if (cqb == null) {
                        return VerificationResult.fail("RAW_MISSING_QUOTA_BUCKET:CONSUMABLE:" + cn.consumableId() + ":" + bizDay);
                    }
                    if (!expectedZone.equals(cqb.zoneId())) {
                        return VerificationResult.fail("RAW_QUOTA_ZONE_MISMATCH:CONSUMABLE:" + cqb.id());
                    }
                    bucketUsage.merge("QUOTA:" + cqb.id(), (long) cn.quantity(), Long::sum);
                }
                var seenParents = new HashSet<String>();
                for (var ub : meta.unitBindings()) {
                    if (!seenParents.add(ub.resourceKind() + ":" + ub.parentId())) continue;
                    var qk = new QuotaKey(QuotaResourceKind.valueOf(ub.resourceKind()), ub.parentId(), bizDay);
                    var qb = facts.quotaBucketsByKey().get(qk);
                    if (qb == null) {
                        return VerificationResult.fail("RAW_MISSING_QUOTA_BUCKET:" + ub.resourceKind() + ":" + ub.parentId() + ":" + bizDay);
                    }
                    if (!expectedZone.equals(qb.zoneId())) {
                        return VerificationResult.fail("RAW_QUOTA_ZONE_MISMATCH:" + ub.resourceKind() + ":" + qb.id());
                    }
                    bucketUsage.merge("QUOTA:" + qb.id(), 1L, Long::sum);
                }

                // Recompute shift, changed patients, soft penalty, and same-day service interval from scratch!
                long shiftUs = Math.abs(propStartUs - origStartUs);
                totalShiftUs += shiftUs;
                totalChangedSlots += recomputedChangedSlots;
                if (shiftUs > 0 || recomputedChangedSlots > 0) changedPatients.add(appt.patientId());
                totalSoftPen += recomputeSoftPenalty(constraints, t.itemId(), meta.unitBindings(), propStart, propEnd);
                chosenStartEndByTask.put(t.taskId(), new long[]{propStartUs, propEndUs});
                dayServices.computeIfAbsent(appt.patientId() + "|" + localDay, k -> new ArrayList<>())
                    .add(new DaySvc(propStartUs, propEndUs));
            }

            // Full appointment DAG check (only for recovered appointments; unresolved preserves original exception)
            if (!isUnres) {
                for (var e : appt.dagEdges()) {
                    long[] from = chosenStartEndByTask.get(UUID.fromString(e.fromTaskId()));
                    long[] to = chosenStartEndByTask.get(UUID.fromString(e.toTaskId()));
                    if (from == null || to == null || to[0] < from[1] + e.minGapUs()) {
                        return VerificationResult.fail("RAW_DAG_VIOLATION:" + e.fromTaskId() + "->" + e.toTaskId());
                    }
                }
            }
        }

        // Independent sorted sweep-line conflict check per patient & per concrete unit!
        String patErr = checkSweepNoOverlap("RAW_PATIENT_CONFLICT", patSpans);
        if (patErr != null) return VerificationResult.fail(patErr);
        String unitErr = checkSweepNoOverlap("RAW_UNIT_CONFLICT", unitSpans);
        if (unitErr != null) return VerificationResult.fail(unitErr);

        // Independent cross-patient net bucket conservation: Σ demand <= B_q + O_q!
        for (var e : bucketUsage.entrySet()) {
            long cap = facts.totalBucketCaps().getOrDefault(e.getKey(), 0L);
            if (e.getValue() > cap) {
                return VerificationResult.fail("RAW_BUCKET_OVERFLOW:" + e.getKey() + ":used=" + e.getValue() + ",cap=" + cap);
            }
        }

        // Recompute same-day waiting microseconds
        long totalWaitUs = 0L;
        for (var list : dayServices.values()) {
            if (list.size() <= 1) continue;
            list.sort(Comparator.comparingLong(DaySvc::startUs).thenComparingLong(DaySvc::endUs));
            for (int i = 1; i < list.size(); i++) {
                long gap = list.get(i).startUs() - list.get(i - 1).endUs();
                if (gap > 0) totalWaitUs += gap;
            }
        }

        var recomputed = new RecoveryObjective(
            unresAppts, unresTargetTasks, changedPatients.size(),
            totalShiftUs, totalChangedSlots, totalWaitUs, totalSoftPen);
        if (solution.objective() != null && !recomputed.equals(solution.objective())) {
            return VerificationResult.fail("RAW_OBJECTIVE_MISMATCH:reported=" + solution.objective() + ",recomputed=" + recomputed);
        }
        return VerificationResult.ok(recomputed);
    }

    private static String verifyUnitBindingsLegality(
        RawFacts facts, RawTaskFact t, FrozenRule rule,
        com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput constraints,
        List<UnitSlotBinding> bindings
    ) {
        if (bindings == null || bindings.isEmpty()) return "RAW_EMPTY_UNIT_BINDINGS:" + t.taskId();
        var eqs = new ArrayList<UUID>();
        var sts = new ArrayList<UUID>();
        var rms = new ArrayList<UUID>();
        var seenUnits = new HashSet<UUID>();
        for (var b : bindings) {
            if (!seenUnits.add(b.unitId())) return "RAW_DUPLICATE_UNIT:" + b.unitId();
            var rKey = new ResourceKey(CalendarResourceKind.valueOf(b.resourceKind()), b.parentId());
            boolean unitBelongs = facts.capacityUnits().getOrDefault(rKey, List.of()).stream()
                .anyMatch(u -> u.id().equals(b.unitId()));
            if (!unitBelongs) return "RAW_UNIT_NOT_IN_PARENT:" + b.unitId();
            switch (b.resourceKind()) {
                case "EQUIPMENT" -> eqs.add(b.parentId());
                case "STAFF" -> sts.add(b.parentId());
                case "ROOM" -> rms.add(b.parentId());
                default -> { return "RAW_BAD_RESOURCE_KIND:" + b.resourceKind(); }
            }
        }
        // Must match a frozen combination (or authorized directed substitution)
        boolean matchedCombo = false;
        for (var c : rule.combinations()) {
            if (sameMultiset(c.equipmentIds(), eqs) && sameMultiset(c.staffResourceIds(), sts) && sameMultiset(c.roomIds(), rms)) {
                matchedCombo = true;
                break;
            }
            if (constraints != null && !constraints.allowedSubstitutions().isEmpty()) {
                for (var sub : constraints.allowedSubstitutions()) {
                    if (!sub.combinationId().equals(c.id())) continue;
                    boolean ruleAllows = rule.substitutions().stream().anyMatch(rs ->
                        rs.combinationId().equals(c.id()) && rs.resourceKind().name().equals(sub.resourceKind().name())
                            && rs.sourceId().equals(sub.sourceId()) && rs.targetId().equals(sub.targetId()));
                    if (!ruleAllows) continue;
                    var ce = new ArrayList<>(c.equipmentIds());
                    var cs = new ArrayList<>(c.staffResourceIds());
                    if ("EQUIPMENT".equals(sub.resourceKind().name()) && ce.contains(sub.sourceId())) {
                        ce.set(ce.indexOf(sub.sourceId()), sub.targetId());
                    } else if ("STAFF".equals(sub.resourceKind().name()) && cs.contains(sub.sourceId())) {
                        cs.set(cs.indexOf(sub.sourceId()), sub.targetId());
                    }
                    if (sameMultiset(ce, eqs) && sameMultiset(cs, sts) && sameMultiset(c.roomIds(), rms)) {
                        matchedCombo = true;
                        break;
                    }
                }
            }
            if (matchedCombo) break;
        }
        if (!matchedCombo) return "RAW_ILLEGAL_COMBINATION:" + t.taskId();

        // Verify AVAILABLE status, qualifications, and room compatibility
        for (UUID eid : eqs) {
            var ef = facts.equipmentFacts().get(eid);
            if (ef == null || !"AVAILABLE".equals(ef.operatingStatus())) return "RAW_EQ_UNAVAILABLE:" + eid;
        }
        for (UUID sid : sts) {
            var sf = facts.staffFacts().get(sid);
            if (sf == null || !"AVAILABLE".equals(sf.operatingStatus()) || !sf.memberActive()) return "RAW_STAFF_UNAVAILABLE:" + sid;
            if (t.examItemId() != null && !sf.qualifiedExams().contains(t.examItemId())) return "RAW_STAFF_UNQUALIFIED_EXAM:" + sid;
            for (UUID eid : eqs) if (!sf.qualifiedEquipment().contains(eid)) return "RAW_STAFF_UNQUALIFIED_EQ:" + sid;
        }
        for (UUID rid : rms) {
            var rf = facts.roomFacts().get(rid);
            if (rf == null || !"AVAILABLE".equals(rf.operatingStatus())) return "RAW_ROOM_UNAVAILABLE:" + rid;
            if (t.examItemId() != null && !rf.supportedExams().contains(t.examItemId())) return "RAW_ROOM_UNSUPPORTED_EXAM:" + rid;
            for (UUID eid : eqs) if (!rf.compatibleEquipment().contains(eid)) return "RAW_ROOM_INCOMPATIBLE_EQ:" + rid;
        }
        return null;
    }

    private static <T> boolean sameMultiset(List<T> a, List<T> b) {
        if (a.size() != b.size()) return false;
        var counts = new HashMap<T, Integer>();
        for (T x : a) counts.merge(x, 1, Integer::sum);
        for (T x : b) {
            int rem = counts.getOrDefault(x, 0) - 1;
            if (rem < 0) return false;
            if (rem == 0) counts.remove(x); else counts.put(x, rem);
        }
        return counts.isEmpty();
    }

    private static boolean containedInAny(Instant lo, Instant hi, List<TimeInterval> windows) {
        for (var w : windows) {
            if (!lo.isBefore(w.start()) && !hi.isAfter(w.end())) return true;
        }
        return false;
    }

    private static boolean overlapsAny(Instant lo, Instant hi, List<TimeInterval> busy) {
        for (var b : busy) {
            if (lo.isBefore(b.end()) && b.start().isBefore(hi)) return true;
        }
        return false;
    }

    private static int recomputeSoftPenalty(
        com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput c,
        UUID itemId, List<UnitSlotBinding> bindings, Instant cs, Instant ce
    ) {
        if (c == null) return 0;
        int pen = 0;
        var prefEq = c.preferredEquipmentIds().get(itemId);
        if (prefEq != null && !prefEq.isEmpty()
            && bindings.stream().noneMatch(u -> "EQUIPMENT".equals(u.resourceKind()) && prefEq.contains(u.parentId()))) pen++;
        var prefSt = c.preferredStaffIds().get(itemId);
        if (prefSt != null && !prefSt.isEmpty()
            && bindings.stream().noneMatch(u -> "STAFF".equals(u.resourceKind()) && prefSt.contains(u.parentId()))) pen++;
        var prefWin = c.preferredWindows().get(itemId);
        if (prefWin != null && !prefWin.isEmpty()
            && prefWin.stream().noneMatch(w -> !cs.isBefore(w.start()) && !ce.isAfter(w.end()))) pen++;
        return pen;
    }

    private static String checkSweepNoOverlap(String prefix, Map<UUID, List<SpanEntry>> map) {
        for (var e : map.entrySet()) {
            var list = new ArrayList<>(e.getValue());
            list.sort(Comparator.comparingLong(SpanEntry::lo).thenComparingLong(SpanEntry::hi));
            for (int i = 0; i < list.size(); i++) {
                SpanEntry a = list.get(i);
                for (int j = i + 1; j < list.size(); j++) {
                    SpanEntry b = list.get(j);
                    if (b.lo() >= a.hi()) break;
                    if (a.sentinel() && b.sentinel()) continue;
                    return prefix + ":" + e.getKey() + ":" + a.taskId() + "<->" + b.taskId();
                }
            }
        }
        return null;
    }
}
