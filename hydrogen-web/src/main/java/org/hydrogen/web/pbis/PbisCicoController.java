package org.hydrogen.web.pbis;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.pbis.PbisAccessService;
import org.hydrogen.domain.pbis.PbisCicoService;
import org.hydrogen.domain.pbis.PbisModels;
import org.hydrogen.domain.pbis.PbisModels.CicoCheckinRow;
import org.hydrogen.domain.pbis.PbisModels.CicoMtssPlanSummary;
import org.hydrogen.domain.pbis.PbisModels.CicoPeriodScore;
import org.hydrogen.domain.pbis.PbisModels.CicoTenDayTrend;
import org.hydrogen.domain.pbis.PbisModels.RosterStudentTile;
import org.hydrogen.domain.pbis.PbisModels.SaveCicoCheckinRequest;
import org.hydrogen.domain.pbis.PbisModels.SchoolAccess;
import org.hydrogen.domain.pbis.PbisService;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for Daily PBIS Check-In / Check-Out (CICO) point sheets and 10-day trend tracking
 * ({@code GET /pbis/cico} and {@code POST /pbis/cico/{studentId}/checkin}).
 *
 * <p>Security &amp; FERPA invariants:
 * <ul>
 *   <li>Every route carries {@link AuditsStudentAccess}, enforces {@code Cache-Control: private, no-store}
 *       with {@code Vary: Cookie}, requires an authenticated actor ({@code 401}), and enforces school-scoped
 *       {@code pbis.award} permissions ({@code 403}).</li>
 *   <li>All POST mutations require Spring Security CSRF tokens and validate school scope.</li>
 *   <li>Page titles never contain student names; all student names and IDs carry {@code data-pii-blur}.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "pbis.cico")
public class PbisCicoController {

    private static final DateTimeFormatter CLOCK_FMT = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final DateTimeFormatter SHORT_DATE_FMT = DateTimeFormatter.ofPattern("MMM d", Locale.US);

    private static final Pattern LABEL_IDX = Pattern.compile("^periodLabel\\[(\\d+)]$");
    private static final Pattern EARNED_IDX = Pattern.compile("^periodEarned\\[(\\d+)]$");
    private static final Pattern POSSIBLE_IDX = Pattern.compile("^periodPossible\\[(\\d+)]$");
    private static final Pattern NOTE_IDX = Pattern.compile("^periodNote\\[(\\d+)]$");

    private static final List<String> DEFAULT_PERIODS = List.of(
            "Period 1", "Period 2", "Period 3", "Period 4", "Period 5", "Period 6");

    private final TenantPoolManager pools;
    private final PbisAccessService accessService;
    private final PbisService pbisService;
    private final PbisCicoService cicoService;
    private final SchoolDirectory schoolDirectory;

    @Autowired
    public PbisCicoController(
            TenantPoolManager pools,
            PbisAccessService accessService,
            PbisService pbisService,
            PbisCicoService cicoService,
            ObjectProvider<SchoolDirectory> schoolDirectoryProvider) {
        this(
                pools,
                accessService,
                pbisService,
                cicoService,
                schoolDirectoryProvider != null
                        ? schoolDirectoryProvider.getIfAvailable(SchoolDirectory::new)
                        : new SchoolDirectory());
    }

