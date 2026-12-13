package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * The M1 district migrations (V004 to V006) on a real SQL Server 2022: topology, roles and their seed,
 * state-neutral student and enrollment columns, the FTE guard, the one-primary-enrollment rule, the audit
 * triggers on the new tables, the auth tables, and {@link ActorContextConnection} never leaking an actor
 * from one pooled borrow to the next.
 */
@Testcontainers
class M1SchemaAndTriggersTest {

    private static final String DB = "m1_district";

    private static final int CHECK_OR_FK_VIOLATION = 547;
    private static final int UNIQUE_INDEX_VIOLATION = 2601;
    private static final int UNIQUE_CONSTRAINT_VIOLATION = 2627;
    private static final int FTE_OVER_ONE = 51010;
    private static final int NONPUBLIC_FTE_OVER_CAP = 51011;
    private static final int DEADLOCK_VICTIM = 1205;

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest");

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();

    private static long districtId;
    private static long schoolOne;
    private static long schoolTwo;
    private static long schoolYear;
    private static long staffUser;
    private static int studentCounter;

    /** One physical connection, so every borrow is provably the same SQL Server session. */
    private static HikariDataSource singleConnectionPool;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        createDatabase(DB);
        MIGRATOR.migrateDistrict(district("m1-district", DB), dataSource(DB));

        districtId = insertReturningId(DB, "INSERT INTO dbo.districts (slug, name) VALUES (N'm1', N'M1 District')");
        long campus = insertReturningId(DB, "INSERT INTO dbo.campuses (district_id, name) VALUES ("
                + districtId + ", N'Main Campus')");
        schoolOne = insertReturningId(DB, "INSERT INTO dbo.schools (district_id, name, campus_id, entity_type) "
                + "VALUES (" + districtId + ", N'Canton High', " + campus + ", N'lea_school')");
        schoolTwo = insertReturningId(DB, "INSERT INTO dbo.schools (district_id, name) VALUES ("
                + districtId + ", N'Ford Career Center')");
        schoolYear = insertReturningId(DB, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-2027', '2026-07-01', '2027-06-30', 1)");
        staffUser = insertReturningId(DB, "INSERT INTO dbo.users (email, display_name, state_staff_id) "
                + "VALUES (N'registrar@m1.test', N'Registrar', N'1234567890')");

        singleConnectionPool = new HikariDataSource();
        singleConnectionPool.setJdbcUrl(jdbcUrl(DB));
        singleConnectionPool.setUsername(SQL_SERVER.getUsername());
        singleConnectionPool.setPassword(SQL_SERVER.getPassword());
        singleConnectionPool.setMaximumPoolSize(1);
        singleConnectionPool.setMinimumIdle(1);
    }

    @AfterAll
    static void closePool() {
        if (singleConnectionPool != null) {
            singleConnectionPool.close();
        }
    }

    // ---- migrations ------------------------------------------------------------------------------

    @Test
    void v004ToV006AreAppliedAfterTheM0aMigrations() throws SQLException {
        assertThat(strings(DB, "SELECT version FROM dbo.flyway_schema_history WHERE success = 1 AND version IS NOT NULL "
                + "ORDER BY installed_rank")).containsExactly("001", "002", "003", "004", "005", "006");

        for (String table : List.of("campuses", "school_years", "terms", "calendar_days", "school_program_links",
                "permissions", "roles", "role_permissions", "user_role_assignments", "district_modules",
                "households", "household_members", "guardians", "student_guardians", "emergency_contacts",
                "auth_identities", "otp_challenges", "totp_credentials", "recovery_codes", "district_oidc_configs",
                "edlink_import_runs")) {
            assertThat(scalar(DB, "SELECT OBJECT_ID('dbo." + table + "', 'U')")).as(table).isNotNull();
        }
        // Still no row-level security anywhere: scoping stays in views and in Java.
        assertThat(scalar(DB, "SELECT COUNT(*) FROM sys.security_policies")).isEqualTo(0);
    }

