package org.hydrogen.web.discipline;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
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
import org.hydrogen.documents.SeclusionRestraintReportRenderer;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.CreateEmergencyInterventionPlanCommand;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.RecordDebriefCommand;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.RecordSeclusionRestraintCommand;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.SeclusionRestraintDeskView;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.SeclusionRestraintEvent;
import org.hydrogen.domain.discipline.SeclusionRestraintService;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.scheduling.SchedulingClock;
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
 * Web controller for Michigan {@code MCL 380.1307}–{@code 380.1307h} Emergency Seclusion &amp; Restraint
 * compliance logging, parent written report PDF generation, debrief tracking, Emergency Intervention Plans,
 * and annual {@code MCL 380.1307f} disaggregated CSV export ({@code /discipline/seclusion-restraint/**}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "seclusion_restraint")
public class SeclusionRestraintController {

    private static final Map<String, String> EVENT_KINDS = new LinkedHashMap<>();
    private static final Map<String, String> PROHIBITED_KINDS = new LinkedHashMap<>();
    private static final Map<String, String> EIP_STATUSES = new LinkedHashMap<>();

    static {
        EVENT_KINDS.put("emergency_seclusion", "Emergency Seclusion");
        EVENT_KINDS.put("emergency_restraint", "Emergency Physical Restraint");

        PROHIBITED_KINDS.put("", "None (Compliant Emergency Intervention)");
        PROHIBITED_KINDS.put("prone", "Prone Restraint (Prohibited - Escalate)");
        PROHIBITED_KINDS.put("mechanical", "Mechanical Restraint (Prohibited - Escalate)");
        PROHIBITED_KINDS.put("chemical", "Chemical Restraint (Prohibited - Escalate)");
        PROHIBITED_KINDS.put("corporal_punishment", "Corporal Punishment (Prohibited - Escalate)");
        PROHIBITED_KINDS.put("other_prohibited", "Other Prohibited Practice (Escalate)");

        EIP_STATUSES.put("active", "Active");
        EIP_STATUSES.put("reviewed", "Reviewed");
        EIP_STATUSES.put("retired", "Retired");
    }

    private final TenantPoolManager pools;
    private final SeclusionRestraintService service;
    private final SeclusionRestraintReportRenderer renderer;
    private final SchoolDirectory schools;

    public SeclusionRestraintController(
            TenantPoolManager pools,
            SeclusionRestraintService service,
            SeclusionRestraintReportRenderer renderer,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.service = Objects.requireNonNull(service, "service");
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    @GetMapping("/discipline/seclusion-restraint")
    @AuditsStudentAccess(action = "viewed_seclusion_restraint_console")
    public String index(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "incidentId", required = false) Long preselectedIncidentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        SeclusionRestraintDeskView desk;
        SeclusionRestraintService.AccessScope scope;
        try {
            scope = service.accessFor(ds, actor);
            desk = service.loadDesk(ds, actor, schoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> allSchools = schools.active(ds);
        List<SchoolOption> manageableSchools = scope.districtWideManage()
                ? allSchools
                : allSchools.stream().filter(s -> scope.manageableSchoolIds().contains(s.id())).toList();

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", desk.districtWideView() ? "All schools" : "Assigned schools");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("desk", desk);
        model.addAttribute("schools", manageableSchools);
        model.addAttribute("students", service.listSelectableStudents(ds, actor));
        model.addAttribute("observers", service.listActiveObservers(ds, actor));
        model.addAttribute("eventKinds", EVENT_KINDS);
        model.addAttribute("prohibitedKinds", PROHIBITED_KINDS);
        model.addAttribute("eipStatuses", EIP_STATUSES);
        model.addAttribute("todayIso", SchedulingClock.today().toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        model.addAttribute("preselectedIncidentId", preselectedIncidentId);
        return "discipline/seclusion_restraint";
    }

    @PostMapping("/discipline/seclusion-restraint")
    @AuditsStudentAccess(action = "recorded_seclusion_restraint_event")
    public String recordEvent(
            @RequestParam("studentId") long studentId,
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "disciplineIncidentId", required = false) Long disciplineIncidentId,
            @RequestParam("eventKind") String eventKind,
            @RequestParam("occurredAt") String occurredAtRaw,
            @RequestParam("endedAt") String endedAtRaw,
            @RequestParam(name = "prohibitedPracticeKind", required = false) String prohibitedPracticeKind,
            @RequestParam(name = "continuousObservationVerified", defaultValue = "false") boolean continuousObservationVerified,
            @RequestParam("observerUserId") long observerUserId,
            @RequestParam("emergencyJustification") String emergencyJustification,
            @RequestParam(name = "parentVerbalNoticeAt", required = false) String parentVerbalNoticeAtRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            Instant occurredAt = parseDateTime(occurredAtRaw, "Start timestamp");
            Instant endedAt = parseDateTime(endedAtRaw, "End timestamp");
            Instant verbalAt = blank(parentVerbalNoticeAtRaw)
                    ? null
                    : parseDateTime(parentVerbalNoticeAtRaw, "Parent verbal notice timestamp");

            SeclusionRestraintEvent saved = service.recordEvent(ds, actor, new RecordSeclusionRestraintCommand(
                    studentId,
                    schoolId,
                    disciplineIncidentId,
                    eventKind,
                    occurredAt,
                    endedAt,
                    prohibitedPracticeKind,
                    continuousObservationVerified,
                    observerUserId,
                    emergencyJustification,
                    verbalAt));

            StringBuilder msg = new StringBuilder("Event SR-").append(saved.id())
                    .append(" recorded. Parent written report due on ").append(saved.writtenReportDueOn()).append(".");
            if (saved.prohibitedPracticeFlagged()) {
                msg.append(" URGENT ESCALATION: Prohibited practice flagged under MCL 380.1307b.");
            }
            if (saved.eipRequired()) {
                msg.append(" Pattern threshold reached: Emergency Intervention Plan required (MCL 380.1307c).");
            }
            redirect.addAttribute("notice", msg.toString());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/discipline/seclusion-restraint";
    }

    @PostMapping("/discipline/seclusion-restraint/{eventId}/verbal-notice")
    @AuditsStudentAccess(action = "recorded_sr_verbal_notice")
    public String recordVerbalNotice(
            @PathVariable("eventId") long eventId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            service.recordParentVerbalNotice(ds, actor, eventId, Instant.now());
            redirect.addAttribute("notice", "Same-day parent verbal notice recorded for event SR-" + eventId + ".");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/discipline/seclusion-restraint";
    }

    @PostMapping("/discipline/seclusion-restraint/{eventId}/written-report-sent")
    @AuditsStudentAccess(action = "recorded_sr_written_report_sent")
    public String recordWrittenReportSent(
            @PathVariable("eventId") long eventId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            service.recordWrittenReportSent(ds, actor, eventId, Instant.now());
            redirect.addAttribute("notice", "Parent written report delivery logged for event SR-" + eventId + ".");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/discipline/seclusion-restraint";
    }

    @PostMapping("/discipline/seclusion-restraint/{eventId}/debrief")
    @AuditsStudentAccess(action = "recorded_sr_debrief")
    public String recordDebrief(
            @PathVariable("eventId") long eventId,
            @RequestParam("debriefCompletedOn") String debriefCompletedOnRaw,
            @RequestParam("debriefNotes") String debriefNotes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            LocalDate completedOn = parseDate(debriefCompletedOnRaw, "Debrief completion date");
            service.recordDebrief(ds, actor, eventId, new RecordDebriefCommand(completedOn, debriefNotes));
            redirect.addAttribute("notice", "Debriefing recorded for event SR-" + eventId + ".");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/discipline/seclusion-restraint";
    }

    @GetMapping("/discipline/seclusion-restraint/{eventId}/report.pdf")
    @AuditsStudentAccess(action = "downloaded_sr_parent_report_pdf")
    public ResponseEntity<byte[]> downloadParentReportPdf(
            @PathVariable("eventId") long eventId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            byte[] pdfBytes = service.renderParentWrittenReportPdf(
                    ds, tenant.displayName(), "", actor, eventId, renderer);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_PDF);
            headers.setCacheControl("private, no-store");
            headers.setVary(List.of("Cookie"));
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename("seclusion-restraint-report-" + eventId + ".pdf")
                    .build());
            return ResponseEntity.ok().headers(headers).body(pdfBytes);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
    }

    @PostMapping("/discipline/seclusion-restraint/eip")
    @AuditsStudentAccess(action = "created_emergency_intervention_plan")
    public String createEip(
            @RequestParam("studentId") long studentId,
            @RequestParam("schoolId") long schoolId,
            @RequestParam("developedOn") String developedOnRaw,
            @RequestParam(name = "parentConsulted", defaultValue = "false") boolean parentConsulted,
            @RequestParam(name = "medicalReviewCompleted", defaultValue = "false") boolean medicalReviewCompleted,
            @RequestParam("planSummary") String planSummary,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            LocalDate developedOn = parseDate(developedOnRaw, "EIP developed date");
            service.createEmergencyInterventionPlan(ds, actor, new CreateEmergencyInterventionPlanCommand(
                    studentId, schoolId, developedOn, parentConsulted, medicalReviewCompleted, planSummary, "active"));
            redirect.addAttribute("notice", "Emergency Intervention Plan saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/discipline/seclusion-restraint";
    }

    @PostMapping("/discipline/seclusion-restraint/eip/{eipId}/status")
    @AuditsStudentAccess(action = "updated_emergency_intervention_plan_status")
    public String updateEipStatus(
            @PathVariable("eipId") long eipId,
            @RequestParam("status") String status,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            service.updateEmergencyInterventionPlanStatus(ds, actor, eipId, status);
            redirect.addAttribute("notice", "Emergency Intervention Plan status updated.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/discipline/seclusion-restraint";
    }

    @GetMapping("/discipline/seclusion-restraint/export.csv")
    @AuditsStudentAccess(action = "exported_sr_annual_csv")
    public ResponseEntity<byte[]> exportAnnualCsv(
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            byte[] csvBytes = service.exportAnnualDisaggregatedCsv(ds, actor, schoolYearId);
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.CONTENT_TYPE, "text/csv; charset=utf-8");
            headers.setCacheControl("private, no-store");
            headers.setVary(List.of("Cookie"));
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename("mcl-380-1307f-seclusion-restraint-annual.csv")
                    .build());
            return ResponseEntity.ok().headers(headers).body(csvBytes);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static long requireActor(HttpServletRequest request) {
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static String requestPath(HttpServletRequest request) {
        String q = request.getQueryString();
        return q == null || q.isEmpty() ? request.getRequestURI() : request.getRequestURI() + "?" + q;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static LocalDate parseDate(String raw, String field) {
        if (blank(raw)) {
            throw new IllegalArgumentException(field + " is required.");
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(field + " must be a valid YYYY-MM-DD date.");
        }
    }

    private static Instant parseDateTime(String raw, String field) {
        if (blank(raw)) {
            throw new IllegalArgumentException(field + " is required.");
        }
        String trimmed = raw.trim();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            try {
                return LocalDateTime.parse(trimmed).toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException(field + " must be a valid ISO timestamp (YYYY-MM-DDTHH:MM).");
            }
        }
    }
}