    public PbisCicoController(
            TenantPoolManager pools,
            PbisAccessService accessService,
            PbisService pbisService,
            PbisCicoService cicoService,
            SchoolDirectory schoolDirectory) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.pbisService = Objects.requireNonNull(pbisService, "pbisService");
        this.cicoService = Objects.requireNonNull(cicoService, "cicoService");
        this.schoolDirectory = Objects.requireNonNull(schoolDirectory, "schoolDirectory");
    }

    @ExceptionHandler(SecurityException.class)
    public void handleSecurityException(SecurityException ex) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
    }

    @GetMapping("/pbis/cico")
    @AuditsStudentAccess(action = "pbis.cico.view")
    public String cicoDashboard(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "date", required = false) String dateParam,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        PbisController.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = PbisController.requireActor(request);

        List<Long> accessibleIds = accessService.accessibleSchoolIds(ds, actor);
        if (accessibleIds.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access PBIS CICO.");
        }
        long resolvedSchoolId = PbisController.resolveSchoolId(accessibleIds, schoolId);
        SchoolAccess access = accessService.accessForSchool(ds, actor, resolvedSchoolId);
        if (!access.canAward()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access PBIS CICO for this school.");
        }

        LocalDate today = LocalDate.now(SchedulingClock.districtZone());
        LocalDate checkinDate = parseDateOrDefault(dateParam, today);
        long schoolYearId = pbisService.resolveCurrentSchoolYearId(ds);
        String schoolYearName = PbisController.loadSchoolYearName(ds, schoolYearId);

        List<CicoMtssPlanSummary> activePlans;
        List<CicoCheckinRow> dailyCheckins;
        List<RosterStudentTile> schoolStudents;
        try {
            activePlans = cicoService.listActiveCicoMtssPlans(ds, actor, resolvedSchoolId, schoolYearId);
            dailyCheckins = cicoService.listSchoolCheckinsForDate(ds, actor, resolvedSchoolId, checkinDate);
            schoolStudents = pbisService.listSchoolStudentsForTap(
                    ds, actor, resolvedSchoolId, schoolYearId, null, 200);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }

        Long selectedStudentId = resolveSelectedStudent(studentId, activePlans, dailyCheckins, schoolStudents);
        CicoCheckinRow currentCheckin = null;
        CicoMtssPlanSummary selectedMtssPlan = null;
        CicoTenDayTrend tenDayTrend = null;
        List<CicoPeriodScore> editablePeriods = defaultPeriodRows();

        if (selectedStudentId != null) {
            try {
                currentCheckin = cicoService
                        .getDailyCheckin(ds, actor, resolvedSchoolId, selectedStudentId, checkinDate)
                        .orElse(null);
                selectedMtssPlan = cicoService
                        .findActiveCicoMtssPlanForStudent(ds, actor, resolvedSchoolId, schoolYearId, selectedStudentId)
                        .orElse(null);
                tenDayTrend = cicoService.getTenDayTrend(
                        ds, actor, resolvedSchoolId, schoolYearId, selectedStudentId, checkinDate);
                if (currentCheckin != null && !currentCheckin.periodScores().isEmpty()) {
                    editablePeriods = currentCheckin.periodScores();
                }
            } catch (SecurityException ex) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
            } catch (IllegalArgumentException ex) {
                selectedStudentId = null;
                if (PbisController.clean(error) == null) {
                    error = ex.getMessage();
                }
            }
        }

        BigDecimal activeGoalPct = currentCheckin != null
                ? currentCheckin.dailyGoalPct()
                : (selectedMtssPlan != null && selectedMtssPlan.targetScore() != null
                        ? clampGoalPct(selectedMtssPlan.targetScore())
                        : PbisModels.DEFAULT_CICO_GOAL_PCT);

        Set<Long> allowed = Set.copyOf(accessibleIds);
        List<SchoolOption> visibleSchools = schoolDirectory.active(ds).stream()
                .filter(s -> allowed.contains(s.id()))
                .toList();

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", PbisController.schoolNameFor(visibleSchools, resolvedSchoolId));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", PbisController.requestPath(request));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", resolvedSchoolId);
        model.addAttribute("access", access);
        model.addAttribute("schoolYearName", schoolYearName);
        model.addAttribute("checkinDate", checkinDate);
        model.addAttribute("activePlans", activePlans);
        model.addAttribute("dailyCheckins", dailyCheckins);
        model.addAttribute("schoolStudents", schoolStudents);
        model.addAttribute("selectedStudentId", selectedStudentId);
        model.addAttribute("currentCheckin", currentCheckin);
        model.addAttribute("selectedMtssPlan", selectedMtssPlan);
        model.addAttribute("tenDayTrend", tenDayTrend);
        model.addAttribute("editablePeriods", editablePeriods);
        model.addAttribute("activeGoalPct", activeGoalPct);
        model.addAttribute("notice", PbisController.clean(notice));
        model.addAttribute("error", PbisController.clean(error));
        return "pbis/cico";
    }

    @PostMapping("/pbis/cico/{studentId}/checkin")
    @AuditsStudentAccess(action = "pbis.cico.record")
    public String recordCheckin(
            @PathVariable("studentId") long studentId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        PbisController.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = PbisController.requireActor(request);

        if (studentId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid student.");
        }

        List<Long> accessibleIds = accessService.accessibleSchoolIds(ds, actor);
        if (accessibleIds.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to record PBIS CICO check-ins.");
        }
        Long requestedSchoolId = parsePositiveLongOrNull(form.get("schoolId"));
        long resolvedSchoolId = PbisController.resolveSchoolId(accessibleIds, requestedSchoolId);
        SchoolAccess access = accessService.accessForSchool(ds, actor, resolvedSchoolId);
        if (!access.canAward()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to record PBIS CICO check-ins for this school.");
        }

        LocalDate today = LocalDate.now(SchedulingClock.districtZone());
        LocalDate checkinDate = parseDateOrDefault(form.get("checkinDate"), today);
        long schoolYearId = pbisService.resolveCurrentSchoolYearId(ds);

        redirect.addAttribute("schoolId", resolvedSchoolId);
        redirect.addAttribute("date", checkinDate.toString());
        redirect.addAttribute("studentId", studentId);

        String action = PbisController.clean(form.get("action"));
        Long mtssPlanId = parsePositiveLongOrNull(form.get("mtssPlanId"));
        BigDecimal dailyGoalPct = parseOptionalGoalPct(form.get("dailyGoalPct"));
        LocalDate guardianSignedOn = parseDateOrNull(form.get("guardianSignedOn"));
        String notes = PbisController.clean(form.get("notes"));
        List<CicoPeriodScore> periodScores = parsePeriodScores(request, form);

        try {
            CicoCheckinRow saved;
            if ("morning".equalsIgnoreCase(action)) {
                saved = cicoService.recordMorningCheckin(
                        ds,
                        actor,
                        resolvedSchoolId,
                        schoolYearId,
                        studentId,
                        checkinDate,
                        mtssPlanId,
                        dailyGoalPct);
                redirect.addAttribute("notice", "Recorded AM check-in for " + checkinDate + ".");
            } else if ("afternoon".equalsIgnoreCase(action)) {
                saved = cicoService.recordAfternoonCheckout(
                        ds,
                        actor,
                        resolvedSchoolId,
                        schoolYearId,
                        studentId,
                        checkinDate,
                        periodScores,
                        dailyGoalPct,
                        guardianSignedOn,
                        notes);
                redirect.addAttribute(
                        "notice",
                        "Recorded PM check-out: " + saved.pointsEarned() + "/" + saved.pointsPossible()
                                + " pts (" + saved.achievedPct().toPlainString() + "% · "
                                + (saved.goalMet() ? "Goal met" : "Below goal") + ").");
            } else {
                Optional<CicoCheckinRow> existing = cicoService.getDailyCheckin(
                        ds, actor, resolvedSchoolId, studentId, checkinDate);
                boolean markAm = isTruthy(form.get("markMorningCheckin"));
                boolean markPm = isTruthy(form.get("markAfternoonCheckout"));
                Instant now = Instant.now();
                Instant amTs = existing.map(CicoCheckinRow::morningCheckedInAt).orElse(null);
                Instant pmTs = existing.map(CicoCheckinRow::afternoonCheckedOutAt).orElse(null);
                if (markAm && amTs == null) {
                    amTs = now;
                }
                if (markPm && pmTs == null) {
                    pmTs = now;
                }
                Long resolvedPlanId = mtssPlanId != null
                        ? mtssPlanId
                        : existing.map(CicoCheckinRow::mtssPlanId).orElse(null);

                saved = cicoService.saveDailyCheckin(
                        ds,
                        actor,
                        new SaveCicoCheckinRequest(
                                resolvedSchoolId,
                                schoolYearId,
                                studentId,
                                resolvedPlanId,
                                checkinDate,
                                dailyGoalPct != null
                                        ? dailyGoalPct
                                        : existing.map(CicoCheckinRow::dailyGoalPct)
                                                .orElse(PbisModels.DEFAULT_CICO_GOAL_PCT),
                                amTs,
                                pmTs,
                                periodScores,
                                guardianSignedOn,
                                notes));
                redirect.addAttribute(
                        "notice",
                        "Saved CICO point sheet: " + saved.pointsEarned() + "/" + saved.pointsPossible()
                                + " pts (" + saved.achievedPct().toPlainString() + "% · "
                                + (saved.goalMet() ? "Goal met" : "Below goal") + ").");
            }
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/pbis/cico";
    }

    // ---- Parsing & Formatting Helpers ----------------------------------------------------------------------

    static List<CicoPeriodScore> parsePeriodScores(HttpServletRequest request, Map<String, String> form) {
        Map<Integer, String> labels = new TreeMap<>();
        Map<Integer, Integer> earned = new TreeMap<>();
        Map<Integer, Integer> possible = new TreeMap<>();
        Map<Integer, String> notes = new TreeMap<>();

        for (Map.Entry<String, String> entry : form.entrySet()) {
            String key = entry.getKey();
            String val = entry.getValue();
            Matcher m = LABEL_IDX.matcher(key);
            if (m.matches()) {
                labels.put(Integer.parseInt(m.group(1)), PbisController.clean(val));
                continue;
            }
            m = EARNED_IDX.matcher(key);
            if (m.matches()) {
                Integer num = parseNonNegativeIntOrNull(val);
                if (num != null) {
                    earned.put(Integer.parseInt(m.group(1)), num);
                }
                continue;
            }
            m = POSSIBLE_IDX.matcher(key);
            if (m.matches()) {
                Integer num = parseNonNegativeIntOrNull(val);
                if (num != null) {
                    possible.put(Integer.parseInt(m.group(1)), num);
                }
                continue;
            }
            m = NOTE_IDX.matcher(key);
            if (m.matches()) {
                notes.put(Integer.parseInt(m.group(1)), PbisController.clean(val));
            }
        }

        if (!labels.isEmpty()) {
            List<CicoPeriodScore> result = new ArrayList<>(labels.size());
            for (Map.Entry<Integer, String> e : labels.entrySet()) {
                int idx = e.getKey();
                String label = e.getValue();
                if (label == null) {
                    continue;
                }
                int maxPts = possible.getOrDefault(idx, 2);
                int gotPts = earned.getOrDefault(idx, 0);
                result.add(new CicoPeriodScore(label, gotPts, maxPts, notes.get(idx)));
            }
            return result;
        }

        // Fallback for repeated multi-value params (e.g. periodLabel, periodEarned, periodPossible).
        String[] rawLabels = request.getParameterValues("periodLabel");
        String[] rawEarned = request.getParameterValues("periodEarned");
        String[] rawPossible = request.getParameterValues("periodPossible");
        String[] rawNotes = request.getParameterValues("periodNote");
        if (rawLabels == null || rawLabels.length == 0) {
            return List.of();
        }
        List<CicoPeriodScore> fallback = new ArrayList<>(rawLabels.length);
        for (int i = 0; i < rawLabels.length; i++) {
            String label = PbisController.clean(rawLabels[i]);
            if (label == null) {
                continue;
            }
            int maxPts = (rawPossible != null && i < rawPossible.length)
                    ? Objects.requireNonNullElse(parseNonNegativeIntOrNull(rawPossible[i]), 2)
                    : 2;
            int gotPts = (rawEarned != null && i < rawEarned.length)
                    ? Objects.requireNonNullElse(parseNonNegativeIntOrNull(rawEarned[i]), 0)
                    : 0;
            String note = (rawNotes != null && i < rawNotes.length) ? PbisController.clean(rawNotes[i]) : null;
            fallback.add(new CicoPeriodScore(label, gotPts, maxPts, note));
        }
        return fallback;
    }

    private static List<CicoPeriodScore> defaultPeriodRows() {
        List<CicoPeriodScore> rows = new ArrayList<>(DEFAULT_PERIODS.size());
        for (String label : DEFAULT_PERIODS) {
            rows.add(new CicoPeriodScore(label, 0, 2, null));
        }
        return rows;
    }

    private static Long resolveSelectedStudent(
            Long explicitStudentId,
            List<CicoMtssPlanSummary> activePlans,
            List<CicoCheckinRow> dailyCheckins,
            List<RosterStudentTile> schoolStudents) {
        if (explicitStudentId != null && explicitStudentId > 0) {
            return explicitStudentId;
        }
        if (!activePlans.isEmpty()) {
            return activePlans.getFirst().studentId();
        }
        if (!dailyCheckins.isEmpty()) {
            return dailyCheckins.getFirst().studentId();
        }
        if (!schoolStudents.isEmpty()) {
            return schoolStudents.getFirst().studentId();
        }
        return null;
    }

    private static BigDecimal clampGoalPct(BigDecimal raw) {
        BigDecimal scaled = raw.setScale(2, RoundingMode.HALF_UP);
        if (scaled.compareTo(BigDecimal.ZERO) < 0) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal hundred = new BigDecimal("100.00");
        return scaled.compareTo(hundred) > 0 ? hundred : scaled;
    }

    private static BigDecimal parseOptionalGoalPct(String raw) {
        String c = PbisController.clean(raw);
        if (c == null) {
            return null;
        }
        try {
            return new BigDecimal(c).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Daily goal percentage must be a valid number between 0 and 100.");
        }
    }

    private static LocalDate parseDateOrDefault(String raw, LocalDate fallback) {
        LocalDate parsed = parseDateOrNull(raw);
        return parsed != null ? parsed : fallback;
    }

    private static LocalDate parseDateOrNull(String raw) {
        String c = PbisController.clean(raw);
        if (c == null) {
            return null;
        }
        try {
            return LocalDate.parse(c);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static Long parsePositiveLongOrNull(String raw) {
        String c = PbisController.clean(raw);
        if (c == null) {
            return null;
        }
        try {
            long val = Long.parseLong(c);
            return val > 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Integer parseNonNegativeIntOrNull(String raw) {
        String c = PbisController.clean(raw);
        if (c == null) {
            return null;
        }
        try {
            int val = Integer.parseInt(c);
            return val >= 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean isTruthy(String raw) {
        if (raw == null) {
            return false;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return "true".equals(lower) || "1".equals(lower) || "on".equals(lower) || "yes".equals(lower);
    }

    public static String formatClock(Instant instant) {
        if (instant == null) {
            return "Not recorded";
        }
        return CLOCK_FMT.format(instant.atZone(SchedulingClock.districtZone()));
    }

    public static String formatShortDate(LocalDate date) {
        if (date == null) {
            return "—";
        }
        return SHORT_DATE_FMT.format(date);
    }
}
