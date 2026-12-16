package org.hydrogen.web.printing;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.printing.PrintStudioModels.LetterTemplateRow;
import org.hydrogen.domain.printing.PrintStudioModels.PrintStudioSnapshot;
import org.hydrogen.domain.printing.PrintStudioModels.SaveLetterTemplateCommand;
import org.hydrogen.domain.printing.PrintStudioModels.StudioFilter;
import org.hydrogen.domain.printing.PrintStudioService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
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
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Print Studio web controller for CR80 Student Photo ID Badges, Avery 5160/5163 Mailing &amp;
 * Folder Labels, and Batch #10 Envelope Mail-Merge Letters ({@code /printing/{badges,labels,letters}}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/printing")
@AuditsStudentAccess(action = "print_studio")
public class PrintStudioController {

    private static final String EXTRA_CSS = "/css/print_studio.css";

    private final PrintStudioService printStudioService;
    private final TenantPoolManager pools;
    private final HomeReachService reachService;

    @Autowired
    public PrintStudioController(
            PrintStudioService printStudioService,
            TenantPoolManager pools,
            ObjectProvider<HomeReachService> reachServiceProvider) {
        this(printStudioService, pools, reachServiceProvider != null ? reachServiceProvider.getIfAvailable() : null);
    }

    public PrintStudioController(
            PrintStudioService printStudioService,
            TenantPoolManager pools,
            HomeReachService reachService) {
        this.printStudioService = Objects.requireNonNull(printStudioService, "printStudioService");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.reachService = reachService;
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<Void> handleDenied(SecurityException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Void> handleResponseStatus(ResponseStatusException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(ex.getStatusCode())
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }

    // ---- 1. CR80 Student Photo ID Badges ----------------------------------------------------------------

    @GetMapping("/badges")
    public String badgesPage(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "grade", required = false) String gradeRaw,
            @RequestParam(name = "homeroom", required = false) String homeroomRaw,
            @RequestParam(name = "q", required = false) String searchRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        StudioFilter filter = buildFilter(schoolIdRaw, gradeRaw, homeroomRaw, searchRaw);
        PrintStudioSnapshot snapshot = printStudioService.loadStudioSnapshot(ctx.ds(), ctx.actor(), filter);

        populateCommonModel(ctx, request, model, "/printing/badges", "Photo ID Badges", snapshot, filter, noticeCode, errorCode);
        model.addAttribute("defaultSchoolYearLabel", loadCurrentSchoolYearName(ctx.ds()));
        return "printing/badges";
    }

    @PostMapping("/badges/pdf")
    public ResponseEntity<byte[]> badgesPdf(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "grade", required = false) String gradeRaw,
            @RequestParam(name = "homeroom", required = false) String homeroomRaw,
            @RequestParam(name = "q", required = false) String searchRaw,
            @RequestParam(name = "layoutMode", defaultValue = "SHEET_8UP") String layoutMode,
            @RequestParam(name = "includeBarcode", required = false) String includeBarcodeRaw,
            @RequestParam(name = "schoolYearLabel", required = false) String schoolYearLabel,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        StudioFilter filter = buildFilter(schoolIdRaw, gradeRaw, homeroomRaw, searchRaw);
        boolean includeBarcode = ticked(includeBarcodeRaw);
        String resolvedDistrict = resolveDistrictName(ctx);
        byte[] pdfBytes = printStudioService.renderBadgesPdf(
                ctx.ds(),
                ctx.actor(),
                filter,
                resolvedDistrict,
                clean(schoolYearLabel),
                clean(layoutMode),
                includeBarcode);
        return pdfAttachment("student-photo-id-badges.pdf", pdfBytes);
    }

    // ---- 2. Avery 5160 / 5163 Mailing & Folder Labels ---------------------------------------------------

    @GetMapping("/labels")
    public String labelsPage(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "grade", required = false) String gradeRaw,
            @RequestParam(name = "homeroom", required = false) String homeroomRaw,
            @RequestParam(name = "q", required = false) String searchRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        StudioFilter filter = buildFilter(schoolIdRaw, gradeRaw, homeroomRaw, searchRaw);
        PrintStudioSnapshot snapshot = printStudioService.loadStudioSnapshot(ctx.ds(), ctx.actor(), filter);

