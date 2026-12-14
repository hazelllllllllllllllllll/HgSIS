package org.hydrogen.domain.reports;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.domain.roles.Access;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.tsql.ValidationResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * CRUD and execution service for JSON-defined unified block reports ({@code dbo.custom_reports}).
 *
 * <p>Every block's SQL is validated through {@link TsqlAllowlistValidator} ({@link ValidationPolicy#DEFAULT})
 * both on save and before execution, then executed strictly as {@code sis_query} scoped to the requesting
 * user via {@link SisQueryRunner}.
 */
@Component
public class BlockReportService {

    public static final String DATA_QUERY_PERMISSION = "data.query";
    public static final String DATA_SHARE_DISTRICT_PERMISSION = "data.share_district";
    public static final int MAX_BLOCKS = 20;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(15);
    /** The most rows one block returns; a bigger result is cut here, in the query, never read into memory. */
    public static final int BLOCK_ROW_CAP = 500;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<ReportBlock>> BLOCK_LIST = new TypeReference<>() {};

    private final RoleService roles;
    private final ScopedReportingQuery queryRunner;
    private final TsqlAllowlistValidator validator = new TsqlAllowlistValidator();

    @Autowired
    public BlockReportService(RoleService roles) {
        this(roles, new ScopedReportingQuery());
    }

    BlockReportService(RoleService roles, ScopedReportingQuery queryRunner) {
        this.roles = Objects.requireNonNull(roles, "roles");
        this.queryRunner = Objects.requireNonNull(queryRunner, "queryRunner");
    }

    public record CreateReportRequest(
            String title,
            String description,
            List<ReportBlock> blocks,
            boolean sharedWithDistrict) {}

    public boolean mayUseReports(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        Access access = roles.accessOf(ds, userId);
        return access.grants().stream().anyMatch(g -> g.permissions().contains(DATA_QUERY_PERMISSION));
    }

    public boolean mayShareDistrictWide(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        Access access = roles.accessOf(ds, userId);
        return access.isDistrictAdmin()
                || access.grants().stream().anyMatch(g -> g.permissions().contains(DATA_SHARE_DISTRICT_PERMISSION));
    }

    public List<ReportBlock> parseBlocksJson(String blocksJson) {
        if (blocksJson == null || blocksJson.isBlank()) {
            throw new ReportException(ReportException.Kind.INVALID, "Report blocks JSON is required.");
        }
        try {
            List<ReportBlock> blocks = JSON.readValue(blocksJson, BLOCK_LIST);
            if (blocks == null || blocks.isEmpty()) {
                throw new ReportException(ReportException.Kind.INVALID, "A report must contain at least one block.");
            }
            return blocks;
        } catch (ReportException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ReportException(ReportException.Kind.INVALID, "Blocks payload is not valid JSON: " + e.getMessage(), e);
        }
    }

    public BlockReport createReport(DataSource ds, long actorUserId, CreateReportRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        requireReportPermission(ds, actorUserId);

        if (request.sharedWithDistrict() && !mayShareDistrictWide(ds, actorUserId)) {
            throw new ReportException(
                    ReportException.Kind.FORBIDDEN,
                    "Your role cannot share reports district-wide (" + DATA_SHARE_DISTRICT_PERMISSION + ").");
        }

        String title = cleanRequired(request.title(), "Report title", 200);
        String description = cleanOptional(request.description(), 1000);
        List<ReportBlock> normalizedBlocks = validateBlocks(request.blocks());
        String blocksJson = JSON.writeValueAsString(normalizedBlocks);

        JdbcClient jdbc = JdbcClient.create(ds);
        long reportId = jdbc.sql("""
                        INSERT INTO dbo.custom_reports
                            (title, description, blocks_json, owner_user_id, shared_with_district, active)
                        VALUES (?, ?, ?, ?, ?, 1);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)""")
                .params(
                        title,
                        description == null ? new SqlParameterValue(Types.NVARCHAR, null) : description,
                        blocksJson,
                        actorUserId,
                        request.sharedWithDistrict() ? 1 : 0)
                .query(Long.class)
                .single();

        return getReport(ds, actorUserId, reportId);
    }

