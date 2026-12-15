package com.medslot.domain.availability;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.util.*;

/**
 * Pure Java binary codec for UTC-day UNIT planned free-time slices (D-M03-03 §3.1).
 *
 * <p>Format v1 (big-endian, max 64 KiB):
 * <ul>
 *   <li>Header (72 bytes): magic(4="MSC2"), format(4=1), tenantUuid(16), unitUuid(16),
 *       epochDay(8), deltaMicros(8), N(4), version(8), fragmentCount(4).</li>
 *   <li>F bitmap: ceil(N/8) bytes, Redis bit order (bit i -> byte[i>>>3] & (0x80 >>> (i&7))).</li>
 *   <li>P bitmap: ceil(N/8) bytes, mutually exclusive with F (F & P == 0).</li>
 *   <li>Fragments: fragmentCount * 20 bytes, each (slotIndex:4, startOffsetUs:8, endOffsetUs:8),
 *       strictly sorted by (slotIndex, startOffsetUs), non-overlapping, 0 <= l < r <= deltaMicros.</li>
 *   <li>Trailer: 32-byte SHA-256 over all preceding bytes.</li>
 * </ul>
 *
 * <p>Invertibility invariant: Decode(Encode(S)) == S (0 symmetric difference).
 */
public final class UnitDayPlanCodec {
    public static final int MAGIC = 0x4D534332; // "MSC2"
    public static final int FORMAT_V1 = 1;
    public static final int HEADER_BYTES = 72;
    public static final int TRAILER_BYTES = 32;
    public static final int MAX_ENCODED_BYTES = 65_536;
    public static final long UTC_DAY_MICROS = 86_400_000_000L;

    public record Fragment(int slotIndex, long startOffsetUs, long endOffsetUs) {}

    public record EncodedSlice(
        UUID tenantId,
        UUID unitId,
        LocalDate utcDay,
        long deltaMicros,
        int slotCount,
        long version,
        String sha256Hex,
        byte[] bytes
    ) {}

    public record DecodedSlice(
        UUID tenantId,
        UUID unitId,
        LocalDate utcDay,
        long deltaMicros,
        int slotCount,
        long version,
        String sha256Hex,
        List<TimeInterval> freeSegments
    ) {}

    private UnitDayPlanCodec() {}

    /** Encodes a UTC-day planned free slice from busy intervals (active resource_allocation clipped to [dayStart, dayEnd)). */
    public static EncodedSlice encodeFromBusy(UUID tenantId, UUID unitId, LocalDate utcDay,
                                              long deltaMicros, long version, List<TimeInterval> busyIntervals) {
        Instant dayStart = utcDay.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant dayEnd = utcDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        var free = new ExactAvailability().findWindows(List.of(new TimeInterval(dayStart, dayEnd)), busyIntervals, Duration.ofNanos(1));
        return encodeFromFree(tenantId, unitId, utcDay, deltaMicros, version, free);
    }

