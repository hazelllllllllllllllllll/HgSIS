package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.CreateStabilityCaseCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.DecryptedStabilityCase;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.GrantStabilityAccessCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StabilityCaseSummary;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StabilityLiaisonDashboard;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.UpdateStabilityCaseCommand;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.domain.sped.StabilityAccessService;
import org.hydrogen.domain.sped.StabilityAccessService.StabilityAccessDecision;
import org.hydrogen.domain.sped.StabilityLiaisonService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * Web controller for the Tier-3B Sealed McKinney-Vento Homeless &amp; Foster Care Liaison Compartment
 * ({@code dbo.student_stability_cases} and {@code dbo.student_stability_access_grants}).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Fails closed (HTTP 403) via {@link StabilityAccessService} for every non-liaison role lacking
 *       an active, in-date explicit case grant (including {@code district_admin}, {@code school_admin},
 *       {@code special_programs_director}, {@code sped_director}, {@code school_nurse}, {@code counselor},
 *       {@code teacher}, and {@code registrar}).</li>
 *   <li>{@code GET /special-programs/stability} passes metadata-only {@link StabilityCaseSummary} rows
 *       and NEVER loads or decrypts confidential narratives.</li>
 *   <li>{@code GET /students/{studentId}/special-programs/stability/{caseId}} decrypts on click under
 *       {@code @AuditsStudentAccess(action = "decrypted_stability_case")} and omits {@code student_pivots.jte}.</li>
 *   <li>Resolves {@link StabilityLiaisonService} lazily via {@link ObjectProvider} so contexts without
 *       Tier-3B KEK properties remain bootable until a Tier-3B route is actually invoked.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "viewed_stability_liaison_desk")
public class StabilityLiaisonController {

    private static final DateTimeFormatter DATETIME_LOCAL_UTC =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm").withZone(ZoneOffset.UTC);

    private final SpedWeb web;
    private final SpedAccessService accessService;
    private final StabilityAccessService stabilityAccessService;
    private final ObjectProvider<StabilityLiaisonService> stabilityLiaisonServiceProvider;

    public StabilityLiaisonController(
            SpedWeb web,
            SpedAccessService accessService,
            StabilityAccessService stabilityAccessService,
            ObjectProvider<StabilityLiaisonService> stabilityLiaisonServiceProvider) {
        this.web = Objects.requireNonNull(web, "web");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.stabilityAccessService = Objects.requireNonNull(stabilityAccessService, "stabilityAccessService");
        this.stabilityLiaisonServiceProvider =
                Objects.requireNonNull(stabilityLiaisonServiceProvider, "stabilityLiaisonServiceProvider");
    }

    private StabilityLiaisonService liaisonService() {
        return stabilityLiaisonServiceProvider.getObject();
    }

