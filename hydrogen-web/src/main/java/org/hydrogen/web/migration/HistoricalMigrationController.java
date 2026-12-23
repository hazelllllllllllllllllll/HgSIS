package org.hydrogen.web.migration;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.migration.MigrationModels;
import org.hydrogen.domain.migration.MigrationModels.CommitBatchResult;
import org.hydrogen.domain.migration.MigrationModels.CutoverBatchDetail;
import org.hydrogen.domain.migration.MigrationModels.CutoverBatchSummary;
import org.hydrogen.domain.migration.MigrationModels.RollbackBatchResult;
import org.hydrogen.domain.migration.MigrationModels.StageBatchResult;
import org.hydrogen.domain.migration.MigrationStagingService;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * District-level Historical Migration Cutover Workbench ({@code /district/migration/**}) for {@code V094}.
 *
 * <p>All endpoints are district-wide bulk ETL administration routes annotated with {@link NonStudentEndpoint},
 * gated on {@value MigrationModels#PERM_MIGRATION_CUTOVER}, carrying {@code Cache-Control: private, no-store}
 * and {@code Vary: Cookie}, and protected by Spring Security CSRF tokens on every {@code POST}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("District-level historical SIS migration cutover workbench, staging, commit, and rollback")
public class HistoricalMigrationController {

    private static final String EXTRA_CSS = "/css/historical_migration.css";
    private static final MediaType APPLICATION_JSON_UTF8 = new MediaType("application", "json", StandardCharsets.UTF_8);
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final MigrationStagingService stagingService;
    private final TenantPoolManager pools;

    public HistoricalMigrationController(MigrationStagingService stagingService, TenantPoolManager pools) {
        this.stagingService = Objects.requireNonNull(stagingService, "stagingService");
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    /** View projection of one historical migration domain for the hub domain catalog and upload selector. */
    public record DomainOption(
            String code,
            String displayName,
            String primaryTargetTable,
            boolean enabled) {}

    /** PII-free validation finding parsed from {@code dbo.migration_cutover_batches.summary_json}. */
    public record FindingView(
            int lineNumber,
            String severity,
            String code,
            String field,
            String message) {}

    /** Per-code suppressed finding count parsed from {@code summary_json}. */
    public record SuppressedFindingView(
            String severity,
            String code,
            int count) {}

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<Void> handleForbidden(SecurityException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    // ---- 1. Cutover Hub --------------------------------------------------------------------------------

    @GetMapping("/district/migration")
    @NonStudentEndpoint("District historical migration cutover hub listing domains and staged batches")
    public String cutoverHub(
            @RequestParam(name = "domain", required = false) String domainFilterRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        HistoricalDomain filter = parseOptionalDomain(domainFilterRaw);
        return renderHub(ctx, request, model, filter, noticeMessage(noticeCode), null);
    }

    // ---- 2. Stage & Dry-Run CSV Upload -----------------------------------------------------------------

    @PostMapping("/district/migration/stage")
    @NonStudentEndpoint("Stage and dry-run validate a historical SIS CSV cutover export")
    public Object stageUpload(
            @RequestParam(name = "domain") String domainRaw,
            @RequestParam(name = "file") MultipartFile file,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            HistoricalDomain domain = HistoricalDomain.findByCode(domainRaw)
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Select a recognized historical migration domain before uploading."));
            if (!stagingService.supportedDomains().contains(domain)) {
                throw new IllegalArgumentException(
                        "The selected domain (" + domain.code() + ") does not have an active ETL loader.");
            }
            if (file == null || file.isEmpty()) {
                throw new IllegalArgumentException("Choose a non-empty CSV file to stage.");
            }
            String fileName = safeFileName(file.getOriginalFilename(), domain);
            byte[] bytes = file.getBytes();
            StageBatchResult result = stagingService.stageBatch(ctx.ds(), ctx.actor(), domain, fileName, bytes);
            String notice = result.duplicateCommittedBatch() ? "duplicate_committed" : "staged";
            return seeOther("/district/migration/batches/" + result.batch().id() + "?notice=" + notice);
        } catch (IllegalArgumentException | IllegalStateException | IOException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderHub(ctx, request, model, null, null, ex.getMessage());
        }
    }

    // ---- 3. Batch Detail -------------------------------------------------------------------------------

    @GetMapping("/district/migration/batches/{id}")
    @NonStudentEndpoint("District historical migration batch detail, checksums, and PII-free findings")
    public String batchDetail(
            @PathVariable("id") long id,
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        CutoverBatchDetail detail = loadBatchOrNotFound(ctx, id);
        return renderBatchDetail(ctx, request, model, detail, noticeMessage(noticeCode), null);
    }

    // ---- 4. Atomic Commit ------------------------------------------------------------------------------

    @PostMapping("/district/migration/batches/{id}/commit")
    @NonStudentEndpoint("Atomically commit a validated historical migration cutover batch")
    public Object commitBatch(
            @PathVariable("id") long id,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        CutoverBatchDetail existing = loadBatchOrNotFound(ctx, id);
        try {
            CommitBatchResult result = stagingService.commitBatch(ctx.ds(), ctx.actor(), id);
            String notice = result.alreadyCommitted() ? "already_committed" : "committed";
            return seeOther("/district/migration/batches/" + result.batch().id() + "?notice=" + notice);
        } catch (IllegalStateException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderBatchDetail(ctx, request, model, existing, null, ex.getMessage());
        }
    }

    // ---- 5. Deterministic Rollback ---------------------------------------------------------------------

    @PostMapping("/district/migration/batches/{id}/rollback")
    @NonStudentEndpoint("Deterministically roll back a committed historical migration cutover batch")
    public Object rollbackBatch(
            @PathVariable("id") long id,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        CutoverBatchDetail existing = loadBatchOrNotFound(ctx, id);
        try {
            RollbackBatchResult result = stagingService.rollbackBatch(ctx.ds(), ctx.actor(), id);
            String notice = result.alreadyRolledBack() ? "already_rolled_back" : "rolled_back";
            return seeOther("/district/migration/batches/" + result.batch().id() + "?notice=" + notice);
        } catch (IllegalStateException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderBatchDetail(ctx, request, model, existing, null, ex.getMessage());
        }
    }

    // ---- 6. PII-Free Reconciliation JSON Download ------------------------------------------------------

    @GetMapping("/district/migration/batches/{id}/reconciliation.json")
    @NonStudentEndpoint("Download PII-free JSON reconciliation report for a historical migration batch")
    public ResponseEntity<byte[]> downloadReconciliationJson(
            @PathVariable("id") long id,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        String json;
        try {
            json = stagingService.exportReconciliationJson(ctx.ds(), ctx.actor(), id);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename("migration-batch-" + id + "-reconciliation.json", StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(APPLICATION_JSON_UTF8)
                .body(payload);
    }

    // ---- Formatting Helpers for JTE Templates ----------------------------------------------------------

    public static String formatBatchStatus(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.strip().toLowerCase(Locale.ROOT)) {
            case MigrationModels.STATUS_STAGED -> "Staged (Blocked)";
            case MigrationModels.STATUS_VALIDATED -> "Validated (Ready)";
            case MigrationModels.STATUS_COMMITTED -> "Committed";
            case MigrationModels.STATUS_ROLLED_BACK -> "Rolled Back";
            case MigrationModels.STATUS_FAILED -> "Failed";
            default -> status.strip();
        };
    }

    public static String statusChipClass(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.strip().toLowerCase(Locale.ROOT)) {
            case MigrationModels.STATUS_COMMITTED -> "b3c-chip--ok";
            case MigrationModels.STATUS_VALIDATED -> "b3c-chip--info";
            case MigrationModels.STATUS_ROLLED_BACK -> "b3c-chip--warn";
            case MigrationModels.STATUS_STAGED, MigrationModels.STATUS_FAILED -> "b3c-chip--alert";
            default -> "";
        };
    }

    public static String formatActionTaken(String action) {
        if (action == null || action.isBlank()) {
            return "Pending";
        }
        return switch (action.strip().toLowerCase(Locale.ROOT)) {
            case MigrationModels.ACTION_PENDING -> "Pending";
            case MigrationModels.ACTION_INSERTED -> "Inserted";
            case MigrationModels.ACTION_UPDATED -> "Updated";
            case MigrationModels.ACTION_SKIPPED -> "Skipped";
            case MigrationModels.ACTION_ROLLED_BACK -> "Rolled Back";
            default -> action.strip();
        };
    }

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    public static String shortDigest(String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            return "—";
        }
        String trimmed = sha256.strip();
        return trimmed.length() <= 12 ? trimmed : trimmed.substring(0, 12);
    }

    public static String domainCode(CutoverBatchSummary batch) {
        return batch == null || batch.domain() == null ? "" : batch.domain().code();
    }

    public static String domainDisplayName(CutoverBatchSummary batch) {
        return batch == null || batch.domain() == null ? "Unknown" : batch.domain().displayName();
    }

    public static String domainTargetTable(CutoverBatchSummary batch) {
        return batch == null || batch.domain() == null ? "—" : batch.domain().primaryTargetTable();
    }

    // ---- Private Rendering & Authorization -------------------------------------------------------------

    private String renderHub(
            Context ctx,
            HttpServletRequest request,
            Model model,
            HistoricalDomain domainFilter,
            String notice,
            String error) {
        Set<HistoricalDomain> supported = stagingService.supportedDomains();
        List<DomainOption> allDomains = Arrays.stream(HistoricalDomain.values())
                .sorted(Comparator.comparingInt(Enum::ordinal))
                .map(d -> new DomainOption(d.code(), d.displayName(), d.primaryTargetTable(), supported.contains(d)))
                .toList();
        List<DomainOption> enabledDomains = allDomains.stream().filter(DomainOption::enabled).toList();
        List<CutoverBatchSummary> recentBatches = stagingService.listBatches(ctx.ds(), ctx.actor(), domainFilter);

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/district/migration");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("allDomains", allDomains);
        model.addAttribute("enabledDomains", enabledDomains);
        model.addAttribute("selectedDomainFilter", domainFilter == null ? "" : domainFilter.code());
        model.addAttribute("recentBatches", recentBatches);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "migration/cutover_hub";
    }

    private String renderBatchDetail(
            Context ctx,
            HttpServletRequest request,
            Model model,
            CutoverBatchDetail detail,
            String notice,
            String error) {
        List<FindingView> findings = new ArrayList<>();
        List<SuppressedFindingView> suppressed = new ArrayList<>();
        parseSummaryFindings(detail.batch().summaryJson(), findings, suppressed);

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/district/migration/batches/" + detail.batch().id());
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("detail", detail);
        model.addAttribute("findings", List.copyOf(findings));
        model.addAttribute("suppressedFindings", List.copyOf(suppressed));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "migration/cutover_batch";
    }

    private static void parseSummaryFindings(
            String summaryJson,
            List<FindingView> findingsOut,
            List<SuppressedFindingView> suppressedOut) {
        if (summaryJson == null || summaryJson.isBlank()) {
            return;
        }
        try {
            JsonNode root = JSON.readTree(summaryJson);
            JsonNode findingsNode = root.path("findings");
            if (findingsNode.isArray()) {
                for (JsonNode item : findingsNode) {
                    findingsOut.add(new FindingView(
                            item.path("lineNumber").asInt(1),
                            item.path("severity").asString("ERROR"),
                            item.path("code").asString(""),
                            item.path("field").asString(""),
                            item.path("message").asString("")));
                }
            }
            JsonNode suppressedNode = root.path("suppressedFindings");
            if (suppressedNode.isArray()) {
                for (JsonNode item : suppressedNode) {
                    suppressedOut.add(new SuppressedFindingView(
                            item.path("severity").asString("ERROR"),
                            item.path("code").asString(""),
                            item.path("count").asInt(0)));
                }
            }
        } catch (RuntimeException ignored) {
            // Keep batch detail view resilient even if summary JSON omits optional arrays.
        }
    }

    private CutoverBatchDetail loadBatchOrNotFound(Context ctx, long batchId) {
        try {
            return stagingService.getBatchDetail(ctx.ds(), ctx.actor(), batchId);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    private Context authorize(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED, "Sign in to access historical migration cutover.");
        }
        long actor = id.longValue();
        DataSource ds = pools.primaryFor(tenant);
        if (!stagingService.hasMigrationCutoverAccess(ds, actor)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Requires " + MigrationModels.PERM_MIGRATION_CUTOVER + " permission.");
        }
        return new Context(tenant, ds, actor);
    }

    private static HistoricalDomain parseOptionalDomain(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return HistoricalDomain.findByCode(raw).orElse(null);
    }

    private static String safeFileName(String original, HistoricalDomain domain) {
        if (original == null || original.isBlank()) {
            return domain.code() + ".csv";
        }
        String cleaned = original.replace('\\', '/');
        int slash = cleaned.lastIndexOf('/');
        if (slash >= 0) {
            cleaned = cleaned.substring(slash + 1);
        }
        cleaned = cleaned.strip();
        return cleaned.isEmpty() ? domain.code() + ".csv" : cleaned;
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Vary", "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static String noticeMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.strip()) {
            case "staged" -> "CSV staged and dry-run validated. Review the checksums and validation findings below before committing.";
            case "duplicate_committed" -> "An identical CSV export (matching SHA-256) was already committed for this domain. Showing the existing committed batch.";
            case "committed" -> "Batch committed atomically with rollback ledger keys recorded.";
            case "already_committed" -> "This batch was already committed; no duplicate records were written.";
            case "rolled_back" -> "Batch rolled back deterministically in reverse applied order.";
            case "already_rolled_back" -> "This batch was already rolled back.";
            default -> null;
        };
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
