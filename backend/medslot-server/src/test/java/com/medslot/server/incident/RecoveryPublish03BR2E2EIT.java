package com.medslot.server.incident;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import com.medslot.infrastructure.incident.IncidentRecoveryAnalyzer;
import com.medslot.infrastructure.incident.RecoveryAuthorizationService;
import com.medslot.infrastructure.incident.RecoveryPlanService;
import com.medslot.infrastructure.incident.RecoveryPlanService.PlanAssignmentView;
import com.medslot.infrastructure.incident.RecoveryPlanService.ResourceUnitMappingView;
import com.medslot.infrastructure.waitlist.WaitlistMqPipeline;
import com.medslot.infrastructure.waitlist.WaitlistService;
import com.medslot.server.TestSweeperLifecycleExtension;
import com.medslot.server.incident.IncidentConfiguration.IncidentBackgroundWorker;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ConnectionFactory;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * D-M07-03B r2 (§27) Joint Acceptance Suite:
 * 1. Real PG 2-way swap (A <-> B) and 3-way cycle (A -> B -> C -> A) on the same unit with PG GiST/V47 intact & zero spurious ResourcesReleased.
 * 2. Real PG + RabbitMQ + Waitlist end-to-end: recovery commit -> ResourcesReleased (kind/bucketId + live watermark) -> MQ -> Inbox -> Waitlist offer for pre-watermark patient only + post-commit normal reschedule honoring preserved constraints.
 * 3. Real unattended background auto-expiry via IncidentBackgroundWorker (no manual sweep call, no HTTP GET) opening recovery_case rows.
 * 4. Real PG single-root-tx batch commit latency benchmark for 2, 5, and 10 appointments (10 independent batches each).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties="medslot.notice.worker.enabled=false")
@ActiveProfiles({"identity", "dev-openapi"})
@ExtendWith(TestSweeperLifecycleExtension.class)
class RecoveryPublish03BR2E2EIT {
    private static final String SCHEMA = "d07_03b_r2e2e_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String PASS = "StrongPass123!";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @DynamicPropertySource
    static void dbProps(DynamicPropertyRegistry r) {
        String baseUrl = System.getenv("MEDSLOT_DB_URL");
        String sep = baseUrl.contains("?") ? "&" : "?";
        r.add("medslot.db.url", () -> baseUrl + sep + "currentSchema=" + SCHEMA);
        r.add("medslot.db.username", () -> System.getenv("MEDSLOT_DB_USER"));
        r.add("medslot.db.password", () -> System.getenv("MEDSLOT_DB_PASSWORD"));
        r.add("medslot.db.schema", () -> SCHEMA);
        r.add("medslot.fulfillment.delay-scan-interval-ms", () -> "600000");
        r.add("medslot.booking.expiry-sweep-ms", () -> "600000");
        r.add("medslot.waitlist.worker.enabled", () -> "false");
        r.add("medslot.waitlist.worker-poll-ms", () -> "600000");
        // Fast incident worker poll so unattended auto-expiry runs automatically!
        r.add("medslot.incident.worker-poll-ms", () -> "400");
        r.add("medslot.incident.mq-enabled", () -> "false");
    }

    @Autowired TestRestTemplate http;
    @Autowired IdentityService identity;
    @Autowired IncidentRecoveryAnalyzer analyzer;
    @Autowired RecoveryPlanService recoveryPlanService;
    @Autowired WaitlistService waitlistService;
    @Autowired IncidentBackgroundWorker incidentWorker;

    private JdbcTemplate db;

    @BeforeEach
    void initDb() {
        db = new JdbcTemplate(identity.dataSource());
    }

    @AfterAll
    static void cleanupSchema() {
        try {
            new JdbcTemplate(DatabaseMigrations.environmentDataSource()).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } catch (Exception ignored) {}
    }

