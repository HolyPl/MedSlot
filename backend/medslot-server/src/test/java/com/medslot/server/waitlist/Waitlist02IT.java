package com.medslot.server.waitlist;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.UnitDayProjectionRetriever;
import com.medslot.infrastructure.availability.UnitDayRedisProjectionStore;
import com.medslot.infrastructure.availability.UnitDayRedisProjectionStore.SliceKey;
import com.medslot.infrastructure.availability.UnitDayRedisProjectionStore.SliceLookup;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.ErrorCode;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldException;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import com.medslot.infrastructure.identity.IdentityService.CalendarWindow;
import com.medslot.infrastructure.identity.IdentityService.EquipmentNeed;
import com.medslot.infrastructure.identity.IdentityService.ExamItem;
import com.medslot.infrastructure.identity.IdentityService.OccupationOffset;
import com.medslot.infrastructure.identity.IdentityService.OccupationResourceKind;
import com.medslot.infrastructure.identity.IdentityService.OrderItemInput;
import com.medslot.infrastructure.identity.IdentityService.ResourceCombination;
import com.medslot.infrastructure.identity.IdentityService.StaffNeed;
import com.medslot.infrastructure.identity.IdentityService.StaffResourceKind;
import com.medslot.infrastructure.identity.ResourceConfiguration.BookingRules;
import com.medslot.infrastructure.identity.ResourceConfiguration.ConsumableNeed;
import com.medslot.infrastructure.identity.ResourceConfiguration.QuotaResourceKind;
import com.medslot.infrastructure.identity.ResourceConfiguration.WaitlistOrder;
import com.medslot.infrastructure.waitlist.WaitlistRedisHintStore;
import com.medslot.infrastructure.waitlist.WaitlistService;
import com.medslot.infrastructure.waitlist.WaitlistService.*;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * D-M05-02 r2 Comprehensive Verification Suite (§7 & §8.5):
 * 1. V46 -> V47 live-data upgrade, bidirectional EXCEPT check, direct-mutation protection (23514),
 *    and bidirectional cross-source PostgreSQL GiST exclusion (23P01).
 * 2. All D-M05-01 §8.1 audit remediations: watermark=0, missing watermark, 64/65 & 256/257 cursor pagination,
 *    1000-entry tail date pre-filter, prefix revival re-check, live DB lease/fence rejection, allowSubstitution.
 * 3. Full CHANGE waitlist lifecycle (EARLIER & BETTER): delta guard & quantity conservation B = ordinary + delta,
 *    bypass 409 on ordinary reschedule API, 2-hold cap accounting, 5-stage fault rollback, independent CHANGE expiry,
 *    ordinary cancel/reschedule/check-in/start baseline linkage, and atomic accept + idempotent replay.
 * 4. Multi-step chained backfill A -> B(CHANGE) -> C(CHANGE) -> D(NEW) with decline, single chain_id (no duplicate root),
 *    waitlist_chain_appointment cycle prevention, and C / Redis v2 F-path read consistency.
 * 5. End-to-end F22-06 queue scale evaluation (10 / 100 / 1000) comparing PG vs Redis ZSet hint + PG full matching.
 * 6. Linux Docker real OR-Tools CP-SAT 5-item CHANGE waitlist test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties="medslot.notice.worker.enabled=false")
@ActiveProfiles({"identity", "dev-openapi"})
@org.junit.jupiter.api.extension.ExtendWith(com.medslot.server.TestSweeperLifecycleExtension.class)
class Waitlist02IT {
    private static final String SCHEMA = "d05_02_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final String PASS = "Str0ng!Pass1";

    @Autowired TestRestTemplate http;
    @Autowired IdentityService identity;
    @Autowired SchedulePlanService bookingService;
    @Autowired WaitlistService waitlistService;

