package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * The M2 district migrations (V007 and V008) on a real SQL Server 2022: the scheduling and attendance tables,
 * their seed codes, constraints and audit triggers, and the {@code reporting} views that {@code sis_query} reads
 * scheduling and attendance through, including the cross-campus (host school) boundary.
 *
 * <p>The fixture: Home High (H) offers secA and secB (taught by teacherA and teacherB) and secCenter, which is
 * taught at the Career Center (C) by hostTeacher. Other School (O) offers secO. Students one to four are enrolled
 * at H; four ("the visitor") sits in secB at H and in secCenter at C. Student five is enrolled at O.
 */
@Testcontainers
class M2SchedulingAttendanceMigrationTest {

    private static final String DB = "m2_district";
    private static final String DAY = "2026-09-14";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final int CHECK_OR_FK_VIOLATION = 547;
    private static final int UNIQUE_INDEX_VIOLATION = 2601;
    private static final int UNIQUE_CONSTRAINT_VIOLATION = 2627;
    private static final int PERMISSION_DENIED = 229;

    private static final List<String> VIEWS = List.of(
            "reporting.sections_v", "reporting.student_schedules_v",
            "reporting.attendance_records_v", "reporting.daily_attendances_v");

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest");

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static long districtId;
    private static long home;
    private static long center;
    private static long other;
    private static long schoolYear;
    private static long course;
    private static long period1;
    private static long codeP;
    private static long codeA;

    private static long districtAdmin;
    private static long homeRegistrar;
    private static long hostRegistrar;
    private static long teacherA;
    private static long teacherB;
    private static long hostTeacher;
    private static long unassigned;

    private static long secA;
    private static long secB;
    private static long secCenter;
    private static long secO;

    private static long s1;
    private static long s2;
    private static long s3;
    private static long visitor;
    private static long s5;