    /** Encodes a UTC-day planned free slice from already-merged free intervals within [dayStart, dayEnd). */
    public static EncodedSlice encodeFromFree(UUID tenantId, UUID unitId, LocalDate utcDay,
                                              long deltaMicros, long version, List<TimeInterval> rawFree) {
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(unitId, "unitId");
        Objects.requireNonNull(utcDay, "utcDay");
        if (deltaMicros <= 0 || UTC_DAY_MICROS % deltaMicros != 0) {
            throw new IllegalArgumentException("deltaMicros must evenly divide UTC day: " + deltaMicros);
        }
        if (version <= 0) throw new IllegalArgumentException("version must be > 0");
        int n = (int) (UTC_DAY_MICROS / deltaMicros);
        int bitmapBytes = (n + 7) >>> 3;

        Instant dayStart = utcDay.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant dayEnd = utcDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        // Clip and merge free segments strictly within [dayStart, dayEnd)
        var clipped = new ArrayList<TimeInterval>(rawFree.size());
        for (TimeInterval iv : rawFree) {
            Instant s = iv.start().isBefore(dayStart) ? dayStart : iv.start();
            Instant e = iv.end().isAfter(dayEnd) ? dayEnd : iv.end();
            if (s.isBefore(e)) clipped.add(new TimeInterval(s, e));
        }
        var merged = new ExactAvailability().findWindows(clipped, List.of(), Duration.ofNanos(1));

        byte[] fBits = new byte[bitmapBytes];
        byte[] pBits = new byte[bitmapBytes];
        var fragsBySlot = new TreeMap<Integer, List<long[]>>();

        for (TimeInterval iv : merged) {
            long l = BitSetTimeGrid.microsBetween(dayStart, iv.start());
            long r = BitSetTimeGrid.microsBetween(dayStart, iv.end());
            if (l < 0 || r > UTC_DAY_MICROS || l >= r) continue;
            int i = (int) (l / deltaMicros);
            int j = (int) ((r - 1L) / deltaMicros);
            if (i == j) {
                long slotLo = i * deltaMicros;
                long lo = l - slotLo;
                long hi = r - slotLo;
                if (lo == 0L && hi == deltaMicros) {
                    setRedisBit(fBits, i);
                } else {
                    fragsBySlot.computeIfAbsent(i, k -> new ArrayList<>()).add(new long[]{lo, hi});
                }
            } else {
                // Left partial or full slot i
                long leftLo = l - i * deltaMicros;
                if (leftLo == 0L) {
                    setRedisBit(fBits, i);
                } else {
                    fragsBySlot.computeIfAbsent(i, k -> new ArrayList<>()).add(new long[]{leftLo, deltaMicros});
                }
                // Middle full slots [i+1, j)
                for (int m = i + 1; m < j; m++) {
                    setRedisBit(fBits, m);
                }
                // Right partial or full slot j
                long rightHi = r - j * deltaMicros;
                if (rightHi == deltaMicros) {
                    setRedisBit(fBits, j);
                } else {
                    fragsBySlot.computeIfAbsent(j, k -> new ArrayList<>()).add(new long[]{0L, rightHi});
                }
            }
        }

        // Normalize per-slot fragments; promote full-slot coverage to F and clear P/fragments.
        var finalFrags = new ArrayList<Fragment>();
        for (var entry : fragsBySlot.entrySet()) {
            int slot = entry.getKey();
            var list = entry.getValue();
            list.sort(Comparator.comparingLong(a -> a[0]));
            var coalesced = new ArrayList<long[]>();
            long[] cur = list.getFirst();
            for (int k = 1; k < list.size(); k++) {
                long[] nxt = list.get(k);
                if (nxt[0] <= cur[1]) {
                    cur[1] = Math.max(cur[1], nxt[1]);
                } else {
                    coalesced.add(cur);
                    cur = nxt;
                }
            }
            coalesced.add(cur);
            if (coalesced.size() == 1 && coalesced.getFirst()[0] == 0L && coalesced.getFirst()[1] == deltaMicros) {
                setRedisBit(fBits, slot);
            } else {
                setRedisBit(pBits, slot);
                for (long[] seg : coalesced) {
                    finalFrags.add(new Fragment(slot, seg[0], seg[1]));
                }
            }
        }

        int totalBytes = HEADER_BYTES + 2 * bitmapBytes + finalFrags.size() * 20 + TRAILER_BYTES;
        if (totalBytes > MAX_ENCODED_BYTES) {
            throw new IllegalStateException("encoded slice exceeds 64KiB cap: " + totalBytes);
        }

        ByteBuffer buf = ByteBuffer.allocate(totalBytes).order(ByteOrder.BIG_ENDIAN);
        buf.putInt(MAGIC);
        buf.putInt(FORMAT_V1);
        buf.putLong(tenantId.getMostSignificantBits());
        buf.putLong(tenantId.getLeastSignificantBits());
        buf.putLong(unitId.getMostSignificantBits());
        buf.putLong(unitId.getLeastSignificantBits());
        buf.putLong(utcDay.toEpochDay());
        buf.putLong(deltaMicros);
        buf.putInt(n);
        buf.putLong(version);
        buf.putInt(finalFrags.size());
        buf.put(fBits);
        buf.put(pBits);
        for (Fragment fr : finalFrags) {
            buf.putInt(fr.slotIndex());
            buf.putLong(fr.startOffsetUs());
            buf.putLong(fr.endOffsetUs());
        }
        byte[] arr = buf.array();
        byte[] sha = sha256(arr, 0, totalBytes - TRAILER_BYTES);
        System.arraycopy(sha, 0, arr, totalBytes - TRAILER_BYTES, TRAILER_BYTES);
        return new EncodedSlice(tenantId, unitId, utcDay, deltaMicros, n, version, toHex(sha), arr);
    }

