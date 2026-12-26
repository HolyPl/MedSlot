package com.medslot.domain.agent;

import com.medslot.domain.agent.ConstraintIr.*;
import com.medslot.domain.agent.ConstraintPatchEngine.OpType;
import com.medslot.domain.agent.ConstraintPatchEngine.PatchOp;
import com.medslot.domain.availability.TimeInterval;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

/**
 * D-M08-02 r2 §10: Pure-Java lossless serialization/deserialization of ConstraintSet & PatchOp
 * to/from plain Map/List trees with input minimization (strips raw free-text quotedText & free labels).
 */
public final class ConstraintIrCodec {

    private ConstraintIrCodec() {}

    public static SourceRef minimizeSourceRef(SourceRef sr) {
        if (sr == null) return new SourceRef("turn-1", 0, 0, null);
        // Strip raw quotedText so zero free-text / synthetic PII is ever persisted in DB/checkpoint (§10.1)
        return new SourceRef(sr.turnId(), sr.startCodePoint(), sr.endCodePoint(), null);
    }

    public static ConstraintSet minimizeForPersistence(ConstraintSet set) {
        List<ConstraintEntry> minEntries = set.constraints().stream()
            .map(c -> new ConstraintEntry(c.id(), c.type(), c.items(), c.value(), c.strength(),
                c.source(), minimizeSourceRef(c.sourceRef()), c.scope(), c.revision(), c.status(), c.relaxation()))
            .toList();
        List<OrderedAlternative> minAlts = set.orderedAlternatives().stream()
            .map(a -> new OrderedAlternative(a.branchId(), a.priorityOrder(), a.branchId(),
                a.localConstraints().stream().map(c -> new ConstraintEntry(c.id(), c.type(), c.items(), c.value(),
                    c.strength(), c.source(), minimizeSourceRef(c.sourceRef()), c.scope(), c.revision(),
                    c.status(), c.relaxation())).toList(),
                a.requiresExplicitConfirm()))
            .toList();
        List<PatchAuditEntry> minHist = set.history().stream()
            .map(h -> new PatchAuditEntry(h.patchId(), h.versionBefore(), h.versionAfter(),
                h.digestBefore(), h.digestAfter(), h.outcome(), ""))
            .toList();
        return new ConstraintSet(set.schemaVersion(), set.setId(), set.version(), set.orderRef(), set.orderRevision(),
            set.itemRefs(), set.policyDigest(), set.zone(), set.anchorAsOf(),
            minEntries, minAlts, set.pending(), minHist);
    }

    public static Map<String, Object> encodeConstraintSet(ConstraintSet rawSet) {
        ConstraintSet set = minimizeForPersistence(rawSet);
        Map<String, Object> m = new TreeMap<>();
        m.put("schemaVersion", set.schemaVersion());
        m.put("setId", set.setId());
        m.put("version", set.version());
        m.put("orderRef", set.orderRef());
        m.put("orderRevision", set.orderRevision());
        m.put("itemRefs", new ArrayList<>(set.itemRefs()));
        m.put("policyDigest", set.policyDigest());
        m.put("zone", set.zone().getId());
        m.put("anchorAsOf", set.anchorAsOf().toString());
        m.put("constraints", set.constraints().stream().map(ConstraintIrCodec::encodeEntry).toList());
        m.put("orderedAlternatives", set.orderedAlternatives().stream().map(ConstraintIrCodec::encodeAlt).toList());
        m.put("pending", new ArrayList<>(set.pending()));
        m.put("history", set.history().stream().map(ConstraintIrCodec::encodeAuditEntry).toList());
        return m;
    }

    @SuppressWarnings("unchecked")
    public static ConstraintSet decodeConstraintSet(Map<String, Object> m) {
        String schemaVer = (String) m.getOrDefault("schemaVersion", ConstraintIr.SCHEMA_VERSION);
        String setId = (String) m.get("setId");
        long version = ((Number) m.get("version")).longValue();
        String orderRef = (String) m.get("orderRef");
        long orderRevision = ((Number) m.get("orderRevision")).longValue();
        Set<String> itemRefs = new TreeSet<>((Collection<String>) m.get("itemRefs"));
        String policyDigest = (String) m.get("policyDigest");
        ZoneId zone = ZoneId.of((String) m.get("zone"));
        Instant anchorAsOf = Instant.parse((String) m.get("anchorAsOf"));

        List<ConstraintEntry> entries = new ArrayList<>();
        for (Object o : (List<Object>) m.getOrDefault("constraints", List.of())) {
            entries.add(decodeEntry((Map<String, Object>) o));
        }
        List<OrderedAlternative> alts = new ArrayList<>();
        for (Object o : (List<Object>) m.getOrDefault("orderedAlternatives", List.of())) {
            alts.add(decodeAlt((Map<String, Object>) o));
        }
        Set<String> pending = new TreeSet<>((Collection<String>) m.getOrDefault("pending", List.of()));
        List<PatchAuditEntry> history = new ArrayList<>();
        for (Object o : (List<Object>) m.getOrDefault("history", List.of())) {
            history.add(decodeAuditEntry((Map<String, Object>) o));
        }
        return new ConstraintSet(schemaVer, setId, version, orderRef, orderRevision,
            itemRefs, policyDigest, zone, anchorAsOf, entries, alts, pending, history);
    }

