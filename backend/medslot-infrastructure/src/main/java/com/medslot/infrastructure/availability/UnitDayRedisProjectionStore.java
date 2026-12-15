package com.medslot.infrastructure.availability;

import com.medslot.domain.availability.UnitDayPlanCodec;
import com.medslot.domain.availability.UnitDayPlanCodec.DecodedSlice;
import com.medslot.domain.availability.UnitDayPlanCodec.EncodedSlice;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Isolated Redis Bitmap projection store for UNIT-day planned free slices (D-M03-03 §3.2).
 *
 * <p>Uses Lettuce {@link ByteArrayCodec} with atomic Lua CAS (fixed 19-digit ASCII version comparison
 * safe beyond 2^53), two-stage pipelined batch GET, and bounded network timeout / skip window.
 */
public final class UnitDayRedisProjectionStore implements AutoCloseable {
    public enum PublishOutcome { PUBLISHED, IDEMPOTENT, STALE, CONFLICT, ERROR }

    public record SliceKey(UUID tenantId, UUID unitId, LocalDate utcDay, long deltaMicros) {}
    public record SliceLookup(SliceKey key, long expectedVersion) {}
    public record BatchGetResult(Map<SliceKey, DecodedSlice> hits, int headHits, int dataHits, int misses, int redisCommands) {}

    // Atomic Lua CAS: KEYS[1]=head, KEYS[2]=data; ARGV[1]=ver19, ARGV[2]=sha, ARGV[3]=dataBytes, ARGV[4]=headTtlSec, ARGV[5]=dataTtlSec
    private static final String CAS_PUBLISH_LUA = """
        local headKey = KEYS[1]
        local dataKey = KEYS[2]
        local newVer = ARGV[1]
        local newSha = ARGV[2]
        local dataBytes = ARGV[3]
        local headTtl = tonumber(ARGV[4])
        local dataTtl = tonumber(ARGV[5])
        if #newVer ~= 19 or #newSha ~= 64 or headTtl <= 0 or dataTtl <= headTtl then
            return 'INVALID_ARGS'
        end
        local oldHead = redis.call('GET', headKey)
        if oldHead then
            local oldVer = string.sub(oldHead, 1, 19)
            local oldSha = string.sub(oldHead, 21, 84)
            if oldVer > newVer then
                return 'STALE'
            elseif oldVer == newVer then
                if oldSha ~= newSha then
                    return 'CONFLICT'
                end
                if redis.call('EXISTS', dataKey) == 0 then
                    redis.call('SET', dataKey, dataBytes, 'EX', dataTtl)
                else
                    redis.call('EXPIRE', dataKey, dataTtl)
                end
                redis.call('SET', headKey, newVer .. ':' .. newSha, 'EX', headTtl)
                return 'IDEMPOTENT'
            end
        end
        redis.call('SET', dataKey, dataBytes, 'EX', dataTtl)
        redis.call('SET', headKey, newVer .. ':' .. newSha, 'EX', headTtl)
        return 'PUBLISHED'
        """;

    private final RedisClient client;
    private final StatefulRedisConnection<byte[], byte[]> conn;
    private final String namespace;
    private final long opTimeoutMs;
    private volatile long skipUntilNanos = 0L;

    public UnitDayRedisProjectionStore(String redisUri, String namespace, long opTimeoutMs) {
        this.namespace = Objects.requireNonNull(namespace, "namespace");
        this.opTimeoutMs = opTimeoutMs > 0 ? opTimeoutMs : 100L;
        this.client = RedisClient.create(redisUri);
        this.conn = client.connect(ByteArrayCodec.INSTANCE);
    }

    public String prefix(SliceKey k) {
        return namespace + ":ms:c2:v1:{" + k.tenantId() + "|" + k.unitId() + "|" + k.utcDay() + "|" + k.deltaMicros() + "}";
    }

    public byte[] headKey(SliceKey k) {
        return (prefix(k) + ":head").getBytes(StandardCharsets.UTF_8);
    }

    public byte[] dataKey(SliceKey k, long version, String sha256Hex) {
        return (prefix(k) + ":data:" + UnitDayPlanCodec.formatVersion19(version) + ":" + sha256Hex).getBytes(StandardCharsets.UTF_8);
    }