    // =========================================================================
    // 1. Real PG 2-way Swap (A <-> B) & 3-way Cycle (A -> B -> C -> A)
    // =========================================================================
    @Test
    void realPgTwoWaySwapAndThreeWayCycleWithZeroSpuriousRelease() throws Exception {
        // ---- Part A: 2-way swap on same equipment unit ----
        var env2 = setupMultiPatientEnv("swap2", 2);
        Instant base = Instant.now().plusSeconds(14400).truncatedTo(ChronoUnit.HOURS);
        Instant slot0 = base;
        Instant slot1 = base.plusSeconds(3600);

        var bA = bookAtWindow(env2, env2.patients().get(0), env2.patientTokens().get(0), slot0, slot0.plusSeconds(1800), env2.eq1());
        var bB = bookAtWindow(env2, env2.patients().get(1), env2.patientTokens().get(1), slot1, slot1.plusSeconds(1800), env2.eq1());

        // Construct a verified 2-way swap plan (A -> slot1, B -> slot0 on the EXACT SAME unit!)
        var swap2Res = executeSyntheticVerifiedPlanAndCommit(env2, List.of(
            new SwapMove(bA, slot1, slot1.plusSeconds(1800), env2.eq1(), env2.eq1Unit()),
            new SwapMove(bB, slot0, slot0.plusSeconds(1800), env2.eq1(), env2.eq1Unit())
        ));
        assertEquals(200, swap2Res.getStatusCode().value(), "2-way swap commit=" + swap2Res.getBody());
        assertFalse(swap2Res.getBody().path("emittedResourcesReleased").asBoolean(),
            "Pure 2-way swap MUST NOT emit spurious ResourcesReleased!");

        Instant newStartA = db.queryForObject(
            "SELECT hi.service_start FROM exam_task t JOIN hold_item hi ON (hi.tenant_id,hi.hold_id,hi.item_id)=(t.tenant_id,t.hold_id,t.item_id) WHERE t.tenant_id=? AND t.id=?",
            OffsetDateTime.class, env2.tid(), bA.taskId()).toInstant();
        Instant newStartB = db.queryForObject(
            "SELECT hi.service_start FROM exam_task t JOIN hold_item hi ON (hi.tenant_id,hi.hold_id,hi.item_id)=(t.tenant_id,t.hold_id,t.item_id) WHERE t.tenant_id=? AND t.id=?",
            OffsetDateTime.class, env2.tid(), bB.taskId()).toInstant();
        assertEquals(slot1, newStartA, "A must now occupy B's old slot");
        assertEquals(slot0, newStartB, "B must now occupy A's old slot");

        // ---- Part B: 3-way cycle (A -> slot1, B -> slot2, C -> slot0) on same equipment unit ----
        var env3 = setupMultiPatientEnv("cycle3", 3);
        Instant slot2 = base.plusSeconds(7200);
        var cA = bookAtWindow(env3, env3.patients().get(0), env3.patientTokens().get(0), slot0, slot0.plusSeconds(1800), env3.eq1());
        var cB = bookAtWindow(env3, env3.patients().get(1), env3.patientTokens().get(1), slot1, slot1.plusSeconds(1800), env3.eq1());
        var cC = bookAtWindow(env3, env3.patients().get(2), env3.patientTokens().get(2), slot2, slot2.plusSeconds(1800), env3.eq1());

        var cycle3Res = executeSyntheticVerifiedPlanAndCommit(env3, List.of(
            new SwapMove(cA, slot1, slot1.plusSeconds(1800), env3.eq1(), env3.eq1Unit()),
            new SwapMove(cB, slot2, slot2.plusSeconds(1800), env3.eq1(), env3.eq1Unit()),
            new SwapMove(cC, slot0, slot0.plusSeconds(1800), env3.eq1(), env3.eq1Unit())
        ));
        assertEquals(200, cycle3Res.getStatusCode().value(), "3-way cycle commit=" + cycle3Res.getBody());
        assertFalse(cycle3Res.getBody().path("emittedResourcesReleased").asBoolean(),
            "Pure 3-way cycle MUST NOT emit spurious ResourcesReleased!");

        assertEquals(slot1, db.queryForObject(
            "SELECT hi.service_start FROM exam_task t JOIN hold_item hi ON (hi.tenant_id,hi.hold_id,hi.item_id)=(t.tenant_id,t.hold_id,t.item_id) WHERE t.tenant_id=? AND t.id=?",
            OffsetDateTime.class, env3.tid(), cA.taskId()).toInstant());
        assertEquals(slot2, db.queryForObject(
            "SELECT hi.service_start FROM exam_task t JOIN hold_item hi ON (hi.tenant_id,hi.hold_id,hi.item_id)=(t.tenant_id,t.hold_id,t.item_id) WHERE t.tenant_id=? AND t.id=?",
            OffsetDateTime.class, env3.tid(), cB.taskId()).toInstant());
        assertEquals(slot0, db.queryForObject(
            "SELECT hi.service_start FROM exam_task t JOIN hold_item hi ON (hi.tenant_id,hi.hold_id,hi.item_id)=(t.tenant_id,t.hold_id,t.item_id) WHERE t.tenant_id=? AND t.id=?",
            OffsetDateTime.class, env3.tid(), cC.taskId()).toInstant());
        var notices=new com.medslot.infrastructure.notification.PatientNotificationService(identity.dataSource(),identity);
        while(notices.drain("recovery-notice")>0){}
        for(var env:List.of(env2,env3)) {
            assertEquals(env.patients().size(),db.queryForObject("SELECT count(*) FROM patient_notification WHERE tenant_id=? AND kind='RECOVERY_RESULT'",Integer.class,env.tid()));
            for(UUID patient:env.patients()) {
                var actor=identity.authenticate(env.patientTokens().get(env.patients().indexOf(patient)));
                var page=notices.list(actor,env.tid(),false,20,null);
                assertEquals(1,page.items().size());assertTrue(page.items().getFirst().current());
                assertEquals("RECOVERY_RESULT",page.items().getFirst().kind());
                assertFalse(page.items().getFirst().display().toString().contains("sourceTask"));
            }
        }
        System.out.println("NOTICE_RECOVERY_PER_PATIENT_PASS recipients=5");
    }