    public static Map<String, Object> encodeEntry(ConstraintEntry c) {
        Map<String, Object> m = new TreeMap<>();
        m.put("id", c.id());
        m.put("type", c.type().name());
        m.put("items", new ArrayList<>(c.items()));
        m.put("value", encodeValue(c.value()));
        m.put("strength", c.strength().name());
        m.put("source", c.source().name());
        Map<String, Object> sr = new TreeMap<>();
        sr.put("turnId", c.sourceRef().turnId());
        sr.put("startCodePoint", c.sourceRef().startCodePoint());
        sr.put("endCodePoint", c.sourceRef().endCodePoint());
        m.put("sourceRef", sr);
        m.put("scope", c.scope().name());
        m.put("revision", c.revision());
        m.put("status", c.status().name());
        m.put("relaxation", c.relaxation().name());
        return m;
    }

    @SuppressWarnings("unchecked")
    public static ConstraintEntry decodeEntry(Map<String, Object> m) {
        Map<String, Object> srMap = (Map<String, Object>) m.get("sourceRef");
        SourceRef sr = new SourceRef(
            (String) srMap.get("turnId"),
            ((Number) srMap.get("startCodePoint")).intValue(),
            ((Number) srMap.get("endCodePoint")).intValue(),
            null);
        return new ConstraintEntry(
            (String) m.get("id"),
            ConstraintType.valueOf((String) m.get("type")),
            new TreeSet<>((Collection<String>) m.get("items")),
            decodeValue((Map<String, Object>) m.get("value")),
            Strength.valueOf((String) m.get("strength")),
            Source.valueOf((String) m.get("source")),
            sr,
            Scope.valueOf((String) m.get("scope")),
            ((Number) m.get("revision")).intValue(),
            Status.valueOf((String) m.get("status")),
            RelaxationPolicy.valueOf((String) m.get("relaxation")));
    }

    public static Map<String, Object> encodeAlt(OrderedAlternative a) {
        Map<String, Object> m = new TreeMap<>();
        m.put("branchId", a.branchId());
        m.put("priorityOrder", a.priorityOrder());
        m.put("label", a.branchId()); // minimized label — no free text
        m.put("localConstraints", a.localConstraints().stream().map(ConstraintIrCodec::encodeEntry).toList());
        m.put("requiresExplicitConfirm", a.requiresExplicitConfirm());
        return m;
    }

    @SuppressWarnings("unchecked")
    public static OrderedAlternative decodeAlt(Map<String, Object> m) {
        List<ConstraintEntry> local = new ArrayList<>();
        for (Object o : (List<Object>) m.getOrDefault("localConstraints", List.of())) {
            local.add(decodeEntry((Map<String, Object>) o));
        }
        String bid = (String) m.get("branchId");
        return new OrderedAlternative(
            bid,
            ((Number) m.get("priorityOrder")).intValue(),
            (String) m.getOrDefault("label", bid),
            local,
            Boolean.TRUE.equals(m.get("requiresExplicitConfirm")));
    }

    public static Map<String, Object> encodeAuditEntry(PatchAuditEntry d) {
        Map<String, Object> m = new TreeMap<>();
        m.put("patchId", d.patchId());
        m.put("versionBefore", d.versionBefore());
        m.put("versionAfter", d.versionAfter());
        m.put("digestBefore", d.digestBefore());
        m.put("digestAfter", d.digestAfter());
        m.put("outcome", d.outcome());
        m.put("summary", "");
        return m;
    }

    public static PatchAuditEntry decodeAuditEntry(Map<String, Object> m) {
        return new PatchAuditEntry(
            (String) m.get("patchId"),
            ((Number) m.get("versionBefore")).longValue(),
            ((Number) m.get("versionAfter")).longValue(),
            (String) m.get("digestBefore"),
            (String) m.get("digestAfter"),
            (String) m.get("outcome"),
            Objects.toString(m.get("summary"), ""));
    }