    @Test
    void anExistingUicIsCopiedIntoStateStudentIdWhenV005Runs() throws SQLException {
        String db = "m1_backfill";
        createDatabase(db);
        execute(db, "ALTER DATABASE " + db + " SET READ_COMMITTED_SNAPSHOT ON WITH ROLLBACK IMMEDIATE");
        execute(db, "ALTER DATABASE " + db + " SET ALLOW_SNAPSHOT_ISOLATION ON");
        Flyway.configure().dataSource(dataSource(db)).locations("classpath:db/migration/district")
                .target("3").load().migrate();
        long district = insertReturningId(db, "INSERT INTO dbo.districts (slug, name) VALUES (N'b', N'B')");
        long school = insertReturningId(db, "INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'S')");
        execute(db, "INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name) VALUES "
                + "(" + school + ", N'OLD-1', N'1111111111', N'Old', N'One'), "
                + "(" + school + ", N'OLD-2', NULL, N'Old', N'Two')");
        long student = ((Number) scalar(db, "SELECT id FROM dbo.students WHERE sis_id = N'OLD-1'")).longValue();
        execute(db, "INSERT INTO dbo.enrollments (student_id, school_id, start_date) VALUES ("
                + student + ", " + school + ", '2026-09-01')");
        long two = ((Number) scalar(db, "SELECT id FROM dbo.students WHERE sis_id = N'OLD-2'")).longValue();
        execute(db, "INSERT INTO dbo.enrollments (student_id, school_id, start_date) VALUES "
                + "(" + two + ", " + school + ", '2026-09-03'), (" + two + ", " + school + ", '2026-08-20')");

        MIGRATOR.migrateDistrict(district("m1-backfill", db), dataSource(db));

        assertThat(scalar(db, "SELECT state_student_id FROM dbo.students WHERE sis_id = N'OLD-1'")).isEqualTo("1111111111");
        assertThat(scalar(db, "SELECT state_student_id FROM dbo.students WHERE sis_id = N'OLD-2'")).isNull();
        assertThat(scalar(db, "SELECT state_fields_json FROM dbo.students WHERE sis_id = N'OLD-2'")).isEqualTo("{}");
        // An M0a enrollment keeps working: a full-time home primary enrollment with no year yet.
        assertThat(scalar(db, "SELECT CONCAT(enrollment_role, ' ', fte, ' ', CAST(is_primary AS INT)) "
                + "FROM dbo.enrollments WHERE student_id = " + student)).isEqualTo("home 1.00 1");
        // A student who already had two open enrollments keeps only the earliest as primary.
        long twice = ((Number) scalar(db, "SELECT id FROM dbo.students WHERE sis_id = N'OLD-2'")).longValue();
        assertThat(strings(db, "SELECT CONCAT(start_date, ' ', CAST(is_primary AS INT)) FROM dbo.enrollments "
                + "WHERE student_id = " + twice + " ORDER BY start_date"))
                .containsExactly("2026-08-20 1", "2026-09-03 0");
    }

    // ---- topology, roles, modules ----------------------------------------------------------------

    @Test
    void theTenBuiltInRolesAreSeededWithTheirReach() throws SQLException {
        assertThat(strings(DB, "SELECT CONCAT(role_key, N':', reach COLLATE Latin1_General_100_CI_AS) FROM dbo.roles WHERE built_in = 1 ORDER BY role_key"))
                .containsExactly(
                        "attendance_clerk:open_enrollments",
                        "case_manager:iep_caseload",
                        "counselor:caseload",
                        "data_admin:all_enrollments",
                        "district_admin:all_enrollments",
                        "pupil_accountant:all_enrollments",
                        "registrar:open_enrollments",
                        "school_admin:open_enrollments",
                        "sped_director:all_enrollments",
                        "teacher:own_classes");
    }

    @Test
    void reachScopeRuleAndAssignableByAreConstrained() throws SQLException {
        assertThat(errorCode(DB, "INSERT INTO dbo.roles (role_key, name, reach) VALUES (N'x1', N'X1', N'plan_caseload')"))
                .isEqualTo(CHECK_OR_FK_VIOLATION);
        assertThat(errorCode(DB, "INSERT INTO dbo.roles (role_key, name, reach, scope_rule) "
                + "VALUES (N'x2', N'X2', N'none', N'anywhere')")).isEqualTo(CHECK_OR_FK_VIOLATION);
        assertThat(errorCode(DB, "INSERT INTO dbo.roles (role_key, name, reach, assignable_by) "
                + "VALUES (N'x3', N'X3', N'none', N'teachers')")).isEqualTo(CHECK_OR_FK_VIOLATION);
        // Role names are unique ignoring case.
        assertThat(errorCode(DB, "INSERT INTO dbo.roles (role_key, name, reach) VALUES (N'x4', N'TEACHER', N'none')"))
                .isEqualTo(UNIQUE_INDEX_VIOLATION);
    }

    @Test
    void builtInRolesHoldTheirDefaultPermissionsFromTheCatalog() throws SQLException {
        assertThat(strings(DB, "SELECT rp.permission_key FROM dbo.role_permissions rp JOIN dbo.roles r ON r.id = rp.role_id "
                + "WHERE r.role_key = N'teacher' ORDER BY rp.permission_key"))
                .containsExactly("sped.view_accommodations", "todos.absence_streak_unverified",
                        "todos.attendance_not_taken", "todos.grade_sliding", "todos.marks_due",
                        "todos.schedule_change", "todos.tardies_piling_up");
        assertThat(strings(DB, "SELECT rp.permission_key FROM dbo.role_permissions rp JOIN dbo.roles r ON r.id = rp.role_id "
                + "WHERE r.role_key = N'district_admin'"))
                .contains("roles.edit", "staff.manage", "district.settings");
        assertThat(scalar(DB, "SELECT COUNT(*) FROM dbo.permissions")).isEqualTo(46);
        assertThat(scalar(DB, "SELECT COUNT(*) FROM dbo.permissions WHERE sensitive = 1")).isEqualTo(7);
        // A role can only hold a permission that is in the catalog.
        long teacher = roleId("teacher");
        assertThat(errorCode(DB, "INSERT INTO dbo.role_permissions (role_id, permission_key) VALUES ("
                + teacher + ", N'students.delete_everything')")).isEqualTo(CHECK_OR_FK_VIOLATION);
    }

