package org.hydrogen.web.reportcards;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.portals.PortalAccessService.AccessStatus;
import org.hydrogen.domain.reportcards.ReportCardAccessService;
import org.hydrogen.domain.reportcards.ReportCardModels;
import org.hydrogen.domain.reportcards.ReportCardModels.DeskAccess;
import org.hydrogen.domain.reportcards.ReportCardModels.PrintView;
import org.hydrogen.domain.reportcards.ReportCardModels.RunRow;
import org.hydrogen.domain.reportcards.ReportCardPublishingService;
import org.hydrogen.domain.standards.PortalStandardsAndReportCardService;
import org.hydrogen.domain.standards.PortalStandardsAndReportCardService.PortalAccessDeniedException;
import org.hydrogen.domain.standards.PortalStandardsAndReportCardService.PortalSnapshotResult;
import org.hydrogen.domain.standards.ReportCardBulkPrintService;
import org.hydrogen.domain.standards.StandardsPhase2Models.BengaliPrintBatchView;
import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintJobSummary;
import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintPacketDownload;
import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintRequest;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalReportCardsWorkspace;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalStandardsProgressView;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalChromeModel;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Phase 2 web controller for:
 * <ul>
 *   <li>Bulk Batch Report Card PDF Print &amp; Mailing Queue ({@code /report-cards/bulk-print/**})</li>
 *   <li>Parent/Student Portal Released Report Cards ({@code /portal/students/{studentId}/report-cards/**})</li>
 *   <li>Parent/Student Portal K-5 Family Standards Mastery Progress Summary
 *       ({@code /portal/students/{studentId}/standards})</li>
 * </ul>
 *
 * <p>Every handler carries {@link AuditsStudentAccess}, sets {@code Cache-Control: private, no-store} and
 * {@code Vary: Cookie}, and enforces FERPA Age-18 plus {@code portal_release_at <= now} on portal routes.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "report_cards_phase2")
public class StandardsPhase2Controller {

    private final TenantPoolManager pools;
    private final ReportCardAccessService reportCardAccess;
    private final ReportCardPublishingService publishing;
    private final ReportCardBulkPrintService bulkPrint;
    private final PortalStandardsAndReportCardService portalService;
    private final SchoolDirectory schools;
    private final PortalChromeLoader portalChromeLoader;

    @Autowired
    public StandardsPhase2Controller(
            TenantPoolManager pools,
            ReportCardAccessService reportCardAccess,
            ReportCardPublishingService publishing,
            ReportCardBulkPrintService bulkPrint,
            PortalStandardsAndReportCardService portalService,
            SchoolDirectory schools,
            ObjectProvider<PortalChromeLoader> portalChromeLoaderProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.reportCardAccess = Objects.requireNonNull(reportCardAccess, "reportCardAccess");
        this.publishing = Objects.requireNonNull(publishing, "publishing");
        this.bulkPrint = Objects.requireNonNull(bulkPrint, "bulkPrint");
        this.portalService = Objects.requireNonNull(portalService, "portalService");
        this.schools = Objects.requireNonNull(schools, "schools");
        this.portalChromeLoader = portalChromeLoaderProvider != null ? portalChromeLoaderProvider.getIfAvailable() : null;
    }

    public StandardsPhase2Controller(
            TenantPoolManager pools,
            ReportCardAccessService reportCardAccess,
            ReportCardPublishingService publishing,
            ReportCardBulkPrintService bulkPrint,
            PortalStandardsAndReportCardService portalService,
            SchoolDirectory schools) {
        this(pools, reportCardAccess, publishing, bulkPrint, portalService, schools, null);
    }

    // ---- Bulk batch PDF print & mailing queue ------------------------------------------------------------

    @GetMapping("/report-cards/bulk-print")
    @AuditsStudentAccess(action = "viewed_report_card_bulk_print")
    public String bulkPrintDesk(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "runId", required = false) Long runId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = reportCardAccess.deskAccess(ds, actor);
        if (!desk.canBulkPrint()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for bulk report card printing");
        }
        List<SchoolOption> visible = schools.active(ds).stream().filter(s -> desk.allowsSchool(s.id())).toList();
        if (visible.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No schools in reach");
        }
        SchoolOption school = visible.stream()
                .filter(s -> schoolId != null && s.id() == schoolId)
                .findFirst()
                .orElse(visible.getFirst());

        List<RunRow> runs = publishing.listRuns(ds, actor, school.id()).stream()
                .filter(r -> "published".equals(r.status()))
                .toList();
        RunRow selectedRun = runs.stream()
                .filter(r -> runId != null && r.id() == runId)
                .findFirst()
                .orElse(runs.isEmpty() ? null : runs.getFirst());

        BulkPrintJobSummary job = selectedRun == null
                ? null
                : bulkPrint.loadJobSummary(ds, actor, selectedRun.id());

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", school.name());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", visible);
        model.addAttribute("selectedSchoolId", school.id());
        model.addAttribute("runs", runs);
        model.addAttribute("selectedRunId", selectedRun == null ? 0L : selectedRun.id());
        model.addAttribute("job", job);
        model.addAttribute("canBulkPrint", desk.canBulkPrint());
        model.addAttribute("canConfigure", desk.canConfigure());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "reportcards/bulk_print";
    }

    @PostMapping({"/report-cards/bulk-print", "/report-cards/bulk-print/start"})
    @AuditsStudentAccess(action = "generated_bulk_report_cards_pdf")
    public String generateBulkPrint(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("runId") long runId,
            @RequestParam(name = "sortOrder", defaultValue = "homeroom") String sortOrder,
            @RequestParam(name = "languageFilter", defaultValue = "all") String languageFilter,
            @RequestParam(name = "recipientScope", defaultValue = "all") String recipientScope,
            @RequestParam(name = "outputFormat", defaultValue = "merged_duplex_pdf") String outputFormat,
            @RequestParam(name = "duplexPad", defaultValue = "false") boolean duplexPad,
            @RequestParam(name = "includeCoverSheets", defaultValue = "false") boolean includeCoverSheets,
            @RequestParam(name = "includeDualEnglish", defaultValue = "false") boolean includeDualEnglish,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        redirect.addAttribute("schoolId", schoolId);
        redirect.addAttribute("runId", runId);
        try {
            BulkPrintRequest req = new BulkPrintRequest(
                    schoolId,
                    runId,
                    sortOrder,
                    languageFilter,
                    recipientScope,
                    outputFormat,
                    duplexPad,
                    includeCoverSheets,
                    includeDualEnglish);
            BulkPrintJobSummary summary = bulkPrint.generatePackets(ds, actor, req);
            String msg = "Assembled " + summary.packets().size() + " print packet(s) for run #" + summary.runId()
                    + " (stored for 24 hours).";
            if (summary.hasBengaliQueue()) {
                msg += " " + summary.bengaliCount() + " Bengali card(s) ready in the browser print queue.";
            }
            redirect.addAttribute("notice", msg);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/report-cards/bulk-print";
    }

    @GetMapping("/report-cards/bulk-print/{jobId}/packet/{lang}.pdf")
    @AuditsStudentAccess(action = "downloaded_bulk_report_cards_pdf")
    public ResponseEntity<byte[]> downloadLanguagePacket(
            @PathVariable("jobId") long jobId,
            @PathVariable("lang") String lang,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        String normalized = ReportCardModels.normalizeLanguage(lang);
        if ("bn".equals(normalized)) {
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .location(URI.create("/report-cards/bulk-print/" + jobId + "/print/bn"))
                    .body(new byte[0]);
        }
        try {
            BulkPrintPacketDownload download = bulkPrint.loadPacketByRunAndLanguage(ds, actor, jobId, normalized);
            return packetResponse(download);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.GONE, e.getMessage(), e);
        }
    }

    @GetMapping("/report-cards/bulk-print/packets/{packetId}/download")
    @AuditsStudentAccess(action = "downloaded_bulk_report_cards_pdf")
    public ResponseEntity<byte[]> downloadPacketById(
            @PathVariable("packetId") long packetId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            BulkPrintPacketDownload download = bulkPrint.loadPacketById(ds, actor, packetId);
            return packetResponse(download);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.GONE, e.getMessage(), e);
        }
    }

    @GetMapping({"/report-cards/bulk-print/{jobId}/print/{lang}", "/report-cards/runs/{jobId}/print-queue"})
    @AuditsStudentAccess(action = "viewed_bulk_report_card_html")
    public String browserPrintBatch(
            @PathVariable("jobId") long jobId,
            @PathVariable(name = "lang", required = false) String pathLang,
            @RequestParam(name = "lang", required = false) String queryLang,
            @RequestParam(name = "duplex", defaultValue = "true") boolean duplexPad,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        response.setContentType("text/html;charset=UTF-8");
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        String effectiveLang = pathLang != null && !pathLang.isBlank()
                ? pathLang
                : (queryLang != null && !queryLang.isBlank() ? queryLang : "bn");
        try {
            BengaliPrintBatchView batch = bulkPrint.loadBrowserPrintBatch(ds, actor, jobId, effectiveLang, duplexPad);
            model.addAttribute("batch", batch);
            return "reportcards/bulk_print_browser";
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
    }

    // ---- Parent & Student Portal: released report cards --------------------------------------------------

    @GetMapping("/portal/students/{studentId}/report-cards")
    @AuditsStudentAccess(action = "viewed_portal_report_cards")
    public ModelAndView portalReportCards(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            PortalReportCardsWorkspace workspace = portalService.loadReleasedReportCards(ds, actor, studentId);
            Map<String, Object> model = new LinkedHashMap<>();
            model.put("districtName", tenant.displayName());
            model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.put("currentPath", requestPath(request));
            model.put("workspace", workspace);
            if (portalChromeLoader != null) {
                model.put("portalChrome", portalChromeLoader.load(ds, actor, studentId, PortalChromeModel.TAB_ACADEMICS));
            }
            return new ModelAndView("reportcards/portal_report_cards", model);
        } catch (PortalAccessDeniedException e) {
            return handlePortalDenied(request, tenant, studentId, e);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    @GetMapping({
        "/portal/students/{studentId}/report-cards/{snapshotId}.pdf",
        "/portal/students/{studentId}/report-cards/{snapshotId}/pdf"
    })
    @AuditsStudentAccess(action = "downloaded_portal_report_card_pdf")
    public ResponseEntity<byte[]> portalReportCardPdf(
            @PathVariable("studentId") long studentId,
            @PathVariable("snapshotId") long snapshotId,
            @RequestParam(name = "lang", required = false) String lang,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            PortalSnapshotResult loaded = portalService.loadReleasedSnapshotForPortal(ds, actor, studentId, snapshotId);
            String effectiveLang = loaded.resolveLanguage(lang);
            if (!ReportCardModels.isPdfLanguage(effectiveLang)) {
                return ResponseEntity.status(HttpStatus.SEE_OTHER)
                        .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                        .header(HttpHeaders.VARY, "Cookie")
                        .location(URI.create("/portal/students/" + studentId
                                + "/report-cards/" + snapshotId + "/print?lang=" + effectiveLang))
                        .body(new byte[0]);
            }
            byte[] pdfBytes = portalService.renderPortalPdf(loaded, effectiveLang);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename("report-card-" + snapshotId + "-" + effectiveLang + ".pdf")
                            .build().toString())
                    .contentType(MediaType.APPLICATION_PDF)
                    .body(pdfBytes);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
    }

    @GetMapping("/portal/students/{studentId}/report-cards/{snapshotId}/print")
    @AuditsStudentAccess(action = "viewed_portal_report_card_html")
    public ModelAndView portalReportCardPrint(
            @PathVariable("studentId") long studentId,
            @PathVariable("snapshotId") long snapshotId,
            @RequestParam(name = "lang", required = false) String lang,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        response.setContentType("text/html;charset=UTF-8");
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            PortalSnapshotResult loaded = portalService.loadReleasedSnapshotForPortal(ds, actor, studentId, snapshotId);
            PrintView view = portalService.renderPortalPrintView(loaded, lang);
            Map<String, Object> model = new LinkedHashMap<>();
            model.put("view", view);
            model.put("backHref", "/portal/students/" + studentId + "/report-cards");
            model.put("backLabel", "Back to report cards");
            model.put("switchBaseHref", "/portal/students/" + studentId + "/report-cards/" + snapshotId + "/print");
            model.put("pdfDownloadBaseHref", "/portal/students/" + studentId + "/report-cards/" + snapshotId + ".pdf");
            return new ModelAndView("reportcards/print_card", model);
        } catch (PortalAccessDeniedException e) {
            return handlePortalDenied(request, tenant, studentId, e);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
    }

    // ---- Parent & Student Portal: family standards mastery progress summary ------------------------------

    @GetMapping("/portal/students/{studentId}/standards")
    @AuditsStudentAccess(action = "viewed_portal_standards_progress")
    public ModelAndView portalStandardsProgress(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "lang", required = false) String lang,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            PortalStandardsProgressView progress = portalService.loadStandardsProgress(ds, actor, studentId, lang);
            if (!progress.moduleEnabled()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Standards progress is not enabled.");
            }
            Map<String, Object> model = new LinkedHashMap<>();
            model.put("districtName", tenant.displayName());
            model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.put("currentPath", requestPath(request));
            model.put("progress", progress);
            if (portalChromeLoader != null) {
                model.put("portalChrome", portalChromeLoader.load(ds, actor, studentId, PortalChromeModel.TAB_ACADEMICS));
            }
            return new ModelAndView("reportcards/portal_standards", model);
        } catch (PortalAccessDeniedException e) {
            return handlePortalDenied(request, tenant, studentId, e);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    // ---- Helpers -----------------------------------------------------------------------------------------

    private ResponseEntity<byte[]> packetResponse(BulkPrintPacketDownload download) {
        MediaType mediaType = "application/zip".equalsIgnoreCase(download.contentType())
                ? MediaType.parseMediaType("application/zip")
                : MediaType.APPLICATION_PDF;
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(download.fileName())
                        .build().toString())
                .contentType(mediaType)
                .body(download.bytes());
    }

    private ModelAndView handlePortalDenied(
            HttpServletRequest request,
            TenantDescriptor tenant,
            long studentId,
            PortalAccessDeniedException e) {
        if (e.decision().status() == AccessStatus.AGE_18_CONSENT_REQUIRED) {
            Map<String, Object> model = new LinkedHashMap<>();
            model.put("districtName", tenant.displayName());
            model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.put("currentPath", "/portal/students/" + studentId);
            return new ModelAndView("portals/age_18_blocked", model, HttpStatus.FORBIDDEN);
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        var user = TemplateSecurity.currentUser();
        if (user != null) {
            return user.userId();
        }
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in required");
    }

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String qs = request.getQueryString();
        return (qs == null || qs.isBlank()) ? uri : uri + "?" + qs;
    }
}
