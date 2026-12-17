package com.medslot.infrastructure.availability;

import com.medslot.domain.availability.ExactAvailability;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.availability.UnitDayPlanCodec;
import com.medslot.domain.availability.UnitDayPlanCodec.DecodedSlice;
import com.medslot.domain.availability.UnitDayPlanCodec.EncodedSlice;
import com.medslot.infrastructure.availability.UnitDayRedisProjectionStore.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Process-local bounded SingleFlight retriever for public UNIT-day planned free slices (D-M03-03 §4.1–§4.2).
 *
 * <p>Strictly shares ONLY public UNIT planned free slices keyed by (tenant, unit, utcDay, delta, version).
 * NEVER shares patient data, actor sessions, or RR connections.
 */
public final class UnitDayProjectionRetriever {
    public record SliceVersionKey(UUID tenantId, UUID unitId, LocalDate utcDay, long deltaMicros, long version) {}
    public record RetrievalStats(int redisHits, int singleFlightMerged, int pgRebuilds, int fallbacks) {}
    public record RetrievalOutcome(Map<SliceKey, DecodedSlice> slices, boolean complete, RetrievalStats stats) {}

    private static final int MAX_IN_FLIGHT = 1024;
    private static final int MAX_CONCURRENT_PG_REBUILDS = 4;
    private static final long WAIT_TIMEOUT_MS = 500L;

    private final DataSource dataSource;
    private final UnitDayRedisProjectionStore redisStore;
    private final ConcurrentHashMap<SliceVersionKey, CompletableFuture<DecodedSlice>> inFlight = new ConcurrentHashMap<>();
    private final Semaphore inFlightPermits = new Semaphore(MAX_IN_FLIGHT);
    private final Semaphore pgRebuildPermits = new Semaphore(MAX_CONCURRENT_PG_REBUILDS);
    private final AtomicInteger totalSingleFlightMerges = new AtomicInteger();
    private final AtomicInteger totalPgRebuilds = new AtomicInteger();