    @Test
    void schoolsHaveAnEntityTypeAndCampusAndCalendarDaysAreUniquePerSchoolAndDate() throws SQLException {
        assertThat(scalar(DB, "SELECT entity_type FROM dbo.schools WHERE id = " + schoolTwo)).isEqualTo("lea_school");
        assertThat(errorCode(DB, "UPDATE dbo.schools SET entity_type = N'mall' WHERE id = " + schoolTwo))
                .isEqualTo(CHECK_OR_FK_VIOLATION);

        execute(DB, "INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date) VALUES ("
                + schoolYear + ", " + schoolOne + ", '2026-09-02')");
        assertThat(errorCode(DB, "INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date) VALUES ("
                + schoolYear + ", " + schoolOne + ", '2026-09-02')")).isEqualTo(UNIQUE_INDEX_VIOLATION);
        // Only one current school year.
        assertThat(errorCode(DB, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2027-2028', '2027-07-01', '2028-06-30', 1)")).isEqualTo(UNIQUE_INDEX_VIOLATION);
        assertThat(errorCode(DB, "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + schoolYear + ", N'Backwards', '2026-12-01', '2026-09-01')")).isEqualTo(CHECK_OR_FK_VIOLATION);

        execute(DB, "INSERT INTO dbo.school_program_links (sending_school_id, host_school_id, program_name, "
                + "travel_buffer_minutes) VALUES (" + schoolOne + ", " + schoolTwo + ", N'Welding', 15)");
        assertThat(errorCode(DB, "INSERT INTO dbo.school_program_links (sending_school_id, host_school_id, program_name) "
                + "VALUES (" + schoolOne + ", " + schoolOne + ", N'Self')")).isEqualTo(CHECK_OR_FK_VIOLATION);
    }

    @Test
    void districtModulesAreSeededAndToggleable() throws SQLException {
        assertThat(strings(DB, "SELECT module_key FROM dbo.district_modules ORDER BY module_key"))
                .contains("special_ed", "outreach", "county_hub");
        assertThat(scalar(DB, "SELECT CAST(enabled AS INT) FROM dbo.district_modules WHERE module_key = N'county_hub'"))
                .isEqualTo(0);
    }

    // ---- students: state-neutral identity ----------------------------------------------------------

    @Test
    void stateStudentIdIsUniqueWhenPresentAndStateFieldsMustBeJson() throws SQLException {
        long a = newStudent();
        long b = newStudent();
        execute(DB, "UPDATE dbo.students SET state_student_id = N'5550001111' WHERE id = " + a);
        assertThat(errorCode(DB, "UPDATE dbo.students SET state_student_id = N'5550001111' WHERE id = " + b))
                .isEqualTo(UNIQUE_INDEX_VIOLATION);
        assertThat(errorCode(DB, "UPDATE dbo.students SET state_fields_json = N'{not json' WHERE id = " + b))
                .isEqualTo(CHECK_OR_FK_VIOLATION);
        assertThat(errorCode(DB, "UPDATE dbo.students SET multiple_birth_order = 12 WHERE id = " + b))
                .isEqualTo(CHECK_OR_FK_VIOLATION);
        execute(DB, "UPDATE dbo.students SET state_fields_json = N'{\"early_middle_college\":true}', "
                + "middle_name = N'Ann', generation_code = N'Jr', graduation_cohort_year = 2030 WHERE id = " + b);

        assertThat(changes("students", b, "UPDATE")).contains(
                "UPDATE middle_name null -> Ann by null",
                "UPDATE generation_code null -> Jr by null",
                "UPDATE graduation_cohort_year null -> 2030 by null",
                "UPDATE state_fields_json {} -> {\"early_middle_college\":true} by null");
    }

    @Test
    void stateStaffIdIsUniqueWhenPresent() throws SQLException {
        execute(DB, "INSERT INTO dbo.users (email, display_name) VALUES (N'nopic1@m1.test', N'No PIC 1'), "
                + "(N'nopic2@m1.test', N'No PIC 2')");
        assertThat(errorCode(DB, "INSERT INTO dbo.users (email, display_name, state_staff_id) "
                + "VALUES (N'dup@m1.test', N'Dup', N'1234567890')")).isEqualTo(UNIQUE_INDEX_VIOLATION);
    }

    // ---- enrollments: FTE guard and one primary ------------------------------------------------------

    @Test
    void activeFteAboveOneIsRejectedEvenWhenSplitAcrossSchools() throws SQLException {
        long student = newStudent();
        enroll(student, schoolOne, "1.00", "home", true);

        assertThat(errorCode(DB, enrollmentInsert(student, schoolTwo, "0.05", "operating_shared_time", false)))
                .isEqualTo(FTE_OVER_ONE);
        assertThat(scalar(DB, "SELECT COUNT(*) FROM dbo.enrollments WHERE student_id = " + student)).isEqualTo(1);

        // Lowering the home FTE makes room for a shared-time block.
        execute(DB, "UPDATE dbo.enrollments SET fte = 0.80 WHERE student_id = " + student);
        enroll(student, schoolTwo, "0.20", "operating_shared_time", false);
        assertThat(errorCode(DB, "UPDATE dbo.enrollments SET fte = 0.25 WHERE student_id = " + student
                + " AND school_id = " + schoolTwo)).isEqualTo(FTE_OVER_ONE);
    }

    @Test
    void oneStatementInsertingSeveralEnrollmentsIsCheckedAsAWhole() throws SQLException {
        long student = newStudent();
        assertThat(errorCode(DB, "INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, fte, "
                + "enrollment_role, is_primary) VALUES "
                + "(" + student + ", " + schoolOne + ", " + schoolYear + ", '2026-09-01', 0.60, N'home', 1), "
                + "(" + student + ", " + schoolTwo + ", " + schoolYear + ", '2026-09-01', 0.50, N'center_program', 0)"))
                .isEqualTo(FTE_OVER_ONE);
        assertThat(scalar(DB, "SELECT COUNT(*) FROM dbo.enrollments WHERE student_id = " + student)).isEqualTo(0);
    }

    @Test
    void closedEnrollmentsDoNotCountTowardTheFte() throws SQLException {
        long student = newStudent();
        enroll(student, schoolOne, "1.00", "home", true);
        execute(DB, "UPDATE dbo.enrollments SET end_date = '2026-10-15', exit_code = N'08', status = N'withdrawn' "
                + "WHERE student_id = " + student);

        enroll(student, schoolTwo, "1.00", "home", true);
        assertThat(scalar(DB, "SELECT COUNT(*) FROM dbo.enrollments WHERE student_id = " + student)).isEqualTo(2);
    }

    @Test
    void nonpublicSharedTimeIsCappedAtThreeQuarters() throws SQLException {
        long student = newStudent();
        assertThat(errorCode(DB, enrollmentInsert(student, schoolOne, "0.80", "nonpublic_shared_time", true)))
                .isEqualTo(NONPUBLIC_FTE_OVER_CAP);
        enroll(student, schoolOne, "0.75", "nonpublic_shared_time", true);
        assertThat(errorCode(DB, "UPDATE dbo.enrollments SET fte = 0.76 WHERE student_id = " + student))
                .isEqualTo(NONPUBLIC_FTE_OVER_CAP);
    }

    @Test
    void enrollmentRoleAndFteRangeAreConstrained() throws SQLException {
        long student = newStudent();
        assertThat(errorCode(DB, enrollmentInsert(student, schoolOne, "0.50", "visiting", true)))
                .isEqualTo(CHECK_OR_FK_VIOLATION);
        assertThat(errorCode(DB, enrollmentInsert(student, schoolOne, "-0.10", "home", true)))
                .isEqualTo(CHECK_OR_FK_VIOLATION);
    }

    @Test
    void aStudentHasAtMostOneOpenPrimaryEnrollmentPerYear() throws SQLException {
        long student = newStudent();
        enroll(student, schoolOne, "0.50", "home", true);

        assertThat(errorCode(DB, enrollmentInsert(student, schoolTwo, "0.50", "home", true)))
                .isEqualTo(UNIQUE_INDEX_VIOLATION);

        // A non-primary one is fine, and once the primary closes another may become primary.
        enroll(student, schoolTwo, "0.50", "operating_shared_time", false);
        execute(DB, "UPDATE dbo.enrollments SET end_date = '2026-11-01' WHERE student_id = " + student
                + " AND school_id = " + schoolOne);
        execute(DB, "UPDATE dbo.enrollments SET is_primary = 1 WHERE student_id = " + student
                + " AND school_id = " + schoolTwo);
    }

    @Test
    void aStudentWithEnrollmentsStillCannotBeDeleted() throws SQLException {
        long student = newStudent();
        enroll(student, schoolOne, "1.00", "home", true);
        assertThat(errorCode(DB, "DELETE FROM dbo.students WHERE id = " + student)).isEqualTo(CHECK_OR_FK_VIOLATION);
    }

    // ---- audit triggers on the new tables -------------------------------------------------------------

    @Test
    void multiRowGuardianAndHouseholdChangesAreAuditedPerRowWithTheActor() throws SQLException {
        try (Connection connection = connect(DB);
                Statement sql = connection.createStatement()) {
            sql.execute("EXEC sp_set_session_context N'sis_actor_user_id', 42");
            sql.execute("INSERT INTO dbo.guardians (first_name, last_name, phone_mobile) VALUES "
                    + "(N'Maria', N'garcia', N'313-555-0101'), (N'Luis', N'Garcia', N'313-555-0102')");
            long maria = id("SELECT id FROM dbo.guardians WHERE first_name = N'Maria'");
            long luis = id("SELECT id FROM dbo.guardians WHERE first_name = N'Luis'");
            assertThat(changes("guardians", maria, "INSERT")).contains(
                    "INSERT first_name null -> Maria by 42", "INSERT phone_mobile null -> 313-555-0101 by 42");
            assertThat(changes("guardians", luis, "INSERT")).contains("INSERT first_name null -> Luis by 42");

            // A case-only change is still a change; searching ignores case and accents.
            sql.execute("UPDATE dbo.guardians SET last_name = N'García' WHERE id IN (" + maria + ", " + luis + ")");
            assertThat(changes("guardians", maria, "UPDATE")).containsExactly("UPDATE last_name garcia -> García by 42");
            assertThat(changes("guardians", luis, "UPDATE")).containsExactly("UPDATE last_name Garcia -> García by 42");
            assertThat(scalar(DB, "SELECT COUNT(*) FROM dbo.guardians WHERE last_name = N'GARCIA'")).isEqualTo(2);

            sql.execute("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) VALUES "
                    + "(N'1 Main St', N'Canton', N'MI', N'48187'), (N'2 Oak Ave', N'Canton', N'MI', N'48188')");
            long home = id("SELECT id FROM dbo.households WHERE street_line_1 = N'1 Main St'");
            sql.execute("UPDATE dbo.households SET residency_verified_on = '2026-08-15'");
            assertThat(changes("households", home, "INSERT")).contains("INSERT city null -> Canton by 42");
            assertThat(changes("households", home, "UPDATE"))
                    .containsExactly("UPDATE residency_verified_on null -> 2026-08-15 by 42");
        }
    }

    @Test
    void enrollmentAndRoleAssignmentChangesAreAudited() throws SQLException {
        long student = newStudent();
        try (Connection connection = connect(DB);
                Statement sql = connection.createStatement()) {
            sql.execute("EXEC sp_set_session_context N'sis_actor_user_id', 7");
            sql.execute(enrollmentInsert(student, schoolOne, "1.00", "home", true));
            long enrollment = id("SELECT id FROM dbo.enrollments WHERE student_id = " + student);
            assertThat(changes("enrollments", enrollment, "INSERT")).contains(
                    "INSERT student_id null -> " + student + " by 7",
                    "INSERT fte null -> 1.00 by 7",
                    "INSERT enrollment_role null -> home by 7",
                    "INSERT is_primary null -> 1 by 7");
            sql.execute("UPDATE dbo.enrollments SET end_date = '2027-01-15', exit_code = N'08' WHERE id = " + enrollment);
            assertThat(changes("enrollments", enrollment, "UPDATE")).containsExactlyInAnyOrder(
                    "UPDATE end_date null -> 2027-01-15 by 7", "UPDATE exit_code null -> 08 by 7");

            sql.execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) VALUES "
                    + "(" + staffUser + ", " + roleId("registrar") + ", " + schoolOne + "), "
                    + "(" + staffUser + ", " + roleId("counselor") + ", " + schoolTwo + ")");
            List<Long> assignments = ids("SELECT id FROM dbo.user_role_assignments WHERE user_id = " + staffUser);
            assertThat(assignments).hasSize(2);
            for (long assignment : assignments) {
                assertThat(changes("user_role_assignments", assignment, "INSERT"))
                        .contains("INSERT user_id null -> " + staffUser + " by 7");
            }
            sql.execute("UPDATE dbo.user_role_assignments SET active = 0, ended_at = '2027-01-01T00:00:00' "
                    + "WHERE user_id = " + staffUser);
            for (long assignment : assignments) {
                assertThat(changes("user_role_assignments", assignment, "UPDATE"))
                        .contains("UPDATE active 1 -> 0 by 7");
            }
            // A user holds a role at a school once while it is active.
            sql.execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) VALUES ("
                    + staffUser + ", " + roleId("registrar") + ", " + schoolOne + ")");
            assertThat(errorCode(sql, "INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) VALUES ("
                    + staffUser + ", " + roleId("registrar") + ", " + schoolOne + ")")).isEqualTo(UNIQUE_INDEX_VIOLATION);
        }
    }

