package org.hydrogen.domain.crdc;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.crdc.CrdcModels.CreateCrdcRunRequest;
import org.hydrogen.domain.crdc.CrdcModels.CrdcAccessDeniedException;
import org.hydrogen.domain.crdc.CrdcModels.CrdcAccessScope;
import org.hydrogen.domain.crdc.CrdcModels.CrdcCrossTabPack;
import org.hydrogen.domain.crdc.CrdcModels.CrdcExportPack;
import org.hydrogen.domain.crdc.CrdcModels.CrdcImmutableRunException;
import org.hydrogen.domain.crdc.CrdcModels.CrdcRunDetail;
import org.hydrogen.domain.crdc.CrdcModels.CrdcRunSummary;
import org.hydrogen.domain.crdc.CrdcModels.CrdcValidationException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Snapshot lifecycle &amp; export orchestrator for {@code dbo.crdc_submission_runs} ({@code V091}).
 *
 * <p>Manages draft generation, raw-vs-suppressed previews, immutable finalization (respecting
 * SQL Server trigger {@code THROW 52092}), deterministic SHA-256 CSV ZIP exports, and scoped run
 * listings. All writes run inside {@link ActorContextConnection} so {@code dbo.record_changes}
 * captures {@code sis_actor_user_id}, and every insert uses {@code SCOPE_IDENTITY()} rather than
 * {@code OUTPUT INSERTED.id}.
 */
public class CrdcSubmissionService {

    private static final int MAX_CYCLE_CODE_LENGTH = 16;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String RUN_SELECT_SQL = """
            SELECT
                r.id,
                r.school_year_id,
                sy.name AS school_year_name,
                r.crdc_cycle_code,
                r.school_id,
                sc.name AS school_name,
                r.suppression_threshold,
                r.status,
                r.cross_tab_summary_json,
                r.pack_sha256_hex,
                r.file_count,
                r.suppressed_cell_count,
                r.generated_by_user_id,
                gu.display_name AS generated_by_name,
                r.generated_at,
                r.finalized_by_user_id,
                fu.display_name AS finalized_by_name,
                r.finalized_at
            FROM dbo.crdc_submission_runs AS r
            JOIN dbo.school_years AS sy ON sy.id = r.school_year_id
            LEFT JOIN dbo.schools AS sc ON sc.id = r.school_id
            JOIN dbo.users AS gu ON gu.id = r.generated_by_user_id
            LEFT JOIN dbo.users AS fu ON fu.id = r.finalized_by_user_id
            """;

    private final CrdcAccessService access;
    private final CrdcCrossTabEngine crossTabEngine;
    private final CrdcSuppressionEngine suppressionEngine;
    private final CrdcCsvPackExporter packExporter;
    private final Clock clock;

