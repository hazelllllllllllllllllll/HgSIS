package org.hydrogen.web.athletics;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.athletics.AthleticsAccessService;
import org.hydrogen.domain.athletics.AthleticsModels;
import org.hydrogen.domain.athletics.AthleticsModels.ActivityTeamRow;
import org.hydrogen.domain.athletics.AthleticsModels.AddRosterMemberRequest;
import org.hydrogen.domain.athletics.AthleticsModels.AthleticClearanceRow;
import org.hydrogen.domain.athletics.AthleticsModels.CoachSheetRow;
import org.hydrogen.domain.athletics.AthleticsModels.EligibilityAuditRunDetail;
import org.hydrogen.domain.athletics.AthleticsModels.EligibilityAuditRunRow;
import org.hydrogen.domain.athletics.AthleticsModels.EligibilityAuditStudentRow;
import org.hydrogen.domain.athletics.AthleticsModels.RosterMemberRow;
import org.hydrogen.domain.athletics.AthleticsModels.SaveTeamRequest;
import org.hydrogen.domain.athletics.AthleticsModels.SchoolAccess;
import org.hydrogen.domain.athletics.AthleticsModels.UpdateRosterStatusRequest;
import org.hydrogen.domain.athletics.AthleticsModels.UpsertClearanceRequest;
import org.hydrogen.domain.athletics.AthleticsRosterAndClearanceService;
import org.hydrogen.domain.athletics.MhsaaEligibilityAuditService;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for the Athletic Director &amp; Coach MHSAA Eligibility Console
 * ({@code /athletics}, {@code /athletics/teams}, {@code /athletics/teams/{id}},
 * {@code /athletics/teams/{id}/roster}, {@code /athletics/teams/{id}/roster/{memberId}/status},
 * {@code /athletics/clearances}, {@code /athletics/audit}, {@code /athletics/audit/run},
 * and printable/CSV {@code /athletics/coach-sheet}).
 *
 * <p>Security, FERPA &amp; Stigma-Guard invariants:
 * <ul>
 *   <li>Carries {@link AuditsStudentAccess} on the controller and every handler, enforces
 *       {@code Cache-Control: private, no-store} with {@code Vary: Cookie}, requires an authenticated
 *       actor ({@code 401}), and enforces school-scoped {@code athletics.manage},
 *       {@code athletics.clearances_verify}, or {@code athletics.coach_sheet} permissions ({@code 403}).</li>
 *   <li>All POST routes enforce Spring Security CSRF tokens and validate school scope.</li>
 *   <li>Never exposes clinical notes, medical diagnoses, fee dollar balances, or fee waiver grounds;
 *       renders only {@code cleared}/{@code expiring_soon}/{@code expired}/{@code missing} clearance badges
 *       and stigma-free boolean {@code fee_cleared} indicators.</li>
 *   <li>Page titles never contain student names; rendered student names and SIS IDs carry
 *       {@code data-pii-blur}.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "athletics_eligibility")
public class AthleticsEligibilityController {

    private static final DateTimeFormatter TIMESTAMP_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm", Locale.US);
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ISO_LOCAL_DATE;

    /** Selectable school year option. */
    public record SchoolYearChoice(long id, String name, boolean current, LocalDate startsOn, LocalDate endsOn) {}

    /** Selectable staff member for team coach assignment. */
    public record StaffChoice(long id, String displayName) {}

    /** Selectable student at the active school for roster and clearance forms. */
    public record StudentChoice(long id, String sisId, String displayName, String gradeLevel) {}

    /** Selectable V028 pay-to-participate program option (name/level only; never amounts). */
    public record FeeProgramChoice(long id, String label) {}

    /** Summary counts for clearance statuses across the school year. */
    public record ClearanceSummary(int total, int cleared, int expiringSoon, int expired, int missing) {}

    /** Human-readable team type choices matching {@link AthleticsModels#VALID_TEAM_TYPES}. */
    public static final List<String[]> UI_TEAM_TYPES = List.of(
            new String[] {AthleticsModels.TEAM_TYPE_ATHLETICS, "Athletics"},
            new String[] {AthleticsModels.TEAM_TYPE_CLUB, "Club"},
            new String[] {AthleticsModels.TEAM_TYPE_PERFORMING_ARTS, "Performing Arts"});

    /** Human-readable season choices matching {@link AthleticsModels#VALID_SEASONS}. */
    public static final List<String[]> UI_SEASONS = List.of(
            new String[] {AthleticsModels.SEASON_FALL, "Fall"},
            new String[] {AthleticsModels.SEASON_WINTER, "Winter"},
            new String[] {AthleticsModels.SEASON_SPRING, "Spring"},
            new String[] {AthleticsModels.SEASON_YEAR_ROUND, "Year-Round"});

    /** Human-readable competition level choices matching {@link AthleticsModels#VALID_LEVELS}. */
    public static final List<String[]> UI_LEVELS = List.of(
            new String[] {AthleticsModels.LEVEL_VARSITY, "Varsity"},
            new String[] {AthleticsModels.LEVEL_JV, "Junior Varsity"},
            new String[] {AthleticsModels.LEVEL_FRESHMAN, "Freshman"},
            new String[] {AthleticsModels.LEVEL_MIDDLE_SCHOOL, "Middle School"},
            new String[] {AthleticsModels.LEVEL_CLUB, "Club"},
            new String[] {AthleticsModels.LEVEL_ALL_GRADES, "All Grades"});

    /** Human-readable roster status choices matching {@link AthleticsModels#VALID_ROSTER_STATUSES}. */
    public static final List<String[]> UI_ROSTER_STATUSES = List.of(
            new String[] {AthleticsModels.ROSTER_ACTIVE, "Active"},
            new String[] {AthleticsModels.ROSTER_PROBATION, "Probation"},
            new String[] {AthleticsModels.ROSTER_SUSPENDED, "Suspended"},
            new String[] {AthleticsModels.ROSTER_CUT, "Cut"},
            new String[] {AthleticsModels.ROSTER_WITHDRAWN, "Withdrawn"});

    /** Human-readable clearance status filter choices. */
    public static final List<String[]> UI_CLEARANCE_STATUSES = List.of(
            new String[] {AthleticsModels.CLEARANCE_CLEARED, "Cleared"},
            new String[] {AthleticsModels.CLEARANCE_EXPIRING_SOON, "Expiring Soon"},
            new String[] {AthleticsModels.CLEARANCE_EXPIRED, "Expired"},
            new String[] {AthleticsModels.CLEARANCE_MISSING, "Missing"});

