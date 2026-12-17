package com.medslot.infrastructure.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.availability.ResourceSearchRequest;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

/**
 * Versioned canonical serializer/deserializer for trusted {@link PatientConstraintInput} persisted in
 * {@code schedule_plan.constraints} and {@code appointment_change.constraints} (D-M07-02 r2 §12.1).
 *
 * <p>Format v2 preserves exact sorted per-item allowed windows, required/preferred equipment & staff UUIDs,
 * preferred windows, allowed substitutions, same-day/cross-day flags, latestServiceEnd, institutionZone,
 * and a canonical SHA-256 {@code constraintDigest}, while also keeping legacy count keys for backward compatibility.
 *
 * <p>When reading legacy records (without {@code formatVersion >= 2}), any non-zero hard-constraint count
 * (requiredEquipmentCount, requiredStaffCount, allowedWindowItems, allowedSubstitutionsCount) CANNOT be
 * reconstructed and MUST return {@code recoverableHardConstraints = false} so recovery freezes the appointment
 * rather than fabricating constraints.
 */
public final class PatientConstraintCodec {
    public static final int FORMAT_VERSION = 2;

    private static final ObjectMapper MAPPER = new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private PatientConstraintCodec() {}

    public record DecodedConstraints(
        int formatVersion,
        boolean recoverableHardConstraints,
        boolean softPreferencesComplete,
        String unrecoverableReason,
        PatientConstraintInput constraints,
        String constraintDigest
    ) {}

    public static String serializeV2(PatientConstraintInput c) {
        if (c == null) {
            c = PatientConstraintInput.unconstrained(null, 1);
        }
        try {
            var map = new LinkedHashMap<String, Object>();
            map.put("formatVersion", FORMAT_VERSION);
            map.put("topK", c.topK());
            map.put("sameDayRequired", c.sameDayRequired());
            map.put("allowCrossDay", c.allowCrossDay());
            map.put("latestServiceEnd", c.latestServiceEnd() == null ? null : c.latestServiceEnd().toString());
            map.put("institutionZone", c.institutionZone() == null ? null : c.institutionZone().getId());

            map.put("perItemAllowedWindows", encodeIntervalMap(c.perItemAllowedWindows()));
            map.put("requiredStaffIds", encodeUuidSetMap(c.requiredStaffIds()));
            map.put("requiredEquipmentIds", encodeUuidSetMap(c.requiredEquipmentIds()));
            map.put("preferredStaffIds", encodeUuidSetMap(c.preferredStaffIds()));
            map.put("preferredEquipmentIds", encodeUuidSetMap(c.preferredEquipmentIds()));
            map.put("preferredWindows", encodeIntervalMap(c.preferredWindows()));
            map.put("allowedSubstitutions", encodeSubstitutions(c.allowedSubstitutions()));

            // Legacy count fields kept for backward compatibility
            map.put("requiredStaffCount", c.requiredStaffIds().size());
            map.put("requiredEquipmentCount", c.requiredEquipmentIds().size());
            map.put("preferredStaffCount", c.preferredStaffIds().size());
            map.put("preferredEquipmentCount", c.preferredEquipmentIds().size());
            map.put("allowedWindowItems", c.perItemAllowedWindows().size());
            map.put("preferredWindowItems", c.preferredWindows().size());
            map.put("allowedSubstitutionsCount", c.allowedSubstitutions().size());

            String bodyWithoutDigest = MAPPER.writeValueAsString(map);
            map.put("constraintDigest", CanonicalHoldPlan.sha256Hex("CONSTRAINT_V2:" + bodyWithoutDigest));
            return MAPPER.writeValueAsString(map);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize v2 patient constraints", ex);
        }
    }

