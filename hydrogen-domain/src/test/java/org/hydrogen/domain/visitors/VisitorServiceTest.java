package org.hydrogen.domain.visitors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Date;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.domain.visitors.VisitorModels.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proof for V019 Front Desk visitor tracking:
 * <ul>
 *   <li>Visitor check-in / check-out, unique badge codes and the "who is in the building" roster;</li>
 *   <li>District watchlist hit (case-insensitive), silent false-positive clearance vs confirmed denial, expired
 *       entries ignored, watchlist admin scope;</li>
 *   <li>Guardian {@code no_contact} custody flag on visitor check-in and the hard block on early dismissal;</li>
 *   <li>Attendance bridge for late arrival / early dismissal (clerk source, locked marks respected);</li>
 *   <li>RBAC (teacher denied, clerk denied on the watchlist, disabled module), audit trail and {@code sis_query}
 *       isolation ({@code DENY} error 229 on base tables, scoped rows on {@code reporting.visitor_log_v}).</li>
 * </ul>
 */
class VisitorServiceTest {

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static VisitorService service;

    private static long district;
    private static long schoolA;
    private static long schoolB;
    private static long year;
    private static long districtAdmin;
    private static long schoolAdminA;
    private static long schoolAdminB;
    private static long clerkA;
    private static long teacherA;
    private static long studentA;
    private static long studentB;
    private static long ritaGuardian;
    private static long danGuardian;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("vis_domain");
        tenant = new TenantDescriptor(
                "vis-a", "Vis A", Set.of("vis-a.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        jdbc = JdbcClient.create(ds);

        service = new VisitorService(new VisitorAccessService());

        district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'vis-a', N'Vis A')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'Alder High')", "schools");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'Cedar Middle')", "schools");
        year = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        districtAdmin = userWithRole("district.admin@test", "district_admin", null);
        schoolAdminA = userWithRole("admin.a@test", "school_admin", schoolA);
        schoolAdminB = userWithRole("admin.b@test", "school_admin", schoolB);
        clerkA = userWithRole("clerk.a@test", "attendance_clerk", schoolA);
        teacherA = userWithRole("teacher.a@test", "teacher", schoolA);

        studentA = studentAt(schoolA, "V-1001", "Maya", "Solis");
        studentB = studentAt(schoolB, "V-2001", "Liam", "Brooks");

        ritaGuardian = guardianFor(studentA, "Rita", "Solis", "[\"pickup_allowed\"]");
        danGuardian = guardianFor(studentA, "Dan", "Solis", "[\"no_contact\"]");
        jdbc.sql("INSERT INTO dbo.emergency_contacts (student_id, first_name, last_name, phone_primary, can_pick_up) "
                        + "VALUES (?, N'Ellen', N'Park', N'555-0101', 1)")
                .param(studentA)
                .update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void normalCheckInIssuesUniqueBadgeCheckOutClearsRosterAndAuditsActor() {
        CheckInResult first = service.checkInVisitor(ds, clerkA, visitor(schoolA, "guest", "Pat", "Lee", null));
        CheckInResult second = service.checkInVisitor(ds, clerkA, visitor(schoolA, "volunteer", "Sam", "Ortiz", null));

        assertThat(first.flagged()).isFalse();
        assertThat(first.screeningStatus()).isEqualTo("cleared");
        assertThat(first.badgeCode()).matches("VIS-\\d{8}-\\d{3}");
        assertThat(second.badgeCode()).matches("VIS-\\d{8}-\\d{3}").isNotEqualTo(first.badgeCode());

        List<VisitorRow> roster = service.activeRoster(ds, clerkA);
        assertThat(roster).extracting(VisitorRow::id).contains(first.entryId(), second.entryId());
        assertThat(service.deskView(ds, clerkA).metrics().inBuilding()).isGreaterThanOrEqualTo(2);

        service.checkOutVisitor(ds, clerkA, first.entryId());
        assertThat(service.activeRoster(ds, clerkA)).extracting(VisitorRow::id)
                .doesNotContain(first.entryId())
                .contains(second.entryId());
        assertThatThrownBy(() -> service.checkOutVisitor(ds, clerkA, first.entryId()))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(service.badgeFor(ds, clerkA, second.entryId())).isPresent();

        Integer auditRows = jdbc.sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'visitor_entries' "
                        + "AND record_id = ? AND actor_user_id = ?")
                .params(first.entryId(), clerkA)
                .query(Integer.class)
                .single();
        assertThat(auditRows).isGreaterThan(0);

        // Wrong school and unknown student are rejected.
        assertThatThrownBy(() -> service.checkInVisitor(ds, clerkA, visitor(schoolB, "guest", "Pat", "Lee", null)))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.checkInVisitor(ds, clerkA, visitor(schoolA, "guardian", "Pat", "Lee", studentB)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.checkInVisitor(ds, clerkA, visitor(schoolA, "alien", "Pat", "Lee", null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void districtWatchlistHitFlagsThenFalsePositiveClearsSilentlyAndConfirmedDenialCloses() {
        service.addWatchlistEntry(ds, districtAdmin, new WatchlistRequest(
                null, "Gary", "Wick", null, "no_trespass", "Restricted by court order.", null, null));

        // Case-insensitive district-wide match at school A: flagged, no badge, not on the roster.
        CheckInResult hit = service.checkInVisitor(ds, clerkA, visitor(schoolA, "guest", "gary", "WICK", null));
        assertThat(hit.flagged()).isTrue();
        assertThat(hit.screeningStatus()).isEqualTo("flagged_watchlist");
        assertThat(hit.badgeCode()).isNull();
        assertThat(hit.alertMessage()).contains("No trespass");
        assertThat(service.activeRoster(ds, clerkA)).extracting(VisitorRow::id).doesNotContain(hit.entryId());
        assertThat(service.deskView(ds, clerkA).flagged()).extracting(VisitorRow::id).contains(hit.entryId());

        // The clerk cannot read the watchlist (and its notes), but can silently resolve a false positive.
        assertThatThrownBy(() -> service.listWatchlist(ds, clerkA)).isInstanceOf(SecurityException.class);
        CheckInResult cleared = service.resolveFlaggedVisitor(ds, clerkA, hit.entryId(), false, "Different person, ID checked.");
        assertThat(cleared.screeningStatus()).isEqualTo("false_positive_cleared");
        assertThat(cleared.badgeCode()).matches("VIS-\\d{8}-\\d{3}");
        assertThat(service.activeRoster(ds, clerkA)).extracting(VisitorRow::id).contains(hit.entryId());
        assertThatThrownBy(() -> service.resolveFlaggedVisitor(ds, clerkA, hit.entryId(), true, null))
                .isInstanceOf(IllegalArgumentException.class);

        // Confirmed denial closes the entry out and keeps the person off the roster.
        CheckInResult again = service.checkInVisitor(ds, clerkA, visitor(schoolA, "guest", "Gary", "Wick", null));
        assertThat(again.flagged()).isTrue();
        CheckInResult denied = service.resolveFlaggedVisitor(ds, clerkA, again.entryId(), true, "Matches order.");
        assertThat(denied.screeningStatus()).isEqualTo("denied");
        assertThat(denied.badgeCode()).isNull();
        assertThat(service.activeRoster(ds, clerkA)).extracting(VisitorRow::id).doesNotContain(again.entryId());
        assertThat(service.deskView(ds, clerkA).flagged()).extracting(VisitorRow::id).doesNotContain(again.entryId());
        Integer closed = jdbc.sql("SELECT COUNT(*) FROM dbo.visitor_entries WHERE id = ? AND checked_out_at IS NOT NULL "
                        + "AND checked_out_by_user_id = ?")
                .params(again.entryId(), clerkA)
                .query(Integer.class)
                .single();
        assertThat(closed).isEqualTo(1);

        // District-wide entry also hits at another school.
        CheckInResult other = service.checkInVisitor(ds, schoolAdminB, visitor(schoolB, "guest", "Gary", "Wick", null));
        assertThat(other.flagged()).isTrue();

        // An expired entry and a deactivated entry do not flag.
        jdbc.sql("INSERT INTO dbo.visitor_watchlist_entries (school_id, first_name, last_name, alert_category, "
                        + "effective_on, expires_on, created_by_user_id) "
                        + "VALUES (NULL, N'Old', N'Entry', N'other_safety', '2020-01-01', '2020-12-31', ?)")
                .param(districtAdmin)
                .update();
        assertThat(service.checkInVisitor(ds, clerkA, visitor(schoolA, "guest", "Old", "Entry", null)).flagged()).isFalse();

        long toRemove = service.addWatchlistEntry(ds, schoolAdminA, new WatchlistRequest(
                schoolA, "Temp", "Person", null, "other_safety", null, null, null));
        assertThat(service.checkInVisitor(ds, clerkA, visitor(schoolA, "guest", "Temp", "Person", null)).flagged()).isTrue();
        service.deactivateWatchlistEntry(ds, schoolAdminA, toRemove);
        assertThat(service.checkInVisitor(ds, clerkA, visitor(schoolA, "guest", "Temp", "Person", null)).flagged()).isFalse();

        // Watchlist administration scope.
        assertThatThrownBy(() -> service.addWatchlistEntry(ds, clerkA, new WatchlistRequest(
                schoolA, "No", "Access", null, "other_safety", null, null, null)))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.addWatchlistEntry(ds, schoolAdminA, new WatchlistRequest(
                null, "Dist", "Wide", null, "other_safety", null, null, null)))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.addWatchlistEntry(ds, schoolAdminA, new WatchlistRequest(
                schoolB, "Other", "School", null, "other_safety", null, null, null)))
                .isInstanceOf(SecurityException.class);
        assertThat(service.listWatchlist(ds, schoolAdminA)).extracting(WatchlistRow::lastName).contains("Wick");
        assertThat(service.listWatchlist(ds, districtAdmin)).extracting(WatchlistRow::lastName).contains("Wick");
    }

    @Test
    void noContactGuardianFlagsVisitorCheckInAndHardBlocksEarlyDismissal() {
        CheckInResult dan = service.checkInVisitor(ds, clerkA, visitor(schoolA, "guardian", "Dan", "Solis", studentA));
        assertThat(dan.flagged()).isTrue();
        assertThat(dan.screeningStatus()).isEqualTo("flagged_custody");
        assertThat(dan.badgeCode()).isNull();

        CheckInResult rita = service.checkInVisitor(ds, clerkA, visitor(schoolA, "guardian", "Rita", "Solis", studentA));
        assertThat(rita.flagged()).isFalse();
        assertThat(rita.badgeCode()).isNotNull();

        // The same name without naming the student is not a custody match.
        assertThat(service.checkInVisitor(ds, clerkA, visitor(schoolA, "guardian", "Dan", "Solis", null)).flagged()).isFalse();

        int before = logCount(studentA);
        assertThatThrownBy(() -> service.recordStudentSignInOut(ds, clerkA, dismissal(studentA, "Dan Solis", null, null)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("no-contact");
        // An override note can never bypass the hard block, whether the person is named or picked by id.
        assertThatThrownBy(() -> service.recordStudentSignInOut(ds, clerkA,
                dismissal(studentA, "Dan Solis", null, "Mother said it is fine")))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.recordStudentSignInOut(ds, clerkA,
                new StudentLogRequest(schoolA, studentA, "early_dismissal", "illness", null, danGuardian, true,
                        "Override", LocalTime.of(10, 0))))
                .isInstanceOf(SecurityException.class);
        assertThat(logCount(studentA)).isEqualTo(before);

        // Authorized guardian, authorized emergency contact, unknown person with and without an override note.
        StudentLogResult byGuardian = service.recordStudentSignInOut(ds, clerkA, dismissal(studentA, "rita solis", null, null));
        Long loggedGuardian = jdbc.sql("SELECT pickup_verified_guardian_id FROM dbo.student_sign_in_out_logs WHERE id = ?")
                .param(byGuardian.logId()).query(Long.class).single();
        assertThat(loggedGuardian).isEqualTo(ritaGuardian);

        StudentLogResult byContact = service.recordStudentSignInOut(ds, clerkA, dismissal(studentA, "Park, Ellen", null, null));
        assertThat(byContact.logId()).isPositive();

        assertThatThrownBy(() -> service.recordStudentSignInOut(ds, clerkA, dismissal(studentA, "Zed Nobody", null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("override");
        StudentLogResult overridden = service.recordStudentSignInOut(ds, clerkA,
                dismissal(studentA, "Zed Nobody", null, "Principal approved by phone"));
        String note = jdbc.sql("SELECT authorized_override_note FROM dbo.student_sign_in_out_logs WHERE id = ?")
                .param(overridden.logId()).query(String.class).single();
        assertThat(note).isEqualTo("Principal approved by phone");

        assertThat(service.deskView(ds, clerkA).metrics().earlyDismissalsToday()).isGreaterThanOrEqualTo(3);
        Integer logAudit = jdbc.sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'student_sign_in_out_logs' "
                        + "AND record_id = ? AND actor_user_id = ?")
                .params(byGuardian.logId(), clerkA).query(Integer.class).single();
        assertThat(logAudit).isGreaterThan(0);
    }

    @Test
    void lateArrivalAndEarlyDismissalBridgeIntoAttendanceRecordsRespectingClerkLocks() {
        LocalDate today = SchedulingClock.today();
        long course = insert("INSERT INTO dbo.courses (district_id, course_code, title) VALUES (" + district
                + ", N'BRIDGE1', N'Bridge Course')", "courses");
        long schedule = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name) VALUES ("
                + schoolA + ", " + year + ", N'Bridge Day')", "bell_schedules");
        long p1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, "
                + "instructional_minutes, sort_order) VALUES (" + schedule + ", 1, N'P1', N'Period 1', '08:00', '08:50', 50, 1)",
                "bell_periods");
        long p6 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, "
                + "instructional_minutes, sort_order) VALUES (" + schedule + ", 6, N'P6', N'Period 6', '13:00', '13:50', 50, 6)",
                "bell_periods");
        long sec1 = section(course, p1, "B-1");
        long sec6 = section(course, p6, "B-6");

        long bridged = studentAt(schoolA, "V-3001", "Ivy", "Chen");
        schedule(bridged, sec1);
        schedule(bridged, sec6);
        guardianFor(bridged, "Wei", "Chen", "[\"pickup_allowed\"]");

        // Late arrival, excused reason: first class of the day gets Tardy (excused) from the clerk.
        StudentLogResult late = service.recordStudentSignInOut(ds, clerkA, new StudentLogRequest(
                schoolA, bridged, "late_arrival", "illness", null, null, false, null, null));
        assertThat(late.attendanceSynced()).isTrue();
        assertThat(late.marksWritten()).isEqualTo(1);
        assertThat(markCode(bridged, sec1, today)).isEqualTo("TE");
        assertThat(markSource(bridged, sec1, today)).isEqualTo("clerk");
        assertThat(markCode(bridged, sec6, today)).isNull();
        Boolean synced = jdbc.sql("SELECT attendance_synced FROM dbo.student_sign_in_out_logs WHERE id = ?")
                .param(late.logId()).query(Boolean.class).single();
        assertThat(synced).isTrue();

        // Early dismissal at 10:00: only classes still to come (period 6) get the excused-absence mark.
        StudentLogResult early = service.recordStudentSignInOut(ds, clerkA, new StudentLogRequest(
                schoolA, bridged, "early_dismissal", "medical_appointment", "Wei Chen", null, true, null, LocalTime.of(10, 0)));
        assertThat(early.attendanceSynced()).isTrue();
        assertThat(markCode(bridged, sec6, today)).isEqualTo("E");
        assertThat(markCode(bridged, sec1, today)).isEqualTo("TE");

        // A clerk-locked mark is left alone and the log reports that attendance was not synced.
        long locked = studentAt(schoolA, "V-3002", "Noah", "Reed");
        schedule(locked, sec6);
        jdbc.sql("INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date, "
                        + "attendance_code_id, source, recorded_by_user_id, clerk_locked, locked_by_user_id, locked_at) "
                        + "SELECT ?, ?, ?, ?, id, N'clerk', ?, 1, ?, SYSUTCDATETIME() FROM dbo.attendance_codes WHERE code = N'A'")
                .params(locked, sec6, schoolA, Date.valueOf(today), schoolAdminA, schoolAdminA)
                .update();
        StudentLogResult skipped = service.recordStudentSignInOut(ds, clerkA, new StudentLogRequest(
                schoolA, locked, "early_dismissal", "other", "Pat Visitor", null, false, "Approved by administrator",
                LocalTime.of(10, 0)));
        assertThat(skipped.attendanceSynced()).isFalse();
        assertThat(markCode(locked, sec6, today)).isEqualTo("A");

        // No schedule at all: still logged, attendance left alone.
        StudentLogResult noSchedule = service.recordStudentSignInOut(ds, clerkA, new StudentLogRequest(
                schoolA, studentA, "late_arrival", "transportation_delay", null, null, false, null, null));
        assertThat(noSchedule.attendanceSynced()).isFalse();
        assertThat(noSchedule.logId()).isPositive();

        // Student must belong to the school and the user to its scope.
        assertThatThrownBy(() -> service.recordStudentSignInOut(ds, clerkA, new StudentLogRequest(
                schoolA, studentB, "late_arrival", "illness", null, null, false, null, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.recordStudentSignInOut(ds, clerkA, new StudentLogRequest(
                schoolB, studentB, "late_arrival", "illness", null, null, false, null, null)))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void rbacDeniesTeacherAndWatchlistForClerkAndRespectsModuleSwitch() {
        assertThatThrownBy(() -> service.deskView(ds, teacherA)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.checkInVisitor(ds, teacherA, visitor(schoolA, "guest", "No", "Way", null)))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.listWatchlist(ds, teacherA)).isInstanceOf(SecurityException.class);
        assertThat(service.listSelectableStudents(ds, teacherA)).isEmpty();

        var clerkDesk = service.deskView(ds, clerkA);
        assertThat(clerkDesk.access().canView()).isTrue();
        assertThat(clerkDesk.access().canManageWatchlist()).isFalse();
        assertThat(clerkDesk.watchlist()).isEmpty();
        assertThatThrownBy(() -> service.listWatchlist(ds, clerkA)).isInstanceOf(SecurityException.class);

        // A clerk at school A cannot see school B's visitors.
        CheckInResult b = service.checkInVisitor(ds, schoolAdminB, visitor(schoolB, "guest", "Bee", "Hive", null));
        assertThat(service.activeRoster(ds, clerkA)).extracting(VisitorRow::id).doesNotContain(b.entryId());
        assertThatThrownBy(() -> service.checkOutVisitor(ds, clerkA, b.entryId())).isInstanceOf(SecurityException.class);
        assertThat(service.activeRoster(ds, districtAdmin)).extracting(VisitorRow::id).contains(b.entryId());

        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'visitors'").update();
        try {
            assertThatThrownBy(() -> service.deskView(ds, schoolAdminA)).isInstanceOf(SecurityException.class);
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'visitors'").update();
        }
        assertThat(service.deskView(ds, schoolAdminA).access().canView()).isTrue();
    }

    @Test
    void sisQueryIsDeniedOnBaseTablesAndSeesOnlyScopedRowsOnReportingView() {
        CheckInResult a = service.checkInVisitor(ds, clerkA, visitor(schoolA, "contractor", "Vic", "Plumber", null));
        CheckInResult b = service.checkInVisitor(ds, schoolAdminB, visitor(schoolB, "contractor", "Val", "Electrician", null));

        SisQueryRunner runner = new SisQueryRunner();
        for (String table : List.of("visitor_entries", "visitor_watchlist_entries", "student_sign_in_out_logs")) {
            assertThatThrownBy(() -> runner.queryAsUser(
                    tenant, clerkA, "SELECT * FROM dbo." + table, Duration.ofSeconds(5)))
                    .hasCauseInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e.getCause()).getErrorCode()).isEqualTo(229));
        }

        var clerkRows = runner.queryAsUser(
                tenant, clerkA, "SELECT visitor_entry_id, school_id, in_building FROM reporting.visitor_log_v", Duration.ofSeconds(5));
        assertThat(clerkRows.rows()).isNotEmpty();
        assertThat(clerkRows.rows()).allSatisfy(r ->
                assertThat(String.valueOf(r.get("school_id"))).isEqualTo(String.valueOf(schoolA)));
        assertThat(clerkRows.rows()).anySatisfy(r ->
                assertThat(String.valueOf(r.get("visitor_entry_id"))).isEqualTo(String.valueOf(a.entryId())));

        var adminBRows = runner.queryAsUser(
                tenant, schoolAdminB, "SELECT visitor_entry_id, school_id FROM reporting.visitor_log_v", Duration.ofSeconds(5));
        assertThat(adminBRows.rows()).allSatisfy(r ->
                assertThat(String.valueOf(r.get("school_id"))).isEqualTo(String.valueOf(schoolB)));
        assertThat(adminBRows.rows()).anySatisfy(r ->
                assertThat(String.valueOf(r.get("visitor_entry_id"))).isEqualTo(String.valueOf(b.entryId())));

        var teacherRows = runner.queryAsUser(
                tenant, teacherA, "SELECT visitor_entry_id FROM reporting.visitor_log_v", Duration.ofSeconds(5));
        assertThat(teacherRows.rows()).isEmpty();

        // The view exposes metrics only: no visitor names, student link or watchlist notes.
        assertThatThrownBy(() -> runner.queryAsUser(
                tenant, clerkA, "SELECT first_name FROM reporting.visitor_log_v", Duration.ofSeconds(5)))
                .hasCauseInstanceOf(SQLException.class);
    }

    @Test
    void pickupNamesMatchFirstLastOrLastFirstIgnoringCaseAndSpacing() {
        assertThat(VisitorService.nameMatches("  rita   SOLIS ", "Rita", "Solis")).isTrue();
        assertThat(VisitorService.nameMatches("Solis, Rita", "Rita", "Solis")).isTrue();
        assertThat(VisitorService.nameMatches("Rita", "Rita", "Solis")).isFalse();
        assertThat(VisitorService.nameMatches(null, "Rita", "Solis")).isFalse();
    }

    // ---- helpers ------------------------------------------------------------------------------------------

    private static CheckInRequest visitor(long school, String type, String first, String last, Long student) {
        return new CheckInRequest(school, type, first, last, null, "Main Desk", null, student, null);
    }

    private static StudentLogRequest dismissal(long student, String pickup, Long guardian, String override) {
        return new StudentLogRequest(
                schoolA, student, "early_dismissal", "illness", pickup, guardian, true, override, LocalTime.of(10, 0));
    }

    private static int logCount(long student) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.student_sign_in_out_logs WHERE student_id = ?")
                .param(student).query(Integer.class).single();
    }

    private static String markCode(long student, long section, LocalDate date) {
        return jdbc.sql("SELECT c.code FROM dbo.attendance_records ar JOIN dbo.attendance_codes c "
                        + "ON c.id = ar.attendance_code_id "
                        + "WHERE ar.student_id = ? AND ar.section_id = ? AND ar.attendance_date = ?")
                .params(student, section, Date.valueOf(date))
                .query(String.class)
                .optional()
                .orElse(null);
    }

    private static String markSource(long student, long section, LocalDate date) {
        return jdbc.sql("SELECT source FROM dbo.attendance_records WHERE student_id = ? AND section_id = ? "
                        + "AND attendance_date = ?")
                .params(student, section, Date.valueOf(date))
                .query(String.class)
                .single();
    }

    private static long section(long course, long period, String number) {
        return insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, bell_period_id) "
                + "VALUES (" + year + ", " + schoolA + ", " + course + ", N'" + number + "', " + period + ")", "sections");
    }

    private static void schedule(long student, long section) {
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) "
                        + "VALUES (?, ?, '2026-08-25', N'active')")
                .params(student, section)
                .update();
    }

    private static long guardianFor(long student, String first, String last, String flagsJson) {
        long guardian = insert("INSERT INTO dbo.guardians (first_name, last_name) VALUES (N'" + first + "', N'" + last + "')",
                "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, flags_json) "
                        + "VALUES (?, ?, N'parent', ?)")
                .params(student, guardian, flagsJson)
                .update();
        return guardian;
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + email + "')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long studentAt(long schoolId, String sisId, String first, String last) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'10')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary) VALUES (?, ?, ?, '2026-08-25', 1)")
                .params(sid, schoolId, year).update();
        return sid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT CAST(IDENT_CURRENT(?) AS BIGINT)").param("dbo." + table).query(Long.class).single();
    }
}
