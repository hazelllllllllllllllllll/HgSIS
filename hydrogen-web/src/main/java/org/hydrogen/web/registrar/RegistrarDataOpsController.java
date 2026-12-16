package org.hydrogen.web.registrar;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.registrar.PspaPhotoImportService;
import org.hydrogen.domain.registrar.RegistrarDataOpsAccessDeniedException;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.PspaImportBatchRow;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.PspaImportResult;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.ResidencyAddress;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.ResidencyQueueDashboard;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergeDashboard;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergePreview;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergeResult;
import org.hydrogen.domain.registrar.ResidencyChangeService;
import org.hydrogen.domain.registrar.StudentMergeService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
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
 * Web controller for Wave B Registrar Data Operations:
 * <ul>
 *   <li>{@code GET /registrar/merge} &amp; {@code POST /registrar/merge/execute} — Duplicate Student Merge workbench</li>
 *   <li>{@code GET /registrar/photos} &amp; {@code POST /registrar/photos/import} — Lifetouch PSPA Bulk Photo Import</li>
 *   <li>{@code GET /registrar/residency-requests} &amp; approve/deny actions — Residency &amp; Address Change Queue</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/registrar")
@AuditsStudentAccess(action = "registrar_data_ops")
public class RegistrarDataOpsController {

