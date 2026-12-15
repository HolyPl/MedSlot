package com.medslot.infrastructure.availability;

import com.medslot.domain.availability.ExactAvailability;
import com.medslot.domain.availability.OffsetAvailability;
import com.medslot.domain.availability.OffsetAvailability.Requirement;
import com.medslot.domain.availability.OffsetAvailability.StartRange;
import com.medslot.domain.availability.SingleExamTimeVerifier;
import com.medslot.domain.availability.CombinationAvailability.Combination;
import com.medslot.domain.availability.PatientCombinationAvailability.Patient;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.AvailabilitySnapshot.ResourceKey;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import java.time.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

class AvailabilitySnapshotDifferentialIT {
    static final Instant BASE = Instant.parse("2030-01-15T00:00:00Z");
    static final long HORIZON_US = Duration.ofHours(6).toNanos() / 1000;

    private static Instant at(long micros) { return BASE.plusNanos(micros * 1000); }

    private static List<long[]> disjoint(Random random, int count, long maxLenUs) {
        var result = new ArrayList<long[]>();
        long cursor = 0;
        for (int i = 0; i < count; i++) {
            long gap = random.nextBoolean() ? 0 : random.nextLong(90_000_000L);
            long start = cursor + gap;
            long len = 1 + random.nextLong(maxLenUs);
            if (start + len > HORIZON_US) break;
            result.add(new long[]{start, start + len});
            cursor = start + len;
        }
        return result;
    }

