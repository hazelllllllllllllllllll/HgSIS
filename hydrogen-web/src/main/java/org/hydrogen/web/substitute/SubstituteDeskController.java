package org.hydrogen.web.substitute;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.domain.substitute.QrSvg;
import org.hydrogen.domain.substitute.SubstituteAccessService;
import org.hydrogen.domain.substitute.SubstituteAccessService.DeskAccess;
import org.hydrogen.domain.substitute.SubstituteCoverageService;
import org.hydrogen.domain.substitute.SubstituteDayPassService;
import org.hydrogen.domain.substitute.SubstituteModels;
import org.hydrogen.domain.substitute.SubstituteModels.AssignmentRequest;
import org.hydrogen.domain.substitute.SubstituteModels.AssignmentResult;
import org.hydrogen.domain.substitute.SubstituteModels.DeskBoard;
import org.hydrogen.domain.substitute.SubstituteModels.DeskFormData;
import org.hydrogen.domain.substitute.SubstituteModels.IssuedPass;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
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
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/**
 * The Coverage Desk ({@code /substitutes/**}): today's coverage board, assign / split / cancel coverage, issue,
 * re-issue and revoke Day Passes, and confirm substitute-submitted attendance sheets.
 *
 * <p>A Day Pass's plaintext code and QR token exist only in the response that issues them (the printable slip);
 * the desk can never display a pass again, only re-issue a new one. Every response is
 * {@code Cache-Control: private, no-store}, and no person's name appears in a {@code <title>}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "viewed_sub_coverage_desk")
public class SubstituteDeskController {

    private static final DateTimeFormatter PRINTED = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US);
    private static final DateTimeFormatter EXPIRES = DateTimeFormatter.ofPattern("EEE MMM d, h:mm a", Locale.US);

    private final TenantPoolManager pools;
    private final SubstituteAccessService access;
    private final SubstituteCoverageService coverage;
    private final SubstituteDayPassService passes;
    private final SchoolDirectory schools;

    public SubstituteDeskController(
            TenantPoolManager pools,
            SubstituteAccessService access,
            SubstituteCoverageService coverage,
            SubstituteDayPassService passes,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.coverage = Objects.requireNonNull(coverage, "coverage");
        this.passes = Objects.requireNonNull(passes, "passes");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    @GetMapping("/substitutes")
    @AuditsStudentAccess(action = "viewed_sub_coverage_desk")
    public String desk(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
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
        if (!desk.canAny(SubstituteAccessService.PERM_DESK)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to use the Coverage Desk");
        }
        List<SchoolOption> viewable = schools.active(ds).stream()
                .filter(s -> desk.can(SubstituteAccessService.PERM_DESK, s.id()))
                .toList();
        if (viewable.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No schools available to this Coverage Desk");
        }
        SchoolOption selected = viewable.stream()
                .filter(s -> schoolId != null && s.id() == schoolId)
                .findFirst()
                .orElse(viewable.get(0));
        LocalDate today = SchedulingClock.today();
        DeskBoard board = coverage.board(ds, actor, selected.id(), today);
        DeskFormData form = coverage.formData(ds, actor, selected.id());
        Map<Long, Long> spotCheckSectionIds = loadSpotCheckSectionIds(ds, board);

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", selected.name());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", viewable);
        model.addAttribute("schoolId", selected.id());
        model.addAttribute("todayIso", today.toString());
        model.addAttribute("board", board);
        model.addAttribute("spotCheckSectionIds", spotCheckSectionIds);
        model.addAttribute("form", form);
        model.addAttribute("tiers", SubstituteModels.TIERS);
        model.addAttribute("spans", SubstituteModels.SPANS);
        model.addAttribute("vendors", SubstituteModels.VENDORS);
        model.addAttribute("canAssign", desk.can(SubstituteAccessService.PERM_ASSIGN, selected.id()));
        model.addAttribute("canIssuePass", desk.can(SubstituteAccessService.PERM_ISSUE_PASS, selected.id()));
        model.addAttribute("canGrantGradebook", desk.can(SubstituteAccessService.PERM_GRANT_GRADEBOOK, selected.id()));
        model.addAttribute("canImport", desk.canAny(SubstituteAccessService.PERM_IMPORT));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "substitute/desk";
    }

    @PostMapping("/substitutes/assignments")
    @AuditsStudentAccess(action = "created_sub_coverage")
    public String createAssignment(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("absentTeacherUserId") long absentTeacherUserId,
            @RequestParam("coverageTier") String coverageTier,
            @RequestParam(name = "coverageSpan", required = false) String coverageSpan,
            @RequestParam(name = "substituteUserId", required = false) Long substituteUserId,
            @RequestParam(name = "internalTeacherUserId", required = false) Long internalTeacherUserId,
            @RequestParam(name = "substituteFirstName", required = false) String firstName,
            @RequestParam(name = "substituteLastName", required = false) String lastName,
            @RequestParam(name = "substituteEmail", required = false) String email,
            @RequestParam(name = "startsOn", required = false) String startsOnRaw,
            @RequestParam(name = "endsOn", required = false) String endsOnRaw,
            @RequestParam(name = "sectionIds", required = false) List<Long> sectionIds,
            @RequestParam(name = "allowGradebook", defaultValue = "false") boolean allowGradebook,
            @RequestParam(name = "externalVendor", required = false) String vendor,
            @RequestParam(name = "externalJobId", required = false) String jobId,
            @RequestParam(name = "deskNotes", required = false) String deskNotes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            LocalDate startsOn = blank(startsOnRaw) ? SchedulingClock.today() : parseDate(startsOnRaw, "Start date");
            LocalDate endsOn = blank(endsOnRaw) ? startsOn : parseDate(endsOnRaw, "End date");
            AssignmentResult result = coverage.createAssignment(ds, actor, new AssignmentRequest(
                    schoolId, absentTeacherUserId, coverageTier, coverageSpan,
                    SubstituteModels.TIER_INTERNAL_PREP.equals(coverageTier) ? internalTeacherUserId : substituteUserId,
                    firstName, lastName,
                    email, startsOn, endsOn, sectionIds == null ? List.of() : sectionIds, allowGradebook, vendor,
                    jobId, deskNotes));
            if (result.pass() != null) {
                return slip(request, tenant, result.pass(), model);
            }
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("notice", "Coverage saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/substitutes";
    }

    @PostMapping("/substitutes/assignments/{id}/reissue")
    @AuditsStudentAccess(action = "reissued_sub_day_pass")
    public String reissue(
            @PathVariable("id") long assignmentId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            IssuedPass pass = passes.issue(ds, actor, assignmentId);
            return slip(request, tenant, pass, model);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            preserveSchoolId(redirect, schoolId);
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/substitutes";
        }
    }

    @PostMapping("/substitutes/assignments/{id}/cancel")
    @AuditsStudentAccess(action = "cancelled_sub_coverage")
    public String cancel(
            @PathVariable("id") long assignmentId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            coverage.cancelAssignment(ds, actor, assignmentId);
            preserveSchoolId(redirect, schoolId);
            redirect.addAttribute("notice", "Coverage cancelled.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            preserveSchoolId(redirect, schoolId);
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/substitutes";
    }

    @PostMapping("/substitutes/passes/{id}/revoke")
    @AuditsStudentAccess(action = "revoked_sub_day_pass")
    public String revoke(
            @PathVariable("id") long passId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            boolean revoked = passes.revoke(ds, actor, passId, "manual");
            preserveSchoolId(redirect, schoolId);
            redirect.addAttribute("notice", revoked ? "Day Pass revoked." : "That Day Pass was already revoked.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            preserveSchoolId(redirect, schoolId);
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/substitutes";
    }

    @PostMapping("/substitutes/submissions/{id}/confirm")
    @AuditsStudentAccess(action = "confirmed_sub_sheet")
    public String confirmSheet(
            @PathVariable("id") long submissionId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            boolean confirmed = coverage.confirmSubSheet(ds, actor, submissionId);
            preserveSchoolId(redirect, schoolId);
            redirect.addAttribute("notice", confirmed ? "Substitute sheet confirmed." : "That sheet was already confirmed.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            preserveSchoolId(redirect, schoolId);
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/substitutes";
    }

    /** The printable slip: the only place a Day Pass's code and QR link are ever shown. */
    private String slip(HttpServletRequest request, TenantDescriptor tenant, IssuedPass pass, Model model) {
        String signInUrl = ServletUriComponentsBuilder.fromContextPath(request).path("/sub").build().toUriString();
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("pass", pass);
        model.addAttribute("code", pass.formattedCode());
        model.addAttribute("signInUrl", signInUrl);
        model.addAttribute("qrSvg", QrSvg.svg(signInUrl + "/pass/" + pass.qrToken()));
        model.addAttribute("expiresLabel", EXPIRES.format(ZonedDateTime.ofInstant(pass.expiresAt(), SchedulingClock.districtZone())));
        model.addAttribute("printedAt", PRINTED.format(ZonedDateTime.now(SchedulingClock.districtZone())));
        return "substitute/pass_slip";
    }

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

    private static Map<Long, Long> loadSpotCheckSectionIds(DataSource ds, DeskBoard board) {
        List<Long> submissionIds = board.rows().stream()
                .map(SubstituteModels.BoardRow::spotCheckSubmissionId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (submissionIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", Collections.nCopies(submissionIds.size(), "?"));
        Map<Long, Long> result = new LinkedHashMap<>();
        JdbcClient.create(ds)
                .sql("SELECT id, section_id FROM dbo.attendance_submissions WHERE id IN (" + placeholders + ")")
                .params(submissionIds.toArray())
                .query((rs, n) -> {
                    result.put(rs.getLong("id"), rs.getLong("section_id"));
                    return null;
                })
                .list();
        return result;
    }

    private static void preserveSchoolId(RedirectAttributes redirect, Long schoolId) {
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static LocalDate parseDate(String raw, String field) {
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(field + " must be a valid YYYY-MM-DD date.");
        }
    }
}
