package org.hydrogen.web.cepi;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiAccessDeniedException;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiDashboardSnapshot;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiXmlDownload;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CollectionRunDetail;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CreateSection25eClaimRequest;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.EemEntityView;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.Section25eClaimView;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.UicImportResult;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.UicQueueItemView;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.UpsertEemEntityRequest;
import org.hydrogen.domain.cepi.CepiWorkbenchService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Web controller for the Michigan CEPI State Reporting Workbench ({@code /state-reporting/cepi/**}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/state-reporting/cepi")
@AuditsStudentAccess(action = "cepi_state_reporting")
public class CepiWorkbenchController {

    private static final String EXTRA_CSS = "/css/cepi_workbench.css";
    private static final ZoneId MICHIGAN_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);
    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);
    private static final MediaType APPLICATION_XML_UTF8 =
            MediaType.parseMediaType("application/xml; charset=utf-8");
    private static final MediaType TEXT_CSV_UTF8 =
            MediaType.parseMediaType("text/csv; charset=utf-8");

    public record StudentPickerOption(
            long studentId,
            long schoolId,
            String displayName,
            String localId,
            String gradeLevel) {}

    public record SchoolOption(long id, String name, String stateSchoolCode) {}

    private final CepiWorkbenchService cepiService;
    private final TenantPoolManager pools;
    private final StudentScopeService studentScopes;

    public CepiWorkbenchController(
            CepiWorkbenchService cepiService,
            TenantPoolManager pools,
            StudentScopeService studentScopes) {
        this.cepiService = Objects.requireNonNull(cepiService, "cepiService");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.studentScopes = Objects.requireNonNull(studentScopes, "studentScopes");
    }

    @ExceptionHandler(CepiAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(CepiAccessDeniedException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    // ---- 1. Collections & XML --------------------------------------------------------------------------

    @GetMapping("")
    public String index(
            @RequestParam(name = "runId", required = false) Long runId,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        CepiDashboardSnapshot snapshot = cepiService.loadDashboard(ctx.ds(), ctx.actor(), runId);
        populateCommon(
                ctx,
                request,
                model,
                "/state-reporting/cepi",
                snapshot,
                noticeMessage(noticeCode, null, null, null),
                sanitizeError(errorParam));
        return "cepi/index";
    }

    @PostMapping("/runs")
    public View generateRun(
            @RequestParam(name = "collectionType", defaultValue = "") String collectionType,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            CollectionRunDetail created = cepiService.generateAndValidateRun(
                    ctx.ds(), ctx.actor(), collectionType, blankToNull(notes));
            long runId = created.run().id();
            return seeOther("/state-reporting/cepi?runId=" + runId + "&notice=run_generated");
        } catch (CepiAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/state-reporting/cepi?error=" + urlEncode(ex.getMessage()));
        }
    }

    @PostMapping("/runs/{runId}/issues/{issueId}/resolve")
    public View resolveIssue(
            @PathVariable("runId") long runId,
            @PathVariable("issueId") long issueId,
            @RequestParam(name = "reason", defaultValue = "") String reason,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            String effectiveReason = (reason == null || reason.isBlank())
                    ? "Verified in district SIS record"
                    : reason.trim();
            cepiService.resolveIssue(ctx.ds(), ctx.actor(), runId, issueId, effectiveReason);
            return seeOther("/state-reporting/cepi?runId=" + runId + "&notice=issue_resolved");
        } catch (CepiAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/state-reporting/cepi?runId=" + runId + "&error=" + urlEncode(ex.getMessage()));
        }
    }

    @PostMapping("/runs/{runId}/certify")
    public View certifyRun(
            @PathVariable("runId") long runId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            cepiService.certifyRun(ctx.ds(), ctx.actor(), runId);
            return seeOther("/state-reporting/cepi?runId=" + runId + "&notice=run_certified");
        } catch (CepiAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/state-reporting/cepi?runId=" + runId + "&error=" + urlEncode(ex.getMessage()));
        }
    }

    @GetMapping("/runs/{runId}/xml")
    public ResponseEntity<byte[]> downloadXml(
            @PathVariable("runId") long runId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            if (!cepiService.hasXmlExportAccess(ctx.ds(), ctx.actor())) {
                throw new CepiAccessDeniedException("You do not have permission to export CEPI submission XML.");
            }
            CepiXmlDownload xml = cepiService.downloadRunXml(ctx.ds(), ctx.actor(), runId);
            byte[] bytes = (xml.xmlContent() == null ? "" : xml.xmlContent()).getBytes(StandardCharsets.UTF_8);
            String filename = sanitizeFilename(xml.fileName(), "cepi-run-" + runId + ".xml");
            ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            ContentDisposition.attachment()
                                    .filename(filename, StandardCharsets.UTF_8)
                                    .build()
                                    .toString())
                    .header("X-CEPI-XML-Verified", String.valueOf(xml.verified()))
                    .contentType(APPLICATION_XML_UTF8)
                    .contentLength(bytes.length);
            if (xml.sha256Hex() != null && !xml.sha256Hex().isBlank()) {
                builder.header("X-Content-SHA256", xml.sha256Hex().trim());
            }
            return builder.body(bytes);
        } catch (CepiAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    // ---- 2. UIC Resolution -----------------------------------------------------------------------------

    @GetMapping("/uic")
    public String uicQueue(
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "added", required = false) Integer added,
            @RequestParam(name = "matched", required = false) Integer matched,
            @RequestParam(name = "skipped", required = false) Integer skipped,
            @RequestParam(name = "errors", required = false) Integer errors,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        CepiDashboardSnapshot snapshot = cepiService.loadDashboard(ctx.ds(), ctx.actor(), null);
        List<UicQueueItemView> queue = cepiService.listUicQueue(ctx.ds(), ctx.actor());
        populateCommon(
                ctx,
                request,
                model,
                "/state-reporting/cepi/uic",
                snapshot,
                noticeMessage(noticeCode, added != null ? added : matched, skipped, errors),
                sanitizeError(errorParam));
        model.addAttribute("queue", queue);
        return "cepi/uic";
    }

    @PostMapping("/uic/scan")
    public View scanMissingUics(
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            int added = cepiService.scanMissingUicsIntoQueue(ctx.ds(), ctx.actor());
            return seeOther("/state-reporting/cepi/uic?notice=uic_scanned&added=" + added);
        } catch (CepiAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/state-reporting/cepi/uic?error=" + urlEncode(ex.getMessage()));
        }
    }

    @GetMapping("/uic/export.csv")
    public ResponseEntity<byte[]> exportUicCsv(
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        byte[] raw = cepiService.exportUicRequestCsv(ctx.ds(), ctx.actor());
        byte[] bytes = raw == null ? new byte[0] : raw;
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename("cepi-uic-request.csv", StandardCharsets.UTF_8)
                                .build()
                                .toString())
                .contentType(TEXT_CSV_UTF8)
                .contentLength(bytes.length)
                .body(bytes);
    }

    @PostMapping("/uic/import")
    public View importMatchedUics(
            @RequestParam(name = "csvFile", required = false) MultipartFile csvFile,
            @RequestParam(name = "csvText", required = false) String csvText,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            String csvContent = resolveCsvInput(csvFile, csvText);
            if (csvContent.isBlank()) {
                throw new IllegalArgumentException("Upload a matched UIC CSV file or paste CSV rows before importing.");
            }
            UicImportResult result = cepiService.importMatchedUicsCsv(ctx.ds(), ctx.actor(), csvContent);
            return seeOther("/state-reporting/cepi/uic?notice=uic_imported&matched="
                    + result.matchedCount()
                    + "&skipped=" + result.skippedCount()
                    + "&errors=" + result.errorCount());
        } catch (CepiAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/state-reporting/cepi/uic?error=" + urlEncode(ex.getMessage()));
        }
    }

    // ---- 3. Section 25e Mid-Year Transfer Claims -------------------------------------------------------

    @GetMapping("/section-25e")
    public String section25e(
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        CepiDashboardSnapshot snapshot = cepiService.loadDashboard(ctx.ds(), ctx.actor(), null);
        List<Section25eClaimView> claims = cepiService.listSection25eClaims(ctx.ds(), ctx.actor());
        List<StudentPickerOption> students = loadActiveStudentsForPicker(ctx.ds(), ctx.actor());
        populateCommon(
                ctx,
                request,
                model,
                "/state-reporting/cepi/section-25e",
                snapshot,
                noticeMessage(noticeCode, null, null, null),
                sanitizeError(errorParam));
        model.addAttribute("claims", claims);
        model.addAttribute("students", students);
        return "cepi/section25e";
    }

    @PostMapping("/section-25e")
    public View createSection25eClaim(
            @RequestParam(name = "studentId", defaultValue = "") String studentIdRaw,
            @RequestParam(name = "priorDistrictCode", defaultValue = "") String priorDistrictCode,
            @RequestParam(name = "priorDistrictName", required = false) String priorDistrictName,
            @RequestParam(name = "enrollmentDate", defaultValue = "") String enrollmentDateRaw,
            @RequestParam(name = "claimedFte", defaultValue = "1.00") String claimedFteRaw,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            long studentId = parseRequiredId(studentIdRaw, "Student");
            LocalDate enrollmentDate = parseRequiredDate(enrollmentDateRaw, "Enrollment date");
            BigDecimal claimedFte = parseRequiredFte(claimedFteRaw);
            cepiService.createSection25eClaim(
                    ctx.ds(),
                    ctx.actor(),
                    new CreateSection25eClaimRequest(
                            studentId,
                            priorDistrictCode.trim(),
                            blankToNull(priorDistrictName),
                            enrollmentDate,
                            claimedFte,
                            blankToNull(notes)));
            return seeOther("/state-reporting/cepi/section-25e?notice=sec25e_created");
        } catch (CepiAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/state-reporting/cepi/section-25e?error=" + urlEncode(ex.getMessage()));
        }
    }

    @PostMapping("/section-25e/{claimId}/status")
    public View updateSection25eStatus(
            @PathVariable("claimId") long claimId,
            @RequestParam(name = "status", defaultValue = "") String status,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            cepiService.updateSection25eStatus(
                    ctx.ds(), ctx.actor(), claimId, status.trim(), blankToNull(notes));
            return seeOther("/state-reporting/cepi/section-25e?notice=sec25e_updated");
        } catch (CepiAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/state-reporting/cepi/section-25e?error=" + urlEncode(ex.getMessage()));
        }
    }

    // ---- 4. Educational Entity Master (EEM) Catalog ----------------------------------------------------

    @GetMapping("/eem")
    public String eemCatalog(
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "synced", required = false) Integer synced,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        CepiDashboardSnapshot snapshot = cepiService.loadDashboard(ctx.ds(), ctx.actor(), null);
        List<EemEntityView> entities = cepiService.listEemEntities(ctx.ds(), ctx.actor());
        List<SchoolOption> schools = loadSchools(ctx.ds());
        populateCommon(
                ctx,
                request,
                model,
                "/state-reporting/cepi/eem",
                snapshot,
                noticeMessage(noticeCode, synced, null, null),
                sanitizeError(errorParam));
        model.addAttribute("entities", entities);
        model.addAttribute("schools", schools);
        return "cepi/eem";
    }

    @PostMapping("/eem")
    public View upsertEemEntity(
            @RequestParam(name = "entityCode", defaultValue = "") String entityCode,
            @RequestParam(name = "entityName", defaultValue = "") String entityName,
            @RequestParam(name = "entityType", defaultValue = "school_building") String entityType,
            @RequestParam(name = "parentDistrictCode", required = false) String parentDistrictCode,
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "gradeRange", required = false) String gradeRange,
            @RequestParam(name = "active", defaultValue = "false") boolean active,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            Long schoolId = parseOptionalId(schoolIdRaw, "Linked school");
            cepiService.upsertEemEntity(
                    ctx.ds(),
                    ctx.actor(),
                    new UpsertEemEntityRequest(
                            entityCode.trim(),
                            entityName.trim(),
                            entityType.trim(),
                            blankToNull(parentDistrictCode),
                            schoolId,
                            blankToNull(gradeRange),
                            active));
            return seeOther("/state-reporting/cepi/eem?notice=eem_saved");
        } catch (CepiAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/state-reporting/cepi/eem?error=" + urlEncode(ex.getMessage()));
        }
    }

    @PostMapping("/eem/sync-schools")
    public View syncEemSchools(
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            int synced = cepiService.syncEemEntitiesFromSchools(ctx.ds(), ctx.actor());
            return seeOther("/state-reporting/cepi/eem?notice=eem_synced&synced=" + synced);
        } catch (CepiAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/state-reporting/cepi/eem?error=" + urlEncode(ex.getMessage()));
        }
    }

    // ---- Template Formatting Helpers -------------------------------------------------------------------

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(MICHIGAN_ZONE));
    }

    public static String formatDate(LocalDate date) {
        if (date == null) {
            return "—";
        }
        return DATE_FMT.format(date);
    }

    public static String formatFte(BigDecimal fte) {
        if (fte == null) {
            return "0.00";
        }
        return fte.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    public static String shortSha256(String sha256Hex) {
        if (sha256Hex == null || sha256Hex.isBlank()) {
            return "Pending";
        }
        String clean = sha256Hex.trim();
        return clean.length() > 16 ? clean.substring(0, 16) + "…" : clean;
    }

    public static String formatStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "draft" -> "Draft";
            case "validated", "ready", "clean" -> "Validated";
            case "exported" -> "Exported";
            case "has_errors", "errors", "failed" -> "Has Errors";
            case "certified" -> "Certified";
            case "submitted" -> "Submitted";
            case "pending_request" -> "Pending Request";
            case "pending", "open", "queued" -> "Pending";
            case "requested" -> "Requested";
            case "matched", "resolved" -> "Matched";
            case "approved" -> "Approved";
            case "denied" -> "Denied";
            case "withdrawn" -> "Withdrawn";
            default -> status.trim();
        };
    }

    public static String formatEntityType(String entityType) {
        if (entityType == null || entityType.isBlank()) {
            return "Entity";
        }
        return switch (entityType.trim().toLowerCase(Locale.ROOT)) {
            case "lea_district", "district", "lea" -> "District (LEA)";
            case "psa_district", "psa" -> "Public School Academy (PSA)";
            case "school_building", "school", "building" -> "School Building";
            case "isd", "esa" -> "ISD / ESA";
            case "program", "center" -> "Program / Center";
            default -> entityType.trim();
        };
    }

    public static String safeFixHref(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || !trimmed.startsWith("/") || trimmed.startsWith("//")) {
            return null;
        }
        return trimmed;
    }

    public static String schoolContextLabel(CepiDashboardSnapshot snapshot) {
        StringBuilder sb = new StringBuilder();
        if (snapshot.currentSchoolYearName() != null && !snapshot.currentSchoolYearName().isBlank()) {
            sb.append("SY ").append(snapshot.currentSchoolYearName().trim());
        } else {
            sb.append("Michigan CEPI");
        }
        if (snapshot.districtEemCode() != null && !snapshot.districtEemCode().isBlank()) {
            sb.append(" · EEM ").append(snapshot.districtEemCode().trim());
        }
        return sb.toString();
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private void populateCommon(
            Context ctx,
            HttpServletRequest request,
            Model model,
            String currentPath,
            CepiDashboardSnapshot snapshot,
            String notice,
            String error) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", currentPath);
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("snapshot", snapshot);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
    }

    private Context resolveContext(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to access CEPI state reporting.");
        }
        long actor = id.longValue();
        DataSource ds = pools.primaryFor(tenant);
        return new Context(tenant, ds, actor);
    }

    private List<StudentPickerOption> loadActiveStudentsForPicker(DataSource ds, long actor) {
        ScopeFilter filter = studentScopes.viewFilter(ds, actor);
        if (filter.isNone()) {
            return List.of();
        }
        String sql = "SELECT TOP (500) s.id, s.school_id, s.sis_id, s.first_name, s.last_name, "
                + "s.preferred_first_name, s.grade_level "
                + "FROM dbo.students s "
                + "WHERE s.status = N'active' AND " + filter.sql() + " "
                + "ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC";
        return JdbcClient.create(ds)
                .sql(sql)
                .params(filter.params())
                .query((rs, rowNum) -> {
                    String preferred = rs.getString("preferred_first_name");
                    String first = rs.getString("first_name");
                    String last = rs.getString("last_name");
                    String effectiveFirst = (preferred != null && !preferred.isBlank()) ? preferred.trim() : first.trim();
                    String display = last.trim() + ", " + effectiveFirst;
                    return new StudentPickerOption(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            display,
                            rs.getString("sis_id"),
                            rs.getString("grade_level"));
                })
                .list();
    }

    private List<SchoolOption> loadSchools(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT id, name, state_school_code FROM dbo.schools ORDER BY name ASC, id ASC")
                .query((rs, rowNum) -> new SchoolOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("state_school_code")))
                .list();
    }

    private static String resolveCsvInput(MultipartFile file, String text) {
        if (file != null && !file.isEmpty()) {
            try {
                return new String(file.getBytes(), StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new IllegalArgumentException("Could not read the uploaded UIC CSV file.", ex);
            }
        }
        return text == null ? "" : text;
    }

    private static long parseRequiredId(String raw, String fieldLabel) {
        Long val = parseOptionalId(raw, fieldLabel);
        if (val == null) {
            throw new IllegalArgumentException(fieldLabel + " is required.");
        }
        return val;
    }

    private static Long parseOptionalId(String raw, String fieldLabel) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long val = Long.parseLong(raw.trim());
            if (val <= 0) {
                throw new IllegalArgumentException(fieldLabel + " must be a positive identifier.");
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(fieldLabel + " is invalid.");
        }
    }

    private static LocalDate parseRequiredDate(String raw, String fieldLabel) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(fieldLabel + " is required.");
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(fieldLabel + " must use YYYY-MM-DD format.");
        }
    }

    private static BigDecimal parseRequiredFte(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Claimed FTE is required.");
        }
        try {
            BigDecimal val = new BigDecimal(raw.trim());
            if (val.compareTo(BigDecimal.ZERO) <= 0 || val.compareTo(BigDecimal.ONE) > 0) {
                throw new IllegalArgumentException("Claimed FTE must be greater than 0.00 and at most 1.00.");
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Claimed FTE must be a valid decimal between 0.01 and 1.00.");
        }
    }

    private static String sanitizeFilename(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String cleaned = raw.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.isBlank() ? fallback : cleaned;
    }

    private static String sanitizeError(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > 300 ? trimmed.substring(0, 300) : trimmed;
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String urlEncode(String value) {
        String safe = (value == null || value.isBlank()) ? "Action could not be completed." : value.trim();
        if (safe.length() > 280) {
            safe = safe.substring(0, 280);
        }
        return URLEncoder.encode(safe, StandardCharsets.UTF_8);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static String noticeMessage(String code, Integer primaryCount, Integer skipped, Integer errors) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "run_generated" -> "CEPI collection generated, validated, and fingerprinted.";
            case "issue_resolved" -> "Validation finding marked resolved and recorded in the audit trail.";
            case "run_certified" -> "CEPI submission run certified and locked for state upload.";
            case "uic_scanned" -> primaryCount != null
                    ? "Scanned active students for missing UICs (" + primaryCount + " queued)."
                    : "Scanned active students for missing UICs and updated the resolution queue.";
            case "uic_imported" -> {
                int m = primaryCount != null ? primaryCount : 0;
                int s = skipped != null ? skipped : 0;
                int e = errors != null ? errors : 0;
                yield "Imported matched UICs: " + m + " matched, " + s + " skipped, " + e + " errors.";
            }
            case "sec25e_created" -> "Section 25e mid-year transfer claim created.";
            case "sec25e_updated" -> "Section 25e claim status updated.";
            case "eem_saved" -> "Educational Entity Master (EEM) entity saved.";
            case "eem_synced" -> primaryCount != null
                    ? "Synced " + primaryCount + " district and school building entries into the EEM entity catalog."
                    : "Synced district and school buildings into the EEM entity catalog.";
            default -> null;
        };
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