    @Test
    void fixedSeedSqlBaselineMatchesExactAvailabilityAndIndependentOffsetEndpoints() {
        var ds = DatabaseMigrations.environmentDataSource();
        var jdbc = new JdbcTemplate(ds);
        var schema = "avail_diff_" + UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/outbox").cleanDisabled(true).load().migrate();
            ds.setCurrentSchema(schema + ",public");
            var random = new Random(20261214L);
            UUID tenant = UUID.randomUUID(), department = UUID.randomUUID();
            jdbc.update("INSERT INTO tenant(id,tenant_key,name) VALUES (?,?,?)", tenant, "avail-diff", "Synthetic");
            jdbc.update("INSERT INTO department(id,tenant_id,code,name) VALUES (?,?,?,?)", department, tenant, "imaging", "Imaging");

            var equipmentRows = new ArrayList<Object[]>();
            var calendarRows = new ArrayList<Object[]>();
            var windowRows = new ArrayList<Object[]>();
            var maintenanceRows = new ArrayList<Object[]>();
            var expectedWindows = new HashMap<UUID, List<TimeInterval>>();
            var equipmentIds = new ArrayList<UUID>();
            for (int i = 0; i < 1000; i++) {
                UUID equipmentId = UUID.randomUUID();
                equipmentIds.add(equipmentId);
                equipmentRows.add(new Object[]{equipmentId, tenant, department,
                    String.format("eq-%04d", i), "Synthetic equipment", "ct"});
                UUID calendarId = UUID.randomUUID();
                calendarRows.add(new Object[]{calendarId, tenant, equipmentId, LocalDate.parse("2030-01-15"), "UTC"});
                var opens = new ArrayList<TimeInterval>();
                var blocks = new ArrayList<TimeInterval>();
                for (var range : disjoint(random, random.nextInt(4), 1_500_000_000L)) {
                    var interval = new TimeInterval(at(range[0]), at(range[1]));
                    opens.add(interval);
                    windowRows.add(new Object[]{UUID.randomUUID(), tenant, calendarId, "OPEN",
                        OffsetDateTime.ofInstant(interval.start(), ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(interval.end(), ZoneOffset.UTC)});
                }
                for (var range : disjoint(random, random.nextInt(3), 600_000_000L)) {
                    var interval = new TimeInterval(at(range[0]), at(range[1]));
                    blocks.add(interval);
                    windowRows.add(new Object[]{UUID.randomUUID(), tenant, calendarId, "BREAK",
                        OffsetDateTime.ofInstant(interval.start(), ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(interval.end(), ZoneOffset.UTC)});
                }
                for (var range : disjoint(random, random.nextInt(3), 600_000_000L)) {
                    var interval = new TimeInterval(at(range[0]), at(range[1]));
                    blocks.add(interval);
                    maintenanceRows.add(new Object[]{UUID.randomUUID(), tenant, equipmentId,
                        OffsetDateTime.ofInstant(interval.start(), ZoneOffset.UTC),
                        OffsetDateTime.ofInstant(interval.end(), ZoneOffset.UTC), "Synthetic maintenance"});
                }
                expectedWindows.put(equipmentId, new ExactAvailability().findWindows(opens, blocks, Duration.ofNanos(1)));
            }
            jdbc.batchUpdate("INSERT INTO equipment(id,tenant_id,department_id,code,name,type_code) VALUES (?,?,?,?,?,?)", equipmentRows);
            jdbc.batchUpdate("INSERT INTO resource_calendar(id,tenant_id,resource_kind,resource_id,local_date,zone_id) VALUES (?,?,'EQUIPMENT',?,?,?)", calendarRows);
            jdbc.batchUpdate("INSERT INTO resource_calendar_window(id,tenant_id,calendar_id,window_kind,starts_at,ends_at) VALUES (?,?,?,?,?,?)", windowRows);
            jdbc.batchUpdate("INSERT INTO resource_maintenance(id,tenant_id,resource_kind,resource_id,starts_at,ends_at,reason) VALUES (?,?,'EQUIPMENT',?,?,?,?)", maintenanceRows);

            var readEnd = at(HORIZON_US);
            var baseline = ConfigurationIntervalBaseline.read(jdbc, tenant, BASE, readEnd,
                equipmentIds, List.of(), List.of(), 200_000);
            assertFalse(baseline.budgetExceeded());
            for (var equipmentId : equipmentIds) {
                var key = new ResourceKey(CalendarResourceKind.EQUIPMENT, equipmentId);
                var actual = baseline.windows().getOrDefault(key, List.of());
                assertEquals(expectedWindows.get(equipmentId), actual, "SQL/Java differential for " + key);
            }

            // Bounded row limit is explicit, never a silent truncation.
            var limited = ConfigurationIntervalBaseline.read(jdbc, tenant, BASE, readEnd,
                equipmentIds, List.of(), List.of(), 5);
            assertTrue(limited.budgetExceeded());
            assertTrue(limited.observedRows() > 5);
            assertTrue(limited.windows().isEmpty());

            // Offset reference and independent verifier over endpoints using the SQL configuration windows.
            var offset = new OffsetAvailability();
            var verifier = new SingleExamTimeVerifier();
            var endpointCases = 0;
            for (int i = 0; i < equipmentIds.size(); i++) {
                var equipmentId = equipmentIds.get(i);
                var key = new ResourceKey(CalendarResourceKind.EQUIPMENT, equipmentId);
                var free = baseline.windows().getOrDefault(key, List.of());
                long durationSeconds = 60 + random.nextInt(1500);
                long before = random.nextInt(300), after = random.nextInt(300);
                long patientBefore = random.nextInt(120), patientAfter = random.nextInt(120);
                var patientWindow = new TimeInterval(at(-3_600_000_000L), at(HORIZON_US + 3_600_000_000L));
                var requirements = List.of(
                    new Requirement("PATIENT", Duration.ofSeconds(-patientBefore), Duration.ofSeconds(durationSeconds + patientAfter),
                        List.of(patientWindow)),
                    new Requirement("E", Duration.ofSeconds(-before), Duration.ofSeconds(durationSeconds + after), free));
                var ranges = offset.findStarts("C", requirements, new StartRange(patientWindow.start(), patientWindow.end())).starts();
                if (ranges.isEmpty()) continue;
                endpointCases++;
                var combination = new Combination("C", List.of("E"));
                var patient = new Patient("PATIENT", List.of());
                var byId = Map.of("E", requirements.get(1));
                var duration = Duration.ofSeconds(durationSeconds);
                for (var range : ranges) {
                    assertTrue(verifier.verify(combination, byId, patient, patientWindow, duration, range.earliest(),
                        Duration.ofSeconds(-patientBefore), duration.plusSeconds(patientAfter)).timeValid());
                    assertTrue(verifier.verify(combination, byId, patient, patientWindow, duration, range.latest(),
                        Duration.ofSeconds(-patientBefore), duration.plusSeconds(patientAfter)).timeValid());
                    assertFalse(verifier.verify(combination, byId, patient, patientWindow, duration, range.earliest().minusNanos(1000),
                        Duration.ofSeconds(-patientBefore), duration.plusSeconds(patientAfter)).timeValid());
                    assertFalse(verifier.verify(combination, byId, patient, patientWindow, duration, range.latest().plusNanos(1000),
                        Duration.ofSeconds(-patientBefore), duration.plusSeconds(patientAfter)).timeValid());
                }
            }
            assertTrue(endpointCases > 100, "expected many non-empty offset endpoint cases but got " + endpointCases);
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void explainAnalyzeBuffersForConfigurationWindowsSql() {
        var ds = DatabaseMigrations.environmentDataSource();
        var jdbc = new JdbcTemplate(ds);
        var schema = "avail_plan_" + UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(ds).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "classpath:db/outbox").cleanDisabled(true).load().migrate();
            ds.setCurrentSchema(schema + ",public");
            UUID tenant = UUID.randomUUID(), department = UUID.randomUUID(), room = UUID.randomUUID(), calendar = UUID.randomUUID();
            jdbc.update("INSERT INTO tenant(id,tenant_key,name) VALUES (?,?,?)", tenant, "avail-plan", "Synthetic");
            jdbc.update("INSERT INTO department(id,tenant_id,code,name) VALUES (?,?,?,?)", department, tenant, "imaging", "Imaging");
            jdbc.update("INSERT INTO exam_room(id,tenant_id,department_id,code,name) VALUES (?,?,?,?,?)", room, tenant, department, "room-01", "Room");
            jdbc.update("INSERT INTO resource_calendar(id,tenant_id,resource_kind,resource_id,local_date,zone_id) VALUES (?,?,'ROOM',?,?,?)",
                calendar, tenant, room, LocalDate.parse("2030-01-15"), "UTC");
            jdbc.update("INSERT INTO resource_calendar_window(id,tenant_id,calendar_id,window_kind,starts_at,ends_at) VALUES (?,?,?,'OPEN',?,?)",
                UUID.randomUUID(), tenant, calendar, OffsetDateTime.ofInstant(at(0), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(at(3_600_000_000L), ZoneOffset.UTC));
            var lines = ConfigurationIntervalBaseline.explain(jdbc, tenant, at(0), at(HORIZON_US),
                Set.of(), Set.of(), Set.of(room), 10);
            var plan = String.join("\n", lines);
            System.out.println("EXPLAIN_ANALYZE_BUFFERS_BEGIN\n" + plan + "\nEXPLAIN_ANALYZE_BUFFERS_END");
            assertTrue(plan.contains("Buffers:"));
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }
}