    private static final String EXTRA_CSS = "/css/registrar_lifecycle.css";
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);

    /** Scoped student option rendered inside {@code [data-student-picker]} dropdowns. */
    public record StudentPickerOption(
            long studentId,
            long schoolId,
            String displayName,
            String localId,
            String gradeLevel) {}

    /** Selectable school row for the residency request filter bar. */
    public record SchoolOption(long id, String name) {}

    private final StudentMergeService studentMergeService;
    private final PspaPhotoImportService pspaPhotoImportService;
    private final ResidencyChangeService residencyChangeService;
    private final TenantPoolManager pools;
    private final StudentScopeService studentScopes;

    @Autowired
    public RegistrarDataOpsController(
            StudentMergeService studentMergeService,
            PspaPhotoImportService pspaPhotoImportService,
            ResidencyChangeService residencyChangeService,
            TenantPoolManager pools,
            StudentScopeService studentScopes) {
        this.studentMergeService = Objects.requireNonNull(studentMergeService, "studentMergeService");
        this.pspaPhotoImportService = Objects.requireNonNull(pspaPhotoImportService, "pspaPhotoImportService");
        this.residencyChangeService = Objects.requireNonNull(residencyChangeService, "residencyChangeService");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.studentScopes = Objects.requireNonNull(studentScopes, "studentScopes");
    }

    @ExceptionHandler(RegistrarDataOpsAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(RegistrarDataOpsAccessDeniedException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }

    // ---- 1. Duplicate Student Merge ---------------------------------------------------------------------

    @GetMapping("/merge")
    public String mergeDashboard(
            @RequestParam(name = "survivorId", required = false) String survivorIdRaw,
            @RequestParam(name = "retiredId", required = false) String retiredIdRaw,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        StudentMergeDashboard dashboard = studentMergeService.loadDashboard(ctx.ds(), ctx.actor());
        List<StudentPickerOption> studentOptions = loadActiveStudentsForPicker(ctx.ds(), ctx.actor());

        Long survivorId = parsePositiveLongOrNull(survivorIdRaw);
        Long retiredId = parsePositiveLongOrNull(retiredIdRaw);
        StudentMergePreview preview = null;
        String resolvedError = sanitizeMessage(error);
        if (survivorId != null && retiredId != null) {
            try {
                preview = studentMergeService.previewMerge(ctx.ds(), ctx.actor(), survivorId, retiredId);
            } catch (RegistrarDataOpsAccessDeniedException denied) {
                throw denied;
            } catch (IllegalArgumentException | IllegalStateException ex) {
                resolvedError = sanitizeMessage(ex.getMessage());
            }
        }

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Merge Duplicates");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/registrar/merge");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("studentOptions", studentOptions);
        model.addAttribute("survivorId", survivorId);
        model.addAttribute("retiredId", retiredId);
        model.addAttribute("preview", preview);
        model.addAttribute("notice", sanitizeMessage(notice));
        model.addAttribute("error", resolvedError);
        return "registrar/merge";
    }

    @PostMapping("/merge/execute")
    public View executeMerge(
            @RequestParam(name = "survivorStudentId") long survivorStudentId,
            @RequestParam(name = "retiredStudentId") long retiredStudentId,
            @RequestParam(name = "reason", required = false) String reason,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            StudentMergeResult result = studentMergeService.executeMerge(
                    ctx.ds(), ctx.actor(), survivorStudentId, retiredStudentId, clean(reason));
            String msg = "Merged duplicate record #" + result.retiredStudentId()
                    + " into survivor #" + result.survivorStudentId()
                    + " (" + result.totalRowsMoved() + " linked rows reassigned).";
            return seeOther("/registrar/merge?notice=" + urlEncode(msg));
        } catch (RegistrarDataOpsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/registrar/merge?survivorId=" + survivorStudentId
                    + "&retiredId=" + retiredStudentId
                    + "&error=" + urlEncode(ex.getMessage()));
        }
    }

    // ---- 2. Lifetouch PSPA Bulk Student Photos ----------------------------------------------------------

    @GetMapping("/photos")
    public String photosIndex(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        List<PspaImportBatchRow> batches = pspaPhotoImportService.listRecentBatches(ctx.ds(), ctx.actor());

        populatePhotosModel(ctx, request, model, batches, null, false, sanitizeMessage(notice), sanitizeMessage(error));
        return "registrar/photos";
    }

    @PostMapping("/photos/import")
    public String importPhotos(
            @RequestParam(name = "file", required = false) MultipartFile file,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        // Always enforce permission gate via service before inspecting upload payload.
        List<PspaImportBatchRow> initialBatches = pspaPhotoImportService.listRecentBatches(ctx.ds(), ctx.actor());

        if (file == null || file.isEmpty()) {
            populatePhotosModel(
                    ctx,
                    request,
                    model,
                    initialBatches,
                    null,
                    dryRun,
                    null,
                    "Select a Lifetouch PSPA ZIP archive before uploading.");
            return "registrar/photos";
        }

        String originalName = clean(file.getOriginalFilename());
        String fileName = originalName != null ? originalName : "pspa-portraits.zip";
        try {
            byte[] zipBytes = file.getBytes();
            PspaImportResult result = pspaPhotoImportService.importPspaZip(
                    ctx.ds(), ctx.actor(), fileName, zipBytes, dryRun);
            List<PspaImportBatchRow> updatedBatches = pspaPhotoImportService.listRecentBatches(ctx.ds(), ctx.actor());
            String toast = dryRun
                    ? "Dry-run preview complete for " + result.fileName() + ": "
                            + result.matchedRows() + " of " + result.totalRows()
                            + " portraits matched (" + result.unmatchedRows() + " unmatched)."
                    : "Imported " + result.importedRows() + " student portraits from " + result.fileName()
                            + " (" + result.matchedRows() + " matched, " + result.unmatchedRows() + " unmatched).";
            populatePhotosModel(ctx, request, model, updatedBatches, result, dryRun, toast, null);
            return "registrar/photos";
        } catch (RegistrarDataOpsAccessDeniedException denied) {
            throw denied;
        } catch (IOException ioEx) {
            populatePhotosModel(
                    ctx,
                    request,
                    model,
                    initialBatches,
                    null,
                    dryRun,
                    null,
                    "Unable to read the uploaded ZIP file.");
            return "registrar/photos";
        } catch (IllegalArgumentException | IllegalStateException ex) {
            populatePhotosModel(
                    ctx,
                    request,
                    model,
                    initialBatches,
                    null,
                    dryRun,
                    null,
                    sanitizeMessage(ex.getMessage()));
            return "registrar/photos";
        }
    }

    // ---- 3. Residency & Home Address Change Queue -------------------------------------------------------

    @GetMapping("/residency-requests")
    public String residencyQueue(
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "reviewId", required = false) String reviewIdRaw,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        String cleanStatus = clean(status);
        Long schoolId = parsePositiveLongOrNull(schoolIdRaw);
        Long reviewId = parsePositiveLongOrNull(reviewIdRaw);

        ResidencyQueueDashboard dashboard = residencyChangeService.loadQueue(
                ctx.ds(), ctx.actor(), cleanStatus, schoolId);
        List<SchoolOption> schools = loadActiveSchools(ctx.ds());

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Address Requests");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/registrar/residency-requests");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("schools", schools);
        model.addAttribute("statusFilter", cleanStatus == null ? "" : cleanStatus);
        model.addAttribute("schoolIdFilter", schoolId);
        model.addAttribute("reviewId", reviewId);
        model.addAttribute("notice", sanitizeMessage(notice));
        model.addAttribute("error", sanitizeMessage(error));
        return "registrar/residency";
    }

    @PostMapping("/residency-requests/{requestId}/approve")
    public View approveResidencyRequest(
            @PathVariable("requestId") long requestId,
            @RequestParam(name = "applyToSiblings", defaultValue = "false") boolean applyToSiblings,
            @RequestParam(name = "notifyTransportation", defaultValue = "false") boolean notifyTransportation,
            @RequestParam(name = "reviewNote", required = false) String reviewNote,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            residencyChangeService.approveRequest(
                    ctx.ds(), ctx.actor(), requestId, applyToSiblings, notifyTransportation, clean(reviewNote));
            String msg = "Address request #" + requestId + " approved and household record updated.";
            return seeOther("/registrar/residency-requests?notice=" + urlEncode(msg));
        } catch (RegistrarDataOpsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/registrar/residency-requests?reviewId=" + requestId
                    + "&error=" + urlEncode(ex.getMessage()));
        }
    }

    @PostMapping("/residency-requests/{requestId}/deny")
    public View denyResidencyRequest(
            @PathVariable("requestId") long requestId,
            @RequestParam(name = "reviewNote", required = false) String reviewNote,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            residencyChangeService.denyRequest(ctx.ds(), ctx.actor(), requestId, clean(reviewNote));
            String msg = "Address request #" + requestId + " marked denied.";
            return seeOther("/registrar/residency-requests?notice=" + urlEncode(msg));
        } catch (RegistrarDataOpsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/registrar/residency-requests?reviewId=" + requestId
                    + "&error=" + urlEncode(ex.getMessage()));
        }
    }

    // ---- Template formatting helpers --------------------------------------------------------------------

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    public static String formatAddress(ResidencyAddress address) {
        if (address == null || address.streetLine1() == null || address.streetLine1().isBlank()) {
            return "Not on file";
        }
        StringBuilder sb = new StringBuilder(address.streetLine1().trim());
        if (address.streetLine2() != null && !address.streetLine2().isBlank()) {
            sb.append(", ").append(address.streetLine2().trim());
        }
        if (address.city() != null && !address.city().isBlank()) {
            sb.append(", ").append(address.city().trim());
        }
        if (address.stateCode() != null && !address.stateCode().isBlank()) {
            sb.append(", ").append(address.stateCode().trim());
        }
        if (address.postalCode() != null && !address.postalCode().isBlank()) {
            sb.append(" ").append(address.postalCode().trim());
        }
        return sb.toString();
    }

    public static String formatTableLabel(String tableName) {
        if (tableName == null || tableName.isBlank()) {
            return "Records";
        }
        String cleaned = tableName.trim();
        if (cleaned.startsWith("dbo.")) {
            cleaned = cleaned.substring(4);
        }
        String[] parts = cleaned.split("_");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(Character.toUpperCase(part.charAt(0)))
                    .append(part.substring(1).toLowerCase(Locale.ROOT));
        }
        return sb.isEmpty() ? cleaned : sb.toString();
    }

    public static String statusChipClass(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "approved", "imported", "committed", "matched", "completed" -> "b3c-chip--ok";
            case "pending", "dry_run", "preview", "queued" -> "b3c-chip--warn";
            case "denied", "unmatched", "error", "failed", "rejected" -> "b3c-chip--alert";
            default -> "b3c-chip--info";
        };
    }

    public static String statusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "pending" -> "Pending Review";
            case "approved" -> "Approved";
            case "denied" -> "Denied";
            case "matched" -> "Matched";
            case "imported" -> "Imported";
            case "unmatched" -> "Unmatched";
            case "dry_run" -> "Dry Run";
            case "committed", "completed" -> "Committed";
            case "error", "failed" -> "Error";
            default -> formatTableLabel(status);
        };
    }

    // ---- Internal helpers -------------------------------------------------------------------------------

    private void populatePhotosModel(
            Context ctx,
            HttpServletRequest request,
            Model model,
            List<PspaImportBatchRow> batches,
            PspaImportResult lastResult,
            boolean lastDryRun,
            String notice,
            String error) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Bulk Student Photos");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/registrar/photos");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("batches", batches);
        model.addAttribute("lastResult", lastResult);
        model.addAttribute("lastDryRun", lastDryRun);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
    }

    private Context resolveContext(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to access registrar operations.");
        }
        DataSource ds = pools.primaryFor(tenant);
        return new Context(tenant, ds, id.longValue());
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

    private static List<SchoolOption> loadActiveSchools(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT id, name FROM dbo.schools WHERE active = 1 ORDER BY name ASC, id ASC")
                .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("name")))
                .list();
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

    private static Long parsePositiveLongOrNull(String raw) {
        String s = clean(raw);
        if (s == null) {
            return null;
        }
        try {
            long val = Long.parseLong(s);
            return val > 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String sanitizeMessage(String raw) {
        String s = clean(raw);
        if (s == null) {
            return null;
        }
        return s.length() > 300 ? s.substring(0, 300) : s;
    }

    private static String urlEncode(String value) {
        String safe = sanitizeMessage(value);
        if (safe == null) {
            safe = "Action could not be completed.";
        }
        return URLEncoder.encode(safe, StandardCharsets.UTF_8);
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
