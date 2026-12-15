package com.medslot.infrastructure.waitlist;

import com.medslot.domain.waitlist.WaitlistMatching;
import io.lettuce.core.Limit;
import io.lettuce.core.Range;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import java.time.Duration;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * D-M05-01 §4.2 Redis ZSet waitlist hint index (score fixed at 0.0, fixed-width lexicographical member keys).
 * Advisory ONLY: never holds locks or commits; any miss, out-of-order, corruption, or Redis outage cleanly falls back
 * to PostgreSQL authoritative ordered queue scanning.
 */
public final class WaitlistRedisHintStore implements AutoCloseable {
    private final String namespace;
    private final RedisClient client;
    private volatile StatefulRedisConnection<String, String> connection;
    private final AtomicLong hintQueries = new AtomicLong(0);
    private final AtomicLong hintReturned = new AtomicLong(0);
    private final AtomicLong hintErrors = new AtomicLong(0);

    public WaitlistRedisHintStore(String redisUri, String namespace, long timeoutMs) {
        this.namespace = (namespace == null || namespace.isBlank()) ? "wl" : namespace.trim();
        if (redisUri != null && !redisUri.isBlank()) {
            RedisURI uri = RedisURI.create(redisUri.trim());
            uri.setTimeout(Duration.ofMillis(Math.max(50L, timeoutMs)));
            this.client = RedisClient.create(uri);
        } else {
            this.client = null;
        }
    }

    public static WaitlistRedisHintStore disabled() {
        return new WaitlistRedisHintStore(null, "disabled", 200L);
    }

    public boolean isEnabled() { return client != null; }

    public String keyFor(UUID tenantId, UUID examItemId, LocalDate day) {
        return "wl:" + namespace + ":" + tenantId + ":" + examItemId + ":" + day;
    }

    private synchronized RedisCommands<String, String> commands() {
        if (client == null) return null;
        if (connection == null || !connection.isOpen()) {
            connection = client.connect();
        }
        return connection.sync();
    }

    /** Indexes an entry across its covered (examItemId, date) shards after PG commit (TTL 7 days). */
    public void indexEntry(UUID tenantId, UUID entryId, int effectivePriority, long queueSeq,
                           Map<UUID, List<LocalDate>> datesByExamItem) {
        if (client == null || datesByExamItem == null || datesByExamItem.isEmpty()) return;
        String member = WaitlistMatching.encodeRedisZSetMember(effectivePriority, queueSeq, entryId);
        try {
            var cmd = commands();
            if (cmd == null) return;
            for (var e : datesByExamItem.entrySet()) {
                for (LocalDate d : e.getValue()) {
                    String k = keyFor(tenantId, e.getKey(), d);
                    cmd.zadd(k, 0.0, member);
                    cmd.expire(k, 7 * 86400L);
                }
            }
        } catch (Exception ex) {
            hintErrors.incrementAndGet();
        }
    }

    public void removeEntry(UUID tenantId, UUID entryId, int effectivePriority, long queueSeq,
                            Map<UUID, List<LocalDate>> datesByExamItem) {
        if (client == null || datesByExamItem == null || datesByExamItem.isEmpty()) return;
        String member = WaitlistMatching.encodeRedisZSetMember(effectivePriority, queueSeq, entryId);
        try {
            var cmd = commands();
            if (cmd == null) return;
            for (var e : datesByExamItem.entrySet()) {
                for (LocalDate d : e.getValue()) {
                    cmd.zrem(keyFor(tenantId, e.getKey(), d), member);
                }
            }
        } catch (Exception ex) {
            hintErrors.incrementAndGet();
        }
    }

    /** Queries up to {@code limit} hint entry IDs in exact lexicographical ZRANGEBYLEX order. */
    public List<UUID> queryHintEntryIds(UUID tenantId, UUID examItemId, LocalDate day, int limit) {
        if (client == null || limit <= 0) return List.of();
        hintQueries.incrementAndGet();
        try {
            var cmd = commands();
            if (cmd == null) return List.of();
            String k = keyFor(tenantId, examItemId, day);
            List<String> members = cmd.zrangebylex(k, Range.unbounded(), Limit.create(0, limit));
            if (members == null || members.isEmpty()) return List.of();
            var out = new ArrayList<UUID>(members.size());
            for (String m : members) {
                try {
                    out.add(WaitlistMatching.decodeRedisZSetEntryId(m));
                } catch (IllegalArgumentException ignored) {
                    hintErrors.incrementAndGet();
                }
            }
            hintReturned.addAndGet(out.size());
            return out;
        } catch (Exception ex) {
            hintErrors.incrementAndGet();
            return List.of();
        }
    }

    /** Test helper: corrupts or drops a key to verify PG authoritative backfill parity. */
    public void deleteKeyForTest(UUID tenantId, UUID examItemId, LocalDate day) {
        if (client == null) return;
        try {
            var cmd = commands();
            if (cmd != null) cmd.del(keyFor(tenantId, examItemId, day));
        } catch (Exception ignored) {}
    }

    public void addRawMemberForTest(UUID tenantId, UUID examItemId, LocalDate day, String rawMember) {
        if (client == null) return;
        try {
            var cmd = commands();
            if (cmd != null) cmd.zadd(keyFor(tenantId, examItemId, day), 0.0, rawMember);
        } catch (Exception ignored) {}
    }

    public long hintQueries() { return hintQueries.get(); }
    public long hintReturned() { return hintReturned.get(); }
    public long hintErrors() { return hintErrors.get(); }

    @Override
    public synchronized void close() {
        try { if (connection != null) connection.close(); } catch (Exception ignored) {}
        try { if (client != null) client.shutdown(); } catch (Exception ignored) {}
        connection = null;
    }
}