    // ---- auth tables ---------------------------------------------------------------------------------

    @Test
    void authIdentitiesAreUniquePerProviderIssuerAndSubject() throws SQLException {
        execute(DB, "INSERT INTO dbo.auth_identities (user_id, provider, issuer, subject) VALUES ("
                + staffUser + ", N'oidc', N'https://login.example.test/t1', N'sub-1')");
        assertThat(errorCode(DB, "INSERT INTO dbo.auth_identities (user_id, provider, issuer, subject) VALUES ("
                + staffUser + ", N'oidc', N'https://login.example.test/t1', N'sub-1')")).isEqualTo(UNIQUE_INDEX_VIOLATION);
        // Email-OTP identities have no subject; many may exist.
        execute(DB, "INSERT INTO dbo.auth_identities (user_id, provider) VALUES (" + staffUser + ", N'email_otp')");
        long other = insertReturningId(DB, "INSERT INTO dbo.users (email, display_name) VALUES (N'p@m1.test', N'P')");
        execute(DB, "INSERT INTO dbo.auth_identities (user_id, provider) VALUES (" + other + ", N'email_otp')");
        assertThat(errorCode(DB, "INSERT INTO dbo.auth_identities (user_id, provider) VALUES (" + other + ", N'magic')"))
                .isEqualTo(CHECK_OR_FK_VIOLATION);
    }

