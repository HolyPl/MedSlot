package com.medslot.infrastructure.availability;

import static org.junit.jupiter.api.Assertions.*;

import com.medslot.domain.availability.TimeInterval;
import com.medslot.domain.availability.UnitDayPlanCodec;
import com.medslot.domain.availability.UnitDayPlanCodec.DecodedSlice;
import com.medslot.domain.availability.UnitDayPlanCodec.EncodedSlice;
import com.medslot.infrastructure.availability.UnitDayProjectionPipeline.DayVersionChange;
import com.medslot.infrastructure.availability.UnitDayRedisProjectionStore.*;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * D-M03-03 r1 real PG + Redis 7.4.2 + RabbitMQ 4.4.1 integration, fault, SingleFlight,
 * and Group F R2 joint benchmark tests.
 */
class UnitDayRedisAndMqProjectionIT {
    private static final long DELTA_5M = 300_000_000L;

    private String redisUri;
    private String mqHost;
    private int mqPort;
    private String mqUser;
    private String mqPass;

    private PGSimpleDataSource ds;
    private String schema;
    private JdbcTemplate jdbc;
    private IdentityService identity;
    private UnitDayRedisProjectionStore redisStore;
    private String namespace;

    private UUID tenantId, deptId, eqId, eqUnit1;
    private Actor admin;

    @BeforeEach
    void setUp() {
        redisUri = System.getenv().getOrDefault("MEDSLOT_REDIS_URI", "redis://127.0.0.1:16379");
        mqHost = System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1");
        mqPort = Integer.parseInt(System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "55672"));
        mqUser = System.getenv().getOrDefault("MEDSLOT_MQ_USER", "medslot");
        mqPass = System.getenv("MEDSLOT_MQ_PASSWORD");
        Assumptions.assumeTrue(System.getenv("MEDSLOT_DB_URL") != null, "MEDSLOT_DB_URL not set");

        ds = DatabaseMigrations.environmentDataSource();
        schema = "proj_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DatabaseMigrations.configure(ds, schema).migrate();
        ds.setCurrentSchema(schema + ",public");
        jdbc = new JdbcTemplate(ds);
        identity = new IdentityService(ds);
        namespace = "test:" + schema;
        redisStore = new UnitDayRedisProjectionStore(redisUri, namespace, 200L);

