package com.medslot.domain.agent;

import com.medslot.domain.availability.TimeInterval;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

/**
 * D-M08-01 §3: Strict Constraint IR v1 domain model and canonical SHA-256 domain-separated digest (IR_V1).
 *
 * <p>All identifiers are session-scoped aliases (o1, i1, eq1, st1, c1, alt0) — never raw UUIDs, tokens,
 * tenantIds, or patientIds. Digests use UTF-8 NFC length-prefixed encoding with UTC microseconds,
 * sorted unique sets, order-preserving lists, and explicit null vs empty distinction.
 */
public final class ConstraintIr {
    public static final String SCHEMA_VERSION = "1.0";
    public static final String DIGEST_DOMAIN = "IR_V1";
    public static final int MAX_INPUT_CODE_POINTS = 1024;
    public static final int MAX_ACTIVE_CONSTRAINTS = 32;
    public static final int MAX_PATCH_OPS = 8;
    public static final int MAX_ORDERED_ALTERNATIVES = 3;
    public static final int MAX_ITEMS = 10;
    public static final int MAX_WINDOW_DAYS = 7;

    private ConstraintIr() {}

    public enum ConstraintType {
        ALLOWED_WINDOWS,
        LATEST_FINISH,
        EARLIEST_START,
        SAME_DAY,
        ALLOW_CROSS_DAY,
        REQUIRED_EQUIPMENT,
        PREFERRED_EQUIPMENT,
        REQUIRED_STAFF,
        PREFERRED_STAFF,
        PREFERRED_WINDOWS
    }

    public enum Strength { HARD, SOFT, PENDING }

    public enum Source { SYSTEM_LOCKED, USER_DRAFT, USER_CONFIRMED }

    public enum Status { ACTIVE, REVOKED, SUPERSEDED }

    public enum RelaxationPolicy { NEVER, USER_CONFIRM_REQUIRED, DISCUSSABLE }

    public enum Scope { CURRENT_RUN }

    public record SourceRef(String turnId, int startCodePoint, int endCodePoint, String quotedText) {
        public SourceRef {
            if (turnId == null || turnId.isBlank() || turnId.length() > 32) {
                throw new IllegalArgumentException("invalid turnId");
            }
            if (startCodePoint < 0 || endCodePoint < startCodePoint || endCodePoint > MAX_INPUT_CODE_POINTS) {
                throw new IllegalArgumentException("invalid code point span");
            }
            quotedText = quotedText == null ? null : Normalizer.normalize(quotedText, Normalizer.Form.NFC);
        }

        public boolean matchesUtterance(String utterance) {
            if (utterance == null || quotedText == null) return true;
            String nfc = Normalizer.normalize(utterance, Normalizer.Form.NFC);
            int totalCp = nfc.codePointCount(0, nfc.length());
            if (endCodePoint > totalCp) return false;
            int sIdx = nfc.offsetByCodePoints(0, startCodePoint);
            int eIdx = nfc.offsetByCodePoints(0, endCodePoint);
            return nfc.substring(sIdx, eIdx).equals(quotedText);
        }
    }

    public record ConstraintValue(
        Instant instant,
        Boolean inclusive,
        List<TimeInterval> windows,
        Set<String> resourceAliases,
        Boolean flag
    ) {
        public ConstraintValue {
            if (windows != null) {
                for (TimeInterval w : windows) {
                    if (w == null || !w.start().isBefore(w.end())) {
                        throw new IllegalArgumentException("invalid time window");
                    }
                }
                windows = List.copyOf(windows);
            }
            if (resourceAliases != null) {
                var sorted = new TreeSet<String>();
                for (String a : resourceAliases) {
                    if (a == null || !a.matches("^(eq|st|rm)[1-9][0-9]*$")) {
                        throw new IllegalArgumentException("invalid resource alias: " + a);
                    }
                    sorted.add(a);
                }
                resourceAliases = Collections.unmodifiableSet(sorted);
            }
        }

        public static ConstraintValue ofInstant(Instant instant, boolean inclusive) {
            return new ConstraintValue(Objects.requireNonNull(instant), inclusive, null, null, null);
        }

        public static ConstraintValue ofWindows(List<TimeInterval> windows) {
            if (windows == null || windows.isEmpty()) throw new IllegalArgumentException("windows required");
            return new ConstraintValue(null, null, windows, null, null);
        }

        public static ConstraintValue ofResources(Collection<String> aliases) {
            if (aliases == null || aliases.isEmpty()) throw new IllegalArgumentException("resource aliases required");
            return new ConstraintValue(null, null, null, new TreeSet<>(aliases), null);
        }

        public static ConstraintValue ofFlag(boolean flag) {
            return new ConstraintValue(null, null, null, null, flag);
        }
    }

