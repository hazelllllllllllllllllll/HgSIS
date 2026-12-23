package org.hydrogen.web.schedulebuilder;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
import org.hydrogen.domain.schedulebuilder.FlexWinModels.AttendanceMarkEntry;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.CreateBlockRequest;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.FlexWinBlock;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.FlexWinOffering;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.GenerateOfferingsRequest;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.GenerateOfferingsResult;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.OfferingRosterDetail;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.SignupRequest;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.SignupResult;
import org.hydrogen.domain.schedulebuilder.FlexWinService;
import org.hydrogen.domain.schedulebuilder.MasterGridService;
import org.hydrogen.domain.schedulebuilder.MasterGridService.GridPeriodColumn;
import org.hydrogen.domain.schedulebuilder.MasterGridService.GridRoomLane;
import org.hydrogen.domain.schedulebuilder.MasterGridService.GridSectionCard;
import org.hydrogen.domain.schedulebuilder.MasterGridService.GridSnapshot;
import org.hydrogen.domain.schedulebuilder.MasterGridService.GridTeacherLane;
import org.hydrogen.domain.schedulebuilder.MasterGridService.SolverRunRecord;
import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SolverDiagnostics;
import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SolverMode;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.PeriodOption;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.StudentOption;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.TeacherOption;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderService;
import org.hydrogen.domain.scheduling.SchedulingScopeService.SchoolScope;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Web controller for the interactive Master Schedule Grid Board ({@code /scheduling/builder/scenarios/{id}/grid})
 * and rotating Flex/WIN Period Management &amp; Roll-Call Attendance ({@code /scheduling/flex-win/**}) ({@code V093}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "accessed_master_grid_flex_win")
public class MasterGridAndFlexWinController {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern STATUS_PARAM = Pattern.compile("^status\\[(\\d+)]$");

    private final TenantPoolManager pools;
    private final MasterGridService gridService;
    private final FlexWinService flexWinService;
    private final ScheduleBuilderService scheduleBuilderService;
    private final SchoolDirectory schools;

    public MasterGridAndFlexWinController(
            TenantPoolManager pools,
            MasterGridService gridService,
            FlexWinService flexWinService,
            ScheduleBuilderService scheduleBuilderService,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.gridService = Objects.requireNonNull(gridService, "gridService");
        this.flexWinService = Objects.requireNonNull(flexWinService, "flexWinService");
        this.scheduleBuilderService = Objects.requireNonNull(scheduleBuilderService, "scheduleBuilderService");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    // ---- View models for JTE templates (pre-computed so JTE never mutates local vars) ------------------

    public record GridBoardCell(
            long bellPeriodId,
            String periodCode,
            List<GridSectionCard> cards,
            boolean hasCollision) {

        public GridBoardCell {
            cards = cards == null ? List.of() : List.copyOf(cards);
        }
    }

    public record GridBoardRow(
            String rowKey,
            String rowLabel,
            int sectionCount,
            List<GridBoardCell> cells) {

        public GridBoardRow {
            cells = cells == null ? List.of() : List.copyOf(cells);
        }
    }

    public record FlexWinMetrics(
            int activeBlocks,
            int totalOfferings,
            int openOfferings,
            int totalEnrolled,
            int totalMandates) {}

    // ---- Master Schedule Grid Board --------------------------------------------------------------------

    @GetMapping("/scheduling/builder/scenarios/{id}/grid")
    @AuditsStudentAccess(action = "viewed_master_schedule_grid")
    public String gridBoard(
            @PathVariable("id") long id,
            @RequestParam(name = "axis", defaultValue = "teacher") String axis,
            @RequestParam(name = "day", required = false) String dayFilter,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);

        GridSnapshot snapshot;
        try {
            snapshot = gridService.getGridSnapshot(ds, userId, id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Scenario not found"));
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }

        String normalizedAxis = "room".equalsIgnoreCase(axis) ? "room" : "teacher";
        String normalizedDay = normalizeDayFilter(dayFilter);

        List<GridBoardRow> boardRows = buildBoardRows(snapshot, normalizedAxis, normalizedDay);
        int lockedCount = (int) snapshot.sections().stream().filter(GridSectionCard::locked).count();
        int collisionCardCount = (int) snapshot.sections().stream().filter(GridSectionCard::hasCollision).count();
        SolverDiagnostics latestDiagnostics = parseDiagnostics(
                snapshot.latestSolverRun() != null ? snapshot.latestSolverRun().diagnosticsJson() : null);

        populateShell(model, tenant, req, snapshot.summary().schoolName());
        model.addAttribute("snapshot", snapshot);
        model.addAttribute("axis", normalizedAxis);
        model.addAttribute("dayFilter", normalizedDay);
        model.addAttribute("boardRows", boardRows);
        model.addAttribute("lockedCount", lockedCount);
        model.addAttribute("collisionCardCount", collisionCardCount);
        model.addAttribute("latestDiagnostics", latestDiagnostics);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "schedulebuilder/grid";
    }

    @PostMapping("/scheduling/builder/scenarios/{id}/grid/move")
    @AuditsStudentAccess(action = "moved_master_grid_section")
    public String moveSection(
            @PathVariable("id") long id,
            @RequestParam("sectionId") long sectionId,
            @RequestParam("bellPeriodId") long bellPeriodId,
            @RequestParam(name = "rotationDayCode", required = false) String rotationDayCode,
            @RequestParam(name = "teacherUserId", required = false) String teacherUserIdRaw,
            @RequestParam(name = "room", required = false) String room,
            @RequestParam(name = "axis", defaultValue = "teacher") String axis,
            @RequestParam(name = "day", required = false) String dayFilter,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        String normalizedAxis = "room".equalsIgnoreCase(axis) ? "room" : "teacher";
        String normalizedDay = normalizeDayFilter(dayFilter);

        try {
            Long teacherUserId = parseOptionalLong(teacherUserIdRaw);
            GridSectionCard moved = gridService.moveSection(
                    ds, userId, id, sectionId, bellPeriodId, rotationDayCode, teacherUserId, room);
            String msg = "Moved " + moved.courseCode() + " #" + moved.sectionNumber()
                    + " to " + moved.periodCode() + " (" + moved.dayDisplay() + ").";
            return "redirect:" + gridUrl(id, normalizedAxis, normalizedDay, "notice", msg);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:" + gridUrl(id, normalizedAxis, normalizedDay, "error", ex.getMessage());
        }
    }

    @PostMapping("/scheduling/builder/scenarios/{id}/grid/lock")
    @AuditsStudentAccess(action = "toggled_master_grid_section_lock")
    public String toggleLock(
            @PathVariable("id") long id,
            @RequestParam("sectionId") long sectionId,
            @RequestParam("locked") boolean locked,
            @RequestParam(name = "axis", defaultValue = "teacher") String axis,
            @RequestParam(name = "day", required = false) String dayFilter,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        String normalizedAxis = "room".equalsIgnoreCase(axis) ? "room" : "teacher";
        String normalizedDay = normalizeDayFilter(dayFilter);

        try {
            GridSectionCard card = gridService.toggleSectionLock(ds, userId, id, sectionId, locked);
            String msg = (card.locked() ? "Pinned " : "Unpinned ")
                    + card.courseCode() + " #" + card.sectionNumber() + ".";
            return "redirect:" + gridUrl(id, normalizedAxis, normalizedDay, "notice", msg);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:" + gridUrl(id, normalizedAxis, normalizedDay, "error", ex.getMessage());
        }
    }

    @PostMapping("/scheduling/builder/scenarios/{id}/grid/solve")
    @AuditsStudentAccess(action = "ran_master_schedule_solver")
    public String runSolver(
            @PathVariable("id") long id,
            @RequestParam(name = "mode", defaultValue = "place_and_load") String mode,
            @RequestParam(name = "axis", defaultValue = "teacher") String axis,
            @RequestParam(name = "day", required = false) String dayFilter,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        String normalizedAxis = "room".equalsIgnoreCase(axis) ? "room" : "teacher";
        String normalizedDay = normalizeDayFilter(dayFilter);

        try {
            SolverMode solverMode = SolverMode.fromDb(mode);
            SolverRunRecord run = gridService.runSolverAndPersist(ds, userId, id, solverMode);
            String msg = "Auto-Solve complete: placed " + run.primaryPlaced() + "/" + run.primaryTotal()
                    + " primary requests (" + run.placementRatePct().toPlainString() + "%), moved "
                    + run.sectionsMoved() + " section(s), seat-load variance "
                    + run.loadVariance().toPlainString() + ".";
            return "redirect:" + gridUrl(id, normalizedAxis, normalizedDay, "notice", msg);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:" + gridUrl(id, normalizedAxis, normalizedDay, "error", ex.getMessage());
        }
    }

    // ---- Flex/WIN Catalog, Offerings & Sign-Up ---------------------------------------------------------

    @GetMapping("/scheduling/flex-win")
    @AuditsStudentAccess(action = "viewed_flex_win_catalog")
    public String flexWinCatalog(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "from", required = false) String fromRaw,
            @RequestParam(name = "to", required = false) String toRaw,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);

        SchoolScope flexScope = flexWinService.flexWinScope(ds, userId);
        if (flexScope.isNone()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for Flex/WIN scheduling");
        }
        if (schoolId != null && schoolId > 0 && !flexScope.allows(schoolId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for requested school");
        }

        LocalDate fromDate = parseOptionalDate(fromRaw);
        LocalDate toDate = parseOptionalDate(toRaw);

        List<SchoolOption> accessibleSchools = filterSchools(schools.active(ds), flexScope);
        long activeSchoolId = schoolId != null && schoolId > 0
                ? schoolId
                : (!accessibleSchools.isEmpty() ? accessibleSchools.getFirst().id() : 0L);

        List<FlexWinBlock> blocks;
        List<FlexWinOffering> offerings;
        try {
            blocks = flexWinService.listBlocks(ds, userId, schoolId, false);
            offerings = flexWinService.listOfferings(ds, userId, schoolId, fromDate, toDate);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }

        List<PeriodOption> periods = activeSchoolId > 0
                ? scheduleBuilderService.listPeriodsForSchool(ds, activeSchoolId)
                : List.of();
        List<TeacherOption> hosts = scheduleBuilderService.listTeachers(ds);
        SchoolScope studentScope = activeSchoolId > 0
                ? new SchoolScope(false, Set.of(activeSchoolId))
                : flexScope;
        List<StudentOption> students = scheduleBuilderService.listStudentsForSchools(ds, studentScope);

        int openOfferings = 0;
        int totalEnrolled = 0;
        int totalMandates = 0;
        for (FlexWinOffering off : offerings) {
            if ("open".equalsIgnoreCase(off.status())) {
                openOfferings++;
            }
            totalEnrolled += off.enrolledCount();
            totalMandates += off.mandateCount();
        }
        FlexWinMetrics metrics = new FlexWinMetrics(
                blocks.size(), offerings.size(), openOfferings, totalEnrolled, totalMandates);

        LocalDate today = LocalDate.now();
        populateShell(model, tenant, req, schoolScopeLabel(accessibleSchools, flexScope));
        model.addAttribute("accessibleSchools", accessibleSchools);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("activeSchoolId", activeSchoolId);
        model.addAttribute("blocks", blocks);
        model.addAttribute("offerings", offerings);
        model.addAttribute("periods", periods);
        model.addAttribute("hosts", hosts);
        model.addAttribute("students", students);
        model.addAttribute("metrics", metrics);
        model.addAttribute("fromDate", fromDate != null ? fromDate.toString() : "");
        model.addAttribute("toDate", toDate != null ? toDate.toString() : "");
        model.addAttribute("defaultFromDate", today.toString());
        model.addAttribute("defaultToDate", today.plusDays(14).toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "schedulebuilder/flex_win";
    }

    @PostMapping("/scheduling/flex-win/blocks")
    @AuditsStudentAccess(action = "created_flex_win_block")
    public String createBlock(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("bellPeriodId") long bellPeriodId,
            @RequestParam(name = "rotationDayCode", required = false) String rotationDayCode,
            @RequestParam("title") String title,
            @RequestParam(name = "category", defaultValue = "intervention") String category,
            @RequestParam("hostUserId") long hostUserId,
            @RequestParam(name = "room", required = false) String room,
            @RequestParam(name = "maxSeats", defaultValue = "25") int maxSeats,
            @RequestParam(name = "mandatePriority", defaultValue = "false") boolean mandatePriority,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);

        try {
            flexWinService.createBlock(ds, userId, new CreateBlockRequest(
                    schoolId, bellPeriodId, rotationDayCode, title, category, hostUserId, room, maxSeats, mandatePriority));
            return "redirect:" + flexWinUrl(schoolId, "notice", "Flex/WIN block created.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:" + flexWinUrl(schoolId, "error", ex.getMessage());
        }
    }

    @PostMapping("/scheduling/flex-win/offerings")
    @AuditsStudentAccess(action = "generated_flex_win_offerings")
    public String createOrGenerateOfferings(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "flexWinBlockId", required = false) Long flexWinBlockId,
            @RequestParam(name = "sessionDate", required = false) String sessionDateRaw,
            @RequestParam(name = "fromDate", required = false) String fromDateRaw,
            @RequestParam(name = "toDate", required = false) String toDateRaw,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);

        try {
            if (flexWinBlockId != null && flexWinBlockId > 0
                    && sessionDateRaw != null && !sessionDateRaw.isBlank()) {
                LocalDate sessionDate = LocalDate.parse(sessionDateRaw.trim());
                flexWinService.createOffering(ds, userId, flexWinBlockId, sessionDate, null, null);
                return "redirect:" + flexWinUrl(schoolId, "notice", "Scheduled Flex/WIN session for " + sessionDate + ".");
            }
            if (schoolId == null || schoolId <= 0) {
                throw new IllegalArgumentException("School is required to generate Flex/WIN sessions.");
            }
            LocalDate fromDate = LocalDate.parse(requireText(fromDateRaw, "Start date is required."));
            LocalDate toDate = LocalDate.parse(requireText(toDateRaw, "End date is required."));
            GenerateOfferingsResult result = flexWinService.generateOfferings(
                    ds, userId, new GenerateOfferingsRequest(schoolId, fromDate, toDate, null, null));
            String msg = "Generated " + result.createdCount() + " Flex/WIN session(s)"
                    + (result.skippedExistingCount() > 0
                            ? " (" + result.skippedExistingCount() + " already scheduled)."
                            : ".");
            return "redirect:" + flexWinUrl(schoolId, "notice", msg);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException | DateTimeParseException ex) {
            return "redirect:" + flexWinUrl(schoolId, "error", ex.getMessage());
        }
    }

    @PostMapping("/scheduling/flex-win/offerings/{id}/signup")
    @AuditsStudentAccess(action = "assigned_flex_win_signup")
    public String assignSignup(
            @PathVariable("id") long id,
            @RequestParam("studentId") long studentId,
            @RequestParam(name = "assignmentSource", defaultValue = "student_choice") String assignmentSource,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        boolean toAttendance = "attendance".equalsIgnoreCase(returnTo);

        try {
            SignupResult result = flexWinService.assignStudent(
                    ds, userId, new SignupRequest(id, studentId, assignmentSource));
            StringBuilder msg = new StringBuilder("Student assigned via ")
                    .append(formatSourceLabel(result.assignmentSource())).append('.');
            if (result.movedFromOfferingId() != null) {
                msg.append(" Moved from a lower-priority session in the same period.");
            }
            if (result.bumpedStudentId() != null) {
                msg.append(" Displaced an unmarked lower-priority seat to enforce priority order.");
            }
            if (toAttendance) {
                return "redirect:/scheduling/flex-win/offerings/" + id + "/attendance?notice=" + enc(msg.toString());
            }
            return "redirect:" + flexWinUrl(schoolId, "notice", msg.toString());
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            if (toAttendance) {
                return "redirect:/scheduling/flex-win/offerings/" + id + "/attendance?error=" + enc(ex.getMessage());
            }
            return "redirect:" + flexWinUrl(schoolId, "error", ex.getMessage());
        }
    }

    // ---- Flex/WIN Fast Single-Click Attendance Roster --------------------------------------------------

    @GetMapping("/scheduling/flex-win/offerings/{id}/attendance")
    @AuditsStudentAccess(action = "viewed_flex_win_attendance")
    public String offeringAttendance(
            @PathVariable("id") long id,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);

        OfferingRosterDetail detail;
        try {
            detail = flexWinService.getOfferingRoster(ds, userId, id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Flex/WIN offering not found"));
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }

        List<StudentOption> schoolStudents = scheduleBuilderService.listStudentsForSchools(
                ds, new SchoolScope(false, Set.of(detail.offering().schoolId())));

        populateShell(model, tenant, req, detail.offering().schoolName());
        model.addAttribute("detail", detail);
        model.addAttribute("schoolStudents", schoolStudents);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "schedulebuilder/flex_win_attendance";
    }

    @PostMapping("/scheduling/flex-win/offerings/{id}/attendance")
    @AuditsStudentAccess(action = "recorded_flex_win_attendance")
    public String saveOfferingAttendance(
            @PathVariable("id") long id,
            @RequestParam(name = "studentId", required = false) Long singleStudentId,
            @RequestParam(name = "attendanceStatus", required = false) String singleStatus,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);

        Map<Long, String> marksByStudent = new LinkedHashMap<>();
        if (singleStudentId != null && singleStudentId > 0 && singleStatus != null && !singleStatus.isBlank()) {
            marksByStudent.put(singleStudentId, normalizeStatusCode(singleStatus));
        }
        Map<String, String[]> paramMap = req.getParameterMap();
        for (var entry : paramMap.entrySet()) {
            Matcher m = STATUS_PARAM.matcher(entry.getKey());
            if (m.matches() && entry.getValue() != null && entry.getValue().length > 0) {
                String val = entry.getValue()[0];
                if (val != null && !val.isBlank()) {
                    long sid = Long.parseLong(m.group(1));
                    marksByStudent.put(sid, normalizeStatusCode(val));
                }
            }
        }

        List<AttendanceMarkEntry> marks = new ArrayList<>(marksByStudent.size());
        marksByStudent.forEach((sid, st) -> marks.add(new AttendanceMarkEntry(sid, st)));

        try {
            int updated = flexWinService.markAttendance(ds, userId, id, marks);
            String msg = updated == 0
                    ? "No attendance changes were submitted."
                    : "Saved Flex/WIN attendance for " + updated + " student(s).";
            return "redirect:/scheduling/flex-win/offerings/" + id + "/attendance?notice=" + enc(msg);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:/scheduling/flex-win/offerings/" + id + "/attendance?error=" + enc(ex.getMessage());
        }
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private static List<GridBoardRow> buildBoardRows(GridSnapshot snapshot, String axis, String dayFilter) {
        List<GridPeriodColumn> periods = snapshot.periods();
        List<GridBoardRow> rows = new ArrayList<>();

        if ("room".equals(axis)) {
            for (GridRoomLane lane : snapshot.roomLanes()) {
                List<GridSectionCard> laneCards = filterByDay(lane.sections(), dayFilter);
                String rowKey = "Unassigned".equalsIgnoreCase(lane.roomLabel()) ? "" : lane.roomLabel();
                rows.add(toBoardRow(rowKey, lane.roomLabel(), periods, laneCards));
            }
        } else {
            for (GridTeacherLane lane : snapshot.teacherLanes()) {
                List<GridSectionCard> laneCards = filterByDay(lane.sections(), dayFilter);
                String rowKey = lane.teacherUserId() != null ? Long.toString(lane.teacherUserId()) : "";
                rows.add(toBoardRow(rowKey, lane.teacherName(), periods, laneCards));
            }
        }
        return List.copyOf(rows);
    }

    private static GridBoardRow toBoardRow(
            String rowKey, String rowLabel, List<GridPeriodColumn> periods, List<GridSectionCard> laneCards) {
        Map<Long, List<GridSectionCard>> byPeriod = new LinkedHashMap<>();
        for (GridPeriodColumn p : periods) {
            byPeriod.put(p.bellPeriodId(), new ArrayList<>());
        }
        for (GridSectionCard card : laneCards) {
            byPeriod.computeIfAbsent(card.bellPeriodId(), k -> new ArrayList<>()).add(card);
        }
        List<GridBoardCell> cells = new ArrayList<>(periods.size());
        for (GridPeriodColumn p : periods) {
            List<GridSectionCard> cards = byPeriod.getOrDefault(p.bellPeriodId(), List.of());
            boolean hasCollision = cards.stream().anyMatch(GridSectionCard::hasCollision);
            cells.add(new GridBoardCell(p.bellPeriodId(), p.code(), cards, hasCollision));
        }
        return new GridBoardRow(rowKey, rowLabel, laneCards.size(), cells);
    }

    private static List<GridSectionCard> filterByDay(List<GridSectionCard> cards, String dayFilter) {
        if (dayFilter == null || dayFilter.isBlank()) {
            return cards;
        }
        return cards.stream()
                .filter(c -> c.rotationDayCode() == null
                        || c.rotationDayCode().isBlank()
                        || dayFilter.equalsIgnoreCase(c.rotationDayCode()))
                .toList();
    }

    private static SolverDiagnostics parseDiagnostics(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readValue(json, SolverDiagnostics.class);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String normalizeStatusCode(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "p", "present" -> "present";
            case "a", "absent" -> "absent";
            case "t", "tardy" -> "tardy";
            case "u", "unmarked" -> "unmarked";
            default -> raw.trim();
        };
    }

    private static String formatSourceLabel(String source) {
        if (source == null) {
            return "Student choice";
        }
        return switch (source.trim().toLowerCase(Locale.ROOT)) {
            case "counselor_mandate" -> "Counselor mandate";
            case "teacher_request" -> "Teacher request";
            default -> "Student choice";
        };
    }

    private static String gridUrl(long scenarioId, String axis, String dayFilter, String paramKey, String paramValue) {
        StringBuilder sb = new StringBuilder("/scheduling/builder/scenarios/")
                .append(scenarioId)
                .append("/grid?axis=")
                .append(enc(axis));
        if (dayFilter != null && !dayFilter.isBlank()) {
            sb.append("&day=").append(enc(dayFilter));
        }
        if (paramKey != null && paramValue != null) {
            sb.append('&').append(paramKey).append('=').append(enc(paramValue));
        }
        return sb.toString();
    }

    private static String flexWinUrl(Long schoolId, String paramKey, String paramValue) {
        StringBuilder sb = new StringBuilder("/scheduling/flex-win?");
        boolean hasParam = false;
        if (schoolId != null && schoolId > 0) {
            sb.append("schoolId=").append(schoolId);
            hasParam = true;
        }
        if (paramKey != null && paramValue != null) {
            if (hasParam) {
                sb.append('&');
            }
            sb.append(paramKey).append('=').append(enc(paramValue));
        }
        return sb.toString();
    }

    private TenantDescriptor requireTenant() {
        return TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district"));
    }

    private long requireUserId(HttpServletRequest req) {
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        Object attr = req.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number uid && uid.longValue() > 0) {
            return uid.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign-in required");
    }

    private static List<SchoolOption> filterSchools(List<SchoolOption> all, SchoolScope scope) {
        if (scope.unrestricted()) {
            return all;
        }
        return all.stream().filter(sc -> scope.allows(sc.id())).toList();
    }

    private static String schoolScopeLabel(List<SchoolOption> schools, SchoolScope scope) {
        if (scope.unrestricted()) {
            return "All schools";
        }
        if (schools.size() == 1) {
            return schools.getFirst().name();
        }
        return schools.size() + " schools";
    }

    private static void populateShell(Model model, TenantDescriptor tenant, HttpServletRequest req, String schoolName) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolName);
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(req));
        String query = req.getQueryString();
        String path = req.getRequestURI() + (query == null || query.isBlank() ? "" : "?" + query);
        model.addAttribute("currentPath", path);
    }

    private static void noStore(HttpServletResponse res) {
        res.setHeader("Cache-Control", "private, no-store");
        res.setHeader("Vary", "Cookie");
    }

    private static String normalizeDayFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    private static Long parseOptionalLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid numeric identifier: " + raw);
        }
    }

    private static LocalDate parseOptionalDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static String requireText(String raw, String message) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return raw.trim();
    }

    private static String enc(String text) {
        return URLEncoder.encode(text == null ? "" : text, StandardCharsets.UTF_8);
    }
}
