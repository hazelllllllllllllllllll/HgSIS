package org.hydrogen.web.counseling;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.counseling.CounselingAccessService;
import org.hydrogen.domain.counseling.CounselingAccessService.DeskAccess;
import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess;
import org.hydrogen.domain.counseling.CounselingCaseloadService;
import org.hydrogen.domain.counseling.CounselingModels.ResolvedCounselor;
import org.hydrogen.domain.counseling.CounselingPhase2Models.*;
import org.hydrogen.domain.counseling.EwsCalculationService;
import org.hydrogen.domain.counseling.MtssInterventionService;
import org.hydrogen.domain.counseling.MtssInterventionService.StudentOption;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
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
 * Web controller for Counseling Phase 2: Explainable ABC Early Warning System (EWS),
 * MTSS / RTI Tier 2-3 intervention plans, Michigan Read by Grade Three IRIP ({@code MCL 380.1280f}),
 * server-rendered flat SVG progress trend charts, delivery fidelity logs, Child Find referral
 * evidence snapshot handoffs, zero-egress IRIP PDFs, and multilingual RTL family print notices.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class CounselingPhase2Controller {

    private final TenantPoolManager pools;
    private final CounselingAccessService access;
    private final CounselingCaseloadService caseloads;
    private final EwsCalculationService ewsService;
    private final MtssInterventionService mtssService;
    private final StudentService students;
    private final SchoolDirectory schools;

    public CounselingPhase2Controller(
            TenantPoolManager pools,
            CounselingAccessService access,
            CounselingCaseloadService caseloads,
            EwsCalculationService ewsService,
            MtssInterventionService mtssService,
            StudentService students,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.caseloads = Objects.requireNonNull(caseloads, "caseloads");
        this.ewsService = Objects.requireNonNull(ewsService, "ewsService");
        this.mtssService = Objects.requireNonNull(mtssService, "mtssService");
        this.students = Objects.requireNonNull(students, "students");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    // ---- 1. Explainable ABC Early Warning System (/counseling/ews) --------------------------------------

    @GetMapping("/counseling/ews")
    @AuditsStudentAccess(action = "viewed_student_ews")
    public String ewsConsole(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "riskTier", required = false, defaultValue = "all") String riskTier,
            @RequestParam(name = "driver", required = false, defaultValue = "all") String driver,
            @RequestParam(name = "triage", required = false, defaultValue = "all") String triage,
            @RequestParam(name = "grade", required = false) String grade,
            @RequestParam(name = "q", required = false) String search,
            @RequestParam(name = "tab", required = false, defaultValue = "queue") String tab,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor();
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Counseling module is disabled");
        }
        EwsDashboardView dashboard;
        try {
            dashboard = ewsService.loadDashboard(ds, actor, schoolId, riskTier, driver, triage, grade, search);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        populateDeskChrome(model, tenant, request, desk, visibleSchools, schoolId);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("canManageEws", desk.canManageEws());
        model.addAttribute("districtWide", desk.districtWide());
        model.addAttribute("selectedRiskTier", riskTier == null ? "all" : riskTier);
        model.addAttribute("selectedDriver", driver == null ? "all" : driver);
        model.addAttribute("selectedTriage", triage == null ? "all" : triage);
        model.addAttribute("selectedGrade", grade == null ? "" : grade);
        model.addAttribute("searchQuery", search == null ? "" : search);
        model.addAttribute("activeTab", "thresholds".equals(tab) && desk.canManageEws() ? "thresholds" : "queue");
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/ews";
    }

    @GetMapping("/counseling/ews/thresholds")
    @NonStudentEndpoint("Early warning threshold configuration view")
    public String ewsThresholdsView(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor();
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Counseling module is disabled");
        }
        if (!desk.canManageEws()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to manage EWS thresholds");
        }
        EwsThresholdConfig thresholds = ewsService.loadThresholds(ds, schoolId, null);
        long yearId = thresholds.schoolYearId();
        String yearName = yearId > 0 ? caseloads.schoolYearName(ds, yearId) : "";
        EwsDashboardView emptyView = new EwsDashboardView(
                yearId, yearName, 0, 0, 0, 0, 0, 0, null, false, 0L, thresholds, List.of());

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        populateDeskChrome(model, tenant, request, desk, visibleSchools, schoolId);
        model.addAttribute("dashboard", emptyView);
        model.addAttribute("canManageEws", true);
        model.addAttribute("districtWide", desk.districtWide());
        model.addAttribute("selectedRiskTier", "all");
        model.addAttribute("selectedDriver", "all");
        model.addAttribute("selectedTriage", "all");
        model.addAttribute("selectedGrade", "");
        model.addAttribute("searchQuery", "");
        model.addAttribute("activeTab", "thresholds");
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/ews";
    }

    @PostMapping({"/counseling/ews/refresh", "/counseling/ews/recalculate"})
    @AuditsStudentAccess(action = "viewed_student_ews")
    public String refreshEwsSnapshots(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            int refreshed = ewsService.refreshSchoolSnapshots(ds, actor, schoolId, null);
            redirect.addAttribute("notice", "Recalculated Early Warning indicators for " + refreshed + " student(s).");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        if (schoolId != null) {
            redirect.addAttribute("schoolId", schoolId);
        }
        return "redirect:/counseling/ews";
    }

    @PostMapping("/counseling/ews/thresholds")
    @NonStudentEndpoint("Early warning threshold configuration update")
    public String saveEwsThresholds(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("chronicAbsenceHighBps") int chronicAbsenceHighBps,
            @RequestParam("chronicAbsenceModBps") int chronicAbsenceModBps,
            @RequestParam("unexcusedStreakDays") int unexcusedStreakDays,
            @RequestParam("tardyCount20d") int tardyCount20d,
            @RequestParam("behaviorMajorHigh") int behaviorMajorHigh,
            @RequestParam("behaviorRemovalDaysHigh") String behaviorRemovalDaysHigh,
            @RequestParam("failingCoursesHigh") int failingCoursesHigh,
            @RequestParam("failingCoursesMod") int failingCoursesMod,
            @RequestParam("gpaDropThreshold") String gpaDropThreshold,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            ewsService.saveThresholds(ds, actor, new SaveEwsThresholdsRequest(
                    schoolId,
                    null,
                    chronicAbsenceHighBps,
                    chronicAbsenceModBps,
                    unexcusedStreakDays,
                    tardyCount20d,
                    behaviorMajorHigh,
                    parseDecimal(behaviorRemovalDaysHigh, "Removal days threshold"),
                    failingCoursesHigh,
                    failingCoursesMod,
                    parseDecimal(gpaDropThreshold, "GPA drop threshold")));
            redirect.addAttribute("notice", "Early Warning thresholds saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        if (schoolId != null) {
            redirect.addAttribute("schoolId", schoolId);
        }
        redirect.addAttribute("tab", "thresholds");
        return "redirect:/counseling/ews";
    }

    @GetMapping({"/students/{studentId}/counseling/ews", "/counseling/ews/students/{studentId}"})
    @AuditsStudentAccess(action = "viewed_student_ews")
    public String studentEwsEvidence(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor();
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!sa.moduleEnabled() || !sa.canViewTier2() || (!desk.canViewEws() && !desk.canManageEws())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view student Early Warning evidence");
        }
        Student student = requireStudent(ds, studentId);
        EwsStudentEvidenceView evidence;
        try {
            evidence = ewsService.loadStudentEvidence(ds, actor, studentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        ResolvedCounselor assigned = caseloads.resolveAssignedCounselor(ds, studentId, evidence.schoolYearId()).orElse(null);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("student", student);
        model.addAttribute("access", sa);
        model.addAttribute("assignedCounselor", assigned);
        model.addAttribute("evidence", evidence);
        model.addAttribute("canManageEws", desk.canManageEws());
        model.addAttribute("canManageMtss", desk.canManageMtss());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/student_ews";
    }

    @PostMapping({"/students/{studentId}/counseling/ews/triage", "/counseling/ews/students/{studentId}/triage"})
    @AuditsStudentAccess(action = "viewed_student_ews")
    public String saveStudentEwsTriage(
            @PathVariable("studentId") long studentId,
            @RequestParam("reviewStatus") String reviewStatus,
            @RequestParam(name = "reviewNote", required = false) String reviewNote,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            ewsService.recordTriage(ds, actor, studentId, reviewStatus, reviewNote);
            redirect.addAttribute("notice", "Early Warning triage status saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/counseling/ews";
    }

    // ---- 2. MTSS / RTI Tier 2-3 & Michigan Read by Grade Three IRIP (/counseling/mtss) ------------------

    @GetMapping("/counseling/mtss")
    @AuditsStudentAccess(action = "viewed_student_counseling")
    public String mtssWorkbench(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "tier", required = false, defaultValue = "all") String tier,
            @RequestParam(name = "domain", required = false, defaultValue = "all") String domain,
            @RequestParam(name = "status", required = false, defaultValue = "all") String status,
            @RequestParam(name = "mine", required = false, defaultValue = "false") boolean myAssignedOnly,
            @RequestParam(name = "q", required = false) String search,
            @RequestParam(name = "studentId", required = false) Long preselectedStudentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor();
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Counseling module is disabled");
        }
        MtssWorkbenchView workbench;
        try {
            workbench = mtssService.loadWorkbench(ds, actor, schoolId, tier, domain, status, myAssignedOnly, search);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        List<StudentOption> eligibleStudents = desk.canManageMtss()
                ? mtssService.listEligibleStudentsForNewPlan(ds, actor, schoolId)
                : List.of();
        populateDeskChrome(model, tenant, request, desk, visibleSchools, schoolId);
        model.addAttribute("workbench", workbench);
        model.addAttribute("canManageMtss", desk.canManageMtss());
        model.addAttribute("eligibleStudents", eligibleStudents);
        model.addAttribute("preselectedStudentId", preselectedStudentId);
        model.addAttribute("selectedTier", tier == null ? "all" : tier);
        model.addAttribute("selectedDomain", domain == null ? "all" : domain);
        model.addAttribute("selectedStatus", status == null ? "all" : status);
        model.addAttribute("myAssignedOnly", myAssignedOnly);
        model.addAttribute("searchQuery", search == null ? "" : search);
        model.addAttribute("todayIso", LocalDate.now().toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/mtss";
    }

    @PostMapping({"/counseling/mtss/plans", "/counseling/mtss"})
    @AuditsStudentAccess(action = "edited_mtss_plan")
    public String createMtssPlan(
            @RequestParam("studentId") long studentId,
            @RequestParam("tier") String tier,
            @RequestParam("domain") String domain,
            @RequestParam("goalStatement") String goalStatement,
            @RequestParam("strategySummary") String strategySummary,
            @RequestParam(name = "classroomSupportsSummary", required = false) String classroomSupportsSummary,
            @RequestParam(name = "appliesToHostSchools", defaultValue = "false") boolean appliesToHostSchools,
            @RequestParam("metricName") String metricName,
            @RequestParam("metricUnit") String metricUnit,
            @RequestParam(name = "baselineScore", required = false) String baselineScore,
            @RequestParam(name = "targetScore", required = false) String targetScore,
            @RequestParam(name = "monitoringCadenceDays", defaultValue = "14") int monitoringCadenceDays,
            @RequestParam(name = "startsOn", required = false) String startsOn,
            @RequestParam(name = "targetEndOn", required = false) String targetEndOn,
            @RequestParam(name = "iripIdentifiedOn", required = false) String iripIdentifiedOn,
            @RequestParam(name = "iripParentNotifiedOn", required = false) String iripParentNotifiedOn,
            @RequestParam(name = "iripReadAtHomeProvided", defaultValue = "false") boolean iripReadAtHomeProvided,
            @RequestParam(name = "iripFocusArea", required = false) String iripFocusArea,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            long planId = mtssService.createPlan(ds, actor, new CreateMtssPlanRequest(
                    studentId,
                    tier,
                    domain,
                    goalStatement,
                    strategySummary,
                    classroomSupportsSummary,
                    appliesToHostSchools,
                    metricName,
                    metricUnit,
                    parseOptionalDecimal(baselineScore, "Baseline score"),
                    parseOptionalDecimal(targetScore, "Target score"),
                    monitoringCadenceDays,
                    parseDate(startsOn),
                    parseDate(targetEndOn),
                    parseDate(iripIdentifiedOn),
                    parseDate(iripParentNotifiedOn),
                    iripReadAtHomeProvided,
                    iripFocusArea,
                    actor));
            redirect.addAttribute("notice", "Intervention plan created.");
            return "redirect:/counseling/mtss/" + planId;
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/counseling/mtss";
        }
    }

    @GetMapping("/counseling/mtss/{planId}")
    @AuditsStudentAccess(action = "viewed_student_counseling")
    public String mtssPlanDetail(
            @PathVariable("planId") long planId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor();
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Counseling module is disabled");
        }
        MtssPlanDetail detail;
        try {
            detail = mtssService.loadPlanDetail(ds, actor, planId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        Student student = requireStudent(ds, detail.plan().studentId());
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, student.id());
        ResolvedCounselor assigned = caseloads.resolveAssignedCounselor(
                ds, student.id(), detail.plan().schoolYearId()).orElse(null);

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        populateDeskChrome(model, tenant, request, desk, visibleSchools, detail.plan().schoolId());
        model.addAttribute("student", student);
        model.addAttribute("access", sa);
        model.addAttribute("assignedCounselor", assigned);
        model.addAttribute("detail", detail);
        model.addAttribute("canManageMtss", desk.canManageMtss());
        model.addAttribute("canRefer", desk.canManageMtss() || desk.canManageConferencesPostsecondary());
        model.addAttribute("todayIso", LocalDate.now().toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/mtss_detail";
    }

    @PostMapping("/counseling/mtss/{planId}")
    @AuditsStudentAccess(action = "edited_mtss_plan")
    public String updateMtssPlan(
            @PathVariable("planId") long planId,
            @RequestParam(name = "tier", required = false) String tier,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "goalStatement", required = false) String goalStatement,
            @RequestParam(name = "strategySummary", required = false) String strategySummary,
            @RequestParam(name = "classroomSupportsSummary", required = false) String classroomSupportsSummary,
            @RequestParam(name = "appliesToHostSchools", defaultValue = "false") boolean appliesToHostSchools,
            @RequestParam(name = "metricName", required = false) String metricName,
            @RequestParam(name = "metricUnit", required = false) String metricUnit,
            @RequestParam(name = "baselineScore", required = false) String baselineScore,
            @RequestParam(name = "targetScore", required = false) String targetScore,
            @RequestParam(name = "monitoringCadenceDays", defaultValue = "0") int monitoringCadenceDays,
            @RequestParam(name = "targetEndOn", required = false) String targetEndOn,
            @RequestParam(name = "iripIdentifiedOn", required = false) String iripIdentifiedOn,
            @RequestParam(name = "iripParentNotifiedOn", required = false) String iripParentNotifiedOn,
            @RequestParam(name = "iripReadAtHomeProvided", defaultValue = "false") boolean iripReadAtHomeProvided,
            @RequestParam(name = "iripFocusArea", required = false) String iripFocusArea,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            mtssService.updatePlan(ds, actor, planId, new UpdateMtssPlanRequest(
                    tier,
                    status,
                    goalStatement,
                    strategySummary,
                    classroomSupportsSummary,
                    appliesToHostSchools,
                    metricName,
                    metricUnit,
                    parseOptionalDecimal(baselineScore, "Baseline score"),
                    parseOptionalDecimal(targetScore, "Target score"),
                    monitoringCadenceDays,
                    parseDate(targetEndOn),
                    parseDate(iripIdentifiedOn),
                    parseDate(iripParentNotifiedOn),
                    iripReadAtHomeProvided,
                    iripFocusArea));
            redirect.addAttribute("notice", "Intervention plan updated.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/counseling/mtss/" + planId;
    }

    @PostMapping("/counseling/mtss/{planId}/probes")
    @AuditsStudentAccess(action = "logged_mtss_progress")
    public String recordProbe(
            @PathVariable("planId") long planId,
            @RequestParam(name = "recordedOn", required = false) String recordedOn,
            @RequestParam("scoreValue") String scoreValue,
            @RequestParam(name = "observationNote", required = false) String observationNote,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            mtssService.recordProbe(ds, actor, planId, new RecordProbeRequest(
                    parseDate(recordedOn),
                    parseDecimal(scoreValue, "Score"),
                    observationNote));
            redirect.addAttribute("notice", "Progress probe recorded.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/counseling/mtss/" + planId;
    }

    @PostMapping("/counseling/mtss/{planId}/probes/{probeId}/void")
    @AuditsStudentAccess(action = "logged_mtss_progress")
    public String voidProbe(
            @PathVariable("planId") long planId,
            @PathVariable("probeId") long probeId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            mtssService.voidProbe(ds, actor, planId, probeId);
            redirect.addAttribute("notice", "Progress probe voided.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/counseling/mtss/" + planId;
    }

    @PostMapping("/counseling/mtss/{planId}/fidelity")
    @AuditsStudentAccess(action = "logged_mtss_progress")
    public String logFidelity(
            @PathVariable("planId") long planId,
            @RequestParam(name = "sessionDate", required = false) String sessionDate,
            @RequestParam("plannedMinutes") int plannedMinutes,
            @RequestParam("deliveredMinutes") int deliveredMinutes,
            @RequestParam("studentAttendance") String studentAttendance,
            @RequestParam(name = "fidelityMet", defaultValue = "false") boolean fidelityMet,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            mtssService.logFidelitySession(ds, actor, planId, new LogFidelityRequest(
                    parseDate(sessionDate),
                    plannedMinutes,
                    deliveredMinutes,
                    studentAttendance,
                    fidelityMet,
                    notes));
            redirect.addAttribute("notice", "Delivery fidelity session logged.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/counseling/mtss/" + planId;
    }

    @PostMapping("/counseling/mtss/{planId}/staff")
    @AuditsStudentAccess(action = "edited_mtss_plan")
    public String addMtssStaff(
            @PathVariable("planId") long planId,
            @RequestParam("userId") long targetUserId,
            @RequestParam("staffRole") String staffRole,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            mtssService.addStaffMember(ds, actor, planId, targetUserId, staffRole);
            redirect.addAttribute("notice", "Team member added to intervention plan.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/counseling/mtss/" + planId;
    }

    @PostMapping("/counseling/mtss/{planId}/staff/{assignmentId}/end")
    @AuditsStudentAccess(action = "edited_mtss_plan")
    public String endMtssStaff(
            @PathVariable("planId") long planId,
            @PathVariable("assignmentId") long assignmentId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            mtssService.endStaffMember(ds, actor, planId, assignmentId);
            redirect.addAttribute("notice", "Team member removed from intervention plan.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/counseling/mtss/" + planId;
    }

    @PostMapping("/counseling/mtss/{planId}/child-find-referral")
    @AuditsStudentAccess(action = "submitted_sped_referral")
    public String submitChildFindReferral(
            @PathVariable("planId") long planId,
            @RequestParam("referralType") String referralType,
            @RequestParam("concernSummary") String concernSummary,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            mtssService.submitChildFindReferral(ds, actor, planId, referralType, concernSummary);
            redirect.addAttribute("notice", "Child Find referral submitted with frozen MTSS evidence snapshot.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/counseling/mtss/" + planId;
    }

    @GetMapping({"/counseling/mtss/{planId}/irip.pdf", "/counseling/mtss/{planId}/pdf"})
    @AuditsStudentAccess(action = "downloaded_mtss_packet_pdf")
    public ResponseEntity<byte[]> downloadIripPdf(
            @PathVariable("planId") long planId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor();
        byte[] pdf;
        try {
            pdf = mtssService.renderMtssOrIripPdf(ds, actor, tenant.displayName(), planId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename("mtss-irip-plan-" + planId + ".pdf", StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf);
    }

    @GetMapping({"/counseling/mtss/{planId}/irip-print", "/counseling/mtss/{planId}/irip-notice"})
    @AuditsStudentAccess(action = "viewed_student_counseling")
    public String iripFamilyPrintView(
            @PathVariable("planId") long planId,
            @RequestParam(name = "lang", required = false, defaultValue = "en") String lang,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor();
        IripPrintView view;
        try {
            view = mtssService.loadIripPrintView(ds, actor, tenant.displayName(), planId, lang);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        model.addAttribute("view", view);
        return "counseling/irip_print";
    }

    // ---- 3. Student Counseling MTSS Sub-Tab (/students/{studentId}/counseling/mtss) ---------------------

    @GetMapping("/students/{studentId}/counseling/mtss")
    @AuditsStudentAccess(action = "viewed_student_counseling")
    public String studentMtss(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor();
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        if (!sa.moduleEnabled() || !sa.canViewAny()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view student MTSS interventions");
        }
        Student student = requireStudent(ds, studentId);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        List<MtssPlanSummary> plans = mtssService.listStudentPlans(ds, actor, studentId);
        long yearId = caseloads.currentSchoolYearId(ds);
        ResolvedCounselor assigned = yearId > 0
                ? caseloads.resolveAssignedCounselor(ds, studentId, yearId).orElse(null)
                : null;

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("student", student);
        model.addAttribute("access", sa);
        model.addAttribute("assignedCounselor", assigned);
        model.addAttribute("plans", plans);
        model.addAttribute("canManageMtss", desk.canManageMtss() && !sa.hostSchoolOnly());
        model.addAttribute("todayIso", LocalDate.now().toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/student_mtss";
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private void populateDeskChrome(
            Model model,
            TenantDescriptor tenant,
            HttpServletRequest request,
            DeskAccess desk,
            List<SchoolOption> visibleSchools,
            Long selectedSchoolId) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolHeaderName(visibleSchools, selectedSchoolId, desk.districtWide()));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", selectedSchoolId);
        model.addAttribute("canOpenCaseload", desk.canOpenCaseloadPivot());
        model.addAttribute("canOpenEws", desk.canOpenEwsPivot());
        model.addAttribute("canOpenMtss", desk.canOpenMtssPivot());
        model.addAttribute("canOpenEdp", desk.canOpenEdpPivot());
        model.addAttribute("canOpenReferrals", desk.canOpenReferralsPivot());
        model.addAttribute("canOpenRules", desk.canOpenRulesPivot());
    }

    private Student requireStudent(DataSource ds, long studentId) {
        return students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found"));
    }

    private List<SchoolOption> visibleSchools(DataSource ds, DeskAccess desk) {
        List<SchoolOption> all = schools.active(ds);
        if (desk.districtWide() || desk.hasInterventionistRoleOnly()) {
            return all;
        }
        var allowed = desk.visibleSchoolIds();
        return all.stream().filter(s -> allowed.contains(s.id())).toList();
    }

    private static String schoolHeaderName(List<SchoolOption> schools, Long selectedSchoolId, boolean districtWide) {
        if (selectedSchoolId != null) {
            return schools.stream()
                    .filter(s -> s.id() == selectedSchoolId)
                    .map(SchoolOption::name)
                    .findFirst()
                    .orElse("All schools");
        }
        if (schools.size() == 1) {
            return schools.getFirst().name();
        }
        return districtWide ? "All schools" : "Assigned schools";
    }

    private static long requireActor() {
        var user = TemplateSecurity.currentUser();
        if (user == null || user.userId() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign-in required");
        }
        return user.userId();
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String qs = request.getQueryString();
        return qs == null || qs.isBlank() ? uri : uri + "?" + qs;
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid date format (expected YYYY-MM-DD): " + raw);
        }
    }

    private static BigDecimal parseDecimal(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid numeric value for " + label + ": " + raw);
        }
    }

    private static BigDecimal parseOptionalDecimal(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseDecimal(raw, label);
    }
}
