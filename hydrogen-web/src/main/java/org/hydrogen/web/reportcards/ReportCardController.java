package org.hydrogen.web.reportcards;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.reportcards.ReportCardAccessService;
import org.hydrogen.domain.reportcards.ReportCardModels.*;
import org.hydrogen.domain.reportcards.ReportCardPublishingService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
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
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * K-12 Report Card desk ({@code /report-cards}): readiness, Publish &amp; Snapshot, decoupled portal release, snapshot
 * re-issue, single-student PDF download, and the print-styled UTF-8 HTML view that renders Arabic (RTL) and Bengali.
 * Report cards stay available when {@code standards_grading} is off. Every student-touching handler is audited.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "report_cards")
public class ReportCardController {

    private final TenantPoolManager pools;
    private final ReportCardAccessService access;
    private final ReportCardPublishingService publishing;
    private final SchoolDirectory schools;

    public ReportCardController(
            TenantPoolManager pools,
            ReportCardAccessService access,
            ReportCardPublishingService publishing,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.publishing = Objects.requireNonNull(publishing, "publishing");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    @GetMapping("/report-cards")
    @AuditsStudentAccess(action = "viewed_report_card_desk")
    public String desk(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "periodId", required = false) Long periodId,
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
        DeskAccess desk = access.deskAccess(ds, actor);
        if (!desk.canDesk()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to open the report card desk");
        }
        List<SchoolOption> visible = schools.active(ds).stream().filter(s -> desk.allowsSchool(s.id())).toList();
        if (visible.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No schools in reach");
        }
        SchoolOption school = visible.stream().filter(s -> schoolId != null && s.id() == schoolId).findFirst()
                .orElse(visible.getFirst());
        List<PeriodOption> periods = publishing.listPeriods(ds, actor, school.id());
        PeriodOption period = periods.stream().filter(p -> periodId != null && p.id() == periodId).findFirst()
                .orElse(periods.stream().filter(p -> "open".equals(p.status())).findFirst()
                        .orElse(periods.isEmpty() ? null : periods.getFirst()));
        List<RunRow> runs = publishing.listRuns(ds, actor, school.id());
        RunRow run = runs.stream().filter(r -> runId != null && r.id() == runId).findFirst().orElse(null);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", school.name());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", visible);
        model.addAttribute("selectedSchoolId", school.id());
        model.addAttribute("periods", periods);
        model.addAttribute("selectedPeriodId", period == null ? 0L : period.id());
        model.addAttribute("readiness", period == null ? null : publishing.readiness(ds, actor, school.id(), period.id()));
        model.addAttribute("runs", runs);
        model.addAttribute("selectedRun", run);
        model.addAttribute("snapshots", run == null ? List.of() : publishing.listSnapshots(ds, actor, run.id()));
        model.addAttribute("canPublish", desk.canPublish());
        model.addAttribute("canBulkPrint", desk.canBulkPrint());
        model.addAttribute("canConfigure", desk.canConfigure());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "reportcards/index";
    }

    @PostMapping("/report-cards/publish")
    @AuditsStudentAccess(action = "published_report_card_run")
    public String publish(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("periodId") long periodId,
            @RequestParam(name = "runLabel", required = false) String runLabel,
            @RequestParam(name = "release", defaultValue = "hold") String release,
            @RequestParam(name = "releaseAt", required = false) String releaseAt,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        redirect.addAttribute("schoolId", schoolId);
        redirect.addAttribute("periodId", periodId);
        try {
            LocalDateTime when = switch (release) {
                case "now" -> LocalDateTime.now(java.time.ZoneOffset.UTC);
                case "scheduled" -> LocalDateTime.parse(releaseAt == null ? "" : releaseAt.trim());
                default -> null;
            };
            PublishResult result = publishing.publish(ds, actor,
                    new PublishRequest(schoolId, periodId, "report_card", runLabel, when));
            redirect.addAttribute("runId", result.runId());
            redirect.addAttribute("notice", "Published " + result.published() + " report card snapshot(s); "
                    + result.skipped() + " skipped." + (result.warnings().isEmpty() ? ""
                            : " First note: " + result.warnings().getFirst()));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (DateTimeParseException e) {
            redirect.addAttribute("error", "Release time must look like 2026-12-14T08:30 (UTC).");
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/report-cards";
    }

    @PostMapping("/report-cards/runs/{runId}/release")
    @AuditsStudentAccess(action = "published_report_card_run")
    public String release(
            @PathVariable("runId") long runId,
            @RequestParam("schoolId") long schoolId,
            @RequestParam("periodId") long periodId,
            @RequestParam(name = "mode", defaultValue = "now") String mode,
            @RequestParam(name = "releaseAt", required = false) String releaseAt,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        redirect.addAttribute("schoolId", schoolId);
        redirect.addAttribute("periodId", periodId);
        redirect.addAttribute("runId", runId);
        try {
            publishing.setPortalRelease(ds, actor, runId,
                    "scheduled".equals(mode) ? LocalDateTime.parse(releaseAt == null ? "" : releaseAt.trim()) : null);
            redirect.addAttribute("notice", "scheduled".equals(mode) ? "Portal release scheduled." : "Released to the portal.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (DateTimeParseException e) {
            redirect.addAttribute("error", "Release time must look like 2026-12-14T08:30 (UTC).");
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/report-cards";
    }

    @PostMapping("/report-cards/snapshots/{snapshotId}/reissue")
    @AuditsStudentAccess(action = "published_report_card_run")
    public String reissue(
            @PathVariable("snapshotId") long snapshotId,
            @RequestParam("schoolId") long schoolId,
            @RequestParam("periodId") long periodId,
            @RequestParam("runId") long runId,
            @RequestParam("amendmentReason") String amendmentReason,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        redirect.addAttribute("schoolId", schoolId);
        redirect.addAttribute("periodId", periodId);
        redirect.addAttribute("runId", runId);
        try {
            long newId = publishing.reissue(ds, actor, snapshotId, amendmentReason);
            redirect.addAttribute("notice", "Re-issued as snapshot #" + newId + ". The prior version is kept intact.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/report-cards";
    }

    @GetMapping("/report-cards/snapshots/{snapshotId}/pdf")
    @AuditsStudentAccess(action = "downloaded_report_card_pdf")
    public ResponseEntity<byte[]> pdf(
            @PathVariable("snapshotId") long snapshotId,
            @RequestParam(name = "lang", required = false) String lang,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        SnapshotDoc doc = load(ds, actor, snapshotId);
        String language = lang == null || lang.isBlank() ? doc.row().languageCode() : lang;
        if (!ReportCardModels_isPdf(language)) {
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .location(URI.create("/report-cards/snapshots/" + snapshotId + "/print?lang=" + language))
                    .body(new byte[0]);
        }
        byte[] bytes = publishing.pdfBytes(doc, language);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("report-card-" + snapshotId + "-" + language + ".pdf").build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(bytes);
    }

    @GetMapping("/report-cards/snapshots/{snapshotId}/print")
    @AuditsStudentAccess(action = "viewed_report_card_html")
    public String print(
            @PathVariable("snapshotId") long snapshotId,
            @RequestParam(name = "lang", required = false) String lang,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        response.setContentType("text/html;charset=UTF-8");
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        SnapshotDoc doc = load(ds, actor, snapshotId);
        model.addAttribute("view", publishing.printView(doc, lang));
        return "reportcards/print_card";
    }

    // ---- Helpers -----------------------------------------------------------------------------------------

    private SnapshotDoc load(DataSource ds, long actor, long snapshotId) {
        try {
            return publishing.loadSnapshot(ds, actor, snapshotId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
    }

    private static boolean ReportCardModels_isPdf(String lang) {
        return org.hydrogen.domain.reportcards.ReportCardModels.isPdfLanguage(lang);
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