    public static DecodedConstraints decode(String json) {
        if (json == null || json.isBlank()) {
            return new DecodedConstraints(0, false, false, "MISSING_CONSTRAINTS_JSON", null, null);
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            if (!root.isObject()) {
                return new DecodedConstraints(0, false, false, "MALFORMED_CONSTRAINTS_JSON", null, null);
            }
            int fmt = root.path("formatVersion").asInt(0);
            if (fmt >= FORMAT_VERSION) {
                int topK = Math.max(1, root.path("topK").asInt(1));
                boolean sameDay = root.path("sameDayRequired").asBoolean(false);
                boolean allowCross = root.path("allowCrossDay").asBoolean(true);
                Instant latestEnd = root.path("latestServiceEnd").isTextual()
                    ? Instant.parse(root.path("latestServiceEnd").asText()) : null;
                ZoneId zone = root.path("institutionZone").isTextual()
                    ? ZoneId.of(root.path("institutionZone").asText()) : null;

                var perItemWin = decodeIntervalMap(root.path("perItemAllowedWindows"));
                var reqStaff = decodeUuidSetMap(root.path("requiredStaffIds"));
                var reqEq = decodeUuidSetMap(root.path("requiredEquipmentIds"));
                var prefStaff = decodeUuidSetMap(root.path("preferredStaffIds"));
                var prefEq = decodeUuidSetMap(root.path("preferredEquipmentIds"));
                var prefWin = decodeIntervalMap(root.path("preferredWindows"));
                var subs = decodeSubstitutions(root.path("allowedSubstitutions"));

                var input = new PatientConstraintInput(
                    perItemWin, reqStaff, reqEq, prefStaff, prefEq, prefWin,
                    latestEnd, sameDay, allowCross, zone, topK, subs);
                String storedDigest = root.path("constraintDigest").isTextual() ? root.path("constraintDigest").asText() : null;
                return new DecodedConstraints(fmt, true, true, null, input, storedDigest);
            }

            // Legacy format (< 2): check if empty object "{}" (from legacy appointment_change) or count-only summary
            if (root.isEmpty()) {
                return new DecodedConstraints(0, false, false, "LEGACY_EMPTY_CHANGE_CONSTRAINTS", null, null);
            }
            int reqStaffCnt = root.path("requiredStaffCount").asInt(0);
            int reqEqCnt = root.path("requiredEquipmentCount").asInt(0);
            int allowWinCnt = root.path("allowedWindowItems").asInt(0);
            int allowSubCnt = root.path("allowedSubstitutionsCount").asInt(0);
            if (reqStaffCnt > 0 || reqEqCnt > 0 || allowWinCnt > 0 || allowSubCnt > 0) {
                return new DecodedConstraints(fmt, false, false,
                    "LEGACY_CONSTRAINTS_UNRECOVERABLE(reqEq=" + reqEqCnt + ",reqStaff=" + reqStaffCnt
                        + ",win=" + allowWinCnt + ",sub=" + allowSubCnt + ")",
                    null, null);
            }
            // Zero hard-constraint counts in legacy format: hard constraints are verifiably empty
            int prefStaffCnt = root.path("preferredStaffCount").asInt(0);
            int prefEqCnt = root.path("preferredEquipmentCount").asInt(0);
            int prefWinCnt = root.path("preferredWindowItems").asInt(0);
            boolean softComplete = prefStaffCnt == 0 && prefEqCnt == 0 && prefWinCnt == 0;

            int topK = Math.max(1, root.path("topK").asInt(1));
            boolean sameDay = root.path("sameDayRequired").asBoolean(false);
            boolean allowCross = root.path("allowCrossDay").asBoolean(true);
            Instant latestEnd = root.path("latestServiceEnd").isTextual()
                ? Instant.parse(root.path("latestServiceEnd").asText()) : null;
            var input = new PatientConstraintInput(
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                latestEnd, sameDay, allowCross, null, topK, List.of());
            return new DecodedConstraints(fmt, true, softComplete, null, input, null);
        } catch (Exception ex) {
            return new DecodedConstraints(0, false, false, "PARSE_ERROR:" + ex.getClass().getSimpleName(), null, null);
        }
    }

