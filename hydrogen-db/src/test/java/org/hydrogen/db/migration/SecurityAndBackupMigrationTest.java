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
 * Live SQL Server verification for {@code V063__mfa_hardening_and_encrypted_backup_dr.sql}:
 * <ul>
 *   <li>P0-31: {@code hardware_only_for_district_admin = 1} (AAL3 default), {@code require_mfa_for_privileged = 1},
 *       {@code student_stability_liaison} in {@code privileged_role_keys}, and audit trigger coverage.</li>
 *   <li>P0-32 &amp; P1-37: {@code require_encryption = 1}, {@code rpo_target_minutes} (15..10080),
 *       {@code rto_target_minutes} (15..4320), {@code encryption_certificate} identifier CHECK,
 *       {@code log_backup} CHECK constraint, finalized run immutability ({@code THROW 51029}),
 *       audit triggers, exact numeric types, zero {@code ON DELETE CASCADE}, and {@code sis_query} SQL 229 denials.</li>
 * </ul>
 */
class SecurityAndBackupMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int BACKUP_RUNS_IMMUTABLE = 51029;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long adminUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("sec_backup_v063");
        MIGRATOR.migrateDistrict(district(), dataSource());

        insert("INSERT INTO dbo.districts (slug, name) VALUES (N'sec-v063', N'Security V063 District')");
        adminUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@v063.test', N'Jordan SecAdmin')");
        assignRole(adminUserId, "district_admin", null);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void passkeyPolicyDefaultsEnforceAal3HardwareAndPrivilegedMfa() throws SQLException {
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT hardware_only_for_district_admin,
                               require_mfa_for_privileged,
                               require_uv_for_privileged,
                               privileged_role_keys
                        FROM dbo.district_passkey_policies
                        WHERE id = 1
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean("hardware_only_for_district_admin")).isTrue();
            assertThat(rs.getBoolean("require_mfa_for_privileged")).isTrue();
            assertThat(rs.getBoolean("require_uv_for_privileged")).isTrue();
            assertThat(rs.getString("privileged_role_keys"))
                    .contains("district_admin")
                    .contains("school_nurse")
                    .contains("sped_director")
                    .contains("counselor")
                    .contains("food_service_director")
                    .contains("bookkeeper")
                    .contains("student_stability_liaison");
        }
    }

    @Test
    void backupPolicyDefaultsAndRpoRtoAndCertificateBoundsAreEnforced() throws SQLException {
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT encryption_certificate,
                               require_encryption,
                               offsite_target_uri,
                               offsite_immutable_lock,
                               rpo_target_minutes,
                               rto_target_minutes
                        FROM dbo.district_backup_policies
                        WHERE id = 1
                        """)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("encryption_certificate")).isNull();
            assertThat(rs.getBoolean("require_encryption")).isTrue();
            assertThat(rs.getString("offsite_target_uri")).isNull();
            assertThat(rs.getBoolean("offsite_immutable_lock")).isFalse();
            assertThat(rs.getInt("rpo_target_minutes")).isEqualTo(1440);
            assertThat(rs.getInt("rto_target_minutes")).isEqualTo(240);
        }

        // RPO bounds: 15..10080 minutes
        assertThat((Throwable) catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_policies SET rpo_target_minutes = 14 WHERE id = 1"),
                SQLException.class)).isNotNull();
        assertThat((Throwable) catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_policies SET rpo_target_minutes = 10081 WHERE id = 1"),
                SQLException.class)).isNotNull();

        // RTO bounds: 15..4320 minutes
        assertThat((Throwable) catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_policies SET rto_target_minutes = 14 WHERE id = 1"),
                SQLException.class)).isNotNull();
        assertThat((Throwable) catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_policies SET rto_target_minutes = 4321 WHERE id = 1"),
                SQLException.class)).isNotNull();

        // Unsafe certificate identifier rejected
        assertThat((Throwable) catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_policies SET encryption_certificate = N'bad;cert' WHERE id = 1"),
                SQLException.class)).isNotNull();
        assertThat((Throwable) catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_policies SET encryption_certificate = N'' WHERE id = 1"),
                SQLException.class)).isNotNull();

        // Valid updates pass and audit via dbo.record_changes
        try {
            new ActorContextConnection(dataSource()).runAs(adminUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.district_backup_policies
                        SET encryption_certificate = N'HydrogenBackupCert_2026',
                            offsite_target_uri = N's3://district-backups/hydrogen-sis',
                            offsite_immutable_lock = 1,
                            rpo_target_minutes = 60,
                            rto_target_minutes = 120,
                            updated_by_user_id = ?
                        WHERE id = 1
                        """)) {
                    ps.setLong(1, adminUserId);
                    ps.executeUpdate();
                }
            });

            assertThat(auditColumns("district_backup_policies", 1L, adminUserId))
                    .contains(
                            "encryption_certificate",
                            "offsite_target_uri",
                            "offsite_immutable_lock",
                            "rpo_target_minutes",
                            "rto_target_minutes");
        } finally {
            execute("""
                    UPDATE dbo.district_backup_policies
                    SET encryption_certificate = NULL,
                        require_encryption = 1,
                        offsite_target_uri = NULL,
                        offsite_immutable_lock = 0,
                        rpo_target_minutes = 1440,
                        rto_target_minutes = 240,
                        updated_by_user_id = NULL
                    WHERE id = 1
                    """);
        }
    }

    @Test
    void backupRunsAllowsLogBackupTracksComplianceAndEnforcesFinalizedImmutability() throws Exception {
        long runningId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.district_backup_runs
                        (run_kind, trigger_source, status, database_name, triggered_by_user_id)
                    VALUES (N'log_backup', N'manual', N'running', N'sec_v063', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    return keys.getLong(1);
                }
            }
        });

        // Running -> finalized transition succeeds once
        new ActorContextConnection(dataSource()).runAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.district_backup_runs
                    SET status = N'succeeded',
                        encrypted = 1,
                        offsite_manifest_sha256 = ?,
                        offsite_synced_at = SYSUTCDATETIME(),
                        rpo_compliant = 1,
                        rto_compliant = 1,
                        finished_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setString(1, "a".repeat(64));
                ps.setLong(2, runningId);
                ps.executeUpdate();
            }
        });

        assertThat(auditColumns("district_backup_runs", runningId, adminUserId))
                .contains("encrypted", "offsite_manifest_sha256", "rpo_compliant", "rto_compliant");

        // Finalized row cannot be modified or deleted (THROW 51029)
        SQLException updateFinalized = catchThrowableOfType(
                () -> execute("UPDATE dbo.district_backup_runs SET status = N'failed' WHERE id = " + runningId),
                SQLException.class);
        assertThat((Throwable) updateFinalized).isNotNull();
        assertThat(updateFinalized.getErrorCode()).isEqualTo(BACKUP_RUNS_IMMUTABLE);

        SQLException deleteFinalized = catchThrowableOfType(
                () -> execute("DELETE FROM dbo.district_backup_runs WHERE id = " + runningId),
                SQLException.class);
        assertThat((Throwable) deleteFinalized).isNotNull();
        assertThat(deleteFinalized.getErrorCode()).isEqualTo(BACKUP_RUNS_IMMUTABLE);

        // Unknown run_kind still rejected
        SQLException badKind = catchThrowableOfType(() -> insert("""
                INSERT INTO dbo.district_backup_runs
                    (run_kind, trigger_source, status, database_name)
                VALUES (N'tail_snapshot', N'manual', N'running', N'sec_v063')
                """), SQLException.class);
        assertThat((Throwable) badKind).isNotNull();
    }

    @Test
    void sisQueryDeniedAndZeroFloatOrCascade() throws SQLException {
        for (String tableName : List.of(
                "dbo.district_passkey_policies",
                "dbo.district_backup_policies",
                "dbo.district_backup_runs")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminUserId, "SELECT TOP 1 * FROM " + tableName, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query must be denied on " + tableName).isNotNull();
            assertThat(denied.getCause()).isInstanceOf(SQLException.class);
            assertThat(((SQLException) denied.getCause()).getErrorCode()).isEqualTo(PERMISSION_DENIED);
        }

        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns col
                    JOIN sys.types t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.district_passkey_policies'),
                        OBJECT_ID(N'dbo.district_backup_policies'),
                        OBJECT_ID(N'dbo.district_backup_runs')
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
                        OBJECT_ID(N'dbo.district_passkey_policies'),
                        OBJECT_ID(N'dbo.district_backup_policies'),
                        OBJECT_ID(N'dbo.district_backup_runs')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    private static List<String> auditColumns(String tableName, long recordId, long expectedActorId) throws SQLException {
        List<String> cols = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name, actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = ? AND record_id = ?
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (rs.getLong("actor_user_id") == expectedActorId) {
                        cols.add(rs.getString("column_name"));
                    }
                }
            }
        }
        return cols;
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolId);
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
                "sec-v063", "Security V063 District", Set.of("sec-v063.test"),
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