    public CrdcSubmissionService(
            CrdcAccessService access,
            CrdcCrossTabEngine crossTabEngine,
            CrdcSuppressionEngine suppressionEngine,
            CrdcCsvPackExporter packExporter,
            Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.crossTabEngine = Objects.requireNonNull(crossTabEngine, "crossTabEngine");
        this.suppressionEngine = Objects.requireNonNull(suppressionEngine, "suppressionEngine");
        this.packExporter = Objects.requireNonNull(packExporter, "packExporter");
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * Generates a new draft CRDC snapshot run, executes all 5 SQL Server cross-tabulation modules,
     * applies deterministic primary + complementary secondary small-cell suppression, and persists
     * the snapshot row into {@code dbo.crdc_submission_runs}.
     */
    public CrdcRunDetail createDraftRun(DataSource ds, long actorUserId, CreateCrdcRunRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        Long schoolId = normalizeSchoolId(request.schoolId());
        CrdcAccessScope scope = access.requireManage(ds, actorUserId, schoolId);

        String cycleCode = validateCycleCode(request.crdcCycleCode());
        int threshold = resolveThreshold(request.suppressionThreshold());
        Set<Long> allowedSchools = (schoolId == null && !scope.districtWideManage())
                ? scope.manageableSchoolIds()
                : null;

        CrdcCrossTabPack rawPack = crossTabEngine.computeRawCrossTab(
                ds, request.schoolYearId(), cycleCode, schoolId, allowedSchools, threshold);
        CrdcCrossTabPack suppressedPack = suppressionEngine.suppressPack(rawPack, threshold);
        CrdcExportPack previewExport = packExporter.exportPack(0L, suppressedPack);
        String summaryJson = JSON.writeValueAsString(suppressedPack);
        Instant nowUtc = clock.instant();

        long runId = runAudited(ds, actorUserId, jdbc -> {
            Long insertedId = jdbc.sql("""
                            INSERT INTO dbo.crdc_submission_runs (
                                school_year_id,
                                crdc_cycle_code,
                                school_id,
                                suppression_threshold,
                                status,
                                cross_tab_summary_json,
                                pack_sha256_hex,
                                file_count,
                                suppressed_cell_count,
                                generated_by_user_id,
                                generated_at
                            ) VALUES (?, ?, ?, ?, N'draft', ?, NULL, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                    .params(
                            request.schoolYearId(),
                            cycleCode,
                            new SqlParameterValue(Types.BIGINT, schoolId),
                            threshold,
                            summaryJson,
                            previewExport.fileCount(),
                            suppressedPack.totalSuppressedCells(),
                            actorUserId,
                            CrdcModels.toUtcTimestamp(nowUtc))
                    .query(Long.class)
                    .single();
            return insertedId;
        });

        LoadedRun loaded = loadRunById(JdbcClient.create(ds), runId)
                .orElseThrow(() -> new IllegalStateException("Created CRDC submission run #" + runId + " could not be reloaded."));
        return new CrdcRunDetail(loaded.summary(), suppressedPack, true);
    }

    /**
     * Convenience overload previewing a run with suppressed counts only (safe for {@code crdc.view} users).
     */
    public CrdcRunDetail previewRun(DataSource ds, long actorUserId, long runId) {
        return previewRun(ds, actorUserId, runId, false);
    }

    /**
     * Loads a CRDC run snapshot for preview.
     *
     * <p>Authorized {@code crdc.view} users receive only suppressed values (raw counts on masked cells
     * and masked totals are redacted to {@code -1}). Requesting {@code includeRawCounts = true} requires
     * {@code crdc.manage} for the run's scope. When a {@code crdc.manage} actor previews a {@code draft}
     * run, its status transitions from {@code draft} to {@code previewed}; finalized runs are never updated.
     */
    public CrdcRunDetail previewRun(DataSource ds, long actorUserId, long runId, boolean includeRawCounts) {
        Objects.requireNonNull(ds, "ds");
        if (runId <= 0) {
            throw new CrdcValidationException("A valid CRDC run ID is required.");
        }

        LoadedRun loaded = loadRunById(JdbcClient.create(ds), runId)
                .orElseThrow(() -> new CrdcValidationException("CRDC submission run #" + runId + " was not found."));
        CrdcRunSummary summary = loaded.summary();

        CrdcAccessScope scope = access.requireView(ds, actorUserId, summary.schoolId());
        if (includeRawCounts) {
            access.requireRawPreview(ds, actorUserId, summary.schoolId());
        }

        if (CrdcModels.STATUS_DRAFT.equalsIgnoreCase(summary.status())
                && scope.canManageScope(summary.schoolId())) {
            runAudited(ds, actorUserId, jdbc -> {
                jdbc.sql("""
                                UPDATE dbo.crdc_submission_runs
                                SET status = N'previewed',
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                  AND status COLLATE DATABASE_DEFAULT = N'draft'
                                """)
                        .param(runId)
                        .update();
                return null;
            });
            loaded = loadRunById(JdbcClient.create(ds), runId).orElse(loaded);
            summary = loaded.summary();
        }

        CrdcCrossTabPack storedPack = deserializePack(loaded.summaryJson());
        CrdcCrossTabPack effectivePack = includeRawCounts
                ? storedPack
                : suppressionEngine.redactRawCounts(storedPack);
        return new CrdcRunDetail(summary, effectivePack, includeRawCounts);
    }

    /**
     * Recomputes a non-finalized ({@code draft} or {@code previewed}) run with an optional updated
     * suppression threshold. Finalized runs are immutable and throw {@link CrdcImmutableRunException}.
     */
    public CrdcRunDetail refreshDraftRun(
            DataSource ds, long actorUserId, long runId, Integer newSuppressionThreshold) {
        Objects.requireNonNull(ds, "ds");
        if (runId <= 0) {
            throw new CrdcValidationException("A valid CRDC run ID is required.");
        }

        LoadedRun existing = loadRunById(JdbcClient.create(ds), runId)
                .orElseThrow(() -> new CrdcValidationException("CRDC submission run #" + runId + " was not found."));
        CrdcRunSummary summary = existing.summary();
        CrdcAccessScope scope = access.requireManage(ds, actorUserId, summary.schoolId());

        if (summary.isFinalized()) {
            throw new CrdcImmutableRunException(
                    "CRDC submission run #" + runId + " is finalized and cannot be modified.");
        }

        int threshold = newSuppressionThreshold == null
                ? summary.suppressionThreshold()
                : resolveThreshold(newSuppressionThreshold);
        Set<Long> allowedSchools = (summary.schoolId() == null && !scope.districtWideManage())
                ? scope.manageableSchoolIds()
                : null;

        CrdcCrossTabPack rawPack = crossTabEngine.computeRawCrossTab(
                ds, summary.schoolYearId(), summary.crdcCycleCode(), summary.schoolId(), allowedSchools, threshold);
        CrdcCrossTabPack suppressedPack = suppressionEngine.suppressPack(rawPack, threshold);
        CrdcExportPack previewExport = packExporter.exportPack(runId, suppressedPack);
        String summaryJson = JSON.writeValueAsString(suppressedPack);
        Instant nowUtc = clock.instant();

        runAudited(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                            UPDATE dbo.crdc_submission_runs
                            SET suppression_threshold = ?,
                                status = N'previewed',
                                cross_tab_summary_json = ?,
                                file_count = ?,
                                suppressed_cell_count = ?,
                                generated_by_user_id = ?,
                                generated_at = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(
                            threshold,
                            summaryJson,
                            previewExport.fileCount(),
                            suppressedPack.totalSuppressedCells(),
                            actorUserId,
                            CrdcModels.toUtcTimestamp(nowUtc),
                            runId)
                    .update();
            return null;
        });

        LoadedRun reloaded = loadRunById(JdbcClient.create(ds), runId)
                .orElseThrow(() -> new IllegalStateException("Refreshed CRDC run #" + runId + " could not be reloaded."));
        return new CrdcRunDetail(reloaded.summary(), suppressedPack, true);
    }

    /**
     * Finalizes a CRDC submission run: exports the deterministic multi-CSV ZIP pack, stamps
     * {@code status = N'finalized'}, {@code pack_sha256_hex}, {@code file_count},
     * {@code suppressed_cell_count}, {@code finalized_by_user_id}, and {@code finalized_at} (UTC).
     *
     * <p>Finalized runs are immutable both in application logic and via SQL Server trigger
     * {@code dbo.trg_crdc_submission_runs_finalized_immutable} ({@code THROW 52092}).
     */
    public CrdcRunDetail finalizeRun(DataSource ds, long actorUserId, long runId) {
        Objects.requireNonNull(ds, "ds");
        if (runId <= 0) {
            throw new CrdcValidationException("A valid CRDC run ID is required.");
        }

        LoadedRun existing = loadRunById(JdbcClient.create(ds), runId)
                .orElseThrow(() -> new CrdcValidationException("CRDC submission run #" + runId + " was not found."));
        CrdcRunSummary summary = existing.summary();
        access.requireManage(ds, actorUserId, summary.schoolId());

        if (summary.isFinalized()) {
            throw new CrdcImmutableRunException(
                    "CRDC submission run #" + runId + " is already finalized and immutable.");
        }

        CrdcCrossTabPack storedPack = deserializePack(existing.summaryJson());
        CrdcCrossTabPack suppressedPack = suppressionEngine.suppressPack(storedPack, summary.suppressionThreshold());
        CrdcExportPack exportPack = packExporter.exportPack(runId, suppressedPack);
        String summaryJson = JSON.writeValueAsString(suppressedPack);
        Instant finalizedAtUtc = clock.instant();

        runAudited(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                            UPDATE dbo.crdc_submission_runs
                            SET status = N'finalized',
                                cross_tab_summary_json = ?,
                                pack_sha256_hex = ?,
                                file_count = ?,
                                suppressed_cell_count = ?,
                                finalized_by_user_id = ?,
                                finalized_at = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(
                            summaryJson,
                            exportPack.packSha256Hex(),
                            exportPack.fileCount(),
                            exportPack.suppressedCellCount(),
                            actorUserId,
                            CrdcModels.toUtcTimestamp(finalizedAtUtc),
                            runId)
                    .update();
            return null;
        });

        LoadedRun reloaded = loadRunById(JdbcClient.create(ds), runId)
                .orElseThrow(() -> new IllegalStateException("Finalized CRDC run #" + runId + " could not be reloaded."));
        return new CrdcRunDetail(reloaded.summary(), suppressedPack, true);
    }

    /**
     * Generates and returns the deterministic SHA-256-verified multi-CSV ZIP pack for a CRDC run.
     * Requires {@code crdc.manage} for the run's scope. For finalized runs, verifies that the
     * generated ZIP's SHA-256 digest matches the stored {@code pack_sha256_hex}.
     */
    public CrdcExportPack exportZip(DataSource ds, long actorUserId, long runId) {
        Objects.requireNonNull(ds, "ds");
        if (runId <= 0) {
            throw new CrdcValidationException("A valid CRDC run ID is required.");
        }

        LoadedRun existing = loadRunById(JdbcClient.create(ds), runId)
                .orElseThrow(() -> new CrdcValidationException("CRDC submission run #" + runId + " was not found."));
        CrdcRunSummary summary = existing.summary();
        access.requireManage(ds, actorUserId, summary.schoolId());

        CrdcCrossTabPack storedPack = deserializePack(existing.summaryJson());
        CrdcCrossTabPack suppressedPack = suppressionEngine.suppressPack(storedPack, summary.suppressionThreshold());
        CrdcExportPack exportPack = packExporter.exportPack(runId, suppressedPack);

        if (summary.isFinalized()
                && summary.packSha256Hex() != null
                && !summary.packSha256Hex().isBlank()
                && !summary.packSha256Hex().equalsIgnoreCase(exportPack.packSha256Hex())) {
            throw new IllegalStateException(
                    "Deterministic SHA-256 integrity check failed for finalized CRDC run #"
                            + runId
                            + ": expected "
                            + summary.packSha256Hex()
                            + " but computed "
                            + exportPack.packSha256Hex()
                            + ".");
        }
        return exportPack;
    }

    /** Lists all CRDC submission runs visible to the caller, newest first. */
    public List<CrdcRunSummary> listRuns(DataSource ds, long actorUserId) {
        return listRuns(ds, actorUserId, null, null);
    }

    /**
     * Lists CRDC submission runs visible to the caller, optionally filtered by school year and/or school.
     */
    public List<CrdcRunSummary> listRuns(
            DataSource ds, long actorUserId, Long schoolYearIdFilter, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        CrdcAccessScope scope = access.requireAnyView(ds, actorUserId);

        Long targetSchool = normalizeSchoolId(schoolIdFilter);
        if (targetSchool != null && !scope.canViewScope(targetSchool)) {
            throw new CrdcAccessDeniedException(
                    "School #" + targetSchool + " is outside your authorized CRDC view scope.");
        }

        StringBuilder sql = new StringBuilder(RUN_SELECT_SQL);
        sql.append(" WHERE 1 = 1 ");
        List<Object> params = new ArrayList<>();

        if (schoolYearIdFilter != null && schoolYearIdFilter > 0) {
            sql.append(" AND r.school_year_id = ? ");
            params.add(schoolYearIdFilter);
        }

        if (targetSchool != null) {
            sql.append(" AND r.school_id = ? ");
            params.add(targetSchool);
        } else if (!scope.districtWideView()) {
            if (scope.viewableSchoolIds().isEmpty()) {
                return List.of();
            }
            List<Long> sorted = scope.viewableSchoolIds().stream().sorted().toList();
            String placeholders = sorted.stream().map(id -> "?").collect(Collectors.joining(", "));
            sql.append(" AND r.school_id IN (").append(placeholders).append(") ");
            params.addAll(sorted);
        }

        sql.append(" ORDER BY r.generated_at DESC, r.id DESC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapRunSummary(rs))
                .list();
    }

    /** Loads a single run summary if it exists and is within the caller's view scope. */
    public Optional<CrdcRunSummary> getRunSummary(DataSource ds, long actorUserId, long runId) {
        Objects.requireNonNull(ds, "ds");
        if (runId <= 0) {
            return Optional.empty();
        }
        Optional<LoadedRun> loaded = loadRunById(JdbcClient.create(ds), runId);
        if (loaded.isEmpty()) {
            return Optional.empty();
        }
        CrdcRunSummary summary = loaded.get().summary();
        access.requireView(ds, actorUserId, summary.schoolId());
        return Optional.of(summary);
    }

    // ---- Internal Helpers ---------------------------------------------------------------------------------

    private record LoadedRun(CrdcRunSummary summary, String summaryJson) {}

    private Optional<LoadedRun> loadRunById(JdbcClient jdbc, long runId) {
        return jdbc.sql(RUN_SELECT_SQL + " WHERE r.id = ?")
                .param(runId)
                .query((rs, n) -> new LoadedRun(mapRunSummary(rs), rs.getString("cross_tab_summary_json")))
                .optional();
    }

    private static CrdcRunSummary mapRunSummary(ResultSet rs) throws SQLException {
        long schoolVal = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : schoolVal;

        long finalizedByVal = rs.getLong("finalized_by_user_id");
        Long finalizedByUserId = rs.wasNull() ? null : finalizedByVal;

        String rawSha = rs.getString("pack_sha256_hex");
        String sha = rawSha == null ? null : rawSha.trim();
        if (sha != null && sha.isEmpty()) {
            sha = null;
        }

        Timestamp generatedTs = rs.getTimestamp("generated_at");
        Timestamp finalizedTs = rs.getTimestamp("finalized_at");

        return new CrdcRunSummary(
                rs.getLong("id"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                rs.getString("crdc_cycle_code"),
                schoolId,
                rs.getString("school_name"),
                rs.getInt("suppression_threshold"),
                rs.getString("status"),
                sha,
                rs.getInt("file_count"),
                rs.getInt("suppressed_cell_count"),
                rs.getLong("generated_by_user_id"),
                rs.getString("generated_by_name"),
                CrdcModels.toUtcInstant(generatedTs),
                finalizedByUserId,
                rs.getString("finalized_by_name"),
                CrdcModels.toUtcInstant(finalizedTs));
    }

    private static CrdcCrossTabPack deserializePack(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalStateException("CRDC submission run has an empty cross_tab_summary_json payload.");
        }
        try {
            return JSON.readValue(json, CrdcCrossTabPack.class);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Failed to deserialize CRDC cross-tabulation snapshot JSON.", e);
        }
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, Function<JdbcClient, T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                JdbcClient boundJdbc = JdbcClient.create(new SingleConnectionDataSource(conn, true));
                return work.apply(boundJdbc);
            });
        } catch (RuntimeException ex) {
            if (hasSqlErrorCode(ex, CrdcModels.SQL_ERROR_FINALIZED_IMMUTABLE)) {
                throw new CrdcImmutableRunException(
                        "Finalized CRDC submission runs are immutable (SQL Server error 52092).", ex);
            }
            throw ex;
        } catch (SQLException ex) {
            if (hasSqlErrorCode(ex, CrdcModels.SQL_ERROR_FINALIZED_IMMUTABLE)) {
                throw new CrdcImmutableRunException(
                        "Finalized CRDC submission runs are immutable (SQL Server error 52092).", ex);
            }
            throw new IllegalStateException("Audited CRDC submission transaction failed.", ex);
        }
    }

    private static boolean hasSqlErrorCode(Throwable t, int errorCode) {
        Throwable cursor = t;
        while (cursor != null) {
            if (cursor instanceof SQLException sqlEx && sqlEx.getErrorCode() == errorCode) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static Long normalizeSchoolId(Long schoolId) {
        return (schoolId == null || schoolId <= 0) ? null : schoolId;
    }

    private static String validateCycleCode(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_CYCLE_CODE_LENGTH) {
            throw new CrdcValidationException(
                    "CRDC cycle code must be 1 to " + MAX_CYCLE_CODE_LENGTH + " characters (for example '2025-26').");
        }
        return trimmed;
    }

    private static int resolveThreshold(Integer raw) {
        int threshold = raw == null ? CrdcModels.DEFAULT_SUPPRESSION_THRESHOLD : raw;
        if (threshold < CrdcModels.MIN_SUPPRESSION_THRESHOLD
                || threshold > CrdcModels.MAX_SUPPRESSION_THRESHOLD) {
            throw new CrdcValidationException(
                    "Suppression threshold must be between "
                            + CrdcModels.MIN_SUPPRESSION_THRESHOLD
                            + " and "
                            + CrdcModels.MAX_SUPPRESSION_THRESHOLD
                            + ".");
        }
        return threshold;
    }
}
