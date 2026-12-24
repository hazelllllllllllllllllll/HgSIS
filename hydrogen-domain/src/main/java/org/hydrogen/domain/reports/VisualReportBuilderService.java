package org.hydrogen.domain.reports;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.ai.AiAssistantService;
import org.hydrogen.domain.ai.AiAvailability;
import org.hydrogen.domain.ai.AiDistrictSettings;
import org.hydrogen.domain.dataworkspace.CatalogColumn;
import org.hydrogen.domain.dataworkspace.CatalogView;
import org.hydrogen.domain.dataworkspace.SchemaCatalogService;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.reporting.engine.ReportingRows;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.verify.NumericCitationVerifier;
import org.hydrogen.reporting.verify.NumericCitationVerifier.Policy;
import org.hydrogen.reporting.verify.NumericCitationVerifier.VerificationResult;
import org.hydrogen.reporting.verify.VisualQueryCompiler;
import org.hydrogen.reporting.verify.VisualQueryCompiler.CompiledVisualQuery;
import org.hydrogen.reporting.verify.VisualQueryCompiler.VisualQueryCompilationException;
import org.hydrogen.reporting.verify.VisualQuerySpec;
import org.hydrogen.reporting.verify.VisualQuerySpec.AggregateFn;
import org.hydrogen.reporting.verify.VisualQuerySpec.AggregateSpec;
import org.hydrogen.reporting.verify.VisualQuerySpec.AllowedColumn;
import org.hydrogen.reporting.verify.VisualQuerySpec.AllowedView;
import org.hydrogen.reporting.verify.VisualQuerySpec.ColumnKind;
import org.hydrogen.reporting.verify.VisualQuerySpec.FilterOp;
import org.hydrogen.reporting.verify.VisualQuerySpec.FilterSpec;
import org.hydrogen.reporting.verify.VisualQuerySpec.SortDirection;
import org.hydrogen.reporting.verify.VisualQuerySpec.SortSpec;
import org.hydrogen.spi.AiProvider;
import org.hydrogen.spi.SpiVersion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for the Non-SQL Visual Report Builder ({@code /reports/builder}) and deterministic
 * AI numeric citation verification persistence ({@code dbo.visual_report_specs},
 * {@code dbo.ai_numeric_verifications}).
 *
 * <p>Module boundary invariants:
 * <ul>
 *   <li>Exposes zero {@code org.hydrogen.reporting.*} types in its public API so {@code hydrogen-web}
 *       requires no direct dependency on {@code hydrogen-reporting}.</li>
 *   <li>Has zero compile-time or reflective coupling to any AI provider JAR; when no {@link AiProvider}
 *       is installed on disk, the service boots cleanly and optional AI narrative reports unavailable.</li>
 *   <li>All queries compile strictly against {@link SchemaCatalogService} allowlisted {@code reporting*.*}
 *       views, pass {@code TsqlAllowlistValidator}, and execute strictly as {@code sis_query}.</li>
 * </ul>
 */
public class VisualReportBuilderService {

    public static final String SOURCE_KIND_CHAT = "chat";
    public static final String SOURCE_KIND_BLOCK_REPORT = "block_report";
    public static final int DEFAULT_PREVIEW_LIMIT = VisualQuerySpec.DEFAULT_LIMIT;
    public static final int MAX_PREVIEW_LIMIT = VisualQuerySpec.MAX_LIMIT;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(15);

    private static final int AI_PROMPT_ROW_CAP = 50;
    private static final String NARRATIVE_SYSTEM_PROMPT =
            "You are a reporting assistant summarizing verified school reporting results for staff. "
                    + "Write 2-4 concise factual sentences grounded strictly in the provided JSON rows. "
                    + "Every number and percentage you cite MUST match an exact cell value, row count, "
                    + "column sum/average/min/max, or ratio/percentage computed from the data. "
                    + "Never invent or extrapolate numbers.";