        populateCommonModel(ctx, request, model, "/printing/labels", "Mailing Labels", snapshot, filter, noticeCode, errorCode);
        return "printing/labels";
    }

    @PostMapping("/labels/pdf")
    public ResponseEntity<byte[]> labelsPdf(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "grade", required = false) String gradeRaw,
            @RequestParam(name = "homeroom", required = false) String homeroomRaw,
            @RequestParam(name = "q", required = false) String searchRaw,
            @RequestParam(name = "labelFormat", defaultValue = "AVERY_5160") String labelFormat,
            @RequestParam(name = "labelMode", defaultValue = "HOUSEHOLD_MAILING") String labelMode,
            @RequestParam(name = "skipMissingAddress", defaultValue = "false") boolean skipMissingAddress,
            @RequestParam(name = "deduplicateHouseholds", defaultValue = "false") boolean deduplicateHouseholds,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        StudioFilter filter = buildFilter(schoolIdRaw, gradeRaw, homeroomRaw, searchRaw);
        try {
            byte[] pdfBytes = printStudioService.renderLabelsPdf(
                    ctx.ds(),
                    ctx.actor(),
                    filter,
                    clean(labelFormat),
                    clean(labelMode),
                    skipMissingAddress,
                    deduplicateHouseholds);
            return pdfAttachment("mailing-labels.pdf", pdfBytes);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.LOCATION, "/printing/labels?error=no_mailing_address")
                    .build();
        }
    }

    // ---- 3. Batch #10 Envelope Mail-Merge Letters & Saved Templates -------------------------------------

    @GetMapping("/letters")
    public String lettersPage(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "grade", required = false) String gradeRaw,
            @RequestParam(name = "homeroom", required = false) String homeroomRaw,
            @RequestParam(name = "q", required = false) String searchRaw,
            @RequestParam(name = "templateId", required = false) String templateIdRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        StudioFilter filter = buildFilter(schoolIdRaw, gradeRaw, homeroomRaw, searchRaw);
        PrintStudioSnapshot snapshot = printStudioService.loadStudioSnapshot(ctx.ds(), ctx.actor(), filter);

        Long requestedTemplateId = parsePositiveLongOrNull(templateIdRaw);
        long selectedTemplateId = resolveSelectedTemplateId(snapshot.letterTemplates(), requestedTemplateId);

        populateCommonModel(ctx, request, model, "/printing/letters", "Mail-Merge Letters", snapshot, filter, noticeCode, errorCode);
        model.addAttribute("selectedTemplateId", selectedTemplateId);
        model.addAttribute("defaultReturnAddress", loadDefaultReturnAddress(ctx));
        return "printing/letters";
    }

    @PostMapping("/letters/templates")
    public View saveLetterTemplate(
            @RequestParam(name = "id", required = false) String idRaw,
            @RequestParam(name = "templateKey", defaultValue = "") String templateKey,
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "category", defaultValue = "general") String category,
            @RequestParam(name = "subjectLine", defaultValue = "") String subjectLine,
            @RequestParam(name = "bodyTemplate", defaultValue = "") String bodyTemplate,
            @RequestParam(name = "includeReturnAddress", required = false) String includeReturnAddressRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        Long id = parsePositiveLongOrNull(idRaw);
        SaveLetterTemplateCommand cmd = new SaveLetterTemplateCommand(
                id,
                templateKey,
                name,
                category,
                subjectLine,
                bodyTemplate,
                ticked(includeReturnAddressRaw));
        try {
            LetterTemplateRow saved = printStudioService.saveLetterTemplate(ctx.ds(), ctx.actor(), cmd);
            return seeOther("/printing/letters?templateId=" + saved.id() + "&notice=template_saved");
        } catch (IllegalArgumentException ex) {
            return seeOther("/printing/letters?error=template_invalid");
        }
    }

    @PostMapping("/letters/templates/{templateId}/delete")
    public View deleteLetterTemplate(
            @PathVariable("templateId") long templateId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        try {
            printStudioService.deleteLetterTemplate(ctx.ds(), ctx.actor(), templateId);
            return seeOther("/printing/letters?notice=template_deleted");
        } catch (IllegalArgumentException ex) {
            return seeOther("/printing/letters?error=template_delete_failed");
        }
    }

    @PostMapping("/letters/pdf")
    public ResponseEntity<byte[]> lettersPdf(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "grade", required = false) String gradeRaw,
            @RequestParam(name = "homeroom", required = false) String homeroomRaw,
            @RequestParam(name = "q", required = false) String searchRaw,
            @RequestParam(name = "templateId", required = false) String templateIdRaw,
            @RequestParam(name = "customSubject", required = false) String customSubject,
            @RequestParam(name = "customBody", required = false) String customBody,
            @RequestParam(name = "returnAddress", required = false) String returnAddress,
            @RequestParam(name = "signatureName", required = false) String signatureName,
            @RequestParam(name = "signatureTitle", required = false) String signatureTitle,
            @RequestParam(name = "skipMissingAddress", defaultValue = "false") boolean skipMissingAddress,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        StudioFilter filter = buildFilter(schoolIdRaw, gradeRaw, homeroomRaw, searchRaw);
        Long parsedTemplateId = parsePositiveLongOrNull(templateIdRaw);
        long templateId = parsedTemplateId == null ? 0L : parsedTemplateId.longValue();
        try {
            byte[] pdfBytes = printStudioService.renderMailMergePdf(
                    ctx.ds(),
                    ctx.actor(),
                    filter,
                    resolveDistrictName(ctx),
                    returnAddress == null ? "" : returnAddress,
                    templateId,
                    customSubject,
                    customBody,
                    signatureName,
                    signatureTitle,
                    skipMissingAddress);
            return pdfAttachment("mail-merge-letters.pdf", pdfBytes);
        } catch (IllegalArgumentException ex) {
            String errorCode = ex.getMessage() != null
                    && ex.getMessage().toLowerCase(Locale.ROOT).contains("mailing address")
                    ? "no_mailing_address"
                    : "letter_invalid";
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.LOCATION, "/printing/letters?error=" + errorCode)
                    .build();
        }
    }

    // ---- Template helpers -------------------------------------------------------------------------------

    public static String categoryLabel(String category) {
        if (category == null || category.isBlank()) {
            return "General";
        }
        return switch (category.trim().toLowerCase(Locale.ROOT)) {
            case "welcome" -> "Welcome";
            case "attendance" -> "Attendance";
            case "academic" -> "Academic";
            case "enrollment" -> "Enrollment";
            case "general" -> "General";
            default -> category.trim();
        };
    }

    // ---- Internal helpers -------------------------------------------------------------------------------

    private Context authorize(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to access Print Studio.");
        }
        long actor = id.longValue();
        DataSource ds = pools.primaryFor(tenant);
        if (!printStudioService.canUseStudio(ds, actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Print Studio access requires staff printing permission.");
        }
        return new Context(tenant, ds, actor);
    }

    private void populateCommonModel(
            Context ctx,
            HttpServletRequest request,
            Model model,
            String currentPath,
            String schoolLabelFallback,
            PrintStudioSnapshot snapshot,
            StudioFilter filter,
            String noticeCode,
            String errorCode) {
        model.addAttribute("districtName", resolveDistrictName(ctx));
        model.addAttribute("schoolName", schoolLabelFallback);
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", currentPath);
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("snapshot", snapshot);
        model.addAttribute("selectedSchoolId", filter.schoolId());
        model.addAttribute("selectedGrade", filter.gradeLevel() == null ? "" : filter.gradeLevel());
        model.addAttribute("selectedHomeroom", filter.homeroom() == null ? "" : filter.homeroom());
        model.addAttribute("searchQuery", filter.search() == null ? "" : filter.search());
        model.addAttribute("canViewReportCardPackets", canViewReportCardPackets(ctx.ds(), ctx.actor()));
        model.addAttribute("notice", noticeMessage(noticeCode));
        model.addAttribute("error", errorMessage(errorCode));
    }

    private boolean canViewReportCardPackets(DataSource ds, long actor) {
        if (reachService == null) {
            return false;
        }
        try {
            HomeReach reach = reachService.reachOf(ds, actor);
            return reach.hasPermission("report_cards.bulk_print") || reach.hasPermission("report_cards.desk");
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private String resolveDistrictName(Context ctx) {
        String fallback = ctx.tenant().displayName();
        try {
            return JdbcClient.create(ctx.ds())
                    .sql("SELECT TOP (1) name FROM dbo.districts ORDER BY id ASC")
                    .query(String.class)
                    .optional()
                    .filter(s -> s != null && !s.isBlank())
                    .map(String::trim)
                    .orElse(fallback);
        } catch (DataAccessException ignored) {
            return fallback;
        }
    }

    private String loadCurrentSchoolYearName(DataSource ds) {
        try {
            return JdbcClient.create(ds)
                    .sql("SELECT TOP (1) name FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                    .query(String.class)
                    .optional()
                    .map(s -> s == null ? "" : s.trim())
                    .orElse("");
        } catch (DataAccessException ignored) {
            return "";
        }
    }

    private String loadDefaultReturnAddress(Context ctx) {
        try {
            record DistrictAddr(String name, String street, String city, String state, String postal) {}
            DistrictAddr addr = JdbcClient.create(ctx.ds())
                    .sql("""
                            SELECT TOP (1) name, street_line_1, city, state_code, postal_code
                            FROM dbo.districts
                            ORDER BY id ASC
                            """)
                    .query((rs, n) -> new DistrictAddr(
                            nz(rs.getString("name")),
                            nz(rs.getString("street_line_1")),
                            nz(rs.getString("city")),
                            nz(rs.getString("state_code")),
                            nz(rs.getString("postal_code"))))
                    .optional()
                    .orElse(null);
            if (addr == null) {
                return ctx.tenant().displayName();
            }
            StringBuilder sb = new StringBuilder();
            String districtLine = !addr.name().isBlank() ? addr.name() : ctx.tenant().displayName();
            if (!districtLine.isBlank()) {
                sb.append(districtLine);
            }
            if (!addr.street().isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(addr.street());
            }
            StringBuilder csz = new StringBuilder();
            if (!addr.city().isBlank()) {
                csz.append(addr.city());
            }
            if (!addr.state().isBlank()) {
                if (!csz.isEmpty()) {
                    csz.append(", ");
                }
                csz.append(addr.state());
            }
            if (!addr.postal().isBlank()) {
                if (!csz.isEmpty()) {
                    csz.append(' ');
                }
                csz.append(addr.postal());
            }
            if (!csz.isEmpty()) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(csz);
            }
            return sb.toString();
        } catch (DataAccessException ignored) {
            return ctx.tenant().displayName();
        }
    }

    private static long resolveSelectedTemplateId(List<LetterTemplateRow> templates, Long requestedId) {
        if (templates == null || templates.isEmpty()) {
            return 0L;
        }
        if (requestedId != null && requestedId > 0) {
            for (LetterTemplateRow row : templates) {
                if (row.id() == requestedId.longValue()) {
                    return row.id();
                }
            }
        }
        return templates.get(0).id();
    }

    private static StudioFilter buildFilter(String schoolIdRaw, String gradeRaw, String homeroomRaw, String searchRaw) {
        return new StudioFilter(
                parsePositiveLongOrNull(schoolIdRaw),
                clean(gradeRaw),
                clean(homeroomRaw),
                clean(searchRaw));
    }

    private static ResponseEntity<byte[]> pdfAttachment(String filename, byte[] pdfBytes) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(filename, StandardCharsets.UTF_8)
                                .build()
                                .toString())
                .contentType(MediaType.APPLICATION_PDF)
                .contentLength(pdfBytes.length)
                .body(pdfBytes);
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
        String cleaned = clean(raw);
        if (cleaned == null) {
            return null;
        }
        try {
            long val = Long.parseLong(cleaned);
            return val > 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean ticked(String raw) {
        if (raw == null) {
            return false;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return "true".equals(normalized) || "on".equals(normalized) || "1".equals(normalized) || "yes".equals(normalized);
    }

    private static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String nz(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static String noticeMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "template_saved" -> "Mail-merge letter template saved and ready for batch printing.";
            case "template_deleted" -> "Mail-merge letter template archived.";
            default -> null;
        };
    }

    private static String errorMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "template_invalid" ->
                    "Unable to save letter template. Verify unique slug key (lowercase letters, digits, hyphens), title, category, subject, and body.";
            case "template_delete_failed" -> "Unable to archive the selected letter template.";
            case "letter_invalid" -> "Choose a saved template or enter both a custom subject line and letter body.";
            case "no_mailing_address" ->
                    "No matched students have a mailing address on file. Adjust your filters or uncheck skipping missing addresses.";
            default -> null;
        };
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