    @Test
    void otpTotpAndRecoveryCodeRules() throws SQLException {
        execute(DB, "INSERT INTO dbo.otp_challenges (email, code_hash, expires_at) VALUES "
                + "(N'parent@m1.test', 0x01, DATEADD(MINUTE, 10, SYSUTCDATETIME()))");
        assertThat(errorCode(DB, "INSERT INTO dbo.otp_challenges (email, code_hash, expires_at, attempts) VALUES "
                + "(N'parent@m1.test', 0x02, DATEADD(MINUTE, 10, SYSUTCDATETIME()), -1)")).isEqualTo(CHECK_OR_FK_VIOLATION);

        execute(DB, "INSERT INTO dbo.totp_credentials (user_id, secret_ciphertext) VALUES (" + staffUser + ", 0xAA)");
        assertThat(errorCode(DB, "INSERT INTO dbo.totp_credentials (user_id, secret_ciphertext) VALUES ("
                + staffUser + ", 0xBB)")).as("one live TOTP credential per user").isEqualTo(UNIQUE_INDEX_VIOLATION);
        execute(DB, "UPDATE dbo.totp_credentials SET disabled_at = SYSUTCDATETIME() WHERE user_id = " + staffUser);
        execute(DB, "INSERT INTO dbo.totp_credentials (user_id, secret_ciphertext) VALUES (" + staffUser + ", 0xBB)");

        execute(DB, "INSERT INTO dbo.recovery_codes (user_id, code_hash) VALUES (" + staffUser + ", 0x0102)");
        assertThat(errorCode(DB, "INSERT INTO dbo.recovery_codes (user_id, code_hash) VALUES (" + staffUser + ", 0x0102)"))
                .isEqualTo(UNIQUE_CONSTRAINT_VIOLATION);
    }

