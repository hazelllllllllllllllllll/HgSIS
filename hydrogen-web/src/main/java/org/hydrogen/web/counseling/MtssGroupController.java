package org.hydrogen.web.counseling;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.counseling.CounselingAccessService;
import org.hydrogen.domain.counseling.CounselingAccessService.DeskAccess;
import org.hydrogen.domain.counseling.MtssGroupModels.GroupWorkspaceView;
import org.hydrogen.domain.counseling.MtssGroupModels.LogGroupSessionResult;
import org.hydrogen.domain.counseling.MtssGroupModels.MemberSessionEntry;
import org.hydrogen.domain.counseling.MtssGroupService;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for Small-Group MTSS Interventions and the 20-second bulk session and progress probe
 * logger ({@code /counseling/mtss/groups}).
 */
@Controller
@ConditionalOnDataWorkspaceRole
@AuditsStudentAccess(action = "mtss_groups")
public class MtssGroupController {

    private final TenantPoolManager pools;
    private final CounselingAccessService access;
    private final MtssGroupService groupService;
    private final SchoolDirectory schools;

    public MtssGroupController(
            TenantPoolManager pools,
            CounselingAccessService access,
            MtssGroupService groupService,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.groupService = Objects.requireNonNull(groupService, "groupService");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    @GetMapping("/counseling/mtss/groups")
    public String workspace(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "groupId", required = false) Long groupId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor();
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Counseling module is disabled");
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        Long effectiveSchoolId = schoolId;
        if (effectiveSchoolId == null && visibleSchools.size() == 1) {
            effectiveSchoolId = visibleSchools.getFirst().id();
        }
        long querySchoolId = effectiveSchoolId != null && effectiveSchoolId > 0 ? effectiveSchoolId : 0L;

        GroupWorkspaceView workspace;
        try {
            workspace = groupService.loadWorkspace(ds, actor, querySchoolId, groupId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        populateDeskChrome(model, tenant, request, desk, visibleSchools, schoolId);
        model.addAttribute("workspace", workspace);
        model.addAttribute("canManageMtss", desk.canManageMtss());
        model.addAttribute("currentUserId", actor);
        model.addAttribute("defaultCreateSchoolId", effectiveSchoolId);
        model.addAttribute("todayIso", LocalDate.now().toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "counseling/mtss_groups";
    }

    @PostMapping("/counseling/mtss/groups")
    public String createGroup(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("groupName") String groupName,
            @RequestParam("tier") String tier,
            @RequestParam("domain") String domain,
            @RequestParam(name = "scheduleLabel", required = false) String scheduleLabel,
            @RequestParam(name = "roomLabel", required = false) String roomLabel,
            @RequestParam(name = "plannedMinutes", defaultValue = "30") int plannedMinutes,
            @RequestParam(name = "leadUserId", required = false) Long leadUserId,
            @RequestParam(name = "filterSchoolId", required = false) Long filterSchoolId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        applySecurityHeaders(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            long newGroupId = groupService.createGroup(
                    ds, actor, schoolId, groupName, tier, domain,
                    scheduleLabel, roomLabel, plannedMinutes, leadUserId);
            redirect.addAttribute("groupId", newGroupId);
            redirect.addAttribute("notice", "We created the intervention group.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", "We could not create the intervention group: " + e.getMessage());
        }
        if (filterSchoolId != null && filterSchoolId > 0) {
            redirect.addAttribute("schoolId", filterSchoolId);
        }
        return "redirect:/counseling/mtss/groups";
    }

    @PostMapping("/counseling/mtss/groups/{id}/members")
    public String addMember(
            @PathVariable("id") long groupId,
            @RequestParam("planId") long planId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        applySecurityHeaders(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            groupService.addMember(ds, actor, groupId, planId);
            redirect.addAttribute("notice", "We added the student plan to this intervention group.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", "We could not add that student plan: " + e.getMessage());
        }
        redirect.addAttribute("groupId", groupId);
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
        return "redirect:/counseling/mtss/groups";
    }

    @PostMapping("/counseling/mtss/groups/{id}/members/{memberId}/remove")
    public String removeMember(
            @PathVariable("id") long groupId,
            @PathVariable("memberId") long memberId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        applySecurityHeaders(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            groupService.removeMember(ds, actor, groupId, memberId);
            redirect.addAttribute("notice", "We removed the student from this intervention group.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", "We could not remove that student: " + e.getMessage());
        }
        redirect.addAttribute("groupId", groupId);
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
        return "redirect:/counseling/mtss/groups";
    }

    @PostMapping("/counseling/mtss/groups/{id}/log-session")
    public String logSession(
            @PathVariable("id") long groupId,
            @RequestParam(name = "sessionDate", required = false) String sessionDate,
            @RequestParam(name = "deliveredMinutes", defaultValue = "30") int deliveredMinutes,
            @RequestParam(name = "sessionNotes", required = false) String sessionNotes,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        applySecurityHeaders(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            LocalDate parsedDate = parseDate(sessionDate);
            String[] rawPlanIds = request.getParameterValues("planIds");
            List<MemberSessionEntry> entries = new ArrayList<>();
            if (rawPlanIds != null) {
                for (String rawPlanId : rawPlanIds) {
                    if (rawPlanId == null || rawPlanId.isBlank()) {
                        continue;
                    }
                    long planId = parsePlanId(rawPlanId);
                    String rawAtt = request.getParameter("att_" + planId);
                    String attendance = (rawAtt == null || rawAtt.isBlank()) ? "present" : rawAtt.trim();
                    BigDecimal probeScore = parseOptionalDecimal(
                            request.getParameter("score_" + planId), "Probe score");
                    String note = request.getParameter("note_" + planId);
                    entries.add(new MemberSessionEntry(planId, attendance, probeScore, note));
                }
            }

            LogGroupSessionResult result = groupService.logGroupSession(
                    ds, actor, groupId, parsedDate, deliveredMinutes, sessionNotes, entries);
            redirect.addAttribute("notice", formatSessionNotice(result));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", "We could not log the group session: " + e.getMessage());
        }
        redirect.addAttribute("groupId", groupId);
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
        return "redirect:/counseling/mtss/groups";
    }

    @PostMapping("/counseling/mtss/groups/{id}/archive")
    public String archiveGroup(
            @PathVariable("id") long groupId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        applySecurityHeaders(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor();
        try {
            groupService.archiveGroup(ds, actor, groupId);
            redirect.addAttribute("notice", "We archived the intervention group.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", "We could not archive the intervention group: " + e.getMessage());
        }
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
        return "redirect:/counseling/mtss/groups";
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

    private List<SchoolOption> visibleSchools(DataSource ds, DeskAccess desk) {
        List<SchoolOption> all = schools.active(ds);
        if (desk.districtWide() || desk.hasInterventionistRoleOnly()) {
            return all;
        }
        var allowed = desk.visibleSchoolIds();
        return all.stream().filter(s -> allowed.contains(s.id())).toList();
    }

    private static String schoolHeaderName(
            List<SchoolOption> schools, Long selectedSchoolId, boolean districtWide) {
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

    private static String formatSessionNotice(LogGroupSessionResult result) {
        String studentsLabel = result.fidelityRowsWritten() == 1 ? "student" : "students";
        if (result.probeRowsWritten() > 0) {
            String probesLabel = result.probeRowsWritten() == 1 ? "progress probe saved" : "progress probes saved";
            return "Logged session for " + result.fidelityRowsWritten() + " " + studentsLabel
                    + " (" + result.probeRowsWritten() + " " + probesLabel + ").";
        }
        return "Logged session for " + result.fidelityRowsWritten() + " " + studentsLabel + ".";
    }

    private static long requireActor() {
        var user = TemplateSecurity.currentUser();
        if (user == null || user.userId() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign-in required");
        }
        return user.userId();
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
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
            throw new IllegalArgumentException("Please enter a valid date (YYYY-MM-DD).");
        }
    }

    private static long parsePlanId(String raw) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid intervention plan identifier.");
        }
    }

    private static BigDecimal parseOptionalDecimal(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Please enter a valid number for " + label + ".");
        }
    }
}
