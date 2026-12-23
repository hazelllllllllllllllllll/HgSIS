package org.hydrogen.domain.migration;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.hydrogen.migrate.historical.HistoricalValidationReport;

/**
 * Immutable domain models, status constants, and outcomes for the {@code V094} Historical Migration ETL
 * staging, commit, reconciliation, and rollback engine.
 */
public final class MigrationModels {

    /** Permission required for all historical migration cutover staging, commit, and rollback operations. */
    public static final String PERM_MIGRATION_CUTOVER = "district.migration_cutover_manage";

    // Batch lifecycle statuses (dbo.migration_cutover_batches.status)
    public static final String STATUS_STAGED = "staged";
    public static final String STATUS_VALIDATED = "validated";
    public static final String STATUS_COMMITTED = "committed";
    public static final String STATUS_ROLLED_BACK = "rolled_back";
    public static final String STATUS_FAILED = "failed";

    // Row validation statuses (dbo.migration_staged_rows.validation_status)
    public static final String VALIDATION_VALID = "valid";
    public static final String VALIDATION_WARNING = "warning";
    public static final String VALIDATION_ERROR = "error";

    // Row action outcomes (dbo.migration_staged_rows.action_taken)
    public static final String ACTION_PENDING = "pending";
    public static final String ACTION_INSERTED = "inserted";
    public static final String ACTION_UPDATED = "updated";
    public static final String ACTION_SKIPPED = "skipped";
    public static final String ACTION_ROLLED_BACK = "rolled_back";

    // Applied-key operations (dbo.migration_batch_applied_keys.operation)
    public static final String OP_INSERT = "INSERT";
    public static final String OP_UPDATE = "UPDATE";

    private MigrationModels() {}

    /** Outcome returned by {@link HistoricalDomainLoader#applyRow} for one staged row. */
    public enum LoadRowOutcome {
        INSERTED(ACTION_INSERTED),
        UPDATED(ACTION_UPDATED),
        SKIPPED(ACTION_SKIPPED);

        private final String actionTaken;

        LoadRowOutcome(String actionTaken) {
            this.actionTaken = actionTaken;
        }

        /** Value written into {@code dbo.migration_staged_rows.action_taken}. */
        public String actionTaken() {
            return actionTaken;
        }
    }

    /** Header summary of one row in {@code dbo.migration_cutover_batches}. */
    public record CutoverBatchSummary(
            long id,
            String batchCode,
            HistoricalDomain domain,
            String sourceFileName,
            String sourceSha256,
            String canonicalDigestSha256,
            String status,
            int totalRows,
            int validRows,
            int warningRows,
            int errorRows,
            int appliedInserts,
            int appliedUpdates,
            int appliedSkips,
            String summaryJson,
            Long createdByUserId,
            Instant createdAt,
            Long committedByUserId,
            Instant committedAt,
            Long rolledBackByUserId,
            Instant rolledBackAt,
            Instant updatedAt) {

        public boolean isCommitted() {
            return STATUS_COMMITTED.equals(status);
        }

        public boolean isRolledBack() {
            return STATUS_ROLLED_BACK.equals(status);
        }

        public boolean canCommit() {
            return STATUS_VALIDATED.equals(status) && errorRows == 0 && totalRows > 0;
        }

        public boolean canRollback() {
            return STATUS_COMMITTED.equals(status);
        }
    }

    /** View of one persisted row in {@code dbo.migration_staged_rows}. */
    public record StagedRowView(
            long id,
            long batchId,
            int sourceLine,
            String naturalKeyHash,
            String studentSisId,
            String payloadJson,
            String validationStatus,
            String findingCode,
            String findingMessage,
            String targetTable,
            Long targetRecordId,
            String actionTaken,
            Instant createdAt) {}

    /**
     * Parsed staged row passed to {@link HistoricalDomainLoader#applyRow} during atomic batch commit.
     *
     * @param id               {@code dbo.migration_staged_rows.id}
     * @param batchId          {@code dbo.migration_cutover_batches.id}
     * @param sourceLine       1-based source CSV line number
     * @param naturalKeyHash   64-char SHA-256 hash of the canonical natural key
     * @param studentSisId     student local SIS ID if present (nullable)
     * @param payload          deserialized canonical key-value payload map (immutable)
     * @param payloadJson      raw JSON payload string
     * @param validationStatus {@code "valid"} or {@code "warning"}
     */
    public record StagedRowRecord(
            long id,
            long batchId,
            int sourceLine,
            String naturalKeyHash,
            String studentSisId,
            Map<String, String> payload,
            String payloadJson,
            String validationStatus) {

        public StagedRowRecord {
            payload = payload == null ? Map.of() : Map.copyOf(payload);
        }

        /** Convenience accessor returning trimmed field value or {@code ""} if absent. */
        public String field(String key) {
            if (key == null) {
                return "";
            }
            String value = payload.get(key);
            return value == null ? "" : value.strip();
        }
    }

    /** Context describing a single row load invocation. */
    public record LoadRowContext(
            long batchId,
            String batchCode,
            HistoricalDomain domain,
            long actorUserId,
            StagedRowRecord row) {
        public LoadRowContext {
            Objects.requireNonNull(batchCode, "batchCode");
            Objects.requireNonNull(domain, "domain");
            Objects.requireNonNull(row, "row");
        }
    }

    /** One entry in {@code dbo.migration_batch_applied_keys}, replayed in reverse {@code appliedOrder} on rollback. */
    public record AppliedKeyEntry(
            long id,
            long batchId,
            Long stagedRowId,
            String targetTable,
            long targetRecordId,
            String operation,
            String priorSnapshotJson,
            int appliedOrder,
            Instant createdAt) {

        public boolean isInsert() {
            return OP_INSERT.equalsIgnoreCase(operation);
        }

        public boolean isUpdate() {
            return OP_UPDATE.equalsIgnoreCase(operation);
        }
    }

    /** Full detail view of a cutover batch including staged rows and applied rollback keys. */
    public record CutoverBatchDetail(
            CutoverBatchSummary batch,
            List<StagedRowView> rows,
            List<AppliedKeyEntry> appliedKeys,
            int totalStagedRows) {

        public CutoverBatchDetail {
            Objects.requireNonNull(batch, "batch");
            rows = rows == null ? List.of() : List.copyOf(rows);
            appliedKeys = appliedKeys == null ? List.of() : List.copyOf(appliedKeys);
        }
    }

    /** Result of staging and validating a historical CSV file. */
    public record StageBatchResult(
            CutoverBatchSummary batch,
            HistoricalValidationReport report,
            boolean duplicateCommittedBatch,
            Long existingCommittedBatchId) {

        public StageBatchResult {
            Objects.requireNonNull(batch, "batch");
            Objects.requireNonNull(report, "report");
        }
    }

    /** Result of atomically committing a staged cutover batch. */
    public record CommitBatchResult(
            CutoverBatchSummary batch,
            boolean alreadyCommitted,
            int inserts,
            int updates,
            int skips,
            int appliedKeysRecorded) {

        public CommitBatchResult {
            Objects.requireNonNull(batch, "batch");
        }
    }

    /** Result of deterministically rolling back a committed cutover batch. */
    public record RollbackBatchResult(
            CutoverBatchSummary batch,
            boolean alreadyRolledBack,
            int keysReversed) {

        public RollbackBatchResult {
            Objects.requireNonNull(batch, "batch");
        }
    }
}