    public record ConstraintEntry(
        String id,
        ConstraintType type,
        Set<String> items,
        ConstraintValue value,
        Strength strength,
        Source source,
        SourceRef sourceRef,
        Scope scope,
        int revision,
        Status status,
        RelaxationPolicy relaxation
    ) {
        public ConstraintEntry {
            if (id == null || !id.matches("^c[1-9][0-9]*$")) {
                throw new IllegalArgumentException("invalid constraint id: " + id);
            }
            Objects.requireNonNull(type, "type");
            if (items == null || items.isEmpty() || items.size() > MAX_ITEMS) {
                throw new IllegalArgumentException("invalid items set");
            }
            var sortedItems = new TreeSet<String>();
            for (String it : items) {
                if (it == null || !it.matches("^i[1-9][0-9]*$")) {
                    throw new IllegalArgumentException("invalid item alias: " + it);
                }
                sortedItems.add(it);
            }
            items = Collections.unmodifiableSet(sortedItems);
            Objects.requireNonNull(value, "value");
            Objects.requireNonNull(strength, "strength");
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(sourceRef, "sourceRef");
            Objects.requireNonNull(scope, "scope");
            if (revision < 1) throw new IllegalArgumentException("revision must be >= 1");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(relaxation, "relaxation");
            validateValueMatchesType(type, value);
        }

        public boolean isActive() {
            return status == Status.ACTIVE;
        }

        /** Restrictive entries include both HARD and PENDING-hard drafts (never omit pending to widen results). */
        public boolean isRestrictive() {
            return isActive() && (strength == Strength.HARD || strength == Strength.PENDING);
        }

        private static void validateValueMatchesType(ConstraintType t, ConstraintValue v) {
            switch (t) {
                case LATEST_FINISH, EARLIEST_START -> {
                    if (v.instant() == null || v.inclusive() == null) {
                        throw new IllegalArgumentException(t + " requires instant and inclusive");
                    }
                }
                case ALLOWED_WINDOWS, PREFERRED_WINDOWS -> {
                    if (v.windows() == null || v.windows().isEmpty()) {
                        throw new IllegalArgumentException(t + " requires non-empty windows");
                    }
                }
                case REQUIRED_EQUIPMENT, PREFERRED_EQUIPMENT, REQUIRED_STAFF, PREFERRED_STAFF -> {
                    if (v.resourceAliases() == null || v.resourceAliases().isEmpty()) {
                        throw new IllegalArgumentException(t + " requires non-empty resourceAliases");
                    }
                }
                case SAME_DAY, ALLOW_CROSS_DAY -> {
                    if (v.flag() == null) {
                        throw new IllegalArgumentException(t + " requires boolean flag");
                    }
                }
            }
        }
    }

    public record OrderedAlternative(
        String branchId,
        int priorityOrder,
        String label,
        List<ConstraintEntry> localConstraints,
        boolean requiresExplicitConfirm
    ) {
        public OrderedAlternative {
            if (branchId == null || !branchId.matches("^alt[0-2]$")) {
                throw new IllegalArgumentException("invalid branchId: " + branchId);
            }
            if (priorityOrder < 0 || priorityOrder >= MAX_ORDERED_ALTERNATIVES) {
                throw new IllegalArgumentException("invalid priorityOrder: " + priorityOrder);
            }
            if (label == null || label.isBlank() || label.length() > 128) {
                throw new IllegalArgumentException("invalid alternative label");
            }
            label = Normalizer.normalize(label, Normalizer.Form.NFC);
            localConstraints = localConstraints == null ? List.of() : List.copyOf(localConstraints);
        }
    }

    public record PatchAuditEntry(
        String patchId,
        long versionBefore,
        long versionAfter,
        String digestBefore,
        String digestAfter,
        String outcome,
        String summary
    ) {}