    public BlockReport updateReport(
            DataSource ds, long actorUserId, long reportId, CreateReportRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        requireReportPermission(ds, actorUserId);

        BlockReport existing = getReport(ds, actorUserId, reportId);
        if (existing.ownerUserId() != actorUserId && !roles.accessOf(ds, actorUserId).isDistrictAdmin()) {
            throw new ReportException(ReportException.Kind.FORBIDDEN, "Only the report owner may edit this report.");
        }
        if (request.sharedWithDistrict() && !mayShareDistrictWide(ds, actorUserId)) {
            throw new ReportException(
                    ReportException.Kind.FORBIDDEN,
                    "Your role cannot share reports district-wide (" + DATA_SHARE_DISTRICT_PERMISSION + ").");
        }

        String title = cleanRequired(request.title(), "Report title", 200);
        String description = cleanOptional(request.description(), 1000);
        List<ReportBlock> normalizedBlocks = validateBlocks(request.blocks());
        String blocksJson = JSON.writeValueAsString(normalizedBlocks);

        JdbcClient.create(ds)
                .sql("""
                        UPDATE dbo.custom_reports
                        SET title = ?,
                            description = ?,
                            blocks_json = ?,
                            shared_with_district = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?""")
                .params(
                        title,
                        description == null ? new SqlParameterValue(Types.NVARCHAR, null) : description,
                        blocksJson,
                        request.sharedWithDistrict() ? 1 : 0,
                        reportId)
                .update();

        return getReport(ds, actorUserId, reportId);
    }

    public List<BlockReport> listVisibleReports(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        requireReportPermission(ds, userId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, title, description, blocks_json, owner_user_id,
                               shared_with_district, active, created_at, updated_at
                        FROM dbo.custom_reports
                        WHERE active = 1
                          AND (owner_user_id = ? OR shared_with_district = 1)
                        ORDER BY updated_at DESC, id DESC""")
                .param(userId)
                .query(BlockReportService::mapReport)
                .list();
    }

    public BlockReport getReport(DataSource ds, long userId, long reportId) {
        Objects.requireNonNull(ds, "ds");
        requireReportPermission(ds, userId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, title, description, blocks_json, owner_user_id,
                               shared_with_district, active, created_at, updated_at
                        FROM dbo.custom_reports
                        WHERE id = ?
                          AND active = 1
                          AND (owner_user_id = ? OR shared_with_district = 1)""")
                .params(reportId, userId)
                .query(BlockReportService::mapReport)
                .optional()
                .orElseThrow(() -> new ReportException(ReportException.Kind.NOT_FOUND, "Report not found."));
    }