    public UnitDayProjectionRetriever(DataSource dataSource, UnitDayRedisProjectionStore redisStore) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.redisStore = Objects.requireNonNull(redisStore);
    }

    public int inFlightSize() { return inFlight.size(); }
    public int availableInFlightPermits() { return inFlightPermits.availablePermits(); }
    public int totalSingleFlightMerges() { return totalSingleFlightMerges.get(); }
    public int totalPgRebuilds() { return totalPgRebuilds.get(); }

    /**
     * Fetches the requested (key, expectedVersion) slices:
     * 1. Pipelined batch GET from Redis (exact version + SHA-256 verification).
     * 2. For misses, deduplicate and coalesce via process-local SingleFlight with atomic permit cap
     *    and guaranteed finally cleanup (zero leaked futures/permits on any error or cap hit).
     * 3. Leader executes a SINGLE batched PG RR read for all its won keys, verifies exact versions, publishes to Redis.
     */
    public RetrievalOutcome fetchSlices(List<SliceLookup> lookups, int headTtlSec) {
        if (lookups.isEmpty()) {
            return new RetrievalOutcome(Map.of(), true, new RetrievalStats(0, 0, 0, 0));
        }
        // Deduplicate lookups by SliceKey
        var uniqueLookups = new LinkedHashMap<SliceKey, SliceLookup>();
        for (var l : lookups) uniqueLookups.putIfAbsent(l.key(), l);
        var deduped = List.copyOf(uniqueLookups.values());

        var batch = redisStore.batchGet(deduped);
        var result = new LinkedHashMap<SliceKey, DecodedSlice>(batch.hits());
        var misses = new ArrayList<SliceLookup>();
        for (var l : deduped) {
            if (!result.containsKey(l.key())) misses.add(l);
        }
        if (misses.isEmpty()) {
            return new RetrievalOutcome(result, true, new RetrievalStats(batch.dataHits(), 0, 0, 0));
        }

        // Partition misses into leader-owned keys vs follower-awaited futures with atomic permit control
        var leaderFutures = new LinkedHashMap<SliceVersionKey, CompletableFuture<DecodedSlice>>();
        var followerFutures = new LinkedHashMap<SliceVersionKey, CompletableFuture<DecodedSlice>>();
        int merged = 0;
        boolean capacityExhausted = false;

        try {
            for (var m : misses) {
                SliceVersionKey svk = new SliceVersionKey(m.key().tenantId(), m.key().unitId(), m.key().utcDay(),
                    m.key().deltaMicros(), m.expectedVersion());
                CompletableFuture<DecodedSlice> existing = inFlight.get(svk);
                if (existing != null) {
                    followerFutures.put(svk, existing);
                    merged++;
                    totalSingleFlightMerges.incrementAndGet();
                    continue;
                }
                if (!inFlightPermits.tryAcquire()) {
                    capacityExhausted = true;
                    break;
                }
                CompletableFuture<DecodedSlice> mine = new CompletableFuture<>();
                CompletableFuture<DecodedSlice> raced = inFlight.putIfAbsent(svk, mine);
                if (raced != null) {
                    inFlightPermits.release();
                    followerFutures.put(svk, raced);
                    merged++;
                    totalSingleFlightMerges.incrementAndGet();
                } else {
                    leaderFutures.put(svk, mine);
                }
            }

            int rebuilt = 0;
            boolean complete = !capacityExhausted;

            // 1. Leader executes batched PG rebuild outside map lock
            if (!leaderFutures.isEmpty()) {
                try {
                    if (!pgRebuildPermits.tryAcquire(WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                        complete = false;
                        leaderFutures.forEach((svk, f) -> f.completeExceptionally(new TimeoutException("pg rebuild permit exhausted")));
                    } else {
                        try {
                            Map<SliceVersionKey, DecodedSlice> builtMap = rebuildBatchFromPg(leaderFutures.keySet(), headTtlSec);
                            for (var e : leaderFutures.entrySet()) {
                                SliceVersionKey svk = e.getKey();
                                DecodedSlice built = builtMap.get(svk);
                                if (built != null) {
                                    rebuilt++;
                                    totalPgRebuilds.incrementAndGet();
                                    result.put(new SliceKey(svk.tenantId(), svk.unitId(), svk.utcDay(), svk.deltaMicros()), built);
                                    e.getValue().complete(built);
                                } else {
                                    complete = false;
                                    e.getValue().complete(null);
                                }
                            }
                        } catch (Throwable ex) {
                            complete = false;
                            leaderFutures.values().forEach(f -> f.completeExceptionally(ex));
                        } finally {
                            pgRebuildPermits.release();
                        }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    complete = false;
                    leaderFutures.values().forEach(f -> f.completeExceptionally(ie));
                }
            }

            // 2. Followers wait within bounded timeout without cancelling leader's work
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_TIMEOUT_MS);
            for (var e : followerFutures.entrySet()) {
                SliceVersionKey svk = e.getKey();
                long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
                try {
                    DecodedSlice dec = e.getValue().get(remMs, TimeUnit.MILLISECONDS);
                    if (dec == null) {
                        complete = false;
                    } else {
                        result.put(new SliceKey(svk.tenantId(), svk.unitId(), svk.utcDay(), svk.deltaMicros()), dec);
                    }
                } catch (Exception ex) {
                    complete = false;
                }
            }

            return new RetrievalOutcome(result, complete && result.size() == deduped.size(),
                new RetrievalStats(batch.dataHits(), merged, rebuilt, complete ? 0 : 1));
        } finally {
            // Guaranteed cleanup of every leader-won key & permit on normal exit, cap hit, or exception!
            for (var e : leaderFutures.entrySet()) {
                if (!e.getValue().isDone()) {
                    e.getValue().completeExceptionally(new CancellationException("leader exited early"));
                }
                if (inFlight.remove(e.getKey(), e.getValue())) {
                    inFlightPermits.release();
                }
            }
        }
    }

    /** Batched single-RR PG read for all leader-won keys (D-M03-04 §2). */
    private Map<SliceVersionKey, DecodedSlice> rebuildBatchFromPg(Set<SliceVersionKey> keys, int headTtlSec) {
        TransactionTemplate rr = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        rr.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        rr.setReadOnly(true);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);

        Map<SliceVersionKey, EncodedSlice> encodedMap = rr.execute(status -> {
            var out = new LinkedHashMap<SliceVersionKey, EncodedSlice>();
            // Group by tenantId (normally 1 tenant per request)
            var byTenant = new LinkedHashMap<UUID, List<SliceVersionKey>>();
            for (var svk : keys) byTenant.computeIfAbsent(svk.tenantId(), k -> new ArrayList<>()).add(svk);

            for (var entry : byTenant.entrySet()) {
                UUID tid = entry.getKey();
                var list = entry.getValue();
                String[] unitArr = list.stream().map(k -> k.unitId().toString()).distinct().toArray(String[]::new);
                java.sql.Date[] dayArr = list.stream().map(k -> java.sql.Date.valueOf(k.utcDay())).distinct().toArray(java.sql.Date[]::new);

                // 1. Batch read occupancy_day_version
                var verByUnitDay = new HashMap<String, Long>();
                jdbc.query("""
                    SELECT subject_id, utc_day, version FROM occupancy_day_version
                    WHERE tenant_id = ? AND subject_kind = 'UNIT'
                      AND subject_id = ANY(?::uuid[]) AND utc_day = ANY(?::date[])
                    """, (rs, n) -> {
                        verByUnitDay.put(rs.getObject(1, UUID.class) + "|" + rs.getObject(2, LocalDate.class), rs.getLong(3));
                        return null;
                    }, tid, unitArr, dayArr);

                // 2. Batch read active resource_allocation + waitlist CHANGE delta guards across min..max UTC day
                LocalDate minDay = list.stream().map(SliceVersionKey::utcDay).min(Comparator.naturalOrder()).orElseThrow();
                LocalDate maxDay = list.stream().map(SliceVersionKey::utcDay).max(Comparator.naturalOrder()).orElseThrow();
                Instant spanStart = minDay.atStartOfDay(ZoneOffset.UTC).toInstant();
                Instant spanEnd = maxDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
                var busyByUnit = new HashMap<UUID, List<TimeInterval>>();
                var startOdt = OffsetDateTime.ofInstant(spanStart, ZoneOffset.UTC);
                var endOdt = OffsetDateTime.ofInstant(spanEnd, ZoneOffset.UTC);
                jdbc.query("""
                    SELECT unit_id, lower(span), upper(span) FROM resource_allocation
                    WHERE tenant_id = ? AND unit_id = ANY(?::uuid[]) AND active
                      AND span && tstzrange(?, ?, '[)')
                    UNION ALL
                    SELECT subject_id AS unit_id, lower(span), upper(span) FROM booking_span_guard
                    WHERE tenant_id = ? AND source_kind = 'WAITLIST_DELTA' AND subject_kind = 'UNIT'
                      AND subject_id = ANY(?::uuid[]) AND span && tstzrange(?, ?, '[)')
                    """, (rs, n) -> {
                        busyByUnit.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                            .add(new TimeInterval(
                                rs.getObject(2, OffsetDateTime.class).toInstant(),
                                rs.getObject(3, OffsetDateTime.class).toInstant()));
                        return null;
                    }, tid, unitArr, startOdt, endOdt, tid, unitArr, startOdt, endOdt);

                for (var svk : list) {
                    long pgVer = verByUnitDay.getOrDefault(svk.unitId() + "|" + svk.utcDay(), 0L);
                    if (pgVer != svk.version()) continue; // Version drifted
                    var busy = busyByUnit.getOrDefault(svk.unitId(), List.of());
                    out.put(svk, UnitDayPlanCodec.encodeFromBusy(svk.tenantId(), svk.unitId(), svk.utcDay(),
                        svk.deltaMicros(), pgVer, busy));
                }
            }
            return out;
        });

        var decodedOut = new LinkedHashMap<SliceVersionKey, DecodedSlice>();
        if (encodedMap != null) {
            for (var e : encodedMap.entrySet()) {
                SliceVersionKey svk = e.getKey();
                EncodedSlice enc = e.getValue();
                redisStore.publishCas(enc, headTtlSec);
                decodedOut.put(svk, UnitDayPlanCodec.decode(enc.bytes(), svk.tenantId(), svk.unitId(),
                    svk.utcDay(), svk.deltaMicros(), svk.version()));
            }
        }
        return decodedOut;
    }
}
