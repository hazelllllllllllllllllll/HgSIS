package org.hydrogen.domain.migration;

import java.sql.Connection;
import java.sql.SQLException;
import org.hydrogen.domain.migration.MigrationModels.AppliedKeyEntry;
import org.hydrogen.domain.migration.MigrationModels.LoadRowOutcome;
import org.hydrogen.domain.migration.MigrationModels.StagedRowRecord;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.hydrogen.migrate.historical.HistoricalRowSpec;

/**
 * Domain ETL loader SPI implemented per {@link HistoricalDomain} and orchestrated by
 * {@link MigrationStagingService}.
 *
 * <p>Every implementation provides:
 * <ol>
 *   <li>the target {@link #domain()} and pure-JVM {@link #rowSpec()} used during dry-run staging;</li>
 *   <li>{@link #applyRow} which idempotently inserts or updates target table(s) on the transactional
 *       {@link Connection} (already holding {@code AppLockService} and {@code ActorContextConnection}) and
 *       records every mutated primary key via {@link AppliedKeyRecorder};</li>
 *   <li>{@link #rollbackAppliedKey} which reverses one recorded {@link AppliedKeyEntry} (deleting inserted
 *       rows or restoring prior columns from {@code priorSnapshotJson}) when invoked in strict reverse
 *       {@code appliedOrder}.</li>
 * </ol>
 *
 * <p><b>SQL Server Invariant:</b> Implementations must NEVER use {@code OUTPUT INSERTED.id} on tables with
 * {@code AFTER INSERT} audit triggers; always use {@code SET NOCOUNT ON; INSERT ...; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);}.
 * Implementations must NEVER write to Tier-3 clinical-note tables ({@code health_clinical_notes},
 * {@code plan_clinical_notes}).
 */
public interface HistoricalDomainLoader {

    /**
     * Callback invoked by loaders during {@link #applyRow} (and optional batch hooks) to persist every
     * inserted or updated record into {@code dbo.migration_batch_applied_keys} in strict execution order.
     */
    @FunctionalInterface
    interface AppliedKeyRecorder {

        /**
         * Persists one applied-key entry in monotonic {@code applied_order}.
         *
         * @param stagedRowId       {@code dbo.migration_staged_rows.id} (nullable for batch-level parent rows)
         * @param targetTable       target table name (e.g. {@code dbo.daily_attendances})
         * @param targetRecordId    primary key id of the mutated row
         * @param operation         {@link MigrationModels#OP_INSERT} or {@link MigrationModels#OP_UPDATE}
         * @param priorSnapshotJson valid JSON object of prior column values when {@code UPDATE}, else null
         */
        void record(
                Long stagedRowId,
                String targetTable,
                long targetRecordId,
                String operation,
                String priorSnapshotJson) throws SQLException;

        /** Convenience helper for recording an {@code INSERT} linked to {@code stagedRowId}. */
        default void recordInsert(long stagedRowId, String targetTable, long targetRecordId) throws SQLException {
            record(stagedRowId, targetTable, targetRecordId, MigrationModels.OP_INSERT, null);
        }

        /** Convenience helper for recording an {@code INSERT} of a batch-level auxiliary row. */
        default void recordBatchInsert(String targetTable, long targetRecordId) throws SQLException {
            record(null, targetTable, targetRecordId, MigrationModels.OP_INSERT, null);
        }

        /** Convenience helper for recording an {@code UPDATE} with its pre-update JSON snapshot. */
        default void recordUpdate(
                long stagedRowId,
                String targetTable,
                long targetRecordId,
                String priorSnapshotJson) throws SQLException {
            record(stagedRowId, targetTable, targetRecordId, MigrationModels.OP_UPDATE, priorSnapshotJson);
        }
    }

    /** The canonical historical domain handled by this loader. */
    HistoricalDomain domain();

    /** Pure-JVM CSV specification used for header, banned-column, natural-key, and row validation. */
    HistoricalRowSpec rowSpec();

    /**
     * Optional hook executed once at the start of {@link MigrationStagingService#commitBatch} inside the
     * commit transaction before any {@link #applyRow} calls (e.g. to create a linked import batch header).
     */
    default void beforeBatchCommit(
            Connection conn,
            long actorUserId,
            long batchId,
            AppliedKeyRecorder recorder) throws SQLException {
        // default no-op
    }

    /**
     * Idempotently applies one validated staged row to its target table(s) on {@code conn}, recording every
     * inserted or updated row through {@code recorder}.
     */
    LoadRowOutcome applyRow(
            Connection conn,
            long actorUserId,
            long batchId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException;

    /**
     * Optional hook executed once after all {@link #applyRow} calls succeed inside the commit transaction.
     */
    default void afterBatchCommit(
            Connection conn,
            long actorUserId,
            long batchId,
            AppliedKeyRecorder recorder) throws SQLException {
        // default no-op
    }

    /**
     * Reverses a single {@link AppliedKeyEntry} during deterministic batch rollback. Invoked by
     * {@link MigrationStagingService#rollbackBatch} in strictly descending {@code appliedOrder} inside the
     * rollback transaction.
     */
    void rollbackAppliedKey(
            Connection conn,
            long actorUserId,
            AppliedKeyEntry key) throws SQLException;
}