    public static Map<String, Object> encodeValue(ConstraintValue v) {
        Map<String, Object> m = new TreeMap<>();
        if (v == null) return m;
        if (v.windows() != null) {
            List<Map<String, Object>> ws = new ArrayList<>();
            for (TimeInterval ti : v.windows()) {
                Map<String, Object> wm = new TreeMap<>();
                wm.put("start", ti.start().toString());
                wm.put("end", ti.end().toString());
                ws.add(wm);
            }
            m.put("windows", ws);
        }
        if (v.instant() != null) m.put("instant", v.instant().toString());
        if (v.inclusive() != null) m.put("inclusive", v.inclusive());
        if (v.resourceAliases() != null) m.put("resourceAliases", new ArrayList<>(v.resourceAliases()));
        if (v.flag() != null) m.put("flag", v.flag());
        return m;
    }

    @SuppressWarnings("unchecked")
    public static ConstraintValue decodeValue(Map<String, Object> m) {
        if (m == null || m.isEmpty()) return null;
        if (m.containsKey("windows") && m.get("windows") != null) {
            List<TimeInterval> ws = new ArrayList<>();
            for (Object o : (List<Object>) m.get("windows")) {
                Map<String, Object> wm = (Map<String, Object>) o;
                ws.add(new TimeInterval(Instant.parse((String) wm.get("start")), Instant.parse((String) wm.get("end"))));
            }
            return ConstraintValue.ofWindows(ws);
        }
        if (m.containsKey("instant") && m.get("instant") != null) {
            boolean inc = m.get("inclusive") == null || Boolean.TRUE.equals(m.get("inclusive"));
            return ConstraintValue.ofInstant(Instant.parse((String) m.get("instant")), inc);
        }
        if (m.containsKey("resourceAliases") && m.get("resourceAliases") != null) {
            return ConstraintValue.ofResources(new TreeSet<>((Collection<String>) m.get("resourceAliases")));
        }
        if (m.containsKey("flag") && m.get("flag") != null) {
            return ConstraintValue.ofFlag(Boolean.TRUE.equals(m.get("flag")));
        }
        return null;
    }

    public static Map<String, Object> encodePatchOp(PatchOp op) {
        Map<String, Object> m = new TreeMap<>();
        m.put("opType", op.opType().name());
        if (op.targetConstraintId() != null) m.put("targetConstraintId", op.targetConstraintId());
        if (op.type() != null) m.put("type", op.type().name());
        if (op.items() != null) m.put("items", new ArrayList<>(op.items()));
        if (op.value() != null) m.put("value", encodeValue(op.value()));
        if (op.strength() != null) m.put("strength", op.strength().name());
        if (op.relaxation() != null) m.put("relaxation", op.relaxation().name());
        if (op.alternativeToAdd() != null) m.put("alternativeToAdd", encodeAlt(op.alternativeToAdd()));
        if (op.newAlternativeOrder() != null) m.put("newAlternativeOrder", op.newAlternativeOrder());
        return m;
    }

    @SuppressWarnings("unchecked")
    public static PatchOp decodePatchOp(Map<String, Object> m) {
        OpType opType = OpType.valueOf((String) m.get("opType"));
        String targetId = (String) m.get("targetConstraintId");
        ConstraintType type = m.get("type") == null ? null : ConstraintType.valueOf((String) m.get("type"));
        Set<String> items = m.get("items") == null ? null : new TreeSet<>((Collection<String>) m.get("items"));
        ConstraintValue val = m.get("value") == null ? null : decodeValue((Map<String, Object>) m.get("value"));
        Strength strength = m.get("strength") == null ? null : Strength.valueOf((String) m.get("strength"));
        RelaxationPolicy relax = m.get("relaxation") == null ? null : RelaxationPolicy.valueOf((String) m.get("relaxation"));
        OrderedAlternative alt = m.get("alternativeToAdd") == null ? null : decodeAlt((Map<String, Object>) m.get("alternativeToAdd"));
        List<String> order = m.get("newAlternativeOrder") == null ? null : List.copyOf((Collection<String>) m.get("newAlternativeOrder"));
        return new PatchOp(opType, targetId, type, items, val, strength, relax, alt, order);
    }

    public static List<Map<String, Object>> encodePatchOps(List<PatchOp> ops) {
        return ops == null ? List.of() : ops.stream().map(ConstraintIrCodec::encodePatchOp).toList();
    }

    @SuppressWarnings("unchecked")
    public static List<PatchOp> decodePatchOps(List<Object> raw) {
        if (raw == null) return List.of();
        List<PatchOp> out = new ArrayList<>(raw.size());
        for (Object o : raw) out.add(decodePatchOp((Map<String, Object>) o));
        return List.copyOf(out);
    }
}