    public record ConstraintSet(
        String schemaVersion,
        String setId,
        long version,
        String orderRef,
        long orderRevision,
        Set<String> itemRefs,
        String policyDigest,
        ZoneId zone,
        Instant anchorAsOf,
        List<ConstraintEntry> constraints,
        List<OrderedAlternative> orderedAlternatives,
        Set<String> pending,
        List<PatchAuditEntry> history
    ) {
        public ConstraintSet {
            if (!SCHEMA_VERSION.equals(schemaVersion)) {
                throw new IllegalArgumentException("unsupported schemaVersion: " + schemaVersion);
            }
            if (setId == null || setId.isBlank() || setId.length() > 64) {
                throw new IllegalArgumentException("invalid setId");
            }
            if (version < 1) throw new IllegalArgumentException("version must be >= 1");
            if (orderRef == null || !orderRef.matches("^o[1-9][0-9]*$")) {
                throw new IllegalArgumentException("invalid orderRef: " + orderRef);
            }
            if (orderRevision < 1) throw new IllegalArgumentException("orderRevision must be >= 1");
            if (itemRefs == null || itemRefs.isEmpty() || itemRefs.size() > MAX_ITEMS) {
                throw new IllegalArgumentException("invalid itemRefs");
            }
            var sortedItems = new TreeSet<String>();
            for (String it : itemRefs) {
                if (it == null || !it.matches("^i[1-9][0-9]*$")) {
                    throw new IllegalArgumentException("invalid itemRef: " + it);
                }
                sortedItems.add(it);
            }
            itemRefs = Collections.unmodifiableSet(sortedItems);
            if (policyDigest == null || !policyDigest.matches("^[0-9a-f]{64}$")) {
                throw new IllegalArgumentException("invalid policyDigest");
            }
            Objects.requireNonNull(zone, "zone");
            Objects.requireNonNull(anchorAsOf, "anchorAsOf");
            constraints = constraints == null ? List.of() : List.copyOf(constraints);
            long activeCount = constraints.stream().filter(ConstraintEntry::isActive).count();
            if (activeCount > MAX_ACTIVE_CONSTRAINTS) {
                throw new IllegalArgumentException("active constraints exceed limit " + MAX_ACTIVE_CONSTRAINTS);
            }
            // Verify all constraint item references belong to this order's itemRefs
            for (ConstraintEntry c : constraints) {
                if (!itemRefs.containsAll(c.items())) {
                    throw new IllegalArgumentException("constraint " + c.id() + " references unknown item");
                }
            }
            orderedAlternatives = orderedAlternatives == null ? List.of() : List.copyOf(orderedAlternatives);
            if (orderedAlternatives.size() > MAX_ORDERED_ALTERNATIVES) {
                throw new IllegalArgumentException("orderedAlternatives exceed limit " + MAX_ORDERED_ALTERNATIVES);
            }
            for (OrderedAlternative alt : orderedAlternatives) {
                for (ConstraintEntry lc : alt.localConstraints()) {
                    if (!itemRefs.containsAll(lc.items())) {
                        throw new IllegalArgumentException("alternative " + alt.branchId() + " references unknown item");
                    }
                }
            }
            pending = pending == null ? Set.of() : Collections.unmodifiableSet(new TreeSet<>(pending));
            history = history == null ? List.of() : List.copyOf(history);
        }

        public static ConstraintSet initial(String setId, String orderRef, long orderRevision,
                                            Set<String> itemRefs, String policyDigest,
                                            ZoneId zone, Instant anchorAsOf) {
            return new ConstraintSet(SCHEMA_VERSION, setId, 1L, orderRef, orderRevision,
                itemRefs, policyDigest, zone, anchorAsOf, List.of(), List.of(), Set.of(), List.of());
        }

        public int nextConstraintSequence() {
            int max = 0;
            for (ConstraintEntry c : constraints) {
                max = Math.max(max, Integer.parseInt(c.id().substring(1)));
            }
            for (OrderedAlternative alt : orderedAlternatives) {
                for (ConstraintEntry c : alt.localConstraints()) {
                    max = Math.max(max, Integer.parseInt(c.id().substring(1)));
                }
            }
            return max + 1;
        }

        /**
         * Domain-separated SHA-256 canonical digest (IR_V1) matching both Java and Python golden vectors.
         */
        public String canonicalDigest() {
            CanonicalEncoder enc = new CanonicalEncoder();
            enc.str(DIGEST_DOMAIN);
            enc.str(schemaVersion);
            enc.str(orderRef);
            enc.num(orderRevision);
            enc.strSet(itemRefs);
            enc.str(policyDigest);
            enc.str(zone.getId());
            enc.micros(anchorAsOf);

            // Constraints sorted deterministically by logical id
            List<ConstraintEntry> sortedEntries = constraints.stream()
                .sorted(Comparator.comparing(ConstraintEntry::id))
                .toList();
            enc.num(sortedEntries.size());
            for (ConstraintEntry c : sortedEntries) {
                encodeEntry(enc, c);
            }

            // Ordered alternatives preserve explicit priority order
            enc.num(orderedAlternatives.size());
            for (OrderedAlternative alt : orderedAlternatives) {
                enc.str(alt.branchId());
                enc.num(alt.priorityOrder());
                enc.str(alt.label());
                enc.bool(alt.requiresExplicitConfirm());
                List<ConstraintEntry> sortedLocal = alt.localConstraints().stream()
                    .sorted(Comparator.comparing(ConstraintEntry::id))
                    .toList();
                enc.num(sortedLocal.size());
                for (ConstraintEntry lc : sortedLocal) {
                    encodeEntry(enc, lc);
                }
            }

            enc.strSet(pending);
            return enc.sha256Hex();
        }

        private static void encodeEntry(CanonicalEncoder enc, ConstraintEntry c) {
            enc.str(c.id());
            enc.str(c.type().name());
            enc.strSet(c.items());
            enc.str(c.strength().name());
            enc.str(c.source().name());
            enc.str(c.scope().name());
            enc.num(c.revision());
            enc.str(c.status().name());
            enc.str(c.relaxation().name());
            // SourceRef (turnId & span, excluding free-text explanation)
            enc.str(c.sourceRef().turnId());
            enc.num(c.sourceRef().startCodePoint());
            enc.num(c.sourceRef().endCodePoint());
            // Value with explicit null vs empty tags
            ConstraintValue v = c.value();
            if (v.instant() == null) {
                enc.tag("N");
            } else {
                enc.tag("I");
                enc.micros(v.instant());
            }
            if (v.inclusive() == null) {
                enc.tag("N");
            } else {
                enc.tag("B");
                enc.bool(v.inclusive());
            }
            if (v.windows() == null) {
                enc.tag("N");
            } else {
                enc.tag("W");
                // Canonicalize windows by merging overlapping/adjacent intervals and sorting ascending
                List<TimeInterval> normW = normalizeWindows(v.windows());
                enc.num(normW.size());
                for (TimeInterval w : normW) {
                    enc.micros(w.start());
                    enc.micros(w.end());
                }
            }
            if (v.resourceAliases() == null) {
                enc.tag("N");
            } else {
                enc.tag("R");
                enc.strSet(v.resourceAliases());
            }
            if (v.flag() == null) {
                enc.tag("N");
            } else {
                enc.tag("F");
                enc.bool(v.flag());
            }
        }
    }

