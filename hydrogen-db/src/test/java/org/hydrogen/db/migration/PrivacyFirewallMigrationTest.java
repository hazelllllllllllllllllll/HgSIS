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
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for {@code V060__privacy_firewall_ai_guard_and_immutable_audit.sql}:
 * <ul>
 *   <li>P0-01: {@code dbo.user_school_scopes} no longer grants access in {@code reporting.students_v}
 *       or {@code reporting.student_custom_fields_v} for roles with {@code reach = 'none'} or revoked
 *       assignments;</li>
 *   <li>P0-02: {@code reporting_health.*}, {@code reporting_plans.*}, and {@code reporting_counseling.*}
 *       views fail closed (0 rows) whenever {@code SESSION_CONTEXT(N'sis_ai_mode')} is non-zero;</li>
 *   <li>P0-03 &amp; P0-32: append-only immutability triggers on {@code dbo.record_changes} (51027),
 *       {@code dbo.access_log_entries} (51028), and {@code dbo.district_backup_runs} (51029).</li>
 * </ul>
 */
class PrivacyFirewallMigrationTest {

    private static final int ERR_RECORD_CHANGES_IMMUTABLE = 51027;
    private static final int ERR_ACCESS_LOG_IMMUTABLE = 51028;
    private static final int ERR_BACKUP_RUNS_IMMUTABLE = 51029;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolId;
    private static long schoolYearId;
    private static long studentId;
    private static long activeAdminId;
    private static long noneReachUserId;
    private static long revokedAdminId;
    private static long schoolNurseId;
    private static long spedDirectorId;
    private static long counselorId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("privacy_firewall_v060");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'priv-v060', N'Privacy V060 District')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Maple High')");
        schoolYearId = insert("""
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                VALUES (N'2026-2027', '2026-08-24', '2027-06-15', 1)
                """);

        // Ensure health and counseling modules are enabled for view testing.
        execute("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key IN (N'health', N'counseling', N'special_ed')");

        activeAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v060.test', N'Active Admin')");
        noneReachUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'nonereach@v060.test', N'No Reach Staff')");
        revokedAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'revoked@v060.test', N'Revoked Admin')");
        schoolNurseId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'nurse@v060.test', N'School Nurse')");
        spedDirectorId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'sped@v060.test', N'SpEd Director')");
        counselorId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'counselor@v060.test', N'School Counselor')");

        // Custom role with reach = 'none' to prove legacy dbo.user_school_scopes cannot bypass it.
        long noneRoleId = insert("""
                INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by)
                VALUES (N'none_reach_probe', N'None Reach Probe', 0, N'none', N'either', N'district_admins')
                """);
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES ("
                + noneReachUserId + ", " + noneRoleId + ", " + schoolId + ", 1)");

        assignRole(activeAdminId, "school_admin", schoolId);
        assignRole(schoolNurseId, "school_nurse", schoolId);
        assignRole(spedDirectorId, "sped_director", null);
        assignRole(counselorId, "counselor", schoolId);

        // Revoked school_admin assignment (ended_at in the past, active = 0).
        execute("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active, ended_at)
                SELECT %d, id, %d, 0, DATEADD(HOUR, -1, SYSUTCDATETIME())
                FROM dbo.roles
                WHERE role_key = N'school_admin'
                """.formatted(revokedAdminId, schoolId));

        // Seed legacy dbo.user_school_scopes rows for both unauthorized users.
        execute("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (" + noneReachUserId + ", " + schoolId + ")");
        execute("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (" + revokedAdminId + ", " + schoolId + ")");

        // Student with custom field and primary open enrollment.
        execute("""
                INSERT INTO dbo.custom_field_definitions (entity_type, field_key, label, field_type, active)
                VALUES (N'student', N'locker_zone', N'Locker Zone', N'text', 1)
                """);
        studentId = insert("""
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, custom_fields_json)
                VALUES (%d, N'PF-1001', N'Jordan', N'Rivera', N'10', N'{"locker_zone":"North Wing"}')
                """.formatted(schoolId));
        execute("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, grade_level, is_primary)
                VALUES (%d, %d, %d, '2026-08-24', N'10', 1)
                """.formatted(studentId, schoolId, schoolYearId));

        // Health data (alert, clinic visit, med order + MAR administration).
        execute("""
                INSERT INTO dbo.health_alerts
                    (student_id, school_id, alert_category, severity, chip_label, compact_chip_label, action_summary, active)
                VALUES (%d, %d, N'severe_allergy', N'life_threatening', N'Peanut Allergy', N'Allergy',
                        N'Administer rescue auto-injector immediately.', 1)
                """.formatted(studentId, schoolId));
        execute("""
                INSERT INTO dbo.health_clinic_visits
                    (student_id, school_id, visit_date, checked_in_at, status, chief_complaint_code, recorded_by_user_id)
                VALUES (%d, %d, '2026-10-05', '2026-10-05T14:15:00', N'in_clinic', N'headache', %d)
                """.formatted(studentId, schoolId, schoolNurseId));
        long medOrderId = insert("""
                INSERT INTO dbo.health_medication_orders
                    (student_id, school_id, school_year_id, medication_name, dosage_text, route, schedule_type, starts_on, status)
                VALUES (%d, %d, %d, N'Albuterol HFA', N'2 puffs', N'inhaled', N'prn', '2026-09-01', N'active')
                """.formatted(studentId, schoolId, schoolYearId));
        execute("""
                INSERT INTO dbo.health_mar_administrations
                    (student_id, school_id, medication_order_id, administered_at, outcome, dose_quantity, administered_by_user_id)
                VALUES (%d, %d, %d, '2026-10-05T14:20:00', N'given', 2.00, %d)
                """.formatted(studentId, schoolId, medOrderId, schoolNurseId));

        // Special Education active plan + active accommodation.
        long planId = insert("""
                INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, effective_on, case_manager_user_id)
                VALUES (%d, %d, N'iep', N'active', '2026-09-01', %d)
                """.formatted(studentId, schoolId, spedDirectorId));
        execute("""
                INSERT INTO dbo.plan_accommodations (support_plan_id, category, description, applies_to_host_schools, active, sort_order)
                VALUES (%d, N'testing', N'Extended time 1.5x on assessments', 1, 1, 1)
                """.formatted(planId));

        // Counseling caseload assignment + EDP.
        execute("""
                INSERT INTO dbo.student_counselor_assignments
                    (student_id, school_id, school_year_id, counselor_user_id, is_primary, assignment_reason, effective_from, active)
                VALUES (%d, %d, %d, %d, 1, N'manual_override', CAST(SYSUTCDATETIME() AS DATE), 1)
                """.formatted(studentId, schoolId, schoolYearId, counselorId));
        execute("""
                INSERT INTO dbo.student_edps (student_id, school_id, school_year_id, status)
                VALUES (%d, %d, %d, N'in_progress')
                """.formatted(studentId, schoolId, schoolYearId));
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void legacyUserSchoolScopesNoLongerGrantsAccessInReportingStudentsViews() {
        // Active school_admin reaches the student via enrollment-based RBAC even without user_school_scopes.
        SisQueryResult adminStudents = RUNNER.queryAsUser(
                district(), activeAdminId, "SELECT sis_id FROM reporting.students_v", TIMEOUT);
        assertThat(adminStudents.rows()).extracting(r -> r.get("sis_id")).containsExactly("PF-1001");

        SisQueryResult adminFields = RUNNER.queryAsUser(
                district(), activeAdminId, "SELECT field_key, field_value FROM reporting.student_custom_fields_v", TIMEOUT);
        assertThat(adminFields.rows()).hasSize(1);

        // Role with reach = 'none' must see 0 rows even with a dbo.user_school_scopes row.
        assertThat(RUNNER.queryAsUser(district(), noneReachUserId, "SELECT sis_id FROM reporting.students_v", TIMEOUT).rows())
                .isEmpty();
        assertThat(RUNNER.queryAsUser(district(), noneReachUserId, "SELECT field_key FROM reporting.student_custom_fields_v", TIMEOUT).rows())
                .isEmpty();

        // Revoked school_admin must see 0 rows even with a stale dbo.user_school_scopes row.
        assertThat(RUNNER.queryAsUser(district(), revokedAdminId, "SELECT sis_id FROM reporting.students_v", TIMEOUT).rows())
                .isEmpty();
        assertThat(RUNNER.queryAsUser(district(), revokedAdminId, "SELECT field_key FROM reporting.student_custom_fields_v", TIMEOUT).rows())
                .isEmpty();
    }

    @Test
    void aiModeSessionContextBlocksHealthPlansAndCounselingReportingViews() throws SQLException {
        // Health views: visible to school_nurse in normal mode, 0 rows when sis_ai_mode is non-zero.
        for (String healthView : List.of(
                "reporting_health.clinic_visits_v",
                "reporting_health.mar_administrations_v",
                "reporting_health.safety_alerts_v",
                "reporting_health.clinic_presence_v")) {
            assertThat(countViewAsSisQuery(schoolNurseId, null, healthView))
                    .as(healthView + " without sis_ai_mode").isEqualTo(1);
            assertThat(countViewAsSisQuery(schoolNurseId, "0", healthView))
                    .as(healthView + " with sis_ai_mode = 0").isEqualTo(1);
            assertThat(countViewAsSisQuery(schoolNurseId, "1", healthView))
                    .as(healthView + " with sis_ai_mode = 1").isZero();
            assertThat(countViewAsSisQuery(schoolNurseId, "N'true'", healthView))
                    .as(healthView + " with sis_ai_mode = 'true'").isZero();
        }

        // Plans views: visible to sped_director in normal mode, 0 rows when sis_ai_mode is non-zero.
        for (String plansView : List.of(
                "reporting_plans.active_plans_v",
                "reporting_plans.accommodations_v")) {
            assertThat(countViewAsSisQuery(spedDirectorId, null, plansView))
                    .as(plansView + " without sis_ai_mode").isEqualTo(1);
            assertThat(countViewAsSisQuery(spedDirectorId, "0", plansView))
                    .as(plansView + " with sis_ai_mode = 0").isEqualTo(1);
            assertThat(countViewAsSisQuery(spedDirectorId, "1", plansView))
                    .as(plansView + " with sis_ai_mode = 1").isZero();
            assertThat(countViewAsSisQuery(spedDirectorId, "N'true'", plansView))
                    .as(plansView + " with sis_ai_mode = 'true'").isZero();
        }

        // Counseling views: visible to assigned counselor in normal mode, 0 rows when sis_ai_mode is non-zero.
        for (String counselingView : List.of(
                "reporting_counseling.caseload_assignments_v",
                "reporting_counseling.edp_status_v")) {
            assertThat(countViewAsSisQuery(counselorId, null, counselingView))
                    .as(counselingView + " without sis_ai_mode").isEqualTo(1);
            assertThat(countViewAsSisQuery(counselorId, "1", counselingView))
                    .as(counselingView + " with sis_ai_mode = 1").isZero();
        }

        // Positive control: standard reporting.students_v remains readable under sis_ai_mode = 1.
        assertThat(countViewAsSisQuery(schoolNurseId, "1", "reporting.students_v")).isEqualTo(1);
    }

    @Test
    void auditAndBackupRunImmutabilityTriggersEnforceAppendOnlySemantics() throws SQLException {
        // 1. dbo.record_changes (THROW 51027)
        long recordChangeId = insert("""
                INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value)
                VALUES (N'privacy_probe', 1, 'INSERT', N'status', NULL, N'active')
                """);

        // Zero-row UPDATE / DELETE must not falsely throw.
        execute("UPDATE dbo.record_changes SET new_value = N'noop' WHERE id = -1");
        execute("DELETE FROM dbo.record_changes WHERE id = -1");

        SQLException rcUpdate = catchThrowableOfType(
                () -> execute("UPDATE dbo.record_changes SET new_value = N'tampered' WHERE id = " + recordChangeId),
                SQLException.class);
        assertThat((Throwable) rcUpdate).isNotNull();
        assertThat(rcUpdate.getErrorCode()).isEqualTo(ERR_RECORD_CHANGES_IMMUTABLE);

        SQLException rcDelete = catchThrowableOfType(
                () -> execute("DELETE FROM dbo.record_changes WHERE id = " + recordChangeId),
                SQLException.class);
        assertThat((Throwable) rcDelete).isNotNull();
        assertThat(rcDelete.getErrorCode()).isEqualTo(ERR_RECORD_CHANGES_IMMUTABLE);

        // 2. dbo.access_log_entries (THROW 51028)
        long accessLogId = insert("""
                INSERT INTO dbo.access_log_entries (user_id, district_slug, action, path, http_status)
                VALUES (%d, N'priv-v060', N'student.view', N'/students/%d', 200)
                """.formatted(activeAdminId, studentId));

        execute("UPDATE dbo.access_log_entries SET http_status = 200 WHERE id = -1");
        execute("DELETE FROM dbo.access_log_entries WHERE id = -1");

        SQLException alUpdate = catchThrowableOfType(
                () -> execute("UPDATE dbo.access_log_entries SET action = N'tampered' WHERE id = " + accessLogId),
                SQLException.class);
        assertThat((Throwable) alUpdate).isNotNull();
        assertThat(alUpdate.getErrorCode()).isEqualTo(ERR_ACCESS_LOG_IMMUTABLE);

        SQLException alDelete = catchThrowableOfType(
                () -> execute("DELETE FROM dbo.access_log_entries WHERE id = " + accessLogId),
                SQLException.class);
        assertThat((Throwable) alDelete).isNotNull();
        assertThat(alDelete.getErrorCode()).isEqualTo(ERR_ACCESS_LOG_IMMUTABLE);

        // 3. dbo.district_backup_runs (THROW 51029)
        long backupRunId = insert("""
                INSERT INTO dbo.district_backup_runs (run_kind, trigger_source, status, database_name)
                VALUES (N'full_backup', N'manual', N'running', N'priv_v060')
                """);

        // Zero-row UPDATE / DELETE must not falsely throw.
        execute("UPDATE dbo.district_backup_runs SET summary_message = N'noop' WHERE id = -1");
        execute("DELETE FROM dbo.district_backup_runs WHERE id = -1");

        // DELETE is forbidden even while status = 'running'.
        SQLException runningDelete = catchThrowableOfType(
                () -> execute("DELETE FROM dbo.district_backup_runs WHERE id = " + backupRunId),
                SQLException.class);
        assertThat((Throwable) runningDelete).isNotNull();
        assertThat(runningDelete.getErrorCode()).isEqualTo(ERR_BACKUP_RUNS_IMMUTABLE);

        // Transitioning running -> succeeded is permitted.
        execute("""
                UPDATE dbo.district_backup_runs
                SET status = N'succeeded', summary_message = N'Backup completed', finished_at = SYSUTCDATETIME()
                WHERE id = %d
                """.formatted(backupRunId));

        // Subsequent UPDATE on a finalized row is forbidden (51029).
        SQLException finalizedUpdate = catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_runs SET summary_message = N'rewritten' WHERE id = " + backupRunId),
                SQLException.class);
        assertThat((Throwable) finalizedUpdate).isNotNull();
        assertThat(finalizedUpdate.getErrorCode()).isEqualTo(ERR_BACKUP_RUNS_IMMUTABLE);

        // DELETE on a finalized row is forbidden (51029).
        SQLException finalizedDelete = catchThrowableOfType(
                () -> execute("DELETE FROM dbo.district_backup_runs WHERE id = " + backupRunId),
                SQLException.class);
        assertThat((Throwable) finalizedDelete).isNotNull();
        assertThat(finalizedDelete.getErrorCode()).isEqualTo(ERR_BACKUP_RUNS_IMMUTABLE);

        // Failed backup runs are also finalized and cannot be updated.
        long failedRunId = insert("""
                INSERT INTO dbo.district_backup_runs (run_kind, trigger_source, status, database_name)
                VALUES (N'dr_rehearsal', N'scheduled', N'failed', N'priv_v060')
                """);
        SQLException failedUpdate = catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_runs SET status = N'succeeded' WHERE id = " + failedRunId),
                SQLException.class);
        assertThat((Throwable) failedUpdate).isNotNull();
        assertThat(failedUpdate.getErrorCode()).isEqualTo(ERR_BACKUP_RUNS_IMMUTABLE);
    }

    private static int countViewAsSisQuery(long userId, String aiModeLiteral, String viewName) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("EXEC sp_set_session_context N'sis_user_id', " + userId + ", @read_only = 1");
            if (aiModeLiteral != null) {
                s.execute("EXEC sp_set_session_context N'sis_ai_mode', " + aiModeLiteral + ", @read_only = 1");
            }
            s.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
            try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM " + viewName)) {
                assertThat(rs.next()).isTrue();
                return rs.getInt(1);
            }
        }
    }

    private static void assignRole(long userId, String roleKey, Long assignedSchoolId) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                        """)) {
            ps.setLong(1, userId);
            if (assignedSchoolId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, assignedSchoolId);
            }
            ps.setString(3, roleKey);
            ps.executeUpdate();
        }
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "priv-v060", "Privacy V060 District", Set.of("priv-v060.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }
}