    private static final Logger log = LoggerFactory.getLogger(VisualReportBuilderService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final BlockReportService blockReports;
    private final SchemaCatalogService schemaCatalog;
    private final RoleService roles;
    private final AiAssistantService aiAssistant;
    private final Supplier<List<AiProvider>> providerSupplier;
    private final ScopedReportingQuery queryRunner;
    private final VisualQueryCompiler compiler;
    private final NumericCitationVerifier verifier;

    public VisualReportBuilderService(
            BlockReportService blockReports,
            SchemaCatalogService schemaCatalog,
            RoleService roles,
            AiAssistantService aiAssistant,
            Supplier<List<AiProvider>> providerSupplier) {
        this(
                blockReports,
                schemaCatalog,
                roles,
                aiAssistant,
                providerSupplier,
                new ScopedReportingQuery(),
                new VisualQueryCompiler(),
                new NumericCitationVerifier());
    }

    VisualReportBuilderService(
            BlockReportService blockReports,
            SchemaCatalogService schemaCatalog,
            RoleService roles,
            AiAssistantService aiAssistant,
            Supplier<List<AiProvider>> providerSupplier,
            ScopedReportingQuery queryRunner,
            VisualQueryCompiler compiler,
            NumericCitationVerifier verifier) {
        this.blockReports = Objects.requireNonNull(blockReports, "blockReports");
        this.schemaCatalog = Objects.requireNonNull(schemaCatalog, "schemaCatalog");
        this.roles = Objects.requireNonNull(roles, "roles");
        this.aiAssistant = aiAssistant;
        this.providerSupplier = providerSupplier != null ? providerSupplier : List::of;
        this.queryRunner = Objects.requireNonNull(queryRunner, "queryRunner");
        this.compiler = Objects.requireNonNull(compiler, "compiler");
        this.verifier = Objects.requireNonNull(verifier, "verifier");
    }

    // ---- Public domain models (no org.hydrogen.reporting.* types exposed) -------------------------------

    public record BuilderFilter(String column, String operator, String value, List<String> values) {
        public BuilderFilter {
            column = column == null ? "" : column.trim();
            operator = operator == null ? "=" : operator.trim();
            value = value == null ? "" : value;
            values = values == null ? List.of() : List.copyOf(values);
        }

        public BuilderFilter(String column, String operator, String value) {
            this(column, operator, value, List.of());
        }
    }

    public record BuilderAggregate(String function, String column, String alias) {
        public BuilderAggregate {
            function = function == null ? "COUNT" : function.trim();
            column = column == null ? "" : column.trim();
            alias = alias == null ? "" : alias.trim();
        }
    }

    public record BuilderSort(String field, String direction) {
        public BuilderSort {
            field = field == null ? "" : field.trim();
            direction = direction == null || direction.isBlank() ? "ASC" : direction.trim().toUpperCase(Locale.ROOT);
        }
    }

    public record BuilderQuerySpec(
            String view,
            List<String> columns,
            List<BuilderFilter> filters,
            List<String> groupBy,
            List<BuilderAggregate> aggregates,
            List<BuilderSort> orderBy,
            int limit) {

        public BuilderQuerySpec {
            view = view == null ? "" : view.trim();
            columns = columns == null ? List.of() : List.copyOf(columns);
            filters = filters == null ? List.of() : List.copyOf(filters);
            groupBy = groupBy == null ? List.of() : List.copyOf(groupBy);
            aggregates = aggregates == null ? List.of() : List.copyOf(aggregates);
            orderBy = orderBy == null ? List.of() : List.copyOf(orderBy);
            limit = limit <= 0 ? DEFAULT_PREVIEW_LIMIT : limit;
        }
    }

    public record CompiledQueryPreview(
            String compiledSql,
            String specJson,
            String view,
            List<String> projectedColumns,
            List<String> columns,
            List<Map<String, Object>> rows,
            boolean truncated,
            long elapsedMs) {

        public CompiledQueryPreview {
            Objects.requireNonNull(compiledSql, "compiledSql");
            Objects.requireNonNull(specJson, "specJson");
            Objects.requireNonNull(view, "view");
            projectedColumns = List.copyOf(Objects.requireNonNull(projectedColumns, "projectedColumns"));
            columns = List.copyOf(Objects.requireNonNull(columns, "columns"));
            rows = List.copyOf(Objects.requireNonNull(rows, "rows"));
        }
    }

    public record SaveVisualReportRequest(
            String title,
            String description,
            String blockKind,
            String blockTitle,
            boolean sharedWithDistrict,
            BuilderQuerySpec spec) {}

    public record SavedVisualReport(
            long specId,
            BlockReport report,
            String specJson,
            String compiledSql,
            long updatedByUserId,
            Instant updatedAt) {

        public SavedVisualReport {
            Objects.requireNonNull(report, "report");
            Objects.requireNonNull(specJson, "specJson");
            Objects.requireNonNull(compiledSql, "compiledSql");
        }
    }

    public record NumericVerificationRecord(
            long id,
            String sourceKind,
            Long sourceRefId,
            int totalClaims,
            int verifiedClaims,
            int unverifiedClaims,
            String status,
            String safeText,
            String reportJson,
            Instant createdAt) {

        public NumericVerificationRecord {
            Objects.requireNonNull(sourceKind, "sourceKind");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(safeText, "safeText");
            Objects.requireNonNull(reportJson, "reportJson");
        }

        public boolean isVerified() {
            return "verified".equals(status);
        }

        public boolean isBlocked() {
            return "blocked".equals(status);
        }
    }

    public record AiNarrativeResult(
            boolean generated,
            String narrativeText,
            String status,
            int totalClaims,
            int verifiedClaims,
            int unverifiedClaims,
            Long verificationId,
            String reportJson,
            String unavailableReason) {

        public AiNarrativeResult {
            narrativeText = narrativeText == null ? "" : narrativeText;
            status = status == null ? "unavailable" : status;
        }
    }

    // ---- Permissions & Catalog --------------------------------------------------------------------------

    public boolean mayUseBuilder(DataSource ds, long userId) {
        return blockReports.mayUseReports(ds, userId);
    }

    public boolean mayShareDistrictWide(DataSource ds, long userId) {
        return blockReports.mayShareDistrictWide(ds, userId);
    }

    public List<CatalogView> listCatalogViews(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        requireBuilderPermission(ds, userId);
        return schemaCatalog.listViews(ds);
    }

    public AiAvailability aiAvailability(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        if (aiAssistant != null) {
            return aiAssistant.availability(ds);
        }
        return evaluateAvailabilityDirectly(ds);
    }

    // ---- JSON Parsing & Compilation ---------------------------------------------------------------------

    public BuilderQuerySpec parseSpecJson(String specJson) {
        if (specJson == null || specJson.isBlank()) {
            throw new ReportException(ReportException.Kind.INVALID, "Visual report specification JSON is required.");
        }
        try {
            BuilderQuerySpec parsed = JSON.readValue(specJson, BuilderQuerySpec.class);
            if (parsed == null) {
                throw new ReportException(ReportException.Kind.INVALID, "Visual report specification is empty.");
            }
            return parsed;
        } catch (ReportException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "Visual report specification is not valid JSON: " + e.getMessage(), e);
        }
    }