    public PublishOutcome publishCas(EncodedSlice slice, int headTtlSec) {
        if (System.nanoTime() < skipUntilNanos) return PublishOutcome.ERROR;
        SliceKey k = new SliceKey(slice.tenantId(), slice.unitId(), slice.utcDay(), slice.deltaMicros());
        int dataTtlSec = headTtlSec + 120;
        try {
            var async = conn.async();
            RedisFuture<byte[]> fut = async.eval(
                CAS_PUBLISH_LUA,
                ScriptOutputType.VALUE,
                new byte[][]{headKey(k), dataKey(k, slice.version(), slice.sha256Hex())},
                UnitDayPlanCodec.formatVersion19(slice.version()).getBytes(StandardCharsets.UTF_8),
                slice.sha256Hex().getBytes(StandardCharsets.UTF_8),
                slice.bytes(),
                Integer.toString(headTtlSec).getBytes(StandardCharsets.UTF_8),
                Integer.toString(dataTtlSec).getBytes(StandardCharsets.UTF_8));
            byte[] res = fut.get(opTimeoutMs, TimeUnit.MILLISECONDS);
            String s = res == null ? "" : new String(res, StandardCharsets.UTF_8);
            return switch (s) {
                case "PUBLISHED" -> PublishOutcome.PUBLISHED;
                case "IDEMPOTENT" -> PublishOutcome.IDEMPOTENT;
                case "STALE" -> PublishOutcome.STALE;
                case "CONFLICT" -> PublishOutcome.CONFLICT;
                default -> PublishOutcome.ERROR;
            };
        } catch (Exception ex) {
            skipUntilNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            return PublishOutcome.ERROR;
        }
    }

    /** Two-stage pipelined batch GET: stage 1 fetches heads, stage 2 fetches matching immutable data slices. */
    public BatchGetResult batchGet(List<SliceLookup> lookups) {
        if (lookups.isEmpty() || System.nanoTime() < skipUntilNanos) {
            return new BatchGetResult(Map.of(), 0, 0, lookups.size(), 0);
        }
        try {
            var async = conn.async();
            async.setAutoFlushCommands(false);
            var headFuts = new ArrayList<RedisFuture<byte[]>>(lookups.size());
            for (var l : lookups) {
                headFuts.add(async.get(headKey(l.key())));
            }
            async.flushCommands();
            int commands = lookups.size();

            var dataFuts = new LinkedHashMap<SliceLookup, RedisFuture<byte[]>>();
            int headHits = 0;
            for (int i = 0; i < lookups.size(); i++) {
                byte[] hb = headFuts.get(i).get(opTimeoutMs, TimeUnit.MILLISECONDS);
                if (hb == null || hb.length != 84) continue;
                String headStr = new String(hb, StandardCharsets.UTF_8);
                if (headStr.charAt(19) != ':') continue;
                String ver19 = headStr.substring(0, 19);
                String sha = headStr.substring(20, 84);
                SliceLookup l = lookups.get(i);
                if (ver19.equals(UnitDayPlanCodec.formatVersion19(l.expectedVersion()))) {
                    headHits++;
                    dataFuts.put(l, async.get(dataKey(l.key(), l.expectedVersion(), sha)));
                    commands++;
                }
            }
            if (!dataFuts.isEmpty()) async.flushCommands();
            async.setAutoFlushCommands(true);

            var hits = new LinkedHashMap<SliceKey, DecodedSlice>();
            int dataHits = 0;
            for (var e : dataFuts.entrySet()) {
                byte[] db = e.getValue().get(opTimeoutMs, TimeUnit.MILLISECONDS);
                if (db == null) continue;
                SliceLookup l = e.getKey();
                try {
                    DecodedSlice dec = UnitDayPlanCodec.decode(
                        db, l.key().tenantId(), l.key().unitId(), l.key().utcDay(),
                        l.key().deltaMicros(), l.expectedVersion());
                    hits.put(l.key(), dec);
                    dataHits++;
                } catch (IllegalArgumentException corrupted) {
                    // Corrupted or mismatched slice -> treat as miss
                }
            }
            return new BatchGetResult(hits, headHits, dataHits, lookups.size() - dataHits, commands);
        } catch (Exception ex) {
            conn.setAutoFlushCommands(true);
            skipUntilNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            return new BatchGetResult(Map.of(), 0, 0, lookups.size(), 0);
        }
    }

    /** Direct Redis GETBIT for independent bit-order verification (§3.1). */
    public long getBit(byte[] key, long bitOffset) {
        Long v = conn.sync().getbit(key, bitOffset);
        return v == null ? 0L : v;
    }

    public void deleteKey(byte[] key) {
        conn.sync().del(key);
    }

    public void resetSkipWindow() {
        skipUntilNanos = 0L;
    }

    @Override
    public void close() {
        try { conn.close(); } catch (Exception ignored) {}
        try { client.shutdown(); } catch (Exception ignored) {}
    }
}