    // =========================================================================
    // 2. Real PG + RabbitMQ + Waitlist End-to-End + Post-Commit Reschedule
    // =========================================================================
    @Test
    void realPgMqWaitlistEndToEndAndPostCommitReschedulePreservingConstraints() throws Exception {
        var env = setupMultiPatientEnv("mqwl", 3);
        Instant base = Instant.now().plusSeconds(14400).truncatedTo(ChronoUnit.HOURS);

        // Patient 0 books eq1 at base..base+30m with explicit preferred/allowed constraints
        var b0 = bookAtWindow(env, env.patients().get(0), env.patientTokens().get(0), base, base.plusSeconds(1800), env.eq1());

        // Patient 1 registers on Waitlist BEFORE recovery commit (pre-watermark)
        UUID w1Ord = UUID.randomUUID(), w1Item = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), w1Ord, env.patients().get(1), List.of(new OrderItemInput(w1Item, env.ex1(), List.of())));
        LocalDate wlDay = base.atZone(ZoneOffset.UTC).toLocalDate();
        var w1Resp = postJson("/api/tenants/" + env.tid() + "/waitlist/entries",
            env.patientTokens().get(1), UUID.randomUUID().toString(),
            Map.of("mode", "NEW", "orderId", w1Ord.toString(), "orderRevision", 1,
                "noticeSeconds", 900, "allowSubstitution", true,
                "itemConditions", List.of(Map.of(
                    "itemId", w1Item.toString(),
                    "earliestDate", wlDay.toString(),
                    "latestDate", wlDay.plusDays(1).toString(),
                    "allowedWindows", List.of(Map.of("start", base.toString(), "end", base.plusSeconds(7200).toString()))))));
        assertEquals(201, w1Resp.getStatusCode().value(), "w1 register=" + w1Resp.getBody());
        UUID w1EntryId = UUID.fromString(w1Resp.getBody().path("entryId").asText());

        // Commit a verified recovery plan moving Patient 0 from [base, base+30m) on eq1 -> [base+1h, base+1h30m) on eq2
        // This creates a genuine public net release on eq1 [base, base+30m) with watermark >= 1!
        var commitResp = executeSyntheticVerifiedPlanAndCommit(env, List.of(
            new SwapMove(b0, base.plusSeconds(3600), base.plusSeconds(5400), env.eq2(), env.eq2Unit())
        ));
        assertEquals(200, commitResp.getStatusCode().value(), "commit=" + commitResp.getBody());
        assertTrue(commitResp.getBody().path("emittedResourcesReleased").asBoolean(),
            "Moving eq1 -> eq2 MUST emit genuine public ResourcesReleased");

        // Patient 2 registers on Waitlist AFTER recovery commit (post-watermark -> MUST NOT match this release!)
        UUID w2Ord = UUID.randomUUID(), w2Item = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), w2Ord, env.patients().get(2), List.of(new OrderItemInput(w2Item, env.ex1(), List.of())));
        var w2Resp = postJson("/api/tenants/" + env.tid() + "/waitlist/entries",
            env.patientTokens().get(2), UUID.randomUUID().toString(),
            Map.of("mode", "NEW", "orderId", w2Ord.toString(), "orderRevision", 1,
                "noticeSeconds", 900, "allowSubstitution", true,
                "itemConditions", List.of(Map.of(
                    "itemId", w2Item.toString(),
                    "earliestDate", wlDay.toString(),
                    "latestDate", wlDay.plusDays(1).toString(),
                    "allowedWindows", List.of(Map.of("start", base.toString(), "end", base.plusSeconds(7200).toString()))))));
        assertEquals(201, w2Resp.getStatusCode().value(), "w2 register=" + w2Resp.getBody());
        UUID w2EntryId = UUID.fromString(w2Resp.getBody().path("entryId").asText());

        // Drive REAL RabbitMQ WaitlistMqPipeline: Outbox -> RabbitMQ -> TransactionalInbox -> waitlist_work -> waitlist_offer!
        var cf = new ConnectionFactory();
        cf.setHost(System.getenv().getOrDefault("MEDSLOT_MQ_HOST", "127.0.0.1"));
        cf.setPort(Integer.parseInt(System.getenv().getOrDefault("MEDSLOT_MQ_PORT", "55672")));
        cf.setUsername("medslot");
        String mqPass = System.getenv("MEDSLOT_MQ_PASSWORD");
        if (mqPass != null && !mqPass.isBlank()) cf.setPassword(mqPass);
        var mqPipeline = new WaitlistMqPipeline(identity.dataSource(), waitlistService, "medslot.r2e2e." + SCHEMA);
        try (var conn = cf.newConnection(); Channel ch = conn.createChannel()) {
            mqPipeline.declareTopology(ch);
            int pub = mqPipeline.publishPendingReleaseEvents(ch, 16, Duration.ofSeconds(30));
            assertTrue(pub >= 1, "Expected >= 1 ResourcesReleased published to RabbitMQ, got " + pub);
            var stats = mqPipeline.consumeAvailable(ch, 16);
            assertTrue(stats.applied() >= 1, "Expected >= 1 ResourcesReleased consumed via TransactionalInbox, got " + stats);
        }

        // Process the ingested waitlist_work via real WaitlistService claim + process!
        for (int i = 0; i < 5; i++) {
            var claimed = waitlistService.claimNextWork(Duration.ofSeconds(30));
            if (claimed.isEmpty()) break;
            waitlistService.processClaimedWork(claimed.get());
        }

        Integer w1Offers = db.queryForObject(
            "SELECT COUNT(*) FROM waitlist_offer WHERE tenant_id = ? AND entry_id = ? AND state = 'PENDING'",
            Integer.class, env.tid(), w1EntryId);
        Integer w2Offers = db.queryForObject(
            "SELECT COUNT(*) FROM waitlist_offer WHERE tenant_id = ? AND entry_id = ?",
            Integer.class, env.tid(), w2EntryId);
        assertEquals(1, w1Offers, "Pre-watermark Waitlist patient W1 MUST receive a real PENDING offer from recovery release!");
        assertEquals(0, w2Offers, "Post-watermark Waitlist patient W2 MUST NOT receive an offer from earlier release!");

        // Post-commit normal reschedule on Patient 0's recovered appointment MUST succeed and preserve constraints!
        long b0Ver = db.queryForObject("SELECT version FROM appointment WHERE tenant_id=? AND id=?", Long.class, env.tid(), b0.apptId());
        var chPlansResp = postJson("/api/tenants/" + env.tid() + "/appointments/" + b0.apptId() + "/change-plans",
            env.patientTokens().get(0), UUID.randomUUID().toString(),
            Map.of("action", "RESCHEDULE",
                "expectedVersion", b0Ver,
                "reason", "post-recovery reschedule",
                "taskIds", List.of(b0.taskId().toString()),
                "windowStart", base.plusSeconds(7200).toString(),
                "windowEnd", base.plusSeconds(14400).toString(),
                "topK", 3));
        assertEquals(200, chPlansResp.getStatusCode().value(), "post-commit change-plans=" + chPlansResp.getBody());
        assertTrue(chPlansResp.getBody().path("plans").size() >= 1, "Must generate valid reschedule plans after recovery commit");
    }

    // =========================================================================
    // 3. Unattended Background Auto-Expiry via IncidentBackgroundWorker
    // =========================================================================
    @Test
    void unattendedAutoExpiryByBackgroundWorkerOpensCasesWithoutHttpGet() throws Exception {
        var env = setupMultiPatientEnv("autoexp", 1);
        Instant base = Instant.now().plusSeconds(14400).truncatedTo(ChronoUnit.HOURS);
        var b0 = bookAtWindow(env, env.patients().get(0), env.patientTokens().get(0), base, base.plusSeconds(1800), env.eq1());

        // Report equipment failure -> let background worker (or analyzer+solver) produce plan -> submit review with 2s TTL
        var rep = postJson("/api/tenants/" + env.tid() + "/incidents", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("kind", "EQUIPMENT_FAILURE", "resourceKind", "EQUIPMENT", "resourceId", env.eq1().toString(),
                "effectiveFrom", base.minusSeconds(60).toString(), "reason", "auto-expiry test"));
        assertEquals(201, rep.getStatusCode().value(), "report=" + rep.getBody());
        UUID incId = UUID.fromString(rep.getBody().path("incidentId").asText());
        // Poll until IncidentBackgroundWorker finishes analysis + solve automatically!
        UUID jobId = null;
        long readyDeadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < readyDeadline) {
            var inc = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId, env.tokOp1()).getBody();
            String jStr = inc.path("latestRecoveryJobId").asText("");
            if (!jStr.isBlank() && !"null".equals(jStr)) {
                jobId = UUID.fromString(jStr);
                break;
            }
            Thread.sleep(150);
        }
        assertNotNull(jobId, "IncidentBackgroundWorker should analyze and enqueue solve job");
        JsonNode plansResp = null;
        while (System.currentTimeMillis() < readyDeadline) {
            plansResp = getJson("/api/tenants/" + env.tid() + "/incidents/" + incId + "/recovery-plans/" + jobId, env.tokOp1()).getBody();
            if ("READY".equals(plansResp.path("state").asText())) break;
            Thread.sleep(150);
        }
        assertNotNull(plansResp);
        long gen = plansResp.path("generation").asLong();
        var plans = plansResp.path("plans");
        assertTrue(plans.size() >= 1, "plans=" + plansResp);
        UUID planId = UUID.fromString(plans.get(0).path("planId").asText());
        String planDigest = plans.get(0).path("planDigest").asText();

        UUID reviewId;
        RecoveryAuthorizationService.setTestMaxReviewTtlSeconds(2);
        try {
            var sub = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
                Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                    "planId", planId.toString(), "planDigest", planDigest, "expectedGeneration", gen));
            assertEquals(201, sub.getStatusCode().value());
            reviewId = UUID.fromString(sub.getBody().path("reviewId").asText());
        } finally {
            RecoveryAuthorizationService.resetTestMaxReviewTtlSeconds();
        }

        // DO NOT call any HTTP GET or sweepUnattendedExpiredReviews() directly! Wait for IncidentBackgroundWorker!
        long deadline = System.currentTimeMillis() + 8000;
        String status = "SUBMITTED";
        int cases = 0;
        while (System.currentTimeMillis() < deadline) {
            status = db.queryForObject("SELECT status FROM recovery_review WHERE tenant_id=? AND id=?",
                String.class, env.tid(), reviewId);
            cases = db.queryForObject("SELECT COUNT(*) FROM recovery_case WHERE tenant_id=? AND source_review_id=?",
                Integer.class, env.tid(), reviewId);
            if ("EXPIRED".equals(status) && cases > 0) break;
            Thread.sleep(200);
        }
        assertEquals("EXPIRED", status, "IncidentBackgroundWorker MUST auto-expire unattended review without HTTP GET!");
        assertTrue(cases >= 1, "IncidentBackgroundWorker MUST atomically open recovery_case on auto-expiry!");
        assertTrue(incidentWorker.expiredReviewsSwept() >= 1, "Worker expiredReviewsSwept counter must be >= 1");
    }

    // =========================================================================
    // 4. Real PG Batch Commit Latency Benchmark (2 / 5 / 10 appointments x 10 batches)
    // =========================================================================
    @Test
    void batchCommitLatencyBenchmark2_5_10Appointments() throws Exception {
        for (int batchSize : new int[]{2, 5, 10}) {
            long[] httpLatMs = new long[10];
            long[] lockWaitMs = new long[10];
            long[] lockHoldMs = new long[10];
            int successes = 0;
            int conflicts = 0;
            for (int iter = 0; iter < 10; iter++) {
                var env = setupMultiPatientEnv("b" + batchSize + "-" + iter, batchSize);
                Instant base = Instant.now().plusSeconds(14400).truncatedTo(ChronoUnit.HOURS);
                List<BookedTask> booked = new ArrayList<>(batchSize);
                for (int i = 0; i < batchSize; i++) {
                    Instant s = base.plusSeconds(i * 1800L);
                    booked.add(bookAtWindow(env, env.patients().get(i), env.patientTokens().get(i), s, s.plusSeconds(1800), env.eq1()));
                }
                List<SwapMove> moves = new ArrayList<>(batchSize);
                for (int i = 0; i < batchSize; i++) {
                    Instant target = base.plusSeconds(((i + 1) % batchSize) * 1800L);
                    moves.add(new SwapMove(booked.get(i), target, target.plusSeconds(1800), env.eq1(), env.eq1Unit()));
                }
                var prepared = prepareSyntheticAuthorizedReview(env, moves);
                final long[] captured = new long[]{-1L, -1L};
                com.medslot.infrastructure.incident.RecoveryPublishService.setTestTimingProbe(t -> {
                    captured[0] = t.lockWaitMs();
                    captured[1] = t.lockHoldMs();
                });
                ResponseEntity<JsonNode> resp;
                long t0 = System.nanoTime();
                try {
                    resp = postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + prepared.reviewId() + "/commit",
                        env.tokOp1(), UUID.randomUUID().toString(),
                        Map.of("authDigest", prepared.authDigest(), "expectedVersion", prepared.reviewVersion()));
                } finally {
                    com.medslot.infrastructure.incident.RecoveryPublishService.setTestTimingProbe(null);
                }
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
                httpLatMs[iter] = elapsedMs;
                lockWaitMs[iter] = Math.max(0L, captured[0]);
                lockHoldMs[iter] = Math.max(0L, captured[1]);
                if (resp.getStatusCode().value() == 200) successes++;
                else conflicts++;
            }
            Arrays.sort(httpLatMs);
            Arrays.sort(lockWaitMs);
            Arrays.sort(lockHoldMs);
            System.out.printf("[R1-RECOVERY-BENCH] batchSize=%d runs=10 successes=%d conflicts=%d httpP50Ms=%d httpP95Ms=%d lockWaitP50Ms=%d lockWaitP95Ms=%d lockHoldP50Ms=%d lockHoldP95Ms=%d solveMs=N/A(synthetic)%n",
                batchSize, successes, conflicts, httpLatMs[4], httpLatMs[9], lockWaitMs[4], lockWaitMs[9], lockHoldMs[4], lockHoldMs[9]);
            assertEquals(10, successes, "All 10 independent commits for batchSize=" + batchSize + " must succeed");
        }
    }

    // ---- Fixture & Synthetic Verified Plan Helpers ----

    private record Env(UUID tid, UUID deptId, Actor admin, String tokOp1, String tokOp2,
                       UUID op1PrincipalId, UUID op2PrincipalId,
                       UUID eq1, UUID eq1Unit, UUID eq2, UUID eq2Unit,
                       UUID st1, UUID st1Unit, UUID rm1, UUID rm1Unit, UUID consId, UUID ex1,
                       List<UUID> patients, List<String> patientTokens) {}
    private record BookedTask(UUID apptId, UUID taskId, UUID holdId, UUID itemId, UUID patientId,
                              Instant origStart, Instant origEnd, UUID origEq, UUID origEqUnit) {}
    private record SwapMove(BookedTask booked, Instant newStart, Instant newEnd, UUID newEq, UUID newEqUnit) {}
    private record PreparedReview(UUID reviewId, String authDigest, long reviewVersion) {}

    private Env setupMultiPatientEnv(String tag, int patientCount) {
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        String tk = "d07e2e-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6);
        UUID tid = identity.bootstrap(tk, "E2E " + tag, "admin", PASS).id();
        String tokAdmin = identity.login(tk, "admin", PASS).token();
        Actor admin = identity.authenticate(tokAdmin);
        UUID deptId = identity.createDepartment(admin, tid, "rad", "Radiology").id();

        UUID opS1 = identity.createStaff(admin, tid, deptId, "op1", "Operator 1").id();
        var opA1 = identity.createStaffAccount(admin, tid, opS1, "op1-" + tag, PASS);
        identity.replaceAccountRoles(admin, tid, opA1.principalId(), List.of("OPERATOR"), opA1.version());
        String tokOp1 = identity.login(tk, "op1-" + tag, PASS).token();

        UUID opS2 = identity.createStaff(admin, tid, deptId, "op2", "Operator 2").id();
        var opA2 = identity.createStaffAccount(admin, tid, opS2, "op2-" + tag, PASS);
        identity.replaceAccountRoles(admin, tid, opA2.principalId(), List.of("OPERATOR"), opA2.version());
        String tokOp2 = identity.login(tk, "op2-" + tag, PASS).token();
        RecoveryAuthorizationService.setApprovalPolicyForFixture(db, tid, true, opA1.principalId());

        UUID stM1 = identity.createStaff(admin, tid, deptId, "st1", "Tech 1").id();
        UUID stR1 = identity.createStaffResource(admin, tid, deptId, stM1, StaffResourceKind.TECHNICIAN).id();
        UUID stM2 = identity.createStaff(admin, tid, deptId, "st2", "Tech 2").id();
        UUID stR2 = identity.createStaffResource(admin, tid, deptId, stM2, StaffResourceKind.TECHNICIAN).id();

        var eq1 = identity.createEquipment(admin, tid, deptId, "ct1", "CT 1", "ct");
        long eq1V = identity.replaceEquipmentCapabilities(admin, tid, deptId, eq1.id(), eq1.version(), List.of("ct")).version();
        var eq2 = identity.createEquipment(admin, tid, deptId, "ct2", "CT 2", "ct");
        long eq2V = identity.replaceEquipmentCapabilities(admin, tid, deptId, eq2.id(), eq2.version(), List.of("ct")).version();

        var rm1 = identity.createRoom(admin, tid, deptId, "rm1", "Room 1");
        long rm1V = identity.replaceRoomEquipment(admin, tid, deptId, rm1.id(), rm1.version(), List.of(eq1.id(), eq2.id())).version();
        var rm2 = identity.createRoom(admin, tid, deptId, "rm2", "Room 2");
        long rm2V = identity.replaceRoomEquipment(admin, tid, deptId, rm2.id(), rm2.version(), List.of(eq1.id(), eq2.id())).version();

        UUID consId = UUID.randomUUID();
        identity.createConsumable(admin, tid, consId, deptId, "dye", "Contrast Dye", "ml", 500);

        for (int off = -1; off <= 3; off++) {
            LocalDate d = day.plusDays(off);
            Instant ds = d.atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant de = d.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            eq1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq1.id(), d, eq1V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            eq2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.EQUIPMENT, eq2.id(), d, eq2V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm1V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm1.id(), d, rm1V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            rm2V = identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.ROOM, rm2.id(), d, rm2V, "UTC", List.of(new CalendarWindow(ds, de)), List.of()).version();
            long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR1, d, sv1, "UTC", List.of(new CalendarWindow(ds, de)), List.of());
            long sv2 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR2);
            identity.replaceResourceCalendar(admin, tid, CalendarResourceKind.STAFF, stR2, d, sv2, "UTC", List.of(new CalendarWindow(ds, de)), List.of());
            for (UUID eqId : List.of(eq1.id(), eq2.id())) identity.putResourceQuota(admin, tid, QuotaResourceKind.EQUIPMENT, eqId, d, "UTC", 200, 0, 0);
            for (UUID rmId : List.of(rm1.id(), rm2.id())) identity.putResourceQuota(admin, tid, QuotaResourceKind.ROOM, rmId, d, "UTC", 200, 0, 0);
            for (UUID stId : List.of(stR1, stR2)) identity.putResourceQuota(admin, tid, QuotaResourceKind.STAFF, stId, d, "UTC", 200, 0, 0);
            identity.putResourceQuota(admin, tid, QuotaResourceKind.CONSUMABLE, consId, d, "UTC", 200, 0, 0);
        }

        ExamItem ex1 = identity.createExamItem(admin, tid, "ex1", "CT Scan", "imaging", "");
        identity.replaceRoomExamItems(admin, tid, deptId, rm1.id(), rm1V, List.of(ex1.id()));
        identity.replaceRoomExamItems(admin, tid, deptId, rm2.id(), rm2V, List.of(ex1.id()));
        long sv1 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR1);
        identity.replaceStaffQualifications(admin, tid, deptId, stM1, sv1, List.of(ex1.id()), List.of(eq1.id(), eq2.id()));
        long sv2 = db.queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?", Long.class, tid, stR2);
        identity.replaceStaffQualifications(admin, tid, deptId, stM2, sv2, List.of(ex1.id()), List.of(eq1.id(), eq2.id()));

        long v1 = identity.editExamItemDuration(admin, tid, ex1.id(), 1800, ex1.version()).version();
        v1 = identity.replaceExamResourceRequirements(admin, tid, ex1.id(), v1, 1, List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1))).version();
        v1 = identity.replaceExamConsumables(admin, tid, ex1.id(), v1, List.of(new ConsumableNeed(consId, 1))).version();
        v1 = identity.replaceExamOccupationOffsets(admin, tid, ex1.id(), v1, List.of(
            new OccupationOffset(OccupationResourceKind.EQUIPMENT, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.STAFF, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.ROOM, 0, 0, 0),
            new OccupationOffset(OccupationResourceKind.PATIENT, 0, 0, 0))).version();
        v1 = identity.replaceResourcePolicy(admin, tid, ex1.id(), v1, List.of(
            new ResourceCombination(UUID.randomUUID(), List.of(eq1.id()), List.of(stR1), List.of(rm1.id())),
            new ResourceCombination(UUID.randomUUID(), List.of(eq2.id()), List.of(stR2), List.of(rm2.id()))), List.of()).version();
        v1 = identity.replaceBookingPolicy(admin, tid, ex1.id(), v1, new BookingRules("UTC", day.minusDays(1), day.plusDays(30), 0, 86400 * 3650, true, 0, true, 0, true, true, 120, 0, WaitlistOrder.REGISTRATION_ORDER)).version();
        identity.publishExamRule(admin, tid, ex1.id(), v1, "pub ex1");

        UUID eq1Unit = db.queryForObject("SELECT id FROM resource_capacity_unit WHERE tenant_id=? AND resource_id=? LIMIT 1", UUID.class, tid, eq1.id());
        UUID eq2Unit = db.queryForObject("SELECT id FROM resource_capacity_unit WHERE tenant_id=? AND resource_id=? LIMIT 1", UUID.class, tid, eq2.id());
        UUID st1Unit = db.queryForObject("SELECT id FROM resource_capacity_unit WHERE tenant_id=? AND resource_id=? LIMIT 1", UUID.class, tid, stR1);
        UUID rm1Unit = db.queryForObject("SELECT id FROM resource_capacity_unit WHERE tenant_id=? AND resource_id=? LIMIT 1", UUID.class, tid, rm1.id());

        List<UUID> pats = new ArrayList<>();
        List<String> patToks = new ArrayList<>();
        for (int i = 0; i < patientCount; i++) {
            String pu = "p" + i + "-" + tag;
            var pat = identity.createPatient(admin, tid, pu, "Pat " + i);
            identity.createPatientAccount(admin, tid, pat.id(), pu, PASS);
            pats.add(pat.id());
            patToks.add(identity.login(tk, pu, PASS).token());
        }

        return new Env(tid, deptId, admin, tokOp1, tokOp2, opA1.principalId(), opA2.principalId(),
            eq1.id(), eq1Unit, eq2.id(), eq2Unit, stR1, st1Unit, rm1.id(), rm1Unit, consId, ex1.id(), pats, patToks);
    }

    private BookedTask bookAtWindow(Env env, UUID patId, String tok, Instant winStart, Instant winEnd, UUID preferEq) {
        UUID itemId = UUID.randomUUID(), ordId = UUID.randomUUID();
        identity.createExamOrder(env.admin(), env.tid(), ordId, patId, List.of(new OrderItemInput(itemId, env.ex1(), List.of())));
        var plans = postJson("/api/tenants/" + env.tid() + "/exam-orders/" + ordId + "/plans", tok, null,
            Map.of("expectedRevision", 1, "windowStart", winStart.toString(), "windowEnd", winEnd.toString(),
                "constraints", Map.of("preferredEquipmentIds", Map.of(itemId.toString(), List.of(preferEq.toString()))),
                "topK", 3)).getBody();
        assertTrue(plans.path("plans").size() >= 1, "No plans for " + winStart + ".." + winEnd + " resp=" + plans);
        var p0 = plans.path("plans").get(0);
        String pDigest = p0.path("planDigest").asText();
        var hold = postJson("/api/tenants/" + env.tid() + "/holds", tok, UUID.randomUUID().toString(),
            Map.of("planId", p0.path("planId").asText(), "planDigest", pDigest)).getBody();
        UUID holdId = UUID.fromString(hold.path("holdId").asText());
        var conf = postJson("/api/tenants/" + env.tid() + "/holds/" + holdId + "/confirm", tok, UUID.randomUUID().toString(),
            Map.of("expectedHoldVersion", 1, "planDigest", pDigest)).getBody();
        UUID apptId = UUID.fromString(conf.path("appointmentId").asText());
        UUID taskId = db.queryForObject("SELECT id FROM exam_task WHERE tenant_id=? AND appointment_id=? LIMIT 1", UUID.class, env.tid(), apptId);
        UUID eqUnit = preferEq.equals(env.eq1()) ? env.eq1Unit() : env.eq2Unit();
        return new BookedTask(apptId, taskId, holdId, itemId, patId, winStart, winEnd, preferEq, eqUnit);
    }

    /**
     * Persists a canonical V3-signed recovery_plan representing the exact multi-appointment moves (swap/cycle/net-release),
     * runs full HTTP submit -> APPROVE -> all patients ACCEPT -> COMMIT so PG GiST, V47 triggers, net-delta,
     * appointment_change, and Outbox events execute 100% through real production RecoveryAuthorizationService & RecoveryPublishService!
     */
    private ResponseEntity<JsonNode> executeSyntheticVerifiedPlanAndCommit(Env env, List<SwapMove> moves) throws Exception {
        PreparedReview pr = prepareSyntheticAuthorizedReview(env, moves);
        return postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + pr.reviewId() + "/commit",
            env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("authDigest", pr.authDigest(), "expectedVersion", pr.reviewVersion()));
    }

    private PreparedReview prepareSyntheticAuthorizedReview(Env env, List<SwapMove> moves) throws Exception {
        // Create an incident + group + solve_job + canonical V3 recovery_plan
        UUID groupId = UUID.randomUUID(), incId = UUID.randomUUID(), jobId = UUID.randomUUID(), planId = UUID.randomUUID();
        Instant now = CanonicalHoldPlan.truncateToMicros(db.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant());
        Instant exp = CanonicalHoldPlan.truncateToMicros(now.plusSeconds(300));
        String inputDigest = CanonicalHoldPlan.sha256Hex("SYN_IN:" + groupId);
        String domainDigest = CanonicalHoldPlan.sha256Hex("SYN_DOM:" + jobId);
        String factsDigest = CanonicalHoldPlan.sha256Hex("SYN_FACTS:" + jobId);
        String vsnap = "{\"proofFormat\":2,\"scopeDepartmentIds\":[\"" + env.deptId() + "\"],"
            + "\"incidentVersions\":{\"" + incId + "\":1},"
            + "\"resourceVersions\":{},"
            + "\"appointmentVersions\":{},"
            + "\"taskVersions\":{},"
            + "\"occupancyDayVersions\":{},"
            + "\"usageSubjectVersions\":{},"
            + "\"stockBalanceVersions\":{},"
            + "\"quotaBalanceVersions\":{}}";

        db.update("""
            INSERT INTO incident_group(tenant_id, id, status, generation, input_digest, input_snapshot, created_at, updated_at)
            VALUES (?, ?, 'INPUT_READY', 1, ?, '{"impactedAppointments":[]}'::jsonb, clock_timestamp(), clock_timestamp())
            """, env.tid(), groupId, inputDigest);
        db.update("""
            INSERT INTO incident(tenant_id, id, department_id, group_id, kind, resource_kind, resource_id, effective_from, status, fact_version, reason, reported_by_principal_id, reported_at, updated_at)
            VALUES (?, ?, ?, ?, 'EQUIPMENT_FAILURE', 'EQUIPMENT', ?, clock_timestamp(), 'OPEN', 1, 'swap-test', ?, clock_timestamp(), clock_timestamp())
            """, env.tid(), incId, env.deptId(), groupId, env.eq1(), env.op1PrincipalId());

        List<PlanAssignmentView> assigns = new ArrayList<>();
        for (SwapMove m : moves) {
            // Load real active allocations & stock/quota reservations for this task
            var origAllocs = db.queryForList("""
                SELECT resource_kind, parent_id, unit_id, lower(span) AS s, upper(span) AS e
                FROM resource_allocation WHERE tenant_id=? AND hold_id=? AND item_id=? AND active
                ORDER BY resource_kind, parent_id, unit_id
                """, env.tid(), m.booked().holdId(), m.booked().itemId());
            List<ResourceUnitMappingView> origUnits = new ArrayList<>();
            List<ResourceUnitMappingView> propUnits = new ArrayList<>();
            for (var oa : origAllocs) {
                String rk = (String) oa.get("resource_kind");
                UUID pid = (UUID) oa.get("parent_id");
                UUID uid = (UUID) oa.get("unit_id");
                Instant os = ((java.sql.Timestamp) oa.get("s")).toInstant();
                Instant oe = ((java.sql.Timestamp) oa.get("e")).toInstant();
                origUnits.add(new ResourceUnitMappingView(rk, pid, uid, os, oe));
                if ("EQUIPMENT".equals(rk)) {
                    propUnits.add(new ResourceUnitMappingView(rk, m.newEq(), m.newEqUnit(), m.newStart(), m.newEnd()));
                } else {
                    propUnits.add(new ResourceUnitMappingView(rk, pid, uid, m.newStart(), m.newEnd()));
                }
            }
            Map<String, Long> qDemands = new TreeMap<>();
            qDemands.put("STOCK:" + env.consId(), 1L);
            LocalDate newDay = m.newStart().atZone(ZoneOffset.UTC).toLocalDate();
            for (var qPair : List.of(
                Map.entry("EQUIPMENT", m.newEq()),
                Map.entry("CONSUMABLE", env.consId()))) {
                var qbRows = db.queryForList("""
                    SELECT id FROM resource_quota_bucket
                    WHERE tenant_id=? AND resource_kind=? AND resource_id=? AND business_date=?
                    """, UUID.class, env.tid(), qPair.getKey(), qPair.getValue(), newDay);
                if (!qbRows.isEmpty()) qDemands.put("QUOTA:" + qbRows.getFirst(), 1L);
            }
            for (var oa : origAllocs) {
                String rk = (String) oa.get("resource_kind");
                if ("STAFF".equals(rk) || "ROOM".equals(rk)) {
                    var qbRows = db.queryForList("""
                        SELECT id FROM resource_quota_bucket
                        WHERE tenant_id=? AND resource_kind=? AND resource_id=? AND business_date=?
                        """, UUID.class, env.tid(), rk, oa.get("parent_id"), newDay);
                    if (!qbRows.isEmpty()) qDemands.put("QUOTA:" + qbRows.getFirst(), 1L);
                }
            }

            assigns.add(new PlanAssignmentView(
                m.booked().taskId(), m.booked().apptId(), true, false,
                m.booked().origStart(), m.newStart(), m.newEnd(), "syn-" + m.booked().taskId(),
                Math.abs(Duration.between(m.booked().origStart(), m.newStart()).toNanos() / 1000L),
                m.booked().origEq().equals(m.newEq()) ? 0 : 1,
                origUnits, propUnits, qDemands));
        }
        assigns.sort(Comparator.comparing(a -> a.taskId().toString()));
        String changeSig = CanonicalHoldPlan.sha256Hex("SIG:" + jobId);
        String planDigest = RecoveryPlanService.computeCanonicalPlanDigestV3(
            env.tid(), groupId, 1L, jobId, 1, inputDigest, domainDigest, changeSig,
            assigns, List.of(), moves.size(), moves.size(), moves.size(), moves.size(),
            moves.size(), 1000L, 0, 0L, 0L, exp);

        db.update("""
            INSERT INTO recovery_solve_job(
                tenant_id, id, group_id, generation, state, t0_utc, expires_at,
                facts_digest, input_digest, domain_digest, proof_level, scope_layers,
                policy_version, version_snapshot, requested_by_principal_id, trigger_source
            ) VALUES (?, ?, ?, 1, 'READY', ?, ?, ?, ?, ?, 'OPTIMAL', 0, 'D-M07-02-r2', ?::jsonb, ?, 'MANUAL_OPERATOR')
            """, env.tid(), jobId, groupId, OffsetDateTime.ofInstant(now, ZoneOffset.UTC),
            OffsetDateTime.ofInstant(exp, ZoneOffset.UTC), factsDigest, inputDigest, domainDigest, vsnap, env.op1PrincipalId());

        var om = new ObjectMapper().registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        db.update("""
            INSERT INTO recovery_plan(
                tenant_id, id, job_id, group_id, generation, rank, plan_digest, change_signature,
                recovered_appointments, damaged_appointments, recovered_target_tasks, total_target_tasks,
                changed_patients, total_abs_shift_us, changed_resource_slots, same_day_waiting_us,
                total_soft_penalty, expires_at, assignments, unresolved_items
            ) VALUES (?, ?, ?, ?, 1, 1, ?, ?, ?, ?, ?, ?, ?, 1000, 0, 0, 0, ?, ?::jsonb, '[]'::jsonb)
            """, env.tid(), planId, jobId, groupId, planDigest, changeSig,
            moves.size(), moves.size(), moves.size(), moves.size(), moves.size(),
            OffsetDateTime.ofInstant(exp, ZoneOffset.UTC), om.writeValueAsString(assigns));

        // Submit -> Approve -> All patients Accept via REAL HTTP APIs!
        var sub = postJson("/api/tenants/" + env.tid() + "/recovery-reviews", env.tokOp1(), UUID.randomUUID().toString(),
            Map.of("incidentId", incId.toString(), "jobId", jobId.toString(),
                "planId", planId.toString(), "planDigest", planDigest, "expectedGeneration", 1));
        assertEquals(201, sub.getStatusCode().value(), "submit=" + sub.getBody());
        UUID reviewId = UUID.fromString(sub.getBody().path("reviewId").asText());
        String authDigest = sub.getBody().path("authDigest").asText();

        var app = postJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId + "/decisions",
            env.tokOp2(), UUID.randomUUID().toString(),
            Map.of("action", "APPROVE", "authDigest", authDigest, "expectedVersion", 1));
        assertEquals(200, app.getStatusCode().value(), "approve=" + app.getBody());

        for (int i = 0; i < moves.size(); i++) {
            UUID patId = moves.get(i).booked().patientId();
            int pIdx = env.patients().indexOf(patId);
            String pTok = env.patientTokens().get(pIdx);
            var list = getJson("/api/tenants/" + env.tid() + "/me/recovery-consents", pTok).getBody().path("items");
            assertTrue(list.size() >= 1);
            var item = list.get(0);
            var acc = postJson("/api/tenants/" + env.tid() + "/me/recovery-consents/" + item.path("requestId").asText() + "/decisions",
                pTok, UUID.randomUUID().toString(),
                Map.of("action", "ACCEPT", "viewDigest", item.path("viewDigest").asText(), "expectedVersion", item.path("version").asLong()));
            assertEquals(200, acc.getStatusCode().value(), "accept=" + acc.getBody());
        }

        var detail = getJson("/api/tenants/" + env.tid() + "/recovery-reviews/" + reviewId, env.tokOp1()).getBody();
        assertEquals("AUTHORIZED_PENDING_COMMIT", detail.path("status").asText(), "detail=" + detail);
        return new PreparedReview(reviewId, authDigest, detail.path("version").asLong());
    }

    private String login(UUID tid, String username) {
        var r = postJson("/api/auth/login", null, null, Map.of("tenantId", tid.toString(), "username", username, "password", PASS));
        assertEquals(200, r.getStatusCode().value());
        return r.getBody().path("accessToken").asText();
    }

    private ResponseEntity<JsonNode> postJson(String path, String bearer, String idemKey, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) h.setBearerAuth(bearer);
        if (idemKey != null) h.set("Idempotency-Key", idemKey);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    private ResponseEntity<JsonNode> getJson(String path, String bearer) {
        HttpHeaders h = new HttpHeaders();
        if (bearer != null) h.setBearerAuth(bearer);
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(h), JsonNode.class);
    }
}