    /** Merges overlapping or adjacent half-open intervals [a, b) into sorted disjoint canonical form. */
    public static List<TimeInterval> normalizeWindows(List<TimeInterval> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<TimeInterval> sorted = raw.stream()
            .sorted(Comparator.comparing(TimeInterval::start).thenComparing(TimeInterval::end))
            .toList();
        List<TimeInterval> merged = new ArrayList<>();
        TimeInterval cur = sorted.getFirst();
        for (int i = 1; i < sorted.size(); i++) {
            TimeInterval next = sorted.get(i);
            if (!next.start().isAfter(cur.end())) {
                Instant end = next.end().isAfter(cur.end()) ? next.end() : cur.end();
                cur = new TimeInterval(cur.start(), end);
            } else {
                merged.add(cur);
                cur = next;
            }
        }
        merged.add(cur);
        return List.copyOf(merged);
    }

    public static long toEpochMicros(Instant instant) {
        return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), 1_000_000L), instant.getNano() / 1_000L);
    }

    public static Instant fromEpochMicros(long micros) {
        long sec = Math.floorDiv(micros, 1_000_000L);
        long rem = Math.floorMod(micros, 1_000_000L);
        return Instant.ofEpochSecond(sec, rem * 1_000L);
    }

    /** Length-prefixed UTF-8 NFC SHA-256 encoder (exact mirror of Python canonical_encoder). */
    public static final class CanonicalEncoder {
        private final StringBuilder sb = new StringBuilder();

        public void tag(String t) {
            sb.append(t).append('|');
        }

        public void str(String s) {
            if (s == null) {
                sb.append("null|");
                return;
            }
            String nfc = Normalizer.normalize(s, Normalizer.Form.NFC);
            byte[] bytes = nfc.getBytes(StandardCharsets.UTF_8);
            sb.append(bytes.length).append(':').append(nfc).append('|');
        }

        public void num(long n) {
            sb.append('#').append(n).append('|');
        }

        public void bool(boolean b) {
            sb.append(b ? "T|" : "F|");
        }

        public void micros(Instant instant) {
            sb.append('@').append(toEpochMicros(instant)).append('|');
        }

        public void strSet(Collection<String> values) {
            List<String> sorted = new ArrayList<>(new TreeSet<>(values));
            sb.append('{').append(sorted.size()).append(':');
            for (String v : sorted) {
                str(v);
            }
            sb.append("}|");
        }

        public String encodedPayload() {
            return sb.toString();
        }

        public String sha256Hex() {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] hash = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder(64);
                for (byte b : hash) {
                    hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                    hex.append(Character.forDigit(b & 0xF, 16));
                }
                return hex.toString();
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
