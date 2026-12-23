package org.hydrogen.domain.conferences;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceAccessDeniedException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceConflictException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceValidationException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConflictKind;
import org.hydrogen.domain.conferences.ConferenceModels.BookSlotRequest;
import org.hydrogen.domain.conferences.ConferenceModels.BookingView;
import org.hydrogen.domain.conferences.ConferenceModels.BreakInterval;
import org.hydrogen.domain.conferences.ConferenceModels.BulkSlotGenerateRequest;
import org.hydrogen.domain.conferences.ConferenceModels.BulkSlotGenerateResult;
import org.hydrogen.domain.conferences.ConferenceModels.ConferenceEvent;
import org.hydrogen.domain.conferences.ConferenceModels.CreateEventRequest;
import org.hydrogen.domain.conferences.ConferenceModels.InterpreterQueueItem;
import org.hydrogen.domain.conferences.ConferenceModels.PortalConferenceScheduleView;
import org.hydrogen.domain.conferences.ConferenceModels.PortalSlotOption;
import org.hydrogen.domain.conferences.ConferenceModels.TeacherSlotView;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server 2022 integration and concurrency tests for Parent-Teacher Conference Self-Scheduling
 * ({@code T2-02}, {@code V086}):
 * <ul>
 *   <li>{@code V086} schema invariants (3 tables, exact numerics, zero CASCADE/SET NULL, zero RLS,
 *       filtered unique active-booking indexes, dual-seeded permissions {@code 2950–2970}, explicit
 *       {@code sis_query} DENY on all 3 tables with SQL error 229, and set-based {@code dbo.record_changes}
 *       triggers capturing {@code actor_user_id});</li>
 *   <li>Bulk recurring slot generation with lunch-break exclusion and idempotent duplicate skipping;</li>
 *   <li>Multi-threaded {@link CyclicBarrier} race (N=6 guardians racing for the same slot -> strictly 1
 *       {@code confirmed} row and 5 clean conflict rejections);</li>
 *   <li>Sibling time-overlap guard (direct overlap, {@code min_sibling_buffer_minutes} boundary, and
 *       concurrent same-family race) while permitting non-overlapping slots;</li>
 *   <li>Auto EL interpreter inheritance ({@code dbo.guardians.interpreter_needed = 1},
 *       {@code preferred_language = 'es'}) into {@code interpreter_status = 'requested'}, plus assignment
 *       and confirmation workflow;</li>
 *   <li>Outreach reminder scheduling ({@code dbo.outreach_broadcasts} + {@code dbo.outreach_deliveries})
 *       on booking confirmation and broadcast cancellation on booking cancellation;</li>
 *   <li>RFC 5545 {@link ConferenceIcsExporter} single-booking and combined family itinerary output.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConferenceBookingConcurrencyTest {

    private static final int SQL_PERMISSION_DENIED = 229;
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(15);
    private static final SisQueryRunner SIS_QUERY = new SisQueryRunner();

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static ConferenceAccessService accessService;
    private static ConferenceSlotService slotService;
    private static ConferenceBookingService bookingService;
    private static ConferenceIcsExporter icsExporter;

    private static long schoolA;
    private static long yearId;
    private static long termId;

    private static long districtAdmin;
    private static long schoolAdmin;
    private static long counselor;
    private static long teacher1;
    private static long teacher2;

    private static long sectionT1;
    private static long sectionT2;

    // 6 independent guardian families for the N=6 slot-contention barrier test.
    private static final long[] RACE_GUARDIAN_USERS = new long[6];
    private static final long[] RACE_GUARDIANS = new long[6];
    private static final long[] RACE_STUDENTS = new long[6];

    // Multi-child family (EL Spanish interpreter needed by default) for sibling overlap, interpreter & outreach tests.
    private static long elGuardianUser;
    private static long elGuardianId;
    private static long sibling1;
    private static long sibling2;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("conf_conc");
        tenant = new TenantDescriptor(
                "conf-conc",
                "Conference Concurrency District",
                Set.of("conf-conc.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(16);
        jdbc = JdbcClient.create(ds);

        accessService = new ConferenceAccessService();
        slotService = new ConferenceSlotService(accessService);
        bookingService = new ConferenceBookingService(accessService, new AppLockService());
        icsExporter = new ConferenceIcsExporter();

        LocalDate today = LocalDate.now();
        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'conf-conc', N'Conference Concurrency District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Oakridge Elementary', N'08201')");
        yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                + today.minusMonths(2) + "', '" + today.plusMonths(8) + "', 1)");
        termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearId + ", N'Fall Term', '" + today.minusMonths(2) + "', '" + today.plusMonths(4) + "')");

        districtAdmin = userWithRole("dadmin@conf.test", "District Admin", "district_admin", null);
        schoolAdmin = userWithRole("sadmin@conf.test", "Principal Carter", "school_admin", schoolA);
        counselor = userWithRole("counselor@conf.test", "Counselor Diaz", "counselor", schoolA);
        teacher1 = userWithRole("teacher1@conf.test", "Ms. Harper", "teacher", schoolA);
        teacher2 = userWithRole("teacher2@conf.test", "Mr. Okafor", "teacher", schoolA);

        long courseMath = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'MATH5', N'Grade 5 Math', 1.00)");
        long courseSci = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'SCI4', N'Grade 4 Science', 1.00)");

        sectionT1 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + courseMath + ", N'01', N'Room 101', 1)");
        sectionT2 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + courseSci + ", N'01', N'Room 204', 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionT1, teacher1).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionT2, teacher2).update();

        // Seed 6 independent guardian families, each with a child enrolled in teacher1's section.
        for (int i = 0; i < 6; i++) {
            int num = i + 1;
            String email = "race-parent-" + num + "@conf.test";
            long gUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                    + email + "', N'Race Parent " + num + "', N'active')");
            long gId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language, interpreter_needed) VALUES ("
                    + gUser + ", N'Parent" + num + "', N'Family" + num + "', N'" + email
                    + "', N'+1734555010" + num + "', N'en', 0)");
            long sId = studentAt(
                    schoolA, yearId, "CONF-R" + num, "997010010" + num,
                    "Child" + num, "Family" + num, today.minusYears(10));
            jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) VALUES (?, ?, N'Parent', 1, 1)")
                    .params(sId, gId).update();
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                    .params(sId, sectionT1, java.sql.Date.valueOf(today.minusMonths(1))).update();

            RACE_GUARDIAN_USERS[i] = gUser;
            RACE_GUARDIANS[i] = gId;
            RACE_STUDENTS[i] = sId;
        }

        // Seed Spanish-speaking EL family with two siblings: sibling1 in teacher1's class, sibling2 in teacher2's class.
        elGuardianUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'elena.morales@conf.test', N'Elena Morales', N'active')");
        elGuardianId = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language, interpreter_needed) VALUES ("
                        + elGuardianUser + ", N'Elena', N'Morales', N'elena.morales@conf.test', N'+17345550199', N'es', 1)");
        sibling1 = studentAt(
                schoolA, yearId, "CONF-S1", "9970100201", "Sofia", "Morales", today.minusYears(11));
        sibling2 = studentAt(
                schoolA, yearId, "CONF-S2", "9970100202", "Mateo", "Morales", today.minusYears(9));
        for (long sid : new long[] {sibling1, sibling2}) {
            jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) VALUES (?, ?, N'Mother', 1, 1)")
                    .params(sid, elGuardianId).update();
        }
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(sibling1, sectionT1, java.sql.Date.valueOf(today.minusMonths(1))).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(sibling2, sectionT2, java.sql.Date.valueOf(today.minusMonths(1))).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    @Order(1)
    void v086SchemaPermissionsSisQueryDenyAndRecordChangesTriggers() throws SQLException {
        List<String> expectedTables = List.of(
                "conference_events",
                "conference_teacher_slots",
                "conference_bookings");

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            // 1. All 3 V086 base tables exist.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.tables
                    WHERE schema_id = SCHEMA_ID(N'dbo')
                      AND name IN (
                          N'conference_events',
                          N'conference_teacher_slots',
                          N'conference_bookings'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(3);
            }

            // 2. Exact numeric types only (zero FLOAT/REAL).
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS c
                    JOIN sys.types AS t ON t.user_type_id = c.user_type_id
                    WHERE c.object_id IN (
                        OBJECT_ID(N'dbo.conference_events'),
                        OBJECT_ID(N'dbo.conference_teacher_slots'),
                        OBJECT_ID(N'dbo.conference_bookings')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 3. Zero ON DELETE CASCADE / SET NULL on any FK.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.conference_events'),
                        OBJECT_ID(N'dbo.conference_teacher_slots'),
                        OBJECT_ID(N'dbo.conference_bookings')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 4. Zero RLS security policies.
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sys.security_policies")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 5. Filtered unique indexes guarding active slots & student bookings exist.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.indexes
                    WHERE object_id = OBJECT_ID(N'dbo.conference_bookings')
                      AND is_unique = 1
                      AND has_filter = 1
                      AND name IN (
                          N'ux_conference_bookings_active_slot',
                          N'ux_conference_bookings_active_student_slot'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(2);
            }

            // 6. Explicit DENY for SELECT, INSERT, UPDATE, DELETE to sis_query on all 3 tables.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.database_permissions AS dp
                    JOIN sys.database_principals AS pr ON pr.principal_id = dp.grantee_principal_id
                    WHERE pr.name = N'sis_query'
                      AND dp.state = 'D'
                      AND dp.permission_name IN (N'SELECT', N'INSERT', N'UPDATE', N'DELETE')
                      AND dp.major_id IN (
                          OBJECT_ID(N'dbo.conference_events'),
                          OBJECT_ID(N'dbo.conference_teacher_slots'),
                          OBJECT_ID(N'dbo.conference_bookings')
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(12);
            }
        }

        // 7. Module flag + dual-seeded permissions (sort_order 2950, 2960, 2970).
        assertThat(accessService.isModuleEnabled(ds)).isTrue();
        record PermExpectation(String key, int sortOrder) {}
        List<PermExpectation> expectedPerms = List.of(
                new PermExpectation("conferences.view", 2950),
                new PermExpectation("conferences.manage", 2960),
                new PermExpectation("conferences.interpreter_queue", 2970));
        for (PermExpectation pe : expectedPerms) {
            Integer sortOrder = jdbc.sql("SELECT sort_order FROM dbo.permissions WHERE permission_key = ?")
                    .param(pe.key()).query(Integer.class).optional().orElse(null);
            int rolePermCount = jdbc.sql("SELECT COUNT(*) FROM dbo.role_permissions WHERE permission_key = ?")
                    .param(pe.key()).query(Integer.class).single();
            assertThat(sortOrder).as("dbo.permissions sort_order for %s", pe.key()).isEqualTo(pe.sortOrder());
            assertThat(rolePermCount).as("dbo.role_permissions dual-seeded for %s", pe.key()).isGreaterThanOrEqualTo(3);
        }

        // 8. Live sis_query execution is DENIED with SQL Server error 229 on all 3 tables.
        for (String table : expectedTables) {
            SisQueryException denied = catchThrowableOfType(
                    () -> SIS_QUERY.queryAsUser(tenant, districtAdmin, "SELECT TOP (1) * FROM dbo." + table, QUERY_TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on dbo.%s", table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL 229 on dbo.%s", table).isEqualTo(SQL_PERMISSION_DENIED);
        }

        // 9. Mutate all 3 tables through domain services and verify dbo.record_changes triggers fire with actor_user_id.
        LocalDate eventDay = LocalDate.now().plusDays(14);
        ConferenceEvent ev = slotService.createEvent(ds, schoolAdmin, new CreateEventRequest(
                schoolA, yearId, termId,
                "Audit Trigger Verification Event",
                "Verify set-based record_changes triggers",
                eventDay, eventDay, null, null, 15, 0, true, 0, "draft"));
        slotService.transitionEventStatus(ds, schoolAdmin, ev.id(), "open");

        BulkSlotGenerateResult generated = slotService.generateSlots(ds, schoolAdmin, new BulkSlotGenerateRequest(
                ev.id(), teacher1, eventDay, eventDay,
                LocalTime.of(15, 0), LocalTime.of(15, 30), 15,
                List.of(), "Room 101", "in_person", null, false));
        assertThat(generated.createdCount()).isEqualTo(2);
        long slotId = generated.createdSlots().getFirst().slotId();
        slotService.blockSlot(ds, teacher1, slotId);
        slotService.unblockSlot(ds, teacher1, slotId);

        BookingView booked = bookingService.bookSlot(ds, RACE_GUARDIAN_USERS[0], new BookSlotRequest(
                slotId, RACE_STUDENTS[0], "in_person", null, null, "Looking forward to meeting"));
        bookingService.updateCheckinStatus(ds, teacher1, booked.id(), "checked_in");
        bookingService.cancelBooking(ds, RACE_GUARDIAN_USERS[0], booked.id());

        try (Connection conn = ds.getConnection()) {
            assertAuditPresent(conn, "conference_events", ev.id(), schoolAdmin);
            assertAuditPresent(conn, "conference_teacher_slots", slotId, schoolAdmin);
            assertAuditPresent(conn, "conference_teacher_slots", slotId, teacher1);
            assertAuditPresent(conn, "conference_bookings", booked.id(), RACE_GUARDIAN_USERS[0]);
            assertAuditPresent(conn, "conference_bookings", booked.id(), teacher1);
        }

        // 10. Fail-closed kill switch when dbo.district_modules('conferences') = 0.
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'conferences'").update();
        try {
            assertThat(accessService.isModuleEnabled(ds)).isFalse();
            assertThatThrownBy(() -> slotService.listEventsForSchool(ds, schoolAdmin, schoolA))
                    .isInstanceOf(ConferenceAccessDeniedException.class);
            assertThatThrownBy(() -> bookingService.loadPortalSchedule(ds, RACE_GUARDIAN_USERS[0], null))
                    .isInstanceOf(ConferenceAccessDeniedException.class);
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'conferences'").update();
        }
    }

    @Test
    @Order(2)
    void bulkSlotGenerationSkipsLunchBreakAndDuplicateSlotsIdempotently() {
        LocalDate confDay = LocalDate.now().plusDays(16);
        ConferenceEvent event = slotService.createEvent(ds, schoolAdmin, new CreateEventRequest(
                schoolA, yearId, termId,
                "Fall Conferences - Break Exclusion",
                "15-minute slots with lunch break excluded",
                confDay, confDay, null, null, 15, 0, true, 24, "open"));

        // Non-https virtual URL is rejected by domain validation.
        assertThatThrownBy(() -> slotService.generateSlots(ds, schoolAdmin, new BulkSlotGenerateRequest(
                event.id(), teacher1, confDay, confDay,
                LocalTime.of(11, 0), LocalTime.of(12, 0), 15,
                List.of(), "Room 101", "hybrid", "http://insecure.example/meet", false)))
                .isInstanceOf(ConferenceValidationException.class);

        // 11:00–14:00 at 15-min intervals excluding 12:00–13:00 lunch break -> 4 morning + 4 afternoon = 8 slots.
        BulkSlotGenerateResult firstRun = slotService.generateSlots(ds, schoolAdmin, new BulkSlotGenerateRequest(
                event.id(), teacher1, confDay, confDay,
                LocalTime.of(11, 0), LocalTime.of(14, 0), 15,
                List.of(BreakInterval.parse("12:00", "13:00")),
                "Room 101", "hybrid", "https://meet.example.edu/harper-101", false));

        assertThat(firstRun.createdCount()).isEqualTo(8);
        assertThat(firstRun.skippedExistingCount()).isZero();
        assertThat(firstRun.createdSlots()).hasSize(8);

        ZoneId zone = slotService.districtZone();
        List<LocalTime> startTimes = firstRun.createdSlots().stream()
                .map(s -> s.startsAt().atZone(zone).toLocalTime())
                .toList();
        assertThat(startTimes).containsExactly(
                LocalTime.of(11, 0), LocalTime.of(11, 15), LocalTime.of(11, 30), LocalTime.of(11, 45),
                LocalTime.of(13, 0), LocalTime.of(13, 15), LocalTime.of(13, 30), LocalTime.of(13, 45));
        // Confirm zero slots overlap [12:00, 13:00).
        for (TeacherSlotView slot : firstRun.createdSlots()) {
            LocalTime sLocal = slot.startsAt().atZone(zone).toLocalTime();
            LocalTime eLocal = slot.endsAt().atZone(zone).toLocalTime();
            boolean overlapsLunch = sLocal.isBefore(LocalTime.of(13, 0)) && eLocal.isAfter(LocalTime.of(12, 0));
            assertThat(overlapsLunch).as("slot %s–%s skips lunch break", sLocal, eLocal).isFalse();
            assertThat(slot.virtualMeetingUrl()).isEqualTo("https://meet.example.edu/harper-101");
        }

        // Re-running generation over 11:00–14:30 skips the 8 existing slots and adds only the 2 new ones (14:00, 14:15).
        BulkSlotGenerateResult secondRun = slotService.generateSlots(ds, schoolAdmin, new BulkSlotGenerateRequest(
                event.id(), teacher1, confDay, confDay,
                LocalTime.of(11, 0), LocalTime.of(14, 30), 15,
                List.of(BreakInterval.parse("12:00", "13:00")),
                "Room 101", "hybrid", "https://meet.example.edu/harper-101", false));
        assertThat(secondRun.createdCount()).isEqualTo(2);
        assertThat(secondRun.skippedExistingCount()).isEqualTo(8);
    }

    @Test
    @Order(3)
    void sixConcurrentGuardianThreadsRacingSameSlotProduceExactlyOneConfirmedAndFiveConflicts() throws Exception {
        LocalDate raceDay = LocalDate.now().plusDays(18);
        ConferenceEvent event = slotService.createEvent(ds, schoolAdmin, new CreateEventRequest(
                schoolA, yearId, termId,
                "Concurrency Race Event",
                "Six guardians race for one slot",
                raceDay, raceDay, null, null, 15, 0, false, 0, "open"));

        BulkSlotGenerateResult slots = slotService.generateSlots(ds, schoolAdmin, new BulkSlotGenerateRequest(
                event.id(), teacher1, raceDay, raceDay,
                LocalTime.of(16, 0), LocalTime.of(16, 15), 15,
                List.of(), "Room 101", "in_person", null, false));
        assertThat(slots.createdCount()).isEqualTo(1);
        long contestedSlotId = slots.createdSlots().getFirst().slotId();

        final int threads = 6;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<BookingView> winners = new ArrayList<>();
        List<Throwable> unexpectedErrors = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                Callable<Void> task = () -> {
                    barrier.await(15, TimeUnit.SECONDS);
                    try {
                        BookingView booked = bookingService.bookSlot(
                                ds,
                                RACE_GUARDIAN_USERS[idx],
                                new BookSlotRequest(
                                        contestedSlotId, RACE_STUDENTS[idx], "in_person",
                                        null, null, "Thread " + idx));
                        synchronized (winners) {
                            winners.add(booked);
                        }
                        successes.incrementAndGet();
                    } catch (ConferenceConflictException ex) {
                        assertThat(ex.kind()).isIn(ConflictKind.SLOT_ALREADY_BOOKED, ConflictKind.LOCK_CONTENTION);
                        conflicts.incrementAndGet();
                    } catch (Throwable t) {
                        synchronized (unexpectedErrors) {
                            unexpectedErrors.add(t);
                        }
                    }
                    return null;
                };
                futures.add(pool.submit(task));
            }
            for (Future<Void> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }

        assertThat(unexpectedErrors).as("No unexpected exceptions during concurrent race").isEmpty();
        assertThat(successes.get()).as("Exactly 1 winner").isEqualTo(1);
        assertThat(conflicts.get()).as("Exactly 5 clean conflict rejections").isEqualTo(5);
        assertThat(winners).hasSize(1);
        assertThat(winners.getFirst().status()).isEqualTo("confirmed");

        int confirmedInDb = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.conference_bookings
                WHERE slot_id = ?
                  AND status = N'confirmed'
                """).param(contestedSlotId).query(Integer.class).single();
        assertThat(confirmedInDb).isEqualTo(1);

        // Clean up by cancelling the winner so subsequent tests start cleanly.
        bookingService.cancelBooking(ds, schoolAdmin, winners.getFirst().id());
    }

    @Test
    @Order(4)
    void siblingOverlapGuardEnforcesDirectAndBufferConflictsAndAllowsNonOverlappingSlots() throws Exception {
        LocalDate sibDay = LocalDate.now().plusDays(20);
        // Configure 10-minute sibling transition buffer.
        ConferenceEvent event = slotService.createEvent(ds, schoolAdmin, new CreateEventRequest(
                schoolA, yearId, termId,
                "Sibling Buffer Event",
                "10-minute hallway transition buffer between sibling conferences",
                sibDay, sibDay, null, null, 15, 10, true, 0, "open"));

        // Teacher 1 (sibling1): 15:00–15:15, 15:15–15:30, 15:30–15:45, 15:45–16:00.
        List<TeacherSlotView> t1Slots = slotService.generateSlots(ds, schoolAdmin, new BulkSlotGenerateRequest(
                event.id(), teacher1, sibDay, sibDay,
                LocalTime.of(15, 0), LocalTime.of(16, 0), 15,
                List.of(), "Room 101", "in_person", null, false)).createdSlots();

        // Teacher 2 (sibling2): 15:00–15:15 (direct overlap), 15:15–15:30 (within 10-min buffer of 15:00–15:15),
        // 15:30–15:45 (15 min gap >= 10-min buffer -> allowed!), 15:45–16:00.
        List<TeacherSlotView> t2Slots = slotService.generateSlots(ds, schoolAdmin, new BulkSlotGenerateRequest(
                event.id(), teacher2, sibDay, sibDay,
                LocalTime.of(15, 0), LocalTime.of(16, 0), 15,
                List.of(), "Room 204", "in_person", null, false)).createdSlots();

        long t1At1500 = t1Slots.get(0).slotId();
        long t2At1500 = t2Slots.get(0).slotId();
        long t2At1515 = t2Slots.get(1).slotId();
        long t2At1530 = t2Slots.get(2).slotId();

        // Book sibling1 at 15:00–15:15 with teacher1.
        BookingView sib1Booking = bookingService.bookSlot(ds, elGuardianUser, new BookSlotRequest(
                t1At1500, sibling1, "in_person", null, null, null));
        assertThat(sib1Booking.status()).isEqualTo("confirmed");

        // Direct overlap: sibling2 at 15:00–15:15 with teacher2 is REJECTED with SIBLING_TIME_OVERLAP.
        ConferenceConflictException directConflict = catchThrowableOfType(
                () -> bookingService.bookSlot(ds, elGuardianUser, new BookSlotRequest(
                        t2At1500, sibling2, "in_person", null, null, null)),
                ConferenceConflictException.class);
        assertThat(directConflict).isNotNull();
        assertThat(directConflict.kind()).isEqualTo(ConflictKind.SIBLING_TIME_OVERLAP);
        assertThat(directConflict.conflictingBookingId()).isEqualTo(sib1Booking.id());

        // Buffer overlap: sibling2 at 15:15–15:30 is within 10-min buffer of 15:00–15:15 -> REJECTED!
        ConferenceConflictException bufferConflict = catchThrowableOfType(
                () -> bookingService.bookSlot(ds, elGuardianUser, new BookSlotRequest(
                        t2At1515, sibling2, "in_person", null, null, null)),
                ConferenceConflictException.class);
        assertThat(bufferConflict).isNotNull();
        assertThat(bufferConflict.kind()).isEqualTo(ConflictKind.SIBLING_TIME_OVERLAP);

        // Portal schedule marks both 15:00 and 15:15 for teacher2 as sibling_conflict and 15:30 as available.
        PortalConferenceScheduleView portal = bookingService.loadPortalSchedule(ds, elGuardianUser, event.id());
        PortalSlotOption portalT2At1500 = findSlot(portal, t2At1500);
        PortalSlotOption portalT2At1515 = findSlot(portal, t2At1515);
        PortalSlotOption portalT2At1530 = findSlot(portal, t2At1530);
        assertThat(portalT2At1500.isSiblingConflict()).isTrue();
        assertThat(portalT2At1515.isSiblingConflict()).isTrue();
        assertThat(portalT2At1530.isAvailable()).isTrue();

        // Non-overlapping slot outside the 10-min buffer (15:30–15:45) succeeds!
        BookingView sib2Booking = bookingService.bookSlot(ds, elGuardianUser, new BookSlotRequest(
                t2At1530, sibling2, "in_person", null, null, null));
        assertThat(sib2Booking.status()).isEqualTo("confirmed");

        // Concurrent same-family sibling overlap race on 15:45–16:00 (teacher1 vs teacher2):
        // Guardian's AppLock serializes the two requests so strictly 1 succeeds and 1 gets SIBLING_TIME_OVERLAP.
        long t1At1545 = t1Slots.get(3).slotId();
        long t2At1545 = t2Slots.get(3).slotId();
        // Cancel earlier 15:30 so 15:45 is not buffered against 15:30!
        bookingService.cancelBooking(ds, elGuardianUser, sib2Booking.id());

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger sibWins = new AtomicInteger();
        AtomicInteger sibOverlaps = new AtomicInteger();
        List<BookingView> raceWinners = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Void> f1 = pool.submit(() -> {
                ready.countDown();
                assertThat(go.await(15, TimeUnit.SECONDS)).isTrue();
                try {
                    BookingView b = bookingService.bookSlot(ds, elGuardianUser, new BookSlotRequest(
                            t1At1545, sibling1, "in_person", null, null, null));
                    synchronized (raceWinners) {
                        raceWinners.add(b);
                    }
                    sibWins.incrementAndGet();
                } catch (ConferenceConflictException ex) {
                    assertThat(ex.kind()).isEqualTo(ConflictKind.SIBLING_TIME_OVERLAP);
                    sibOverlaps.incrementAndGet();
                }
                return null;
            });
            Future<Void> f2 = pool.submit(() -> {
                ready.countDown();
                assertThat(go.await(15, TimeUnit.SECONDS)).isTrue();
                try {
                    BookingView b = bookingService.bookSlot(ds, elGuardianUser, new BookSlotRequest(
                            t2At1545, sibling2, "in_person", null, null, null));
                    synchronized (raceWinners) {
                        raceWinners.add(b);
                    }
                    sibWins.incrementAndGet();
                } catch (ConferenceConflictException ex) {
                    assertThat(ex.kind()).isEqualTo(ConflictKind.SIBLING_TIME_OVERLAP);
                    sibOverlaps.incrementAndGet();
                }
                return null;
            });
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            f1.get(30, TimeUnit.SECONDS);
            f2.get(30, TimeUnit.SECONDS);
        }

        assertThat(sibWins.get()).isEqualTo(1);
        assertThat(sibOverlaps.get()).isEqualTo(1);

        // Clean up bookings so later tests have a clean family calendar.
        bookingService.cancelBooking(ds, elGuardianUser, sib1Booking.id());
        for (BookingView rw : raceWinners) {
            bookingService.cancelBooking(ds, elGuardianUser, rw.id());
        }
    }

    @Test
    @Order(5)
    void elInterpreterInheritanceOutreachReminderLifecycleAndRfc5545IcsExport() {
        LocalDate confDay = LocalDate.now().plusDays(25);
        ConferenceEvent event = slotService.createEvent(ds, schoolAdmin, new CreateEventRequest(
                schoolA, yearId, termId,
                "Spring Family Conferences",
                "Includes EL interpreter scheduling and 24-hour reminders",
                confDay, confDay, null, null, 20, 0, true, 24, "open"));

        List<TeacherSlotView> t1Slots = slotService.generateSlots(ds, schoolAdmin, new BulkSlotGenerateRequest(
                event.id(), teacher1, confDay, confDay,
                LocalTime.of(14, 0), LocalTime.of(14, 40), 20,
                List.of(), "Room 101", "hybrid", "https://meet.example.edu/harper", false)).createdSlots();
        List<TeacherSlotView> t2Slots = slotService.generateSlots(ds, schoolAdmin, new BulkSlotGenerateRequest(
                event.id(), teacher2, confDay, confDay,
                LocalTime.of(15, 0), LocalTime.of(15, 20), 20,
                List.of(), "Room 204", "in_person", null, false)).createdSlots();

        // 1. Auto EL interpreter inheritance: elGuardian has interpreter_needed = 1, preferred_language = 'es'.
        // Passing null overrides auto-inherits both and queues interpreter_status = 'requested'.
        BookingView booking1 = bookingService.bookSlot(ds, elGuardianUser, new BookSlotRequest(
                t1Slots.get(0).slotId(), sibling1, "virtual", null, null, "Prefer afternoon updates"));

        assertThat(booking1.interpreterNeeded()).isTrue();
        assertThat(booking1.interpreterLanguage()).isEqualTo("es");
        assertThat(booking1.interpreterStatus()).isEqualTo("requested");
        assertThat(booking1.meetingMode()).isEqualTo("virtual");
        assertThat(booking1.virtualMeetingUrl()).isEqualTo("https://meet.example.edu/harper");
        assertThat(booking1.reminderBroadcastId()).isNotNull().isPositive();

        // 2. Verify Outreach reminder broadcast & deliveries queued for both email and SMS at starts_at - 24h.
        Long broadcastId = booking1.reminderBroadcastId();
        record BroadcastRow(String status, Instant scheduledFor, String title) {}
        BroadcastRow broadcast = jdbc.sql("""
                SELECT status, scheduled_for, title
                FROM dbo.outreach_broadcasts
                WHERE id = ?
                """).param(broadcastId)
                .query((rs, n) -> new BroadcastRow(
                        rs.getString("status"),
                        ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("scheduled_for")),
                        rs.getString("title")))
                .single();
        assertThat(broadcast.status()).isEqualTo("scheduled");
        assertThat(broadcast.scheduledFor()).isEqualTo(booking1.startsAt().minus(Duration.ofHours(24)));
        assertThat(broadcast.title()).contains("Spring Family Conferences");

        List<String> deliveryChannelsAndStatus = jdbc.sql("""
                SELECT channel + N':' + status
                FROM dbo.outreach_deliveries
                WHERE broadcast_id = ? AND student_id = ? AND guardian_id = ?
                ORDER BY channel ASC
                """).params(broadcastId, sibling1, elGuardianId).query(String.class).list();
        assertThat(deliveryChannelsAndStatus).containsExactly("email:queued", "sms:queued");

        // 3. Interpreter queue lists booking1; counselor assigns and confirms an interpreter.
        // Teacher without conferences.interpreter_queue is denied.
        assertThatThrownBy(() -> bookingService.listInterpreterQueue(ds, teacher1, schoolA, event.id()))
                .isInstanceOf(ConferenceAccessDeniedException.class);

        List<InterpreterQueueItem> queue = bookingService.listInterpreterQueue(ds, counselor, schoolA, event.id());
        assertThat(queue).hasSize(1);
        assertThat(queue.getFirst().bookingId()).isEqualTo(booking1.id());
        assertThat(queue.getFirst().interpreterLanguage()).isEqualTo("es");
        assertThat(queue.getFirst().interpreterStatus()).isEqualTo("requested");

        BookingView assigned = bookingService.assignInterpreter(ds, counselor, booking1.id(), "Rosa Delgado");
        assertThat(assigned.interpreterStatus()).isEqualTo("assigned");
        assertThat(assigned.interpreterAssignedTo()).isEqualTo("Rosa Delgado");

        BookingView confirmed = bookingService.confirmInterpreter(ds, counselor, booking1.id(), null);
        assertThat(confirmed.interpreterStatus()).isEqualTo("confirmed");
        assertThat(confirmed.interpreterAssignedTo()).isEqualTo("Rosa Delgado");

        // 4. Guardian can explicitly toggle off interpreter on a second sibling booking.
        BookingView booking2 = bookingService.bookSlot(ds, elGuardianUser, new BookSlotRequest(
                t2Slots.get(0).slotId(), sibling2, "in_person", false, null, null));
        assertThat(booking2.interpreterNeeded()).isFalse();
        assertThat(booking2.interpreterStatus()).isEqualTo("not_needed");
        assertThat(booking2.reminderBroadcastId()).isNotNull().isPositive();

        // 5. ConferenceIcsExporter produces valid RFC 5545 VCALENDAR / VEVENT output.
        String singleIcs = icsExporter.exportBooking(confirmed);
        assertThat(singleIcs)
                .startsWith("BEGIN:VCALENDAR\r\n")
                .contains("VERSION:2.0\r\n")
                .contains("PRODID:" + ConferenceIcsExporter.PRODID + "\r\n")
                .contains("BEGIN:VEVENT\r\n")
                .contains("UID:conference-booking-" + confirmed.id() + "@hydrogen-sis.local\r\n")
                .contains("DTSTART:" + ConferenceIcsExporter.formatUtc(confirmed.startsAt()) + "\r\n")
                .contains("DTEND:" + ConferenceIcsExporter.formatUtc(confirmed.endsAt()) + "\r\n")
                .contains("SUMMARY:Conference: Sofia Morales with Ms. Harper\r\n")
                .contains("URL:https://meet.example.edu/harper\r\n")
                .contains("STATUS:CONFIRMED\r\n")
                .contains("END:VEVENT\r\n")
                .endsWith("END:VCALENDAR\r\n");

        String itineraryIcs = icsExporter.exportFamilyItinerary(List.of(confirmed, booking2));
        assertThat(countOccurrences(itineraryIcs, "BEGIN:VEVENT\r\n")).isEqualTo(2);
        assertThat(countOccurrences(itineraryIcs, "END:VEVENT\r\n")).isEqualTo(2);
        assertThat(itineraryIcs)
                .contains("UID:conference-booking-" + confirmed.id() + "@hydrogen-sis.local\r\n")
                .contains("UID:conference-booking-" + booking2.id() + "@hydrogen-sis.local\r\n");

        // 6. Cancelling booking1 cancels the pending scheduled Outreach broadcast and immediately frees the slot.
        BookingView cancelled = bookingService.cancelBooking(ds, elGuardianUser, booking1.id());
        assertThat(cancelled.status()).isEqualTo("cancelled");
        assertThat(cancelled.cancelledAt()).isNotNull();

        String broadcastStatusAfterCancel = jdbc.sql("SELECT status FROM dbo.outreach_broadcasts WHERE id = ?")
                .param(broadcastId).query(String.class).single();
        assertThat(broadcastStatusAfterCancel).isEqualTo("cancelled");

        // Another family can immediately book the freed slot.
        BookingView rebooked = bookingService.bookSlot(ds, RACE_GUARDIAN_USERS[1], new BookSlotRequest(
                t1Slots.get(0).slotId(), RACE_STUDENTS[1], "in_person", null, null, null));
        assertThat(rebooked.status()).isEqualTo("confirmed");
    }

    // ---- Helpers -------------------------------------------------------------------------------------------

    private static PortalSlotOption findSlot(PortalConferenceScheduleView view, long slotId) {
        return view.slots().stream()
                .filter(s -> s.slotId() == slotId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected slot " + slotId + " in portal schedule"));
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static void assertAuditPresent(Connection conn, String tableName, long recordId, long expectedActor)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.record_changes
                WHERE table_name = ? AND record_id = ? AND actor_user_id = ?
                """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, expectedActor);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1))
                        .as("record_changes rows for %s#%d by actor %d", tableName, recordId, expectedActor)
                        .isGreaterThanOrEqualTo(1);
            }
        }
    }

    private static int sqlErrorCode(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx) {
                return sqlEx.getErrorCode();
            }
            cur = cur.getCause();
        }
        return -1;
    }

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long studentAt(
            long schoolId, long yearId, String sisId, String uic, String first, String last, LocalDate birthDate) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                        + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                        + first + "', N'" + last + "', '" + birthDate + "', N'5', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary)
                VALUES (?, ?, ?, N'5', ?, N'active', 1)
                """).params(sid, schoolId, yearId, java.sql.Date.valueOf(LocalDate.now().minusMonths(2))).update();
        return sid;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