    @Test
    void onlyOneEdlinkImportRunsAtATimeAndOidcConfigsAreConstrained() throws SQLException {
        execute(DB, "INSERT INTO dbo.edlink_import_runs (status) VALUES (N'running')");
        assertThat(errorCode(DB, "INSERT INTO dbo.edlink_import_runs (status) VALUES (N'running')"))
                .isEqualTo(UNIQUE_INDEX_VIOLATION);
        execute(DB, "UPDATE dbo.edlink_import_runs SET status = N'succeeded', finished_at = SYSUTCDATETIME()");
        execute(DB, "INSERT INTO dbo.edlink_import_runs (status) VALUES (N'running')");
        assertThat(errorCode(DB, "INSERT INTO dbo.edlink_import_runs (status, stats_json) VALUES (N'failed', N'nope')"))
                .isEqualTo(CHECK_OR_FK_VIOLATION);

        execute(DB, "INSERT INTO dbo.district_oidc_configs (provider, display_name, issuer_uri, client_id) VALUES "
                + "(N'entra', N'Staff sign-in', N'https://login.example.test/t1/v2.0', N'client-1')");
        assertThat(errorCode(DB, "INSERT INTO dbo.district_oidc_configs (provider, display_name, issuer_uri, client_id) "
                + "VALUES (N'myspace', N'X', N'https://x.test', N'c')")).isEqualTo(CHECK_OR_FK_VIOLATION);
    }

    // ---- ActorContextConnection: no actor bleed across pooled borrows ----------------------------------

    @Test
    void negativeControlARawPooledConnectionKeepsTheLastSessionContext() throws SQLException {
        int spid;
        try (Connection connection = singleConnectionPool.getConnection();
                Statement sql = connection.createStatement()) {
            spid = spid(connection);
            sql.execute("EXEC sp_set_session_context N'sis_actor_user_id', 999");
        }
        try (Connection connection = singleConnectionPool.getConnection()) {
            assertThat(spid(connection)).as("same physical session").isEqualTo(spid);
            // This is the bleed ActorContextConnection exists to prevent.
            assertThat(sessionActor(connection)).isEqualTo("999");
            try (Statement sql = connection.createStatement()) {
                sql.execute("EXEC sp_set_session_context N'sis_actor_user_id', NULL");
            }
        }
    }

