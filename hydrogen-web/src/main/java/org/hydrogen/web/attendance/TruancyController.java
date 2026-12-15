package org.hydrogen.web.attendance;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.attendance.AttendanceAccessService.SchoolAccess;
import org.hydrogen.domain.attendance.AttendanceProductivityAccessService;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.AttendanceProductivityAccessDeniedException;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.SchoolYearOption;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyActionResult;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyDashboardCounts;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyNoticeRenderModel;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyNoticeRow;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyPdfArtifact;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyPolicy;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyWatchCandidate;
import org.hydrogen.domain.attendance.AttendanceQueryService;
import org.hydrogen.domain.attendance.TruancyEscalationService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Automated Truancy &amp; Chronic Absenteeism Escalation Console ({@code /attendance/truancy}, Track 2B / {@code V045}).
 *
 * <p>Every handler carries an explicit {@link AuditsStudentAccess} or {@link NonStudentEndpoint} annotation
 * (no class-level audit annotation, so {@code POST /attendance/truancy/policy} carries {@code @NonStudentEndpoint}
 * cleanly under {@code AccessLogRouteSweep}). Uses dedicated flash session attribute {@value #TRUANCY_NOTICE_ATTR}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/attendance/truancy")
public class TruancyController {

    static final String TRUANCY_NOTICE_ATTR = "hydrogen.attendance.truancy.notice";

    private final AttendanceWeb web;
    private final AttendanceProductivityAccessService access;
    private final AttendanceQueryService queries;
    private final TruancyEscalationService truancyService;

    public TruancyController(
            AttendanceWeb web,
            AttendanceProductivityAccessService access,
            AttendanceQueryService queries,
            TruancyEscalationService truancyService) {
        this.web = web;
        this.access = access;
        this.queries = queries;
        this.truancyService = truancyService;
    }

    @GetMapping
    @AuditsStudentAccess(action = "viewed_truancy_console")
    public ModelAndView index(
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "schoolYearId", required = false) String yearIdParam,
            @RequestParam(name = "status", required = false) String statusFilter,
            @RequestParam(name = "tier", required = false) String tierFilter,
            @RequestParam(name = "noticeId", required = false) String noticeIdParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        SchoolAccess scope = requireTruancyScope(actor);
        Long schoolFilter = AttendanceWeb.parseLongOrNull(schoolIdParam);
        if (schoolFilter != null && !scope.covers(schoolFilter)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long yearFilter = AttendanceWeb.parseLongOrNull(yearIdParam);
        Long selectedNoticeId = AttendanceWeb.parseLongOrNull(noticeIdParam);

        return web.page("attendance/truancy", buildConsoleModel(
                request, actor, scope, schoolFilter, yearFilter,
                AttendanceWeb.clean(statusFilter), AttendanceWeb.clean(tierFilter),
                selectedNoticeId, false, takeFlash(request), null));
    }

    @PostMapping("/policy")
    @NonStudentEndpoint("Updates district-wide truancy threshold policy; contains no student records")
    public ModelAndView updatePolicy(
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        SchoolAccess scope = requireTruancyScope(actor);
        if (!access.canEditTruancyPolicy(web.ds(), actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        BigDecimal t1 = parseDecimalOrNull(form.get("tier1UnexcusedDays"));
        BigDecimal t2 = parseDecimalOrNull(form.get("tier2UnexcusedDays"));
        BigDecimal t3 = parseDecimalOrNull(form.get("tier3UnexcusedDays"));
        BigDecimal chronic = parseDecimalOrNull(form.get("chronicAbsenteeismPct"));
        Integer minDays = AttendanceWeb.parseIntOrNull(form.get("minEnrolledDays"));
        String fallbackLang = AttendanceWeb.clean(form.get("noticeLanguageFallback"));

        if (t1 == null || t2 == null || t3 == null || chronic == null || minDays == null) {
            return web.refused("attendance/truancy", buildConsoleModel(
                    request, actor, scope, null, null, null, null, null, true, null,
                    "Enter valid numeric values for all truancy thresholds and minimum enrolled days."));
        }

        try {
            TruancyActionResult res = truancyService.updatePolicy(
                    web.ds(), actor, new TruancyPolicy(t1, t2, t3, chronic, minDays, fallbackLang));
            if (!res.ok()) {
                return web.refused("attendance/truancy", buildConsoleModel(
                        request, actor, scope, null, null, null, null, null, true, null, res.error()));
            }
            setFlash(request, "Updated district truancy and chronic absenteeism thresholds.");
            return web.redirect("/attendance/truancy");
        } catch (AttendanceProductivityAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/notices")
    @AuditsStudentAccess(action = "issued_truancy_notice")
    public ModelAndView issueNotice(
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        SchoolAccess scope = requireTruancyScope(actor);

        Long studentId = AttendanceWeb.parseLongOrNull(form.get("studentId"));
        Long schoolYearId = AttendanceWeb.parseLongOrNull(form.get("schoolYearId"));
        Long schoolFilter = AttendanceWeb.parseLongOrNull(form.get("schoolId"));
        String tier = AttendanceWeb.clean(form.get("tier"));
        String languageCode = AttendanceWeb.clean(form.get("languageCode"));
        String deliveryChannel = AttendanceWeb.clean(form.get("deliveryChannel"));

        if (studentId == null) {
            return web.refused("attendance/truancy", buildConsoleModel(
                    request, actor, scope, schoolFilter, schoolYearId, null, null, null, false, null,
                    "Student is required to issue a truancy notice."));
        }

        try {
            TruancyActionResult res = truancyService.issueNotice(
                    web.ds(), actor, studentId, schoolYearId, tier, languageCode, deliveryChannel);
            if (!res.ok()) {
                return web.refused("attendance/truancy", buildConsoleModel(
                        request, actor, scope, schoolFilter, schoolYearId, null, null, null, false, null, res.error()));
            }
            setFlash(request, "Issued truancy notice #" + res.noticeId() + ".");
            return web.redirect(consoleRedirect(schoolFilter, schoolYearId, res.noticeId()));
        } catch (AttendanceProductivityAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/notices/{id}/conference")
    @AuditsStudentAccess(action = "logged_truancy_conference")
    public ModelAndView logConference(
            @PathVariable("id") long noticeId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        SchoolAccess scope = requireTruancyScope(actor);

        LocalDate conferenceDate = AttendanceWeb.parseDateOrNull(form.get("conferenceDate"));
        String notes = AttendanceWeb.clean(form.get("conferenceNotes"));
        Long schoolFilter = AttendanceWeb.parseLongOrNull(form.get("schoolId"));
        Long yearFilter = AttendanceWeb.parseLongOrNull(form.get("schoolYearId"));

        try {
            TruancyActionResult res = truancyService.logConference(web.ds(), actor, noticeId, conferenceDate, notes);
            if (!res.ok()) {
                return web.refused("attendance/truancy", buildConsoleModel(
                        request, actor, scope, schoolFilter, yearFilter, null, null, noticeId, false, null, res.error()));
            }
            setFlash(request, "Recorded parent conference for notice #" + noticeId + ".");
            return web.redirect(consoleRedirect(schoolFilter, yearFilter, noticeId));
        } catch (AttendanceProductivityAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/notices/{id}/status")
    @AuditsStudentAccess(action = "updated_truancy_notice_status")
    public ModelAndView updateStatus(
            @PathVariable("id") long noticeId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        SchoolAccess scope = requireTruancyScope(actor);

        String nextStatus = AttendanceWeb.clean(form.get("status"));
        Long schoolFilter = AttendanceWeb.parseLongOrNull(form.get("schoolId"));
        Long yearFilter = AttendanceWeb.parseLongOrNull(form.get("schoolYearId"));

        try {
            TruancyActionResult res = truancyService.updateNoticeStatus(web.ds(), actor, noticeId, nextStatus);
            if (!res.ok()) {
                return web.refused("attendance/truancy", buildConsoleModel(
                        request, actor, scope, schoolFilter, yearFilter, null, null, noticeId, false, null, res.error()));
            }
            setFlash(request, "Updated notice #" + noticeId + " status to " + formatStatusLabel(nextStatus) + ".");
            return web.redirect(consoleRedirect(schoolFilter, yearFilter, noticeId));
        } catch (AttendanceProductivityAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @GetMapping("/notices/{id}/print")
    @AuditsStudentAccess(action = "printed_truancy_notice")
    public ModelAndView printNotice(
            @PathVariable("id") long noticeId,
            @RequestParam(name = "lang", required = false) String langParam,
            @RequestParam(name = "scriptNotice", required = false) String scriptNoticeParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        requireTruancyScope(actor);

        try {
            TruancyNoticeRenderModel view = truancyService.buildPrintableNotice(
                    web.ds(), actor, noticeId, web.tenant().displayName(), AttendanceWeb.clean(langParam));
            Map<String, Object> model = AttendanceWeb.model();
            model.put("view", view);
            model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.put("backHref", "/attendance/truancy?noticeId=" + noticeId);
            model.put("scriptNotice", "1".equals(scriptNoticeParam) || "true".equalsIgnoreCase(scriptNoticeParam));
            return web.page("attendance/truancy_notice_print", model);
        } catch (AttendanceProductivityAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage());
        }
    }

    @GetMapping("/notices/{id}/pdf")
    @AuditsStudentAccess(action = "downloaded_truancy_notice_pdf")
    public Object downloadNoticePdf(
            @PathVariable("id") long noticeId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        requireTruancyScope(actor);

        try {
            Optional<TruancyPdfArtifact> pdfOpt = truancyService.buildNoticePdf(
                    web.ds(), actor, noticeId, web.tenant().displayName());
            if (pdfOpt.isEmpty()) {
                return web.redirect("/attendance/truancy/notices/" + noticeId + "/print?scriptNotice=1");
            }
            return pdfResponse(pdfOpt.get());
        } catch (AttendanceProductivityAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage());
        }
    }

    @GetMapping("/notices/{id}/isd-referral-pdf")
    @AuditsStudentAccess(action = "exported_isd_truancy_referral")
    public ResponseEntity<byte[]> downloadIsdReferralPdf(
            @PathVariable("id") long noticeId,
            @RequestParam(name = "markReferred", required = false) String markReferredParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        requireTruancyScope(actor);

        boolean markReferred = AttendanceWeb.ticked(markReferredParam);
        try {
            TruancyPdfArtifact artifact = truancyService.buildIsdReferralPacketPdf(
                    web.ds(), actor, noticeId, web.tenant().displayName(), markReferred);
            return pdfResponse(artifact);
        } catch (AttendanceProductivityAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage());
        }
    }

    private ResponseEntity<byte[]> pdfResponse(TruancyPdfArtifact artifact) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_PDF);
        headers.setContentDisposition(ContentDisposition.attachment().filename(artifact.fileName()).build());
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set(HttpHeaders.CACHE_CONTROL, "private, no-store");
        headers.set(HttpHeaders.VARY, "Cookie");
        return ResponseEntity.ok().headers(headers).body(artifact.pdfBytes());
    }

    private SchoolAccess requireTruancyScope(long actor) {
        SchoolAccess scope = access.truancyManageScope(web.ds(), actor);
        if (!scope.hasAny()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return scope;
    }

    private Map<String, Object> buildConsoleModel(
            HttpServletRequest request,
            long actor,
            SchoolAccess scope,
            Long schoolFilter,
            Long yearFilter,
            String statusFilter,
            String tierFilter,
            Long selectedNoticeId,
            boolean openPolicyPanel,
            String notice,
            String error) {
        List<AttendanceQueryService.SchoolSummary> schools = queries.accessibleSchools(web.ds(), scope);
        List<SchoolYearOption> schoolYears = truancyService.listSchoolYears(web.ds());
        SchoolYearOption activeYear = truancyService.resolveSchoolYear(web.ds(), yearFilter).orElse(null);
        Long activeYearId = activeYear != null ? activeYear.id() : yearFilter;

        TruancyPolicy policy = truancyService.loadPolicy(web.ds(), actor);
        List<TruancyWatchCandidate> watchQueue = truancyService.evaluateWatchQueue(
                web.ds(), actor, schoolFilter, activeYearId);
        List<TruancyNoticeRow> notices = truancyService.listNotices(
                web.ds(), actor, schoolFilter, activeYearId, statusFilter, tierFilter);
        TruancyDashboardCounts counts = truancyService.computeDashboardCounts(watchQueue, notices);

        TruancyNoticeRow selectedNotice = null;
        if (selectedNoticeId != null) {
            try {
                selectedNotice = truancyService.findNotice(web.ds(), actor, selectedNoticeId).orElse(null);
            } catch (AttendanceProductivityAccessDeniedException ignored) {
                selectedNotice = null;
            }
        }

        String scopeLabel = schoolFilter != null
                ? schools.stream().filter(s -> s.id() == schoolFilter).map(AttendanceQueryService.SchoolSummary::name)
                        .findFirst().orElse("Attendance Desk")
                : (schools.size() == 1 ? schools.get(0).name() : "District Attendance & Truancy");

        Map<String, Object> model = AttendanceWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("schoolScopeName", scopeLabel);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/attendance/truancy");
        model.put("pivotDate", truancyService.today().toString());
        model.put("schools", schools);
        model.put("schoolFilter", schoolFilter);
        model.put("schoolYears", schoolYears);
        model.put("activeYear", activeYear);
        model.put("statusFilter", statusFilter);
        model.put("tierFilter", tierFilter);
        model.put("policy", policy);
        model.put("canEditPolicy", access.canEditTruancyPolicy(web.ds(), actor));
        model.put("canBulkEntry", access.bulkEntryScope(web.ds(), actor).hasAny());
        model.put("watchQueue", watchQueue);
        model.put("notices", notices);
        model.put("counts", counts);
        model.put("selectedNotice", selectedNotice);
        model.put("openPolicyPanel", openPolicyPanel);
        model.put("today", truancyService.today().toString());
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    private static String consoleRedirect(Long schoolId, Long yearId, Long noticeId) {
        StringBuilder sb = new StringBuilder("/attendance/truancy");
        char sep = '?';
        if (schoolId != null) {
            sb.append(sep).append("schoolId=").append(schoolId);
            sep = '&';
        }
        if (yearId != null) {
            sb.append(sep).append("schoolYearId=").append(yearId);
            sep = '&';
        }
        if (noticeId != null) {
            sb.append(sep).append("noticeId=").append(noticeId).append("#abt-case-drawer");
        }
        return sb.toString();
    }

    private static BigDecimal parseDecimalOrNull(String raw) {
        String clean = AttendanceWeb.clean(raw);
        if (clean == null) {
            return null;
        }
        try {
            return new BigDecimal(clean);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String formatStatusLabel(String status) {
        if (status == null) {
            return "";
        }
        return switch (status) {
            case "referred_isd" -> "Referred to county ISD";
            case "conference_held" -> "Conference held";
            case "resolved" -> "Resolved";
            case "issued" -> "Issued";
            default -> status;
        };
    }

    private static void setFlash(HttpServletRequest request, String message) {
        if (message != null && !message.isBlank()) {
            request.getSession(true).setAttribute(TRUANCY_NOTICE_ATTR, message);
        }
    }

    private static String takeFlash(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object val = session.getAttribute(TRUANCY_NOTICE_ATTR);
        if (val != null) {
            session.removeAttribute(TRUANCY_NOTICE_ATTR);
        }
        return val instanceof String s ? s : null;
    }
}