    private static Map<String, List<Map<String, String>>> encodeIntervalMap(Map<UUID, List<TimeInterval>> src) {
        var out = new TreeMap<String, List<Map<String, String>>>();
        if (src == null) return out;
        for (var e : src.entrySet()) {
            var list = new ArrayList<Map<String, String>>();
            if (e.getValue() != null) {
                var sorted = new ArrayList<>(e.getValue());
                sorted.sort(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end));
                for (var iv : sorted) {
                    var m = new LinkedHashMap<String, String>();
                    m.put("start", iv.start().toString());
                    m.put("end", iv.end().toString());
                    list.add(m);
                }
            }
            out.put(e.getKey().toString(), list);
        }
        return out;
    }

    private static Map<UUID, List<TimeInterval>> decodeIntervalMap(JsonNode node) {
        if (node == null || !node.isObject() || node.isEmpty()) return Map.of();
        var out = new LinkedHashMap<UUID, List<TimeInterval>>();
        var it = node.fields();
        while (it.hasNext()) {
            var e = it.next();
            var list = new ArrayList<TimeInterval>();
            if (e.getValue().isArray()) {
                for (JsonNode iv : e.getValue()) {
                    list.add(new TimeInterval(Instant.parse(iv.path("start").asText()), Instant.parse(iv.path("end").asText())));
                }
            }
            out.put(UUID.fromString(e.getKey()), list);
        }
        return out;
    }

    private static Map<String, List<String>> encodeUuidSetMap(Map<UUID, Set<UUID>> src) {
        var out = new TreeMap<String, List<String>>();
        if (src == null) return out;
        for (var e : src.entrySet()) {
            var list = e.getValue() == null ? List.<String>of()
                : e.getValue().stream().map(UUID::toString).sorted().toList();
            out.put(e.getKey().toString(), list);
        }
        return out;
    }

    private static Map<UUID, Set<UUID>> decodeUuidSetMap(JsonNode node) {
        if (node == null || !node.isObject() || node.isEmpty()) return Map.of();
        var out = new LinkedHashMap<UUID, Set<UUID>>();
        var it = node.fields();
        while (it.hasNext()) {
            var e = it.next();
            var set = new LinkedHashSet<UUID>();
            if (e.getValue().isArray()) {
                for (JsonNode v : e.getValue()) set.add(UUID.fromString(v.asText()));
            }
            out.put(UUID.fromString(e.getKey()), set);
        }
        return out;
    }

    private static List<Map<String, String>> encodeSubstitutions(List<ResourceSearchRequest.Substitution> subs) {
        if (subs == null || subs.isEmpty()) return List.of();
        var sorted = new ArrayList<>(subs);
        sorted.sort(Comparator.comparing((ResourceSearchRequest.Substitution s) -> s.combinationId().toString())
            .thenComparing(s -> s.resourceKind().name())
            .thenComparing(s -> s.sourceId().toString())
            .thenComparing(s -> s.targetId().toString()));
        var out = new ArrayList<Map<String, String>>(sorted.size());
        for (var s : sorted) {
            var m = new LinkedHashMap<String, String>();
            m.put("combinationId", s.combinationId().toString());
            m.put("resourceKind", s.resourceKind().name());
            m.put("sourceId", s.sourceId().toString());
            m.put("targetId", s.targetId().toString());
            out.add(m);
        }
        return out;
    }

    private static List<ResourceSearchRequest.Substitution> decodeSubstitutions(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) return List.of();
        var out = new ArrayList<ResourceSearchRequest.Substitution>(node.size());
        for (JsonNode s : node) {
            out.add(new ResourceSearchRequest.Substitution(
                UUID.fromString(s.path("combinationId").asText()),
                com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind.valueOf(s.path("resourceKind").asText()),
                UUID.fromString(s.path("sourceId").asText()),
                UUID.fromString(s.path("targetId").asText())));
        }
        return out;
    }
}