    @Test
    void actorIsSetForTheWorkAndClearedBeforeTheConnectionGoesBackToThePool() throws SQLException {
        ActorContextConnection actors = new ActorContextConnection(singleConnectionPool);
        long studentA = newStudent();
        long studentB = newStudent();

        int spidDuringWork = actors.callAs(10L, connection -> {
            try (Statement sql = connection.createStatement()) {
                sql.execute("UPDATE dbo.students SET grade_level = N'11' WHERE id = " + studentA);
            }
            assertThat(sessionActor(connection)).isEqualTo("10");
            return spid(connection);
        });

        // The next borrower, a system write with no actor, gets the same session with no actor in it.
        try (Connection connection = singleConnectionPool.getConnection();
                Statement sql = connection.createStatement()) {
            assertThat(spid(connection)).isEqualTo(spidDuringWork);
            assertThat(sessionActor(connection)).isNull();
            sql.execute("UPDATE dbo.students SET grade_level = N'12' WHERE id = " + studentB);
        }

        actors.runAs(20L, connection -> {
            try (Statement sql = connection.createStatement()) {
                sql.execute("UPDATE dbo.students SET grade_level = N'10' WHERE id = " + studentB);
            }
        });

        assertThat(changes("students", studentA, "UPDATE")).containsExactly("UPDATE grade_level 09 -> 11 by 10");
        assertThat(changes("students", studentB, "UPDATE")).containsExactly(
                "UPDATE grade_level 09 -> 12 by null", "UPDATE grade_level 12 -> 10 by 20");
    }