    public ExecutedBlockReport executeReport(
            TenantDescriptor tenant, DataSource ds, long userId, long reportId) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(ds, "ds");
        BlockReport report = getReport(ds, userId, reportId);
        List<ExecutedReportBlock> results = new ArrayList<>(report.blocks().size());
        for (ReportBlock block : report.blocks()) {
            ValidationResult validated = validator.validate(block.sql(), ValidationPolicy.DEFAULT);
            if (!validated.valid()) {
                recordQueryLog(ds, userId, block.sql(), "rejected", null, 0, validated.errorCode().name());
                throw new ReportException(
                        ReportException.Kind.INVALID,
                        "Block '" + block.title() + "' failed SQL validation (" + validated.errorCode().name()
                                + "): " + validated.reason());
            }
            try {
                ScopedReportingQuery.Result qr = queryRunner.run(
                        tenant, userId, false, ValidationPolicy.DEFAULT, validated.sql(), DEFAULT_TIMEOUT, BLOCK_ROW_CAP);
                recordQueryLog(
                        ds,
                        userId,
                        qr.normalizedSql(),
                        "succeeded",
                        qr.rows().size(),
                        (int) Math.min(Integer.MAX_VALUE, Math.max(0L, qr.elapsedMs())),
                        qr.truncated() ? "ROW_CAP" : null);
                results.add(new ExecutedReportBlock(block, qr.columns(), qr.rows(), qr.elapsedMs(), qr.truncated()));
            } catch (ScopedReportingQuery.Rejected rejected) {
                recordQueryLog(ds, userId, validated.sql(), "rejected", null, 0, rejected.code());
                throw new ReportException(
                        ReportException.Kind.INVALID,
                        "Block '" + block.title() + "' was refused (" + rejected.code() + "): " + rejected.reason(),
                        rejected);
            } catch (ScopedReportingQuery.Failed failed) {
                recordQueryLog(
                        ds,
                        userId,
                        validated.sql(),
                        failed.timedOut() ? "timed_out" : "failed",
                        null,
                        0,
                        "SQL_" + failed.sqlErrorCode());
                throw new ReportException(
                        ReportException.Kind.INVALID,
                        "Block '" + block.title() + "' failed execution (SQL Server error "
                                + failed.sqlErrorCode() + ").",
                        failed);
            } catch (IllegalArgumentException badHint) {
                recordQueryLog(ds, userId, validated.sql(), "rejected", null, 0, "MAXDOP_VIOLATION");
                throw new ReportException(
                        ReportException.Kind.INVALID,
                        "Block '" + block.title() + "' failed SQL validation: " + badHint.getMessage(),
                        badHint);
            }
        }
        return new ExecutedBlockReport(report, results);
    }

    // ---- Validation & SQL helpers -----------------------------------------------------------------------

    private List<ReportBlock> validateBlocks(List<ReportBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            throw new ReportException(ReportException.Kind.INVALID, "A report must contain at least one block.");
        }
        if (blocks.size() > MAX_BLOCKS) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "A report cannot exceed " + MAX_BLOCKS + " blocks.");
        }
        List<ReportBlock> normalized = new ArrayList<>(blocks.size());
        int index = 1;
        for (ReportBlock block : blocks) {
            if (block == null) {
                throw new ReportException(ReportException.Kind.INVALID, "Report block cannot be null.");
            }
            String id = block.id() == null || block.id().isBlank() ? "block_" + index : block.id().trim();
            String blockTitle = cleanRequired(block.title(), "Block title", 160);
            ValidationResult validated = validator.validate(block.sql(), ValidationPolicy.DEFAULT);
            if (!validated.valid()) {
                throw new ReportException(
                        ReportException.Kind.INVALID,
                        "Block '" + blockTitle + "' SQL rejected (" + validated.errorCode().name() + "): "
                                + validated.reason());
            }
            normalized.add(new ReportBlock(id, block.kind(), blockTitle, validated.sql()));
            index++;
        }
        return List.copyOf(normalized);
    }

    private void requireReportPermission(DataSource ds, long userId) {
        if (!mayUseReports(ds, userId)) {
            throw new ReportException(
                    ReportException.Kind.FORBIDDEN,
                    "Your role does not hold permission to use reports (" + DATA_QUERY_PERMISSION + ").");
        }
    }

    static BlockReport mapReport(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        String blocksJson = rs.getString("blocks_json");
        List<ReportBlock> blocks = JSON.readValue(blocksJson, BLOCK_LIST);
        return new BlockReport(
                rs.getLong("id"),
                rs.getString("title"),
                rs.getString("description"),
                blocks,
                blocksJson,
                rs.getLong("owner_user_id"),
                rs.getBoolean("shared_with_district"),
                rs.getBoolean("active"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    static void recordQueryLog(
            DataSource ds,
            Long userId,
            String sqlText,
            String status,
            Integer rowCount,
            Integer durationMs,
            String errorCode) {
        String safeText = sqlText == null || sqlText.isEmpty() ? "(empty)" : sqlText;
        JdbcClient.create(ds)
                .sql("""
                        INSERT INTO dbo.query_log_entries
                            (user_id, sql_hash, sql_text, status, row_count, duration_ms, error_code, source)
                        VALUES (?, ?, ?, ?, ?, ?, ?, N'report')""")
                .params(
                        userId == null ? new SqlParameterValue(Types.BIGINT, null) : userId,
                        sha256Hex(safeText),
                        safeText,
                        status,
                        rowCount == null ? new SqlParameterValue(Types.INTEGER, null) : rowCount,
                        durationMs == null ? new SqlParameterValue(Types.INTEGER, null) : durationMs,
                        errorCode == null ? new SqlParameterValue(Types.NVARCHAR, null) : errorCode)
                .update();
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String cleanRequired(String value, String label, int maxLen) {
        if (value == null || value.isBlank()) {
            throw new ReportException(ReportException.Kind.INVALID, label + " is required.");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw new ReportException(
                    ReportException.Kind.INVALID, label + " cannot exceed " + maxLen + " characters.");
        }
        return trimmed;
    }

    private static String cleanOptional(String value, int maxLen) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "Description cannot exceed " + maxLen + " characters.");
        }
        return trimmed;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
