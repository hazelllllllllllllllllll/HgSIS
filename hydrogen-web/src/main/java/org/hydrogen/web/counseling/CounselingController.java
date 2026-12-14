package org.hydrogen.web.counseling;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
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
import org.hydrogen.domain.counseling.CounselingDeskService;
import org.hydrogen.domain.counseling.CounselingEdpService;
import org.hydrogen.domain.counseling.CounselingModels.*;
import org.hydrogen.domain.counseling.CounselingNoteService;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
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
 * Web controller for Counseling Caseloads, Michigan 7-12 EDP, Tier-2 Desk, and Tier-3 Encrypted Notes
 * Phase 1 ({@code /counseling/**} and {@code /students/{studentId}/counseling/**}).
 *
 * <p>Enforces FERPA access auditing ({@link AuditsStudentAccess}), {@code Cache-Control: private, no-store},
 * {@code Vary: Cookie}, zero student names in {@code <title>}, server-rendered Privacy Blur, and strict
 * Tier-3 compartmentalization (unauthorized requests to {@code /notes} receive {@code 404 Not Found} with
 * zero DOM or route trace).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "counseling")
public class CounselingController {

    private final TenantPoolManager pools;
    private final CounselingAccessService access;
    private final CounselingCaseloadService caseloads;
    private final CounselingEdpService edpService;
    private final CounselingDeskService deskService;
    private final CounselingNoteService noteService;
    private final StudentService students;
    private final SchoolDirectory schools;

    public CounselingController(
            TenantPoolManager pools,
            CounselingAccessService access,
            CounselingCaseloadService caseloads,
            CounselingEdpService edpService,
            CounselingDeskService deskService,
            CounselingNoteService noteService,
            StudentService students,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.caseloads = Objects.requireNonNull(caseloads, "caseloads");
        this.edpService = Objects.requireNonNull(edpService, "edpService");
        this.deskService = Objects.requireNonNull(deskService, "deskService");
        this.noteService = Objects.requireNonNull(noteService, "noteService");
        this.students = Objects.requireNonNull(students, "students");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    // ---- 1. Counseling Caseload Workbench (/counseling) -------------------------------------------------

    @GetMapping("/counseling")
    @AuditsStudentAccess(action = "viewed_counseling_caseload")
    public String caseloadDesk(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "focus", required = false, defaultValue = "all") String focus,
            @RequestParam(name = "grade", required = false) String grade,
            @RequestParam(name = "q", required = false) String search,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Counseling module is disabled");
        }
        if (!desk.canOpenCaseloadPivot()) {
            if (desk.canOpenMtssPivot()) {
                return "redirect:/counseling/mtss";
            }
            if (desk.canOpenRulesPivot()) {
                return "redirect:/counseling/rules";
            }
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to open Counseling workspace");
        }

        CaseloadWorkbenchView view;
        try {
            view = caseloads.loadCaseloadWorkbench(ds, actor, schoolId, focus, grade, search);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        populateDeskChrome(model, tenant, request, desk, visibleSchools, schoolId);
        model.addAttribute("workbench", view);
        model.addAttribute("selectedFocus", focus == null ? "all" : focus);
        model.addAttribute("selectedGrade", grade == null ? "" : grade);
        model.addAttribute("searchQuery", search == null ? "" : search);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/caseload";
    }

    // ---- 2. Michigan 7-12 EDP Compliance Tracker (/counseling/edp) --------------------------------------

    @GetMapping("/counseling/edp")
    @AuditsStudentAccess(action = "viewed_counseling_edp_tracker")
    public String edpTracker(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "grade", required = false) String grade,
            @RequestParam(name = "status", required = false, defaultValue = "all") String status,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Counseling module is disabled");
        }
        EdpTrackerView tracker;
        try {
            tracker = edpService.loadEdpTracker(ds, actor, schoolId, grade, status);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        populateDeskChrome(model, tenant, request, desk, visibleSchools, schoolId);
        model.addAttribute("tracker", tracker);
        model.addAttribute("selectedGrade", grade == null ? "" : grade);
        model.addAttribute("selectedStatus", status == null ? "all" : status);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/edp_tracker";
    }

    // ---- 3. 504 / IEP Support Referrals Queue (/counseling/referrals) -----------------------------------

    @GetMapping("/counseling/referrals")
    @AuditsStudentAccess(action = "viewed_counseling_referrals")
    public String referralsQueue(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "status", required = false, defaultValue = "all") String status,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Counseling module is disabled");
        }
        ReferralsQueueView queue;
        try {
            queue = deskService.listReferrals(ds, actor, schoolId, status);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        populateDeskChrome(model, tenant, request, desk, visibleSchools, schoolId);
        model.addAttribute("queue", queue);
        model.addAttribute("selectedStatus", status == null ? "all" : status);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/referrals";
    }

    @PostMapping("/counseling/referrals/{referralId}/status")
    @AuditsStudentAccess(action = "updated_counseling_referral")
    public String updateReferralStatus(
            @PathVariable("referralId") long referralId,
            @RequestParam("status") String status,
            @RequestParam(name = "decisionNote", required = false) String decisionNote,
            @RequestParam(name = "linkedSupportPlanId", required = false) Long linkedSupportPlanId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            deskService.updateReferralStatus(ds, actor, referralId, status, decisionNote, linkedSupportPlanId);
            redirect.addAttribute("notice", "Referral status updated.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/counseling/referrals";
    }

    // ---- 4. Caseload Rule Builder & Overrides (/counseling/rules) ---------------------------------------

    @GetMapping("/counseling/rules")
    @AuditsStudentAccess(action = "viewed_counseling_rules")
    public String caseloadRules(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "overrideQuery", required = false) String overrideQuery,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Counseling module is disabled");
        }
        if (!desk.canOpenRulesPivot()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to manage caseload rules");
        }
        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        Long activeSchoolId = schoolId != null ? schoolId
                : (visibleSchools.isEmpty() ? null : visibleSchools.getFirst().id());
        if (activeSchoolId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No active school available for caseload rules");
        }

        CaseloadDryRunPreview preview;
        List<CaseloadRule> rules;
        List<CaseloadOverride> overrides;
        try {
            preview = caseloads.previewDryRun(ds, actor, activeSchoolId, null, null);
            rules = caseloads.listRules(ds, actor, activeSchoolId, null);
            overrides = caseloads.listOverrides(ds, actor, activeSchoolId, null, overrideQuery);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        List<StaffOption> counselors = caseloads.listAssignableCounselors(ds, activeSchoolId);

        populateDeskChrome(model, tenant, request, desk, visibleSchools, activeSchoolId);
        model.addAttribute("preview", preview);
        model.addAttribute("rules", rules);
        model.addAttribute("overrides", overrides);
        model.addAttribute("counselors", counselors);
        model.addAttribute("overrideQuery", overrideQuery == null ? "" : overrideQuery);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/rules";
    }

    @PostMapping("/counseling/rules")
    @AuditsStudentAccess(action = "saved_counseling_rule")
    public String saveCaseloadRule(
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "ruleId", required = false) Long ruleId,
            @RequestParam("counselorUserId") long counselorUserId,
            @RequestParam("ruleName") String ruleName,
            @RequestParam(name = "priority", defaultValue = "10") int priority,
            @RequestParam(name = "grades", required = false) List<String> grades,
            @RequestParam(name = "lastNameStart", required = false) String lastNameStart,
            @RequestParam(name = "lastNameEnd", required = false) String lastNameEnd,
            @RequestParam(name = "graduationCohortYear", required = false) Integer graduationCohortYear,
            @RequestParam(name = "customFieldKey", required = false) String customFieldKey,
            @RequestParam(name = "customFieldValue", required = false) String customFieldValue,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            caseloads.saveRule(ds, actor, new SaveRuleRequest(
                    ruleId, schoolId, null, counselorUserId, ruleName, priority,
                    grades == null ? List.of() : grades,
                    lastNameStart, lastNameEnd, graduationCohortYear, customFieldKey, customFieldValue));
            redirect.addAttribute("notice", "Caseload rule saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        redirect.addAttribute("schoolId", schoolId);
        return "redirect:/counseling/rules";
    }

    @PostMapping("/counseling/rules/{ruleId}/deactivate")
    @AuditsStudentAccess(action = "deactivated_counseling_rule")
    public String deactivateRule(
            @PathVariable("ruleId") long ruleId,
            @RequestParam("schoolId") long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            caseloads.deactivateRule(ds, actor, ruleId);
            redirect.addAttribute("notice", "Caseload rule deactivated.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        redirect.addAttribute("schoolId", schoolId);
        return "redirect:/counseling/rules";
    }

    @PostMapping("/counseling/rules/copy-prior-year")
    @AuditsStudentAccess(action = "copied_counseling_rules")
    public String copyPriorYearRules(
            @RequestParam("schoolId") long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            int copied = caseloads.copyRulesFromPriorYear(ds, actor, schoolId, null);
            redirect.addAttribute("notice", copied == 0
                    ? "No active prior-year rules were found to copy."
                    : "Copied " + copied + " rule(s) from the prior school year.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        redirect.addAttribute("schoolId", schoolId);
        return "redirect:/counseling/rules";
    }

    @PostMapping("/counseling/overrides")
    @AuditsStudentAccess(action = "assigned_counseling_override")
    public String assignOverride(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("studentId") long studentId,
            @RequestParam("counselorUserId") long counselorUserId,
            @RequestParam(name = "primary", defaultValue = "true") boolean primary,
            @RequestParam(name = "assignmentReason", defaultValue = "manual_override") String reason,
            @RequestParam(name = "effectiveFrom", required = false) String effectiveFrom,
            @RequestParam(name = "effectiveTo", required = false) String effectiveTo,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            caseloads.assignOverride(ds, actor, new AssignOverrideRequest(
                    studentId, schoolId, null, counselorUserId, primary, reason,
                    parseDate(effectiveFrom), parseDate(effectiveTo), notes));
            redirect.addAttribute("notice", "Counselor override saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        redirect.addAttribute("schoolId", schoolId);
        return "redirect:/counseling/rules";
    }

    @PostMapping("/counseling/overrides/{assignmentId}/end")
    @AuditsStudentAccess(action = "ended_counseling_override")
    public String endOverride(
            @PathVariable("assignmentId") long assignmentId,
            @RequestParam("schoolId") long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            caseloads.endOverride(ds, actor, assignmentId, LocalDate.now());
            redirect.addAttribute("notice", "Counselor override ended.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        redirect.addAttribute("schoolId", schoolId);
        return "redirect:/counseling/rules";
    }

    // ---- 5. Student Counseling Pivot & Sub-Sections (/students/{studentId}/counseling/**) ---------------

    @GetMapping("/students/{studentId}/counseling")
    @AuditsStudentAccess(action = "viewed_student_counseling")
    public String studentSummary(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        if (!sa.moduleEnabled() || !sa.canViewAny()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view student Counseling record");
        }
        Student student = requireStudent(ds, studentId);

        StudentCounselingSummaryView summary = deskService.loadStudentSummary(ds, actor, studentId);
        populateStudentChrome(model, tenant, request, student, sa, summary.assignedCounselor(), summary.edp(), summary.edpRequired());
        model.addAttribute("summary", summary);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/student_summary";
    }

    @GetMapping("/students/{studentId}/counseling/edp")
    @AuditsStudentAccess(action = "viewed_student_edp")
    public String studentEdp(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            @RequestParam(name = "pcErrors", required = false) List<String> pcErrors,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        if (!sa.moduleEnabled() || (!sa.canViewTier1() && !sa.canViewTier2())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view student EDP");
        }
        Student student = requireStudent(ds, studentId);

        StudentEdpWorkspace ws = edpService.loadStudentEdpWorkspace(ds, actor, studentId);
        populateStudentChrome(model, tenant, request, student, sa, ws.assignedCounselor(), ws.edp(), true);
        model.addAttribute("workspace", ws);
        model.addAttribute("pcProblems", pcErrors == null ? List.of() : pcErrors);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/student_edp";
    }

    @PostMapping("/students/{studentId}/counseling/edp")
    @AuditsStudentAccess(action = "edited_student_edp")
    public String saveStudentEdp(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "primaryPathwayCode", required = false) String primaryPathwayCode,
            @RequestParam(name = "secondaryPathwayCode", required = false) String secondaryPathwayCode,
            @RequestParam(name = "postsecondaryGoalCode", required = false) String postsecondaryGoalCode,
            @RequestParam(name = "careerInterests", required = false) String careerInterestsCsv,
            @RequestParam(name = "externalPortfolioUrl", required = false) String externalPortfolioUrl,
            @RequestParam(name = "counselorSummary", required = false) String counselorSummary,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        List<String> interests = careerInterestsCsv == null || careerInterestsCsv.isBlank()
                ? List.of()
                : Arrays.stream(careerInterestsCsv.split("[,\\n]"))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .toList();
        try {
            edpService.saveEdpProfile(ds, actor, studentId, new SaveEdpRequest(
                    primaryPathwayCode, secondaryPathwayCode, postsecondaryGoalCode,
                    interests, externalPortfolioUrl, counselorSummary));
            redirect.addAttribute("notice", "Educational Development Plan saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/counseling/edp";
    }

    @PostMapping("/students/{studentId}/counseling/edp/review")
    @AuditsStudentAccess(action = "edited_student_edp")
    public String recordAnnualEdpReview(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "reviewedOn", required = false) String reviewedOn,
            @RequestParam(name = "summary", required = false) String summary,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            edpService.recordAnnualReview(ds, actor, studentId, parseDate(reviewedOn), summary);
            redirect.addAttribute("notice", "Annual EDP review recorded.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/counseling/edp";
    }

    @PostMapping("/students/{studentId}/counseling/edp/courses")
    @AuditsStudentAccess(action = "edited_student_edp")
    public String addPlannedCourse(
            @PathVariable("studentId") long studentId,
            @RequestParam("targetGradeLevel") String targetGradeLevel,
            @RequestParam(name = "termSlot", defaultValue = "full_year") String termSlot,
            @RequestParam(name = "courseId", required = false) Long courseId,
            @RequestParam(name = "courseCode", required = false) String courseCode,
            @RequestParam(name = "courseTitle", required = false) String courseTitle,
            @RequestParam(name = "mmcRequirementArea", required = false) String mmcArea,
            @RequestParam(name = "plannedCredits", required = false) String plannedCredits,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            BigDecimal cr = plannedCredits == null || plannedCredits.isBlank() ? null : new BigDecimal(plannedCredits.trim());
            edpService.addPlannedCourse(ds, actor, studentId, new AddPlannedCourseRequest(
                    targetGradeLevel, termSlot, courseId, courseCode, courseTitle, mmcArea, cr));
            redirect.addAttribute("notice", "Course added to four-year plan.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/counseling/edp";
    }

    @PostMapping("/students/{studentId}/counseling/edp/courses/{plannedCourseId}/remove")
    @AuditsStudentAccess(action = "edited_student_edp")
    public String removePlannedCourse(
            @PathVariable("studentId") long studentId,
            @PathVariable("plannedCourseId") long plannedCourseId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            edpService.removePlannedCourse(ds, actor, studentId, plannedCourseId);
            redirect.addAttribute("notice", "Planned course removed.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        return "redirect:/students/" + studentId + "/counseling/edp";
    }

    @PostMapping("/students/{studentId}/counseling/edp/personal-curriculum")
    @AuditsStudentAccess(action = "edited_personal_curriculum")
    public String savePersonalCurriculum(
            @PathVariable("studentId") long studentId,
            @RequestParam("mmcRequirementArea") String area,
            @RequestParam("requiredCredits") String requiredCredits,
            @RequestParam("modificationBasis") String basis,
            @RequestParam(name = "parentRequestedOn", required = false) String parentRequestedOn,
            @RequestParam(name = "approvedOn", required = false) String approvedOn,
            @RequestParam(name = "annualReviewDueOn", required = false) String annualReviewDueOn,
            @RequestParam("rationale") String rationale,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            BigDecimal cr = new BigDecimal(requiredCredits.trim());
            edpService.savePersonalCurriculumOverride(ds, actor, studentId, new SavePersonalCurriculumRequest(
                    area, cr, basis, parseDate(parentRequestedOn), parseDate(approvedOn),
                    parseDate(annualReviewDueOn), rationale));
            redirect.addAttribute("notice", "Personal Curriculum override saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (PersonalCurriculumValidationException e) {
            redirect.addAttribute("pcErrors", e.problems());
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/counseling/edp";
    }

    @PostMapping("/students/{studentId}/counseling/edp/personal-curriculum/{overrideId}/deactivate")
    @AuditsStudentAccess(action = "edited_personal_curriculum")
    public String deactivatePersonalCurriculum(
            @PathVariable("studentId") long studentId,
            @PathVariable("overrideId") long overrideId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            edpService.deactivatePersonalCurriculumOverride(ds, actor, studentId, overrideId);
            redirect.addAttribute("notice", "Personal Curriculum override deactivated.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        return "redirect:/students/" + studentId + "/counseling/edp";
    }

    @GetMapping("/students/{studentId}/counseling/edp/pdf")
    @AuditsStudentAccess(action = "downloaded_edp_pdf")
    public ResponseEntity<byte[]> downloadEdpPdf(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        byte[] pdf;
        try {
            pdf = edpService.renderEdpPdf(ds, actor, tenant.displayName(), studentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename("edp-student-" + studentId + ".pdf", StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf);
    }

    // ---- 6. Tier-2 Student Sub-Sections: Conferences, Postsecondary, Referrals --------------------------

    @GetMapping("/students/{studentId}/counseling/conferences")
    @AuditsStudentAccess(action = "viewed_student_counseling")
    public String studentConferences(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        if (!sa.moduleEnabled() || !sa.canViewTier2()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view counseling conferences");
        }
        Student student = requireStudent(ds, studentId);
        var summary = deskService.loadStudentSummary(ds, actor, studentId);
        populateStudentChrome(model, tenant, request, student, sa, summary.assignedCounselor(), summary.edp(), summary.edpRequired());
        model.addAttribute("conferences", summary.recentConferences());
        model.addAttribute("todayIso", LocalDate.now().toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/student_conferences";
    }

    @PostMapping("/students/{studentId}/counseling/conferences")
    @AuditsStudentAccess(action = "logged_counseling_conference")
    public String logStudentConference(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "occurredOn", required = false) String occurredOn,
            @RequestParam("contactMethod") String contactMethod,
            @RequestParam("topicCategory") String topicCategory,
            @RequestParam(name = "attendeesText", required = false) String attendeesText,
            @RequestParam("summary") String summary,
            @RequestParam(name = "followUpDueOn", required = false) String followUpDueOn,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            deskService.logConference(ds, actor, new LogConferenceRequest(
                    studentId, parseDate(occurredOn), contactMethod, topicCategory, null,
                    attendeesText, summary, parseDate(followUpDueOn)));
            redirect.addAttribute("notice", "Conference logged.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/counseling/conferences";
    }

    @GetMapping("/students/{studentId}/counseling/postsecondary")
    @AuditsStudentAccess(action = "viewed_student_counseling")
    public String studentPostsecondary(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        if (!sa.moduleEnabled() || !sa.canViewTier2()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view postsecondary milestones");
        }
        Student student = requireStudent(ds, studentId);
        var summary = deskService.loadStudentSummary(ds, actor, studentId);
        populateStudentChrome(model, tenant, request, student, sa, summary.assignedCounselor(), summary.edp(), summary.edpRequired());
        model.addAttribute("milestones", summary.milestones());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/student_postsecondary";
    }

    @PostMapping("/students/{studentId}/counseling/postsecondary")
    @AuditsStudentAccess(action = "saved_postsecondary_milestone")
    public String saveStudentPostsecondary(
            @PathVariable("studentId") long studentId,
            @RequestParam("milestoneType") String milestoneType,
            @RequestParam("institutionOrProgram") String institutionOrProgram,
            @RequestParam(name = "status", defaultValue = "planned") String status,
            @RequestParam(name = "targetDate", required = false) String targetDate,
            @RequestParam(name = "completedOn", required = false) String completedOn,
            @RequestParam(name = "awardAmountUsd", required = false) String awardAmountUsd,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            BigDecimal award = awardAmountUsd == null || awardAmountUsd.isBlank()
                    ? null : new BigDecimal(awardAmountUsd.trim());
            deskService.savePostsecondaryMilestone(ds, actor, new SavePostsecondaryRequest(
                    studentId, milestoneType, institutionOrProgram, status,
                    parseDate(targetDate), parseDate(completedOn), award, notes));
            redirect.addAttribute("notice", "Postsecondary milestone saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/counseling/postsecondary";
    }

    @GetMapping("/students/{studentId}/counseling/referrals")
    @AuditsStudentAccess(action = "viewed_student_counseling")
    public String studentReferrals(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        if (!sa.moduleEnabled() || !sa.canViewTier2()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view referrals");
        }
        Student student = requireStudent(ds, studentId);
        var summary = deskService.loadStudentSummary(ds, actor, studentId);
        populateStudentChrome(model, tenant, request, student, sa, summary.assignedCounselor(), summary.edp(), summary.edpRequired());
        model.addAttribute("referrals", summary.referrals());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/student_referrals";
    }

    @PostMapping("/students/{studentId}/counseling/referrals")
    @AuditsStudentAccess(action = "submitted_sped_referral")
    public String submitStudentReferral(
            @PathVariable("studentId") long studentId,
            @RequestParam("referralType") String referralType,
            @RequestParam("concernSummary") String concernSummary,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            deskService.submitSupportReferral(ds, actor, new SubmitReferralRequest(
                    studentId, referralType, concernSummary));
            redirect.addAttribute("notice", "Referral submitted for Special Education review.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/counseling/referrals";
    }

    // ---- 7. Tier-3 Encrypted Confidential Counselor Notes (/students/{studentId}/counseling/notes) ------

    /** Default locked GET view: returns 404 when unauthorized; metadata only when authorized. */
    @GetMapping("/students/{studentId}/counseling/notes")
    @AuditsStudentAccess(action = "viewed_counselor_confidential_notes")
    public String studentConfidentialNotesLocked(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        if (!sa.moduleEnabled() || !sa.canAccessTier3()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not found");
        }
        Student student = requireStudent(ds, studentId);

        List<ConfidentialNoteMetadata> metadata = noteService.listLockedMetadata(ds, actor, studentId);
        List<CounselingAccessGrantRecord> grants = noteService.listAccessGrants(ds, actor, studentId);
        var summary = deskService.loadStudentSummary(ds, actor, studentId);

        populateStudentChrome(model, tenant, request, student, sa, summary.assignedCounselor(), summary.edp(), summary.edpRequired());
        model.addAttribute("decrypted", false);
        model.addAttribute("lockedNotes", metadata);
        model.addAttribute("decryptedNotes", List.of());
        model.addAttribute("accessGrants", grants);
        model.addAttribute("counselors", caseloads.listAssignableCounselors(ds, student.schoolId()));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/student_notes";
    }

    /** Explicit audited POST decrypt: renders decrypted note bodies with Cache-Control: no-store. */
    @PostMapping("/students/{studentId}/counseling/notes/decrypt")
    @AuditsStudentAccess(action = "viewed_counselor_confidential_notes")
    public String studentConfidentialNotesDecrypted(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        if (!sa.moduleEnabled() || !sa.canAccessTier3()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not found");
        }
        Student student = requireStudent(ds, studentId);

        List<DecryptedConfidentialNote> decrypted = noteService.listDecryptedNotes(ds, tenant.slug(), actor, studentId);
        List<CounselingAccessGrantRecord> grants = noteService.listAccessGrants(ds, actor, studentId);
        var summary = deskService.loadStudentSummary(ds, actor, studentId);

        populateStudentChrome(model, tenant, request, student, sa, summary.assignedCounselor(), summary.edp(), summary.edpRequired());
        model.addAttribute("decrypted", true);
        model.addAttribute("lockedNotes", List.of());
        model.addAttribute("decryptedNotes", decrypted);
        model.addAttribute("accessGrants", grants);
        model.addAttribute("counselors", caseloads.listAssignableCounselors(ds, student.schoolId()));
        model.addAttribute("notice", null);
        model.addAttribute("error", null);
        return "counseling/student_notes";
    }

    @PostMapping("/students/{studentId}/counseling/notes")
    @AuditsStudentAccess(action = "created_counselor_confidential_note")
    public String createConfidentialNote(
            @PathVariable("studentId") long studentId,
            @RequestParam("noteType") String noteType,
            @RequestParam("title") String title,
            @RequestParam("body") String body,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        if (!sa.moduleEnabled() || !sa.canAccessTier3()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not found");
        }
        try {
            noteService.createNote(ds, tenant.slug(), actor, studentId, noteType, title, body);
            redirect.addAttribute("notice", "Confidential note encrypted and saved.");
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/counseling/notes";
    }

    @PostMapping("/students/{studentId}/counseling/notes/grants")
    @AuditsStudentAccess(action = "created_counselor_confidential_note")
    public String createAccessGrant(
            @PathVariable("studentId") long studentId,
            @RequestParam("targetUserId") long targetUserId,
            @RequestParam("grantLevel") String grantLevel,
            @RequestParam("reason") String reason,
            @RequestParam(name = "expiresOn", required = false) String expiresOn,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        if (!sa.moduleEnabled() || !sa.canAccessTier3()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not found");
        }
        try {
            LocalDate expDate = parseDate(expiresOn);
            Instant exp = expDate == null ? null : expDate.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC);
            noteService.grantAccess(ds, actor, studentId, targetUserId, grantLevel, reason, exp);
            redirect.addAttribute("notice", "Access grant saved.");
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/counseling/notes";
    }

    @PostMapping("/students/{studentId}/counseling/notes/grants/{grantId}/revoke")
    @AuditsStudentAccess(action = "created_counselor_confidential_note")
    public String revokeAccessGrant(
            @PathVariable("studentId") long studentId,
            @PathVariable("grantId") long grantId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        if (!sa.moduleEnabled() || !sa.canAccessTier3()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not found");
        }
        noteService.revokeAccessGrant(ds, actor, studentId, grantId);
        redirect.addAttribute("notice", "Access grant revoked.");
        return "redirect:/students/" + studentId + "/counseling/notes";
    }

    @GetMapping("/students/{studentId}/counseling/notes/pdf")
    @AuditsStudentAccess(action = "downloaded_counselor_notes_pdf")
    public ResponseEntity<byte[]> downloadConfidentialNotesPdf(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actor, studentId);
        if (!sa.moduleEnabled() || !sa.canAccessTier3()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Not found");
        }
        var currentUser = TemplateSecurity.currentUser();
        String actorName = currentUser == null ? "User #" + actor : currentUser.displayName();
        byte[] pdf = noteService.renderConfidentialNotesPdf(
                ds, tenant.slug(), tenant.displayName(), actor, actorName, studentId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename("confidential-notes-" + studentId + ".pdf", StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf);
    }

    // ---- Chrome & utility helpers -----------------------------------------------------------------------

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

    private void populateStudentChrome(
            Model model,
            TenantDescriptor tenant,
            HttpServletRequest request,
            Student student,
            StudentCounselingAccess sa,
            ResolvedCounselor counselor,
            StudentEdpRecord edp,
            boolean edpRequired) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("student", student);
        model.addAttribute("access", sa);
        model.addAttribute("assignedCounselor", counselor);
        model.addAttribute("edpHeaderStatus", edp == null ? "not_started" : edp.status());
        model.addAttribute("edpHeaderRequired", edpRequired);
    }

    private Student requireStudent(DataSource ds, long studentId) {
        return students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found"));
    }

    private List<SchoolOption> visibleSchools(DataSource ds, DeskAccess desk) {
        List<SchoolOption> all = schools.active(ds);
        if (desk.districtWide()) {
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

    private static long requireActor(HttpServletRequest request) {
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
}