    @ExceptionHandler(SpedAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(SpedAccessDeniedException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @ExceptionHandler(SpedNotFoundException.class)
    public ResponseEntity<Void> handleNotFound(SpedNotFoundException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }

    @ExceptionHandler(SpedValidationException.class)
    public ResponseEntity<Void> handleValidation(SpedValidationException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).build();
    }

    @GetMapping("/special-programs/stability")
    @AuditsStudentAccess(action = "viewed_stability_liaison_desk")
    public ModelAndView stabilityIndex(
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "programType", required = false, defaultValue = "all") String programType,
            @RequestParam(name = "status", required = false, defaultValue = "all") String status,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        stabilityAccessService.requireDeskAccess(ds, actor);

        String cleanProgram = (programType == null || programType.isBlank())
                ? "all"
                : programType.trim().toLowerCase(Locale.ROOT);
        String cleanStatus = (status == null || status.isBlank())
                ? "all"
                : status.trim().toLowerCase(Locale.ROOT);

        StabilityLiaisonDashboard dashboard = liaisonService().getDashboard(ds, actor, schoolYearId);
        List<StabilityCaseSummary> displayedCases =
                ("all".equals(cleanProgram) && "all".equals(cleanStatus))
                        ? dashboard.cases()
                        : liaisonService().listCases(ds, actor, schoolYearId, cleanProgram, cleanStatus);

        boolean canCreateCases = dashboard.canManageMcKinneyVento() || dashboard.canManageFosterCare();
        boolean showMcKinneyVentoFilter = dashboard.canManageMcKinneyVento()
                || dashboard.cases().stream()
                        .anyMatch(c -> StabilityAccessService.PROGRAM_MCKINNEY_VENTO.equalsIgnoreCase(c.programType()));
        boolean showFosterCareFilter = dashboard.canManageFosterCare()
                || dashboard.cases().stream()
                        .anyMatch(c -> StabilityAccessService.PROGRAM_FOSTER_CARE.equalsIgnoreCase(c.programType()));

        List<SpedWeb.SchoolYearOption> schoolYears = SpedWeb.listSchoolYears(ds);
        long currentSchoolYearId = schoolYears.stream()
                .filter(SpedWeb.SchoolYearOption::current)
                .map(SpedWeb.SchoolYearOption::id)
                .findFirst()
                .orElseGet(() -> schoolYears.isEmpty() ? 0L : schoolYears.getFirst().id());

        List<SpedWeb.StudentOption> students = canCreateCases ? SpedWeb.listActiveStudents(ds, null) : List.of();
        List<SpedWeb.SchoolOption> schools = canCreateCases ? SpedWeb.listSchools(ds, null) : List.of();
        List<SpedWeb.StaffOption> staffOptions = canCreateCases ? SpedWeb.listActiveStaff(ds) : List.of();

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/special-programs/stability");
        model.put("dashboard", dashboard);
        model.put("cases", displayedCases);
        model.put("canCreateCases", canCreateCases);
        model.put("showMcKinneyVentoFilter", showMcKinneyVentoFilter);
        model.put("showFosterCareFilter", showFosterCareFilter);
        model.put("schoolYears", schoolYears);
        model.put("currentSchoolYearId", currentSchoolYearId);
        model.put("schoolYearIdFilter", schoolYearId);
        model.put("programTypeFilter", cleanProgram);
        model.put("statusFilter", cleanStatus);
        model.put("students", students);
        model.put("schools", schools);
        model.put("staffOptions", staffOptions);
        model.put("actorUserId", actor);
        model.put("today", LocalDate.now().toString());
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.STABILITY));
        return web.page("sped/stability_index", model);
    }

    @PostMapping("/special-programs/stability/intake")
    @AuditsStudentAccess(action = "saved_stability_case")
    public ModelAndView intakeStabilityCase(
            @RequestParam(name = "studentId") long studentId,
            @RequestParam(name = "schoolYearId", required = false) String schoolYearId,
            @RequestParam(name = "programType") String programType,
            @RequestParam(name = "identifiedOn", required = false) String identifiedOn,
            @RequestParam(name = "nighttimeResidenceCode", required = false) String nighttimeResidenceCode,
            @RequestParam(name = "unaccompaniedYouth", required = false) String unaccompaniedYouth,
            @RequestParam(name = "schoolOfOriginId", required = false) String schoolOfOriginId,
            @RequestParam(name = "bestInterestDeterminedOn", required = false) String bestInterestDeterminedOn,
            @RequestParam(name = "linkedTransportArrangementId", required = false) String linkedTransportArrangementId,
            @RequestParam(name = "liaisonUserId", required = false) String liaisonUserId,
            @RequestParam(name = "notesPlaintext", required = false) String notesPlaintext,
            HttpServletRequest request,
            HttpServletResponse response) {
        return createStabilityCase(
                studentId,
                schoolYearId,
                programType,
                identifiedOn,
                nighttimeResidenceCode,
                unaccompaniedYouth,
                schoolOfOriginId,
                bestInterestDeterminedOn,
                linkedTransportArrangementId,
                liaisonUserId,
                notesPlaintext,
                request,
                response);
    }

    @PostMapping("/students/{studentId}/special-programs/stability")
    @AuditsStudentAccess(action = "saved_stability_case")
    public ModelAndView createStabilityCase(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "schoolYearId", required = false) String schoolYearId,
            @RequestParam(name = "programType") String programType,
            @RequestParam(name = "identifiedOn", required = false) String identifiedOn,
            @RequestParam(name = "nighttimeResidenceCode", required = false) String nighttimeResidenceCode,
            @RequestParam(name = "unaccompaniedYouth", required = false) String unaccompaniedYouth,
            @RequestParam(name = "schoolOfOriginId", required = false) String schoolOfOriginId,
            @RequestParam(name = "bestInterestDeterminedOn", required = false) String bestInterestDeterminedOn,
            @RequestParam(name = "linkedTransportArrangementId", required = false) String linkedTransportArrangementId,
            @RequestParam(name = "liaisonUserId", required = false) String liaisonUserId,
            @RequestParam(name = "notesPlaintext", required = false) String notesPlaintext,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        stabilityAccessService.requireProgramManageAccess(ds, actor, programType);

        liaisonService().createCase(
                ds,
                web.tenant().slug(),
                actor,
                new CreateStabilityCaseCommand(
                        studentId,
                        SpedWeb.parseLongOrNull(schoolYearId),
                        programType,
                        SpedWeb.parseDateOrNull(identifiedOn),
                        SpedWeb.clean(nighttimeResidenceCode),
                        SpedWeb.ticked(unaccompaniedYouth),
                        SpedWeb.parseLongOrNull(schoolOfOriginId),
                        SpedWeb.parseDateOrNull(bestInterestDeterminedOn),
                        SpedWeb.parseLongOrNull(linkedTransportArrangementId),
                        SpedWeb.parseLongOrNull(liaisonUserId),
                        notesPlaintext));

        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STABILITY, "Sealed stability case encrypted and saved.");
        return web.redirect("/special-programs/stability");
    }

    @GetMapping("/students/{studentId}/special-programs/stability/{caseId}")
    @AuditsStudentAccess(action = "decrypted_stability_case")
    public ModelAndView stabilityCaseDetail(
            @PathVariable("studentId") long studentId,
            @PathVariable("caseId") long caseId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        StabilityAccessDecision decision = stabilityAccessService.requireCaseReadAccess(ds, actor, caseId);
        DecryptedStabilityCase detail = liaisonService().decryptCase(ds, web.tenant().slug(), actor, caseId);
        if (detail.summary().studentId() != studentId) {
            throw new SpedNotFoundException("Stability case " + caseId + " not found for student " + studentId);
        }

        List<SpedWeb.SchoolOption> schools = decision.canManageCase() ? SpedWeb.listSchools(ds, null) : List.of();
        List<SpedWeb.StaffOption> grantableStaff =
                (decision.canManageCase() || decision.canManageGrants()) ? SpedWeb.listActiveStaff(ds) : List.of();
        String defaultGrantExpiry = DATETIME_LOCAL_UTC.format(Instant.now().plus(7, ChronoUnit.DAYS));

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/students/" + studentId + "/special-programs/stability/" + caseId);
        model.put("detail", detail);
        model.put("decision", decision);
        model.put("schools", schools);
        model.put("grantableStaff", grantableStaff);
        model.put("today", LocalDate.now().toString());
        model.put("defaultGrantExpiry", defaultGrantExpiry);
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.STABILITY));
        return web.page("sped/stability_detail", model);
    }

    @PostMapping("/students/{studentId}/special-programs/stability/{caseId}")
    @AuditsStudentAccess(action = "saved_stability_case")
    public ModelAndView updateStabilityCase(
            @PathVariable("studentId") long studentId,
            @PathVariable("caseId") long caseId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "exitedOn", required = false) String exitedOn,
            @RequestParam(name = "nighttimeResidenceCode", required = false) String nighttimeResidenceCode,
            @RequestParam(name = "unaccompaniedYouth", required = false) String unaccompaniedYouth,
            @RequestParam(name = "unaccompaniedYouthPresent", required = false) String unaccompaniedYouthPresent,
            @RequestParam(name = "schoolOfOriginId", required = false) String schoolOfOriginId,
            @RequestParam(name = "bestInterestDeterminedOn", required = false) String bestInterestDeterminedOn,
            @RequestParam(name = "linkedTransportArrangementId", required = false) String linkedTransportArrangementId,
            @RequestParam(name = "liaisonUserId", required = false) String liaisonUserId,
            @RequestParam(name = "notesPlaintext", required = false) String notesPlaintext,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        stabilityAccessService.requireCaseManageAccess(ds, actor, caseId);

        DecryptedStabilityCase existing = liaisonService().decryptCase(ds, web.tenant().slug(), actor, caseId);
        if (existing.summary().studentId() != studentId) {
            throw new SpedNotFoundException("Stability case " + caseId + " not found for student " + studentId);
        }

        liaisonService().updateCase(
                ds,
                web.tenant().slug(),
                actor,
                caseId,
                new UpdateStabilityCaseCommand(
                        status,
                        SpedWeb.parseDateOrNull(exitedOn),
                        nighttimeResidenceCode,
                        SpedWeb.parseOptionalBoolean(unaccompaniedYouth, unaccompaniedYouthPresent),
                        SpedWeb.parseLongOrNull(schoolOfOriginId),
                        SpedWeb.parseDateOrNull(bestInterestDeterminedOn),
                        SpedWeb.parseLongOrNull(linkedTransportArrangementId),
                        SpedWeb.parseLongOrNull(liaisonUserId),
                        notesPlaintext));

        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STABILITY, "Sealed stability case re-encrypted and updated.");
        return web.redirect("/students/" + studentId + "/special-programs/stability/" + caseId);
    }

    @PostMapping("/students/{studentId}/special-programs/stability/{caseId}/close")
    @AuditsStudentAccess(action = "saved_stability_case")
    public ModelAndView closeStabilityCase(
            @PathVariable("studentId") long studentId,
            @PathVariable("caseId") long caseId,
            @RequestParam(name = "exitedOn", required = false) String exitedOn,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        stabilityAccessService.requireCaseManageAccess(ds, actor, caseId);

        DecryptedStabilityCase existing = liaisonService().decryptCase(ds, web.tenant().slug(), actor, caseId);
        if (existing.summary().studentId() != studentId) {
            throw new SpedNotFoundException("Stability case " + caseId + " not found for student " + studentId);
        }

        liaisonService().closeCase(ds, actor, caseId, SpedWeb.parseDateOrNull(exitedOn));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STABILITY, "Sealed stability case ended.");
        return web.redirect("/students/" + studentId + "/special-programs/stability/" + caseId);
    }

    @PostMapping("/students/{studentId}/special-programs/stability/{caseId}/grants")
    @AuditsStudentAccess(action = "granted_stability_access")
    public ModelAndView grantStabilityAccess(
            @PathVariable("studentId") long studentId,
            @PathVariable("caseId") long caseId,
            @RequestParam(name = "targetUserId") long targetUserId,
            @RequestParam(name = "expiresAt", required = false) String expiresAt,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        stabilityAccessService.requireGrantManageAccess(ds, actor, caseId);

        DecryptedStabilityCase existing = liaisonService().decryptCase(ds, web.tenant().slug(), actor, caseId);
        if (existing.summary().studentId() != studentId) {
            throw new SpedNotFoundException("Stability case " + caseId + " not found for student " + studentId);
        }

        Instant parsedExpiresAt = SpedWeb.parseInstantOrNull(expiresAt);
        if (expiresAt != null && !expiresAt.isBlank() && parsedExpiresAt == null) {
            throw new SpedValidationException("Invalid expiresAt timestamp");
        }

        liaisonService().grantAccess(ds, actor, caseId, new GrantStabilityAccessCommand(targetUserId, parsedExpiresAt));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STABILITY, "Time-limited Tier-3B read access granted.");
        return web.redirect("/students/" + studentId + "/special-programs/stability/" + caseId);
    }

    @PostMapping("/students/{studentId}/special-programs/stability/{caseId}/grants/{grantId}/revoke")
    @AuditsStudentAccess(action = "granted_stability_access")
    public ModelAndView revokeStabilityAccess(
            @PathVariable("studentId") long studentId,
            @PathVariable("caseId") long caseId,
            @PathVariable("grantId") long grantId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        stabilityAccessService.requireGrantManageAccess(ds, actor, caseId);

        DecryptedStabilityCase existing = liaisonService().decryptCase(ds, web.tenant().slug(), actor, caseId);
        if (existing.summary().studentId() != studentId) {
            throw new SpedNotFoundException("Stability case " + caseId + " not found for student " + studentId);
        }

        liaisonService().revokeAccess(ds, actor, caseId, grantId);
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STABILITY, "Tier-3B access grant revoked.");
        return web.redirect("/students/" + studentId + "/special-programs/stability/" + caseId);
    }
}