    /** Strictly validates and decodes a binary v1 slice back into merged UTC free intervals. */
    public static DecodedSlice decode(byte[] data, UUID expectedTenant, UUID expectedUnit,
                                      LocalDate expectedDay, long expectedDeltaMicros, long expectedVersion) {
        if (data == null || data.length < HEADER_BYTES + TRAILER_BYTES || data.length > MAX_ENCODED_BYTES) {
            throw new IllegalArgumentException("invalid slice length");
        }
        byte[] expectedSha = sha256(data, 0, data.length - TRAILER_BYTES);
        for (int i = 0; i < TRAILER_BYTES; i++) {
            if (data[data.length - TRAILER_BYTES + i] != expectedSha[i]) {
                throw new IllegalArgumentException("slice SHA-256 mismatch");
            }
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        int magic = buf.getInt();
        int format = buf.getInt();
        if (magic != MAGIC || format != FORMAT_V1) {
            throw new IllegalArgumentException("unsupported slice magic/format");
        }
        UUID tenantId = new UUID(buf.getLong(), buf.getLong());
        UUID unitId = new UUID(buf.getLong(), buf.getLong());
        LocalDate utcDay = LocalDate.ofEpochDay(buf.getLong());
        long deltaMicros = buf.getLong();
        int n = buf.getInt();
        long version = buf.getLong();
        int fragCount = buf.getInt();

        if (!tenantId.equals(expectedTenant) || !unitId.equals(expectedUnit) || !utcDay.equals(expectedDay)
            || deltaMicros != expectedDeltaMicros || version != expectedVersion) {
            throw new IllegalArgumentException("slice metadata does not match expected key/version");
        }
        if (deltaMicros <= 0 || UTC_DAY_MICROS % deltaMicros != 0 || n != (int) (UTC_DAY_MICROS / deltaMicros) || fragCount < 0) {
            throw new IllegalArgumentException("invalid slice grid metadata");
        }
        int bitmapBytes = (n + 7) >>> 3;
        int expectedLen = HEADER_BYTES + 2 * bitmapBytes + fragCount * 20 + TRAILER_BYTES;
        if (data.length != expectedLen) {
            throw new IllegalArgumentException("slice byte length mismatch");
        }
        byte[] fBits = new byte[bitmapBytes];
        byte[] pBits = new byte[bitmapBytes];
        buf.get(fBits);
        buf.get(pBits);

        // Verify F & P disjoint and trailing pad bits == 0
        for (int i = 0; i < bitmapBytes; i++) {
            if ((fBits[i] & pBits[i]) != 0) throw new IllegalArgumentException("F and P bits overlap");
        }
        int remBits = n & 7;
        if (remBits != 0) {
            int padMask = (1 << (8 - remBits)) - 1;
            if ((fBits[bitmapBytes - 1] & padMask) != 0 || (pBits[bitmapBytes - 1] & padMask) != 0) {
                throw new IllegalArgumentException("non-zero trailing pad bits");
            }
        }

        // Decode F runs
        Instant dayStart = utcDay.atStartOfDay(ZoneOffset.UTC).toInstant();
        var raw = new ArrayList<TimeInterval>();
        int runStart = -1;
        for (int i = 0; i < n; i++) {
            if (getRedisBit(fBits, i)) {
                if (runStart < 0) runStart = i;
            } else if (runStart >= 0) {
                raw.add(new TimeInterval(
                    BitSetTimeGrid.addMicros(dayStart, runStart * deltaMicros),
                    BitSetTimeGrid.addMicros(dayStart, i * deltaMicros)));
                runStart = -1;
            }
        }
        if (runStart >= 0) {
            raw.add(new TimeInterval(
                BitSetTimeGrid.addMicros(dayStart, runStart * deltaMicros),
                BitSetTimeGrid.addMicros(dayStart, n * deltaMicros)));
        }

        // Decode & validate fragments against P bitmap
        var seenPSlots = new BitSet(n);
        int prevSlot = -1;
        long prevEnd = -1;
        for (int k = 0; k < fragCount; k++) {
            int slot = buf.getInt();
            long lo = buf.getLong();
            long hi = buf.getLong();
            if (slot < 0 || slot >= n || !getRedisBit(pBits, slot)) {
                throw new IllegalArgumentException("fragment slot not marked in P: " + slot);
            }
            if (lo < 0 || hi > deltaMicros || lo >= hi) {
                throw new IllegalArgumentException("invalid fragment offsets");
            }
            if (slot < prevSlot || (slot == prevSlot && lo <= prevEnd)) {
                throw new IllegalArgumentException("unsorted or overlapping fragments");
            }
            seenPSlots.set(slot);
            prevSlot = slot;
            prevEnd = hi;
            long base = slot * deltaMicros;
            raw.add(new TimeInterval(
                BitSetTimeGrid.addMicros(dayStart, base + lo),
                BitSetTimeGrid.addMicros(dayStart, base + hi)));
        }
        // Every P=1 bit must have at least one fragment
        for (int i = 0; i < n; i++) {
            if (getRedisBit(pBits, i) && !seenPSlots.get(i)) {
                throw new IllegalArgumentException("P bit set without fragments at slot " + i);
            }
        }

        var merged = new ExactAvailability().findWindows(raw, List.of(), Duration.ofNanos(1));
        return new DecodedSlice(tenantId, unitId, utcDay, deltaMicros, n, version, toHex(expectedSha), merged);
    }

    public static void setRedisBit(byte[] bytes, int bitIndex) {
        bytes[bitIndex >>> 3] |= (byte) (0x80 >>> (bitIndex & 7));
    }

    public static boolean getRedisBit(byte[] bytes, int bitIndex) {
        return (bytes[bitIndex >>> 3] & (0x80 >>> (bitIndex & 7))) != 0;
    }

    /** Formats positive PG bigint version as fixed 19-digit zero-padded ASCII for safe Lua comparison beyond 2^53. */
    public static String formatVersion19(long version) {
        if (version <= 0) throw new IllegalArgumentException("version must be > 0");
        return String.format(Locale.ROOT, "%019d", version);
    }

    private static byte[] sha256(byte[] data, int off, int len) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(data, off, len);
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(hex);
    }
}
