package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for {@code V068__sped_marse_mdr_seclusion_restraint_and_medicaid.sql}:
 * permission dual-sync ({@code discipline.seclusion_restraint_manage/view}), MARSE 7-10-15d columns on
 * {@code dbo.support_plans}, {@code action_status} CHECK constraint on {@code dbo.discipline_actions},
 * {@code dbo.seclusion_restraint_events} and {@code dbo.emergency_intervention_plans} triggers, exact
 * numerics, zero {@code ON DELETE CASCADE}, {@code sis_query} SQL error 229 denials, and
 * {@code reporting_sped.compliance_deadlines_v} AI-mode guard and NULL-date overdue surfacing.
 */
class SpedComplianceMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolId;
    private static long yearId;
    private static long studentId;
    private static long directorUserId;
    private static long adminUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("sped_comp_v068");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'sped-v068', N'SpEd Compliance V068 District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Oakridge Middle')");
        yearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");
        studentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'SP68-1001', N'Jordan', N'Ellis', N'07', N'active')");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary) "
                + "VALUES (" + studentId + ", " + schoolId + ", " + yearId + ", '2026-08-25', 1)");

        directorUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'speddir@v068.test', N'Dana Director')");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v068.test', N'Sam Principal')");
        assignRole(directorUserId, "sped_director", null);
        assignRole(adminUserId, "school_admin", schoolId);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSyncedInPermissionsAndRolePermissions() throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT permission_key, area, sensitive, default_role_keys, sort_order
                        FROM dbo.permissions
                        WHERE sort_order IN (2660, 2670)
                        ORDER BY sort_order ASC
                        """)) {
            while (rs.next()) {
                rows.add(rs.getString("permission_key") + "|" + rs.getString("area")
                        + "|" + rs.getBoolean("sensitive")
                        + "|" + rs.getString("default_role_keys")
                        + "|" + rs.getInt("sort_order"));
            }
        }
        assertThat(rows).containsExactly(
                "discipline.seclusion_restraint_manage|support|true|district_admin,school_admin,sped_director|2660",
                "discipline.seclusion_restraint_view|support|true|district_admin,school_admin,sped_director,counselor|2670");

        assertThat(roleHasPermission("district_admin", "discipline.seclusion_restraint_manage")).isTrue();
        assertThat(roleHasPermission("school_admin", "discipline.seclusion_restraint_manage")).isTrue();
        assertThat(roleHasPermission("sped_director", "discipline.seclusion_restraint_manage")).isTrue();
        assertThat(roleHasPermission("counselor", "discipline.seclusion_restraint_manage")).isFalse();
        assertThat(roleHasPermission("counselor", "discipline.seclusion_restraint_view")).isTrue();
        assertThat(roleHasPermission("teacher", "discipline.seclusion_restraint_view")).isFalse();
    }

    @Test
    void supportPlansColumnsAndDisciplineActionStatusCheckConstraintAreEnforced() throws SQLException {
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT name
                        FROM sys.columns
                        WHERE object_id = OBJECT_ID(N'dbo.support_plans')
                          AND name IN (
                              N'fape_notice_due_on', N'fape_notice_delivered_on', N'fape_notice_delivery_method',
                              N'parent_consent_due_on', N'implementation_due_on', N'implementation_started_on',
                              N'major_life_activities_json'
                          )
                        ORDER BY name ASC
                        """)) {
            List<String> cols = new ArrayList<>();
            while (rs.next()) {
                cols.add(rs.getString(1));
            }
            assertThat(cols).containsExactly(
                    "fape_notice_delivered_on",
                    "fape_notice_delivery_method",
                    "fape_notice_due_on",
                    "implementation_due_on",
                    "implementation_started_on",
                    "major_life_activities_json",
                    "parent_consent_due_on");
        }

        long incidentId = insert("""
                INSERT INTO dbo.discipline_incidents
                    (school_id, school_year_id, incident_number, occurred_on, location_code, behavior_code, severity, summary, reported_by_user_id)
                VALUES (%d, %d, N'INC-V068-001', '2026-10-01', N'classroom', N'fighting', N'major', N'Test incident', %d)
                """.formatted(schoolId, yearId, adminUserId));

        long actionId = insert("""
                INSERT INTO dbo.discipline_actions
                    (incident_id, student_id, action_type, removal_days, action_status, decided_by_user_id)
                VALUES (%d, %d, N'out_of_school_suspension', 5.00, N'pending_mdr_hold', %d)
                """.formatted(incidentId, studentId, adminUserId));
        assertThat(actionId).isPositive();

        // Invalid action_status rejected by ck_da_action_status.
        SQLException badStatus = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.discipline_actions
                    (incident_id, student_id, action_type, removal_days, action_status, decided_by_user_id)
                VALUES (%d, %d, N'out_of_school_suspension', 2.00, N'bypassed', %d)
                """.formatted(incidentId, studentId, adminUserId)), SQLException.class);
        assertThat((Throwable) badStatus).isNotNull();
    }

    @Test
    void seclusionRestraintAndEipAuditTriggersAndSisQueryDenialsWork() throws Exception {
        long eventId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.seclusion_restraint_events (
                        student_id, school_id, event_kind, occurred_at, ended_at, duration_minutes,
                        prohibited_practice_flagged, prohibited_practice_kind, continuous_observation_verified,
                        observer_user_id, emergency_justification, written_report_due_on, eip_required, recorded_by_user_id
                    )
                    VALUES (?, ?, N'emergency_restraint', ?, ?, 6, 0, NULL, 1, ?, N'Imminent physical harm prevented.', ?, 0, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setLong(2, schoolId);
                ps.setTimestamp(3, Timestamp.valueOf(LocalDateTime.of(2026, 10, 5, 14, 0, 0)));
                ps.setTimestamp(4, Timestamp.valueOf(LocalDateTime.of(2026, 10, 5, 14, 6, 0)));
                ps.setLong(5, adminUserId);
                ps.setDate(6, Date.valueOf(LocalDate.of(2026, 10, 6)));
                ps.setLong(7, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        long eipId = new ActorContextConnection(dataSource()).callAs(directorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.emergency_intervention_plans (
                        student_id, school_id, developed_on, parent_consulted, medical_review_completed,
                        plan_summary, status, created_by_user_id
                    )
                    VALUES (?, ?, ?, 1, 1, N'De-escalation and safe quiet-space plan reviewed with family.', N'active', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setLong(2, schoolId);
                ps.setDate(3, Date.valueOf(LocalDate.of(2026, 10, 8)));
                ps.setLong(4, directorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        assertThat(auditColumns("seclusion_restraint_events", eventId, adminUserId))
                .contains("student_id", "event_kind", "duration_minutes", "written_report_due_on");
        assertThat(auditColumns("emergency_intervention_plans", eipId, directorUserId))
                .contains("student_id", "developed_on", "parent_consulted", "status");

        // Explicit DENY (SQL error 229) for sis_query on both new base tables.
        for (String tableName : List.of("dbo.seclusion_restraint_events", "dbo.emergency_intervention_plans")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), directorUserId, "SELECT TOP 1 * FROM " + tableName, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query must be denied on " + tableName).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }
    }

    @Test
    void complianceDeadlinesViewSurfacesNullDatesAsOverdueMarseClocksAndBlocksAiMode() throws SQLException {
        long planId = insert("""
                INSERT INTO dbo.support_plans (
                    student_id, school_id, plan_type, status, effective_on,
                    annual_review_due_on, reeval_due_on,
                    fape_notice_due_on, parent_consent_due_on, implementation_due_on,
                    case_manager_user_id, created_by_user_id
                )
                VALUES (
                    %d, %d, N'iep', N'active', '2026-10-01',
                    NULL, NULL,
                    '2026-10-12', '2026-10-26', '2026-11-16',
                    %d, %d
                )
                """.formatted(studentId, schoolId, directorUserId, directorUserId));
        assertThat(planId).isPositive();

        // Human user (sis_ai_mode = 0) sees NULL annual_review/triennial_reeval as overdue + MARSE clocks.
        SisQueryResult human = RUNNER.queryAsUser(
                district(),
                directorUserId,
                "SELECT deadline_type, urgency_band FROM reporting_sped.compliance_deadlines_v WHERE support_plan_id = " + planId,
                TIMEOUT);
        assertThat(human.rows()).anySatisfy(r -> {
            assertThat(r.get("deadline_type")).isEqualTo("annual_review");
            assertThat(r.get("urgency_band")).isEqualTo("overdue");
        });
        assertThat(human.rows()).anySatisfy(r -> {
            assertThat(r.get("deadline_type")).isEqualTo("triennial_reeval");
            assertThat(r.get("urgency_band")).isEqualTo("overdue");
        });
        assertThat(human.rows())
                .extracting(r -> r.get("deadline_type"))
                .contains("fape_notice_due", "parent_consent_due", "implementation_due");

        // AI mode (sis_ai_mode = 1) must receive 0 rows (fail-closed).
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("EXEC sp_set_session_context N'sis_user_id', " + directorUserId + ", @read_only = 1");
            s.execute("EXEC sp_set_session_context N'sis_ai_mode', N'1', @read_only = 1");
            s.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
            try (ResultSet rs = s.executeQuery(
                    "SELECT COUNT(*) FROM reporting_sped.compliance_deadlines_v WHERE support_plan_id = " + planId)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    @Test
    void schemaUsesExactNumericTypesAndZeroDeleteCascade() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.seclusion_restraint_events'),
                        OBJECT_ID(N'dbo.emergency_intervention_plans')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.seclusion_restraint_events'),
                        OBJECT_ID(N'dbo.emergency_intervention_plans')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static boolean roleHasPermission(String roleKey, String permissionKey) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT COUNT(*)
                        FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key = ? AND rp.permission_key = ?
                        """)) {
            ps.setString(1, roleKey);
            ps.setString(2, permissionKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private static List<String> auditColumns(String tableName, long recordId, long actorUserId) throws SQLException {
        List<String> cols = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name
                        FROM dbo.record_changes
                        WHERE table_name = ? AND record_id = ? AND actor_user_id = ?
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, actorUserId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cols.add(rs.getString(1));
                }
            }
        }
        return cols;
    }

    private static void assignRole(long userId, String roleKey, Long schoolIdVal) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                        SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolIdVal == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolIdVal);
            }
            ps.setString(3, roleKey);
            ps.executeUpdate();
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect();
                Statement s = c.createStatement()) {
            s.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
            try (ResultSet rs = s.getGeneratedKeys()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "sped-v068", "SpEd Compliance V068 District", Set.of("sped-v068.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }
}