    /** Human-readable eligibility status filter choices. */
    public static final List<String[]> UI_ELIGIBILITY_STATUSES = List.of(
            new String[] {AthleticsModels.ELIGIBILITY_ELIGIBLE, "Eligible"},
            new String[] {AthleticsModels.ELIGIBILITY_PROBATION, "Probation"},
            new String[] {AthleticsModels.ELIGIBILITY_INELIGIBLE, "Ineligible"});

    private final TenantPoolManager pools;
    private final AthleticsAccessService accessService;
    private final AthleticsRosterAndClearanceService rosterService;
    private final MhsaaEligibilityAuditService auditService;
    private final SchoolDirectory schoolDirectory;

    @Autowired
    public AthleticsEligibilityController(
            TenantPoolManager pools,
            AthleticsAccessService accessService,
            AthleticsRosterAndClearanceService rosterService,
            MhsaaEligibilityAuditService auditService,
            ObjectProvider<SchoolDirectory> schoolDirectoryProvider) {
        this(
                pools,
                accessService,
                rosterService,
                auditService,
                schoolDirectoryProvider != null
                        ? schoolDirectoryProvider.getIfAvailable(SchoolDirectory::new)
                        : new SchoolDirectory());
    }

    public AthleticsEligibilityController(
            TenantPoolManager pools,
            AthleticsAccessService accessService,
            AthleticsRosterAndClearanceService rosterService,
            MhsaaEligibilityAuditService auditService,
            SchoolDirectory schoolDirectory) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.rosterService = Objects.requireNonNull(rosterService, "rosterService");
        this.auditService = Objects.requireNonNull(auditService, "auditService");
        this.schoolDirectory = Objects.requireNonNull(schoolDirectory, "schoolDirectory");
    }

    @ExceptionHandler(SecurityException.class)
    public void handleSecurityException(SecurityException ex) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
    }

    // ---- AD & Activities Overview Dashboard (/athletics) -----------------------------------------------

    @GetMapping("/athletics")
    @AuditsStudentAccess(action = "athletics_eligibility")
    public String overview(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "teamType", defaultValue = "all") String teamType,
            @RequestParam(name = "season", defaultValue = "all") String season,
            @RequestParam(name = "showInactive", defaultValue = "false") boolean showInactive,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        SchoolAccess access = requireAnyAccess(ds, actor, resolvedSchoolId);

        List<SchoolYearChoice> schoolYears = loadSchoolYears(ds);
        long resolvedYearId = resolveSchoolYearId(ds, schoolYears, schoolYearId);
        String schoolYearName = schoolYearNameFor(schoolYears, resolvedYearId);

        String cleanTeamType = normalizeFilter(teamType, AthleticsModels.VALID_TEAM_TYPES);
        String cleanSeason = normalizeFilter(season, AthleticsModels.VALID_SEASONS);

        List<ActivityTeamRow> teams;
        ClearanceSummary clearanceSummary;
        Optional<EligibilityAuditRunDetail> latestAudit;
        try {
            teams = rosterService.listTeams(
                    ds, actor, resolvedSchoolId, resolvedYearId, cleanTeamType, cleanSeason, !showInactive);
            List<AthleticClearanceRow> allClearances = rosterService.listClearances(
                    ds, actor, resolvedSchoolId, resolvedYearId, "all", null);
            clearanceSummary = summarizeClearances(allClearances);
            latestAudit = auditService.getLatestAuditRun(ds, actor, resolvedSchoolId);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }

        int totalActiveRoster = teams.stream()
                .filter(ActivityTeamRow::active)
                .mapToInt(ActivityTeamRow::activeRosterCount)
                .sum();
        int activeTeamsCount = (int) teams.stream().filter(ActivityTeamRow::active).count();

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("schoolYears", schoolYears);
        model.addAttribute("selectedSchoolYearId", resolvedYearId);
        model.addAttribute("schoolYearName", schoolYearName);
        model.addAttribute("teamTypeFilter", cleanTeamType);
        model.addAttribute("seasonFilter", cleanSeason);
        model.addAttribute("showInactive", showInactive);
        model.addAttribute("teams", teams);
        model.addAttribute("activeTeamsCount", activeTeamsCount);
        model.addAttribute("totalActiveRoster", totalActiveRoster);
        model.addAttribute("clearanceSummary", clearanceSummary);
        model.addAttribute("latestAuditRun", latestAudit.map(EligibilityAuditRunDetail::run).orElse(null));
        model.addAttribute("coaches", access.canManage() ? loadStaffChoices(ds, resolvedSchoolId) : List.of());
        model.addAttribute("feePrograms", access.canManage() ? loadFeeProgramChoices(ds, resolvedSchoolId) : List.of());
        model.addAttribute("defaultAuditWeekOf", currentWeekMonday().toString());
        model.addAttribute("notice", clean(notice));
        model.addAttribute("error", clean(error));
        return "athletics/index";
    }

    // ---- Create / Update / Toggle Team (POST /athletics/teams) -----------------------------------------

    @PostMapping("/athletics/teams")
    @AuditsStudentAccess(action = "athletics_eligibility")
    public String saveTeam(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "teamId", required = false) Long teamId,
            @RequestParam(name = "toggleActive", required = false) Boolean toggleActive,
            @RequestParam(name = "teamType", required = false) String teamType,
            @RequestParam(name = "seasonCode", required = false) String seasonCode,
            @RequestParam(name = "name", required = false) String name,
            @RequestParam(name = "levelCode", required = false) String levelCode,
            @RequestParam(name = "coachUserId", required = false) Long coachUserId,
            @RequestParam(name = "feeAthleticProgramId", required = false) Long feeAthleticProgramId,
            @RequestParam(name = "mhsaaCreditPctMin", required = false) String mhsaaCreditPctMinRaw,
            @RequestParam(name = "minGpa", required = false) String minGpaRaw,
            @RequestParam(name = "requiresPhysical", defaultValue = "false") boolean requiresPhysical,
            @RequestParam(name = "active", defaultValue = "true") boolean active,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        requireManageAccess(ds, actor, resolvedSchoolId);

        long effectiveYearId = (schoolYearId != null && schoolYearId > 0)
                ? schoolYearId
                : rosterService.resolveCurrentSchoolYearId(ds);

        redirect.addAttribute("schoolId", resolvedSchoolId);
        redirect.addAttribute("schoolYearId", effectiveYearId);

        try {
            if (teamId != null && teamId > 0 && toggleActive != null) {
                ActivityTeamRow updated = rosterService.setTeamActive(ds, actor, teamId, toggleActive);
                redirect.addAttribute(
                        "notice",
                        updated.active()
                                ? "Activated team " + updated.name() + "."
                                : "Deactivated team " + updated.name() + ".");
                if ("team".equalsIgnoreCase(clean(returnTo))) {
                    return "redirect:/athletics/teams/" + teamId;
                }
                return "redirect:/athletics";
            }

            BigDecimal creditMin = parseOptionalDecimal(
                    mhsaaCreditPctMinRaw, AthleticsModels.DEFAULT_MHSAA_CREDIT_PCT_MIN, "MHSAA credit minimum");
            BigDecimal gpaMin = parseOptionalDecimal(
                    minGpaRaw, AthleticsModels.DEFAULT_MIN_GPA, "Minimum GPA");
            Long resolvedCoach = (coachUserId != null && coachUserId > 0) ? coachUserId : null;
            Long resolvedFeeProgram = (feeAthleticProgramId != null && feeAthleticProgramId > 0)
                    ? feeAthleticProgramId
                    : null;

            SaveTeamRequest req = new SaveTeamRequest(
                    resolvedSchoolId,
                    effectiveYearId,
                    teamType,
                    seasonCode,
                    name,
                    levelCode,
                    resolvedCoach,
                    resolvedFeeProgram,
                    creditMin,
                    gpaMin,
                    requiresPhysical,
                    active);

            if (teamId != null && teamId > 0) {
                ActivityTeamRow updated = rosterService.updateTeam(ds, actor, teamId, req);
                redirect.addAttribute("notice", "Updated team " + updated.name() + ".");
                if ("team".equalsIgnoreCase(clean(returnTo))) {
                    return "redirect:/athletics/teams/" + updated.id();
                }
            } else {
                ActivityTeamRow created = rosterService.createTeam(ds, actor, req);
                redirect.addAttribute("notice", "Created team " + created.name() + ".");
            }
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addAttribute("error", ex.getMessage());
            if (teamId != null && teamId > 0 && "team".equalsIgnoreCase(clean(returnTo))) {
                return "redirect:/athletics/teams/" + teamId;
            }
        }
        return "redirect:/athletics";
    }

    // ---- Team Roster Detail (/athletics/teams/{id}) ----------------------------------------------------

    @GetMapping("/athletics/teams/{id}")
    @AuditsStudentAccess(action = "athletics_eligibility")
    public String teamDetail(
            @PathVariable("id") long teamId,
            @RequestParam(name = "rosterStatus", defaultValue = "all") String rosterStatus,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        ActivityTeamRow team;
        try {
            team = rosterService.getTeam(ds, actor, teamId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Team not found."));
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        SchoolAccess access = requireAnyAccess(ds, actor, team.schoolId());

        String cleanStatus = normalizeFilter(rosterStatus, AthleticsModels.VALID_ROSTER_STATUSES);
        List<RosterMemberRow> allRoster;
        List<RosterMemberRow> roster;
        try {
            allRoster = rosterService.listTeamRoster(ds, actor, teamId, "all");
            roster = "all".equals(cleanStatus)
                    ? allRoster
                    : rosterService.listTeamRoster(ds, actor, teamId, cleanStatus);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }

        int activeCount = (int) allRoster.stream()
                .filter(m -> AthleticsModels.ROSTER_ACTIVE.equals(m.rosterStatus()))
                .count();
        int clearedPhysicalCount = (int) allRoster.stream()
                .filter(m -> AthleticsModels.CLEARANCE_CLEARED.equals(m.clearanceStatus()))
                .count();
        int feeClearedCount = (int) allRoster.stream()
                .filter(RosterMemberRow::feeCleared)
                .count();
        int attentionCount = (int) allRoster.stream()
                .filter(m -> !AthleticsModels.CLEARANCE_CLEARED.equals(m.clearanceStatus())
                        || !m.feeCleared()
                        || AthleticsModels.ELIGIBILITY_INELIGIBLE.equals(m.latestEligibilityStatus()))
                .count();

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        populateShellAttributes(model, tenant, visibleSchools, team.schoolId(), access, request);
        model.addAttribute("team", team);
        model.addAttribute("roster", roster);
        model.addAttribute("rosterTotalCount", allRoster.size());
        model.addAttribute("activeCount", activeCount);
        model.addAttribute("clearedPhysicalCount", clearedPhysicalCount);
        model.addAttribute("feeClearedCount", feeClearedCount);
        model.addAttribute("attentionCount", attentionCount);
        model.addAttribute("rosterStatusFilter", cleanStatus);
        model.addAttribute("students", access.canManage()
                ? loadStudentChoices(ds, team.schoolId(), team.schoolYearId())
                : List.of());
        model.addAttribute("coaches", access.canManage() ? loadStaffChoices(ds, team.schoolId()) : List.of());
        model.addAttribute("feePrograms", access.canManage() ? loadFeeProgramChoices(ds, team.schoolId()) : List.of());
        model.addAttribute("todayIso", LocalDate.now(SchedulingClock.districtZone()).toString());
        model.addAttribute("notice", clean(notice));
        model.addAttribute("error", clean(error));
        return "athletics/team";
    }

    // ---- Add Student to Team Roster (POST /athletics/teams/{id}/roster) --------------------------------

    @PostMapping("/athletics/teams/{id}/roster")
    @AuditsStudentAccess(action = "athletics_eligibility")
    public String addRosterMember(
            @PathVariable("id") long teamId,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "rosterStatus", defaultValue = AthleticsModels.ROSTER_ACTIVE) String rosterStatus,
            @RequestParam(name = "joinedOn", required = false) String joinedOnRaw,
            @RequestParam(name = "jerseyNumber", required = false) String jerseyNumber,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        ActivityTeamRow team;
        try {
            team = rosterService.getTeam(ds, actor, teamId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Team not found."));
            requireManageAccess(ds, actor, team.schoolId());
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }

        if (studentId == null || studentId <= 0) {
            redirect.addAttribute("error", "Select a student to add to the roster.");
            return "redirect:/athletics/teams/" + teamId;
        }

        try {
            LocalDate joinedOn = parseOptionalDate(joinedOnRaw, "Joined date");
            rosterService.addRosterMember(
                    ds,
                    actor,
                    new AddRosterMemberRequest(
                            teamId,
                            studentId,
                            rosterStatus,
                            joinedOn,
                            clean(jerseyNumber),
                            clean(notes)));
            redirect.addAttribute("notice", "Added student to roster.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/athletics/teams/" + teamId;
    }

    // ---- Update Roster Member Status (POST /athletics/teams/{id}/roster/{memberId}/status) -------------

    @PostMapping("/athletics/teams/{id}/roster/{memberId}/status")
    @AuditsStudentAccess(action = "athletics_eligibility")
    public String updateRosterStatus(
            @PathVariable("id") long teamId,
            @PathVariable("memberId") long memberId,
            @RequestParam(name = "rosterStatus", required = false) String rosterStatus,
            @RequestParam(name = "leftOn", required = false) String leftOnRaw,
            @RequestParam(name = "jerseyNumber", required = false) String jerseyNumber,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        ActivityTeamRow team;
        try {
            team = rosterService.getTeam(ds, actor, teamId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Team not found."));
            requireManageAccess(ds, actor, team.schoolId());
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }

        verifyRosterMemberBelongsToTeam(ds, teamId, memberId);

        try {
            LocalDate leftOn = parseOptionalDate(leftOnRaw, "Left date");
            rosterService.updateRosterMemberStatus(
                    ds,
                    actor,
                    memberId,
                    new UpdateRosterStatusRequest(
                            rosterStatus,
                            leftOn,
                            clean(jerseyNumber),
                            clean(notes)));
            redirect.addAttribute("notice", "Updated roster status.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/athletics/teams/" + teamId;
    }

    // ---- Non-Clinical Clearances Console (GET/POST /athletics/clearances) ------------------------------

    @GetMapping("/athletics/clearances")
    @AuditsStudentAccess(action = "athletics_eligibility")
    public String clearances(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "status", defaultValue = "all") String status,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        SchoolAccess access = requireAnyAccess(ds, actor, resolvedSchoolId);

        List<SchoolYearChoice> schoolYears = loadSchoolYears(ds);
        long resolvedYearId = resolveSchoolYearId(ds, schoolYears, schoolYearId);
        String schoolYearName = schoolYearNameFor(schoolYears, resolvedYearId);
        LocalDate april15Cutoff = april15CutoffFor(schoolYears, resolvedYearId);

        String cleanStatus = normalizeFilter(status, AthleticsModels.VALID_CLEARANCE_STATUSES);
        List<AthleticClearanceRow> allRows;
        List<AthleticClearanceRow> filteredRows;
        try {
            allRows = rosterService.listClearances(ds, actor, resolvedSchoolId, resolvedYearId, "all", null);
            filteredRows = "all".equals(cleanStatus)
                    ? allRows
                    : allRows.stream().filter(r -> cleanStatus.equals(r.clearanceStatus())).toList();
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("schoolYears", schoolYears);
        model.addAttribute("selectedSchoolYearId", resolvedYearId);
        model.addAttribute("schoolYearName", schoolYearName);
        model.addAttribute("april15Cutoff", april15Cutoff);
        model.addAttribute("statusFilter", cleanStatus);
        model.addAttribute("clearanceSummary", summarizeClearances(allRows));
        model.addAttribute("clearances", filteredRows);
        model.addAttribute("students", access.canVerifyClearances()
                ? loadStudentChoices(ds, resolvedSchoolId, resolvedYearId)
                : List.of());
        model.addAttribute("todayIso", LocalDate.now(SchedulingClock.districtZone()).toString());
        model.addAttribute("notice", clean(notice));
        model.addAttribute("error", clean(error));
        return "athletics/clearances";
    }

    @PostMapping("/athletics/clearances")
    @AuditsStudentAccess(action = "athletics_eligibility")
    public String saveClearance(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "physicalExamDate", required = false) String physicalExamDateRaw,
            @RequestParam(name = "physicalExpiresOn", required = false) String physicalExpiresOnRaw,
            @RequestParam(name = "concussionAckOn", required = false) String concussionAckOnRaw,
            @RequestParam(name = "parentConsentOn", required = false) String parentConsentOnRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        requireClearancesAccess(ds, actor, resolvedSchoolId);

        long effectiveYearId = (schoolYearId != null && schoolYearId > 0)
                ? schoolYearId
                : rosterService.resolveCurrentSchoolYearId(ds);

        redirect.addAttribute("schoolId", resolvedSchoolId);
        redirect.addAttribute("schoolYearId", effectiveYearId);

        if (studentId == null || studentId <= 0) {
            redirect.addAttribute("error", "Select a student before saving clearance dates.");
            return "redirect:/athletics/clearances";
        }

        try {
            LocalDate examDate = parseOptionalDate(physicalExamDateRaw, "Physical exam date");
            LocalDate expiresOn = parseOptionalDate(physicalExpiresOnRaw, "Physical expiration date");
            LocalDate concussionOn = parseOptionalDate(concussionAckOnRaw, "Concussion acknowledgment date");
            LocalDate consentOn = parseOptionalDate(parentConsentOnRaw, "Parent consent date");

            AthleticClearanceRow saved = rosterService.upsertClearance(
                    ds,
                    actor,
                    resolvedSchoolId,
                    new UpsertClearanceRequest(
                            studentId,
                            effectiveYearId,
                            examDate,
                            expiresOn,
                            concussionOn,
                            consentOn));
            redirect.addAttribute(
                    "notice",
                    "Saved clearance record. Status: " + clearanceLabel(saved.clearanceStatus()) + ".");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/athletics/clearances";
    }

    // ---- MHSAA Eligibility Audits (GET /athletics/audit & POST /athletics/audit/run) -------------------

    @GetMapping("/athletics/audit")
    @AuditsStudentAccess(action = "athletics_eligibility")
    public String audit(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "runId", required = false) Long runId,
            @RequestParam(name = "teamId", required = false) Long teamId,
            @RequestParam(name = "eligibilityStatus", defaultValue = "all") String eligibilityStatus,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        SchoolAccess access = requireAnyAccess(ds, actor, resolvedSchoolId);

        List<SchoolYearChoice> schoolYears = loadSchoolYears(ds);
        long resolvedYearId = resolveSchoolYearId(ds, schoolYears, schoolYearId);
        String schoolYearName = schoolYearNameFor(schoolYears, resolvedYearId);
        String cleanEligibility = normalizeFilter(eligibilityStatus, AthleticsModels.VALID_ELIGIBILITY_STATUSES);
        Long resolvedTeamId = (teamId != null && teamId > 0) ? teamId : null;

        List<EligibilityAuditRunRow> runs;
        List<ActivityTeamRow> teams;
        EligibilityAuditRunDetail selectedDetail = null;
        try {
            runs = auditService.listAuditRuns(ds, actor, resolvedSchoolId, resolvedYearId, 30);
            teams = rosterService.listTeams(ds, actor, resolvedSchoolId, resolvedYearId, "all", "all", true);
            if (runId != null && runId > 0) {
                selectedDetail = auditService.getAuditRun(ds, actor, runId)
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Audit run not found."));
                if (selectedDetail.run().schoolId() != resolvedSchoolId) {
                    throw new ResponseStatusException(
                            HttpStatus.FORBIDDEN, "Audit run does not belong to the selected school.");
                }
            } else if (!runs.isEmpty()) {
                selectedDetail = auditService.getAuditRun(ds, actor, runs.getFirst().id()).orElse(null);
            } else {
                selectedDetail = auditService.getLatestAuditRun(ds, actor, resolvedSchoolId).orElse(null);
            }
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }

        List<EligibilityAuditStudentRow> filteredRows = selectedDetail == null
                ? List.of()
                : selectedDetail.rows().stream()
                        .filter(r -> resolvedTeamId == null || r.teamId() == resolvedTeamId)
                        .filter(r -> "all".equals(cleanEligibility)
                                || cleanEligibility.equals(r.eligibilityStatus()))
                        .toList();

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("schoolYears", schoolYears);
        model.addAttribute("selectedSchoolYearId", resolvedYearId);
        model.addAttribute("schoolYearName", schoolYearName);
        model.addAttribute("runs", runs);
        model.addAttribute("teams", teams);
        model.addAttribute("selectedRun", selectedDetail != null ? selectedDetail.run() : null);
        model.addAttribute("auditRows", filteredRows);
        model.addAttribute("selectedTeamId", resolvedTeamId);
        model.addAttribute("eligibilityFilter", cleanEligibility);
        model.addAttribute("defaultAuditWeekOf", currentWeekMonday().toString());
        model.addAttribute("notice", clean(notice));
        model.addAttribute("error", clean(error));
        return "athletics/audit";
    }

    @PostMapping("/athletics/audit/run")
    @AuditsStudentAccess(action = "athletics_eligibility")
    public String runManualAudit(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "auditWeekOf", required = false) String auditWeekOfRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        requireManageAccess(ds, actor, resolvedSchoolId);

        redirect.addAttribute("schoolId", resolvedSchoolId);
        if (schoolYearId != null && schoolYearId > 0) {
            redirect.addAttribute("schoolYearId", schoolYearId);
        }

        try {
            LocalDate weekOf = parseOptionalDate(auditWeekOfRaw, "Audit week date");
            if (weekOf == null) {
                weekOf = currentWeekMonday();
            }
            EligibilityAuditRunDetail detail = auditService.runWeeklyAudit(
                    ds, resolvedSchoolId, weekOf, actor, AthleticsModels.TRIGGER_MANUAL);
            redirect.addAttribute("runId", detail.run().id());
            redirect.addAttribute("schoolYearId", detail.run().schoolYearId());
            redirect.addAttribute(
                    "notice",
                    "Completed MHSAA audit for week of " + detail.run().auditWeekOf()
                            + ": " + detail.run().eligibleCount() + " eligible, "
                            + detail.run().probationCount() + " probation, "
                            + detail.run().ineligibleCount() + " ineligible.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/athletics/audit";
    }

    // ---- Printable & CSV Coach & AD Eligibility Sheet (GET /athletics/coach-sheet) ---------------------

    @GetMapping("/athletics/coach-sheet")
    @AuditsStudentAccess(action = "athletics_eligibility")
    public Object coachSheet(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "teamId", required = false) Long teamId,
            @RequestParam(name = "runId", required = false) Long runId,
            @RequestParam(name = "status", defaultValue = "all") String status,
            @RequestParam(name = "format", defaultValue = "html") String format,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        SchoolAccess access = requireCoachSheetAccess(ds, actor, resolvedSchoolId);

        Long resolvedTeamId = (teamId != null && teamId > 0) ? teamId : null;
        Long resolvedRunId = (runId != null && runId > 0) ? runId : null;
        String cleanStatus = normalizeFilter(status, AthleticsModels.VALID_ELIGIBILITY_STATUSES);

        List<CoachSheetRow> allRows;
        List<ActivityTeamRow> teams;
        List<EligibilityAuditRunRow> runs;
        ActivityTeamRow selectedTeam = null;
        EligibilityAuditRunRow selectedRun = null;
        try {
            if (resolvedTeamId != null) {
                selectedTeam = rosterService.getTeam(ds, actor, resolvedTeamId)
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Team not found."));
                if (selectedTeam.schoolId() != resolvedSchoolId) {
                    throw new ResponseStatusException(
                            HttpStatus.FORBIDDEN, "Team does not belong to the selected school.");
                }
            }
            if (resolvedRunId != null) {
                EligibilityAuditRunDetail runDetail = auditService.getAuditRun(ds, actor, resolvedRunId)
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Audit run not found."));
                if (runDetail.run().schoolId() != resolvedSchoolId) {
                    throw new ResponseStatusException(
                            HttpStatus.FORBIDDEN, "Audit run does not belong to the selected school.");
                }
                selectedRun = runDetail.run();
            }

            long currentYearId = rosterService.resolveCurrentSchoolYearId(ds);
            teams = rosterService.listTeams(ds, actor, resolvedSchoolId, currentYearId, "all", "all", true);
            runs = auditService.listAuditRuns(ds, actor, resolvedSchoolId, null, 20);
            if (selectedRun == null && !runs.isEmpty()) {
                selectedRun = runs.getFirst();
            }
            allRows = rosterService.loadCoachEligibilitySheet(
                    ds, actor, resolvedSchoolId, resolvedTeamId, resolvedRunId);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }

        List<CoachSheetRow> filteredRows = "all".equals(cleanStatus)
                ? allRows
                : allRows.stream().filter(r -> cleanStatus.equals(r.eligibilityStatus())).toList();

        if ("csv".equalsIgnoreCase(clean(format))) {
            byte[] csvBytes = buildCoachSheetCsv(filteredRows);
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.CONTENT_TYPE, "text/csv; charset=utf-8");
            headers.setCacheControl("private, no-store");
            headers.setVary(List.of("Cookie"));
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename("coach-eligibility-sheet.csv")
                    .build());
            return ResponseEntity.ok().headers(headers).body(csvBytes);
        }

        int eligibleCount = (int) allRows.stream()
                .filter(r -> AthleticsModels.ELIGIBILITY_ELIGIBLE.equals(r.eligibilityStatus()))
                .count();
        int probationCount = (int) allRows.stream()
                .filter(r -> AthleticsModels.ELIGIBILITY_PROBATION.equals(r.eligibilityStatus()))
                .count();
        int ineligibleCount = (int) allRows.stream()
                .filter(r -> AthleticsModels.ELIGIBILITY_INELIGIBLE.equals(r.eligibilityStatus()))
                .count();

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        ModelAndView mav = new ModelAndView("athletics/coach_sheet");
        mav.addObject("districtName", tenant.displayName());
        mav.addObject("schoolName", schoolNameFor(visibleSchools, resolvedSchoolId));
        mav.addObject("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        mav.addObject("currentPath", requestPath(request));
        mav.addObject("schools", visibleSchools);
        mav.addObject("selectedSchoolId", resolvedSchoolId);
        mav.addObject("access", access);
        mav.addObject("teams", teams);
        mav.addObject("runs", runs);
        mav.addObject("selectedTeamId", resolvedTeamId);
        mav.addObject("selectedTeam", selectedTeam);
        mav.addObject("selectedRunId", resolvedRunId);
        mav.addObject("selectedRun", selectedRun);
        mav.addObject("statusFilter", cleanStatus);
        mav.addObject("rows", filteredRows);
        mav.addObject("totalCount", allRows.size());
        mav.addObject("eligibleCount", eligibleCount);
        mav.addObject("probationCount", probationCount);
        mav.addObject("ineligibleCount", ineligibleCount);
        mav.addObject("generatedOn", LocalDate.now(SchedulingClock.districtZone()).toString());
        return mav;
    }

    // ---- Stigma-Free CSV Builder -----------------------------------------------------------------------

    static byte[] buildCoachSheetCsv(List<CoachSheetRow> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append("Team,Type,Season,Level,Student,SIS ID,Grade,Roster Status,Clearance Status,")
                .append("Physical Expires,Fee Cleared,Eligibility Status,Credit Pass %,Term GPA,Flags\r\n");
        for (CoachSheetRow row : rows) {
            String flags = row.reasonCodes().isEmpty()
                    ? ""
                    : String.join("; ", row.reasonCodes().stream()
                            .map(AthleticsEligibilityController::reasonCodeLabel)
                            .toList());
            appendCsvCell(sb, row.teamName());
            sb.append(',');
            appendCsvCell(sb, teamTypeLabel(row.teamType()));
            sb.append(',');
            appendCsvCell(sb, seasonLabel(row.seasonCode()));
            sb.append(',');
            appendCsvCell(sb, levelLabel(row.levelCode()));
            sb.append(',');
            appendCsvCell(sb, row.studentName());
            sb.append(',');
            appendCsvCell(sb, row.studentSisId() != null ? row.studentSisId() : "");
            sb.append(',');
            appendCsvCell(sb, row.gradeLevel() != null ? row.gradeLevel() : "");
            sb.append(',');
            appendCsvCell(sb, rosterStatusLabel(row.rosterStatus()));
            sb.append(',');
            appendCsvCell(sb, row.clearanceStatus());
            sb.append(',');
            appendCsvCell(sb, row.physicalExpiresOn() != null ? row.physicalExpiresOn().toString() : "");
            sb.append(',');
            appendCsvCell(sb, row.feeCleared() ? "cleared" : "pending");
            sb.append(',');
            appendCsvCell(sb, row.eligibilityStatus());
            sb.append(',');
            appendCsvCell(sb, row.creditPassPct() != null ? formatPercent(row.creditPassPct()) : "");
            sb.append(',');
            appendCsvCell(sb, row.termGpa() != null ? formatGpa(row.termGpa()) : "");
            sb.append(',');
            appendCsvCell(sb, flags);
            sb.append("\r\n");
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void appendCsvCell(StringBuilder sb, String raw) {
        String value = raw == null ? "" : raw;
        if (!value.isEmpty()) {
            char first = value.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                value = "'" + value;
            }
        }
        boolean needsQuotes = value.indexOf(',') >= 0
                || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0;
        if (needsQuotes) {
            sb.append('"').append(value.replace("\"", "\"\"")).append('"');
        } else {
            sb.append(value);
        }
    }

    // ---- Access & School Scoping Helpers ---------------------------------------------------------------

    private List<Long> requireAccessibleSchools(DataSource ds, long actor) {
        List<Long> ids = accessService.accessibleSchoolIds(ds, actor);
        if (ids.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to access Athletics & Eligibility.");
        }
        return ids;
    }

    private static long resolveSchoolId(List<Long> accessibleIds, Long requested) {
        if (requested != null) {
            if (requested <= 0 || !accessibleIds.contains(requested)) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN, "Not authorized to access Athletics & Eligibility for this school.");
            }
            return requested;
        }
        return accessibleIds.getFirst();
    }

    private SchoolAccess requireAnyAccess(DataSource ds, long actor, long schoolId) {
        SchoolAccess access = accessService.accessForSchool(ds, actor, schoolId);
        if (!access.hasAnyAccess()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to access Athletics & Eligibility for this school.");
        }
        return access;
    }

    private SchoolAccess requireManageAccess(DataSource ds, long actor, long schoolId) {
        SchoolAccess access = accessService.accessForSchool(ds, actor, schoolId);
        if (!access.canManage()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to manage teams, rosters, or audits for this school.");
        }
        return access;
    }

    private SchoolAccess requireCoachSheetAccess(DataSource ds, long actor, long schoolId) {
        SchoolAccess access = accessService.accessForSchool(ds, actor, schoolId);
        if (!access.canViewCoachSheet() && !access.canManage()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to view the Coach Eligibility Sheet for this school.");
        }
        return access;
    }

    private SchoolAccess requireClearancesAccess(DataSource ds, long actor, long schoolId) {
        SchoolAccess access = accessService.accessForSchool(ds, actor, schoolId);
        if (!access.canVerifyClearances()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to verify athletic clearances for this school.");
        }
        return access;
    }

    private void verifyRosterMemberBelongsToTeam(DataSource ds, long teamId, long memberId) {
        Integer matches = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.activity_roster_members WHERE id = ? AND team_id = ?")
                .params(memberId, teamId)
                .query(Integer.class)
                .single();
        if (matches == null || matches == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Roster member not found on this team.");
        }
    }

    private List<SchoolOption> visibleSchools(DataSource ds, List<Long> accessibleIds) {
        Set<Long> allowed = Set.copyOf(accessibleIds);
        return schoolDirectory.active(ds).stream()
                .filter(s -> allowed.contains(s.id()))
                .toList();
    }

    private void populateShellAttributes(
            Model model,
            TenantDescriptor tenant,
            List<SchoolOption> visibleSchools,
            long resolvedSchoolId,
            SchoolAccess access,
            HttpServletRequest request) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolNameFor(visibleSchools, resolvedSchoolId));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", resolvedSchoolId);
        model.addAttribute("access", access);
    }

    // ---- Reference Lookups (Non-Clinical, Non-Financial) -----------------------------------------------

    private static List<SchoolYearChoice> loadSchoolYears(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, name, is_current, starts_on, ends_on
                        FROM dbo.school_years
                        ORDER BY is_current DESC, starts_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearChoice(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getBoolean("is_current"),
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate()))
                .list();
    }

    private long resolveSchoolYearId(DataSource ds, List<SchoolYearChoice> years, Long requested) {
        if (requested != null && requested > 0) {
            for (SchoolYearChoice year : years) {
                if (year.id() == requested) {
                    return requested;
                }
            }
        }
        if (!years.isEmpty()) {
            return years.getFirst().id();
        }
        return rosterService.resolveCurrentSchoolYearId(ds);
    }

    private static String schoolYearNameFor(List<SchoolYearChoice> years, long id) {
        for (SchoolYearChoice y : years) {
            if (y.id() == id) {
                return y.name();
            }
        }
        return "Current Year";
    }

    private static LocalDate april15CutoffFor(List<SchoolYearChoice> years, long id) {
        for (SchoolYearChoice y : years) {
            if (y.id() == id && y.startsOn() != null) {
                return AthleticsModels.mhsaaApril15Cutoff(y.startsOn());
            }
        }
        return LocalDate.of(LocalDate.now(SchedulingClock.districtZone()).getYear(), 4, 15);
    }

    private static List<StaffChoice> loadStaffChoices(DataSource ds, long schoolId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT u.id, u.display_name
                        FROM dbo.users AS u
                        JOIN dbo.user_role_assignments AS ura ON ura.user_id = u.id
                        WHERE u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                        ORDER BY u.display_name ASC, u.id ASC
                        """)
                .param(schoolId)
                .query((rs, n) -> new StaffChoice(rs.getLong("id"), rs.getString("display_name")))
                .list();
    }

    private static List<StudentChoice> loadStudentChoices(DataSource ds, long schoolId, long schoolYearId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (300) s.id, s.sis_id,
                               (s.last_name COLLATE DATABASE_DEFAULT + N', ' + s.first_name COLLATE DATABASE_DEFAULT) AS display_name,
                               s.grade_level
                        FROM dbo.students AS s
                        WHERE s.status COLLATE DATABASE_DEFAULT = N'active'
                          AND (
                              s.school_id = ?
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.enrollments AS e
                                  WHERE e.student_id = s.id
                                    AND e.school_id = ?
                                    AND (e.school_year_id = ? OR e.end_date IS NULL)
                              )
                          )
                        ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC
                        """)
                .params(schoolId, schoolId, schoolYearId)
                .query((rs, n) -> new StudentChoice(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        rs.getString("display_name"),
                        rs.getString("grade_level")))
                .list();
    }

    private static List<FeeProgramChoice> loadFeeProgramChoices(DataSource ds, long schoolId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT p.id, p.sport_name, p.level_code
                        FROM dbo.fee_athletic_programs AS p
                        WHERE p.school_id = ?
                          AND p.active = 1
                        ORDER BY p.sport_name ASC, p.level_code ASC, p.id ASC
                        """)
                .param(schoolId)
                .query((rs, n) -> new FeeProgramChoice(
                        rs.getLong("id"),
                        rs.getString("sport_name") + " (" + levelLabel(rs.getString("level_code")) + ")"))
                .list();
    }

    private static ClearanceSummary summarizeClearances(List<AthleticClearanceRow> rows) {
        int cleared = 0;
        int expiring = 0;
        int expired = 0;
        int missing = 0;
        for (AthleticClearanceRow row : rows) {
            switch (row.clearanceStatus()) {
                case AthleticsModels.CLEARANCE_CLEARED -> cleared++;
                case AthleticsModels.CLEARANCE_EXPIRING_SOON -> expiring++;
                case AthleticsModels.CLEARANCE_EXPIRED -> expired++;
                default -> missing++;
            }
        }
        return new ClearanceSummary(rows.size(), cleared, expiring, expired, missing);
    }

    // ---- Request, Date & Number Parsing Helpers --------------------------------------------------------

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

    private static String schoolNameFor(List<SchoolOption> schools, long schoolId) {
        for (SchoolOption option : schools) {
            if (option.id() == schoolId) {
                return option.name();
            }
        }
        return "School";
    }

    private static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String normalizeFilter(String raw, Set<String> allowed) {
        String c = clean(raw);
        if (c == null || "all".equalsIgnoreCase(c)) {
            return "all";
        }
        String lower = c.toLowerCase(Locale.ROOT);
        return allowed.contains(lower) ? lower : "all";
    }

    private static LocalDate parseOptionalDate(String raw, String label) {
        String c = clean(raw);
        if (c == null) {
            return null;
        }
        try {
            return LocalDate.parse(c, DATE_FMT);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(label + " must be a valid YYYY-MM-DD date.");
        }
    }

    private static BigDecimal parseOptionalDecimal(String raw, BigDecimal defaultValue, String label) {
        String c = clean(raw);
        if (c == null) {
            return defaultValue;
        }
        try {
            return new BigDecimal(c);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " must be a valid number.");
        }
    }

    private static LocalDate currentWeekMonday() {
        return LocalDate.now(SchedulingClock.districtZone())
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    // ---- Static CSP-Safe Template Formatting Helpers ---------------------------------------------------

    public static String teamTypeLabel(String teamType) {
        if (teamType == null) {
            return "Athletics";
        }
        return switch (teamType.trim().toLowerCase(Locale.ROOT)) {
            case AthleticsModels.TEAM_TYPE_ATHLETICS -> "Athletics";
            case AthleticsModels.TEAM_TYPE_CLUB -> "Club";
            case AthleticsModels.TEAM_TYPE_PERFORMING_ARTS -> "Performing Arts";
            default -> teamType;
        };
    }

    public static String seasonLabel(String seasonCode) {
        if (seasonCode == null) {
            return "—";
        }
        return switch (seasonCode.trim().toLowerCase(Locale.ROOT)) {
            case AthleticsModels.SEASON_FALL -> "Fall";
            case AthleticsModels.SEASON_WINTER -> "Winter";
            case AthleticsModels.SEASON_SPRING -> "Spring";
            case AthleticsModels.SEASON_YEAR_ROUND -> "Year-Round";
            default -> seasonCode;
        };
    }

    public static String levelLabel(String levelCode) {
        if (levelCode == null) {
            return "—";
        }
        return switch (levelCode.trim().toLowerCase(Locale.ROOT)) {
            case AthleticsModels.LEVEL_VARSITY -> "Varsity";
            case AthleticsModels.LEVEL_JV -> "Junior Varsity";
            case AthleticsModels.LEVEL_FRESHMAN -> "Freshman";
            case AthleticsModels.LEVEL_MIDDLE_SCHOOL -> "Middle School";
            case AthleticsModels.LEVEL_CLUB -> "Club";
            case AthleticsModels.LEVEL_ALL_GRADES -> "All Grades";
            default -> levelCode;
        };
    }

    public static String rosterStatusLabel(String status) {
        if (status == null) {
            return "—";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case AthleticsModels.ROSTER_ACTIVE -> "Active";
            case AthleticsModels.ROSTER_PROBATION -> "Probation";
            case AthleticsModels.ROSTER_SUSPENDED -> "Suspended";
            case AthleticsModels.ROSTER_CUT -> "Cut";
            case AthleticsModels.ROSTER_WITHDRAWN -> "Withdrawn";
            default -> status;
        };
    }

    public static String rosterStatusChipClass(String status) {
        if (status == null) {
            return "ath-chip--neutral";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case AthleticsModels.ROSTER_ACTIVE -> "ath-chip--ok";
            case AthleticsModels.ROSTER_PROBATION -> "ath-chip--warn";
            case AthleticsModels.ROSTER_SUSPENDED -> "ath-chip--danger";
            default -> "ath-chip--neutral";
        };
    }

    public static String clearanceLabel(String status) {
        if (status == null) {
            return "Missing";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case AthleticsModels.CLEARANCE_CLEARED -> "Cleared";
            case AthleticsModels.CLEARANCE_EXPIRING_SOON -> "Expiring Soon";
            case AthleticsModels.CLEARANCE_EXPIRED -> "Expired";
            case AthleticsModels.CLEARANCE_MISSING -> "Missing";
            default -> "Missing";
        };
    }

    public static String clearanceChipClass(String status) {
        if (status == null) {
            return "ath-chip--danger";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case AthleticsModels.CLEARANCE_CLEARED -> "ath-chip--ok";
            case AthleticsModels.CLEARANCE_EXPIRING_SOON -> "ath-chip--warn";
            case AthleticsModels.CLEARANCE_EXPIRED, AthleticsModels.CLEARANCE_MISSING -> "ath-chip--danger";
            default -> "ath-chip--danger";
        };
    }

    public static String eligibilityLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Not Audited";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case AthleticsModels.ELIGIBILITY_ELIGIBLE -> "Eligible";
            case AthleticsModels.ELIGIBILITY_PROBATION -> "Probation";
            case AthleticsModels.ELIGIBILITY_INELIGIBLE -> "Ineligible";
            default -> status;
        };
    }

    public static String eligibilityChipClass(String status) {
        if (status == null || status.isBlank()) {
            return "ath-chip--neutral";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case AthleticsModels.ELIGIBILITY_ELIGIBLE -> "ath-chip--ok";
            case AthleticsModels.ELIGIBILITY_PROBATION -> "ath-chip--warn";
            case AthleticsModels.ELIGIBILITY_INELIGIBLE -> "ath-chip--danger";
            default -> "ath-chip--neutral";
        };
    }

    public static String eligibilityRowClass(String status) {
        if (AthleticsModels.ELIGIBILITY_INELIGIBLE.equals(status)) {
            return "ath-row--danger";
        }
        if (AthleticsModels.ELIGIBILITY_PROBATION.equals(status)) {
            return "ath-row--warn";
        }
        return "";
    }

    public static String triggerSourceLabel(String triggerSource) {
        if (AthleticsModels.TRIGGER_SCHEDULED.equalsIgnoreCase(triggerSource)) {
            return "Weekly Scheduled";
        }
        if (AthleticsModels.TRIGGER_MANUAL.equalsIgnoreCase(triggerSource)) {
            return "Manual";
        }
        return triggerSource == null ? "—" : triggerSource;
    }

    public static String reasonCodeLabel(String code) {
        if (code == null || code.isBlank()) {
            return "";
        }
        return switch (code.trim().toLowerCase(Locale.ROOT)) {
            case AthleticsModels.REASON_CREDIT_LOAD_BELOW_MIN -> "Credit Load Below Min";
            case AthleticsModels.REASON_GPA_BELOW_MIN -> "GPA Below Min";
            case AthleticsModels.REASON_CLEARANCE_MISSING -> "Clearance Missing";
            case AthleticsModels.REASON_CLEARANCE_EXPIRED -> "Clearance Expired";
            case AthleticsModels.REASON_CLEARANCE_EXPIRING_SOON -> "Physical Expiring Soon";
            case AthleticsModels.REASON_FEE_PENDING -> "Fee Pending";
            case AthleticsModels.REASON_ROSTER_PROBATION -> "Roster Probation";
            case AthleticsModels.REASON_ROSTER_SUSPENDED -> "Roster Suspended";
            default -> code;
        };
    }

    public static String formatDate(LocalDate date) {
        return date == null ? "—" : DATE_FMT.format(date);
    }

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TIMESTAMP_FMT.format(instant.atZone(SchedulingClock.districtZone()));
    }

    public static String formatPercent(BigDecimal value) {
        if (value == null) {
            return "—";
        }
        return value.setScale(1, RoundingMode.HALF_UP).toPlainString() + "%";
    }

    public static String formatGpa(BigDecimal value) {
        if (value == null) {
            return "—";
        }
        return value.setScale(3, RoundingMode.HALF_UP).toPlainString();
    }

    public static String formatCredits(BigDecimal value) {
        if (value == null) {
            return "0.00";
        }
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }
}
