package org.hydrogen.domain.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.migration.MigrationModels.AppliedKeyEntry;
import org.hydrogen.domain.migration.MigrationModels.CommitBatchResult;
import org.hydrogen.domain.migration.MigrationModels.CutoverBatchDetail;
import org.hydrogen.domain.migration.MigrationModels.LoadRowOutcome;
import org.hydrogen.domain.migration.MigrationModels.RollbackBatchResult;
import org.hydrogen.domain.migration.MigrationModels.StageBatchResult;
import org.hydrogen.domain.migration.MigrationModels.StagedRowRecord;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.hydrogen.migrate.historical.HistoricalRowSpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Live SQL Server domain verification for {@code V094} and {@link MigrationStagingService}:
 * <ul>
 *   <li>Permission dual-seed ({@code district.migration_cutover_manage}, {@code area = 'administration'},
 *       {@code sensitive = 1}, {@code sort_order = 3210}) into {@code dbo.permissions} and
 *       {@code dbo.role_permissions};</li>
 *   <li>Schema invariants: {@code ON DELETE NO ACTION}, zero approximate numerics, zero RLS policies,
 *       explicit {@code sis_query} DENY (SQL error 229) on all 3 tables;</li>
 *   <li>Dry-run staging, validation error/banned-column gating, and SHA-256 idempotent staging;</li>
 *   <li>Atomic {@link AppLockService}-serialized commit, idempotent retry, PII-free reconciliation JSON,
 *       reverse-order deterministic rollback restoration, and {@code dbo.record_changes} attribution.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MigrationStagingServiceTest {

    private static final int SQL_PERMISSION_DENIED = 229;
    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-09-15T14:30:00Z"), ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static StubDomainLoader stubLoader;
    private static MigrationStagingService service;

    private static long districtAdminId;
    private static long dataAdminId;
    private static long teacherId;

    private static long committedBatchId;
    private static byte[] validCsvBytes;

    @BeforeAll
    static void migrateAndSeed() {
        dbName = SharedSqlServer.createDatabase("t301_migration_staging");
        ds = pool(dbName);
        jdbc = JdbcClient.create(ds);

        TenantDescriptor tenant = new TenantDescriptor(
                "cutover-test", "Cutover Verification District", Set.of("cutover.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        // Create a simple test-only target table to exercise INSERT, UPDATE + prior snapshot, SKIP, and rollback.
        jdbc.sql("""
                CREATE TABLE dbo.t301_stub_targets (
                    id          BIGINT IDENTITY(1,1) NOT NULL PRIMARY KEY,
                    natural_key NVARCHAR(64)         NOT NULL UNIQUE,
                    status_code NVARCHAR(32)         NOT NULL,
                    score_val   DECIMAL(6,2)         NOT NULL
                )
                """).update();
        jdbc.sql("""
                INSERT INTO dbo.t301_stub_targets (natural_key, status_code, score_val)
                VALUES (N'k-existing', N'prior_status', 75.00),
                       (N'k-locked',   N'locked_status', 90.00)
                """).update();

        districtAdminId = userWithRole("dadmin@cutover.test", "District Admin", "district_admin");
        dataAdminId = userWithRole("dataadmin@cutover.test", "Data Admin", "data_admin");
        teacherId = userWithRole("teacher@cutover.test", "Classroom Teacher", "teacher");

        stubLoader = new StubDomainLoader();
        service = new MigrationStagingService(List.of(stubLoader), new AppLockService(), FIXED_CLOCK);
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
    void v094SchemaPermissionsNoActionAndSisQueryDeny229AreEnforced() throws Exception {
        // 1. Dual-seeded permission metadata and role grants.
        record PermRow(String area, boolean sensitive, int sortOrder, String defaultRoleKeys) {}
        PermRow perm = jdbc.sql("""
                        SELECT area, sensitive, sort_order, default_role_keys
                        FROM dbo.permissions
                        WHERE permission_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                        """)
                .param(MigrationModels.PERM_MIGRATION_CUTOVER)
                .query((rs, n) -> new PermRow(
                        rs.getString("area"),
                        rs.getBoolean("sensitive"),
                        rs.getInt("sort_order"),
                        rs.getString("default_role_keys")))
                .single();
        assertThat(perm.area()).isEqualTo("administration");
        assertThat(perm.sensitive()).isTrue();
        assertThat(perm.sortOrder()).isEqualTo(3210);

        List<String> grantedRoles = jdbc.sql("""
                        SELECT r.role_key
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
                        WHERE rp.permission_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                        ORDER BY r.role_key
                        """)
                .param(MigrationModels.PERM_MIGRATION_CUTOVER)
                .query(String.class)
                .list();
        assertThat(grantedRoles).contains("district_admin", "data_admin");

        // 2. All FKs on V094 tables are ON DELETE NO ACTION, zero FLOAT/REAL, zero RLS security policies.
        int cascadeFks = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM sys.foreign_keys
                        WHERE delete_referential_action <> 0
                          AND OBJECT_NAME(parent_object_id) IN (
                              N'migration_cutover_batches',
                              N'migration_staged_rows',
                              N'migration_batch_applied_keys'
                          )
                        """).query(Integer.class).single();
        assertThat(cascadeFks).isZero();

        int approxCols = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM sys.columns AS c
                        JOIN sys.types AS t ON t.user_type_id = c.user_type_id
                        WHERE OBJECT_NAME(c.object_id) IN (
                              N'migration_cutover_batches',
                              N'migration_staged_rows',
                              N'migration_batch_applied_keys'
                          )
                          AND t.name IN (N'float', N'real')
                        """).query(Integer.class).single();
        assertThat(approxCols).isZero();

        int rlsPolicies = jdbc.sql("SELECT COUNT(*) FROM sys.security_policies").query(Integer.class).single();
        assertThat(rlsPolicies).isZero();

        // 3. Explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query in catalog (3 tables x 4 perms = 12).
        int denyCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM sys.database_permissions AS dp
                        JOIN sys.database_principals AS pr ON pr.principal_id = dp.grantee_principal_id
                        WHERE pr.name = N'sis_query'
                          AND dp.state = 'D'
                          AND dp.permission_name IN (N'SELECT', N'INSERT', N'UPDATE', N'DELETE')
                          AND dp.major_id IN (
                              OBJECT_ID(N'dbo.migration_cutover_batches'),
                              OBJECT_ID(N'dbo.migration_staged_rows'),
                              OBJECT_ID(N'dbo.migration_batch_applied_keys')
                          )
                        """).query(Integer.class).single();
        assertThat(denyCount).isEqualTo(12);

        // 4. Live EXECUTE AS USER = 'sis_query' hits SQL Server error 229 on all 3 tables.
        try (Connection conn = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
                Statement st = conn.createStatement()) {
            st.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
            for (String table : List.of(
                    "dbo.migration_cutover_batches",
                    "dbo.migration_staged_rows",
                    "dbo.migration_batch_applied_keys")) {
                assertThat(sqlErrorCode(st, "SELECT TOP (1) * FROM " + table))
                        .as("SELECT %s as sis_query", table).isEqualTo(SQL_PERMISSION_DENIED);
                assertThat(sqlErrorCode(st, "DELETE FROM " + table))
                        .as("DELETE %s as sis_query", table).isEqualTo(SQL_PERMISSION_DENIED);
            }
        }
    }

    @Test
    @Order(2)
    void unauthorizedRoleIsDeniedAndInvalidOrClinicalCsvCannotCommit() {
        assertThat(service.hasMigrationCutoverAccess(ds, teacherId)).isFalse();
        assertThat(service.hasMigrationCutoverAccess(ds, districtAdminId)).isTrue();
        assertThat(service.hasMigrationCutoverAccess(ds, dataAdminId)).isTrue();

        byte[] sample = "student_sis_id,record_key,status_code,score_val\nS-1,K-1,present,95.00\n"
                .getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> service.stageBatch(
                ds, teacherId, HistoricalDomain.ATTENDANCE_DAILY, "unauth.csv", sample))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.listBatches(ds, teacherId))
                .isInstanceOf(SecurityException.class);

        // Banned clinical-note column stages as blocked ('staged') and refuses commit.
        byte[] bannedClinical = """
                student_sis_id,record_key,status_code,score_val,plan_clinical_notes
                S-1,K-CLIN,present,95.00,Sensitive clinical text
                """.getBytes(StandardCharsets.UTF_8);
        StageBatchResult clinicalStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ATTENDANCE_DAILY, "clinical.csv", bannedClinical);
        assertThat(clinicalStage.report().isReady()).isFalse();
        assertThat(clinicalStage.batch().status()).isEqualTo(MigrationModels.STATUS_STAGED);
        assertThat(clinicalStage.batch().canCommit()).isFalse();
        assertThatThrownBy(() -> service.commitBatch(ds, districtAdminId, clinicalStage.batch().id()))
                .isInstanceOf(IllegalStateException.class);

        // Row validation error also blocks commit.
        byte[] badRow = """
                student_sis_id,record_key,status_code,score_val
                S-2,K-BAD,present,not_a_number
                """.getBytes(StandardCharsets.UTF_8);
        StageBatchResult badStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ATTENDANCE_DAILY, "bad_row.csv", badRow);
        assertThat(badStage.batch().status()).isEqualTo(MigrationModels.STATUS_STAGED);
        assertThat(badStage.batch().errorRows()).isEqualTo(1);
        assertThatThrownBy(() -> service.commitBatch(ds, districtAdminId, badStage.batch().id()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @Order(3)
    void stageCommitIdempotencyAndReconciliationJsonWorkEndToEnd() {
        validCsvBytes = """
                student_sis_id,record_key,status_code,score_val
                S-100,k-new-1,present,100.00
                S-101,k-existing,updated_status,88.50
                S-102,k-locked,ignored_status,50.00
                S-103,k-new-2,tardy,92.25
                """.getBytes(StandardCharsets.UTF_8);

        StageBatchResult staged = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ATTENDANCE_DAILY, "historical_2024.csv", validCsvBytes);
        committedBatchId = staged.batch().id();

        assertThat(staged.duplicateCommittedBatch()).isFalse();
        assertThat(staged.report().isReady()).isTrue();
        assertThat(staged.batch().status()).isEqualTo(MigrationModels.STATUS_VALIDATED);
        assertThat(staged.batch().canCommit()).isTrue();
        assertThat(staged.batch().totalRows()).isEqualTo(4);
        assertThat(staged.batch().validRows()).isEqualTo(4);

        // Commit atomically under AppLockService + ActorContextConnection.
        CommitBatchResult committed = service.commitBatch(ds, districtAdminId, committedBatchId);
        assertThat(committed.alreadyCommitted()).isFalse();
        assertThat(committed.batch().isCommitted()).isTrue();
        assertThat(committed.batch().committedByUserId()).isEqualTo(districtAdminId);
        assertThat(committed.batch().committedAt()).isNotNull();
        assertThat(committed.inserts()).isEqualTo(2);
        assertThat(committed.updates()).isEqualTo(1);
        assertThat(committed.skips()).isEqualTo(1);
        assertThat(committed.appliedKeysRecorded()).isEqualTo(3);

        // Target table reflects inserts, update, and preserved locked row.
        assertThat(targetStatus("k-new-1")).isEqualTo("present");
        assertThat(targetStatus("k-new-2")).isEqualTo("tardy");
        assertThat(targetStatus("k-existing")).isEqualTo("updated_status");
        assertThat(targetScore("k-existing")).isEqualByComparingTo("88.50");
        assertThat(targetStatus("k-locked")).isEqualTo("locked_status");

        // Idempotent commit retry: no duplicate writes.
        CommitBatchResult retry = service.commitBatch(ds, districtAdminId, committedBatchId);
        assertThat(retry.alreadyCommitted()).isTrue();
        assertThat(retry.appliedKeysRecorded()).isEqualTo(3);
        assertThat(count("dbo.t301_stub_targets")).isEqualTo(4);

        // SHA-256 idempotent staging: re-uploading identical bytes returns existing committed batch without new row.
        int batchesBefore = count("dbo.migration_cutover_batches");
        StageBatchResult duplicateStage = service.stageBatch(
                ds, dataAdminId, HistoricalDomain.ATTENDANCE_DAILY, "historical_2024_copy.csv", validCsvBytes);
        assertThat(duplicateStage.duplicateCommittedBatch()).isTrue();
        assertThat(duplicateStage.existingCommittedBatchId()).isEqualTo(committedBatchId);
        assertThat(count("dbo.migration_cutover_batches")).isEqualTo(batchesBefore);

        // Batch detail & reconciliation JSON (PII-free).
        CutoverBatchDetail detail = service.getBatchDetail(ds, districtAdminId, committedBatchId);
        assertThat(detail.totalStagedRows()).isEqualTo(4);
        assertThat(detail.appliedKeys()).hasSize(3)
                .extracting(AppliedKeyEntry::appliedOrder)
                .containsExactly(1, 2, 3);

        String reconJson = service.exportReconciliationJson(ds, districtAdminId, committedBatchId);
        JsonNode recon = JSON.readTree(reconJson);
        assertThat(recon.path("domain").asText()).isEqualTo("attendance_daily");
        assertThat(recon.path("status").asText()).isEqualTo("committed");
        assertThat(recon.path("appliedCounts").path("inserts").asInt()).isEqualTo(2);
        assertThat(recon.path("appliedCounts").path("updates").asInt()).isEqualTo(1);
        assertThat(recon.path("appliedCounts").path("skips").asInt()).isEqualTo(1);
        assertThat(reconJson)
                .doesNotContain("S-100")
                .doesNotContain("S-101")
                .doesNotContain("S-102")
                .doesNotContain("S-103");
    }

    @Test
    @Order(4)
    void rollbackReversesAppliedKeysInStrictDescendingOrderAndAuditsRecordChanges() {
        stubLoader.rollbackOrderSeen.clear();

        RollbackBatchResult rolledBack = service.rollbackBatch(ds, districtAdminId, committedBatchId);
        assertThat(rolledBack.alreadyRolledBack()).isFalse();
        assertThat(rolledBack.keysReversed()).isEqualTo(3);
        assertThat(rolledBack.batch().isRolledBack()).isTrue();
        assertThat(rolledBack.batch().rolledBackByUserId()).isEqualTo(districtAdminId);
        assertThat(rolledBack.batch().rolledBackAt()).isNotNull();

        // Applied keys reversed in exact descending applied_order: 3 -> 2 -> 1.
        assertThat(stubLoader.rollbackOrderSeen).containsExactly(3, 2, 1);

        // Inserted rows removed; updated row restored to exact prior snapshot; skipped row untouched.
        assertThat(count("dbo.t301_stub_targets")).isEqualTo(2);
        assertThat(targetStatus("k-existing")).isEqualTo("prior_status");
        assertThat(targetScore("k-existing")).isEqualByComparingTo("75.00");
        assertThat(targetStatus("k-locked")).isEqualTo("locked_status");

        // Staged rows marked rolled_back for inserted/updated rows, skipped stays skipped.
        List<String> rowActions = jdbc.sql("""
                        SELECT action_taken
                        FROM dbo.migration_staged_rows
                        WHERE batch_id = ?
                        ORDER BY source_line ASC
                        """)
                .param(committedBatchId)
                .query(String.class)
                .list();
        assertThat(rowActions).containsExactly("rolled_back", "rolled_back", "skipped", "rolled_back");

        // Idempotent rollback retry.
        RollbackBatchResult secondRollback = service.rollbackBatch(ds, districtAdminId, committedBatchId);
        assertThat(secondRollback.alreadyRolledBack()).isTrue();
        assertThat(secondRollback.keysReversed()).isZero();

        // Verify dbo.record_changes captured mutations on all 3 V094 tables with actor attribution
        // and omitted sensitive payload_json / prior_snapshot_json diffs.
        for (String table : List.of(
                "migration_cutover_batches",
                "migration_staged_rows",
                "migration_batch_applied_keys")) {
            int actorRows = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.record_changes
                            WHERE table_name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                              AND actor_user_id = ?
                            """)
                    .params(table, districtAdminId)
                    .query(Integer.class)
                    .single();
            assertThat(actorRows).as("record_changes actor attribution on %s", table).isPositive();
        }

        int leakedPayloadCols = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name COLLATE DATABASE_DEFAULT IN (
                            N'migration_staged_rows', N'migration_batch_applied_keys'
                        )
                          AND column_name COLLATE DATABASE_DEFAULT IN (
                            N'payload_json', N'student_sis_id', N'prior_snapshot_json'
                        )
                        """).query(Integer.class).single();
        assertThat(leakedPayloadCols).isZero();
    }

    // ---- Stub Loader & Test Helpers --------------------------------------------------------------------

    private static final class StubDomainLoader implements HistoricalDomainLoader {

        final List<Integer> rollbackOrderSeen = new ArrayList<>();

        private final HistoricalRowSpec spec = new HistoricalRowSpec() {
            @Override
            public HistoricalDomain domain() {
                return HistoricalDomain.ATTENDANCE_DAILY;
            }

            @Override
            public List<String> requiredHeaders() {
                return List.of("student_sis_id", "record_key", "status_code", "score_val");
            }

            @Override
            public String naturalKey(Map<String, String> row) {
                return HistoricalRowSpec.normalizeKeyPart(HistoricalRowSpec.field(row, "record_key"));
            }

            @Override
            public List<RowFinding> validateRow(int lineNumber, Map<String, String> row) {
                List<RowFinding> out = new ArrayList<>();
                if (HistoricalRowSpec.field(row, "record_key").isEmpty()) {
                    out.add(RowFinding.error("MISSING_KEY", "record_key", "record_key is required"));
                }
                if (HistoricalRowSpec.parseDecimal(HistoricalRowSpec.field(row, "score_val")).isEmpty()) {
                    out.add(RowFinding.error("INVALID_DECIMAL", "score_val", "score_val must be numeric"));
                }
                return out;
            }
        };

        @Override
        public HistoricalDomain domain() {
            return HistoricalDomain.ATTENDANCE_DAILY;
        }

        @Override
        public HistoricalRowSpec rowSpec() {
            return spec;
        }

        @Override
        public LoadRowOutcome applyRow(
                Connection conn,
                long actorUserId,
                long batchId,
                StagedRowRecord row,
                AppliedKeyRecorder recorder) throws SQLException {
            String key = row.field("record_key").toLowerCase();
            String status = row.field("status_code");
            BigDecimal score = new BigDecimal(row.field("score_val"));

            if ("k-locked".equals(key)) {
                return LoadRowOutcome.SKIPPED;
            }

            try (PreparedStatement find = conn.prepareStatement(
                    "SELECT id, status_code, score_val FROM dbo.t301_stub_targets WHERE natural_key = ?")) {
                find.setString(1, key);
                try (ResultSet rs = find.executeQuery()) {
                    if (rs.next()) {
                        long id = rs.getLong("id");
                        String priorStatus = rs.getString("status_code");
                        BigDecimal priorScore = rs.getBigDecimal("score_val");
                        String snapshot = JSON.writeValueAsString(Map.of(
                                "status_code", priorStatus,
                                "score_val", priorScore.toPlainString()));
                        try (PreparedStatement upd = conn.prepareStatement(
                                "UPDATE dbo.t301_stub_targets SET status_code = ?, score_val = ? WHERE id = ?")) {
                            upd.setString(1, status);
                            upd.setBigDecimal(2, score);
                            upd.setLong(3, id);
                            upd.executeUpdate();
                        }
                        recorder.recordUpdate(row.id(), "dbo.t301_stub_targets", id, snapshot);
                        return LoadRowOutcome.UPDATED;
                    }
                }
            }

            long insertedId;
            try (PreparedStatement ins = conn.prepareStatement("""
                    SET NOCOUNT ON;
                    INSERT INTO dbo.t301_stub_targets (natural_key, status_code, score_val)
                    VALUES (?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ins.setString(1, key);
                ins.setString(2, status);
                ins.setBigDecimal(3, score);
                try (ResultSet rs = ins.executeQuery()) {
                    rs.next();
                    insertedId = rs.getLong(1);
                }
            }
            recorder.recordInsert(row.id(), "dbo.t301_stub_targets", insertedId);
            return LoadRowOutcome.INSERTED;
        }

        @Override
        public void rollbackAppliedKey(Connection conn, long actorUserId, AppliedKeyEntry key) throws SQLException {
            rollbackOrderSeen.add(key.appliedOrder());
            if (key.isInsert()) {
                try (PreparedStatement del = conn.prepareStatement(
                        "DELETE FROM dbo.t301_stub_targets WHERE id = ?")) {
                    del.setLong(1, key.targetRecordId());
                    del.executeUpdate();
                }
            } else if (key.isUpdate()) {
                JsonNode snap = JSON.readTree(key.priorSnapshotJson());
                try (PreparedStatement upd = conn.prepareStatement(
                        "UPDATE dbo.t301_stub_targets SET status_code = ?, score_val = ? WHERE id = ?")) {
                    upd.setString(1, snap.path("status_code").asText());
                    upd.setBigDecimal(2, new BigDecimal(snap.path("score_val").asText()));
                    upd.setLong(3, key.targetRecordId());
                    upd.executeUpdate();
                }
            }
        }
    }

    private static String targetStatus(String naturalKey) {
        return jdbc.sql("SELECT status_code FROM dbo.t301_stub_targets WHERE natural_key = ?")
                .param(naturalKey)
                .query(String.class)
                .single();
    }

    private static BigDecimal targetScore(String naturalKey) {
        return jdbc.sql("SELECT score_val FROM dbo.t301_stub_targets WHERE natural_key = ?")
                .param(naturalKey)
                .query(BigDecimal.class)
                .single();
    }

    private static int count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }

    private static int sqlErrorCode(Statement st, String sql) {
        try {
            st.execute(sql);
            return 0;
        } catch (SQLException e) {
            return e.getErrorCode();
        }
    }

    private static long userWithRole(String email, String displayName, String roleKey) {
        long uid = jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(email, displayName)
                .query(Long.class)
                .single();
        jdbc.sql("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, r.id, NULL, 1
                        FROM dbo.roles AS r
                        WHERE r.role_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                        """)
                .params(uid, roleKey)
                .update();
        return uid;
    }

    private static HikariDataSource pool(String db) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(SharedSqlServer.jdbcUrl(db));
        cfg.setUsername(SharedSqlServer.username());
        cfg.setPassword(SharedSqlServer.password());
        cfg.setMaximumPoolSize(6);
        return new HikariDataSource(cfg);
    }
}
