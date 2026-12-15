package org.hydrogen.domain.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.attendance.SeatingChartModels.SeatCellView;
import org.hydrogen.domain.attendance.SeatingChartModels.SeatingChartAccessDeniedException;
import org.hydrogen.domain.attendance.SeatingChartModels.SeatingChartView;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server integration tests for {@link SeatingChartService}:
 * grid resize &amp; out-of-bounds cleanup, atomic seat assign/swap without unique-key violations,
 * alphabetical auto-fill, visual roll-call submission preserving clerk locks, and the Smart-Board-Safe
 * Privacy Invariant (default view &amp; Privacy Blur active never load Tier-1 flags; opt-in Private Desk Mode
 * loads ONLY authorized Tier-1 Health/IEP/EL indicators).
 */
class SeatingChartServiceTest {

    private static final LocalDate DAY = LocalDate.of(2026, 9, 15);
    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-09-15T13:00:00Z"), ZoneOffset.UTC);

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;

    private static SeatingChartService seating;
    private static RecordClerkMarkService clerkMarkService;

    private static long schoolA;
    private static long schoolYear;
    private static long teacherA;
    private static long otherTeacher;
    private static long clerkA;
    private static long sectionA;
    private static long studentAlpha;
    private static long studentBeta;
    private static long studentGamma;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("seating_domain");
        TenantDescriptor tenant = new TenantDescriptor(
                "seat-dom", "Seating District", Set.of("seat-dom.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        AttendanceSettings settings = AttendanceSettings.defaults().withClock(FIXED_CLOCK);
        AttendanceAccessService attAccess = new AttendanceAccessService(new StudentScopeService(), settings);
        AttendanceCodeRepository codes = new AttendanceCodeRepository();
        DailyAttendanceRollupService rollup = new DailyAttendanceRollupService(settings);
        TakeClassAttendanceService takeClass = new TakeClassAttendanceService(codes, rollup);
        clerkMarkService = new RecordClerkMarkService(attAccess, codes, rollup);
        seating = new SeatingChartService(attAccess, new AttendanceQueryService(), takeClass);

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'seat-dom', N'Seating District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Alder High')");
        schoolYear = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long bell = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) "
                + "VALUES (" + schoolA + ", " + schoolYear + ", N'Regular', 1)");
        long p1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                + "VALUES (" + bell + ", 1, N'P1', N'Period 1', '08:00:00', '08:50:00', 50, 1, 10)");
        long course = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                + "VALUES (" + distId + ", " + schoolA + ", N'SCI1', N'Biology', 1.00)");
        sectionA = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, bell_period_id, section_number, room, active) "
                + "VALUES (" + schoolYear + ", " + schoolA + ", " + course + ", " + p1 + ", N'01', N'204', 1)");

        teacherA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N't1@seat.test', N'Ms. Teacher')");
        otherTeacher = insert("INSERT INTO dbo.users (email, display_name) VALUES (N't2@seat.test', N'Other Teacher')");
        clerkA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'clerk@seat.test', N'Attendance Clerk')");
        assignRole(teacherA, "teacher", schoolA);
        assignRole(otherTeacher, "teacher", schoolA);
        assignRole(clerkA, "attendance_clerk", schoolA);
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionA, teacherA).update();

        studentAlpha = createStudent(schoolA, "SC-1", "Aria", "Adams", "10");
        studentBeta = createStudent(schoolA, "SC-2", "Ben", "Baker", "10");
        studentGamma = createStudent(schoolA, "SC-3", "Cara", "Clark", "10");

        for (long sid : List.of(studentAlpha, studentBeta, studentGamma)) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(sid, sectionA).update();
        }

        // Seed Tier-1 indicators on studentAlpha (Health Alert + IEP + EL)
        jdbc.sql("""
                INSERT INTO dbo.health_alerts
                    (student_id, school_id, alert_category, severity, chip_label, compact_chip_label, action_summary, active)
                VALUES (?, ?, N'severe_allergy', N'life_threatening', N'Severe Peanut Allergy', N'EpiPen', N'Administer epinephrine immediately.', 1)
                """).params(studentAlpha, schoolA).update();
        jdbc.sql("""
                INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status)
                VALUES (?, ?, N'iep', N'active')
                """).params(studentAlpha, schoolA).update();
        jdbc.sql("""
                INSERT INTO dbo.student_el_profiles
                    (student_id, school_id, home_language_code, primary_language_code, el_status)
                VALUES (?, ?, N'spa', N'spa', N'active_el')
                """).params(studentAlpha, schoolA).update();
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void smartBoardSafeDefaultAndPrivacyBlurHideTier1IndicatorsWhileOptInDeskModeShowsThem() {
        seating.autoFillAlphabetically(ds, teacherA, sectionA, DAY);

        // 1. Default view (requestedDeskMode = false): ZERO Tier-1 indicators loaded
        SeatingChartView defaultView = seating.loadSeatingChart(ds, teacherA, sectionA, DAY, false, false).orElseThrow();
        assertThat(defaultView.deskModeActive()).isFalse();
        assertThat(defaultView.deskModeAllowed()).isTrue();
        for (SeatCellView cell : defaultView.cells()) {
            assertThat(cell.deskIndicators()).isNull();
        }

        // 2. Privacy Blur active forces Desk Mode OFF even when requestedDeskMode = true
        SeatingChartView blurredView = seating.loadSeatingChart(ds, teacherA, sectionA, DAY, true, true).orElseThrow();
        assertThat(blurredView.deskModeActive()).isFalse();
        assertThat(blurredView.deskModeAllowed()).isFalse();
        for (SeatCellView cell : blurredView.cells()) {
            assertThat(cell.deskIndicators()).isNull();
        }

        // 3. Opt-in Private Desk Mode (requestedDeskMode = true && !privacyBlurred) loads Tier-1 indicators for teacher
        SeatingChartView deskView = seating.loadSeatingChart(ds, teacherA, sectionA, DAY, true, false).orElseThrow();
        assertThat(deskView.deskModeActive()).isTrue();
        SeatCellView alphaSeat = deskView.cells().stream()
                .filter(c -> Long.valueOf(studentAlpha).equals(c.studentId()))
                .findFirst().orElseThrow();
        assertThat(alphaSeat.deskIndicators()).isNotNull();
        assertThat(alphaSeat.deskIndicators().hasHealthAlert()).isTrue();
        assertThat(alphaSeat.deskIndicators().healthChipLabel()).isEqualTo("EpiPen");
        assertThat(alphaSeat.deskIndicators().hasSupportPlan()).isTrue();
        assertThat(alphaSeat.deskIndicators().planTypeLabel()).isEqualTo("IEP");
        assertThat(alphaSeat.deskIndicators().hasElIndicator()).isTrue();
        assertThat(alphaSeat.deskIndicators().elChipLabel()).isEqualTo("EL");
    }

    @Test
    void gridResizeAssignSwapAutoFillAndVisualRollCallRespectClerkLocks() {
        // Unauthorized teacher refused
        assertThatThrownBy(() -> seating.loadSeatingChart(ds, otherTeacher, sectionA, DAY, false, false))
                .isInstanceOf(SeatingChartAccessDeniedException.class);

        // Resize to 2x2 and auto-fill alphabetically: A1=Adams, A2=Baker, B1=Clark
        assertThat(seating.saveGridDimensions(ds, teacherA, sectionA, 2, 2, "Lab Grid").ok()).isTrue();
        assertThat(seating.autoFillAlphabetically(ds, teacherA, sectionA, DAY).ok()).isTrue();

        SeatingChartView filled = seating.loadSeatingChart(ds, teacherA, sectionA, DAY, false, false).orElseThrow();
        assertThat(filled.cells().get(0).studentId()).isEqualTo(studentAlpha);
        assertThat(filled.cells().get(1).studentId()).isEqualTo(studentBeta);
        assertThat(filled.cells().get(2).studentId()).isEqualTo(studentGamma);

        // Atomic swap A1 <-> A2 without violating unique constraints
        assertThat(seating.assignOrSwapSeat(ds, teacherA, sectionA, studentAlpha, 1, 2).ok()).isTrue();
        SeatingChartView swapped = seating.loadSeatingChart(ds, teacherA, sectionA, DAY, false, false).orElseThrow();
        assertThat(swapped.cells().get(0).studentId()).isEqualTo(studentBeta);
        assertThat(swapped.cells().get(1).studentId()).isEqualTo(studentAlpha);

        // Shrink to 1x2 -> B1 (Clark) cleanly displaced to unassigned tray
        assertThat(seating.saveGridDimensions(ds, teacherA, sectionA, 1, 2, "Front Row").ok()).isTrue();
        SeatingChartView shrunk = seating.loadSeatingChart(ds, teacherA, sectionA, DAY, false, false).orElseThrow();
        assertThat(shrunk.unassigned()).extracting(SeatingChartModels.UnassignedRosterStudent::studentId)
                .containsExactly(studentGamma);

        // Clerk locks studentBeta as Excused (E); teacher submits seating roll call -> clerk lock preserved!
        var clerkRes = clerkMarkService.recordMark(ds, clerkA,
                RecordClerkMarkService.ClerkMarkRequest.forSection(studentBeta, sectionA, DAY, "E", true, "Doctor appointment"));
        assertThat(clerkRes.ok()).isTrue();
        var submit = seating.submitSeatingRollCall(ds, teacherA, sectionA, DAY, Map.of(
                studentAlpha, TakeClassAttendanceService.MarkInput.ofCode("P"),
                studentBeta, TakeClassAttendanceService.MarkInput.ofCode("A"),
                studentGamma, TakeClassAttendanceService.MarkInput.ofCode("T")));
        assertThat(submit.ok()).isTrue();
        assertThat(submit.skippedLockedStudentIds()).containsExactly(studentBeta);
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static void assignRole(long userId, String roleKey, long schoolId) {
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(userId, schoolId, roleKey).update();
    }

    private static long createStudent(long schoolId, String sisId, String first, String last, String grade) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'" + grade + "', N'active')");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) "
                + "VALUES (?, ?, ?, ?, '2026-08-25', N'active', 1, N'home', 1.00)")
                .params(sid, schoolId, schoolYear, grade).update();
        return sid;
    }
}