    private static int counter;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        createDatabase(DB);
        MIGRATOR.migrateDistrict(district(DB), dataSource());

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'm2', N'M2 District')");
        home = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Home High')");
        center = insert("INSERT INTO dbo.schools (district_id, name, entity_type) VALUES (" + districtId
                + ", N'Career Center', N'unique_education_provider')");
        other = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Other School')");
        schoolYear = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-2027', '2026-07-01', '2027-06-30', 1)");
        course = insert("INSERT INTO dbo.courses (district_id, course_code, title) VALUES (" + districtId
                + ", N'ENG9', N'English 9')");
        long bell = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES ("
                + home + ", " + schoolYear + ", N'Regular', 1)");
        period1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, "
                + "instructional_minutes, sort_order) VALUES (" + bell + ", 1, N'P1', N'Period 1', '08:00', '08:55', 55, 1)");
        codeP = id("SELECT id FROM dbo.attendance_codes WHERE code = N'P'");
        codeA = id("SELECT id FROM dbo.attendance_codes WHERE code = N'A'");

        districtAdmin = user("district-admin");
        homeRegistrar = user("home-registrar");
        hostRegistrar = user("host-registrar");
        teacherA = user("teacher-a");
        teacherB = user("teacher-b");
        hostTeacher = user("host-teacher");
        unassigned = user("unassigned");
        assign(districtAdmin, "district_admin", null);
        assign(homeRegistrar, "registrar", home);
        assign(hostRegistrar, "registrar", center);
        assign(teacherA, "teacher", home);
        assign(teacherB, "teacher", home);
        assign(hostTeacher, "teacher", center);

        secA = section(home, null, "A");
        secB = section(home, null, "B");
        secCenter = section(home, center, "CTR");
        secO = section(other, null, "O");
        teach(secA, teacherA);
        teach(secB, teacherB);
        teach(secCenter, hostTeacher);

        s1 = student(home);
        s2 = student(home);
        s3 = student(home);
        visitor = student(home);
        s5 = student(other);
        // The realistic cross-campus case: the visitor also holds a non-primary center_program enrollment at the
        // center. That must not give the center's office reach to the visitor's home-school rows.
        execute("UPDATE dbo.enrollments SET fte = 0.50 WHERE student_id = " + visitor);
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, fte, enrollment_role, "
                + "is_primary) VALUES (" + visitor + ", " + center + ", " + schoolYear + ", '2026-09-01', 0.50, "
                + "N'center_program', 0)");

        seat(s1, secA);
        seat(s2, secA);
        seat(s3, secB);
        seat(visitor, secB);
        seat(visitor, secCenter);
        seat(s5, secO);
    }

    // ---- migrations and seed ---------------------------------------------------------------------------------

    @Test
    void v007AndV008ApplyCleanlyWithRowVersioningAndNoSecurityPolicies() throws SQLException {
        assertThat(strings("SELECT version FROM dbo.flyway_schema_history WHERE success = 1 AND version IS NOT NULL "
                + "ORDER BY installed_rank")).startsWith("001", "002", "003", "004", "005", "006", "007", "008");
        assertThat(scalar("SELECT CAST(is_read_committed_snapshot_on AS INT) FROM sys.databases WHERE database_id = DB_ID()"))
                .isEqualTo(1);
        assertThat(scalar("SELECT COUNT(*) FROM sys.security_policies")).isEqualTo(0);

        for (String table : List.of("campus_travel_buffers", "bell_schedules", "bell_periods", "rotation_days",
                "courses", "sections", "section_teachers", "student_schedules", "attendance_codes",
                "attendance_records", "attendance_submissions", "daily_attendances", "absence_excuses",
                "todo_dismissals")) {
            assertThat(scalar("SELECT OBJECT_ID('dbo." + table + "', 'U')")).as(table).isNotNull();
        }
        for (String view : VIEWS) {
            assertThat(scalar("SELECT OBJECT_ID('" + view + "', 'V')")).as(view).isNotNull();
        }
        // V004's terms table gained its new columns rather than being recreated.
        assertThat(strings("SELECT name FROM sys.columns WHERE object_id = OBJECT_ID('dbo.terms') "
                + "AND name IN ('code', 'term_kind', 'is_current') ORDER BY name"))
                .containsExactly("code", "is_current", "term_kind");
    }

    @Test
    void noForeignKeyOnTheNewTablesCascades() throws SQLException {
        assertThat(strings("SELECT CONCAT(OBJECT_NAME(parent_object_id), '.', name) FROM sys.foreign_keys "
                + "WHERE delete_referential_action <> 0 AND OBJECT_NAME(parent_object_id) <> 'role_permissions'"))
                .isEmpty();
    }

    @Test
    void theStandardAttendanceCodesAreSeededOnceWithOneDefaultPresent() throws SQLException {
        assertThat(strings("SELECT CONCAT(code, ':', category COLLATE Latin1_General_100_CI_AS, ':', CAST(counts_as_present AS INT)) "
                + "FROM dbo.attendance_codes ORDER BY sort_order"))
                .containsExactly("P:present:1", "A:absent_unexcused:0", "E:absent_excused:0", "T:tardy:1",
                        "TE:tardy_excused:1", "SR:school_related:1", "ISS:suspended:1", "OSS:suspended:0");
        assertThat(strings("SELECT code FROM dbo.attendance_codes WHERE is_default_present = 1")).containsExactly("P");
        assertThat(strings("SELECT code FROM dbo.attendance_codes WHERE teacher_selectable = 1 ORDER BY sort_order"))
                .containsExactly("P", "A", "T");
        // Prove ck_attendance_codes_default_is_present (547) independently of the active filtered unique index (active = 0).
        assertThat(errorCode("INSERT INTO dbo.attendance_codes "
                + "(code, label, category, counts_as_present, counts_for_count_day, is_default_present, active, sort_order) "
                + "VALUES (N'T2', N'Tardy default', N'tardy', 1, 1, 1, 0, 89)"))
                .isEqualTo(CHECK_OR_FK_VIOLATION);
        // Prove ux_attendance_codes_one_default (2601) independently of the check constraint (valid present row).
        assertThat(errorCode("INSERT INTO dbo.attendance_codes "
                + "(code, label, category, counts_as_present, counts_for_count_day, is_default_present, sort_order) "
                + "VALUES (N'P2', N'Present alt', N'present', 1, 1, 1, 90)"))
                .isEqualTo(UNIQUE_INDEX_VIOLATION);
    }

    // ---- student history cannot be cascaded away -------------------------------------------------------------

    @Test
    void aStudentWithAnyAttendanceOrScheduleHistoryCannotBeDeleted() throws SQLException {
        // Insert students directly without dbo.enrollments rows so the NO ACTION refusal is proven by each V007 FK.
        long withSchedule = bareStudent(home, "NOACT-SCH");
        execute("INSERT INTO dbo.student_schedules (student_id, section_id, start_date) VALUES ("
                + withSchedule + ", " + secA + ", '2026-09-01')");

        long withMark = bareStudent(home, "NOACT-MRK");
        execute(markInsert(withMark, secA, home, codeP));

        long withDaily = bareStudent(home, "NOACT-DAY");
        execute(dailyInsert(withDaily, home, DAY));

        long withExcuse = bareStudent(home, "NOACT-EXC");
        execute(excuseInsert(withExcuse, home, null));

        for (long student : List.of(withSchedule, withMark, withDaily, withExcuse)) {
            assertThat(errorCode("DELETE FROM dbo.students WHERE id = " + student))
                    .as("delete of student " + student).isEqualTo(CHECK_OR_FK_VIOLATION);
        }
        assertThat(scalar("SELECT COUNT(*) FROM dbo.students WHERE id IN (" + withSchedule + ", " + withMark + ", "
                + withDaily + ", " + withExcuse + ")")).isEqualTo(4);
    }

    private static long bareStudent(long schoolId, String sisId) throws SQLException {
        return insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'" + sisId + "', N'Bare', N'History', N'10', N'active')");
    }

    // ---- audit triggers --------------------------------------------------------------------------------------

    @Test
    void multiRowInsertsAndUpdatesOnStudentSchedulesAreAuditedWithTheSessionActor() throws SQLException {
        long a = student(home);
        long b = student(home);
        auditedAs(9101,
                "INSERT INTO dbo.student_schedules (student_id, section_id, start_date) VALUES "
                        + "(" + a + ", " + secB + ", '2026-09-02'), (" + b + ", " + secB + ", '2026-09-02')",
                "UPDATE dbo.student_schedules SET status = N'dropped', end_date = '2026-10-01' "
                        + "WHERE student_id IN (" + a + ", " + b + ")");
        assertAudited("student_schedules", "SELECT id FROM dbo.student_schedules WHERE student_id IN (" + a + ", " + b + ")",
                9101, "status");
    }

    @Test
    void multiRowInsertsAndUpdatesOnAttendanceRecordsAreAuditedWithTheSessionActor() throws SQLException {
        long a = student(home);
        long b = student(home);
        // One statement for two rows, so the trigger sees both at once.
        auditedAs(9102,
                "INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date, attendance_code_id) "
                        + "VALUES (" + a + ", " + secA + ", " + home + ", '" + DAY + "', " + codeP + "), "
                        + "(" + b + ", " + secA + ", " + home + ", '" + DAY + "', " + codeP + ")",
                "UPDATE dbo.attendance_records SET attendance_code_id = " + codeA + ", clerk_locked = 1, "
                        + "locked_at = SYSUTCDATETIME() WHERE student_id IN (" + a + ", " + b + ")");
        assertAudited("attendance_records", "SELECT id FROM dbo.attendance_records WHERE student_id IN (" + a + ", " + b + ")",
                9102, "attendance_code_id");
        assertThat(strings("SELECT CONCAT(old_value, '->', new_value) FROM dbo.record_changes WHERE table_name = "
                + "N'attendance_records' AND column_name = N'clerk_locked' AND operation = 'UPDATE' AND record_id IN "
                + "(SELECT id FROM dbo.attendance_records WHERE student_id IN (" + a + ", " + b + "))"))
                .containsExactly("0->1", "0->1");
    }

    @Test
    void multiRowInsertsAndUpdatesOnDailyAttendancesAreAuditedWithTheSessionActor() throws SQLException {
        long a = student(home);
        long b = student(home);
        auditedAs(9103,
                "INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status) VALUES "
                        + "(" + a + ", " + home + ", '" + DAY + "', N'present'), "
                        + "(" + b + ", " + home + ", '" + DAY + "', N'present')",
                "UPDATE dbo.daily_attendances SET daily_status = N'absent_unexcused', attendance_ratio = 0.5000 "
                        + "WHERE student_id IN (" + a + ", " + b + ")");
        assertAudited("daily_attendances", "SELECT id FROM dbo.daily_attendances WHERE student_id IN (" + a + ", " + b + ")",
                9103, "daily_status");
    }

    @Test
    void multiRowInsertsAndUpdatesOnAbsenceExcusesAreAuditedWithTheSessionActor() throws SQLException {
        long a = student(home);
        long b = student(home);
        auditedAs(9104,
                excuseInsert(a, home, "sib-1") + ", "
                        + excuseValues(b, home, "sib-1"),
                "UPDATE dbo.absence_excuses SET status = N'approved', reviewed_at = SYSUTCDATETIME(), "
                        + "applied_attendance_code_id = " + codeA + " WHERE batch_token = N'sib-1'");
        assertAudited("absence_excuses", "SELECT id FROM dbo.absence_excuses WHERE student_id IN (" + a + ", " + b + ")",
                9104, "status");
    }

    // ---- sis_query views -------------------------------------------------------------------------------------

    @Test
    void aDistrictAdminSeesEverySectionScheduleMarkAndDailyRow() throws SQLException {
        seedMarksAndDailies();
        assertThat(sections(districtAdmin)).containsExactlyInAnyOrder(secA, secB, secCenter, secO);
        assertThat(scheduleStudents(districtAdmin, null))
                .containsAll(List.of(s1, s2, s3, visitor, s5));
        assertThat(markStudents(districtAdmin, null)).containsAll(List.of(s1, s2, s3, visitor, s5));
        assertThat(dailyStudents(districtAdmin)).containsAll(List.of(s1, s2, s3, visitor, s5));
    }

    @Test
    void aTeacherSeesOnlyTheirOwnSectionsSchedulesAndMarksAndNoDailyRows() throws SQLException {
        seedMarksAndDailies();
        assertThat(scheduleRows(teacherA)).containsExactlyInAnyOrder(s1 + "@" + secA, s2 + "@" + secA);
        assertThat(markRows(teacherA)).containsExactlyInAnyOrder(s1 + "@" + secA, s2 + "@" + secA);
        assertThat(count(teacherA, "reporting.student_schedules_v WHERE section_id <> " + secA)).isZero();
        assertThat(count(teacherA, "reporting.attendance_records_v WHERE section_id <> " + secA)).isZero();
        assertThat(count(teacherA, "reporting.daily_attendances_v")).isZero();
        // own_classes teacher sees only sections they actively teach, not other teachers' sections.
        assertThat(sections(teacherA)).containsExactly(secA);
    }

    @Test
    void hostSchoolStaffSeeVisitingStudentsOnlyInTheHostedSectionAndNeverTheirDailyRollup() throws SQLException {
        seedMarksAndDailies();
        for (long hostUser : List.of(hostTeacher, hostRegistrar)) {
            assertThat(sections(hostUser)).as("sections for " + hostUser).containsExactly(secCenter);
            assertThat(scheduleRows(hostUser)).as("schedules for " + hostUser)
                    .containsExactly(visitor + "@" + secCenter);
            assertThat(markRows(hostUser)).as("marks for " + hostUser).containsExactly(visitor + "@" + secCenter);
            // Not the visitor's home-school sections, and not the home school's daily record.
            assertThat(count(hostUser, "reporting.student_schedules_v WHERE section_id = " + secB)).isZero();
            assertThat(count(hostUser, "reporting.attendance_records_v WHERE section_id = " + secB)).isZero();
            assertThat(count(hostUser, "reporting.daily_attendances_v")).as("daily for " + hostUser).isZero();
        }
    }

    @Test
    void theHomeSchoolOfficeSeesItsStudentsEverywhereIncludingTheHostedSectionAndTheirDailyRollup()
            throws SQLException {
        seedMarksAndDailies();
        assertThat(scheduleRows(homeRegistrar)).contains(visitor + "@" + secCenter, visitor + "@" + secB)
                .doesNotContain(s5 + "@" + secO);
        assertThat(dailyStudents(homeRegistrar)).contains(s1, s2, s3, visitor).doesNotContain(s5);
        assertThat(sections(homeRegistrar)).contains(secA, secB, secCenter).doesNotContain(secO);
    }

    @Test
    void aUserWithNoAssignmentSeesNothing() throws SQLException {
        seedMarksAndDailies();
        for (String view : VIEWS) {
            assertThat(count(unassigned, view)).as(view).isZero();
        }
    }

    @Test
    void anEndedAssignmentAnInactiveUserOrAnEndedTeachingRowRevokesReach() throws SQLException {
        seedMarksAndDailies();
        long ended = user("ended-teacher");
        assign(ended, "teacher", home);
        teach(secA, ended);
        execute("UPDATE dbo.user_role_assignments SET active = 0, ended_at = SYSUTCDATETIME() WHERE user_id = " + ended);

        long inactive = user("inactive-teacher");
        assign(inactive, "teacher", home);
        teach(secA, inactive);
        execute("UPDATE dbo.users SET status = N'inactive' WHERE id = " + inactive);

        for (long revoked : List.of(ended, inactive)) {
            for (String view : VIEWS) {
                assertThat(count(revoked, view)).as(view + " for " + revoked).isZero();
            }
        }

        long dropped = user("dropped-teacher");
        assign(dropped, "teacher", home);
        teach(secA, dropped);
        assertThat(count(dropped, "reporting.student_schedules_v WHERE student_id IN (" + s1 + ", " + s2 + ")"))
                .isEqualTo(2);
        execute("UPDATE dbo.section_teachers SET active = 0, ends_on = '2026-09-30' WHERE user_id = " + dropped);
        assertThat(count(dropped, "reporting.student_schedules_v")).isZero();
        assertThat(count(dropped, "reporting.attendance_records_v")).isZero();

        // Past ends_on or future starts_on with active = 1 must also revoke section & roster reach (C1).
        long pastSub = user("past-sub");
        assign(pastSub, "teacher", home);
        execute("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, ends_on, active) "
                + "VALUES (" + secA + ", " + pastSub + ", N'substitute', '2020-01-01', '2020-01-05', 1)");
        assertThat(count(pastSub, "reporting.sections_v")).isZero();
        assertThat(count(pastSub, "reporting.student_schedules_v")).isZero();
        assertThat(count(pastSub, "reporting.attendance_records_v")).isZero();

        long futureSub = user("future-sub");
        assign(futureSub, "teacher", home);
        execute("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, ends_on, active) "
                + "VALUES (" + secA + ", " + futureSub + ", N'substitute', '2099-01-01', '2099-01-05', 1)");
        assertThat(count(futureSub, "reporting.sections_v")).isZero();
        assertThat(count(futureSub, "reporting.student_schedules_v")).isZero();
        assertThat(count(futureSub, "reporting.attendance_records_v")).isZero();
    }

    @Test
    void aSessionThatNamesNoUserOrABlankOneSeesNoRows() throws SQLException {
        seedMarksAndDailies();
        for (String naming : List.of("", "EXEC sp_set_session_context N'sis_user_id', N'', @read_only = 1",
                "EXEC sp_set_session_context N'sis_user_id', N'not-a-number', @read_only = 1")) {
            try (Connection connection = connect(); Statement sql = connection.createStatement()) {
                if (!naming.isEmpty()) {
                    sql.execute(naming);
                }
                sql.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
                for (String view : VIEWS) {
                    try (ResultSet rows = sql.executeQuery("SELECT COUNT(*) FROM " + view)) {
                        rows.next();
                        assertThat(rows.getInt(1)).as(view + " after [" + naming + "]").isZero();
                    }
                }
            }
        }
    }

    @Test
    void sisQueryIsDeniedTheBaseTablesAndTheHelpers() {
        for (String sql : List.of("SELECT * FROM dbo.attendance_records", "SELECT * FROM dbo.student_schedules",
                "SELECT * FROM dbo.daily_attendances", "SELECT * FROM dbo.sections",
                "SELECT * FROM sis_internal.session_grants()")) {
            SisQueryException refused = catchThrowableOfType(SisQueryException.class,
                    () -> RUNNER.queryAsUser(district(DB), districtAdmin, sql, TIMEOUT));
            assertThat(refused).as(sql).isNotNull();
            assertThat(refused.sqlErrorCode()).as(sql).isEqualTo(PERMISSION_DENIED);
        }
    }

    // ---- constraints -----------------------------------------------------------------------------------------

    @Test
    void uniqueConstraintsHold() throws SQLException {
        long a = student(home);
        execute(markInsert(a, secA, home, codeP));
        assertThat(errorCode(markInsert(a, secA, home, codeA))).isIn(UNIQUE_CONSTRAINT_VIOLATION, UNIQUE_INDEX_VIOLATION);

        execute(dailyInsert(a, home, "2026-09-15"));
        assertThat(errorCode(dailyInsert(a, home, "2026-09-15"))).isIn(UNIQUE_CONSTRAINT_VIOLATION, UNIQUE_INDEX_VIOLATION);

        String rotation = "INSERT INTO dbo.rotation_days (school_id, school_year_id, calendar_date, day_code) VALUES ("
                + home + ", " + schoolYear + ", '2026-09-16', N'A')";
        execute(rotation);
        assertThat(errorCode(rotation)).isIn(UNIQUE_CONSTRAINT_VIOLATION, UNIQUE_INDEX_VIOLATION);

        String submission = "INSERT INTO dbo.attendance_submissions (section_id, attendance_date, submitted_by_user_id, "
                + "student_count) VALUES (" + secB + ", '2026-09-16', " + teacherB + ", 2)";
        execute(submission);
        assertThat(errorCode(submission)).isIn(UNIQUE_CONSTRAINT_VIOLATION, UNIQUE_INDEX_VIOLATION);

        String dismissal = "INSERT INTO dbo.todo_dismissals (user_id, todo_key) VALUES (" + teacherA
                + ", N'attendance_not_taken:section:" + secA + "')";
        execute(dismissal);
        assertThat(errorCode(dismissal)).isIn(UNIQUE_CONSTRAINT_VIOLATION, UNIQUE_INDEX_VIOLATION);
    }

    @Test
    void checkConstraintsHold() throws SQLException {
        long bell = id("SELECT TOP (1) id FROM dbo.bell_schedules");
        assertThat(errorCode("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, "
                + "ends_at, instructional_minutes, sort_order) VALUES (" + bell + ", 9, N'BAD', N'Bad', '10:00', '09:00', "
                + "0, 9)")).isEqualTo(CHECK_OR_FK_VIOLATION);
        long a = student(home);
        assertThat(errorCode("INSERT INTO dbo.absence_excuses (student_id, school_id, start_date, end_date, "
                + "reason_category) VALUES (" + a + ", " + home + ", '2026-09-10', '2026-09-09', N'illness')"))
                .isEqualTo(CHECK_OR_FK_VIOLATION);
        assertThat(errorCode("INSERT INTO dbo.campus_travel_buffers (from_school_id, to_school_id, travel_minutes) "
                + "VALUES (" + home + ", " + center + ", -5)")).isEqualTo(CHECK_OR_FK_VIOLATION);
        assertThat(errorCode("INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, "
                + "daily_status) VALUES (" + a + ", " + home + ", '2026-09-20', N'sort_of_here')"))
                .isEqualTo(CHECK_OR_FK_VIOLATION);
    }

    // ---- fixture helpers -------------------------------------------------------------------------------------

    private static boolean marksSeeded;

    private static synchronized void seedMarksAndDailies() throws SQLException {
        if (marksSeeded) {
            return;
        }
        execute(markInsert(s1, secA, home, codeP));
        execute(markInsert(s2, secA, home, codeA));
        execute(markInsert(s3, secB, home, codeP));
        execute(markInsert(visitor, secB, home, codeP));
        execute(markInsert(visitor, secCenter, center, codeP));
        execute(markInsert(s5, secO, other, codeP));
        for (long student : List.of(s1, s2, s3, visitor)) {
            execute(dailyInsert(student, home, DAY));
        }
        execute(dailyInsert(s5, other, DAY));
        marksSeeded = true;
    }

    private static long user(String name) throws SQLException {
        return insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + name + "@m2.test', N'" + name + "')");
    }

    private static void assign(long user, String roleKey, Long school) throws SQLException {
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT " + user + ", id, "
                + (school == null ? "NULL" : school) + " FROM dbo.roles WHERE role_key = N'" + roleKey + "'");
    }

    private static long section(long school, Long host, String number) throws SQLException {
        return insert("INSERT INTO dbo.sections (school_year_id, school_id, host_school_id, course_id, section_number, "
                + "bell_period_id) VALUES (" + schoolYear + ", " + school + ", " + (host == null ? "NULL" : host) + ", "
                + course + ", N'" + number + "', " + period1 + ")");
    }

    private static void teach(long section, long user) throws SQLException {
        execute("INSERT INTO dbo.section_teachers (section_id, user_id) VALUES (" + section + ", " + user + ")");
    }

    private static long student(long school) throws SQLException {
        int n;
        synchronized (M2SchedulingAttendanceMigrationTest.class) {
            n = ++counter;
        }
        long student = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) VALUES ("
                + school + ", N'M2-" + n + "', N'Student', N'Number" + n + "')");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date) VALUES ("
                + student + ", " + school + ", " + schoolYear + ", '2026-09-01')");
        return student;
    }

    private static void seat(long student, long section) throws SQLException {
        execute("INSERT INTO dbo.student_schedules (student_id, section_id, start_date) VALUES ("
                + student + ", " + section + ", '2026-09-01')");
    }

    private static String markInsert(long student, long section, long school, long code) {
        return "INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date, "
                + "attendance_code_id) VALUES (" + student + ", " + section + ", " + school + ", '" + DAY + "', "
                + code + ")";
    }

    private static String dailyInsert(long student, long school, String date) {
        return "INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status) VALUES ("
                + student + ", " + school + ", '" + date + "', N'present')";
    }

    private static String excuseInsert(long student, long school, String batch) {
        return "INSERT INTO dbo.absence_excuses (student_id, school_id, batch_token, start_date, end_date, "
                + "reason_category, submitted_by_name) VALUES " + excuseValues(student, school, batch);
    }

    private static String excuseValues(long student, long school, String batch) {
        return "(" + student + ", " + school + ", " + (batch == null ? "NULL" : "N'" + batch + "'")
                + ", '2026-09-14', '2026-09-15', N'illness', N'A Parent')";
    }

    /** Runs the insert and then the update (when given) on one connection whose session names {@code actor}. */
    private static void auditedAs(long actor, String insert, String update) throws SQLException {
        try (Connection connection = connect(); Statement sql = connection.createStatement()) {
            sql.execute("EXEC sp_set_session_context N'sis_actor_user_id', " + actor);
            sql.execute(insert);
            if (update != null) {
                sql.execute(update);
            }
        }
    }

    /**
     * Both records got INSERT rows and an UPDATE row for {@code updatedColumn}, every one naming {@code actor}.
     */
    private static void assertAudited(String table, String idsSql, long actor, String updatedColumn)
            throws SQLException {
        List<String> ids = strings(idsSql);
        assertThat(ids).hasSize(2);
        String inIds = String.join(", ", ids);
        assertThat(strings("SELECT DISTINCT CAST(record_id AS NVARCHAR(20)) FROM dbo.record_changes WHERE table_name = N'"
                + table + "' AND operation = 'INSERT' AND record_id IN (" + inIds + ")")).hasSize(2);
        assertThat(strings("SELECT CAST(record_id AS NVARCHAR(20)) FROM dbo.record_changes WHERE table_name = N'"
                + table + "' AND operation = 'UPDATE' AND column_name = N'" + updatedColumn + "' AND record_id IN ("
                + inIds + ")")).hasSize(2);
        assertThat(strings("SELECT DISTINCT ISNULL(CAST(actor_user_id AS NVARCHAR(20)), 'null') FROM dbo.record_changes "
                + "WHERE table_name = N'" + table + "' AND record_id IN (" + inIds + ")"))
                .containsExactly(String.valueOf(actor));
    }

    // ---- sis_query helpers -----------------------------------------------------------------------------------

    private static SisQueryResult asUser(long user, String sql) {
        return RUNNER.queryAsUser(district(DB), user, sql, TIMEOUT);
    }

    private static int count(long user, String fromClause) {
        Object n = asUser(user, "SELECT COUNT(*) AS n FROM " + fromClause).rows().get(0).get("n");
        return ((Number) n).intValue();
    }

    private static List<Long> sections(long user) {
        return longs(asUser(user, "SELECT id FROM reporting.sections_v"), "id");
    }

    private static List<Long> scheduleStudents(long user, Long section) {
        return longs(asUser(user, "SELECT student_id FROM reporting.student_schedules_v"
                + (section == null ? "" : " WHERE section_id = " + section)), "student_id");
    }

    private static List<Long> markStudents(long user, Long section) {
        return longs(asUser(user, "SELECT student_id FROM reporting.attendance_records_v"
                + (section == null ? "" : " WHERE section_id = " + section)), "student_id");
    }

    private static List<Long> dailyStudents(long user) {
        return longs(asUser(user, "SELECT student_id FROM reporting.daily_attendances_v"), "student_id");
    }

    private static List<String> scheduleRows(long user) {
        return pairs(asUser(user, "SELECT student_id, section_id FROM reporting.student_schedules_v "
                + "WHERE student_id IN (" + s1 + ", " + s2 + ", " + s3 + ", " + visitor + ", " + s5 + ")"));
    }

    private static List<String> markRows(long user) {
        return pairs(asUser(user, "SELECT student_id, section_id FROM reporting.attendance_records_v "
                + "WHERE student_id IN (" + s1 + ", " + s2 + ", " + s3 + ", " + visitor + ", " + s5 + ")"));
    }

    private static List<Long> longs(SisQueryResult result, String column) {
        List<Long> values = new ArrayList<>();
        for (Map<String, Object> row : result.rows()) {
            values.add(((Number) row.get(column)).longValue());
        }
        return values;
    }

    private static List<String> pairs(SisQueryResult result) {
        List<String> values = new ArrayList<>();
        for (Map<String, Object> row : result.rows()) {
            values.add(((Number) row.get("student_id")).longValue() + "@" + ((Number) row.get("section_id")).longValue());
        }
        return values;
    }

    // ---- JDBC helpers ----------------------------------------------------------------------------------------

    private static long id(String sql) throws SQLException {
        return ((Number) scalar(sql)).longValue();
    }

    private static int errorCode(String sql) throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException refused) {
            return refused.getErrorCode();
        }
        throw new AssertionError("Expected SQL Server to refuse: " + sql);
    }

    private static List<String> strings(String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection connection = connect();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }

    private static Object scalar(String sql) throws SQLException {
        try (Connection connection = connect();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).as("a row from: " + sql).isTrue();
            return rows.getObject(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static long insert(String insert) throws SQLException {
        try (Connection connection = connect();
                PreparedStatement statement = connection.prepareStatement(insert, Statement.RETURN_GENERATED_KEYS)) {
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private static void createDatabase(String database) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                        SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(jdbcUrl(DB), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
    }

    private static org.springframework.jdbc.datasource.DriverManagerDataSource dataSource() {
        return new org.springframework.jdbc.datasource.DriverManagerDataSource(
                jdbcUrl(DB), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
    }

    private static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }

    private static TenantDescriptor district(String database) {
        return new TenantDescriptor("m2-district", "District M2", Set.of("m2-district.test"), jdbcUrl(database),
                null, SQL_SERVER.getUsername(), SQL_SERVER.getPassword(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }
}