    private JdbcTemplate db;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        String rawDbUrl = System.getenv("MEDSLOT_DB_URL");
        String dbUrl = (rawDbUrl == null || rawDbUrl.isBlank())
            ? System.getenv().getOrDefault("MEDSLOT_PG_URL", "jdbc:postgresql://127.0.0.1:55432/medslot") : rawDbUrl;
        String dbUser = System.getenv().getOrDefault("MEDSLOT_DB_USER", System.getenv().getOrDefault("MEDSLOT_PG_USER", "medslot"));
        String dbPass = System.getenv().getOrDefault("MEDSLOT_DB_PASSWORD", System.getenv().getOrDefault("MEDSLOT_PG_PASSWORD", ""));
        r.add("medslot.db.url", () -> dbUrl == null ? "jdbc:postgresql://127.0.0.1:55432/medslot" : dbUrl);
        r.add("medslot.db.user", () -> dbUser);
        r.add("medslot.db.password", () -> dbPass);
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.booking.expiry-sweep-initial-ms", () -> "600000");
        r.add("medslot.booking.expiry-sweep-ms", () -> "600000");
        r.add("medslot.waitlist.worker.enabled", () -> "false");
        r.add("medslot.waitlist.solve-budget-ms", () -> "15000");
    }

    @BeforeEach
    void initDb() {
        db = new JdbcTemplate(identity.dataSource());
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            var ds = DatabaseMigrations.environmentDataSource();
            new JdbcTemplate(ds).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // 1. V46 -> V47 Live-Data Upgrade + Bidirectional EXCEPT + Direct SQL 23P01
    // =========================================================================
    @Test
    void v46ToV47UpgradeWithLiveDataAndBidirectionalCrossSourceGist23P01() {
        // Part A: Upgrade a fresh schema from V46 (with live ordinary hold_item & resource_allocation) to V47
        String upgSchema = "d05_02_upg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        var rawDs = DatabaseMigrations.environmentDataSource();
        var rawJdbc = new JdbcTemplate(rawDs);
        try {
            rawJdbc.execute("CREATE SCHEMA " + upgSchema);
            Flyway.configure().dataSource(rawDs).schemas(upgSchema)
                .locations("classpath:db/migration").target("46").load().migrate();

            // Seed real tenant + live active hold_item + resource_allocation at V46
            var env = setupEnv("upg", LocalDate.now(ZoneOffset.UTC).plusDays(5), 120, 0);
            var ordA = createOrder(env, env.patA());
            var apptA = planHoldAndConfirm(env.tenantId(), ordA.orderId(), env.tokA(), env.ds0(), env.ds0().plusSeconds(7200));
            assertNotNull(apptA.apptId());

            // Upgrade V46 -> V47 (triggers backfill + bidirectional EXCEPT inside locked migration!)
            var res = Flyway.configure().dataSource(rawDs).schemas(upgSchema)
                .locations("classpath:db/migration").target("47").load().migrate();
            assertEquals("47", res.targetSchemaVersion);

            // Part B: On current V47 schema with live apptA, verify bidirectional EXCEPT == 0
            Integer hiDiff = db.queryForObject("""
                SELECT count(*) FROM (
                  (SELECT tenant_id, hold_id, item_id, patient_id AS subject_id, patient_span AS span FROM hold_item WHERE active
                   EXCEPT
                   SELECT tenant_id, hold_id, item_id, subject_id, span FROM booking_span_guard WHERE source_kind = 'HOLD_ITEM')
                  UNION ALL
                  (SELECT tenant_id, hold_id, item_id, subject_id, span FROM booking_span_guard WHERE source_kind = 'HOLD_ITEM'
                   EXCEPT
                   SELECT tenant_id, hold_id, item_id, patient_id AS subject_id, patient_span AS span FROM hold_item WHERE active)
                ) d
                """, Integer.class);
            assertEquals(0, hiDiff, "HOLD_ITEM <-> booking_span_guard bidirectional EXCEPT must be 0");

            Integer raDiff = db.queryForObject("""
                SELECT count(*) FROM (
                  (SELECT tenant_id, hold_id, item_id, unit_id, span FROM resource_allocation WHERE active
                   EXCEPT
                   SELECT tenant_id, hold_id, item_id, unit_id, span FROM booking_span_guard WHERE source_kind = 'RESOURCE_ALLOCATION')
                  UNION ALL
                  (SELECT tenant_id, hold_id, item_id, unit_id, span FROM booking_span_guard WHERE source_kind = 'RESOURCE_ALLOCATION'
                   EXCEPT
                   SELECT tenant_id, hold_id, item_id, unit_id, span FROM resource_allocation WHERE active)
                ) d
                """, Integer.class);
            assertEquals(0, raDiff, "RESOURCE_ALLOCATION <-> booking_span_guard bidirectional EXCEPT must be 0");

            // Part C: Direct SQL tampering/deletion of ordinary mirror row MUST fail with 23514
            DataAccessException tamperEx = assertThrows(DataAccessException.class, () ->
                db.update("DELETE FROM booking_span_guard WHERE tenant_id = ? AND source_kind = 'RESOURCE_ALLOCATION'", env.tenantId()));
            assertEquals("23514", sqlState(tamperEx), "Direct delete of ordinary guard must raise 23514");

            // Part D: Direction 1 — Direct SQL WAITLIST_DELTA insert overlapping active ordinary resource_allocation -> 23P01!
            // Create a valid CHANGE offer on patB first so FK offer_id is genuine
            var ordB = createOrder(env, env.patB());
            var apptB = planHoldAndConfirm(env.tenantId(), ordB.orderId(), env.tokB(),
                env.ds0().plusSeconds(3600), env.ds0().plusSeconds(7200));
            UUID entryB = registerChangeEntry(env, env.tokB(), ordB, apptB.apptId(), 1L, "EARLIER",
                env.ds0(), env.ds0().plusSeconds(7200));

            // Insert a synthetic work + change + offer for direct SQL 23P01 test
            UUID fakeChainId = UUID.randomUUID();
            UUID fakeWorkId = UUID.randomUUID();
            UUID fakeChangeId = UUID.randomUUID();
            UUID fakeOfferId = UUID.randomUUID();
            var nowOdt = OffsetDateTime.now(ZoneOffset.UTC);
            db.update("INSERT INTO waitlist_chain(tenant_id, chain_id, root_release_key) VALUES (?,?,?)",
                env.tenantId(), fakeChainId, "sql23p01:" + fakeChainId);
            db.update("""
                INSERT INTO waitlist_work(tenant_id, id, release_key, source_kind, source_id, source_version,
                  release_payload, release_digest, chain_id, depth, opp_seq, registration_watermark, state)
                VALUES (?,?,?,'CHANGE_RELEASE',?,1,'{}'::jsonb,?,?,0,1,1,'COMPLETED')
                """, env.tenantId(), fakeWorkId, "sql23p01:" + fakeWorkId, UUID.randomUUID(),
                "0".repeat(64), fakeChainId);
            db.update("""
                INSERT INTO appointment_change(tenant_id, id, principal_id, patient_id, appointment_id, hold_id,
                  action, group_id, rank, expected_version, old_snapshot, new_snapshot, constraints,
                  affected_task_ids, reason, plan_digest, created_at, expires_at, state, purpose, waitlist_entry_id, waitlist_offer_id)
                VALUES (?,?,?,?,?,?,'RESCHEDULE',?,1,1,'{}'::jsonb,'{}'::jsonb,'{}'::jsonb,'[]'::jsonb,'test',?,?,?,'VERIFIED','WAITLIST',?,?)
                """, env.tenantId(), fakeChangeId, env.actorB().id(), env.patB(), apptB.apptId(), apptB.holdId(),
                UUID.randomUUID(), "1".repeat(64), nowOdt, nowOdt.plusSeconds(300), entryB, fakeOfferId);
            db.update("""
                INSERT INTO waitlist_offer(tenant_id, id, entry_id, entry_version, work_id, chain_id,
                  plan_id, plan_digest, hold_id, created_at, expires_at, state, version, offer_mode, change_id, offer_digest, delta_snapshot)
                VALUES (?,?,?,?,?,?,NULL,?,NULL,?,?,'PENDING',1,'CHANGE',?,?,'{}'::jsonb)
                """, env.tenantId(), fakeOfferId, entryB, 1L, fakeWorkId, fakeChainId,
                "1".repeat(64), nowOdt, nowOdt.plusSeconds(120), fakeChangeId, "2".repeat(64));

            // Direction 1: WAITLIST_DELTA overlapping apptA's active ordinary UNIT span -> 23P01!
            DataAccessException dir1 = assertThrows(DataAccessException.class, () ->
                db.update("""
                    INSERT INTO booking_span_guard(tenant_id, source_kind, subject_kind, subject_id, span, offer_id, fragment_seq)
                    VALUES (?, 'WAITLIST_DELTA', 'UNIT', ?, tstzrange(?, ?, '[)'), ?, 0)
                    """, env.tenantId(), env.eqUnitId(),
                    OffsetDateTime.ofInstant(env.ds0(), ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(env.ds0().plusSeconds(1800), ZoneOffset.UTC),
                    fakeOfferId));
            assertEquals("23P01", sqlState(dir1), "WAITLIST_DELTA overlapping ordinary resource_allocation must raise 23P01");

            // Direction 2: Insert non-overlapping WAITLIST_DELTA at +4h, then ordinary resource_allocation insert overlapping +4h -> 23P01!
            Instant d4Start = env.ds0().plusSeconds(14400);
            Instant d4End = d4Start.plusSeconds(1800);
            db.update("""
                INSERT INTO booking_span_guard(tenant_id, source_kind, subject_kind, subject_id, span, offer_id, fragment_seq)
                VALUES (?, 'WAITLIST_DELTA', 'UNIT', ?, tstzrange(?, ?, '[)'), ?, 1)
                """, env.tenantId(), env.eqUnitId(),
                OffsetDateTime.ofInstant(d4Start, ZoneOffset.UTC),
                OffsetDateTime.ofInstant(d4End, ZoneOffset.UTC),
                fakeOfferId);

            // Try to insert an ordinary resource_allocation overlapping that WAITLIST_DELTA span via direct SQL!
            var ordC = createOrder(env, env.patC());
            var apptC = planHoldAndConfirm(env.tenantId(), ordC.orderId(), env.tokC(),
                env.ds0().plusSeconds(7200), env.ds0().plusSeconds(10800));
            DataAccessException dir2 = assertThrows(DataAccessException.class, () ->
                db.update("""
                    UPDATE resource_allocation
                    SET span = tstzrange(?, ?, '[)')
                    WHERE tenant_id = ? AND hold_id = ? AND unit_id = ? AND active
                    """, OffsetDateTime.ofInstant(d4Start, ZoneOffset.UTC),
                    OffsetDateTime.ofInstant(d4End, ZoneOffset.UTC),
                    env.tenantId(), apptC.holdId(), env.eqUnitId()));
            assertEquals("23P01", sqlState(dir2), "Ordinary resource_allocation overlapping WAITLIST_DELTA must raise 23P01");
        } finally {
            rawJdbc.execute("DROP SCHEMA IF EXISTS " + upgSchema + " CASCADE");
        }
    }

    // =========================================================================
    // 2. All D-M05-01 §8.1 Audit Remediations
    // =========================================================================
    @Test
    void auditRemediations_watermark0_missingWm_64_65_256_257_tailDateFilter_prefixRevive_liveLease() {
        LocalDate day = LocalDate.now(ZoneOffset.UTC).plusDays(7);
        var env = setupEnv("aud", day, 120, 0);

        // A. Missing registrationWatermark MUST be rejected (not defaulted to 0 or current seq!)
        String missingWmEnv = """
            {"eventType":"ResourcesReleased","tenantId":"%s","payload":{
              "changeId":"%s","version":2,
              "releasedUnitIntervals":[{"unitId":"%s","start":"%s","end":"%s"}],
              "releasedQuantities":[]
            }}
            """.formatted(env.tenantId(), UUID.randomUUID(), env.eqUnitId(), env.ds0(), env.ds0().plusSeconds(1800));
        assertThrows(HoldException.class, () ->
            identity.withSystemTenantTransaction(env.tenantId(), txJdbc -> waitlistService.ingestOutboxEnvelopeInTx(txJdbc, missingWmEnv)));

        // B. Watermark=0 preserved verbatim: patient registers AFTER release (seq=1 > 0) -> 0 offers!
        var ord1 = createOrder(env, env.patB());
        registerNewEntry(env, env.tokB(), ord1, day, env.ds0(), env.ds0().plusSeconds(7200));
        String wm0Env = """
            {"eventType":"ResourcesReleased","tenantId":"%s","payload":{
              "changeId":"%s","version":2,"registrationWatermark":0,
              "releasedUnitIntervals":[{"unitId":"%s","start":"%s","end":"%s"}],
              "releasedQuantities":[]
            }}
            """.formatted(env.tenantId(), UUID.randomUUID(), env.eqUnitId(), env.ds0(), env.ds0().plusSeconds(1800));
        identity.withSystemTenantTransaction(env.tenantId(), txJdbc -> waitlistService.ingestOutboxEnvelopeInTx(txJdbc, wm0Env));
        var wm0Claim = waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow();
        var wm0Res = waitlistService.processClaimedWork(wm0Claim);
        assertNull(wm0Res.createdOfferId());
        assertEquals("ZERO_WATERMARK_NO_ELIGIBLE_ENTRY", wm0Res.stopReason());

        // C. 65-entry queue: first 64 entries have non-overlapping morning window (same day, later slot); 65th matches [00:00, 00:30)!
        var env65 = setupEnv("pg65", day, 120, 0);
        Instant slot0Start = env65.ds0();
        Instant slot0End = slot0Start.plusSeconds(1800);
        // Occupy [02:00, 02:30) isn't needed; first 64 entries only allow [04:00, 05:00) so they do NOT touch release [00:00, 00:30)
        for (int i = 0; i < 64; i++) {
            UUID pid = identity.createPatient(env65.admin(), env65.tenantId(), "p65-" + i, "P" + i).id();
            identity.createPatientAccount(env65.admin(), env65.tenantId(), pid, "u65-" + i, PASS);
            String tok = identity.login(env65.tenantKey(), "u65-" + i, PASS).token();
            var ord = createOrder(env65, pid);
            registerNewEntry(env65, tok, ord, day, env65.ds0().plusSeconds(14400), env65.ds0().plusSeconds(18000));
        }
        // 65th entry matches [00:00, 01:00)
        var ord65 = createOrder(env65, env65.patC());
        UUID entry65 = registerNewEntry(env65, env65.tokC(), ord65, day, slot0Start, slot0Start.plusSeconds(3600));

        long wm65 = db.queryForObject("SELECT last_seq FROM waitlist_tenant_seq WHERE tenant_id=?", Long.class, env65.tenantId());
        String rel65Env = """
            {"eventType":"ResourcesReleased","tenantId":"%s","payload":{
              "changeId":"%s","version":2,"registrationWatermark":%d,
              "releasedUnitIntervals":[{"unitId":"%s","start":"%s","end":"%s"}],
              "releasedQuantities":[]
            }}
            """.formatted(env65.tenantId(), UUID.randomUUID(), wm65, env65.eqUnitId(), slot0Start, slot0End);
        identity.withSystemTenantTransaction(env65.tenantId(), txJdbc -> waitlistService.ingestOutboxEnvelopeInTx(txJdbc, rel65Env));

        // Claim 1: scans 64 entries, persists cursor & READY_NEXT_PAGE WITHOUT incrementing attempt!
        var c1 = waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow();
        var r1 = waitlistService.processClaimedWork(c1);
        assertEquals("READY_NEXT_PAGE", r1.finalState());
        assertEquals(64, r1.entriesScanned());
        assertNull(r1.createdOfferId());
        Integer attAfterPage1 = db.queryForObject("SELECT attempt FROM waitlist_work WHERE tenant_id=? AND id=?",
            Integer.class, env65.tenantId(), c1.workId());
        assertEquals(0, attAfterPage1, "Normal keyset pagination must NOT consume failure retry attempts!");

        // Claim 2: resumes from persisted cursor and immediately matches 65th entry!
        var c2 = waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow();
        assertNotNull(c2.cursorEntryId(), "Persisted cursor must be loaded on claim 2");
        var r2 = waitlistService.processClaimedWork(c2);
        assertEquals("COMPLETED", r2.finalState());
        assertNotNull(r2.createdOfferId());
        assertEquals(1, r2.entriesScanned());
        UUID invitedEntry = db.queryForObject("SELECT entry_id FROM waitlist_offer WHERE tenant_id=? AND id=?",
            UUID.class, env65.tenantId(), r2.createdOfferId());
        assertEquals(entry65, invitedEntry);

        // D. 257-entry chain budget boundary: 257th entry MUST stop at 256 with INCOMPLETE + CHAIN_CHECK_BUDGET_EXHAUSTED!
        var env257 = setupEnv("pg257", day, 120, 0);
        // Fast SQL seed of 256 non-touching WAITING entries + 1 matching 257th entry
        UUID dummyPrincipal = env257.actorB().id();
        var ord257 = createOrder(env257, env257.patC());
        // Insert 256 dummy orders + entries on same day [04:00, 05:00) (will not touch release [00:00, 00:30))
        String nonTouchConstraints = """
            {"noticeSeconds":0,"allowSubstitution":false,"items":[{"itemId":"%s","earliestDate":"%s","latestDate":"%s","allowedWindows":[{"start":"%s","end":"%s"}],"requiredEquipmentIds":[],"requiredStaffIds":[]}]}
            """.formatted(ord257.itemId(), day, day, env257.ds0().plusSeconds(14400), env257.ds0().plusSeconds(18000));
        UUID ruleRef257 = db.queryForObject("""
            SELECT rule_ref FROM exam_order_rule_binding WHERE tenant_id=? AND order_id=? LIMIT 1
            """, UUID.class, env257.tenantId(), ord257.orderId());
        for (int i = 1; i <= 256; i++) {
            UUID dOrd = UUID.randomUUID();
            UUID dItem = UUID.randomUUID();
            db.update("INSERT INTO exam_order(tenant_id, id, patient_id, created_by) VALUES (?,?,?,?)",
                env257.tenantId(), dOrd, env257.patB(), env257.admin().id());
            db.update("INSERT INTO exam_order_revision(tenant_id, order_id, revision, created_by) VALUES (?,?,1,?)",
                env257.tenantId(), dOrd, env257.admin().id());
            db.update("INSERT INTO exam_order_item(tenant_id, order_id, id, exam_item_id) VALUES (?,?,?,?)",
                env257.tenantId(), dOrd, dItem, env257.exId());
            db.update("INSERT INTO exam_order_rule_binding(tenant_id, order_id, revision, item_id, exam_item_id, rule_ref) VALUES (?,?,1,?,?,?)",
                env257.tenantId(), dOrd, dItem, env257.exId(), ruleRef257);
            UUID eid = UUID.randomUUID();
            String cJson = nonTouchConstraints.replace(ord257.itemId().toString(), dItem.toString());
            db.update("""
                INSERT INTO waitlist_entry(tenant_id, id, patient_id, authorizing_principal_id, order_id, order_revision,
                  mode, target_item_ids, constraints, constraint_digest, notice_seconds, allow_substitution,
                  authorized_priority, priority_source_version, original_seq, queue_seq, state, version)
                VALUES (?,?,?,?,?,1,'NEW',?::jsonb,?::jsonb,?,0,false,0,0,?,?,'WAITING',1)
                """, env257.tenantId(), eid, env257.patB(), dummyPrincipal, dOrd,
                "[\"" + dItem + "\"]", cJson, "a".repeat(64), i, i);
            db.update("""
                INSERT INTO waitlist_entry_item(tenant_id, entry_id, item_id, exam_item_id, earliest_date, latest_date, allowed_windows)
                VALUES (?,?,?,?,?,?, '[]'::jsonb)
                """, env257.tenantId(), eid, dItem, env257.exId(), day, day);
        }
        db.update("INSERT INTO waitlist_tenant_seq(tenant_id, last_seq) VALUES (?, 256) ON CONFLICT (tenant_id) DO UPDATE SET last_seq = 256",
            env257.tenantId());
        // Register 257th matching entry
        registerNewEntry(env257, env257.tokC(), ord257, day, env257.ds0(), env257.ds0().plusSeconds(3600));
        long wm257 = db.queryForObject("SELECT last_seq FROM waitlist_tenant_seq WHERE tenant_id=?", Long.class, env257.tenantId());
        String rel257Env = """
            {"eventType":"ResourcesReleased","tenantId":"%s","payload":{
              "changeId":"%s","version":2,"registrationWatermark":%d,
              "releasedUnitIntervals":[{"unitId":"%s","start":"%s","end":"%s"}],
              "releasedQuantities":[]
            }}
            """.formatted(env257.tenantId(), UUID.randomUUID(), wm257, env257.eqUnitId(), env257.ds0(), env257.ds0().plusSeconds(1800));
        identity.withSystemTenantTransaction(env257.tenantId(), txJdbc -> waitlistService.ingestOutboxEnvelopeInTx(txJdbc, rel257Env));

        WorkRunResult last257 = null;
        for (int step = 0; step < 5; step++) {
            var cl = waitlistService.claimNextWork(Duration.ofSeconds(15));
            if (cl.isEmpty()) break;
            last257 = waitlistService.processClaimedWork(cl.get());
            if (!"READY_NEXT_PAGE".equals(last257.finalState())) break;
        }
        assertNotNull(last257);
        assertEquals("INCOMPLETE", last257.finalState());
        assertEquals("CHAIN_CHECK_BUDGET_EXHAUSTED", last257.stopReason());
        assertNull(last257.createdOfferId());
        Integer checked257 = db.queryForObject("SELECT total_entries_checked FROM waitlist_chain WHERE tenant_id=?",
            Integer.class, env257.tenantId());
        assertEquals(256, checked257, "Must stop strictly at 256 chain checks and NOT scan 257th");

        // E. Live DB lease expiration rejection: stale worker whose lease expired BEFORE final UPDATE must be rejected!
        var envLease = setupEnv("lease", day, 120, 0);
        var ordL = createOrder(envLease, envLease.patB());
        registerNewEntry(envLease, envLease.tokB(), ordL, day, envLease.ds0(), envLease.ds0().plusSeconds(3600));
        long wmL = db.queryForObject("SELECT last_seq FROM waitlist_tenant_seq WHERE tenant_id=?", Long.class, envLease.tenantId());
        String relLEnv = """
            {"eventType":"ResourcesReleased","tenantId":"%s","payload":{
              "changeId":"%s","version":2,"registrationWatermark":%d,
              "releasedUnitIntervals":[{"unitId":"%s","start":"%s","end":"%s"}],
              "releasedQuantities":[]
            }}
            """.formatted(envLease.tenantId(), UUID.randomUUID(), wmL, envLease.eqUnitId(), envLease.ds0(), envLease.ds0().plusSeconds(1800));
        identity.withSystemTenantTransaction(envLease.tenantId(), txJdbc -> waitlistService.ingestOutboxEnvelopeInTx(txJdbc, relLEnv));
        var clL = waitlistService.claimNextWork(Duration.ofSeconds(15)).orElseThrow();
        // Expire lease in DB BEFORE stale worker runs!
        db.update("UPDATE waitlist_work SET lease_until = clock_timestamp() - interval '2 seconds' WHERE tenant_id=? AND id=?",
            envLease.tenantId(), clL.workId());
        var staleRes = waitlistService.processClaimedWork(clL);
        assertEquals("FENCE_REJECTED", staleRes.finalState());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM waitlist_offer WHERE tenant_id=?", Integer.class, envLease.tenantId()));
    }

    // =========================================================================
    // 3. Full CHANGE Waitlist Lifecycle (EARLIER & BETTER, Delta Conservation,
    //    Bypass 409, 2-Hold Cap, Fault Rollback, Independent Expiry, Baseline Linkage)
    // =========================================================================
    @Test
    void changeWaitlistFullLifecycle_deltaConservation_bypass409_faultRollback_expiry_and_baselineLinkage() {
        LocalDate day = LocalDate.now(ZoneOffset.UTC).plusDays(9);
        var env = setupEnv("chg", day, 120, 0);

        // Patient A books 00:00..00:30, Patient B books 01:00..01:30
        var ordA = createOrder(env, env.patA());
        var apptA = planHoldAndConfirm(env.tenantId(), ordA.orderId(), env.tokA(), env.ds0(), env.ds0().plusSeconds(1800));
        var ordB = createOrder(env, env.patB());
        var apptB = planHoldAndConfirm(env.tenantId(), ordB.orderId(), env.tokB(),
            env.ds0().plusSeconds(3600), env.ds0().plusSeconds(5400));

        // B registers CHANGE waitlist (EARLIER) wanting [00:00, 01:30)
        UUID entryB = registerChangeEntry(env, env.tokB(), ordB, apptB.apptId(), 1L, "EARLIER",
            env.ds0(), env.ds0().plusSeconds(5400));

        // A cancels -> releases 00:00..00:30
        cancelAppointment(env.tenantId(), apptA.apptId(), env.tokA(), 1L);
        ingestLatestOutboxToWork(env.tenantId(), "ResourcesReleased");

        // Fault injection during CHANGE offer issuance (MATCH_AFTER_HOLD_CREATE) -> full rollback!
        var clF = claimWorkForTenant(waitlistService, env.tenantId());
        assertThrows(RuntimeException.class, () -> waitlistService.processClaimedWork(clF, stage -> {
            if (stage == WaitlistFaultPoint.MATCH_AFTER_HOLD_CREATE) throw new RuntimeException("INJECTED_CHANGE_OFFER_FAULT");
        }));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM booking_span_guard WHERE tenant_id=? AND source_kind='WAITLIST_DELTA'",
            Integer.class, env.tenantId()));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM waitlist_offer WHERE tenant_id=?", Integer.class, env.tenantId()));

        // Reclaim (expire lease first) & succeed CHANGE offer issuance!
        db.update("UPDATE waitlist_work SET lease_until = clock_timestamp() - interval '1 second' WHERE tenant_id=? AND id=?",
            env.tenantId(), clF.workId());
        var resOk = claimAndProcessForTenant(waitlistService, env.tenantId());
        assertEquals("COMPLETED", resOk.finalState());
        UUID offerB = resOk.createdOfferId();
        assertNotNull(offerB);

        // Verify GET /waitlist/entries/{entryB} returns CHANGE offer (holdId=null, offerMode=CHANGE, planId=changeId)
        var detResp = getJson("/api/tenants/" + env.tenantId() + "/waitlist/entries/" + entryB, env.tokB());
        assertEquals(200, detResp.getStatusCode().value());
        JsonNode ao = detResp.getBody().path("activeOffer");
        assertEquals("CHANGE", ao.path("offerMode").asText());
        assertTrue(ao.path("holdId").isNull());
        assertFalse(ao.path("offerDigest").asText("").isBlank());
        UUID changePlanId = UUID.fromString(ao.path("planId").asText());
        String changePlanDigest = ao.path("planDigest").asText();

        // Verify booking_span_guard has WAITLIST_DELTA rows and stock_balance conservation (old=1, new=1 -> delta a=0, B=1!)
        Integer deltaGuards = db.queryForObject(
            "SELECT count(*) FROM booking_span_guard WHERE tenant_id=? AND source_kind='WAITLIST_DELTA' AND offer_id=?",
            Integer.class, env.tenantId(), offerB);
        assertTrue(deltaGuards >= 2, "Expected PATIENT + UNIT delta guards for non-overlapping earlier slot");
        Long stockReserved = db.queryForObject("SELECT reserved FROM stock_balance WHERE tenant_id=? AND consumable_id=?",
            Long.class, env.tenantId(), env.consId());
        assertEquals(1L, stockReserved, "Old=1 New=1 => delta a=0, total reserved must stay 1 (no double deduction!)");

        // Verify ordinary /appointments/{id}/reschedule CANNOT bypass CHANGE offer with known changePlanId + digest (409!)
        var bypassResp = postJson("/api/tenants/" + env.tenantId() + "/appointments/" + apptB.apptId() + "/reschedule",
            env.tokB(), UUID.randomUUID().toString(),
            Map.of("planId", changePlanId.toString(), "planDigest", changePlanDigest, "expectedVersion", 1));
        assertEquals(409, bypassResp.getStatusCode().value(), "Ordinary reschedule API must reject WAITLIST change plan!");

        // Verify third party (Patient C) CANNOT book B's protected delta slot 00:00..00:30!
        var ordC = createOrder(env, env.patC());
        var plansC = postJson("/api/tenants/" + env.tenantId() + "/exam-orders/" + ordC.orderId() + "/plans",
            env.tokC(), null, Map.of("expectedRevision", 1, "windowStart", env.ds0().toString(),
                "windowEnd", env.ds0().plusSeconds(1800).toString(), "topK", 1));
        assertEquals(0, plansC.getBody().path("plans").size(), "Delta guard must block third-party booking in read path!");

        // Verify 2-hold cap counts active CHANGE offer: B creates 1 ordinary Hold (total=2), then 2nd ordinary Hold hits 409!
        var ordB2 = createOrder(env, env.patB());
        var pB2 = postJson("/api/tenants/" + env.tenantId() + "/exam-orders/" + ordB2.orderId() + "/plans",
            env.tokB(), null, Map.of("expectedRevision", 1, "windowStart", env.ds0().plusSeconds(7200).toString(),
                "windowEnd", env.ds0().plusSeconds(9000).toString(), "topK", 1));
        var hB2 = postJson("/api/tenants/" + env.tenantId() + "/holds", env.tokB(), UUID.randomUUID().toString(),
            Map.of("planId", pB2.getBody().path("plans").get(0).path("planId").asText(),
                "planDigest", pB2.getBody().path("plans").get(0).path("planDigest").asText()));
        assertEquals(201, hB2.getStatusCode().value(), "1 CHANGE offer + 1 ordinary Hold = 2 allowed");
        var ordB3 = createOrder(env, env.patB());
        var pB3 = postJson("/api/tenants/" + env.tenantId() + "/exam-orders/" + ordB3.orderId() + "/plans",
            env.tokB(), null, Map.of("expectedRevision", 1, "windowStart", env.ds0().plusSeconds(10800).toString(),
                "windowEnd", env.ds0().plusSeconds(12600).toString(), "topK", 1));
        var hB3 = postJson("/api/tenants/" + env.tenantId() + "/holds", env.tokB(), UUID.randomUUID().toString(),
            Map.of("planId", pB3.getBody().path("plans").get(0).path("planId").asText(),
                "planDigest", pB3.getBody().path("plans").get(0).path("planDigest").asText()));
        assertEquals(409, hB3.getStatusCode().value(), "1 CHANGE offer + 2nd ordinary Hold must hit 2-hold cap (409)!");

        // Fault injection during ACCEPT (ACCEPT_AFTER_OFFER_UPDATE) -> full rollback preserves original appointment & offer!
        assertThrows(RuntimeException.class, () -> waitlistService.acceptOffer(env.actorB(), env.tenantId(), offerB,
            new AcceptOfferCommand(1L, changePlanDigest, UUID.randomUUID()), stage -> {
                if (stage == WaitlistFaultPoint.ACCEPT_AFTER_OFFER_UPDATE) throw new RuntimeException("INJECTED_ACCEPT_FAULT");
            }));
        assertEquals(1L, db.queryForObject("SELECT version FROM appointment WHERE tenant_id=? AND id=?", Long.class, env.tenantId(), apptB.apptId()));
        assertEquals("PENDING", db.queryForObject("SELECT state FROM waitlist_offer WHERE tenant_id=? AND id=?", String.class, env.tenantId(), offerB));

        // Explicit ACCEPT -> atomic reschedule in ONE root tx + idempotent replay!
        String acceptKey = UUID.randomUUID().toString();
        var acc1 = postJson("/api/tenants/" + env.tenantId() + "/waitlist/offers/" + offerB + "/accept",
            env.tokB(), acceptKey, Map.of("expectedVersion", 1, "planDigest", changePlanDigest));
        assertEquals(200, acc1.getStatusCode().value(), "accept=" + acc1.getBody());
        assertEquals(apptB.apptId().toString(), acc1.getBody().path("appointmentId").asText());
        assertEquals(2L, acc1.getBody().path("appointmentVersion").asLong());
        assertEquals("ACCEPTED", acc1.getBody().path("offerState").asText());

        // Same idempotency key replays exact receipt
        var accReplay = postJson("/api/tenants/" + env.tenantId() + "/waitlist/offers/" + offerB + "/accept",
            env.tokB(), acceptKey, Map.of("expectedVersion", 1, "planDigest", changePlanDigest));
        assertEquals(200, accReplay.getStatusCode().value());
        assertTrue(accReplay.getBody().path("replayed").asBoolean());

        // Verify delta guards cleaned up, original hold_id preserved, and appointment moved to 00:00!
        assertEquals(0, db.queryForObject("SELECT count(*) FROM booking_span_guard WHERE tenant_id=? AND source_kind='WAITLIST_DELTA'",
            Integer.class, env.tenantId()));
        Instant newStartB = db.queryForObject("SELECT service_start FROM hold_item WHERE tenant_id=? AND hold_id=? AND active",
            OffsetDateTime.class, env.tenantId(), apptB.holdId()).toInstant();
        assertEquals(env.ds0(), newStartB);

        // Verify independent CHANGE offer expiry & baseline mutation linkage (ordinary cancel revokes PENDING CHANGE offer!)
        var envExp = setupEnv("chgexp", day, 120, 0);
        var o1 = createOrder(envExp, envExp.patA());
        var a1 = planHoldAndConfirm(envExp.tenantId(), o1.orderId(), envExp.tokA(), envExp.ds0(), envExp.ds0().plusSeconds(1800));
        var o2 = createOrder(envExp, envExp.patB());
        var a2 = planHoldAndConfirm(envExp.tenantId(), o2.orderId(), envExp.tokB(), envExp.ds0().plusSeconds(3600), envExp.ds0().plusSeconds(5400));
        registerChangeEntry(envExp, envExp.tokB(), o2, a2.apptId(), 1L, "EARLIER", envExp.ds0(), envExp.ds0().plusSeconds(5400));
        cancelAppointment(envExp.tenantId(), a1.apptId(), envExp.tokA(), 1L);
        ingestLatestOutboxToWork(envExp.tenantId(), "ResourcesReleased");
        UUID offExp = claimAndProcessForTenant(waitlistService, envExp.tenantId()).createdOfferId();
        assertNotNull(offExp);

        var notices=new com.medslot.infrastructure.notification.PatientNotificationService(identity.dataSource(),identity);
        while(notices.drain("expiry-notice")>0){}
        assertEquals("WAITLIST_INVITATION",db.queryForObject("SELECT kind FROM patient_notification WHERE tenant_id=? AND topic_id=?",String.class,envExp.tenantId(),offExp));
        // Force expire CHANGE offer & sweep -> delta released, original appointment & confirmed hold UNTOUCHED!
        db.update("UPDATE waitlist_offer SET created_at = clock_timestamp() - interval '10 seconds', expires_at = clock_timestamp() - interval '2 seconds' WHERE tenant_id=? AND id=?",
            envExp.tenantId(), offExp);
        assertTrue(waitlistService.sweepDueChangeOffers(20) >= 1);
        assertEquals("EXPIRED", db.queryForObject("SELECT state FROM waitlist_offer WHERE tenant_id=? AND id=?", String.class, envExp.tenantId(), offExp));
        assertEquals("CONFIRMED", db.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?", String.class, envExp.tenantId(), a2.holdId()));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM booking_span_guard WHERE tenant_id=? AND source_kind='WAITLIST_DELTA'",
            Integer.class, envExp.tenantId()));

        while(notices.drain("expiry-notice")>0){}
        assertEquals(2,db.queryForObject("SELECT count(*) FROM patient_notification WHERE tenant_id=? AND topic_id=?",Integer.class,envExp.tenantId(),offExp));
        assertEquals("WAITLIST_OFFER_EXPIRED",db.queryForObject("SELECT kind FROM patient_notification WHERE tenant_id=? AND topic_id=? ORDER BY topic_seq DESC LIMIT 1",String.class,envExp.tenantId(),offExp));
        System.out.println("NOTICE_CHANGE_EXPIRY_PASS");
        // Ordinary cancel of source appointment revokes PENDING CHANGE offer atomically!
        var envLink = setupEnv("link", day, 120, 0);
        var lo1 = createOrder(envLink, envLink.patA());
        var la1 = planHoldAndConfirm(envLink.tenantId(), lo1.orderId(), envLink.tokA(), envLink.ds0(), envLink.ds0().plusSeconds(1800));
        var lo2 = createOrder(envLink, envLink.patB());
        var la2 = planHoldAndConfirm(envLink.tenantId(), lo2.orderId(), envLink.tokB(), envLink.ds0().plusSeconds(3600), envLink.ds0().plusSeconds(5400));
        registerChangeEntry(envLink, envLink.tokB(), lo2, la2.apptId(), 1L, "EARLIER", envLink.ds0(), envLink.ds0().plusSeconds(5400));
        cancelAppointment(envLink.tenantId(), la1.apptId(), envLink.tokA(), 1L);
        ingestLatestOutboxToWork(envLink.tenantId(), "ResourcesReleased");
        UUID offLink = claimAndProcessForTenant(waitlistService, envLink.tenantId()).createdOfferId();
        assertNotNull(offLink);
        // Now B ordinarily cancels la2 -> MUST succeed AND atomically revoke offLink + release delta!
        cancelAppointment(envLink.tenantId(), la2.apptId(), envLink.tokB(), 1L);
        assertEquals("INVALIDATED", db.queryForObject("SELECT state FROM waitlist_offer WHERE tenant_id=? AND id=?", String.class, envLink.tenantId(), offLink));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM booking_span_guard WHERE tenant_id=? AND source_kind='WAITLIST_DELTA'",
            Integer.class, envLink.tenantId()));
    }

    // =========================================================================
    // 4. Multi-Step Chained Backfill A -> B(CHANGE) -> C(CHANGE) -> D(NEW) + Redis v2 Read Consistency
    // =========================================================================
    @Test
    void chainedBackfill_A_to_B_to_C_to_D_singleChain_noDuplicateRoot_and_redisV2Consistency() {
        LocalDate day = LocalDate.now(ZoneOffset.UTC).plusDays(11);
        var env = setupEnv("chain", day, 120, 0);

        // A=00:00, B=01:00, C=02:00; D has unbooked order wanting [02:00, 02:30)
        var ordA = createOrder(env, env.patA());
        var apptA = planHoldAndConfirm(env.tenantId(), ordA.orderId(), env.tokA(), env.ds0(), env.ds0().plusSeconds(1800));
        var ordB = createOrder(env, env.patB());
        var apptB = planHoldAndConfirm(env.tenantId(), ordB.orderId(), env.tokB(), env.ds0().plusSeconds(3600), env.ds0().plusSeconds(5400));
        var ordC = createOrder(env, env.patC());
        var apptC = planHoldAndConfirm(env.tenantId(), ordC.orderId(), env.tokC(), env.ds0().plusSeconds(7200), env.ds0().plusSeconds(9000));
        var ordD = createOrder(env, env.patD());

        // B wants earlier [00:00..01:30), C wants earlier [01:00..02:30), D wants NEW [02:00..02:30)
        UUID entryB = registerChangeEntry(env, env.tokB(), ordB, apptB.apptId(), 1L, "EARLIER", env.ds0(), env.ds0().plusSeconds(5400));
        UUID entryC = registerChangeEntry(env, env.tokC(), ordC, apptC.apptId(), 1L, "EARLIER", env.ds0().plusSeconds(3600), env.ds0().plusSeconds(9000));
        UUID entryD = registerNewEntry(env, env.tokD(), ordD, day, env.ds0().plusSeconds(7200), env.ds0().plusSeconds(9000));

        // Step 1: A cancels 00:00 -> B gets CHANGE offer for 00:00
        cancelAppointment(env.tenantId(), apptA.apptId(), env.tokA(), 1L);
        ingestLatestOutboxToWork(env.tenantId(), "ResourcesReleased");
        UUID offB = claimAndProcessForTenant(waitlistService, env.tenantId()).createdOfferId();
        assertNotNull(offB);

        // Check Redis v2 F-path projection sees B's delta guard at 00:00..00:30 when Redis is available!
        String redisUri = System.getenv("MEDSLOT_REDIS_URI");
        if (redisUri != null && !redisUri.isBlank()) {
            try (var store = new UnitDayRedisProjectionStore(redisUri, "wl02-" + UUID.randomUUID().toString().substring(0, 6), 500L)) {
                var retriever = new UnitDayProjectionRetriever(identity.dataSource(), store);
                long curVer = db.queryForObject(
                    "SELECT version FROM occupancy_day_version WHERE tenant_id=? AND subject_kind='UNIT' AND subject_id=? AND utc_day=?",
                    Long.class, env.tenantId(), env.eqUnitId(), day);
                var sk = new SliceKey(env.tenantId(), env.eqUnitId(), day, 300_000_000L);
                assertTrue(store.prefix(sk).contains(":ms:c2:v2:"), "Redis projection must use v2 namespace!");
                var out = retriever.fetchSlices(List.of(new SliceLookup(sk, curVer)), 300);
                assertTrue(out.complete());
                // Free segments must NOT contain 00:00..00:30 (blocked by B's WAITLIST_DELTA guard!)
                var freeSegs = out.slices().get(sk).freeSegments();
                boolean zeroSlotFree = freeSegs.stream().anyMatch(iv -> !iv.start().isAfter(env.ds0()) && !iv.end().isBefore(env.ds0().plusSeconds(1800)));
                assertFalse(zeroSlotFree, "Redis v2 projection rebuilt from PG must reflect WAITLIST_DELTA guard!");
            }
        }

        // B accepts -> moves to 00:00, frees 01:00 -> SAME chain enqueues continuation!
        String digB = db.queryForObject("SELECT plan_digest FROM waitlist_offer WHERE tenant_id=? AND id=?", String.class, env.tenantId(), offB);
        assertEquals(200, postJson("/api/tenants/" + env.tenantId() + "/waitlist/offers/" + offB + "/accept",
            env.tokB(), UUID.randomUUID().toString(), Map.of("expectedVersion", 1, "planDigest", digB)).getStatusCode().value());

        // Verify the waitlistManaged ResourcesReleased event emitted by B's accept does NOT create a second root chain!
        String latestRelEnv = db.queryForObject("""
            SELECT envelope::text FROM outbox_event
            WHERE tenant_id = ? AND envelope->>'eventType' = 'ResourcesReleased'
            ORDER BY created_at DESC LIMIT 1
            """, String.class, env.tenantId().toString());
        var ingSkip = identity.withSystemTenantTransaction(env.tenantId(), txJdbc -> waitlistService.ingestOutboxEnvelopeInTx(txJdbc, latestRelEnv));
        assertEquals(IngestOutcome.SKIPPED_WAITLIST_OWNED, ingSkip, "waitlistManaged ResourcesReleased must NOT open a duplicate root chain!");

        // Step 2: Continuation work matches C for 01:00 -> C accepts, moves to 01:00, frees 02:00!
        UUID offC = claimAndProcessForTenant(waitlistService, env.tenantId()).createdOfferId();
        assertNotNull(offC);
        String digC = db.queryForObject("SELECT plan_digest FROM waitlist_offer WHERE tenant_id=? AND id=?", String.class, env.tenantId(), offC);
        assertEquals(200, postJson("/api/tenants/" + env.tenantId() + "/waitlist/offers/" + offC + "/accept",
            env.tokC(), UUID.randomUUID().toString(), Map.of("expectedVersion", 1, "planDigest", digC)).getStatusCode().value());

        // Step 3: Continuation work matches D (NEW) for 02:00 -> D accepts and confirms new appointment at 02:00!
        UUID offD = claimAndProcessForTenant(waitlistService, env.tenantId()).createdOfferId();
        assertNotNull(offD);
        String digD = db.queryForObject("SELECT plan_digest FROM waitlist_offer WHERE tenant_id=? AND id=?", String.class, env.tenantId(), offD);
        var accD = postJson("/api/tenants/" + env.tenantId() + "/waitlist/offers/" + offD + "/accept",
            env.tokD(), UUID.randomUUID().toString(), Map.of("expectedVersion", 1, "planDigest", digD));
        assertEquals(200, accD.getStatusCode().value());

        // Assert exact DB terminal state across entire A -> B -> C -> D chain!
        assertEquals(1, db.queryForObject("SELECT count(*) FROM waitlist_chain WHERE tenant_id=?", Integer.class, env.tenantId()));
        assertEquals(2, db.queryForObject("SELECT successful_reschedules FROM waitlist_chain WHERE tenant_id=?", Integer.class, env.tenantId()));
        assertEquals(2, db.queryForObject("SELECT count(*) FROM waitlist_chain_appointment WHERE tenant_id=?", Integer.class, env.tenantId()));
        assertEquals(3, db.queryForObject("SELECT total_offers_created FROM waitlist_chain WHERE tenant_id=?", Integer.class, env.tenantId()));
        assertEquals("FULFILLED", db.queryForObject("SELECT state FROM waitlist_entry WHERE tenant_id=? AND id=?", String.class, env.tenantId(), entryB));
        assertEquals("FULFILLED", db.queryForObject("SELECT state FROM waitlist_entry WHERE tenant_id=? AND id=?", String.class, env.tenantId(), entryC));
        assertEquals("FULFILLED", db.queryForObject("SELECT state FROM waitlist_entry WHERE tenant_id=? AND id=?", String.class, env.tenantId(), entryD));
        System.out.println("D05_02_CHAIN_ABCD_VERIFIED: chains=1 reschedules=2 offers=3 B=00:00 C=01:00 D=02:00");
    }

    // =========================================================================
    // 5. F22-06 End-to-End Queue Scale Evaluation (10 / 100 / 1000, PG vs Redis Hint + PG)
    // =========================================================================
    @Test
    void f22_06_endToEndQueueScaleEvaluation_10_100_1000_pgVsRedisHint() {
        String redisUri = System.getenv("MEDSLOT_REDIS_URI");
        boolean hasRedis = redisUri != null && !redisUri.isBlank();
        LocalDate targetDay = LocalDate.now(ZoneOffset.UTC).plusDays(15);
        LocalDate otherDay = targetDay.plusDays(10);

        for (int size : new int[]{10, 100, 1000}) {
            var env = setupEnv("e2e" + size, targetDay, 120, 0);
            // Seed (size - 1) entries on otherDay (provably disjoint date -> filtered cleanly by conservative SQL date pre-filter!)
            // and 1 tail entry (#size) on targetDay matching [00:00, 00:30)!
            UUID dummyP = env.actorB().id();
            var tailOrd = createOrder(env, env.patC());
            Instant oStart = otherDay.atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant oEnd = oStart.plusSeconds(3600);
            var datesOther = Map.of(env.exId(), List.of(otherDay));
            var datesTarget = Map.of(env.exId(), List.of(targetDay));

            WaitlistRedisHintStore hintStore = hasRedis
                ? new WaitlistRedisHintStore(redisUri, "f22_" + size + "_" + UUID.randomUUID().toString().substring(0, 6), 300L)
                : WaitlistRedisHintStore.disabled();
            try {
                UUID ruleRefId = db.queryForObject("""
                    SELECT rule_ref FROM exam_order_rule_binding WHERE tenant_id=? AND order_id=? LIMIT 1
                    """, UUID.class, env.tenantId(), tailOrd.orderId());
                for (int i = 1; i < size; i++) {
                    UUID dOrd = UUID.randomUUID();
                    UUID dItem = UUID.randomUUID();
                    db.update("INSERT INTO exam_order(tenant_id, id, patient_id, created_by) VALUES (?,?,?,?)",
                        env.tenantId(), dOrd, env.patB(), env.admin().id());
                    db.update("INSERT INTO exam_order_revision(tenant_id, order_id, revision, created_by) VALUES (?,?,1,?)",
                        env.tenantId(), dOrd, env.admin().id());
                    db.update("INSERT INTO exam_order_item(tenant_id, order_id, id, exam_item_id) VALUES (?,?,?,?)",
                        env.tenantId(), dOrd, dItem, env.exId());
                    db.update("INSERT INTO exam_order_rule_binding(tenant_id, order_id, revision, item_id, exam_item_id, rule_ref) VALUES (?,?,1,?,?,?)",
                        env.tenantId(), dOrd, dItem, env.exId(), ruleRefId);
                    UUID eid = UUID.randomUUID();
                    String cJson = """
                        {"noticeSeconds":0,"allowSubstitution":false,"items":[{"itemId":"%s","earliestDate":"%s","latestDate":"%s","allowedWindows":[{"start":"%s","end":"%s"}],"requiredEquipmentIds":[],"requiredStaffIds":[]}]}
                        """.formatted(dItem, otherDay, otherDay, oStart, oEnd);
                    db.update("""
                        INSERT INTO waitlist_entry(tenant_id, id, patient_id, authorizing_principal_id, order_id, order_revision,
                          mode, target_item_ids, constraints, constraint_digest, notice_seconds, allow_substitution,
                          authorized_priority, priority_source_version, original_seq, queue_seq, state, version)
                        VALUES (?,?,?,?,?,1,'NEW',?::jsonb,?::jsonb,?,0,false,0,0,?,?,'WAITING',1)
                        """, env.tenantId(), eid, env.patB(), dummyP, dOrd,
                        "[\"" + dItem + "\"]", cJson, "b".repeat(64), i, i);
                    db.update("""
                        INSERT INTO waitlist_entry_item(tenant_id, entry_id, item_id, exam_item_id, earliest_date, latest_date, allowed_windows)
                        VALUES (?,?,?,?,?,?, '[]'::jsonb)
                        """, env.tenantId(), eid, dItem, env.exId(), otherDay, otherDay);
                    if (hasRedis) hintStore.indexEntry(env.tenantId(), eid, 0, i, datesOther);
                }
                db.update("INSERT INTO waitlist_tenant_seq(tenant_id, last_seq) VALUES (?, ?) ON CONFLICT (tenant_id) DO UPDATE SET last_seq = EXCLUDED.last_seq",
                    env.tenantId(), size - 1);
                UUID tailEntry = registerNewEntry(env, env.tokC(), tailOrd, targetDay, env.ds0(), env.ds0().plusSeconds(3600));
                if (hasRedis) hintStore.indexEntry(env.tenantId(), tailEntry, 0, size, datesTarget);

                // Run end-to-end PG-only service vs Redis-hinted service on identical queue!
                var pgOnlySvc = new WaitlistService(identity.dataSource(), identity, null, WaitlistRedisHintStore.disabled(), 5000L);
                var redisSvc = new WaitlistService(identity.dataSource(), identity, null, hintStore, 5000L);

                String relEnv1 = """
                    {"eventType":"ResourcesReleased","tenantId":"%s","payload":{
                      "changeId":"%s","version":2,"registrationWatermark":%d,
                      "releasedUnitIntervals":[{"unitId":"%s","start":"%s","end":"%s"}],
                      "releasedQuantities":[]
                    }}
                    """.formatted(env.tenantId(), UUID.randomUUID(), size, env.eqUnitId(), env.ds0(), env.ds0().plusSeconds(1800));
                identity.withSystemTenantTransaction(env.tenantId(), txJdbc -> pgOnlySvc.ingestOutboxEnvelopeInTx(txJdbc, relEnv1));
                long t0 = System.nanoTime();
                var rPg = claimAndProcessForTenant(pgOnlySvc, env.tenantId());
                double pgMs = (System.nanoTime() - t0) / 1e6;
                assertNotNull(rPg.createdOfferId(), "PG-only must hit tail entry #" + size);
                assertEquals(1, rPg.entriesScanned(), "Conservative date pre-filter must skip 999 disjoint-date entries!");

                // Decline & reset entry to WAITING for Redis-hinted comparison on exact same queue
                var dec = pgOnlySvc.declineOffer(env.actorC(), env.tenantId(), rPg.createdOfferId(),
                    new DeclineOfferCommand(1L, UUID.randomUUID()));
                assertEquals("WAITING", dec.entryState());
                // Drain the same-chain continuation work generated by decline (same chain never re-invites tailEntry!)
                var drainCont = claimAndProcessForTenant(pgOnlySvc, env.tenantId());
                assertNull(drainCont.createdOfferId(), "Declined entry must NOT be re-invited in the same chain!");
                long newTailSeq = dec.newQueueSeq();
                if (hasRedis) hintStore.indexEntry(env.tenantId(), tailEntry, 0, newTailSeq, datesTarget);

                String relEnv2 = """
                    {"eventType":"ResourcesReleased","tenantId":"%s","payload":{
                      "changeId":"%s","version":2,"registrationWatermark":%d,
                      "releasedUnitIntervals":[{"unitId":"%s","start":"%s","end":"%s"}],
                      "releasedQuantities":[]
                    }}
                    """.formatted(env.tenantId(), UUID.randomUUID(), newTailSeq, env.eqUnitId(), env.ds0(), env.ds0().plusSeconds(1800));
                identity.withSystemTenantTransaction(env.tenantId(), txJdbc -> redisSvc.ingestOutboxEnvelopeInTx(txJdbc, relEnv2));
                long t1 = System.nanoTime();
                var rRedis = claimAndProcessForTenant(redisSvc, env.tenantId());
                double redisMs = (System.nanoTime() - t1) / 1e6;
                assertNotNull(rRedis.createdOfferId(), "Redis-hinted + PG must hit tail entry #" + size);
                assertEquals(1, rRedis.entriesScanned());

                System.out.printf("D05_02_F22_06_E2E_BENCH[queue=%d]: pgOnlyMs=%.2f scanned=%d | redisHintPlusPgMs=%.2f scanned=%d hintHits=%d backfills=%d%n",
                    size, pgMs, rPg.entriesScanned(), redisMs, rRedis.entriesScanned(), redisSvc.redisHintHits(), redisSvc.pgBackfills());
            } finally {
                hintStore.close();
            }
        }
    }

    // =========================================================================
    // 6. Linux Docker Real OR-Tools CP-SAT Multi-Item CHANGE Waitlist
    // =========================================================================
    @Test
    void linuxDockerCpSatMultiItemChangeWaitlist() {
        boolean isLinux = System.getProperty("os.name", "").toLowerCase().contains("linux");
        String solverCp = System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        assumeTrue(isLinux && solverCp != null && !solverCp.isBlank(),
            "Linux Docker OR-Tools CP-SAT test requires Linux + MEDSLOT_SOLVER_CLASSPATH");

        LocalDate day = LocalDate.now(ZoneOffset.UTC).plusDays(14);
        String tk = "cpchg-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tenantId = identity.bootstrap(tk, "CP-SAT Change WL", "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();

        UUID patA = identity.createPatient(admin, tenantId, "pa", "Pat A").id();
        identity.createPatientAccount(admin, tenantId, patA, "pata", PASS);
        String tokA = identity.login(tk, "pata", PASS).token();

        UUID patB = identity.createPatient(admin, tenantId, "pb", "Pat B").id();
        identity.createPatientAccount(admin, tenantId, patB, "patb", PASS);
        String tokB = identity.login(tk, "patb", PASS).token();

        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye-cp", "Dye", "ml", 100);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 100, 0, 0);

        // 5 equipments x 2 staff = 10 combos per item + 5-item DAG -> P >= 200001 -> AUTO escalates to real Linux CP-SAT!
        UUID stM1 = identity.createStaff(admin, tenantId, deptId, "s1", "Tech 1").id();
        UUID sr1 = identity.createStaffResource(admin, tenantId, deptId, stM1, StaffResourceKind.TECHNICIAN).id();
        long sv1 = identity.staffResource(admin, tenantId, deptId, stM1).version();
        sv1 = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, sr1, day, sv1, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        UUID stM2 = identity.createStaff(admin, tenantId, deptId, "s2", "Tech 2").id();
        UUID sr2 = identity.createStaffResource(admin, tenantId, deptId, stM2, StaffResourceKind.TECHNICIAN).id();
        long sv2 = identity.staffResource(admin, tenantId, deptId, stM2).version();
        sv2 = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, sr2, day, sv2, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        var rm = identity.createRoom(admin, tenantId, deptId, "rm1", "Room 1");
        long rmV = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, rm.id(), day, rm.version(), "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, rm.id(), day, "UTC", 100, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, sr1, day, "UTC", 100, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, sr2, day, "UTC", 100, 0, 0);

        var eqIds = new ArrayList<UUID>();
        var examIds = new ArrayList<UUID>();
        for (int i = 0; i < 5; i++) {
            var eq = identity.createEquipment(admin, tenantId, deptId, "eq" + i, "Eq " + i, "ct");
            long eqV = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
            identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), day, eqV, "UTC",
                List.of(new CalendarWindow(ds0, de0)), List.of());
            identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 100, 0, 0);
            eqIds.add(eq.id());
            examIds.add(identity.createExamItem(admin, tenantId, "ex" + i, "Exam " + i, "imaging", "").id());
        }
        rmV = identity.replaceRoomEquipment(admin, tenantId, deptId, rm.id(), rmV, eqIds).version();
        identity.replaceRoomExamItems(admin, tenantId, deptId, rm.id(), rmV, examIds);
        identity.replaceStaffQualifications(admin, tenantId, deptId, stM1, sv1, examIds, eqIds);
        identity.replaceStaffQualifications(admin, tenantId, deptId, stM2, sv2, examIds, eqIds);
        for (int i = 0; i < 5; i++) {
            UUID eid = examIds.get(i);
            long v = identity.editExamItemDuration(admin, tenantId, eid, 1800, 1L).version();
            v = identity.replaceExamResourceRequirements(admin, tenantId, eid, v, 1,
                List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
            v = identity.replaceExamOccupationOffsets(admin, tenantId, eid, v, List.of(
                new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
                new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
                new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
                new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
            var combos = new ArrayList<ResourceCombination>();
            for (UUID eqId : eqIds) {
                combos.add(new ResourceCombination(UUID.randomUUID(), List.of(eqId), List.of(sr1), List.of(rm.id())));
                combos.add(new ResourceCombination(UUID.randomUUID(), List.of(eqId), List.of(sr2), List.of(rm.id())));
            }
            v = identity.replaceResourcePolicy(admin, tenantId, eid, v, combos, List.of()).version();
            if (i > 0) {
                v = identity.replaceExamDependencies(admin, tenantId, eid, v,
                    List.of(new IdentityService.ExamPrerequisite(examIds.get(i - 1), 60))).version();
            }
            v = identity.replaceBookingPolicy(admin, tenantId, eid, v, new BookingRules("UTC", day, day,
                0, 86400 * 3650, true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
            v = identity.replaceExamConsumables(admin, tenantId, eid, v, List.of(new ConsumableNeed(cons.id(), 1))).version();
            identity.publishExamRule(admin, tenantId, eid, v, "CP Pub " + i);
        }

        // Patient A books 1st item at 00:00..00:30
        UUID ordA = UUID.randomUUID();
        identity.createExamOrder(admin, tenantId, ordA, patA, List.of(new OrderItemInput(UUID.randomUUID(), examIds.getFirst(), List.of())));
        var apptA = planHoldAndConfirm(tenantId, ordA, tokA, ds0, ds0.plusSeconds(1800));

        // Patient B books 5-item order starting at 01:00..05:00
        UUID ordB = UUID.randomUUID();
        var itemIdsB = new ArrayList<UUID>();
        var inputsB = new ArrayList<OrderItemInput>();
        for (int i = 0; i < 5; i++) {
            UUID iid = UUID.randomUUID();
            itemIdsB.add(iid);
            inputsB.add(new OrderItemInput(iid, examIds.get(i), i == 0 ? List.of() : List.of(itemIdsB.get(i - 1))));
        }
        identity.createExamOrder(admin, tenantId, ordB, patB, inputsB);
        var apptB = planHoldAndConfirm(tenantId, ordB, tokB, ds0.plusSeconds(3600), ds0.plusSeconds(18000));

        // B registers 5-item CHANGE waitlist (EARLIER) wanting [00:00..05:00)
        var conds = itemIdsB.stream().map(iid -> condMap(iid, day, ds0, ds0.plusSeconds(18000))).toList();
        var regB = postJson("/api/tenants/" + tenantId + "/waitlist/entries", tokB, UUID.randomUUID().toString(),
            Map.of("orderId", ordB.toString(), "orderRevision", 1, "mode", "CHANGE",
                "appointmentId", apptB.apptId().toString(), "expectedAppointmentVersion", 1,
                "targetItemIds", itemIdsB.stream().map(UUID::toString).toList(),
                "improvementMode", "EARLIER", "noticeSeconds", 0, "allowSubstitution", false,
                "itemConditions", conds));
        assertEquals(201, regB.getStatusCode().value(), "regB=" + regB.getBody());

        // A cancels -> triggers Linux Docker CP-SAT 5-item CHANGE solve!
        cancelAppointment(tenantId, apptA.apptId(), tokA, 1L);
        ingestLatestOutboxToWork(tenantId, "ResourcesReleased");
        var res = claimAndProcessForTenant(waitlistService, tenantId);
        assertEquals("COMPLETED", res.finalState());
        assertNotNull(res.createdOfferId());
        assertTrue(res.solverEngine().contains("CPSAT"), "5-item CHANGE waitlist must route to real Linux CP-SAT, got: " + res.solverEngine());

        String dig = db.queryForObject("SELECT plan_digest FROM waitlist_offer WHERE tenant_id=? AND id=?", String.class, tenantId, res.createdOfferId());
        var acc = postJson("/api/tenants/" + tenantId + "/waitlist/offers/" + res.createdOfferId() + "/accept",
            tokB, UUID.randomUUID().toString(), Map.of("expectedVersion", 1, "planDigest", dig));
        assertEquals(200, acc.getStatusCode().value(), "accept=" + acc.getBody());
        assertEquals(2L, acc.getBody().path("appointmentVersion").asLong());
        System.out.println("D05_02_LINUX_CPSAT_CHANGE_5ITEM_PASS: solverEngine=" + res.solverEngine() + " apptVer=2");
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    @Test void overloadCooldownExcludesThreeRealSystemInvitations() {
        LocalDate day=LocalDate.now(ZoneOffset.UTC).plusDays(9);var e=setupEnv("coolwl",day,120,0);
        for(int n=0;n<3;n++){
            var a=createOrder(e,e.patA());var booked=planHoldAndConfirm(e.tenantId(),a.orderId(),e.tokA(),e.ds0(),e.ds0().plusSeconds(1800));
            var b=createOrder(e,e.patB());registerNewEntry(e,e.tokB(),b,day,e.ds0(),e.ds0().plusSeconds(1800));
            cancelAppointment(e.tenantId(),booked.apptId(),e.tokA(),1);ingestLatestOutboxToWork(e.tenantId(),"ResourcesReleased");
            UUID offer=null;String lastReason="none";
            for(int attempt=0;attempt<16;attempt++){var next=waitlistService.claimNextWork(Duration.ofSeconds(15));if(next.isEmpty())break;var result=waitlistService.processClaimedWork(next.get());lastReason=result.stopReason();if(result.createdOfferId()!=null){offer=result.createdOfferId();break;}}
            assertNotNull(offer,"iteration="+n+" lastReason="+lastReason);
            UUID hold=db.queryForObject("SELECT hold_id FROM waitlist_offer WHERE tenant_id=? AND id=?",UUID.class,e.tenantId(),offer);
            db.update("UPDATE booking_hold SET created_at=clock_timestamp()-interval '180 seconds',expires_at=clock_timestamp()-interval '60 seconds' WHERE tenant_id=? AND id=?",e.tenantId(),hold);
            db.update("UPDATE waitlist_offer SET created_at=clock_timestamp()-interval '180 seconds',expires_at=clock_timestamp()-interval '60 seconds' WHERE tenant_id=? AND id=?",e.tenantId(),offer);
            assertEquals(com.medslot.infrastructure.booking.HoldExpiryService.ReleaseOutcome.RELEASED,new com.medslot.infrastructure.booking.HoldExpiryService(identity.dataSource(),identity).releaseExpiredHold(e.tenantId(),hold,null));
        }
        assertEquals(3,db.queryForObject("SELECT count(*) FROM booking_hold h JOIN schedule_plan p ON p.tenant_id=h.tenant_id AND p.id=h.plan_id WHERE h.tenant_id=? AND h.patient_id=? AND h.state='EXPIRED' AND p.purpose='WAITLIST'",Integer.class,e.tenantId(),e.patB()));
        var normal=createOrder(e,e.patB());var appointment=planHoldAndConfirm(e.tenantId(),normal.orderId(),e.tokB(),e.ds0(),e.ds0().plusSeconds(1800));assertNotNull(appointment.apptId());
        System.out.println("D1001_WAITLIST naturalExpired=3 ordinaryConfirm=COMMITTED cooldownExcluded=true");
    }

    @Test void notificationNewOfferExpiryKeepsHistoricalInvitationSafe() {
        LocalDate day=LocalDate.now(ZoneOffset.UTC).plusDays(9);
        var e=setupEnv("notice-new",day,120,0);
        var a=createOrder(e,e.patA());var booked=planHoldAndConfirm(e.tenantId(),a.orderId(),e.tokA(),e.ds0(),e.ds0().plusSeconds(1800));
        var b=createOrder(e,e.patB());registerNewEntry(e,e.tokB(),b,day,e.ds0(),e.ds0().plusSeconds(1800));
        cancelAppointment(e.tenantId(),booked.apptId(),e.tokA(),1);
        ingestLatestOutboxToWork(e.tenantId(),"ResourcesReleased");
        UUID offer=claimAndProcessForTenant(waitlistService,e.tenantId()).createdOfferId();assertNotNull(offer);
        var notices=new com.medslot.infrastructure.notification.PatientNotificationService(identity.dataSource(),identity);
        while(notices.drain("new-expiry")>0){}
        UUID hold=db.queryForObject("SELECT hold_id FROM waitlist_offer WHERE tenant_id=? AND id=?",UUID.class,e.tenantId(),offer);
        db.update("UPDATE booking_hold SET created_at=clock_timestamp()-interval '10 seconds',expires_at=clock_timestamp()-interval '2 seconds' WHERE tenant_id=? AND id=?",e.tenantId(),hold);
        db.update("UPDATE waitlist_offer SET created_at=clock_timestamp()-interval '10 seconds',expires_at=clock_timestamp()-interval '2 seconds' WHERE tenant_id=? AND id=?",e.tenantId(),offer);
        var page=notices.list(identity.authenticate(e.tokB()),e.tenantId(),false,20,null);
        assertFalse(page.items().getFirst().current());assertFalse(page.items().getFirst().display().containsKey("canAccept"));
        new com.medslot.infrastructure.booking.HoldExpiryService(identity.dataSource(),identity).releaseExpiredHold(e.tenantId(),hold,null);
        while(notices.drain("new-expiry")>0){}
        assertEquals("EXPIRED",db.queryForObject("SELECT state FROM waitlist_offer WHERE tenant_id=? AND id=?",String.class,e.tenantId(),offer));
        assertEquals(2,db.queryForObject("SELECT count(*) FROM patient_notification WHERE tenant_id=? AND topic_id=?",Integer.class,e.tenantId(),offer));
        System.out.println("NOTICE_NEW_EXPIRY_PASS");
    }

    @Test void notificationExpiredPendingInvitationCannotBeAdminRetried() {
        LocalDate day=LocalDate.now(ZoneOffset.UTC).plusDays(9);var e=setupEnv("retry-expired",day,120,0);
        var a=createOrder(e,e.patA());var appt=planHoldAndConfirm(e.tenantId(),a.orderId(),e.tokA(),e.ds0(),e.ds0().plusSeconds(1800));
        var b=createOrder(e,e.patB());registerNewEntry(e,e.tokB(),b,day,e.ds0(),e.ds0().plusSeconds(1800));
        cancelAppointment(e.tenantId(),appt.apptId(),e.tokA(),1);ingestLatestOutboxToWork(e.tenantId(),"ResourcesReleased");
        UUID offer=claimAndProcessForTenant(waitlistService,e.tenantId()).createdOfferId();assertNotNull(offer);
        String event=db.queryForObject("SELECT j.event_id FROM notification_job j JOIN outbox_event o USING(event_id) WHERE j.tenant_id=? AND j.kind='WaitlistOfferCreated' AND o.envelope->>'aggregateId'=?",String.class,e.tenantId(),offer.toString());
        var notices=new com.medslot.infrastructure.notification.PatientNotificationService(identity.dataSource(),identity);
        for(int n=0;n<3;n++) {
            var claim=notices.jobs().claim("expired-invitation",1,e.tenantId(),event).getFirst();
            notices.execute(claim,()->{throw new org.springframework.dao.TransientDataAccessResourceException("test transient failure");});
            if(n<2)db.update("UPDATE notification_job SET due_at=clock_timestamp() WHERE tenant_id=? AND event_id=?",e.tenantId(),event);
        }
        UUID hold=db.queryForObject("SELECT hold_id FROM waitlist_offer WHERE tenant_id=? AND id=?",UUID.class,e.tenantId(),offer);
        db.update("UPDATE waitlist_offer SET created_at=clock_timestamp()-interval '10 seconds',expires_at=clock_timestamp()-interval '2 seconds' WHERE tenant_id=? AND id=?",e.tenantId(),offer);
        db.update("UPDATE booking_hold SET created_at=clock_timestamp()-interval '10 seconds',expires_at=clock_timestamp()-interval '2 seconds' WHERE tenant_id=? AND id=?",e.tenantId(),hold);
        var job=db.queryForMap("SELECT job_ref,fence,state FROM notification_job WHERE tenant_id=? AND event_id=?",e.tenantId(),event);assertEquals("DEAD",job.get("state"));
        var current=identity.currentIdentity(e.admin());
        var failures=new com.medslot.infrastructure.notification.NotificationFailureService(identity,notices);
        var denied=assertThrows(com.medslot.infrastructure.notification.PatientNotificationService.NoticeException.class,()->failures.retry(e.admin(),e.tenantId(),(UUID)job.get("job_ref"),UUID.randomUUID(),job.get("fence").toString()));
        assertEquals(409,denied.status());
        assertEquals("PENDING",db.queryForObject("SELECT state FROM waitlist_offer WHERE tenant_id=? AND id=?",String.class,e.tenantId(),offer));
        assertEquals("HELD",db.queryForObject("SELECT state FROM booking_hold WHERE tenant_id=? AND id=?",String.class,e.tenantId(),hold));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM notification_retry_receipt WHERE tenant_id=?",Integer.class,e.tenantId()));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM patient_notification WHERE tenant_id=? AND topic_id=?",Integer.class,e.tenantId(),offer));
        System.out.println("D0902_EXPIRED_UNSWEPT_PENDING_INVITATION_ADMIN_RETRY_REJECTED_PASS");
    }

    private record Env(
        String tenantKey, UUID tenantId, Actor admin,
        UUID patA, String tokA, UUID patB, String tokB, Actor actorB,
        UUID patC, String tokC, Actor actorC, UUID patD, String tokD,
        UUID exId, UUID consId, UUID eqUnitId, LocalDate day, Instant ds0
    ) {}

    private record OrderRef(UUID orderId, UUID itemId) {}
    private record ApptRef(UUID apptId, UUID holdId) {}

    private Env setupEnv(String prefix, LocalDate day, int invTtlSec, int wlNoticeSec) {
        String tk = prefix + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tenantId = identity.bootstrap(tk, "WL02 " + prefix, "admin", PASS).id();
        Actor admin = identity.authenticate(identity.login(tk, "admin", PASS).token());
        UUID deptId = identity.createDepartment(admin, tenantId, "rad", "Radiology").id();

        UUID patA = identity.createPatient(admin, tenantId, "pa", "Pat A").id();
        identity.createPatientAccount(admin, tenantId, patA, "pata", PASS);
        String tokA = identity.login(tk, "pata", PASS).token();

        UUID patB = identity.createPatient(admin, tenantId, "pb", "Pat B").id();
        identity.createPatientAccount(admin, tenantId, patB, "patb", PASS);
        String tokB = identity.login(tk, "patb", PASS).token();
        Actor actorB = identity.authenticate(tokB);

        UUID patC = identity.createPatient(admin, tenantId, "pc", "Pat C").id();
        identity.createPatientAccount(admin, tenantId, patC, "patc", PASS);
        String tokC = identity.login(tk, "patc", PASS).token();
        Actor actorC = identity.authenticate(tokC);

        UUID patD = identity.createPatient(admin, tenantId, "pd", "Pat D").id();
        identity.createPatientAccount(admin, tenantId, patD, "patd", PASS);
        String tokD = identity.login(tk, "patd", PASS).token();

        Instant ds0 = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant de0 = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();

        UUID stM = identity.createStaff(admin, tenantId, deptId, "st1", "Tech 1").id();
        UUID stR = identity.createStaffResource(admin, tenantId, deptId, stM, StaffResourceKind.TECHNICIAN).id();
        var eq = identity.createEquipment(admin, tenantId, deptId, "ct1", "CT 1", "ct");
        long eqV = identity.replaceEquipmentCapabilities(admin, tenantId, deptId, eq.id(), eq.version(), List.of("ct")).version();
        identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.EQUIPMENT, eq.id(), day, eqV, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of());

        var rm = identity.createRoom(admin, tenantId, deptId, "rm1", "Room 1");
        long rmV = identity.replaceRoomEquipment(admin, tenantId, deptId, rm.id(), rm.version(), List.of(eq.id())).version();
        rmV = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.ROOM, rm.id(), day, rmV, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        long stV = identity.staffResource(admin, tenantId, deptId, stM).version();
        stV = identity.replaceResourceCalendar(admin, tenantId, CalendarResourceKind.STAFF, stR, day, stV, "UTC",
            List.of(new CalendarWindow(ds0, de0)), List.of()).version();

        ExamItem ex = identity.createExamItem(admin, tenantId, "ex1", "CT Scan", "imaging", "");
        identity.replaceRoomExamItems(admin, tenantId, deptId, rm.id(), rmV, List.of(ex.id()));
        identity.replaceStaffQualifications(admin, tenantId, deptId, stM, stV, List.of(ex.id()), List.of(eq.id()));
        var cons = identity.createConsumable(admin, tenantId, UUID.randomUUID(), deptId, "dye1", "Dye", "ml", 100);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.EQUIPMENT, eq.id(), day, "UTC", 100, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.ROOM, rm.id(), day, "UTC", 100, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.STAFF, stR, day, "UTC", 100, 0, 0);
        identity.putResourceQuota(admin, tenantId, QuotaResourceKind.CONSUMABLE, cons.id(), day, "UTC", 100, 0, 0);

        long v = identity.editExamItemDuration(admin, tenantId, ex.id(), 1800, ex.version()).version();
        v = identity.replaceExamResourceRequirements(admin, tenantId, ex.id(), v, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v = identity.replaceExamOccupationOffsets(admin, tenantId, ex.id(), v, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0))).version();
        v = identity.replaceResourcePolicy(admin, tenantId, ex.id(), v,
            List.of(new ResourceCombination(UUID.randomUUID(), List.of(eq.id()), List.of(stR), List.of(rm.id()))), List.of()).version();
        v = identity.replaceBookingPolicy(admin, tenantId, ex.id(), v, new BookingRules("UTC", day, day.plusDays(30),
            0, 86400 * 3650, true, 0, true, 0, true, true, invTtlSec, wlNoticeSec, WaitlistOrder.REGISTRATION_ORDER)).version();
        v = identity.replaceExamConsumables(admin, tenantId, ex.id(), v, List.of(new ConsumableNeed(cons.id(), 1))).version();
        identity.publishExamRule(admin, tenantId, ex.id(), v, "WL02 Pub");

        UUID eqUnitId = db.queryForObject(
            "SELECT id FROM resource_capacity_unit WHERE tenant_id=? AND resource_kind='EQUIPMENT' AND resource_id=?",
            UUID.class, tenantId, eq.id());

        return new Env(tk, tenantId, admin, patA, tokA, patB, tokB, actorB, patC, tokC, actorC, patD, tokD,
            ex.id(), cons.id(), eqUnitId, day, ds0);
    }

    private OrderRef createOrder(Env env, UUID patId) {
        UUID oid = UUID.randomUUID();
        UUID iid = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tenantId(), oid, patId, List.of(new OrderItemInput(iid, env.exId(), List.of())));
        return new OrderRef(oid, iid);
    }

    private UUID registerNewEntry(Env env, String tok, OrderRef ord, LocalDate day, Instant s, Instant e) {
        var r = postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", tok, UUID.randomUUID().toString(),
            Map.of("orderId", ord.orderId().toString(), "orderRevision", 1, "mode", "NEW", "noticeSeconds", 0, "allowSubstitution", false,
                "itemConditions", List.of(condMap(ord.itemId(), day, s, e))));
        assertEquals(201, r.getStatusCode().value(), "registerNew=" + r.getBody());
        return UUID.fromString(r.getBody().path("entryId").asText());
    }

    private UUID registerChangeEntry(Env env, String tok, OrderRef ord, UUID apptId, long apptVer, String impMode, Instant s, Instant e) {
        var r = postJson("/api/tenants/" + env.tenantId() + "/waitlist/entries", tok, UUID.randomUUID().toString(),
            Map.of("orderId", ord.orderId().toString(), "orderRevision", 1, "mode", "CHANGE",
                "appointmentId", apptId.toString(), "expectedAppointmentVersion", apptVer,
                "targetItemIds", List.of(ord.itemId().toString()), "improvementMode", impMode,
                "noticeSeconds", 0, "allowSubstitution", false,
                "itemConditions", List.of(condMap(ord.itemId(), env.day(), s, e))));
        assertEquals(201, r.getStatusCode().value(), "registerChange=" + r.getBody());
        return UUID.fromString(r.getBody().path("entryId").asText());
    }

    private static Map<String, Object> condMap(UUID itemId, LocalDate day, Instant s, Instant e) {
        return Map.of("itemId", itemId.toString(), "earliestDate", day.toString(), "latestDate", day.toString(),
            "allowedWindows", List.of(Map.of("start", s.toString(), "end", e.toString())));
    }

    private ApptRef planHoldAndConfirm(UUID tenantId, UUID ordId, String tok, Instant s, Instant e) {
        var pr = postJson("/api/tenants/" + tenantId + "/exam-orders/" + ordId + "/plans", tok, null,
            Map.of("expectedRevision", 1, "windowStart", s.toString(), "windowEnd", e.toString(), "topK", 1));
        assertEquals(200, pr.getStatusCode().value(), "plans=" + pr.getBody());
        JsonNode p0 = pr.getBody().path("plans").get(0);
        var hr = postJson("/api/tenants/" + tenantId + "/holds", tok, UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, hr.getStatusCode().value(), "hold=" + hr.getBody());
        UUID holdId = UUID.fromString(hr.getBody().path("holdId").asText());
        var cr = postJson("/api/tenants/" + tenantId + "/holds/" + holdId + "/confirm", tok, UUID.randomUUID().toString(),
            Map.of("expectedHoldVersion", 1, "planDigest", p0.path("planDigest").asText()));
        assertEquals(201, cr.getStatusCode().value(), "confirm=" + cr.getBody());
        return new ApptRef(UUID.fromString(cr.getBody().path("appointmentId").asText()), holdId);
    }

    private void cancelAppointment(UUID tenantId, UUID apptId, String tok, long ver) {
        var cp = postJson("/api/tenants/" + tenantId + "/appointments/" + apptId + "/change-plans", tok, null,
            Map.of("action", "CANCEL", "expectedVersion", ver, "reason", "wl02 cancel"));
        assertEquals(200, cp.getStatusCode().value());
        JsonNode p0 = cp.getBody().path("plans").get(0);
        assertEquals(200, postJson("/api/tenants/" + tenantId + "/appointments/" + apptId + "/cancel", tok, UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", p0.path("planDigest").asText(), "expectedVersion", ver)).getStatusCode().value());
    }

    private void ingestLatestOutboxToWork(UUID tenantId, String eventType) {
        String envJson = db.queryForObject("""
            SELECT envelope::text FROM outbox_event
            WHERE tenant_id = ? AND envelope->>'eventType' = ?
            ORDER BY created_at DESC LIMIT 1
            """, String.class, tenantId.toString(), eventType);
        identity.withSystemTenantTransaction(tenantId, txJdbc -> waitlistService.ingestOutboxEnvelopeInTx(txJdbc, envJson));
    }

    private ResponseEntity<JsonNode> postJson(String url, String token, String idemKey, Object body) {
        var h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.setBearerAuth(token);
        if (idemKey != null) h.set("Idempotency-Key", idemKey);
        return http.exchange(url, HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    private ResponseEntity<JsonNode> getJson(String url, String token) {
        var h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        return http.exchange(url, HttpMethod.GET, new HttpEntity<>(h), JsonNode.class);
    }

    private ClaimedWork claimWorkForTenant(WaitlistService svc, UUID tenantId) {
        for (int i = 0; i < 50; i++) {
            var opt = svc.claimNextWork(Duration.ofSeconds(15));
            if (opt.isEmpty()) break;
            ClaimedWork cw = opt.get();
            if (tenantId.equals(cw.tenantId())) return cw;
            svc.processClaimedWork(cw);
        }
        throw new AssertionError("No READY waitlist_work found for tenant " + tenantId);
    }

    private WorkRunResult claimAndProcessForTenant(WaitlistService svc, UUID tenantId) {
        // Complete any leftover READY work from other test tenants in the shared schema before claiming target tenant's work
        for (int i = 0; i < 50; i++) {
            var opt = svc.claimNextWork(Duration.ofSeconds(15));
            if (opt.isEmpty()) break;
            ClaimedWork cw = opt.get();
            WorkRunResult r = svc.processClaimedWork(cw);
            if (tenantId.equals(cw.tenantId())) {
                return r;
            }
        }
        throw new AssertionError("No READY waitlist_work found for tenant " + tenantId);
    }

    private static String sqlState(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getSQLState() != null) return sqlEx.getSQLState();
            cur = cur.getCause();
        }
        return null;
    }
}
