package org.hydrogen.domain.migration;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.migration.HistoricalDomainLoader.AppliedKeyRecorder;
import org.hydrogen.domain.migration.MigrationModels.AppliedKeyEntry;
import org.hydrogen.domain.migration.MigrationModels.CommitBatchResult;
import org.hydrogen.domain.migration.MigrationModels.CutoverBatchDetail;
import org.hydrogen.domain.migration.MigrationModels.CutoverBatchSummary;
import org.hydrogen.domain.migration.MigrationModels.LoadRowOutcome;
import org.hydrogen.domain.migration.MigrationModels.RollbackBatchResult;
import org.hydrogen.domain.migration.MigrationModels.StageBatchResult;
import org.hydrogen.domain.migration.MigrationModels.StagedRowRecord;
import org.hydrogen.domain.migration.MigrationModels.StagedRowView;
import org.hydrogen.migrate.historical.HistoricalCsvValidator;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.hydrogen.migrate.historical.HistoricalValidationReport;
import org.hydrogen.migrate.historical.HistoricalValidationReport.StagedParsedRow;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Orchestrator for multi-year historical SIS migration cutover ETLs ({@code V094}).
 *
 * <p>Enforces:
 * <ul>
 *   <li>Permission gate {@value MigrationModels#PERM_MIGRATION_CUTOVER} on every operation;</li>
 *   <li>SHA-256 idempotent staging detecting already-committed identical {@code (domain_kind, source_sha256)}
 *       uploads without creating duplicate batches;</li>
 *   <li>Dry-run CSV validation via pure-JVM {@link HistoricalCsvValidator} and persistence into
 *       {@code dbo.migration_cutover_batches} and {@code dbo.migration_staged_rows};</li>
 *   <li>Atomic, serialized commit via {@link AppLockService} ({@value #COMMIT_LOCK_KEY}) inside
 *       {@link ActorContextConnection}, dispatching each row to its registered {@link HistoricalDomainLoader}
 *       and recording every inserted/updated primary key in strict {@code applied_order} into
 *       {@code dbo.migration_batch_applied_keys};</li>
 *   <li>Deterministic reverse-order rollback replaying {@link HistoricalDomainLoader#rollbackAppliedKey}
 *       for every applied key from highest {@code applied_order} down to {@code 1}.</li>
 * </ul>
 */
public class MigrationStagingService {

    /** Exclusive SQL Server application lock key serializing cutover commits and rollbacks. */
    public static final String COMMIT_LOCK_KEY = "migration:cutover:commit";

    private static final int LOCK_TIMEOUT_SECONDS = 30;
    private static final int STAGED_ROW_INSERT_CHUNK = 500;
    private static final int DEFAULT_BATCH_LIST_LIMIT = 100;
    private static final int DEFAULT_DETAIL_ROW_LIMIT = 500;

    private static final DateTimeFormatter BATCH_CODE_TIME =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss", Locale.ROOT).withZone(ZoneOffset.UTC);

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonMapper PRETTY_JSON = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();
    private static final TypeReference<Map<String, String>> MAP_STRING_STRING = new TypeReference<>() {};

    private final Map<HistoricalDomain, HistoricalDomainLoader> loaders;
    private final HistoricalCsvValidator validator;
    private final AppLockService locks;
    private final Clock clock;

    public MigrationStagingService(Collection<? extends HistoricalDomainLoader> loaders) {
        this(loaders, new AppLockService(), Clock.systemUTC());
    }

    public MigrationStagingService(
            Collection<? extends HistoricalDomainLoader> loaders,
            AppLockService locks,
            Clock clock) {
        this.locks = Objects.requireNonNull(locks, "locks");
        this.clock = Objects.requireNonNull(clock, "clock");
        Map<HistoricalDomain, HistoricalDomainLoader> map = new EnumMap<>(HistoricalDomain.class);
        List<org.hydrogen.migrate.historical.HistoricalRowSpec> specs = new ArrayList<>();
        if (loaders != null) {
            for (HistoricalDomainLoader loader : loaders) {
                Objects.requireNonNull(loader, "loader");
                HistoricalDomain domain = Objects.requireNonNull(loader.domain(), "loader.domain()");
                if (map.putIfAbsent(domain, loader) != null) {
                    throw new IllegalArgumentException(
                            "Duplicate HistoricalDomainLoader registered for domain " + domain.code());
                }
                specs.add(Objects.requireNonNull(loader.rowSpec(), "loader.rowSpec()"));
            }
        }
        this.loaders = Map.copyOf(map);
        this.validator = new HistoricalCsvValidator(specs);
    }

    /** Domains currently wired with a registered {@link HistoricalDomainLoader}. */
    public Set<HistoricalDomain> supportedDomains() {
        return loaders.keySet();
    }

    /** Returns the registered loader for {@code domain}, if present. */
    public Optional<HistoricalDomainLoader> loaderFor(HistoricalDomain domain) {
        Objects.requireNonNull(domain, "domain");
        return Optional.ofNullable(loaders.get(domain));
    }

    // ---- Authorization ---------------------------------------------------------------------------------

    /** Returns true if {@code actorUserId} holds active {@value MigrationModels#PERM_MIGRATION_CUTOVER}. */
    public boolean hasMigrationCutoverAccess(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                             AND u.status COLLATE DATABASE_DEFAULT = N'active' COLLATE DATABASE_DEFAULT
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                        """)
                .params(actorUserId, MigrationModels.PERM_MIGRATION_CUTOVER)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private void requireAccess(DataSource ds, long actorUserId) {
        if (!hasMigrationCutoverAccess(ds, actorUserId)) {
            throw new SecurityException(
                    "Not authorized for historical migration cutover (requires "
                            + MigrationModels.PERM_MIGRATION_CUTOVER + ").");
        }
    }

    // ---- 1. Dry-Run Validation & SHA-256 Idempotent Staging --------------------------------------------

    /**
     * Validates a historical CSV export with pure-JVM {@link HistoricalCsvValidator} and stages the batch
     * and parsed rows into {@code dbo.migration_cutover_batches} and {@code dbo.migration_staged_rows}.
     *
     * <p><b>SHA-256 Idempotency:</b> If an identical {@code sourceSha256} for the same {@code domain} is
     * already in {@code committed} status, returns that committed batch with
     * {@code duplicateCommittedBatch = true} without creating a duplicate staging batch.
     */
    public StageBatchResult stageBatch(
            DataSource ds,
            long actorUserId,
            HistoricalDomain domain,
            String sourceFileName,
            byte[] csvBytes) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(domain, "domain");
        Objects.requireNonNull(csvBytes, "csvBytes");
        requireAccess(ds, actorUserId);

        HistoricalDomainLoader loader = requireLoader(domain);
        String cleanFileName = sanitizeFileName(sourceFileName);
        HistoricalValidationReport report = validator.validate(loader.rowSpec(), cleanFileName, csvBytes);

        // SHA-256 idempotency check against already-committed batches for this domain.
        Optional<CutoverBatchSummary> alreadyCommitted = findCommittedBatchBySha(
                ds, domain, report.sourceSha256());
        if (alreadyCommitted.isPresent()) {
            CutoverBatchSummary existing = alreadyCommitted.get();
            return new StageBatchResult(existing, report, true, existing.id());
        }

        String batchCode = generateBatchCode(domain, report.sourceSha256());
        String initialStatus = (report.isReady() && report.totalRows() > 0)
                ? MigrationModels.STATUS_VALIDATED
                : MigrationModels.STATUS_STAGED;
        String summaryJson = report.toSummaryJson();

        CutoverBatchSummary created = runAuditedTransaction(ds, actorUserId, conn -> {
            long batchId = insertReturningId(conn, """
                    SET NOCOUNT ON;
                    INSERT INTO dbo.migration_cutover_batches (
                        batch_code, domain_kind, source_file_name,
                        source_sha256, canonical_digest_sha256, status,
                        total_rows, valid_rows, warning_rows, error_rows,
                        applied_inserts, applied_updates, applied_skips,
                        summary_json, created_by_user_id
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, 0, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """, ps -> {
                ps.setString(1, batchCode);
                ps.setString(2, domain.code());
                ps.setString(3, cleanFileName);
                ps.setString(4, report.sourceSha256());
                ps.setString(5, report.canonicalDigestSha256());
                ps.setString(6, initialStatus);
                ps.setInt(7, report.totalRows());
                ps.setInt(8, report.validRows());
                ps.setInt(9, report.warningRows());
                ps.setInt(10, report.errorRows());
                ps.setString(11, summaryJson);
                ps.setLong(12, actorUserId);
            });

            if (!report.rows().isEmpty()) {
                insertStagedRows(conn, batchId, report.rows());
            }

            return loadBatchOrThrow(conn, batchId);
        });

        return new StageBatchResult(created, report, false, null);
    }

    // ---- 2. Atomic, Serialized Commit Under AppLockService ---------------------------------------------

    /**
     * Atomically commits a validated cutover batch under {@link AppLockService} ({@value #COMMIT_LOCK_KEY})
     * inside {@link ActorContextConnection}, recording every insert/update into
     * {@code dbo.migration_batch_applied_keys} in strict {@code applied_order}.
     *
     * <p>Idempotent: calling {@code commitBatch} on an already-{@code committed} batch returns
     * {@code alreadyCommitted = true} without re-running the loader.
     */
    public CommitBatchResult commitBatch(DataSource ds, long actorUserId, long batchId) {
        Objects.requireNonNull(ds, "ds");
        requireAccess(ds, actorUserId);

        return locks.withTransactionLock(ds, COMMIT_LOCK_KEY, LOCK_TIMEOUT_SECONDS, jdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    CutoverBatchSummary batch = loadBatchOrThrow(conn, batchId);

                    if (batch.isCommitted()) {
                        int existingKeys = countAppliedKeys(conn, batchId);
                        return new CommitBatchResult(
                                batch,
                                true,
                                batch.appliedInserts(),
                                batch.appliedUpdates(),
                                batch.appliedSkips(),
                                existingKeys);
                    }

                    if (!MigrationModels.STATUS_VALIDATED.equals(batch.status())) {
                        throw new IllegalStateException(
                                "Batch " + batch.batchCode() + " cannot be committed from status '"
                                        + batch.status() + "' (must be 'validated' with zero errors).");
                    }
                    if (batch.errorRows() > 0 || batch.totalRows() <= 0) {
                        throw new IllegalStateException(
                                "Batch " + batch.batchCode() + " cannot be committed with "
                                        + batch.errorRows() + " error rows and " + batch.totalRows() + " total rows.");
                    }

                    Optional<Long> otherCommittedId = findOtherCommittedBatchId(
                            conn, batch.domain(), batch.sourceSha256(), batchId);
                    if (otherCommittedId.isPresent()) {
                        throw new IllegalStateException(
                                "An identical source file for domain " + batch.domain().code()
                                        + " is already committed in batch " + otherCommittedId.get() + ".");
                    }

                    HistoricalDomainLoader loader = requireLoader(batch.domain());
                    List<StagedRowRecord> pendingRows = loadPendingCommitRows(conn, batchId);

                    record TargetRef(String table, long recordId) {}
                    Map<Long, TargetRef> lastTargetByStagedRow = new HashMap<>();
                    int[] nextOrder = {nextAppliedOrder(conn, batchId)};
                    int[] keysRecorded = {0};

                    AppliedKeyRecorder recorder = (stagedRowId, targetTable, targetRecordId, operation, priorSnapshotJson) -> {
                        String cleanTable = requireNonBlank(targetTable, "targetTable");
                        String cleanOp = normalizeOperation(operation);
                        int order = nextOrder[0]++;
                        insertAppliedKey(conn, batchId, stagedRowId, cleanTable, targetRecordId, cleanOp, priorSnapshotJson, order);
                        keysRecorded[0]++;
                        if (stagedRowId != null) {
                            lastTargetByStagedRow.put(stagedRowId, new TargetRef(cleanTable, targetRecordId));
                        }
                    };

                    loader.beforeBatchCommit(conn, actorUserId, batchId, recorder);

                    int inserts = 0;
                    int updates = 0;
                    int skips = 0;

                    try (PreparedStatement updateRowPs = conn.prepareStatement("""
                            UPDATE dbo.migration_staged_rows
                            SET action_taken = ?,
                                target_table = ?,
                                target_record_id = ?
                            WHERE id = ? AND batch_id = ?
                            """)) {
                        for (StagedRowRecord row : pendingRows) {
                            LoadRowOutcome outcome = Objects.requireNonNull(
                                    loader.applyRow(conn, actorUserId, batchId, row, recorder),
                                    "loader.applyRow outcome");
                            switch (outcome) {
                                case INSERTED -> inserts++;
                                case UPDATED -> updates++;
                                case SKIPPED -> skips++;
                            }
                            TargetRef ref = lastTargetByStagedRow.get(row.id());
                            updateRowPs.setString(1, outcome.actionTaken());
                            if (ref != null) {
                                updateRowPs.setString(2, ref.table());
                                updateRowPs.setLong(3, ref.recordId());
                            } else {
                                updateRowPs.setNull(2, Types.NVARCHAR);
                                updateRowPs.setNull(3, Types.BIGINT);
                            }
                            updateRowPs.setLong(4, row.id());
                            updateRowPs.setLong(5, batchId);
                            updateRowPs.executeUpdate();
                        }
                    }

                    loader.afterBatchCommit(conn, actorUserId, batchId, recorder);

                    try (PreparedStatement updateBatchPs = conn.prepareStatement("""
                            UPDATE dbo.migration_cutover_batches
                            SET status = N'committed',
                                applied_inserts = ?,
                                applied_updates = ?,
                                applied_skips = ?,
                                committed_by_user_id = ?,
                                committed_at = SYSUTCDATETIME(),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        updateBatchPs.setInt(1, inserts);
                        updateBatchPs.setInt(2, updates);
                        updateBatchPs.setInt(3, skips);
                        updateBatchPs.setLong(4, actorUserId);
                        updateBatchPs.setLong(5, batchId);
                        updateBatchPs.executeUpdate();
                    }

                    CutoverBatchSummary committed = loadBatchOrThrow(conn, batchId);
                    return new CommitBatchResult(committed, false, inserts, updates, skips, keysRecorded[0]);
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to commit migration batch " + batchId, e);
            }
        });
    }

    // ---- 3. Deterministic Reverse-Order Rollback Under AppLockService ----------------------------------

    /**
     * Deterministically rolls back a committed batch under {@link AppLockService} ({@value #COMMIT_LOCK_KEY})
     * inside {@link ActorContextConnection}, invoking {@link HistoricalDomainLoader#rollbackAppliedKey} in
     * strictly descending {@code applied_order}.
     *
     * <p>Idempotent: calling {@code rollbackBatch} on an already-{@code rolled_back} batch returns
     * {@code alreadyRolledBack = true} with {@code keysReversed = 0}.
     */
    public RollbackBatchResult rollbackBatch(DataSource ds, long actorUserId, long batchId) {
        Objects.requireNonNull(ds, "ds");
        requireAccess(ds, actorUserId);

        return locks.withTransactionLock(ds, COMMIT_LOCK_KEY, LOCK_TIMEOUT_SECONDS, jdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    CutoverBatchSummary batch = loadBatchOrThrow(conn, batchId);

                    if (batch.isRolledBack()) {
                        return new RollbackBatchResult(batch, true, 0);
                    }
                    if (!batch.isCommitted()) {
                        throw new IllegalStateException(
                                "Batch " + batch.batchCode() + " cannot be rolled back from status '"
                                        + batch.status() + "' (only 'committed' batches can be rolled back).");
                    }

                    HistoricalDomainLoader loader = requireLoader(batch.domain());
                    List<AppliedKeyEntry> appliedDesc = loadAppliedKeys(conn, batchId, true);

                    int reversed = 0;
                    for (AppliedKeyEntry entry : appliedDesc) {
                        loader.rollbackAppliedKey(conn, actorUserId, entry);
                        reversed++;
                    }

                    try (PreparedStatement updateRowsPs = conn.prepareStatement("""
                            UPDATE dbo.migration_staged_rows
                            SET action_taken = N'rolled_back'
                            WHERE batch_id = ?
                              AND action_taken COLLATE DATABASE_DEFAULT IN (N'inserted', N'updated')
                            """)) {
                        updateRowsPs.setLong(1, batchId);
                        updateRowsPs.executeUpdate();
                    }

                    try (PreparedStatement updateBatchPs = conn.prepareStatement("""
                            UPDATE dbo.migration_cutover_batches
                            SET status = N'rolled_back',
                                rolled_back_by_user_id = ?,
                                rolled_back_at = SYSUTCDATETIME(),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        updateBatchPs.setLong(1, actorUserId);
                        updateBatchPs.setLong(2, batchId);
                        updateBatchPs.executeUpdate();
                    }

                    CutoverBatchSummary rolledBack = loadBatchOrThrow(conn, batchId);
                    return new RollbackBatchResult(rolledBack, false, reversed);
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to roll back migration batch " + batchId, e);
            }
        });
    }

    // ---- 4. Read, Detail & PII-Free Reconciliation Export ----------------------------------------------

    /** Lists recent cutover batches across all domains, newest first. */
    public List<CutoverBatchSummary> listBatches(DataSource ds, long actorUserId) {
        return listBatches(ds, actorUserId, null);
    }

    /** Lists recent cutover batches, optionally filtered to one {@link HistoricalDomain}. */
    public List<CutoverBatchSummary> listBatches(DataSource ds, long actorUserId, HistoricalDomain domainFilter) {
        Objects.requireNonNull(ds, "ds");
        requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);
        if (domainFilter == null) {
            return db.sql("""
                            SELECT TOP (?)
                                   id, batch_code, domain_kind, source_file_name,
                                   source_sha256, canonical_digest_sha256, status,
                                   total_rows, valid_rows, warning_rows, error_rows,
                                   applied_inserts, applied_updates, applied_skips,
                                   summary_json, created_by_user_id, created_at,
                                   committed_by_user_id, committed_at,
                                   rolled_back_by_user_id, rolled_back_at, updated_at
                            FROM dbo.migration_cutover_batches
                            ORDER BY created_at DESC, id DESC
                            """)
                    .param(DEFAULT_BATCH_LIST_LIMIT)
                    .query((rs, n) -> mapBatch(rs))
                    .list();
        }
        return db.sql("""
                        SELECT TOP (?)
                               id, batch_code, domain_kind, source_file_name,
                               source_sha256, canonical_digest_sha256, status,
                               total_rows, valid_rows, warning_rows, error_rows,
                               applied_inserts, applied_updates, applied_skips,
                               summary_json, created_by_user_id, created_at,
                               committed_by_user_id, committed_at,
                               rolled_back_by_user_id, rolled_back_at, updated_at
                        FROM dbo.migration_cutover_batches
                        WHERE domain_kind COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                        ORDER BY created_at DESC, id DESC
                        """)
                .params(DEFAULT_BATCH_LIST_LIMIT, domainFilter.code())
                .query((rs, n) -> mapBatch(rs))
                .list();
    }

    /** Loads batch header, staged rows (up to 500), and applied rollback ledger keys. */
    public CutoverBatchDetail getBatchDetail(DataSource ds, long actorUserId, long batchId) {
        return getBatchDetail(ds, actorUserId, batchId, DEFAULT_DETAIL_ROW_LIMIT);
    }

    /** Loads batch header, staged rows up to {@code rowLimit}, and applied rollback ledger keys. */
    public CutoverBatchDetail getBatchDetail(DataSource ds, long actorUserId, long batchId, int rowLimit) {
        Objects.requireNonNull(ds, "ds");
        requireAccess(ds, actorUserId);
        int effectiveLimit = Math.max(1, Math.min(rowLimit, 5_000));
        JdbcClient db = JdbcClient.create(ds);

        CutoverBatchSummary batch = db.sql("""
                        SELECT id, batch_code, domain_kind, source_file_name,
                               source_sha256, canonical_digest_sha256, status,
                               total_rows, valid_rows, warning_rows, error_rows,
                               applied_inserts, applied_updates, applied_skips,
                               summary_json, created_by_user_id, created_at,
                               committed_by_user_id, committed_at,
                               rolled_back_by_user_id, rolled_back_at, updated_at
                        FROM dbo.migration_cutover_batches
                        WHERE id = ?
                        """)
                .param(batchId)
                .query((rs, n) -> mapBatch(rs))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Migration batch not found: " + batchId));

        Integer totalStaged = db.sql("SELECT COUNT(*) FROM dbo.migration_staged_rows WHERE batch_id = ?")
                .param(batchId)
                .query(Integer.class)
                .single();

        List<StagedRowView> rows = db.sql("""
                        SELECT TOP (?)
                               id, batch_id, source_line, natural_key_hash, student_sis_id,
                               payload_json, validation_status, finding_code, finding_message,
                               target_table, target_record_id, action_taken, created_at
                        FROM dbo.migration_staged_rows
                        WHERE batch_id = ?
                        ORDER BY source_line ASC, id ASC
                        """)
                .params(effectiveLimit, batchId)
                .query((rs, n) -> new StagedRowView(
                        rs.getLong("id"),
                        rs.getLong("batch_id"),
                        rs.getInt("source_line"),
                        trimFixedChar(rs.getString("natural_key_hash")),
                        rs.getString("student_sis_id"),
                        rs.getString("payload_json"),
                        rs.getString("validation_status"),
                        rs.getString("finding_code"),
                        rs.getString("finding_message"),
                        rs.getString("target_table"),
                        nullableLong(rs, "target_record_id"),
                        rs.getString("action_taken"),
                        readInstant(rs.getObject("created_at", LocalDateTime.class))))
                .list();

        List<AppliedKeyEntry> appliedKeys = db.sql("""
                        SELECT id, batch_id, staged_row_id, target_table, target_record_id,
                               operation, prior_snapshot_json, applied_order, created_at
                        FROM dbo.migration_batch_applied_keys
                        WHERE batch_id = ?
                        ORDER BY applied_order ASC, id ASC
                        """)
                .param(batchId)
                .query((rs, n) -> mapAppliedKey(rs))
                .list();

        return new CutoverBatchDetail(batch, rows, appliedKeys, totalStaged == null ? 0 : totalStaged);
    }

    /**
     * Produces a deterministic, PII-free JSON reconciliation report for sign-off and audit tickets.
     */
    public String exportReconciliationJson(DataSource ds, long actorUserId, long batchId) {
        Objects.requireNonNull(ds, "ds");
        requireAccess(ds, actorUserId);

        JdbcClient db = JdbcClient.create(ds);
        CutoverBatchSummary batch = db.sql("""
                        SELECT id, batch_code, domain_kind, source_file_name,
                               source_sha256, canonical_digest_sha256, status,
                               total_rows, valid_rows, warning_rows, error_rows,
                               applied_inserts, applied_updates, applied_skips,
                               summary_json, created_by_user_id, created_at,
                               committed_by_user_id, committed_at,
                               rolled_back_by_user_id, rolled_back_at, updated_at
                        FROM dbo.migration_cutover_batches
                        WHERE id = ?
                        """)
                .param(batchId)
                .query((rs, n) -> mapBatch(rs))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Migration batch not found: " + batchId));

        record TableOpCount(String targetTable, String operation, int count) {}
        List<TableOpCount> appliedByTable = db.sql("""
                        SELECT target_table, operation, COUNT(*) AS cnt
                        FROM dbo.migration_batch_applied_keys
                        WHERE batch_id = ?
                        GROUP BY target_table, operation
                        ORDER BY target_table ASC, operation ASC
                        """)
                .param(batchId)
                .query((rs, n) -> new TableOpCount(
                        rs.getString("target_table"),
                        rs.getString("operation"),
                        rs.getInt("cnt")))
                .list();

        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("schemaVersion", "hydrogen-historical-reconciliation/1");
        doc.put("batchId", batch.id());
        doc.put("batchCode", batch.batchCode());
        doc.put("domain", batch.domain().code());
        doc.put("displayName", batch.domain().displayName());
        doc.put("sourceFileName", batch.sourceFileName());
        doc.put("sourceSha256", batch.sourceSha256());
        doc.put("canonicalDigestSha256", batch.canonicalDigestSha256());
        doc.put("status", batch.status());

        Map<String, Integer> rowCounts = new LinkedHashMap<>();
        rowCounts.put("total", batch.totalRows());
        rowCounts.put("valid", batch.validRows());
        rowCounts.put("warning", batch.warningRows());
        rowCounts.put("error", batch.errorRows());
        doc.put("rowCounts", rowCounts);

        Map<String, Integer> appliedCounts = new LinkedHashMap<>();
        appliedCounts.put("inserts", batch.appliedInserts());
        appliedCounts.put("updates", batch.appliedUpdates());
        appliedCounts.put("skips", batch.appliedSkips());
        doc.put("appliedCounts", appliedCounts);

        List<Map<String, Object>> tableBreakdown = new ArrayList<>();
        for (TableOpCount row : appliedByTable) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("targetTable", row.targetTable());
            entry.put("operation", row.operation());
            entry.put("count", row.count());
            tableBreakdown.add(entry);
        }
        doc.put("appliedKeysByTable", tableBreakdown);

        doc.put("createdByUserId", batch.createdByUserId());
        doc.put("createdAt", batch.createdAt() == null ? null : batch.createdAt().toString());
        doc.put("committedByUserId", batch.committedByUserId());
        doc.put("committedAt", batch.committedAt() == null ? null : batch.committedAt().toString());
        doc.put("rolledBackByUserId", batch.rolledBackByUserId());
        doc.put("rolledBackAt", batch.rolledBackAt() == null ? null : batch.rolledBackAt().toString());

        JsonNode summaryNode = JSON.readTree(batch.summaryJson());
        doc.put("validationSummary", summaryNode);

        return PRETTY_JSON.writeValueAsString(doc);
    }

    // ---- Internal JDBC Helpers -------------------------------------------------------------------------

    @FunctionalInterface
    private interface SqlBinder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    @FunctionalInterface
    private interface ConnectionFunction<T> {
        T apply(Connection conn) throws SQLException;
    }

    private <T> T runAuditedTransaction(DataSource ds, long actorUserId, ConnectionFunction<T> work) {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, work::apply);
            } catch (SQLException e) {
                throw new IllegalStateException("Database error during historical migration transaction", e);
            }
        });
    }

    private HistoricalDomainLoader requireLoader(HistoricalDomain domain) {
        HistoricalDomainLoader loader = loaders.get(domain);
        if (loader == null) {
            throw new IllegalArgumentException(
                    "No HistoricalDomainLoader registered for domain " + domain.code());
        }
        return loader;
    }

    private Optional<CutoverBatchSummary> findCommittedBatchBySha(
            DataSource ds,
            HistoricalDomain domain,
            String sourceSha256) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (1)
                               id, batch_code, domain_kind, source_file_name,
                               source_sha256, canonical_digest_sha256, status,
                               total_rows, valid_rows, warning_rows, error_rows,
                               applied_inserts, applied_updates, applied_skips,
                               summary_json, created_by_user_id, created_at,
                               committed_by_user_id, committed_at,
                               rolled_back_by_user_id, rolled_back_at, updated_at
                        FROM dbo.migration_cutover_batches
                        WHERE domain_kind COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                          AND source_sha256 COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                          AND status COLLATE DATABASE_DEFAULT = N'committed' COLLATE DATABASE_DEFAULT
                        ORDER BY committed_at DESC, id DESC
                        """)
                .params(domain.code(), sourceSha256)
                .query((rs, n) -> mapBatch(rs))
                .optional();
    }

    private static Optional<Long> findOtherCommittedBatchId(
            Connection conn,
            HistoricalDomain domain,
            String sourceSha256,
            long currentBatchId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.migration_cutover_batches
                WHERE domain_kind COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND source_sha256 COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND status COLLATE DATABASE_DEFAULT = N'committed' COLLATE DATABASE_DEFAULT
                  AND id <> ?
                """)) {
            ps.setString(1, domain.code());
            ps.setString(2, sourceSha256);
            ps.setLong(3, currentBatchId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getLong(1)) : Optional.empty();
            }
        }
    }

    private static void insertStagedRows(Connection conn, long batchId, List<StagedParsedRow> rows)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.migration_staged_rows (
                    batch_id, source_line, natural_key_hash, student_sis_id,
                    payload_json, validation_status, finding_code, finding_message, action_taken
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'pending')
                """)) {
            int buffered = 0;
            for (StagedParsedRow row : rows) {
                ps.setLong(1, batchId);
                ps.setInt(2, row.sourceLine());
                ps.setString(3, row.naturalKeyHash());
                if (row.studentSisId() != null) {
                    ps.setString(4, row.studentSisId());
                } else {
                    ps.setNull(4, Types.NVARCHAR);
                }
                ps.setString(5, row.payloadJson());
                ps.setString(6, row.validationStatus().dbValue());
                if (row.findingCode() != null) {
                    ps.setString(7, row.findingCode());
                } else {
                    ps.setNull(7, Types.NVARCHAR);
                }
                if (row.findingMessage() != null) {
                    ps.setString(8, row.findingMessage());
                } else {
                    ps.setNull(8, Types.NVARCHAR);
                }
                ps.addBatch();
                if (++buffered >= STAGED_ROW_INSERT_CHUNK) {
                    ps.executeBatch();
                    buffered = 0;
                }
            }
            if (buffered > 0) {
                ps.executeBatch();
            }
        }
    }

    private static void insertAppliedKey(
            Connection conn,
            long batchId,
            Long stagedRowId,
            String targetTable,
            long targetRecordId,
            String operation,
            String priorSnapshotJson,
            int appliedOrder) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.migration_batch_applied_keys (
                    batch_id, staged_row_id, target_table, target_record_id,
                    operation, prior_snapshot_json, applied_order
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, batchId);
            if (stagedRowId != null) {
                ps.setLong(2, stagedRowId);
            } else {
                ps.setNull(2, Types.BIGINT);
            }
            ps.setString(3, targetTable);
            ps.setLong(4, targetRecordId);
            ps.setString(5, operation);
            if (priorSnapshotJson != null) {
                ps.setString(6, priorSnapshotJson);
            } else {
                ps.setNull(6, Types.NVARCHAR);
            }
            ps.setInt(7, appliedOrder);
            ps.executeUpdate();
        }
    }

    private static List<StagedRowRecord> loadPendingCommitRows(Connection conn, long batchId) throws SQLException {
        List<StagedRowRecord> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, batch_id, source_line, natural_key_hash, student_sis_id, payload_json, validation_status
                FROM dbo.migration_staged_rows
                WHERE batch_id = ?
                  AND validation_status COLLATE DATABASE_DEFAULT IN (N'valid', N'warning')
                  AND action_taken COLLATE DATABASE_DEFAULT = N'pending' COLLATE DATABASE_DEFAULT
                ORDER BY source_line ASC, id ASC
                """)) {
            ps.setLong(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String payloadJson = rs.getString("payload_json");
                    Map<String, String> payload = JSON.readValue(payloadJson, MAP_STRING_STRING);
                    out.add(new StagedRowRecord(
                            rs.getLong("id"),
                            rs.getLong("batch_id"),
                            rs.getInt("source_line"),
                            trimFixedChar(rs.getString("natural_key_hash")),
                            rs.getString("student_sis_id"),
                            payload,
                            payloadJson,
                            rs.getString("validation_status")));
                }
            }
        }
        return out;
    }

    private static List<AppliedKeyEntry> loadAppliedKeys(Connection conn, long batchId, boolean descending)
            throws SQLException {
        String orderClause = descending
                ? "ORDER BY applied_order DESC, id DESC"
                : "ORDER BY applied_order ASC, id ASC";
        List<AppliedKeyEntry> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, batch_id, staged_row_id, target_table, target_record_id,
                       operation, prior_snapshot_json, applied_order, created_at
                FROM dbo.migration_batch_applied_keys
                WHERE batch_id = ?
                """ + " " + orderClause)) {
            ps.setLong(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapAppliedKey(rs));
                }
            }
        }
        return out;
    }

    private static int nextAppliedOrder(Connection conn, long batchId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(MAX(applied_order), 0) + 1 FROM dbo.migration_batch_applied_keys WHERE batch_id = ?")) {
            ps.setLong(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 1;
            }
        }
    }

    private static int countAppliedKeys(Connection conn, long batchId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM dbo.migration_batch_applied_keys WHERE batch_id = ?")) {
            ps.setLong(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static CutoverBatchSummary loadBatchOrThrow(Connection conn, long batchId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, batch_code, domain_kind, source_file_name,
                       source_sha256, canonical_digest_sha256, status,
                       total_rows, valid_rows, warning_rows, error_rows,
                       applied_inserts, applied_updates, applied_skips,
                       summary_json, created_by_user_id, created_at,
                       committed_by_user_id, committed_at,
                       rolled_back_by_user_id, rolled_back_at, updated_at
                FROM dbo.migration_cutover_batches
                WHERE id = ?
                """)) {
            ps.setLong(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Migration batch not found: " + batchId);
                }
                return mapBatch(rs);
            }
        }
    }

    private static long insertReturningId(Connection conn, String sql, SqlBinder binder) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            binder.bind(ps);
            boolean hasResult = ps.execute();
            while (!hasResult && ps.getUpdateCount() != -1) {
                hasResult = ps.getMoreResults();
            }
            if (!hasResult) {
                throw new SQLException("Expected generated SCOPE_IDENTITY() result set");
            }
            try (ResultSet rs = ps.getResultSet()) {
                if (!rs.next()) {
                    throw new SQLException("Empty generated SCOPE_IDENTITY() result set");
                }
                return rs.getLong(1);
            }
        }
    }

    private static CutoverBatchSummary mapBatch(ResultSet rs) throws SQLException {
        return new CutoverBatchSummary(
                rs.getLong("id"),
                rs.getString("batch_code"),
                HistoricalDomain.fromCode(rs.getString("domain_kind")),
                rs.getString("source_file_name"),
                trimFixedChar(rs.getString("source_sha256")),
                trimFixedChar(rs.getString("canonical_digest_sha256")),
                rs.getString("status"),
                rs.getInt("total_rows"),
                rs.getInt("valid_rows"),
                rs.getInt("warning_rows"),
                rs.getInt("error_rows"),
                rs.getInt("applied_inserts"),
                rs.getInt("applied_updates"),
                rs.getInt("applied_skips"),
                rs.getString("summary_json"),
                nullableLong(rs, "created_by_user_id"),
                readInstant(rs.getObject("created_at", LocalDateTime.class)),
                nullableLong(rs, "committed_by_user_id"),
                readInstant(rs.getObject("committed_at", LocalDateTime.class)),
                nullableLong(rs, "rolled_back_by_user_id"),
                readInstant(rs.getObject("rolled_back_at", LocalDateTime.class)),
                readInstant(rs.getObject("updated_at", LocalDateTime.class)));
    }

    private static AppliedKeyEntry mapAppliedKey(ResultSet rs) throws SQLException {
        return new AppliedKeyEntry(
                rs.getLong("id"),
                rs.getLong("batch_id"),
                nullableLong(rs, "staged_row_id"),
                rs.getString("target_table"),
                rs.getLong("target_record_id"),
                rs.getString("operation"),
                rs.getString("prior_snapshot_json"),
                rs.getInt("applied_order"),
                readInstant(rs.getObject("created_at", LocalDateTime.class)));
    }

    private String generateBatchCode(HistoricalDomain domain, String sourceSha256) {
        String ts = BATCH_CODE_TIME.format(clock.instant());
        String shaPrefix = sourceSha256.substring(0, 8);
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String raw = domain.code() + "-" + ts + "-" + shaPrefix + "-" + suffix;
        return raw.length() <= 80 ? raw : raw.substring(0, 80);
    }

    private static String sanitizeFileName(String sourceFileName) {
        if (sourceFileName == null || sourceFileName.isBlank()) {
            return "upload.csv";
        }
        String s = sourceFileName.strip().replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        if (s.isBlank()) {
            return "upload.csv";
        }
        return s.length() <= 255 ? s : s.substring(0, 255);
    }

    private static String normalizeOperation(String operation) {
        if (operation == null) {
            throw new IllegalArgumentException("operation must not be null");
        }
        String upper = operation.strip().toUpperCase(Locale.ROOT);
        if (!MigrationModels.OP_INSERT.equals(upper) && !MigrationModels.OP_UPDATE.equals(upper)) {
            throw new IllegalArgumentException("Unsupported applied-key operation: " + operation);
        }
        return upper;
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value.strip();
    }

    private static String trimFixedChar(String value) {
        return value == null ? null : value.trim();
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static Instant readInstant(LocalDateTime ldt) {
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }
}
