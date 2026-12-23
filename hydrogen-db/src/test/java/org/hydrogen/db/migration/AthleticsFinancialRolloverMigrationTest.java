package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for {@code V092__athletics_mhsaa_eligibility_and_financial_rollover.sql}:
 * <ul>
 *   <li>Permission dual-sync for {@code athletics.manage} (3150), {@code athletics.coach_sheet} (3160),
 *       {@code athletics.clearances_verify} (3170), and {@code rollover.financial} (3180) in both
 *       {@code dbo.permissions} and {@code dbo.role_permissions};</li>
 *   <li>All 7 base tables with exact numeric types only (zero {@code FLOAT}/{@code REAL}),
 *       {@code ON DELETE NO ACTION} on every FK, zero RLS policies, filtered unique indexes, Fund 11/29
 *       vs. Fund 25 isolation CHECK constraints, and expand-only {@code ck_caf_ledger_type} support for
 *       {@code year_end_carryforward} and {@code year_end_writeoff};</li>
 *   <li>Set-based {@code dbo.record_changes} audit triggers capturing {@code INSERT}, {@code UPDATE},
 *       and {@code DELETE} with {@code actor_user_id} on all 5 mutable tables;</li>
 *   <li>Append-only immutability triggers throwing SQL error {@code 52093} on {@code UPDATE} and
 *       {@code DELETE} against {@code dbo.eligibility_audit_runs} and {@code dbo.eligibility_audit_rows};</li>
 *   <li>Explicit {@code DENY SELECT, INSERT, UPDATE, DELETE} to {@code sis_query} (SQL error {@code 229})
 *       on all 7 new base tables.</li>
 * </ul>
 */
class AthleticsFinancialRolloverMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int AUDIT_IMMUTABLE_ERROR = 52093;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolId;
    private static long sourceYearId;
    private static long targetYearId;
    private static long adminUserId;
    private static long studentAId;
    private static long studentBId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("athletics_rollover_v092");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'v092-dist', N'V092 Athletics and Rollover District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Lakeshore High')");
        sourceYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        targetYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2027-28', '2027-08-25', '2028-06-15', 0)");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name, status) "
                        + "VALUES (N'admin@v092.test', N'Jordan Admin', N'active')");
        assignRole(adminUserId, "district_admin", null);

        studentAId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'ATH-9201', N'Elena', N'Rivera', N'11', N'active')");
        studentBId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'ATH-9202', N'Marcus', N'Chen', N'12', N'active')");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSyncedIntoPermissionsAndRolePermissions() throws SQLException {
        assertPermission(
                "athletics.manage",
                "Athletics & Activities",
                3150,
                false,
                List.of("district_admin", "school_admin", "athletic_director"));

        assertPermission(
                "athletics.coach_sheet",
                "Athletics & Activities",
                3160,
                false,
                List.of("district_admin", "school_admin", "athletic_director", "teacher"));

        assertPermission(
                "athletics.clearances_verify",
                "Athletics & Activities",
                3170,
                true,
                List.of("district_admin", "school_admin", "athletic_director", "school_nurse"));

        assertPermission(
                "rollover.financial",
                "Fees",
                3180,
                true,
                List.of("district_admin", "bookkeeper", "food_service_director", "registrar"));
    }

    @Test
    void schemaEnforcesSevenTablesExactNumericsNoDeleteCascadeZeroRlsAndCafeteriaExpand() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            // 1. All 7 V092 tables exist.
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.tables
                    WHERE schema_id = SCHEMA_ID(N'dbo')
                      AND name IN (
                          N'activity_teams',
                          N'activity_roster_members',
                          N'athletic_clearances',
                          N'eligibility_audit_runs',
                          N'eligibility_audit_rows',
                          N'financial_rollover_runs',
                          N'financial_rollover_items'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(7);
            }

            // 2. Exact numeric types only (zero FLOAT/REAL).
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS col
                    JOIN sys.types AS t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.activity_teams'),
                        OBJECT_ID(N'dbo.activity_roster_members'),
                        OBJECT_ID(N'dbo.athletic_clearances'),
                        OBJECT_ID(N'dbo.eligibility_audit_runs'),
                        OBJECT_ID(N'dbo.eligibility_audit_rows'),
                        OBJECT_ID(N'dbo.financial_rollover_runs'),
                        OBJECT_ID(N'dbo.financial_rollover_items')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 3. Every FK uses ON DELETE NO ACTION (delete_referential_action = 0) and all 29 FKs exist.
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.activity_teams'),
                        OBJECT_ID(N'dbo.activity_roster_members'),
                        OBJECT_ID(N'dbo.athletic_clearances'),
                        OBJECT_ID(N'dbo.eligibility_audit_runs'),
                        OBJECT_ID(N'dbo.eligibility_audit_rows'),
                        OBJECT_ID(N'dbo.financial_rollover_runs'),
                        OBJECT_ID(N'dbo.financial_rollover_items')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.activity_teams'),
                        OBJECT_ID(N'dbo.activity_roster_members'),
                        OBJECT_ID(N'dbo.athletic_clearances'),
                        OBJECT_ID(N'dbo.eligibility_audit_runs'),
                        OBJECT_ID(N'dbo.eligibility_audit_rows'),
                        OBJECT_ID(N'dbo.financial_rollover_runs'),
                        OBJECT_ID(N'dbo.financial_rollover_items')
                    )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(29);
            }

            // 4. Zero RLS policies.
            try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM sys.security_policies")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 5. Filtered unique indexes exist.
            try (ResultSet rs = s.executeQuery("""
                    SELECT name, is_unique, has_filter
                    FROM sys.indexes
                    WHERE object_id IN (
                        OBJECT_ID(N'dbo.eligibility_audit_runs'),
                        OBJECT_ID(N'dbo.financial_rollover_items')
                    )
                      AND name IN (
                          N'ux_eligibility_audit_runs_scheduled_week',
                          N'ux_fin_rollover_items_idempotency'
                      )
                    ORDER BY name
                    """)) {
                List<String> indexes = new ArrayList<>();
                while (rs.next()) {
                    indexes.add(rs.getString("name") + "|" + rs.getBoolean("is_unique") + "|" + rs.getBoolean("has_filter"));
                }
                assertThat(indexes).containsExactly(
                        "ux_eligibility_audit_runs_scheduled_week|true|true",
                        "ux_fin_rollover_items_idempotency|true|true");
            }

            // 6. Expand-only ck_caf_ledger_type includes year_end_carryforward and year_end_writeoff.
            try (ResultSet rs = s.executeQuery("""
                    SELECT definition
                    FROM sys.check_constraints
                    WHERE parent_object_id = OBJECT_ID(N'dbo.cafeteria_ledger_transactions')
                      AND name = N'ck_caf_ledger_type'
                    """)) {
                assertThat(rs.next()).isTrue();
                String def = rs.getString("definition");
                assertThat(def)
                        .contains("year_end_carryforward")
                        .contains("year_end_writeoff");
            }
        }
    }

    @Test
    void checkConstraintsEnforceMhsaaRangesJsonValidityAndFundIsolation() throws SQLException {
        // Invalid team_type rejected.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.activity_teams (school_id, school_year_id, team_type, season_code, name, level_code)
                VALUES (%d, %d, N'invalid_type', N'fall', N'Bad Team', N'varsity')
                """.formatted(schoolId, sourceYearId)))
                .isInstanceOf(SQLException.class);

        // Out-of-range mhsaa_credit_pct_min (> 100.00) rejected.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.activity_teams (school_id, school_year_id, team_type, season_code, name, level_code, mhsaa_credit_pct_min)
                VALUES (%d, %d, N'athletics', N'fall', N'Over 100 Team', N'varsity', 101.00)
                """.formatted(schoolId, sourceYearId)))
                .isInstanceOf(SQLException.class);

        // physical_expires_on < physical_exam_date rejected.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.athletic_clearances (student_id, school_year_id, physical_exam_date, physical_expires_on, clearance_status)
                VALUES (%d, %d, '2026-06-10', '2026-06-01', N'expired')
                """.formatted(studentAId, sourceYearId)))
                .isInstanceOf(SQLException.class);

        // Mismatched total_students vs counts rejected on eligibility_audit_runs.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.eligibility_audit_runs
                    (school_id, school_year_id, audit_week_of, trigger_source, total_students, eligible_count, probation_count, ineligible_count)
                VALUES (%d, %d, '2026-10-05', N'manual', 5, 1, 1, 1)
                """.formatted(schoolId, sourceYearId)))
                .isInstanceOf(SQLException.class);

        // Same source and target school year rejected on financial_rollover_runs.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.financial_rollover_runs (source_school_year_id, target_school_year_id, scope, status)
                VALUES (%d, %d, N'both', N'preview')
                """.formatted(sourceYearId, sourceYearId)))
                .isInstanceOf(SQLException.class);

        // Invalid summary_json rejected on financial_rollover_runs.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.financial_rollover_runs (source_school_year_id, target_school_year_id, scope, status, summary_json)
                VALUES (%d, %d, N'both', N'preview', N'{not-valid-json')
                """.formatted(sourceYearId, targetYearId)))
                .isInstanceOf(SQLException.class);

        long validRunId = insert("""
                INSERT INTO dbo.financial_rollover_runs (source_school_year_id, target_school_year_id, scope, status)
                VALUES (%d, %d, N'both', N'preview')
                """.formatted(sourceYearId, targetYearId));

        // Fund isolation: fees domain with Fund 25 rejected.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.financial_rollover_items
                    (rollover_run_id, student_id, school_id, ledger_domain, fund_code, opening_balance_cents, opening_balance_dollars, student_progression, disposition)
                VALUES (%d, %d, %d, N'fees', N'25', 1500, 15.00, N'returning', N'carry_forward')
                """.formatted(validRunId, studentAId, schoolId)))
                .isInstanceOf(SQLException.class);

        // Fund isolation: cafeteria domain with Fund 11 rejected.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.financial_rollover_items
                    (rollover_run_id, student_id, school_id, ledger_domain, fund_code, opening_balance_cents, opening_balance_dollars, student_progression, disposition)
                VALUES (%d, %d, %d, N'cafeteria', N'11', 800, 8.00, N'returning', N'carry_forward')
                """.formatted(validRunId, studentAId, schoolId)))
                .isInstanceOf(SQLException.class);

        // Self-sibling transfer rejected.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.financial_rollover_items
                    (rollover_run_id, student_id, school_id, ledger_domain, fund_code, opening_balance_cents, opening_balance_dollars, student_progression, disposition, target_sibling_student_id)
                VALUES (%d, %d, %d, N'cafeteria', N'25', 800, 8.00, N'graduating', N'sibling_transfer', %d)
                """.formatted(validRunId, studentBId, schoolId, studentBId)))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void auditTriggersCaptureInsertUpdateAndDeleteOnAllFiveMutableTables() throws Exception {
        ActorContextConnection actorConn = new ActorContextConnection(dataSource());

        long teamId = actorConn.callAs(adminUserId, conn -> {
            long id = insert(conn, """
                    INSERT INTO dbo.activity_teams
                        (school_id, school_year_id, team_type, season_code, name, level_code, mhsaa_credit_pct_min, min_gpa)
                    VALUES (?, ?, N'athletics', N'fall', N'Varsity Soccer', N'varsity', 66.00, 2.000)
                    """, schoolId, sourceYearId);
            executeUpdate(conn, "UPDATE dbo.activity_teams SET min_gpa = 2.250 WHERE id = ?", id);
            return id;
        });

        long rosterId = actorConn.callAs(adminUserId, conn -> {
            long id = insert(conn, """
                    INSERT INTO dbo.activity_roster_members
                        (team_id, student_id, roster_status, jersey_number, added_by_user_id)
                    VALUES (?, ?, N'active', N'10', ?)
                    """, teamId, studentAId, adminUserId);
            executeUpdate(conn, "UPDATE dbo.activity_roster_members SET roster_status = N'probation' WHERE id = ?", id);
            executeUpdate(conn, "DELETE FROM dbo.activity_roster_members WHERE id = ?", id);
            return id;
        });

        actorConn.runAs(adminUserId, conn ->
                executeUpdate(conn, "DELETE FROM dbo.activity_teams WHERE id = ?", teamId));

        long clearanceId = actorConn.callAs(adminUserId, conn -> {
            long id = insert(conn, """
                    INSERT INTO dbo.athletic_clearances
                        (student_id, school_year_id, physical_exam_date, physical_expires_on,
                         concussion_ack_on, parent_consent_on, clearance_status, verified_by_user_id, verified_at)
                    VALUES (?, ?, '2026-05-01', '2027-06-30', '2026-08-01', '2026-08-01', N'cleared', ?, SYSUTCDATETIME())
                    """, studentAId, sourceYearId, adminUserId);
            executeUpdate(conn, "UPDATE dbo.athletic_clearances SET clearance_status = N'expiring_soon' WHERE id = ?", id);
            executeUpdate(conn, "DELETE FROM dbo.athletic_clearances WHERE id = ?", id);
            return id;
        });

        long rolloverRunId = actorConn.callAs(adminUserId, conn -> {
            long id = insert(conn, """
                    INSERT INTO dbo.financial_rollover_runs
                        (source_school_year_id, target_school_year_id, scope, status, created_by_user_id)
                    VALUES (?, ?, N'both', N'preview', ?)
                    """, sourceYearId, targetYearId, adminUserId);
            executeUpdate(conn, """
                    UPDATE dbo.financial_rollover_runs
                    SET status = N'executed', executed_by_user_id = ?, executed_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """, adminUserId, id);
            return id;
        });

        long rolloverItemId = actorConn.callAs(adminUserId, conn -> {
            long id = insert(conn, """
                    INSERT INTO dbo.financial_rollover_items
                        (rollover_run_id, student_id, school_id, ledger_domain, fund_code,
                         opening_balance_cents, opening_balance_dollars, student_progression, disposition)
                    VALUES (?, ?, ?, N'fees', N'11', 2500, 25.00, N'graduating', N'pending_refund')
                    """, rolloverRunId, studentBId, schoolId);
            executeUpdate(conn, """
                    UPDATE dbo.financial_rollover_items
                    SET disposition = N'settled', resolution_note = N'Check mailed', resolved_by_user_id = ?, resolved_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """, adminUserId, id);
            executeUpdate(conn, "DELETE FROM dbo.financial_rollover_items WHERE id = ?", id);
            return id;
        });

        actorConn.runAs(adminUserId, conn ->
                executeUpdate(conn, "DELETE FROM dbo.financial_rollover_runs WHERE id = ?", rolloverRunId));

        assertAuditOperations("activity_teams", teamId, adminUserId);
        assertAuditOperations("activity_roster_members", rosterId, adminUserId);
        assertAuditOperations("athletic_clearances", clearanceId, adminUserId);
        assertAuditOperations("financial_rollover_runs", rolloverRunId, adminUserId);
        assertAuditOperations("financial_rollover_items", rolloverItemId, adminUserId);

        Map<String, String> teamUpdates = auditedValues("activity_teams", teamId, "UPDATE", adminUserId);
        assertThat(teamUpdates).containsEntry("min_gpa", "2.250");

        Map<String, String> itemUpdates = auditedValues("financial_rollover_items", rolloverItemId, "UPDATE", adminUserId);
        assertThat(itemUpdates)
                .containsEntry("disposition", "settled")
                .containsEntry("resolution_note", "Check mailed");
    }

    @Test
    void eligibilityAuditRunsAndRowsAreImmutableAndThrow52093OnUpdateOrDelete() throws SQLException {
        long teamId = insert("""
                INSERT INTO dbo.activity_teams
                    (school_id, school_year_id, team_type, season_code, name, level_code)
                VALUES (%d, %d, N'athletics', N'winter', N'Varsity Basketball', N'varsity')
                """.formatted(schoolId, sourceYearId));

        long runId = insert("""
                INSERT INTO dbo.eligibility_audit_runs
                    (school_id, school_year_id, audit_week_of, trigger_source,
                     total_students, eligible_count, probation_count, ineligible_count, created_by_user_id)
                VALUES (%d, %d, '2026-10-12', N'scheduled', 1, 1, 0, 0, %d)
                """.formatted(schoolId, sourceYearId, adminUserId));

        long rowId = insert("""
                INSERT INTO dbo.eligibility_audit_rows
                    (audit_run_id, team_id, student_id, credits_attempted, credits_passing,
                     credit_pass_pct, term_gpa, clearance_status, fee_cleared, eligibility_status, reason_codes_json)
                VALUES (%d, %d, %d, 6.00, 6.00, 100.000, 3.500, N'cleared', 1, N'eligible', N'[]')
                """.formatted(runId, teamId, studentAId));

        // Duplicate scheduled run for the same school + audit_week_of rejected by filtered unique index.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.eligibility_audit_runs
                    (school_id, school_year_id, audit_week_of, trigger_source,
                     total_students, eligible_count, probation_count, ineligible_count)
                VALUES (%d, %d, '2026-10-12', N'scheduled', 0, 0, 0, 0)
                """.formatted(schoolId, sourceYearId)))
                .isInstanceOf(SQLException.class);

        long emptyManualRunId = insert("""
                INSERT INTO dbo.eligibility_audit_runs
                    (school_id, school_year_id, audit_week_of, trigger_source,
                     total_students, eligible_count, probation_count, ineligible_count, created_by_user_id)
                VALUES (%d, %d, '2026-10-12', N'manual', 0, 0, 0, 0, %d)
                """.formatted(schoolId, sourceYearId, adminUserId));

        try (Connection c = connect()) {
            SQLException updateRunEx = catchThrowableOfType(
                    () -> executeUpdate(c, "UPDATE dbo.eligibility_audit_runs SET eligible_count = 0, ineligible_count = 1 WHERE id = ?", runId),
                    SQLException.class);
            assertThat((Throwable) updateRunEx).isNotNull();
            assertThat(sqlErrorCode(updateRunEx)).isEqualTo(AUDIT_IMMUTABLE_ERROR);

            SQLException deleteRunEx = catchThrowableOfType(
                    () -> executeUpdate(c, "DELETE FROM dbo.eligibility_audit_runs WHERE id = ?", emptyManualRunId),
                    SQLException.class);
            assertThat((Throwable) deleteRunEx).isNotNull();
            assertThat(sqlErrorCode(deleteRunEx)).isEqualTo(AUDIT_IMMUTABLE_ERROR);

            SQLException updateRowEx = catchThrowableOfType(
                    () -> executeUpdate(c, "UPDATE dbo.eligibility_audit_rows SET eligibility_status = N'ineligible' WHERE id = ?", rowId),
                    SQLException.class);
            assertThat((Throwable) updateRowEx).isNotNull();
            assertThat(sqlErrorCode(updateRowEx)).isEqualTo(AUDIT_IMMUTABLE_ERROR);

            SQLException deleteRowEx = catchThrowableOfType(
                    () -> executeUpdate(c, "DELETE FROM dbo.eligibility_audit_rows WHERE id = ?", rowId),
                    SQLException.class);
            assertThat((Throwable) deleteRowEx).isNotNull();
            assertThat(sqlErrorCode(deleteRowEx)).isEqualTo(AUDIT_IMMUTABLE_ERROR);
        }
    }

    @Test
    void sisQueryIsDeniedAllSevenNewTables() {
        for (String table : List.of(
                "dbo.activity_teams",
                "dbo.activity_roster_members",
                "dbo.athletic_clearances",
                "dbo.eligibility_audit_runs",
                "dbo.eligibility_audit_rows",
                "dbo.financial_rollover_runs",
                "dbo.financial_rollover_items")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminUserId, "SELECT TOP (1) * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on %s", table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL error 229 on %s", table).isEqualTo(PERMISSION_DENIED);
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static void assertAuditOperations(String tableName, long recordId, long actorId) throws SQLException {
        List<String> ops = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT DISTINCT operation
                        FROM dbo.record_changes
                        WHERE table_name = ?
                          AND record_id = ?
                          AND actor_user_id = ?
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ops.add(rs.getString("operation"));
                }
            }
        }
        assertThat(ops)
                .as("record_changes operations on %s#%d for actor %d", tableName, recordId, actorId)
                .containsExactlyInAnyOrder("INSERT", "UPDATE", "DELETE");
    }

    private static Map<String, String> auditedValues(
            String tableName, long recordId, String operation, long actorId) throws SQLException {
        Map<String, String> out = new LinkedHashMap<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name, new_value
                        FROM dbo.record_changes
                        WHERE table_name = ?
                          AND record_id = ?
                          AND operation = ?
                          AND actor_user_id = ?
                        ORDER BY id ASC
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setString(3, operation);
            ps.setLong(4, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString("column_name"), rs.getString("new_value"));
                }
            }
        }
        return out;
    }

    private static void assertPermission(
            String key,
            String expectedArea,
            int expectedSortOrder,
            boolean expectedSensitive,
            List<String> expectedRoles) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT area, sort_order, sensitive
                        FROM dbo.permissions
                        WHERE permission_key COLLATE DATABASE_DEFAULT = ?
                        """)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("permission %s exists", key).isTrue();
                assertThat(rs.getString("area")).isEqualTo(expectedArea);
                assertThat(rs.getInt("sort_order")).isEqualTo(expectedSortOrder);
                assertThat(rs.getBoolean("sensitive")).isEqualTo(expectedSensitive);
            }
        }

        List<String> assignedRoles = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT r.role_key
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
                        WHERE rp.permission_key COLLATE DATABASE_DEFAULT = ?
                        ORDER BY r.role_key
                        """)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    assignedRoles.add(rs.getString(1));
                }
            }
        }
        assertThat(assignedRoles).containsExactlyInAnyOrderElementsOf(expectedRoles);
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

    private static void assignRole(long userId, String roleKey, Long schoolScope) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolScope == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolScope);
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
                "v092-dist", "V092 Athletics and Rollover District", Set.of("v092-dist.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect()) {
            return insert(c, sql);
        }
    }

    private static long insert(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SET NOCOUNT ON; " + sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private static void executeUpdate(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }
}