    @Test
    void actorIsClearedEvenWhenTheWorkFailsAndTheFailureIsNotMasked() throws SQLException {
        ActorContextConnection actors = new ActorContextConnection(singleConnectionPool);
        long student = newStudent();

        assertThatThrownBy(() -> actors.runAs(30L, connection -> {
                    try (Statement sql = connection.createStatement()) {
                        sql.execute("UPDATE dbo.students SET grade_level = N'08' WHERE id = " + student);
                    }
                    throw new IllegalStateException("boom after the write");
                }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("boom after the write");

        // A failing SQL statement inside the work (here the FTE guard) is reported as itself, too.
        assertThatThrownBy(() -> actors.runAs(31L, connection -> {
                    try (Statement sql = connection.createStatement()) {
                        sql.execute(enrollmentInsert(student, schoolOne, "1.50", "home", true));
                    }
                }))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(((SQLException) e).getErrorCode()).isIn(FTE_OVER_ONE, CHECK_OR_FK_VIOLATION));

        try (Connection connection = singleConnectionPool.getConnection()) {
            assertThat(sessionActor(connection)).isNull();
        }
        assertThat(changes("students", student, "UPDATE")).containsExactly("UPDATE grade_level 09 -> 08 by 30");
    }

    @Test
    void anOpenTransactionLeftByFailedWorkIsRolledBackBeforeTheConnectionIsReturned() throws SQLException {
        ActorContextConnection actors = new ActorContextConnection(singleConnectionPool);
        long student = newStudent();

        assertThatThrownBy(() -> actors.runAs(40L, connection -> {
                    connection.setAutoCommit(false);
                    try (Statement sql = connection.createStatement()) {
                        sql.execute("UPDATE dbo.students SET grade_level = N'07' WHERE id = " + student);
                    }
                    throw new IllegalStateException("abandoned transaction");
                }))
                .isInstanceOf(IllegalStateException.class);

        assertThat(scalar(DB, "SELECT grade_level FROM dbo.students WHERE id = " + student)).isEqualTo("09");
        try (Connection connection = singleConnectionPool.getConnection()) {
            assertThat(sessionActor(connection)).isNull();
            assertThat(connection.getAutoCommit()).isTrue();
        }
    }

    @Test
    void aNestedCallInOneTransactionPutsBackTheOuterActorAndTheOutermostClearsIt() throws SQLException {
        ActorContextConnection actors = new ActorContextConnection(singleConnectionPool);
        TransactionTemplate transaction = new TransactionTemplate(new JdbcTransactionManager(singleConnectionPool));
        long student = newStudent();

        transaction.executeWithoutResult(status -> {
            try {
                actors.runAs(50L, outer -> {
                    actors.runAs(51L, inner -> {
                        assertThat(inner).isSameAs(outer);
                        try (Statement sql = inner.createStatement()) {
                            sql.execute("UPDATE dbo.students SET grade_level = N'10' WHERE id = " + student);
                        }
                    });
                    assertThat(sessionActor(outer)).isEqualTo("50");
                    try (Statement sql = outer.createStatement()) {
                        sql.execute("UPDATE dbo.students SET grade_level = N'11' WHERE id = " + student);
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });

        try (Connection connection = singleConnectionPool.getConnection()) {
            assertThat(sessionActor(connection)).isNull();
        }
        assertThat(changes("students", student, "UPDATE")).containsExactly(
                "UPDATE grade_level 09 -> 10 by 51", "UPDATE grade_level 10 -> 11 by 50");
    }

    @Test
    void twoTransactionsRacingPastTheFteLimitNeverBothCommit() throws Exception {
        for (int round = 0; round < 5; round++) {
            long student = newStudent();
            CyclicBarrier start = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Future<Integer>> outcomes = new ArrayList<>();
                for (boolean primary : new boolean[] {true, false}) {
                    long school = primary ? schoolOne : schoolTwo;
                    outcomes.add(pool.submit(() -> {
                        try (Connection connection = connect(DB); Statement sql = connection.createStatement()) {
                            connection.setAutoCommit(false);
                            start.await(10, TimeUnit.SECONDS);
                            try {
                                sql.execute(enrollmentInsert(student, school, "0.60", "home", primary));
                                connection.commit();
                                return 0;
                            } catch (SQLException refused) {
                                connection.rollback();
                                return refused.getErrorCode();
                            }
                        }
                    }));
                }
                List<Integer> codes = new ArrayList<>();
                for (Future<Integer> outcome : outcomes) {
                    codes.add(outcome.get(60, TimeUnit.SECONDS));
                }
                assertThat(codes).as("round " + round).containsOnlyOnce(0);
                assertThat(codes.stream().filter(code -> code != 0).toList())
                        .singleElement().isIn(FTE_OVER_ONE, DEADLOCK_VICTIM);
                assertThat(((Number) scalar(DB, "SELECT SUM(fte) FROM dbo.enrollments WHERE end_date IS NULL "
                        + "AND student_id = " + student)).doubleValue()).isEqualTo(0.60);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void actorIdsMustBePositive() {
        ActorContextConnection actors = new ActorContextConnection(singleConnectionPool);
        assertThatThrownBy(() -> actors.runAs(0L, connection -> { }))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    private static long newStudent() throws SQLException {
        int n;
        synchronized (M1SchemaAndTriggersTest.class) {
            n = ++studentCounter;
        }
        return insertReturningId(DB, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level) "
                + "VALUES (" + schoolOne + ", N'M1-" + n + "', N'Student', N'Number" + n + "', N'09')");
    }

    private static String enrollmentInsert(long student, long school, String fte, String role, boolean primary) {
        return "INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, fte, enrollment_role, "
                + "is_primary) VALUES (" + student + ", " + school + ", " + schoolYear + ", '2026-09-01', " + fte
                + ", N'" + role + "', " + (primary ? 1 : 0) + ")";
    }

    private static void enroll(long student, long school, String fte, String role, boolean primary) throws SQLException {
        execute(DB, enrollmentInsert(student, school, fte, role, primary));
    }

    private static long roleId(String key) throws SQLException {
        return id("SELECT id FROM dbo.roles WHERE role_key = N'" + key + "'");
    }

    /** Audit rows for one record, as "OP column old -> new by actor", oldest first. */
    private static List<String> changes(String table, long recordId, String operation) throws SQLException {
        return strings(DB, "SELECT CONCAT(operation, ' ', column_name, ' ', ISNULL(old_value, 'null'), ' -> ', "
                + "ISNULL(new_value, 'null'), ' by ', ISNULL(CAST(actor_user_id AS NVARCHAR(20)), 'null')) "
                + "FROM dbo.record_changes WHERE table_name = N'" + table + "' AND record_id = " + recordId
                + " AND operation = '" + operation + "' ORDER BY id");
    }

    private static int spid(Connection connection) throws SQLException {
        try (Statement sql = connection.createStatement(); ResultSet row = sql.executeQuery("SELECT @@SPID")) {
            row.next();
            return row.getInt(1);
        }
    }

    private static String sessionActor(Connection connection) throws SQLException {
        try (Statement sql = connection.createStatement();
                ResultSet row = sql.executeQuery(
                        "SELECT CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(40))")) {
            row.next();
            return row.getString(1);
        }
    }

    private static long id(String sql) throws SQLException {
        return ((Number) scalar(DB, sql)).longValue();
    }

    private static List<Long> ids(String sql) throws SQLException {
        List<Long> values = new ArrayList<>();
        for (String s : strings(DB, sql)) {
            values.add(Long.parseLong(s));
        }
        return values;
    }

    private static int errorCode(Statement statement, String sql) {
        try {
            statement.execute(sql);
        } catch (SQLException refused) {
            return refused.getErrorCode();
        }
        throw new AssertionError("Expected SQL Server to refuse: " + sql);
    }

    private static int errorCode(String database, String sql) throws SQLException {
        try (Connection connection = connect(database); Statement statement = connection.createStatement()) {
            return errorCode(statement, sql);
        }
    }

    private static List<String> strings(String database, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection connection = connect(database);
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }

    private static Object scalar(String database, String sql) throws SQLException {
        try (Connection connection = connect(database);
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).as("a row from: " + sql).isTrue();
            return rows.getObject(1);
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection connection = connect(database); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static long insertReturningId(String database, String insert) throws SQLException {
        try (Connection connection = connect(database);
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

    private static Connection connect(String database) throws SQLException {
        return DriverManager.getConnection(jdbcUrl(database), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
    }

    private static DriverManagerDataSource dataSource(String database) {
        return new DriverManagerDataSource(jdbcUrl(database), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
    }

    private static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(slug, "District " + slug, Set.of(slug + ".test"), jdbcUrl(database),
                null, null, null, null, null, TenantDescriptor.STATUS_ACTIVE);
    }
}