    public String serializeSpecJson(BuilderQuerySpec spec) {
        Objects.requireNonNull(spec, "spec");
        return JSON.writeValueAsString(spec);
    }

    /** Compiles a visual query spec strictly against the live reporting schema catalog without running SQL. */
    public String compileOnly(DataSource ds, long userId, BuilderQuerySpec spec) {
        Objects.requireNonNull(ds, "ds");
        requireBuilderPermission(ds, userId);
        List<AllowedView> catalog = toAllowedCatalog(schemaCatalog.listViews(ds));
        VisualQuerySpec reportingSpec = toReportingSpec(spec);
        return compileOrThrow(reportingSpec, catalog).sql();
    }

    // ---- Live sis_query Preview -------------------------------------------------------------------------

    public CompiledQueryPreview preview(
            TenantDescriptor tenant, DataSource ds, long userId, BuilderQuerySpec spec) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(ds, "ds");
        requireBuilderPermission(ds, userId);

        List<AllowedView> catalog = toAllowedCatalog(schemaCatalog.listViews(ds));
        VisualQuerySpec reportingSpec = toReportingSpec(spec);
        CompiledVisualQuery compiled = compileOrThrow(reportingSpec, catalog);
        String normalizedSpecJson = reportingSpec.toJson();

        try {
            ScopedReportingQuery.Result qr = queryRunner.run(
                    tenant,
                    userId,
                    false,
                    ValidationPolicy.DEFAULT,
                    compiled.sql(),
                    DEFAULT_TIMEOUT,
                    compiled.limit());
            BlockReportService.recordQueryLog(
                    ds,
                    userId,
                    qr.normalizedSql(),
                    "succeeded",
                    qr.rows().size(),
                    (int) Math.min(Integer.MAX_VALUE, Math.max(0L, qr.elapsedMs())),
                    qr.truncated() ? "ROW_CAP" : null);
            return new CompiledQueryPreview(
                    qr.normalizedSql(),
                    normalizedSpecJson,
                    compiled.view(),
                    compiled.projectedColumns(),
                    qr.columns(),
                    qr.rows(),
                    qr.truncated(),
                    qr.elapsedMs());
        } catch (ScopedReportingQuery.Rejected rejected) {
            BlockReportService.recordQueryLog(ds, userId, compiled.sql(), "rejected", null, 0, rejected.code());
            throw new ReportException(
                    ReportException.Kind.INVALID,
                    "Visual query was refused (" + rejected.code() + "): " + rejected.reason(),
                    rejected);
        } catch (ScopedReportingQuery.Failed failed) {
            BlockReportService.recordQueryLog(
                    ds,
                    userId,
                    compiled.sql(),
                    failed.timedOut() ? "timed_out" : "failed",
                    null,
                    0,
                    "SQL_" + failed.sqlErrorCode());
            throw new ReportException(
                    ReportException.Kind.INVALID,
                    "Visual query failed execution (SQL Server error " + failed.sqlErrorCode() + ").",
                    failed);
        } catch (IllegalArgumentException badHint) {
            BlockReportService.recordQueryLog(ds, userId, compiled.sql(), "rejected", null, 0, "MAXDOP_VIOLATION");
            throw new ReportException(
                    ReportException.Kind.INVALID,
                    "Visual query failed validation: " + badHint.getMessage(),
                    badHint);
        }
    }

    // ---- Save to dbo.custom_reports + dbo.visual_report_specs -------------------------------------------

    public SavedVisualReport saveReport(
            DataSource ds, long actorUserId, SaveVisualReportRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        requireBuilderPermission(ds, actorUserId);

        List<AllowedView> catalog = toAllowedCatalog(schemaCatalog.listViews(ds));
        VisualQuerySpec reportingSpec = toReportingSpec(request.spec());
        CompiledVisualQuery compiled = compileOrThrow(reportingSpec, catalog);
        String specJson = reportingSpec.toJson();

        ReportBlock.Kind kind = resolveBlockKind(request.blockKind());
        String effectiveBlockTitle = (request.blockTitle() == null || request.blockTitle().isBlank())
                ? request.title()
                : request.blockTitle().trim();
        ReportBlock block = new ReportBlock("visual_block_1", kind, effectiveBlockTitle, compiled.sql());

        BlockReport savedReport = blockReports.createReport(
                ds,
                actorUserId,
                new BlockReportService.CreateReportRequest(
                        request.title(),
                        request.description(),
                        List.of(block),
                        request.sharedWithDistrict()));

        try {
            long specId = new ActorContextConnection(ds).callAs(actorUserId, conn -> insertVisualSpec(
                    conn, savedReport.id(), specJson, compiled.sql(), actorUserId));
            return loadSpecById(ds, savedReport, specId);
        } catch (SQLException e) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "Failed to save visual report specification.", e);
        }
    }

    public Optional<SavedVisualReport> findVisualReport(DataSource ds, long userId, long customReportId) {
        Objects.requireNonNull(ds, "ds");
        requireBuilderPermission(ds, userId);
        BlockReport report;
        try {
            report = blockReports.getReport(ds, userId, customReportId);
        } catch (ReportException e) {
            if (e.kind() == ReportException.Kind.NOT_FOUND) {
                return Optional.empty();
            }
            throw e;
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, custom_report_id, spec_json, compiled_sql, updated_by_user_id, updated_at
                        FROM dbo.visual_report_specs
                        WHERE custom_report_id = ?""")
                .param(customReportId)
                .query((rs, n) -> new SavedVisualReport(
                        rs.getLong("id"),
                        report,
                        rs.getString("spec_json"),
                        rs.getString("compiled_sql"),
                        rs.getLong("updated_by_user_id"),
                        toInstant(rs.getTimestamp("updated_at"))))
                .optional();
    }

    public List<SavedVisualReport> listSavedVisualReports(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        requireBuilderPermission(ds, userId);

        List<BlockReport> visible = blockReports.listVisibleReports(ds, userId);
        if (visible.isEmpty()) {
            return List.of();
        }
        Map<Long, BlockReport> byId = new LinkedHashMap<>();
        for (BlockReport r : visible) {
            byId.put(r.id(), r);
        }

        List<SavedVisualReport> results = new ArrayList<>();
        JdbcClient.create(ds)
                .sql("""
                        SELECT v.id, v.custom_report_id, v.spec_json, v.compiled_sql,
                               v.updated_by_user_id, v.updated_at
                        FROM dbo.visual_report_specs AS v
                        JOIN dbo.custom_reports AS r ON r.id = v.custom_report_id
                        WHERE r.active = 1
                          AND (r.owner_user_id = ? OR r.shared_with_district = 1)
                        ORDER BY v.updated_at DESC, v.id DESC""")
                .param(userId)
                .query((rs, n) -> {
                    long reportId = rs.getLong("custom_report_id");
                    BlockReport report = byId.get(reportId);
                    if (report != null) {
                        results.add(new SavedVisualReport(
                                rs.getLong("id"),
                                report,
                                rs.getString("spec_json"),
                                rs.getString("compiled_sql"),
                                rs.getLong("updated_by_user_id"),
                                toInstant(rs.getTimestamp("updated_at"))));
                    }
                    return null;
                })
                .list();
        return List.copyOf(results);
    }

    // ---- Deterministic Numeric Verification & Optional ZDR-Gated AI Narrative ---------------------------

    /**
     * Verifies AI commentary text deterministically against exact query rows and persists an audit row into
     * {@code dbo.ai_numeric_verifications} using {@link ActorContextConnection}.
     */
    public NumericVerificationRecord verifyAndRecordCommentary(
            DataSource ds,
            long actorUserId,
            String sourceKind,
            Long sourceRefId,
            String commentary,
            List<String> columns,
            List<Map<String, Object>> rows,
            boolean redactInsteadOfBlock) {
        Objects.requireNonNull(ds, "ds");
        String normalizedKind = normalizeSourceKind(sourceKind);
        ReportingRows reportingRows = new ReportingRows(
                columns == null ? List.of() : columns,
                rows == null ? List.of() : rows);
        Policy policy = redactInsteadOfBlock ? Policy.FLAG_AND_REDACT : Policy.BLOCK_ON_UNVERIFIED;
        VerificationResult verified = verifier.verify(commentary, reportingRows, policy);

        try {
            long verificationId = new ActorContextConnection(ds).callAs(actorUserId, conn -> insertVerification(
                    conn, normalizedKind, sourceRefId, verified));
            Instant createdAt = JdbcClient.create(ds)
                    .sql("SELECT created_at FROM dbo.ai_numeric_verifications WHERE id = ?")
                    .param(verificationId)
                    .query((rs, n) -> toInstant(rs.getTimestamp("created_at")))
                    .single();
            return new NumericVerificationRecord(
                    verificationId,
                    normalizedKind,
                    sourceRefId,
                    verified.totalClaims(),
                    verified.verifiedClaims(),
                    verified.unverifiedClaims(),
                    verified.status().dbValue(),
                    verified.safeText(),
                    verified.reportJson(),
                    createdAt);
        } catch (SQLException e) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "Failed to persist AI numeric verification audit record.", e);
        }
    }

    /**
     * Optionally generates an AI narrative summary for a live visual query preview when an {@link AiProvider}
     * JAR is installed, enabled for the district, and verified for Zero Data Retention ({@code verified_none}).
     * Every generated response passes {@link NumericCitationVerifier} fail-closed and logs to both
     * {@code dbo.ai_usage_ledger} ({@code feature = 'block_report'}) and {@code dbo.ai_numeric_verifications}.
     *
     * <p>When no AI provider JAR is installed or ZDR is not verified, returns cleanly with
     * {@code generated = false} and zero exceptions so the builder remains 100% functional AI-free.
     */
    public AiNarrativeResult generateVerifiedNarrative(
            DataSource ds,
            long actorUserId,
            String reportTitle,
            Long customReportId,
            CompiledQueryPreview preview,
            boolean redactInsteadOfBlock) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(preview, "preview");
        requireBuilderPermission(ds, actorUserId);

        AiAvailability availability = aiAvailability(ds);
        if (!availability.available()) {
            return new AiNarrativeResult(
                    false, "", "unavailable", 0, 0, 0, null, null, availability.reason());
        }

        AiDistrictSettings settings = readDistrictAiSettings(ds);
        Optional<AiProvider> providerOpt = resolveProvider(settings.providerId());
        if (providerOpt.isEmpty()) {
            return new AiNarrativeResult(
                    false, "", "unavailable", 0, 0, 0, null, null, "No AI provider JAR is installed.");
        }
        AiProvider provider = providerOpt.get();

        // Re-verify provider ZDR immediately before outbound call.
        if (!provider.mayReceiveStudentData() || provider.zdrStatus() != AiProvider.ZdrStatus.VERIFIED) {
            recordUsageLedger(ds, actorUserId, provider.providerId(), 0, 0, "blocked_zdr");
            return new AiNarrativeResult(
                    false,
                    "",
                    "unavailable",
                    0,
                    0,
                    0,
                    null,
                    null,
                    "AI narrative blocked because provider Zero Data Retention is not verified.");
        }

        if (!withinUsageCaps(ds, settings, actorUserId)) {
            recordUsageLedger(ds, actorUserId, provider.providerId(), 0, 0, "capped");
            return new AiNarrativeResult(
                    false,
                    "",
                    "unavailable",
                    0,
                    0,
                    0,
                    null,
                    null,
                    "AI usage limit has been reached for this account or district.");
        }

        String prompt = buildNarrativePrompt(reportTitle, preview);
        AiProvider.AiResponse response;
        try {
            response = provider.complete(new AiProvider.AiRequest(NARRATIVE_SYSTEM_PROMPT, prompt, true));
        } catch (RuntimeException ex) {
            log.warn("AI provider failed generating block report narrative: {}", ex.getMessage());
            recordUsageLedger(ds, actorUserId, provider.providerId(), 0, 0, "failed");
            return new AiNarrativeResult(
                    false,
                    "",
                    "unavailable",
                    0,
                    0,
                    0,
                    null,
                    null,
                    "AI provider could not complete the narrative request.");
        }

        recordUsageLedger(
                ds,
                actorUserId,
                provider.providerId(),
                Math.max(0, response.inputTokens()),
                Math.max(0, response.outputTokens()),
                "succeeded");

        NumericVerificationRecord audit = verifyAndRecordCommentary(
                ds,
                actorUserId,
                SOURCE_KIND_BLOCK_REPORT,
                customReportId,
                response.text(),
                preview.columns(),
                preview.rows(),
                redactInsteadOfBlock);

        return new AiNarrativeResult(
                true,
                audit.safeText(),
                audit.status(),
                audit.totalClaims(),
                audit.verifiedClaims(),
                audit.unverifiedClaims(),
                audit.id(),
                audit.reportJson(),
                null);
    }

    // ---- Internal helpers -------------------------------------------------------------------------------

    static List<AiProvider> discoverFromServiceLoader(ClassLoader classLoader) {
        List<AiProvider> found = new ArrayList<>();
        Iterator<ServiceLoader.Provider<AiProvider>> it =
                ServiceLoader.load(AiProvider.class, classLoader).stream().iterator();
        while (true) {
            ServiceLoader.Provider<AiProvider> entry;
            try {
                if (!it.hasNext()) {
                    break;
                }
                entry = it.next();
            } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                log.error("AiProvider SPI entry could not be read; failing closed", e);
                break;
            }
            try {
                AiProvider provider = entry.get();
                if (provider != null && provider.spiVersion() == SpiVersion.CURRENT) {
                    found.add(provider);
                }
            } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                log.error("AiProvider {} failed during instantiation; skipped", entry.type().getName(), e);
            }
        }
        return List.copyOf(found);
    }

    private AiAvailability evaluateAvailabilityDirectly(DataSource ds) {
        AiDistrictSettings settings = readDistrictAiSettings(ds);
        Optional<AiProvider> providerOpt = resolveProvider(settings.providerId());
        if (providerOpt.isEmpty()) {
            return new AiAvailability(
                    false,
                    false,
                    null,
                    false,
                    settings.enabled(),
                    settings.isZdrVerifiedNone(),
                    "AI narrative is unavailable because no AI provider JAR is installed.");
        }
        AiProvider p = providerOpt.get();
        boolean providerZdr = p.zdrStatus() == AiProvider.ZdrStatus.VERIFIED && p.mayReceiveStudentData();
        if (!providerZdr) {
            return new AiAvailability(
                    false,
                    true,
                    p.providerId(),
                    false,
                    settings.enabled(),
                    settings.isZdrVerifiedNone(),
                    "AI narrative is blocked because provider '" + p.providerId() + "' has not verified Zero Data Retention.");
        }
        if (!settings.isZdrVerifiedNone()) {
            return new AiAvailability(
                    false,
                    true,
                    p.providerId(),
                    true,
                    settings.enabled(),
                    false,
                    "AI narrative is blocked because district ZDR status is '" + settings.zdrStatus() + "'.");
        }
        if (!settings.enabled()) {
            return new AiAvailability(
                    false,
                    true,
                    p.providerId(),
                    true,
                    false,
                    true,
                    "AI narrative is disabled in district settings.");
        }
        return new AiAvailability(
                true,
                true,
                p.providerId(),
                true,
                true,
                true,
                "AI narrative is enabled with verified Zero Data Retention (" + p.providerId() + ").");
    }

    private AiDistrictSettings readDistrictAiSettings(DataSource ds) {
        if (aiAssistant != null) {
            return aiAssistant.getDistrictSettings(ds);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        return jdbc.sql("""
                        SELECT enabled, provider_id, aws_region, zdr_verified_at, zdr_status,
                               daily_token_cap, monthly_budget_cents, per_user_hourly_cap,
                               haiku_why_enabled, updated_by_user_id, updated_at
                        FROM dbo.ai_district_settings
                        WHERE id = 1""")
                .query((rs, n) -> {
                    long daily = rs.getLong("daily_token_cap");
                    Long dailyCap = rs.wasNull() ? null : daily;
                    int monthly = rs.getInt("monthly_budget_cents");
                    Integer monthlyCap = rs.wasNull() ? null : monthly;
                    int hourly = rs.getInt("per_user_hourly_cap");
                    Integer hourlyCap = rs.wasNull() ? null : hourly;
                    long updatedBy = rs.getLong("updated_by_user_id");
                    Long updatedById = rs.wasNull() ? null : updatedBy;
                    return new AiDistrictSettings(
                            rs.getBoolean("enabled"),
                            rs.getString("provider_id"),
                            rs.getString("aws_region"),
                            toInstant(rs.getTimestamp("zdr_verified_at")),
                            rs.getString("zdr_status"),
                            dailyCap,
                            monthlyCap,
                            hourlyCap,
                            rs.getBoolean("haiku_why_enabled"),
                            updatedById,
                            toInstant(rs.getTimestamp("updated_at")));
                })
                .optional()
                .orElse(new AiDistrictSettings(
                        false, null, null, null, AiDistrictSettings.ZDR_UNVERIFIED, null, null, null, false, null, null));
    }

    private Optional<AiProvider> resolveProvider(String wantedProviderId) {
        List<AiProvider> providers = providerSupplier.get();
        if (providers == null || providers.isEmpty()) {
            return Optional.empty();
        }
        if (wantedProviderId == null || wantedProviderId.isBlank()) {
            return Optional.of(providers.getFirst());
        }
        String wanted = wantedProviderId.trim();
        return providers.stream()
                .filter(p -> p.providerId() != null && p.providerId().equalsIgnoreCase(wanted))
                .findFirst();
    }

    private static boolean withinUsageCaps(DataSource ds, AiDistrictSettings settings, long userId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        if (settings.perUserHourlyCap() != null) {
            int callsLastHour = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.ai_usage_ledger
                            WHERE user_id = ?
                              AND status = N'succeeded'
                              AND created_at >= DATEADD(HOUR, -1, SYSUTCDATETIME())""")
                    .param(userId)
                    .query(Integer.class)
                    .single();
            if (callsLastHour >= settings.perUserHourlyCap()) {
                return false;
            }
        }
        if (settings.dailyTokenCap() != null) {
            long tokensToday = jdbc.sql("""
                            SELECT COALESCE(SUM(CAST(input_tokens AS BIGINT) + CAST(output_tokens AS BIGINT)), 0)
                            FROM dbo.ai_usage_ledger
                            WHERE status = N'succeeded'
                              AND created_at >= CAST(CAST(SYSUTCDATETIME() AS DATE) AS DATETIME2(3))""")
                    .query(Long.class)
                    .single();
            if (tokensToday >= settings.dailyTokenCap()) {
                return false;
            }
        }
        return true;
    }

    private static void recordUsageLedger(
            DataSource ds, long userId, String modelId, int inputTokens, int outputTokens, String status) {
        long estimatedMicros = Math.max(0L, inputTokens) * 3L + Math.max(0L, outputTokens) * 15L;
        JdbcClient.create(ds)
                .sql("""
                        INSERT INTO dbo.ai_usage_ledger
                            (user_id, feature, model_id, input_tokens, output_tokens, estimated_cost_micros, status)
                        VALUES (?, N'block_report', ?, ?, ?, ?, ?)""")
                .params(
                        userId,
                        modelId == null || modelId.isBlank() ? "unknown" : modelId,
                        Math.max(0, inputTokens),
                        Math.max(0, outputTokens),
                        estimatedMicros,
                        status)
                .update();
    }

    private String buildNarrativePrompt(String reportTitle, CompiledQueryPreview preview) {
        List<Map<String, Object>> capped = preview.rows().size() > AI_PROMPT_ROW_CAP
                ? preview.rows().subList(0, AI_PROMPT_ROW_CAP)
                : preview.rows();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", reportTitle == null || reportTitle.isBlank() ? preview.view() : reportTitle.trim());
        payload.put("view", preview.view());
        payload.put("columns", preview.columns());
        payload.put("rowCount", preview.rows().size());
        payload.put("truncated", preview.rows().size() > AI_PROMPT_ROW_CAP || preview.truncated());
        payload.put("rows", capped);
        return "Summarize these verified sis_query report rows in 2-4 concise sentences using only exact numbers "
                + "or ratios from the rows:\n"
                + JSON.writeValueAsString(payload);
    }

    private static long insertVisualSpec(
            Connection conn, long customReportId, String specJson, String compiledSql, long actorUserId)
            throws SQLException {
        String sql = """
                SET NOCOUNT ON;
                INSERT INTO dbo.visual_report_specs
                    (custom_report_id, spec_json, compiled_sql, updated_by_user_id)
                VALUES (?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);""";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, customReportId);
            ps.setString(2, specJson);
            ps.setString(3, compiledSql);
            ps.setLong(4, actorUserId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("Failed to retrieve identity for dbo.visual_report_specs");
                }
                return rs.getLong(1);
            }
        }
    }

    private static long insertVerification(
            Connection conn, String sourceKind, Long sourceRefId, VerificationResult verified) throws SQLException {
        String sql = """
                SET NOCOUNT ON;
                INSERT INTO dbo.ai_numeric_verifications
                    (source_kind, source_ref_id, total_claims, verified_claims, unverified_claims, status, report_json)
                VALUES (?, ?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);""";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sourceKind);
            if (sourceRefId == null) {
                ps.setNull(2, Types.BIGINT);
            } else {
                ps.setLong(2, sourceRefId);
            }
            ps.setInt(3, verified.totalClaims());
            ps.setInt(4, verified.verifiedClaims());
            ps.setInt(5, verified.unverifiedClaims());
            ps.setString(6, verified.status().dbValue());
            ps.setString(7, verified.reportJson());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("Failed to retrieve identity for dbo.ai_numeric_verifications");
                }
                return rs.getLong(1);
            }
        }
    }

    private SavedVisualReport loadSpecById(DataSource ds, BlockReport report, long specId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, spec_json, compiled_sql, updated_by_user_id, updated_at
                        FROM dbo.visual_report_specs
                        WHERE id = ?""")
                .param(specId)
                .query((rs, n) -> new SavedVisualReport(
                        rs.getLong("id"),
                        report,
                        rs.getString("spec_json"),
                        rs.getString("compiled_sql"),
                        rs.getLong("updated_by_user_id"),
                        toInstant(rs.getTimestamp("updated_at"))))
                .single();
    }

    private CompiledVisualQuery compileOrThrow(VisualQuerySpec spec, List<AllowedView> catalog) {
        try {
            return compiler.compile(spec, catalog, ValidationPolicy.DEFAULT);
        } catch (VisualQueryCompilationException e) {
            throw new ReportException(ReportException.Kind.INVALID, e.getMessage(), e);
        }
    }

    private static List<AllowedView> toAllowedCatalog(List<CatalogView> catalogViews) {
        List<AllowedView> allowed = new ArrayList<>(catalogViews.size());
        for (CatalogView view : catalogViews) {
            List<AllowedColumn> cols = new ArrayList<>(view.columns().size());
            for (CatalogColumn col : view.columns()) {
                cols.add(new AllowedColumn(col.name(), ColumnKind.fromSqlType(col.dataType())));
            }
            allowed.add(new AllowedView(view.qualifiedName(), cols));
        }
        return List.copyOf(allowed);
    }

    private static VisualQuerySpec toReportingSpec(BuilderQuerySpec spec) {
        if (spec == null) {
            throw new ReportException(ReportException.Kind.INVALID, "Visual query specification is required.");
        }
        try {
            List<FilterSpec> filters = new ArrayList<>(spec.filters().size());
            for (BuilderFilter f : spec.filters()) {
                if (f == null) {
                    continue;
                }
                filters.add(new FilterSpec(f.column(), FilterOp.fromString(f.operator()), f.value(), f.values()));
            }
            List<AggregateSpec> aggregates = new ArrayList<>(spec.aggregates().size());
            for (BuilderAggregate a : spec.aggregates()) {
                if (a == null) {
                    continue;
                }
                aggregates.add(new AggregateSpec(AggregateFn.fromString(a.function()), a.column(), a.alias()));
            }
            List<SortSpec> sorts = new ArrayList<>(spec.orderBy().size());
            for (BuilderSort s : spec.orderBy()) {
                if (s == null) {
                    continue;
                }
                sorts.add(new SortSpec(s.field(), SortDirection.fromString(s.direction())));
            }
            return new VisualQuerySpec(
                    spec.view(),
                    spec.columns(),
                    filters,
                    spec.groupBy(),
                    aggregates,
                    sorts,
                    spec.limit());
        } catch (IllegalArgumentException e) {
            throw new ReportException(ReportException.Kind.INVALID, e.getMessage(), e);
        }
    }

    private static ReportBlock.Kind resolveBlockKind(String raw) {
        if (raw == null || raw.isBlank()) {
            return ReportBlock.Kind.TABLE;
        }
        try {
            return ReportBlock.Kind.fromString(raw);
        } catch (IllegalArgumentException e) {
            throw new ReportException(ReportException.Kind.INVALID, e.getMessage(), e);
        }
    }

    private static String normalizeSourceKind(String sourceKind) {
        if (sourceKind == null || sourceKind.isBlank()) {
            throw new ReportException(ReportException.Kind.INVALID, "Verification source kind is required.");
        }
        String norm = sourceKind.trim().toLowerCase(Locale.ROOT);
        if (!SOURCE_KIND_CHAT.equals(norm) && !SOURCE_KIND_BLOCK_REPORT.equals(norm)) {
            throw new ReportException(
                    ReportException.Kind.INVALID,
                    "Unsupported verification source kind '" + sourceKind + "' (expected chat or block_report).");
        }
        return norm;
    }

    private void requireBuilderPermission(DataSource ds, long userId) {
        if (!mayUseBuilder(ds, userId)) {
            throw new ReportException(
                    ReportException.Kind.FORBIDDEN,
                    "Your role does not hold permission to use the Visual Report Builder ("
                            + BlockReportService.DATA_QUERY_PERMISSION + ").");
        }
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
