package org.hydrogen.domain.home;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.home.BriefingModels.BriefingAccessDeniedException;
import org.hydrogen.domain.home.BriefingModels.ChronicMoverItem;
import org.hydrogen.domain.home.BriefingModels.NudgeResult;
import org.hydrogen.domain.home.BriefingModels.PrincipalBriefing;
import org.hydrogen.domain.home.BriefingModels.SchoolOption;
import org.hydrogen.domain.home.BriefingModels.SnapshotResult;
import org.hydrogen.domain.home.BriefingModels.UncoveredSubItem;
import org.hydrogen.domain.home.BriefingModels.UnsubmittedSectionItem;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server 2022 integration tests for Principal Morning Briefing ({@code V088}, {@link PrincipalBriefingService}):
 * <ul>
 *   <li>{@code V088} migration invariants: expand-only {@code dbo.schools} columns, 4 new tables, exact numerics,
 *       zero CASCADE/SET NULL, zero RLS, permissions {@code 3020-3040} dual-seeded, {@code dbo.record_changes}
 *       triggers, explicit {@code sis_query} DENY on all 4 base tables, and aggregate-only
 *       {@code reporting_home.principal_briefing_v} with zero student PII/clinical notes/USDA eligibility flags;</li>
 *   <li>Strict multi-school isolation across building principals, unauthorized teacher refusal, and district-wide
 *       school switcher access;</li>
 *   <li>15-minute roll-call nudge cooldown with deterministic clock advancement and audit logging;</li>
 *   <li>Idempotent daily snapshot capture into {@code dbo.principal_briefing_snapshots} and scoped reads through
 *       {@code reporting_home.principal_briefing_v}.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PrincipalBriefingServiceTest {

    private static final int SQL_PERMISSION_DENIED = 229;
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(15);
    private static final SisQueryRunner SIS_QUERY = new SisQueryRunner();
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final LocalDate BRIEFING_DATE = LocalDate.of(2026, 11, 18); // Wednesday
    private static final Instant START_0845_EST = Instant.parse("2026-11-18T13:45:00Z"); // 08:45 AM EST

    private static final String SECRET_CLINIC_ASSESSMENT = "CONFIDENTIAL_BRIEFING_CLINIC_NOTE_8831";
    private static final String SECRET_USDA_BASIS = "direct_cert_snap";

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static MutableClock clock;
    private static PrincipalBriefingService briefingService;

    private static long schoolA;
    private static long schoolB;
    private static long schoolYearId;

    private static long districtAdmin;
    private static long principalA;
    private static long principalB;
    private static long clerkA;
    private static long teacherA;
    private static long teacherB;

    private static long sectionA1Unsubmitted;
    private static long sectionA2Submitted;
    private static long sectionB1Unsubmitted;

    private static long studentA1;
    private static long studentB1;

    @BeforeAll
    static void setUp() throws Exception {
        dbName = SharedSqlServer.createDatabase("briefing_svc");
        tenant = new TenantDescriptor(
                "briefing-svc",
                "Oakridge Community Schools",
                Set.of("briefing-svc.test"),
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
        ds.setMaximumPoolSize(8);
        jdbc = JdbcClient.create(ds);

        clock = new MutableClock(START_0845_EST, DISTRICT_ZONE);
        HomeReachService reachService = new HomeReachService(new StudentScopeService());
        briefingService = new PrincipalBriefingService(reachService, clock);

        long district = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'briefing-svc', N'Oakridge Community Schools')");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code, attendance_mode, am_rollcall_cutoff, pm_rollcall_cutoff, lunch_count_enabled) "
                        + "VALUES (" + district + ", N'Oakridge Elementary', N'08101', N'elementary_ampm', '08:30:00', '13:00:00', 1)");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code, attendance_mode, lunch_count_enabled) "
                        + "VALUES (" + district + ", N'Pinecrest High', N'08102', N'period', 0)");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                        + "VALUES (" + schoolYearId + ", N'Full Year', '2026-08-25', '2027-06-15')");

        districtAdmin = userWithRole("dadmin@briefing.test", "Dana District", "district_admin", null);
        principalA = userWithRole("principal.a@briefing.test", "Principal Oakridge", "school_admin", schoolA);
        principalB = userWithRole("principal.b@briefing.test", "Principal Pinecrest", "school_admin", schoolB);
        clerkA = userWithRole("clerk.a@briefing.test", "Casey Clerk", "attendance_clerk", schoolA);
        teacherA = userWithRole("teacher.a@briefing.test", "Ms. Rivera", "teacher", schoolA);
        teacherB = userWithRole("teacher.b@briefing.test", "Mr. Park", "teacher", schoolB);

        long bellA = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES ("
                + schoolA + ", " + schoolYearId + ", N'Elementary Regular', 1)");
        long pA1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, sort_order) VALUES ("
                + bellA + ", 1, N'HR', N'Homeroom', '08:00:00', '08:50:00', 50, 1, 1)");
        long bellB = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES ("
                + schoolB + ", " + schoolYearId + ", N'High Regular', 1)");
        long pB1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, sort_order) VALUES ("
                + bellB + ", 1, N'P1', N'Period 1', '07:45:00', '08:40:00', 55, 0, 1)");

        long courseA = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'HR3', N'Grade 3 Homeroom', 0.00)");
        long courseB = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolB + ", N'ALG1', N'Algebra I', 1.00)");

        sectionA1Unsubmitted = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, takes_attendance, active) VALUES ("
                        + schoolYearId + ", " + termId + ", " + schoolA + ", " + courseA + ", N'01', " + pA1 + ", N'104', 1, 1)");
        sectionA2Submitted = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, takes_attendance, active) VALUES ("
                        + schoolYearId + ", " + termId + ", " + schoolA + ", " + courseA + ", N'02', " + pA1 + ", N'105', 1, 1)");
        sectionB1Unsubmitted = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, takes_attendance, active) VALUES ("
                        + schoolYearId + ", " + termId + ", " + schoolB + ", " + courseB + ", N'01', " + pB1 + ", N'210', 1, 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA1Unsubmitted, teacherA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA2Submitted, teacherA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionB1Unsubmitted, teacherB).update();

        // Mark sectionA2Submitted as submitted on BRIEFING_DATE
        jdbc.sql("INSERT INTO dbo.attendance_submissions (section_id, attendance_date, submitted_by_user_id, student_count) VALUES (?, ?, ?, 1)")
                .params(sectionA2Submitted, Date.valueOf(BRIEFING_DATE), teacherA).update();

        studentA1 = studentAt(schoolA, schoolYearId, "BR-A1", "9970100101", "Maya", "Quill", "03");
        studentB1 = studentAt(schoolB, schoolYearId, "BR-B1", "9970100201", "Devon", "Stone", "10");

        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentA1, sectionA1Unsubmitted).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentB1, sectionB1Unsubmitted).update();

        // Overnight chronic-absence movers: 9 prior present days + 1 absence on BRIEFING_DATE -> 10 days, 10.00% >= 10.00%
        seedOvernightChronicMover(studentA1, schoolA);
        seedOvernightChronicMover(studentB1, schoolB);

        // Unfilled substitute gaps: 1 at schoolA, 1 at schoolB
        long subA = insert(
                "INSERT INTO dbo.substitute_assignments (school_id, school_year_id, absent_teacher_user_id, coverage_tier, coverage_span, starts_on, ends_on, status, created_by_user_id) VALUES ("
                        + schoolA + ", " + schoolYearId + ", " + teacherA + ", N'unfilled', N'full_day', '"
                        + BRIEFING_DATE + "', '" + BRIEFING_DATE + "', N'active', " + principalA + ")");
        jdbc.sql("INSERT INTO dbo.substitute_assignment_sections (assignment_id, section_id) VALUES (?, ?)")
                .params(subA, sectionA1Unsubmitted).update();

        insert("INSERT INTO dbo.substitute_assignments (school_id, school_year_id, absent_teacher_user_id, coverage_tier, coverage_span, starts_on, ends_on, status, created_by_user_id) VALUES ("
                + schoolB + ", " + schoolYearId + ", " + teacherB + ", N'unfilled', N'full_day', '"
                + BRIEFING_DATE + "', '" + BRIEFING_DATE + "', N'active', " + principalB + ")");

        // Clinic visits (3 today at schoolA -> spike vs 0 baseline; includes confidential assessment_summary that must NEVER leak)
        for (int i = 0; i < 3; i++) {
            jdbc.sql("""
                    INSERT INTO dbo.health_clinic_visits (
                        student_id, school_id, visit_date, checked_in_at, status,
                        chief_complaint_code, assessment_summary, recorded_by_user_id
                    ) VALUES (?, ?, ?, SYSUTCDATETIME(), N'returned_to_class', N'headache', ?, ?)
                    """).params(studentA1, schoolA, Date.valueOf(BRIEFING_DATE), SECRET_CLINIC_ASSESSMENT, principalA).update();
        }

        // Behavior incidents (3 today at schoolA -> spike vs 0 baseline)
        for (int i = 1; i <= 3; i++) {
            jdbc.sql("""
                    INSERT INTO dbo.discipline_incidents (
                        school_id, school_year_id, incident_number, occurred_on,
                        location_code, behavior_code, severity, summary, reported_by_user_id
                    ) VALUES (?, ?, ?, ?, N'hallway', N'disruption', N'minor', N'Briefing test incident', ?)
                    """).params(schoolA, schoolYearId, "BR-INC-" + i, Date.valueOf(BRIEFING_DATE), teacherA).update();
        }

        // Confidential USDA eligibility row (must NEVER appear in briefing or reporting view)
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_student_eligibility (
                    student_id, school_year_id, eligibility_status, basis_code,
                    is_cep_identified, effective_from, active, determined_by_user_id
                ) VALUES (?, ?, N'free', ?, 1, '2026-08-25', 1, ?)
                """).params(studentA1, schoolYearId, SECRET_USDA_BASIS, districtAdmin).update();

        // Daily lunch count row at schoolA (hot=8, cold=4, sack=2, milk=3, home=5, excluded=1 -> totalMeals=14)
        new ActorContextConnection(ds).runAs(teacherA, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.daily_lunch_counts (
                        school_id, section_id, service_date, hot_count, cold_count,
                        sack_count, milk_count, home_count, excluded_absent_count,
                        submitted_by_user_id
                    ) VALUES (?, ?, ?, 8, 4, 2, 3, 5, 1, ?)
                    """)) {
                ps.setLong(1, schoolA);
                ps.setLong(2, sectionA2Submitted);
                ps.setDate(3, Date.valueOf(BRIEFING_DATE));
                ps.setLong(4, teacherA);
                ps.executeUpdate();
            }
        });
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
    void v088MigrationAppliesCleanlyWithSchemaPermissionsTriggersAndSisQueryBoundary() throws SQLException {
        List<String> newTables = List.of(
                "daily_lunch_counts",
                "elementary_ampm_marks",
                "principal_briefing_snapshots",
                "briefing_rollcall_nudges");

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            // 1. Expand-only columns on dbo.schools + check constraint
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns
                    WHERE object_id = OBJECT_ID(N'dbo.schools')
                      AND name IN (
                          N'attendance_mode',
                          N'am_rollcall_cutoff',
                          N'pm_rollcall_cutoff',
                          N'lunch_count_enabled'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(4);
            }

            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.check_constraints
                    WHERE parent_object_id = OBJECT_ID(N'dbo.schools')
                      AND name = N'ck_schools_attendance_mode'
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }

            // 2. All 4 new V088 base tables exist
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.tables
                    WHERE schema_id = SCHEMA_ID(N'dbo')
                      AND name IN (
                          N'daily_lunch_counts',
                          N'elementary_ampm_marks',
                          N'principal_briefing_snapshots',
                          N'briefing_rollcall_nudges'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(4);
            }

            // 3. Zero FLOAT / REAL columns
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS c
                    JOIN sys.types AS t ON t.user_type_id = c.user_type_id
                    WHERE c.object_id IN (
                        OBJECT_ID(N'dbo.daily_lunch_counts'),
                        OBJECT_ID(N'dbo.elementary_ampm_marks'),
                        OBJECT_ID(N'dbo.principal_briefing_snapshots'),
                        OBJECT_ID(N'dbo.briefing_rollcall_nudges')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 4. Zero ON DELETE CASCADE / SET NULL
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.daily_lunch_counts'),
                        OBJECT_ID(N'dbo.elementary_ampm_marks'),
                        OBJECT_ID(N'dbo.principal_briefing_snapshots'),
                        OBJECT_ID(N'dbo.briefing_rollcall_nudges')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 5. Zero RLS policies
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sys.security_policies")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 6. All 4 dbo.record_changes audit triggers exist
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.triggers
                    WHERE name IN (
                        N'trg_daily_lunch_counts_record_changes',
                        N'trg_elementary_ampm_marks_record_changes',
                        N'trg_principal_briefing_snapshots_record_changes',
                        N'trg_briefing_rollcall_nudges_record_changes'
                    )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(4);
            }
        }

        // 7. Permissions 3020-3040 dual-seeded in dbo.permissions AND dbo.role_permissions
        Map<String, Integer> expectedSortOrders = Map.of(
                "home.briefing_view", 3020,
                "home.briefing_nudge", 3030,
                "attendance.elementary_rollcall", 3040);
        for (var entry : expectedSortOrders.entrySet()) {
            Integer sortOrder = jdbc.sql("SELECT sort_order FROM dbo.permissions WHERE permission_key = ?")
                    .param(entry.getKey()).query(Integer.class).single();
            assertThat(sortOrder).as("sort_order for %s", entry.getKey()).isEqualTo(entry.getValue());

            int roleCount = jdbc.sql("SELECT COUNT(*) FROM dbo.role_permissions WHERE permission_key = ?")
                    .param(entry.getKey()).query(Integer.class).single();
            assertThat(roleCount).as("dual-seeded role_permissions for %s", entry.getKey()).isGreaterThanOrEqualTo(3);
        }

        // 8. Explicit sis_query DENY (SQL Server error 229) on all 4 base tables and internal TVF
        for (String table : newTables) {
            SisQueryException denied = catchThrowableOfType(
                    () -> SIS_QUERY.queryAsUser(tenant, districtAdmin, "SELECT TOP (1) * FROM dbo." + table, QUERY_TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on dbo.%s", table).isNotNull();
            assertThat(denied.sqlErrorCode()).as("SQL 229 on dbo.%s", table).isEqualTo(SQL_PERMISSION_DENIED);
        }

        SisQueryException tvfDenied = catchThrowableOfType(
                () -> SIS_QUERY.queryAsUser(
                        tenant, districtAdmin, "SELECT * FROM sis_internal.has_home_briefing_access(" + schoolA + ")", QUERY_TIMEOUT),
                SisQueryException.class);
        assertThat(tvfDenied).as("sis_query denied on sis_internal.has_home_briefing_access").isNotNull();
        assertThat(tvfDenied.sqlErrorCode()).isEqualTo(SQL_PERMISSION_DENIED);
    }

    @Test
    @Order(2)
    void multiSchoolIsolationAndBriefingAggregationWorkAcrossRoles() {
        // Teacher lacks home.briefing_view -> denied.
        assertThatThrownBy(() -> briefingService.loadBriefing(ds, teacherA, schoolA, BRIEFING_DATE))
                .isInstanceOf(BriefingAccessDeniedException.class);

        // Principal A can view schoolA, NEVER schoolB.
        assertThatThrownBy(() -> briefingService.loadBriefing(ds, principalA, schoolB, BRIEFING_DATE))
                .isInstanceOf(BriefingAccessDeniedException.class);

        // Principal B can view schoolB, NEVER schoolA.
        assertThatThrownBy(() -> briefingService.loadBriefing(ds, principalB, schoolA, BRIEFING_DATE))
                .isInstanceOf(BriefingAccessDeniedException.class);

        // Verify Principal A's live briefing for schoolA.
        PrincipalBriefing briefingA = briefingService.loadBriefing(ds, principalA, schoolA, BRIEFING_DATE);
        assertThat(briefingA.school().schoolId()).isEqualTo(schoolA);
        assertThat(briefingA.school().isElementaryAmPm()).isTrue();
        assertThat(briefingA.availableSchools()).extracting(SchoolOption::schoolId).containsExactly(schoolA);
        assertThat(briefingA.canNudge()).isTrue();
        assertThat(briefingA.expectedAttendanceSections()).isEqualTo(2);
        assertThat(briefingA.submittedAttendanceSections()).isEqualTo(1);
        assertThat(briefingA.unsubmittedSections())
                .extracting(UnsubmittedSectionItem::sectionId)
                .containsExactly(sectionA1Unsubmitted);
        assertThat(briefingA.unsubmittedSections().getFirst().pastCutoff()).isTrue();
        assertThat(briefingA.unsubmittedSections().getFirst().attendanceHref())
                .isEqualTo("/attendance/elementary/" + sectionA1Unsubmitted);

        assertThat(briefingA.uncoveredSubs())
                .extracting(UncoveredSubItem::schoolId)
                .containsOnly(schoolA);
        assertThat(briefingA.uncoveredSubs()).hasSize(1);

        assertThat(briefingA.chronicMovers())
                .extracting(ChronicMoverItem::studentId)
                .containsExactly(studentA1)
                .doesNotContain(studentB1);
        assertThat(briefingA.chronicMovers().getFirst().crossedThreshold()).isEqualTo("chronic_pct");
        assertThat(briefingA.chronicMovers().getFirst().absenceRatePct()).isEqualByComparingTo(new BigDecimal("10.00"));

        assertThat(briefingA.clinicSpikes().todayCount()).isEqualTo(3);
        assertThat(briefingA.clinicSpikes().spike()).isTrue();
        assertThat(briefingA.behaviorSpikes().todayCount()).isEqualTo(3);
        assertThat(briefingA.behaviorSpikes().spike()).isTrue();

        assertThat(briefingA.lunchSummary().lunchCountEnabled()).isTrue();
        assertThat(briefingA.lunchSummary().submittedRooms()).isEqualTo(1);
        assertThat(briefingA.lunchSummary().hotTotal()).isEqualTo(8);
        assertThat(briefingA.lunchSummary().coldTotal()).isEqualTo(4);
        assertThat(briefingA.lunchSummary().sackTotal()).isEqualTo(2);
        assertThat(briefingA.lunchSummary().milkTotal()).isEqualTo(3);
        assertThat(briefingA.lunchSummary().homeTotal()).isEqualTo(5);
        assertThat(briefingA.lunchSummary().totalMeals()).isEqualTo(14);
        assertThat(briefingA.lunchSummary().excludedAbsentCount()).isEqualTo(1);

        // Principal B sees ONLY schoolB data.
        PrincipalBriefing briefingB = briefingService.loadBriefing(ds, principalB, null, BRIEFING_DATE);
        assertThat(briefingB.school().schoolId()).isEqualTo(schoolB);
        assertThat(briefingB.availableSchools()).extracting(SchoolOption::schoolId).containsExactly(schoolB);
        assertThat(briefingB.unsubmittedSections())
                .extracting(UnsubmittedSectionItem::sectionId)
                .containsExactly(sectionB1Unsubmitted);
        assertThat(briefingB.chronicMovers())
                .extracting(ChronicMoverItem::studentId)
                .containsExactly(studentB1)
                .doesNotContain(studentA1);
        assertThat(briefingB.clinicSpikes().todayCount()).isZero();
        assertThat(briefingB.behaviorSpikes().todayCount()).isZero();
        assertThat(briefingB.lunchSummary().totalMeals()).isZero();

        // District admin sees both schools in switcher.
        PrincipalBriefing districtView = briefingService.loadBriefing(ds, districtAdmin, schoolA, BRIEFING_DATE);
        assertThat(districtView.availableSchools())
                .extracting(SchoolOption::schoolId)
                .containsExactlyInAnyOrder(schoolA, schoolB);

        // Attendance clerk at schoolA also holds home.briefing_view + home.briefing_nudge for schoolA.
        PrincipalBriefing clerkView = briefingService.loadBriefing(ds, clerkA, schoolA, BRIEFING_DATE);
        assertThat(clerkView.canNudge()).isTrue();
    }

    @Test
    @Order(3)
    void nudgeEnforcesScope15MinuteCooldownAndWritesRecordChangesAudit() throws SQLException {
        // Teacher cannot send nudges.
        assertThatThrownBy(() -> briefingService.nudgeUnsubmittedSection(
                ds, teacherA, schoolA, sectionA1Unsubmitted, BRIEFING_DATE, "in_app"))
                .isInstanceOf(BriefingAccessDeniedException.class);

        // Principal A cannot nudge a section in schoolB (either directly or with mismatched schoolId).
        assertThatThrownBy(() -> briefingService.nudgeUnsubmittedSection(
                ds, principalA, schoolB, sectionB1Unsubmitted, BRIEFING_DATE, "in_app"))
                .isInstanceOf(BriefingAccessDeniedException.class);
        assertThatThrownBy(() -> briefingService.nudgeUnsubmittedSection(
                ds, principalA, schoolA, sectionB1Unsubmitted, BRIEFING_DATE, "in_app"))
                .isInstanceOf(BriefingAccessDeniedException.class);

        // Already-submitted section returns ok=false, onCooldown=false without inserting a nudge.
        NudgeResult alreadyDone = briefingService.nudgeUnsubmittedSection(
                ds, principalA, schoolA, sectionA2Submitted, BRIEFING_DATE, "in_app");
        assertThat(alreadyDone.ok()).isFalse();
        assertThat(alreadyDone.onCooldown()).isFalse();

        // 1st nudge at 08:45 AM succeeds and is audited.
        clock.setInstant(START_0845_EST);
        NudgeResult first = briefingService.nudgeUnsubmittedSection(
                ds, principalA, schoolA, sectionA1Unsubmitted, BRIEFING_DATE, "in_app");
        assertThat(first.ok()).isTrue();
        assertThat(first.onCooldown()).isFalse();
        assertThat(first.nudgeId()).isNotNull().isPositive();
        assertThat(first.targetUserId()).isEqualTo(teacherA);
        assertThat(first.channel()).isEqualTo("in_app");

        assertAuditPresent("briefing_rollcall_nudges", first.nudgeId(), principalA);

        // Retry 5 minutes later -> blocked by 15-minute cooldown (~600s remaining).
        clock.advance(Duration.ofMinutes(5));
        NudgeResult blocked = briefingService.nudgeUnsubmittedSection(
                ds, principalA, schoolA, sectionA1Unsubmitted, BRIEFING_DATE, "in_app");
        assertThat(blocked.ok()).isFalse();
        assertThat(blocked.onCooldown()).isTrue();
        assertThat(blocked.nudgeId()).isNull();
        assertThat(blocked.cooldownSecondsRemaining()).isBetween(590L, 610L);

        // Briefing reflects active cooldown on sectionA1Unsubmitted.
        PrincipalBriefing duringCooldown = briefingService.loadBriefing(ds, principalA, schoolA, BRIEFING_DATE);
        UnsubmittedSectionItem item = duringCooldown.unsubmittedSections().getFirst();
        assertThat(item.nudgeOnCooldown()).isTrue();
        assertThat(item.cooldownSecondsRemaining()).isBetween(590L, 610L);

        // Advance another 11 minutes (total 16 min since 1st nudge) -> cooldown expired, 2nd nudge succeeds.
        clock.advance(Duration.ofMinutes(11));
        NudgeResult second = briefingService.nudgeUnsubmittedSection(
                ds, principalA, schoolA, sectionA1Unsubmitted, BRIEFING_DATE, "email");
        assertThat(second.ok()).isTrue();
        assertThat(second.onCooldown()).isFalse();
        assertThat(second.nudgeId()).isGreaterThan(first.nudgeId());
        assertThat(second.channel()).isEqualTo("email");
    }

    @Test
    @Order(4)
    void snapshotCaptureIsIdempotentAuditedAndReportingViewIsAggregateOnlyAndScoped() throws SQLException {
        // 1st capture creates the daily snapshot for schoolA.
        SnapshotResult created = briefingService.captureSnapshot(ds, principalA, schoolA, BRIEFING_DATE);
        assertThat(created.ok()).isTrue();
        assertThat(created.created()).isTrue();
        assertThat(created.snapshot().id()).isPositive();
        assertThat(created.snapshot().unsubmittedSectionsCount()).isEqualTo(1);
        assertThat(created.snapshot().uncoveredSubCount()).isEqualTo(1);
        assertThat(created.snapshot().chronicMoversCount()).isEqualTo(1);
        assertThat(created.snapshot().clinicVisitsToday()).isEqualTo(3);
        assertThat(created.snapshot().behaviorIncidentsToday()).isEqualTo(3);
        assertThat(created.snapshot().lunchTotalMeals()).isEqualTo(14);

        assertAuditPresent("principal_briefing_snapshots", created.snapshot().id(), principalA);

        // Verify stored payload_json is aggregate-only (zero student PII, zero clinical text, zero USDA eligibility).
        String payloadJson = jdbc.sql("SELECT payload_json FROM dbo.principal_briefing_snapshots WHERE id = ?")
                .param(created.snapshot().id()).query(String.class).single();
        assertThat(payloadJson)
                .contains("\"lunchTotalMeals\":14")
                .doesNotContain("Maya")
                .doesNotContain("Quill")
                .doesNotContain("BR-A1")
                .doesNotContain(SECRET_CLINIC_ASSESSMENT)
                .doesNotContain(SECRET_USDA_BASIS)
                .doesNotContainIgnoringCase("eligibility")
                .doesNotContainIgnoringCase("reduced");

        // 2nd capture for the same (schoolA, BRIEFING_DATE) is idempotent: updates in place, same id, 1 row total.
        clock.advance(Duration.ofMinutes(2));
        SnapshotResult refreshed = briefingService.captureSnapshot(ds, principalA, schoolA, BRIEFING_DATE);
        assertThat(refreshed.ok()).isTrue();
        assertThat(refreshed.created()).isFalse();
        assertThat(refreshed.snapshot().id()).isEqualTo(created.snapshot().id());

        int snapshotRowsForSchoolA = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.principal_briefing_snapshots
                WHERE school_id = ? AND briefing_date = ?
                """).params(schoolA, Date.valueOf(BRIEFING_DATE)).query(Integer.class).single();
        assertThat(snapshotRowsForSchoolA).isEqualTo(1);

        // Also capture schoolB snapshot as districtAdmin to verify reporting view school scoping.
        SnapshotResult schoolBSnap = briefingService.captureSnapshot(ds, districtAdmin, schoolB, BRIEFING_DATE);
        assertThat(schoolBSnap.ok()).isTrue();

        // Query reporting_home.principal_briefing_v via sis_query for each role.
        String viewSql = "SELECT * FROM reporting_home.principal_briefing_v ORDER BY school_id ASC";

        SisQueryResult asPrincipalA = SIS_QUERY.queryAsUser(tenant, principalA, viewSql, QUERY_TIMEOUT);
        assertThat(asPrincipalA.rows()).hasSize(1);
        Map<String, Object> rowA = asPrincipalA.rows().getFirst();
        assertThat(((Number) rowA.get("school_id")).longValue()).isEqualTo(schoolA);
        assertThat(((Number) rowA.get("unsubmitted_sections_count")).intValue()).isEqualTo(1);
        assertThat(((Number) rowA.get("clinic_visits_today")).intValue()).isEqualTo(3);
        assertThat(((Number) rowA.get("behavior_incidents_today")).intValue()).isEqualTo(3);
        assertThat(((Number) rowA.get("lunch_total_meals")).intValue()).isEqualTo(14);
        assertThat(((Number) rowA.get("lunch_hot_total")).intValue()).isEqualTo(8);
        assertThat(((Number) rowA.get("lunch_excluded_absent_total")).intValue()).isEqualTo(1);

        // Verify reporting_home.principal_briefing_v exposes ZERO student PII, clinical, or USDA columns.
        for (String col : asPrincipalA.columns()) {
            String lower = col.toLowerCase(Locale.ROOT);
            assertThat(lower)
                    .as("aggregate-only view column %s", col)
                    .doesNotContain("student")
                    .doesNotContain("first_name")
                    .doesNotContain("last_name")
                    .doesNotContain("sis_id")
                    .doesNotContain("uic")
                    .doesNotContain("note")
                    .doesNotContain("assessment")
                    .doesNotContain("complaint")
                    .doesNotContain("eligib")
                    .doesNotContain("frl")
                    .doesNotContain("cep")
                    .doesNotContain("free_reduced");
        }

        // Principal B sees ONLY schoolB.
        SisQueryResult asPrincipalB = SIS_QUERY.queryAsUser(tenant, principalB, viewSql, QUERY_TIMEOUT);
        assertThat(asPrincipalB.rows()).hasSize(1);
        assertThat(((Number) asPrincipalB.rows().getFirst().get("school_id")).longValue()).isEqualTo(schoolB);

        // District admin sees BOTH schools.
        SisQueryResult asDistrictAdmin = SIS_QUERY.queryAsUser(tenant, districtAdmin, viewSql, QUERY_TIMEOUT);
        assertThat(asDistrictAdmin.rows()).hasSize(2);

        // Teacher without home.briefing_view sees ZERO rows.
        SisQueryResult asTeacher = SIS_QUERY.queryAsUser(tenant, teacherA, viewSql, QUERY_TIMEOUT);
        assertThat(asTeacher.rows()).isEmpty();
    }

    // ---- Helpers -------------------------------------------------------------------------------------------

    private static void seedOvernightChronicMover(long studentId, long schoolId) {
        LocalDate d = BRIEFING_DATE.minusDays(1);
        int seededPresent = 0;
        while (seededPresent < 9) {
            if (d.getDayOfWeek().getValue() <= 5) {
                jdbc.sql("""
                        INSERT INTO dbo.daily_attendances (
                            student_id, home_school_id, attendance_date, daily_status,
                            minutes_present, minutes_scheduled, attendance_ratio, clerk_override
                        ) VALUES (?, ?, ?, N'present', 360, 360, 1.0000, 0)
                        """).params(studentId, schoolId, Date.valueOf(d)).update();
                seededPresent++;
            }
            d = d.minusDays(1);
        }
        jdbc.sql("""
                INSERT INTO dbo.daily_attendances (
                    student_id, home_school_id, attendance_date, daily_status,
                    minutes_present, minutes_scheduled, attendance_ratio, clerk_override
                ) VALUES (?, ?, ?, N'absent_unexcused', 0, 360, 0.0000, 0)
                """).params(studentId, schoolId, Date.valueOf(BRIEFING_DATE)).update();
    }

    private static void assertAuditPresent(String tableName, long recordId, long expectedActor) throws SQLException {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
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
            long schoolId, long yearId, String sisId, String uic, String first, String last, String grade) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                        + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                        + first + "', N'" + last + "', '2017-04-12', N'" + grade + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary)
                VALUES (?, ?, ?, ?, '2026-08-25', N'active', 1)
                """).params(sid, schoolId, yearId, grade).update();
        return sid;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        MutableClock(Instant initial, ZoneId zone) {
            this.current = new AtomicReference<>(initial);
            this.zone = zone;
        }

        void setInstant(Instant instant) {
            current.set(instant);
        }

        void advance(Duration delta) {
            current.updateAndGet(i -> i.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(current.get(), zone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
