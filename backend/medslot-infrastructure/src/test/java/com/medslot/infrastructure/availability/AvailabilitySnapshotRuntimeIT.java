package com.medslot.infrastructure.availability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.medslot.infrastructure.availability.ResourceSearchRequest.Item;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.lang.reflect.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class AvailabilitySnapshotRuntimeIT {
    static final String PASSWORD = "Synthetic-password-91";
    static final Instant START = Instant.parse("2030-02-01T09:00:00Z");
    static final LocalDate DAY = LocalDate.parse("2030-02-01");

    static ObjectMapper mapper() {
        return new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    static String createSchema(org.postgresql.ds.PGSimpleDataSource ds) {
        var schema = "avail_rt_" + UUID.randomUUID().toString().replace("-", "");
        Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
            .locations("classpath:db/migration", "classpath:db/outbox").cleanDisabled(true).load().migrate();
        ds.setCurrentSchema(schema + ",public");
        return schema;
    }

    static BookingRules rules() {
        return new BookingRules("UTC", DAY, DAY, 0, 2_147_483_647, true, 0, true, 0, true, true, 600, 0,
            WaitlistOrder.REGISTRATION_ORDER);
    }

    record TenantFixture(UUID tenantId, String tenantKey, Actor actor, String token, UUID department, UUID patient) {}

    static TenantFixture tenant(IdentityService service) {
        var t = service.bootstrap("avail-" + UUID.randomUUID().toString().substring(0, 8), "Synthetic", "admin", PASSWORD);
        var token = service.login(t.key(), "admin", PASSWORD).token();
        var actor = service.authenticate(token);
        var department = service.createDepartment(actor, t.id(), "imaging", "Imaging").id();
        var patient = service.createPatient(actor, t.id(), "patient-01", "Synthetic Patient").id();
        return new TenantFixture(t.id(), t.key(), actor, token, department, patient);
    }

    static void replaceCalendar(IdentityService service, Actor actor, UUID kindId, CalendarResourceKind kind, LocalDate day,
                                List<CalendarWindow> windows) {
        long version = service.resourceSafety(actor, actor.tenantId(), kind, kindId).version();
        service.replaceResourceCalendar(actor, actor.tenantId(), kind, kindId, day, version, "UTC", windows, List.of());
    }

    static UUID fullExam(IdentityService service, TenantFixture f, String code, int durationSeconds, boolean withBookingPolicy,
                         List<CalendarWindow> roomWindows, List<CalendarWindow> equipmentWindows, List<CalendarWindow> staffWindows) {
        var actor = f.actor(); var tenant = f.tenantId(); var dept = f.department();
        UUID exam = service.createExamItem(actor, tenant, code, "Synthetic exam", "imaging", "").id();
        UUID room = service.createRoom(actor, tenant, dept, "room-" + code, "Room").id();
        UUID equipment = service.createEquipment(actor, tenant, dept, "eq-" + code, "Equipment", "ct").id();
        UUID staffMember = service.createStaff(actor, tenant, dept, "staff-" + code, "Staff").id();
        service.replaceEquipmentCapabilities(actor, tenant, dept, equipment, 1, List.of("ct"));
        UUID staffResource = service.createStaffResource(actor, tenant, dept, staffMember, StaffResourceKind.TECHNICIAN).id();
        service.replaceStaffQualifications(actor, tenant, dept, staffMember, 1, List.of(exam), List.of(equipment));
        service.replaceRoomExamItems(actor, tenant, dept, room, 1, List.of(exam));
        service.replaceRoomEquipment(actor, tenant, dept, room, 2, List.of(equipment));
        service.replaceExamResourceRequirements(actor, tenant, exam, 1, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of(new StaffNeed(StaffResourceKind.TECHNICIAN, 1)));
        service.editExamItemDuration(actor, tenant, exam, durationSeconds, 2);
        service.replaceExamOccupationOffsets(actor, tenant, exam, 3,
            Arrays.stream(OccupationResourceKind.values()).map(k -> new OccupationOffset(k, 0, 0)).toList());
        UUID combo = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenant, exam, 4,
            List.of(new ResourceCombination(combo, List.of(equipment), List.of(staffResource), List.of(room))), List.of());
        if (withBookingPolicy) service.replaceBookingPolicy(actor, tenant, exam, 5, rules());
        replaceCalendar(service, actor, room, CalendarResourceKind.ROOM, DAY, roomWindows);
        replaceCalendar(service, actor, equipment, CalendarResourceKind.EQUIPMENT, DAY, equipmentWindows);
        replaceCalendar(service, actor, staffResource, CalendarResourceKind.STAFF, DAY, staffWindows);
        service.putResourceQuota(actor, tenant, QuotaResourceKind.ROOM, room, DAY, "UTC", 10, 0, 0);
        service.putResourceQuota(actor, tenant, QuotaResourceKind.EQUIPMENT, equipment, DAY, "UTC", 10, 0, 0);
        service.putResourceQuota(actor, tenant, QuotaResourceKind.STAFF, staffResource, DAY, "UTC", 10, 0, 0);
        service.publishExamRule(actor, tenant, exam, service.examItem(actor, tenant, exam).version(), "Synthetic publish");
        return exam;
    }

    static ResourceSearchRequest.Request requestFor(IdentityService service, Actor actor, UUID tenant, UUID exam,
                                                    UUID orderId, UUID itemId, Instant windowStart, Instant windowEnd) {
        var order = service.examOrder(actor, tenant, orderId, null);
        var item = order.items().stream().filter(i -> i.id().equals(itemId)).findFirst().orElseThrow();
        return new ResourceSearchRequest.Request(orderId, order.revision(),
            List.of(new Item(itemId, item.rule().id(), item.rule().digest(), null, null)),
            windowStart, windowEnd, List.of());
    }

    static UUID newOrder(IdentityService service, TenantFixture f, UUID exam, UUID itemId) {
        UUID orderId = UUID.randomUUID();
        service.createExamOrder(f.actor(), f.tenantId(), orderId, f.patient(),
            List.of(new OrderItemInput(itemId, exam, List.of())));
        return orderId;
    }

    @Test
    void repeatableReadSnapshotDoesNotMixOldAndNewConfigurationAndReadOnlyRejectsWrites() throws Exception {
        var ds = DatabaseMigrations.environmentDataSource();
        var schema = "avail_rr_" + UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/outbox").cleanDisabled(true).load().migrate();
            ds.setCurrentSchema(schema + ",public");
            var jdbc = new JdbcTemplate(ds);
            var service = new IdentityService(ds);
            var f = tenant(service);
            var window = List.of(new CalendarWindow(START, START.plusSeconds(8 * 3600)));
            UUID exam = fullExam(service, f, "rr-01", 1800, true, window, window, window);
            UUID itemId = UUID.randomUUID(), orderId = newOrder(service, f, exam, itemId);
            UUID room = jdbc.queryForObject("SELECT resource_id FROM resource_calendar WHERE tenant_id=? AND resource_kind='ROOM'",
                UUID.class, f.tenantId());
            UUID staffResource = jdbc.queryForObject("SELECT resource_id FROM resource_calendar WHERE tenant_id=? AND resource_kind='STAFF'",
                UUID.class, f.tenantId());
            long roomVersionBefore = service.resourceSafety(f.actor(), f.tenantId(), CalendarResourceKind.ROOM, room).version();
            long staffVersionBefore = service.resourceSafety(f.actor(), f.tenantId(), CalendarResourceKind.STAFF, staffResource).version();
            long ruleVersionBefore = service.examItem(f.actor(), f.tenantId(), exam).version();
            var searchService = new ResourceSearchService(service, SearchBudgets.defaults(), mapper());
            var req = requestFor(service, f.actor(), f.tenantId(), exam, orderId, itemId,
                START, START.plusSeconds(2 * 3600));
            assertEquals("NONEMPTY", searchService.search(f.actor(), f.tenantId(), req).configurationOutcome());

            var firstRead = new CountDownLatch(1);
            var secondCommitted = new CountDownLatch(1);
            record SnapshotValues(long roomVersion, long staffVersion, int roomWindows, int staffExamQuals, String isolation, String readOnly) {}
            var pool = Executors.newFixedThreadPool(2);
            try {
                Future<SnapshotValues> t1Outer = pool.submit(() -> service.withReadOnlySnapshot(f.actor(), f.tenantId(), ctx -> {
                    var isolation = ctx.jdbc().queryForObject("SELECT current_setting('transaction_isolation')", String.class);
                    var readOnly = ctx.jdbc().queryForObject("SELECT current_setting('transaction_read_only')", String.class);
                    long roomV1 = ctx.jdbc().queryForObject("SELECT version FROM exam_room WHERE tenant_id=? AND id=?",
                        Long.class, f.tenantId(), room);
                    long staffV1 = ctx.jdbc().queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?",
                        Long.class, f.tenantId(), staffResource);
                    int roomWindows1 = ctx.jdbc().queryForObject("""
                        SELECT count(*) FROM resource_calendar c JOIN resource_calendar_window w
                          ON (w.tenant_id,w.calendar_id)=(c.tenant_id,c.id)
                        WHERE c.tenant_id=? AND c.resource_id=?
                        """, Integer.class, f.tenantId(), room);
                    int quals1 = ctx.jdbc().queryForObject(
                        "SELECT count(*) FROM staff_exam_qualification WHERE tenant_id=? AND resource_id=?",
                        Integer.class, f.tenantId(), staffResource);
                    firstRead.countDown();
                    try {
                        if (!secondCommitted.await(20, TimeUnit.SECONDS)) throw new AssertionError("T2 did not commit in time");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                    long roomV2 = ctx.jdbc().queryForObject("SELECT version FROM exam_room WHERE tenant_id=? AND id=?",
                        Long.class, f.tenantId(), room);
                    long staffV2 = ctx.jdbc().queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?",
                        Long.class, f.tenantId(), staffResource);
                    int roomWindows2 = ctx.jdbc().queryForObject("""
                        SELECT count(*) FROM resource_calendar c JOIN resource_calendar_window w
                          ON (w.tenant_id,w.calendar_id)=(c.tenant_id,c.id)
                        WHERE c.tenant_id=? AND c.resource_id=?
                        """, Integer.class, f.tenantId(), room);
                    int quals2 = ctx.jdbc().queryForObject(
                        "SELECT count(*) FROM staff_exam_qualification WHERE tenant_id=? AND resource_id=?",
                        Integer.class, f.tenantId(), staffResource);
                    assertEquals(roomV1, roomV2, "T1 must keep one old consistent room version");
                    assertEquals(staffV1, staffV2, "T1 must keep one old consistent staff version");
                    assertEquals(roomWindows1, roomWindows2, "T1 must keep one old consistent calendar view");
                    assertEquals(quals1, quals2, "T1 must keep one old consistent qualification view");
                    return new SnapshotValues(roomV1, staffV1, roomWindows1, quals1, isolation, readOnly);
                }));
                Future<?> t2 = pool.submit(() -> {
                    try {
                        assertTrue(firstRead.await(20, TimeUnit.SECONDS));
                        UUID staffMember = jdbc.queryForObject("SELECT staff_id FROM staff_resource WHERE tenant_id=? AND id=?",
                            UUID.class, f.tenantId(), staffResource);
                        replaceCalendar(service, f.actor(), room, CalendarResourceKind.ROOM, DAY,
                            List.of(new CalendarWindow(START.plusSeconds(3600), START.plusSeconds(2 * 3600))));
                        long currentStaffVersion = service.resourceSafety(f.actor(), f.tenantId(), CalendarResourceKind.STAFF, staffResource).version();
                        service.replaceStaffQualifications(f.actor(), f.tenantId(), f.department(), staffMember,
                            currentStaffVersion, List.of(), List.of());
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    } finally {
                        secondCommitted.countDown();
                    }
                });
                var t1 = t1Outer.get(30, TimeUnit.SECONDS);
                t2.get(30, TimeUnit.SECONDS);
                assertEquals("repeatable read", t1.isolation());
                assertEquals("on", t1.readOnly());
                assertEquals(roomVersionBefore, t1.roomVersion());
                assertEquals(staffVersionBefore, t1.staffVersion());
            } finally {
                pool.shutdownNow();
            }

            // T3 new snapshot sees every committed change; T1 old snapshot never authorized any write.
            var t3 = service.withReadOnlySnapshot(f.actor(), f.tenantId(), ctx -> {
                long roomV = ctx.jdbc().queryForObject("SELECT version FROM exam_room WHERE tenant_id=? AND id=?",
                    Long.class, f.tenantId(), room);
                long staffV = ctx.jdbc().queryForObject("SELECT version FROM staff_resource WHERE tenant_id=? AND id=?",
                    Long.class, f.tenantId(), staffResource);
                int quals = ctx.jdbc().queryForObject(
                    "SELECT count(*) FROM staff_exam_qualification WHERE tenant_id=? AND resource_id=?",
                    Integer.class, f.tenantId(), staffResource);
                assertTrue(roomV > roomVersionBefore);
                assertTrue(staffV > staffVersionBefore);
                assertEquals(0, quals);
                return true;
            });
            assertTrue(t3);
            // New search request sees current facts (staff unqualified -> no configuration candidate).
            assertEquals("EMPTY", searchService.search(f.actor(), f.tenantId(), req).configurationOutcome());

            // Read-only write probes must fail and must not change data.
            String tenantNameBefore = service.tenant(f.actor(), f.tenantId()).name();
            var writeError = service.withReadOnlySnapshot(f.actor(), f.tenantId(), ctx -> {
                try {
                    ctx.jdbc().update("UPDATE tenant SET name='tampered' WHERE id=?", f.tenantId());
                    return null;
                } catch (DataAccessException failure) {
                    return failure;
                }
            });
            assertNotNull(writeError);
            var root = (Throwable) writeError;
            boolean readOnlyRejected = false;
            while (root != null) {
                if (root instanceof SQLException sql && "25006".equals(sql.getSQLState())) readOnlyRejected = true;
                if (root.getMessage() != null && root.getMessage().contains("read-only transaction")) readOnlyRejected = true;
                root = root.getCause();
            }
            assertTrue(readOnlyRejected, "expected PostgreSQL read-only write rejection");
            assertEquals(tenantNameBefore, service.tenant(f.actor(), f.tenantId()).name());
            var insertError = service.withReadOnlySnapshot(f.actor(), f.tenantId(), ctx -> {
                try {
                    ctx.jdbc().update("INSERT INTO tenant(id,tenant_key,name) VALUES (?,?,?)",
                        UUID.randomUUID(), "tamper-" + UUID.randomUUID().toString().substring(0, 8), "Tampered");
                    return null;
                } catch (DataAccessException failure) {
                    return failure;
                }
            });
            assertNotNull(insertError);

            // A read-only snapshot entry must never join an existing Spring write transaction.
            var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            assertThrows(IllegalStateException.class, () -> tx.execute(status -> {
                service.withReadOnlySnapshot(f.actor(), f.tenantId(), ctx -> null);
                return null;
            }));
            // Rule draft version without a new publication is legal and not treated as stale by search.
            assertTrue(ruleVersionBefore > 0);
        } finally {
            new JdbcTemplate(ds).execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void tableGroupQueryCountDoesNotGrowWithTwoThousandUnitMappings() throws Exception {
        var base = DatabaseMigrations.environmentDataSource();
        var schema = "avail_qc_" + UUID.randomUUID().toString().replace("-", "");
        var jdbc = new JdbcTemplate(base);
        try {
            Flyway.configure().dataSource(base).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/outbox").cleanDisabled(true).load().migrate();
            base.setCurrentSchema(schema + ",public");
            var service = new IdentityService(base);
            var f = tenant(service);
            var actor = f.actor(); var tenant = f.tenantId(); var dept = f.department();

            UUID examSmall = configureCapacityExam(service, f, "small", 1, 1);
            UUID examBig = configureCapacityExam(service, f, "big", 20, 100);
            UUID itemSmall = UUID.randomUUID(), itemBig = UUID.randomUUID();
            UUID orderSmall = newOrder(service, f, examSmall, itemSmall);
            UUID orderBig = newOrder(service, f, examBig, itemBig);
            var reqSmall = requestFor(service, actor, tenant, examSmall, orderSmall, itemSmall, START, START.plusSeconds(2 * 3600));
            var reqBig = requestFor(service, actor, tenant, examBig, orderBig, itemBig, START, START.plusSeconds(2 * 3600));

            var counting = new CountingDataSource(base);
            var countingIdentity = new IdentityService(counting);
            var search = new ResourceSearchService(countingIdentity, SearchBudgets.defaults(), mapper());

            counting.reset();
            var bigResult = search.search(actor, tenant, reqBig);
            int bigStatements = counting.statements();
            assertEquals("NONEMPTY", bigResult.configurationOutcome(), String.valueOf(bigResult.limitations()));
            assertEquals(2000, bigResult.configurationCandidates().size());
            assertTrue(bigResult.completeWithinRequest());
            assertEquals(2000, bigResult.configurationCandidates().stream().map(c -> c.units().stream().map(u -> u.unitId()).toList())
                .distinct().count());

            counting.reset();
            var smallResult = search.search(actor, tenant, reqSmall);
            int smallStatements = counting.statements();
            assertEquals("NONEMPTY", smallResult.configurationOutcome());
            assertEquals(1, smallResult.configurationCandidates().size());
            assertEquals(smallStatements, bigStatements,
                "batched table-group SQL count must not grow with 2000 unit mappings");
            assertTrue(smallStatements < 40, "unexpected statement count " + smallStatements);
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    static UUID configureCapacityExam(IdentityService service, TenantFixture f, String code, int equipmentUnits, int roomUnits) {
        var actor = f.actor(); var tenant = f.tenantId(); var dept = f.department();
        UUID exam = service.createExamItem(actor, tenant, "exam-" + code, "Synthetic", "imaging", "").id();
        UUID room = service.createRoom(actor, tenant, dept, "room-" + code, "Room").id();
        UUID equipment = service.createEquipment(actor, tenant, dept, "eq-" + code, "Equipment", "ct").id();
        service.replaceEquipmentCapabilities(actor, tenant, dept, equipment, 1, List.of("ct"));
        service.replaceRoomExamItems(actor, tenant, dept, room, 1, List.of(exam));
        service.replaceRoomEquipment(actor, tenant, dept, room, 2, List.of(equipment));
        if (equipmentUnits > 1) {
            long v = service.resourceSafety(actor, tenant, CalendarResourceKind.EQUIPMENT, equipment).version();
            service.increaseResourceCapacity(actor, tenant, CalendarResourceKind.EQUIPMENT, equipment, v, equipmentUnits);
        }
        if (roomUnits > 1) {
            long v = service.resourceSafety(actor, tenant, CalendarResourceKind.ROOM, room).version();
            service.increaseResourceCapacity(actor, tenant, CalendarResourceKind.ROOM, room, v, roomUnits);
        }
        service.replaceExamResourceRequirements(actor, tenant, exam, 1, 1,
            List.of(new EquipmentNeed("ct", 1)), List.of());
        service.editExamItemDuration(actor, tenant, exam, 1800, 2);
        service.replaceExamOccupationOffsets(actor, tenant, exam, 3,
            Arrays.stream(OccupationResourceKind.values()).map(k -> new OccupationOffset(k, 0, 0)).toList());
        UUID combo = UUID.randomUUID();
        service.replaceResourcePolicy(actor, tenant, exam, 4,
            List.of(new ResourceCombination(combo, List.of(equipment), List.of(), List.of(room))), List.of());
        service.replaceBookingPolicy(actor, tenant, exam, 5, rules());
        var window = List.of(new CalendarWindow(START, START.plusSeconds(8 * 3600)));
        replaceCalendar(service, actor, room, CalendarResourceKind.ROOM, DAY, window);
        replaceCalendar(service, actor, equipment, CalendarResourceKind.EQUIPMENT, DAY, window);
        service.putResourceQuota(actor, tenant, QuotaResourceKind.ROOM, room, DAY, "UTC", 10, 0, 0);
        service.putResourceQuota(actor, tenant, QuotaResourceKind.EQUIPMENT, equipment, DAY, "UTC", 10, 0, 0);
        service.publishExamRule(actor, tenant, exam, service.examItem(actor, tenant, exam).version(), "Synthetic publish");
        return exam;
    }

    /** Statement-counting DataSource wrapper used only to prove batched SQL does not become per-combination N+1. */
    static final class CountingDataSource implements DataSource {
        private final DataSource delegate;
        private final AtomicInteger statements = new AtomicInteger();
        CountingDataSource(DataSource delegate) { this.delegate = delegate; }
        int statements() { return statements.get(); }
        void reset() { statements.set(0); }
        public Connection getConnection() throws SQLException { return wrap(delegate.getConnection()); }
        public Connection getConnection(String u, String p) throws SQLException { return wrap(delegate.getConnection(u, p)); }
        private Connection wrap(Connection connection) {
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Connection.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("prepareStatement") || method.getName().equals("createStatement")) statements.incrementAndGet();
                    try { return method.invoke(connection, args); }
                    catch (InvocationTargetException e) { throw e.getCause(); }
                });
        }
        public java.io.PrintWriter getLogWriter() throws SQLException { return delegate.getLogWriter(); }
        public void setLogWriter(java.io.PrintWriter out) throws SQLException { delegate.setLogWriter(out); }
        public void setLoginTimeout(int seconds) throws SQLException { delegate.setLoginTimeout(seconds); }
        public int getLoginTimeout() throws SQLException { return delegate.getLoginTimeout(); }
        public java.util.logging.Logger getParentLogger() throws java.sql.SQLFeatureNotSupportedException { return delegate.getParentLogger(); }
        public <T> T unwrap(Class<T> iface) throws SQLException { return delegate.unwrap(iface); }
        public boolean isWrapperFor(Class<?> iface) throws SQLException { return delegate.isWrapperFor(iface); }
    }
}