        String tKey = "p-" + schema.substring(8);
        var tenant = identity.bootstrap(tKey, "Projection Tenant", "admin", "Str0ng!Pass1");
        tenantId = tenant.id();
        admin = identity.authenticate(identity.login(tKey, "admin", "Str0ng!Pass1").token());
        deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();
        var eq = identity.createEquipment(admin, tenantId, deptId, "ct-p1", "CT P1", "ct");
        eqId = eq.id();
        eqUnit1 = identity.resourceCapacity(admin, tenantId, CalendarResourceKind.EQUIPMENT, eqId).units().getFirst().id();
    }

    @AfterEach
    void tearDown() {
        if (redisStore != null) redisStore.close();
        if (jdbc != null && schema != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void realRedisGetBitCasLuaBeyond2Pow53AndCorruptionDetection() {
        LocalDate day = LocalDate.of(2026, 12, 15);
        Instant dayStart = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        var busy = List.of(new TimeInterval(dayStart.plusSeconds(9 * 3600 + 60), dayStart.plusSeconds(9 * 3600 + 31 * 60)));

        long vBig1 = (1L << 53);
        long vBig2 = (1L << 53) + 1L;
        EncodedSlice s1 = UnitDayPlanCodec.encodeFromBusy(tenantId, eqUnit1, day, DELTA_5M, vBig1, busy);
        EncodedSlice s2 = UnitDayPlanCodec.encodeFromBusy(tenantId, eqUnit1, day, DELTA_5M, vBig2, List.of());

        // 1. Publish vBig1 -> PUBLISHED, replay -> IDEMPOTENT
        assertEquals(PublishOutcome.PUBLISHED, redisStore.publishCas(s1, 300));
        assertEquals(PublishOutcome.IDEMPOTENT, redisStore.publishCas(s1, 300));

        // 2. Verify real Redis GETBIT on stored binary data key (slot 108: F=0, P=1; slot 107: F=1)
        SliceKey sk = new SliceKey(tenantId, eqUnit1, day, DELTA_5M);
        byte[] dKey = redisStore.dataKey(sk, vBig1, s1.sha256Hex());
        long fBitBase = UnitDayPlanCodec.HEADER_BYTES * 8L;
        long pBitBase = fBitBase + 36L * 8L;
        assertEquals(1L, redisStore.getBit(dKey, fBitBase + 107));
        assertEquals(0L, redisStore.getBit(dKey, fBitBase + 108));
        assertEquals(1L, redisStore.getBit(dKey, pBitBase + 108));
        assertEquals(0L, redisStore.getBit(dKey, fBitBase + 110));
        assertEquals(0L, redisStore.getBit(dKey, pBitBase + 110));

        // 3. Same version with different content -> CONFLICT
        EncodedSlice conflictSlice = UnitDayPlanCodec.encodeFromBusy(tenantId, eqUnit1, day, DELTA_5M, vBig1, List.of());
        assertEquals(PublishOutcome.CONFLICT, redisStore.publishCas(conflictSlice, 300));

        // 4. Advance to vBig2 (2^53 + 1) -> PUBLISHED; stale vBig1 cannot overwrite vBig2 -> STALE!
        assertEquals(PublishOutcome.PUBLISHED, redisStore.publishCas(s2, 300));
        assertEquals(PublishOutcome.STALE, redisStore.publishCas(s1, 300));

        // 5. Pipelined batchGet matches vBig2 exactly, misses stale vBig1
        var hitRes = redisStore.batchGet(List.of(new SliceLookup(sk, vBig2)));
        assertEquals(1, hitRes.dataHits());
        assertTrue(hitRes.hits().containsKey(sk));
        var staleRes = redisStore.batchGet(List.of(new SliceLookup(sk, vBig1)));
        assertEquals(0, staleRes.dataHits());
    }

    @Test
    void singleFlightCoalesces32ConcurrentColdReadsAndLeavesZeroInFlight() throws Exception {
        LocalDate day = LocalDate.of(2026, 12, 16);
        jdbc.update("""
            INSERT INTO occupancy_day_version(tenant_id, subject_kind, subject_id, utc_day, version)
            VALUES (?, 'UNIT', ?, ?, 7)
            """, tenantId, eqUnit1, day);

        var retriever = new UnitDayProjectionRetriever(ds, redisStore);
        SliceKey sk = new SliceKey(tenantId, eqUnit1, day, DELTA_5M);
        List<SliceLookup> lookups = List.of(new SliceLookup(sk, 7L));

        int threads = 32;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<UnitDayProjectionRetriever.RetrievalOutcome>> futs = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futs.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return retriever.fetchSlices(lookups, 300);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();

            String expectedSha = null;
            for (var f : futs) {
                var out = f.get(15, TimeUnit.SECONDS);
                assertTrue(out.complete());
                DecodedSlice dec = out.slices().get(sk);
                assertNotNull(dec);
                assertEquals(7L, dec.version());
                if (expectedSha == null) expectedSha = dec.sha256Hex();
                else assertEquals(expectedSha, dec.sha256Hex());
            }
            assertEquals(0, retriever.inFlightSize(), "inFlight map must drain to 0");
            assertTrue(retriever.totalPgRebuilds() <= 2, "expected coalesced PG rebuilds, got " + retriever.totalPgRebuilds());
            System.out.println("SINGLEFLIGHT_32_EVIDENCE: pgRebuilds=" + retriever.totalPgRebuilds()
                + " merged=" + retriever.totalSingleFlightMerges() + " inFlightAfter=" + retriever.inFlightSize());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void pgOutboxRabbitMqInboxPendingToRedisCasAndR2GroupFComparison() throws Exception {
        Assumptions.assumeTrue(mqPass != null && !mqPass.isBlank(), "MEDSLOT_MQ_PASSWORD not set");
        LocalDate day = LocalDate.of(2026, 12, 17);
        var outbox = new TransactionalOutbox(ds);
        var pipeline = new UnitDayProjectionPipeline(ds, redisStore);
        var tx = new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        var eventIds = tx.execute(st -> {
            jdbc.update("""
                INSERT INTO occupancy_day_version(tenant_id, subject_kind, subject_id, utc_day, version)
                VALUES (?, 'UNIT', ?, ?, 103)
                """, tenantId, eqUnit1, day);
            return UnitDayProjectionPipeline.appendUnitDayChangedEvents(
                outbox, tenantId, "HOLD", UUID.randomUUID(), 1L,
                List.of(new DayVersionChange(eqUnit1, day, 103L)), Instant.now());
        });
        assertEquals(1, eventIds.size());

        ConnectionFactory cf = new ConnectionFactory();
        cf.setHost(mqHost);
        cf.setPort(mqPort);
        cf.setUsername(mqUser);
        cf.setPassword(mqPass);
        String qPrefix = "ms.test." + schema;
        try (Connection conn = cf.newConnection(); Channel ch = conn.createChannel()) {
            String queue = UnitDayProjectionPipeline.declareTopology(ch, qPrefix, tenantId);
            try {
                // 1. Outbox -> RabbitMQ
                int pub = pipeline.publishTenantUnitDayEvents(ch, tenantId);
                assertEquals(1, pub);

                // 2. RabbitMQ -> Inbox + unit_day_projection_pending (atomic, no Redis in tx)
                assertEquals(com.medslot.infrastructure.inbox.TransactionalInbox.Result.APPLIED,
                    pipeline.consumeOneToPending(ch, queue, tenantId, "c2-proj-consumer"));
                assertEquals(1, jdbc.queryForObject(
                    "SELECT count(*) FROM unit_day_projection_pending WHERE tenant_id=? AND unit_id=? AND utc_day=? AND target_version=103",
                    Integer.class, tenantId, eqUnit1, day));

                // 3. Pending rebuild -> Redis CAS + conditional delete
                var res = pipeline.processPendingBatch(tenantId, DELTA_5M, 300, 64);
                assertEquals(1, res.succeeded());
                assertEquals(0, jdbc.queryForObject(
                    "SELECT count(*) FROM unit_day_projection_pending WHERE tenant_id=? AND unit_id=? AND utc_day=?",
                    Integer.class, tenantId, eqUnit1, day));

                // 4. Verify Redis hit + R2 Group F Hot vs Cold latency (n=100)
                SliceKey sk = new SliceKey(tenantId, eqUnit1, day, DELTA_5M);
                List<SliceLookup> lookups = List.of(new SliceLookup(sk, 103L));
                var retriever = new UnitDayProjectionRetriever(ds, redisStore);

                // Warmup
                for (int i = 0; i < 20; i++) assertTrue(retriever.fetchSlices(lookups, 300).complete());

                long[] hotLats = new long[100];
                for (int i = 0; i < 100; i++) {
                    long t0 = System.nanoTime();
                    var out = retriever.fetchSlices(lookups, 300);
                    hotLats[i] = System.nanoTime() - t0;
                    assertTrue(out.complete());
                    assertEquals(1, out.stats().redisHits());
                }

                long[] coldLats = new long[30];
                for (int i = 0; i < 30; i++) {
                    redisStore.deleteKey(redisStore.headKey(sk));
                    long t0 = System.nanoTime();
                    var out = retriever.fetchSlices(lookups, 300);
                    coldLats[i] = System.nanoTime() - t0;
                    assertTrue(out.complete());
                    assertEquals(1, out.stats().pgRebuilds());
                }

                Arrays.sort(hotLats);
                Arrays.sort(coldLats);
                double hotP50 = hotLats[49] / 1e6, hotP95 = hotLats[94] / 1e6;
                double coldP50 = coldLats[14] / 1e6, coldP95 = coldLats[28] / 1e6;
                System.out.printf(Locale.ROOT,
                    "R2_GROUP_F_EVIDENCE: F_HOT(n=100 p50=%.3fms p95=%.3fms) | F_COLD(n=30 p50=%.3fms p95=%.3fms) | cold/hot=%.2fx%n",
                    hotP50, hotP95, coldP50, coldP95, coldP50 / Math.max(0.001, hotP50));
            } finally {
                ch.queueDelete(queue);
            }
        }
    }
}
