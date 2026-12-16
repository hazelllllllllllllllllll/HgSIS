package org.hydrogen.web.calendar;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.calendar.CalendarAccessDeniedException;
import org.hydrogen.domain.calendar.CalendarAccessService;
import org.hydrogen.domain.calendar.CalendarAccessService.SchoolScope;
import org.hydrogen.domain.calendar.CalendarConflictException;
import org.hydrogen.domain.calendar.CalendarNotFoundException;
import org.hydrogen.domain.calendar.CalendarSetupModels.BuildingInstructionalCompliance;
import org.hydrogen.domain.calendar.CalendarSetupModels.CalendarDayRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.ComplianceStatus;
import org.hydrogen.domain.calendar.CalendarSetupModels.CreateSchoolYearCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.CreateTermCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.DistrictCalendarPolicy;
import org.hydrogen.domain.calendar.CalendarSetupModels.GenerateCalendarCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.GenerateCalendarResult;
import org.hydrogen.domain.calendar.CalendarSetupModels.MarkSnowDaysCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.SchoolOption;
import org.hydrogen.domain.calendar.CalendarSetupModels.SchoolYearRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.TermRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.UpdateCalendarPolicyCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.UpsertCalendarDayCommand;
import org.hydrogen.domain.calendar.CalendarSetupService;
import org.hydrogen.domain.calendar.CalendarValidationException;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.calendar.CalendarPageModels.BannerModel;
import org.hydrogen.web.calendar.CalendarPageModels.BuildingComplianceRowModel;
import org.hydrogen.web.calendar.CalendarPageModels.CalendarCellModel;
import org.hydrogen.web.calendar.CalendarPageModels.CalendarIndexModel;
import org.hydrogen.web.calendar.CalendarPageModels.OptionItem;
import org.hydrogen.web.calendar.CalendarPageModels.SchoolYearRowModel;
import org.hydrogen.web.calendar.CalendarPageModels.SchoolYearsPageModel;
import org.hydrogen.web.calendar.CalendarPageModels.TermRowModel;
import org.hydrogen.web.calendar.CalendarWebSupport.PageKey;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * Web controller for District Calendar, Michigan 180-Day / 1,098-Hour Tracker, School Years & Terms,
 * Snow-Day / Waiver closures, and District Calendar Policy ({@code /district/calendar/**}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("District calendar and school year administration")
public class CalendarSetupController {

    private static final DateTimeFormatter MONTH_LABEL_FMT = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US);
    private static final DateTimeFormatter SHORT_DOW_FMT = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US);

    private final CalendarWebSupport web;
    private final CalendarAccessService accessService;
    private final CalendarSetupService calendarService;

    public CalendarSetupController(
            CalendarWebSupport web,
            CalendarAccessService accessService,
            CalendarSetupService calendarService) {
        this.web = Objects.requireNonNull(web, "web");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.calendarService = Objects.requireNonNull(calendarService, "calendarService");
    }

    @ExceptionHandler(CalendarAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(CalendarAccessDeniedException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @ExceptionHandler(CalendarNotFoundException.class)
    public ResponseEntity<Void> handleNotFound(CalendarNotFoundException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }

    // ---- GET /district/calendar -----------------------------------------------------------------------------

    @GetMapping("/district/calendar")
    public String calendarIndex(
            @RequestParam(name = "schoolYearId", required = false) String schoolYearIdParam,
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "month", required = false) String monthParam,
            @RequestParam(name = "editDate", required = false) String editDateParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        web.noStore(response);
        long actor = web.requireActor(request);
        DataSource ds = web.ds();

        SchoolScope viewScope = accessService.requireCalendarView(ds, actor);
        SchoolScope manageScope = accessService.calendarManageScope(ds, actor);

        List<SchoolYearRecord> years = calendarService.listSchoolYears(ds);
        List<SchoolOption> allSchools = calendarService.listActiveSchools(ds);
        List<SchoolOption> visibleSchools = allSchools.stream()
                .filter(s -> viewScope.coversSchool(s.id()))
                .toList();
        List<SchoolOption> manageableSchools = allSchools.stream()
                .filter(s -> manageScope.coversSchool(s.id()))
                .toList();

        DistrictCalendarPolicy policy = calendarService.getPolicy(ds);
        LocalDate today = calendarService.todayInDistrict();

        Long requestedYearId = safeLong(schoolYearIdParam);
        SchoolYearRecord selectedYear = years.stream()
                .filter(y -> requestedYearId != null && y.id() == requestedYearId)
                .findFirst()
                .orElseGet(() -> years.stream().filter(SchoolYearRecord::current).findFirst()
                        .orElse(years.isEmpty() ? null : years.getFirst()));

        Long requestedSchoolId = safeLong(schoolIdParam);
        Long selectedSchoolId = null;
        if (requestedSchoolId != null) {
            accessService.requireCalendarViewForSchool(ds, actor, requestedSchoolId);
            selectedSchoolId = requestedSchoolId;
        } else if (!viewScope.districtWide() && !visibleSchools.isEmpty()) {
            selectedSchoolId = visibleSchools.getFirst().id();
        }

        YearMonth selectedMonth = resolveMonth(monthParam, selectedYear, today);
        LocalDate gridStart = selectedMonth.atDay(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate gridEnd = selectedMonth.atEndOfMonth().with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));

        Map<LocalDate, CalendarDayRecord> effectiveDays = selectedYear == null
                ? Map.of()
                : calendarService.loadEffectiveCalendarDays(ds, selectedYear.id(), selectedSchoolId, gridStart, gridEnd);

        List<BuildingInstructionalCompliance> allCompliance = selectedYear == null
                ? List.of()
                : calendarService.computeAllBuildingsCompliance(ds, selectedYear.id(), today).stream()
                        .filter(c -> viewScope.coversSchool(c.schoolId()))
                        .toList();

        BuildingInstructionalCompliance kpiTarget = selectKpiCompliance(allCompliance, selectedSchoolId, policy, selectedYear);

        String selectedSchoolIdText = selectedSchoolId == null ? "" : String.valueOf(selectedSchoolId);
        long selectedYearId = selectedYear == null ? 0L : selectedYear.id();
        final Long finalSelectedSchoolId = selectedSchoolId;
        String selectedScopeLabel = finalSelectedSchoolId == null
                ? "All district buildings"
                : visibleSchools.stream()
                        .filter(s -> s.id() == finalSelectedSchoolId.longValue())
                        .map(SchoolOption::name)
                        .findFirst()
                        .orElse("Building");

        boolean canManageSelected = manageScope.hasAccess() && (selectedSchoolId == null
                ? manageScope.districtWide() || !manageableSchools.isEmpty()
                : manageScope.coversSchool(selectedSchoolId));
        boolean canToggleCells = selectedYear != null && manageScope.coversSchool(selectedSchoolId);

        // Build calendar grid cells and month summary counters
        int monthInstr = 0;
        int monthSnow = 0;
        long monthMins = 0L;
        List<CalendarCellModel> cells = new ArrayList<>();
        for (LocalDate d = gridStart; !d.isAfter(gridEnd); d = d.plusDays(1)) {
            boolean outside = d.getMonthValue() != selectedMonth.getMonthValue();
            boolean weekend = d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY;
            CalendarDayRecord rec = effectiveDays.get(d);

            String dayType = rec != null ? rec.dayType() : null;
            int mins = 0;
            if (rec != null) {
                mins = rec.instructionalMinutes() != null
                        ? rec.instructionalMinutes()
                        : ("half_day".equals(dayType) ? policy.defaultHalfDayMinutes()
                                : ("no_school".equals(dayType) || "staff_only".equals(dayType) ? 0
                                        : policy.defaultFullDayMinutes()));
                if (!outside) {
                    if ("forgiven_weather".equals(dayType) || "forgiven_waiver".equals(dayType)) {
                        monthSnow++;
                        monthMins += mins;
                    } else if (!"no_school".equals(dayType) && !"staff_only".equals(dayType)) {
                        monthInstr++;
                        monthMins += mins;
                    }
                }
            }

            CellVisual vis = describeDayType(dayType, outside, weekend);
            String cellMod = vis.cellClass() + (d.equals(today) ? " cal-cell--today" : "");
            String attAlert = null;
            if (rec != null && rec.attendancePctSnapshot() != null
                    && rec.attendancePctSnapshot().compareTo(policy.minDailyAttendancePct()) < 0) {
                attAlert = rec.attendancePctSnapshot().toPlainString() + "% att.";
            }
            String note = rec == null ? null
                    : (rec.forgivenReason() != null ? rec.forgivenReason() : rec.label());
            boolean snowDay = "forgiven_weather".equals(dayType) || "forgiven_waiver".equals(dayType);
            boolean allowToggle = canToggleCells && !outside;
            String editHref = calendarUrl(selectedYearId, selectedSchoolId, selectedMonth)
                    + "&editDate=" + d + "#cal-snow-day";

            cells.add(new CalendarCellModel(
                    d.toString(),
                    String.valueOf(d.getDayOfMonth()),
                    SHORT_DOW_FMT.format(d),
                    outside,
                    weekend,
                    d.equals(today),
                    cellMod,
                    dayType,
                    vis.chipClass(),
                    vis.chipIcon(),
                    vis.chipLabel(),
                    rec != null ? mins + " min" : null,
                    attAlert,
                    note,
                    snowDay,
                    allowToggle,
                    editHref));
        }

        String monthHoursLabel = formatHours(BigDecimal.valueOf(monthMins).divide(BigDecimal.valueOf(60), 1, RoundingMode.HALF_UP));

        // Pre-fill snow/edit form if editDate query param is provided
        LocalDate editDate = safeDate(editDateParam);
        CalendarDayRecord editRec = editDate != null ? effectiveDays.get(editDate) : null;
        String editDateIso = editDate != null ? editDate.toString() : today.toString();
        String editDayType = editRec != null ? editRec.dayType() : "forgiven_weather";
        String editMinutesText = editRec != null && editRec.instructionalMinutes() != null
                ? String.valueOf(editRec.instructionalMinutes())
                : String.valueOf(policy.defaultFullDayMinutes());
        String editWaiverIso = editRec != null && editRec.waiverApprovedOn() != null
                ? editRec.waiverApprovedOn().toString()
                : "";
        String editReason = editRec != null && editRec.forgivenReason() != null
                ? editRec.forgivenReason()
                : (editRec != null && editRec.label() != null ? editRec.label() : "");

        BannerModel banner = resolveCalendarBanner(request, allCompliance, policy);

        List<OptionItem> yearOpts = years.stream()
                .map(y -> new OptionItem(String.valueOf(y.id()), y.name() + (y.current() ? " (current)" : ""), y.id() == selectedYearId))
                .toList();

        List<OptionItem> schoolOpts = new ArrayList<>();
        if (viewScope.districtWide()) {
            schoolOpts.add(new OptionItem("", "All district buildings (composite)", selectedSchoolId == null));
        }
        for (SchoolOption s : visibleSchools) {
            schoolOpts.add(new OptionItem(
                    String.valueOf(s.id()),
                    s.name(),
                    selectedSchoolId != null && selectedSchoolId.longValue() == s.id()));
        }

        List<OptionItem> monthOpts = buildMonthOptions(selectedYear, selectedMonth);

        List<BuildingComplianceRowModel> buildingRows = allCompliance.stream()
                .map(CalendarSetupController::toBuildingRow)
                .toList();

        CalendarIndexModel pageModel = new CalendarIndexModel(
                web.tenant().displayName(),
                PrivacyBlurFilter.isBlurred(request),
                "/district/calendar",
                web.pivotPermissions(accessService, ds, actor),
                canManageSelected,
                manageScope.districtWide(),
                banner,
                selectedYearId,
                selectedYear != null ? selectedYear.name() : "No school year",
                selectedYear != null ? selectedYear.startsOn().toString() : today.toString(),
                selectedYear != null ? selectedYear.endsOn().toString() : today.plusMonths(9).toString(),
                selectedSchoolId,
                selectedSchoolIdText,
                selectedScopeLabel,
                selectedMonth.toString(),
                MONTH_LABEL_FMT.format(selectedMonth.atDay(1)),
                calendarUrl(selectedYearId, selectedSchoolId, selectedMonth.minusMonths(1)),
                calendarUrl(selectedYearId, selectedSchoolId, selectedMonth.plusMonths(1)),
                monthInstr,
                monthSnow,
                monthHoursLabel,
                kpiTarget.projectedTotalDays(),
                kpiTarget.requiredDays(),
                kpiTarget.projectedTotalDays() >= kpiTarget.requiredDays() ? "cal-fig--ok" : "cal-fig--danger",
                formatHours(kpiTarget.projectedTotalHours()),
                formatHours(kpiTarget.requiredHours()),
                kpiTarget.projectedTotalHours().compareTo(kpiTarget.requiredHours()) >= 0 ? "cal-fig--ok" : "cal-fig--danger",
                kpiTarget.forgivenWeatherDaysUsed(),
                kpiTarget.forgivenWeatherDaysCap(),
                weatherTileClass(kpiTarget.forgivenWeatherDaysUsed(), kpiTarget.forgivenWeatherDaysCap()),
                kpiTarget.forgivenWaiverDaysUsed(),
                kpiTarget.forgivenWaiverDaysCap(),
                waiverTileClass(kpiTarget.forgivenWaiverDaysUsed(), kpiTarget.forgivenWaiverDaysCap()),
                yearOpts,
                schoolOpts,
                monthOpts,
                cells,
                editDateIso,
                editDayType,
                editMinutesText,
                editWaiverIso,
                editReason,
                policy.requiredInstructionalDays(),
                policy.requiredInstructionalHours().toPlainString(),
                policy.maxForgivenDays(),
                policy.maxWaiverDays(),
                policy.minDailyAttendancePct().toPlainString(),
                policy.defaultFullDayMinutes(),
                policy.defaultHalfDayMinutes(),
                policy.rowVersionHex(),
                buildingRows,
                manageableSchools);

        model.addAttribute("page", pageModel);
        return "calendar/index";
    }

    // ---- GET /district/calendar/years -----------------------------------------------------------------------

    @GetMapping("/district/calendar/years")
    public String yearsPage(
            @RequestParam(name = "schoolYearId", required = false) String schoolYearIdParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        web.noStore(response);
        long actor = web.requireActor(request);
        DataSource ds = web.ds();

        accessService.requireCalendarView(ds, actor);
        SchoolScope manageScope = accessService.calendarManageScope(ds, actor);

        List<SchoolYearRecord> years = calendarService.listSchoolYears(ds);
        List<SchoolOption> manageableSchools = calendarService.listActiveSchools(ds).stream()
                .filter(s -> manageScope.coversSchool(s.id()))
                .toList();

        Long filterYearId = safeLong(schoolYearIdParam);
        List<TermRecord> terms = calendarService.listTerms(ds, filterYearId, null);

        List<OptionItem> filterOpts = new ArrayList<>();
        filterOpts.add(new OptionItem("", "All school years", filterYearId == null));
        for (SchoolYearRecord y : years) {
            filterOpts.add(new OptionItem(
                    String.valueOf(y.id()),
                    y.name() + (y.current() ? " (current)" : ""),
                    filterYearId != null && filterYearId.longValue() == y.id()));
        }

        List<SchoolYearRowModel> yearRows = years.stream()
                .map(y -> new SchoolYearRowModel(
                        y.id(), y.name(), y.startsOn().toString(), y.endsOn().toString(), y.current()))
                .toList();

        List<TermRowModel> termRows = new ArrayList<>(terms.size());
        for (int i = 0; i < terms.size(); i++) {
            TermRecord t = terms.get(i);
            termRows.add(new TermRowModel(
                    t.id(),
                    t.name(),
                    t.code() != null ? t.code() : "—",
                    t.schoolYearName(),
                    t.schoolName() != null ? t.schoolName() : "District-wide",
                    formatTermKind(t.termKind()),
                    t.startsOn().toString(),
                    t.endsOn().toString(),
                    i + 1,
                    t.current(),
                    manageScope.coversSchool(t.schoolId())));
        }

        SchoolYearsPageModel pageModel = new SchoolYearsPageModel(
                web.tenant().displayName(),
                PrivacyBlurFilter.isBlurred(request),
                "/district/calendar/years",
                web.pivotPermissions(accessService, ds, actor),
                manageScope.districtWide(),
                manageScope.hasAccess(),
                web.takeFlash(request, PageKey.YEARS),
                filterYearId,
                filterYearId == null ? "" : String.valueOf(filterYearId),
                filterOpts,
                yearRows,
                termRows,
                manageableSchools);

        model.addAttribute("page", pageModel);
        return "calendar/years";
    }

    // ---- POST School Years, Terms, Policy & Days ------------------------------------------------------------

    @PostMapping("/district/calendar/years")
    public String createSchoolYear(
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "startsOn", defaultValue = "") String startsOn,
            @RequestParam(name = "endsOn", defaultValue = "") String endsOn,
            @RequestParam(name = "setCurrent", defaultValue = "false") boolean setCurrent,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            SchoolYearRecord created = calendarService.createSchoolYear(
                    web.ds(), actor,
                    new CreateSchoolYearCommand(
                            name,
                            CalendarWebSupport.parseRequiredDate(startsOn, "Start date"),
                            CalendarWebSupport.parseRequiredDate(endsOn, "End date"),
                            setCurrent));
            web.flashSuccess(request, PageKey.YEARS, "School year created",
                    created.name() + " (" + created.startsOn() + " to " + created.endsOn() + ") saved.");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.YEARS, "Unable to save school year", ex.getMessage());
        }
        return web.seeOther(request, "/district/calendar/years");
    }

    @PostMapping("/district/calendar/years/{id}/current")
    public String setCurrentSchoolYear(
            @PathVariable("id") long id,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            SchoolYearRecord active = calendarService.setCurrentSchoolYear(web.ds(), actor, id);
            web.flashSuccess(request, PageKey.YEARS, "Current school year updated",
                    active.name() + " is now the active district school year.");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.YEARS, "Unable to switch school year", ex.getMessage());
        }
        return web.seeOther(request, "/district/calendar/years");
    }

    @PostMapping("/district/calendar/terms")
    public String createTerm(
            @RequestParam(name = "schoolYearId") long schoolYearId,
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "termKind", defaultValue = "semester") String termKind,
            @RequestParam(name = "startsOn", defaultValue = "") String startsOn,
            @RequestParam(name = "endsOn", defaultValue = "") String endsOn,
            @RequestParam(name = "current", defaultValue = "false") boolean current,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            TermRecord created = calendarService.createTerm(
                    web.ds(), actor,
                    new CreateTermCommand(
                            schoolYearId,
                            CalendarWebSupport.parseOptionalLong(schoolIdParam),
                            name,
                            code,
                            termKind,
                            CalendarWebSupport.parseRequiredDate(startsOn, "Start date"),
                            CalendarWebSupport.parseRequiredDate(endsOn, "End date"),
                            current));
            web.flashSuccess(request, PageKey.YEARS, "Term created",
                    created.name() + " added to " + created.schoolYearName() + ".");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.YEARS, "Unable to create term", ex.getMessage());
        }
        return web.seeOther(request, "/district/calendar/years?schoolYearId=" + schoolYearId);
    }

    @PostMapping("/district/calendar/terms/{id}/delete")
    public String deleteTerm(
            @PathVariable("id") long id,
            @RequestParam(name = "schoolYearId", required = false) String schoolYearIdParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            calendarService.deleteTerm(web.ds(), actor, id);
            web.flashSuccess(request, PageKey.YEARS, "Term removed", "The unreferenced term was deleted.");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.YEARS, "Unable to delete term", ex.getMessage());
        }
        Long sy = safeLong(schoolYearIdParam);
        String suffix = sy != null && sy > 0 ? "?schoolYearId=" + sy : "";
        return web.seeOther(request, "/district/calendar/years" + suffix);
    }

    @PostMapping("/district/calendar/policy")
    public String updatePolicy(
            @RequestParam(name = "schoolYearId", required = false) String schoolYearIdParam,
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "month", required = false) String monthParam,
            @RequestParam(name = "requiredInstructionalDays") String reqDays,
            @RequestParam(name = "requiredInstructionalHours") String reqHours,
            @RequestParam(name = "maxForgivenDays") String maxForgiven,
            @RequestParam(name = "maxWaiverDays") String maxWaiver,
            @RequestParam(name = "minDailyAttendancePct") String minAttPct,
            @RequestParam(name = "defaultFullDayMinutes") String fullMins,
            @RequestParam(name = "defaultHalfDayMinutes") String halfMins,
            @RequestParam(name = "rowVersion", defaultValue = "") String rowVersion,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            calendarService.updatePolicy(
                    web.ds(), actor,
                    new UpdateCalendarPolicyCommand(
                            CalendarWebSupport.parseRequiredInt(reqDays, "Required instructional days"),
                            CalendarWebSupport.parseRequiredDecimal(reqHours, "Required instructional hours"),
                            CalendarWebSupport.parseRequiredInt(maxForgiven, "Maximum forgiven weather days"),
                            CalendarWebSupport.parseRequiredInt(maxWaiver, "Maximum MDE waiver days"),
                            CalendarWebSupport.parseRequiredDecimal(minAttPct, "Minimum attendance percentage"),
                            CalendarWebSupport.parseRequiredInt(fullMins, "Default full-day minutes"),
                            CalendarWebSupport.parseRequiredInt(halfMins, "Default half-day minutes"),
                            rowVersion));
            web.flashSuccess(request, PageKey.CALENDAR, "Calendar policy saved",
                    "Michigan statutory compliance thresholds were updated.");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.CALENDAR, "Unable to save calendar policy", ex.getMessage());
        }
        return web.seeOther(request, buildReturnUrl(schoolYearIdParam, schoolIdParam, monthParam));
    }

    @PostMapping("/district/calendar/days/generate")
    public String generateDays(
            @RequestParam(name = "schoolYearId") long schoolYearId,
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "startsOn") String startsOn,
            @RequestParam(name = "endsOn") String endsOn,
            @RequestParam(name = "defaultFullDayMinutes", required = false) String defaultMinsParam,
            @RequestParam(name = "overwriteExisting", defaultValue = "false") boolean overwriteExisting,
            @RequestParam(name = "month", required = false) String monthParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            GenerateCalendarResult result = calendarService.generateWeekdayCalendarDays(
                    web.ds(), actor,
                    new GenerateCalendarCommand(
                            schoolYearId,
                            CalendarWebSupport.parseOptionalLong(schoolIdParam),
                            CalendarWebSupport.parseRequiredDate(startsOn, "First instructional day"),
                            CalendarWebSupport.parseRequiredDate(endsOn, "Last instructional day"),
                            CalendarWebSupport.parseOptionalInt(defaultMinsParam, "Default daily minutes"),
                            overwriteExisting));
            web.flashSuccess(request, PageKey.CALENDAR, "Calendar days generated",
                    result.insertedCount() + " added, " + result.updatedCount() + " updated, "
                            + result.skippedCount() + " preserved.");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.CALENDAR, "Unable to generate calendar days", ex.getMessage());
        }
        return web.seeOther(request, buildReturnUrl(String.valueOf(schoolYearId), schoolIdParam, monthParam));
    }

    @PostMapping("/district/calendar/days")
    public String upsertDay(
            @RequestParam(name = "schoolYearId") long schoolYearId,
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "calendarDate") String calendarDate,
            @RequestParam(name = "dayType") String dayType,
            @RequestParam(name = "rotation", required = false) String rotation,
            @RequestParam(name = "label", required = false) String label,
            @RequestParam(name = "instructionalMinutes", required = false) String minutesParam,
            @RequestParam(name = "forgivenReason", required = false) String forgivenReason,
            @RequestParam(name = "waiverApprovedOn", required = false) String waiverApprovedOn,
            @RequestParam(name = "month", required = false) String monthParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            CalendarDayRecord saved = calendarService.upsertCalendarDay(
                    web.ds(), actor,
                    new UpsertCalendarDayCommand(
                            schoolYearId,
                            CalendarWebSupport.parseOptionalLong(schoolIdParam),
                            CalendarWebSupport.parseRequiredDate(calendarDate, "Calendar date"),
                            dayType,
                            rotation,
                            label,
                            CalendarWebSupport.parseOptionalInt(minutesParam, "Instructional minutes"),
                            forgivenReason,
                            CalendarWebSupport.parseOptionalDate(waiverApprovedOn, "MDE waiver approval date"),
                            null));
            web.flashSuccess(request, PageKey.CALENDAR, "Calendar day updated",
                    saved.calendarDate() + " set to " + describeDayType(saved.dayType(), false, false).chipLabel() + ".");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.CALENDAR, "Unable to update calendar day", ex.getMessage());
        }
        return web.seeOther(request, buildReturnUrl(String.valueOf(schoolYearId), schoolIdParam, monthParam));
    }

    @PostMapping("/district/calendar/days/snow-day")
    public String markSnowDay(
            @RequestParam(name = "schoolYearId") long schoolYearId,
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "startDate", required = false) String startDateParam,
            @RequestParam(name = "endDate", required = false) String endDateParam,
            @RequestParam(name = "selectedDates", required = false) String selectedDatesParam,
            @RequestParam(name = "dayType", defaultValue = "forgiven_weather") String dayType,
            @RequestParam(name = "instructionalMinutes", required = false) String minutesParam,
            @RequestParam(name = "waiverApprovedOn", required = false) String waiverApprovedParam,
            @RequestParam(name = "forgivenReason", required = false) String forgivenReason,
            @RequestParam(name = "month", required = false) String monthParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            Long schoolId = CalendarWebSupport.parseOptionalLong(schoolIdParam);
            Integer minutes = CalendarWebSupport.parseOptionalInt(minutesParam, "Instructional minutes");
            LocalDate waiverDate = CalendarWebSupport.parseOptionalDate(waiverApprovedParam, "MDE waiver approval date");

            List<LocalDate> dates = parseSelectedDates(selectedDatesParam);
            if (dates.isEmpty()) {
                LocalDate start = CalendarWebSupport.parseRequiredDate(startDateParam, "Start date");
                LocalDate end = CalendarWebSupport.parseOptionalDate(endDateParam, "End date");
                if (end == null) {
                    end = start;
                }
                if (end.isBefore(start)) {
                    throw new CalendarValidationException("End date must be on or after start date.");
                }
                for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                    if (start.equals(end) || (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY)) {
                        dates.add(d);
                    }
                }
            }
            if (dates.isEmpty()) {
                throw new CalendarValidationException("Select at least one calendar day.");
            }
            applyDayUpdates(actor, schoolYearId, schoolId, dates, dayType, minutes, waiverDate, forgivenReason, request);
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.CALENDAR, "Unable to apply day change", ex.getMessage());
        }
        return web.seeOther(request, buildReturnUrl(String.valueOf(schoolYearId), schoolIdParam, monthParam));
    }

    @PostMapping("/district/calendar/days/bulk")
    public String bulkUpdateDays(
            @RequestParam(name = "schoolYearId") long schoolYearId,
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "dates", defaultValue = "") String datesParam,
            @RequestParam(name = "dayType") String dayType,
            @RequestParam(name = "instructionalMinutes", required = false) String minutesParam,
            @RequestParam(name = "waiverApprovedOn", required = false) String waiverApprovedParam,
            @RequestParam(name = "forgivenReason", required = false) String forgivenReason,
            @RequestParam(name = "month", required = false) String monthParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            Long schoolId = CalendarWebSupport.parseOptionalLong(schoolIdParam);
            List<LocalDate> dates = parseSelectedDates(datesParam);
            if (dates.isEmpty()) {
                throw new CalendarValidationException("Select at least one calendar day.");
            }
            Integer minutes = CalendarWebSupport.parseOptionalInt(minutesParam, "Instructional minutes");
            LocalDate waiverDate = CalendarWebSupport.parseOptionalDate(waiverApprovedParam, "MDE waiver approval date");
            applyDayUpdates(actor, schoolYearId, schoolId, dates, dayType, minutes, waiverDate, forgivenReason, request);
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.CALENDAR, "Unable to update selected days", ex.getMessage());
        }
        return web.seeOther(request, buildReturnUrl(String.valueOf(schoolYearId), schoolIdParam, monthParam));
    }

    private void applyDayUpdates(
            long actor,
            long schoolYearId,
            Long schoolId,
            List<LocalDate> dates,
            String dayType,
            Integer minutes,
            LocalDate waiverDate,
            String forgivenReason,
            HttpServletRequest request) {
        String normalizedType = dayType == null ? "" : dayType.trim().toLowerCase(Locale.ROOT);
        if ("forgiven_weather".equals(normalizedType) || "forgiven_waiver".equals(normalizedType)) {
            List<CalendarDayRecord> updated = calendarService.markForgivenWeatherDays(
                    web.ds(), actor,
                    new MarkSnowDaysCommand(schoolYearId, schoolId, dates, normalizedType, forgivenReason, waiverDate, minutes));
            web.flashSuccess(request, PageKey.CALENDAR, "Forgiven day recorded",
                    updated.size() + " day(s) marked and instructional time totals recomputed.");
            return;
        }
        Integer effectiveMinutes = minutes;
        if (effectiveMinutes == null && ("no_school".equals(normalizedType) || "staff_only".equals(normalizedType))) {
            effectiveMinutes = 0;
        }
        for (LocalDate d : dates) {
            calendarService.upsertCalendarDay(
                    web.ds(), actor,
                    new UpsertCalendarDayCommand(
                            schoolYearId, schoolId, d, normalizedType, null, forgivenReason, effectiveMinutes,
                            forgivenReason, waiverDate, null));
        }
        String label = describeDayType(normalizedType, false, false).chipLabel();
        web.flashSuccess(request, PageKey.CALENDAR, "Calendar updated",
                dates.size() + " day(s) updated to " + label + ".");
    }

    private static List<LocalDate> parseSelectedDates(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ArrayList<>();
        }
        java.util.Set<LocalDate> unique = new java.util.TreeSet<>();
        for (String token : raw.split("[,\\s]+")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                unique.add(CalendarWebSupport.parseRequiredDate(trimmed, "Calendar date"));
            }
        }
        return new ArrayList<>(unique);
    }

    // ---- Helpers --------------------------------------------------------------------------------------------

    private BannerModel resolveCalendarBanner(
            HttpServletRequest request,
            List<BuildingInstructionalCompliance> complianceList,
            DistrictCalendarPolicy policy) {
        BannerModel flash = web.takeFlash(request, PageKey.CALENDAR);
        if (flash != null) {
            return flash;
        }
        long shortfallBuildings = complianceList.stream()
                .filter(c -> c.status() == ComplianceStatus.DEFICIT_ACTION_REQUIRED)
                .count();
        if (shortfallBuildings > 0) {
            return new BannerModel(
                    "cal-banner--danger",
                    "status",
                    "Statutory instructional time shortfall detected",
                    shortfallBuildings + " building(s) are projected below " + policy.requiredInstructionalDays()
                            + " days or " + formatHours(policy.requiredInstructionalHours())
                            + " hours under MCL 380.1284. Add make-up instructional days or record an approved MDE waiver.",
                    "Jump to policy summary",
                    "#cal-policy");
        }
        BuildingInstructionalCompliance warn = complianceList.stream()
                .filter(c -> c.status() == ComplianceStatus.WARNING_NEAR_CAP)
                .findFirst()
                .orElse(null);
        if (warn != null) {
            String detail = warn.daysBelowAttendanceThreshold() > 0
                    ? warn.daysBelowAttendanceThreshold() + " instructional day(s) fell below the "
                            + policy.minDailyAttendancePct().toPlainString() + "% attendance threshold for " + warn.schoolName() + "."
                    : warn.forgivenWeatherDaysUsed() + " of " + warn.forgivenWeatherDaysCap()
                            + " forgiven weather days used for " + warn.schoolName() + ".";
            return new BannerModel(
                    "cal-banner--warn",
                    "status",
                    "Approaching Michigan instructional time limit",
                    detail,
                    "Jump to policy summary",
                    "#cal-policy");
        }
        return null;
    }

    private static BuildingInstructionalCompliance selectKpiCompliance(
            List<BuildingInstructionalCompliance> all,
            Long selectedSchoolId,
            DistrictCalendarPolicy policy,
            SchoolYearRecord year) {
        if (selectedSchoolId != null) {
            for (BuildingInstructionalCompliance c : all) {
                if (c.schoolId() == selectedSchoolId.longValue()) {
                    return c;
                }
            }
        }
        if (!all.isEmpty()) {
            // Composite worst-case building view across district (surfaces deficits immediately).
            BuildingInstructionalCompliance worst = all.getFirst();
            for (BuildingInstructionalCompliance c : all) {
                if (c.projectedTotalDays() < worst.projectedTotalDays()
                        || (c.projectedTotalDays() == worst.projectedTotalDays()
                                && c.projectedTotalHours().compareTo(worst.projectedTotalHours()) < 0)) {
                    worst = c;
                }
            }
            return worst;
        }
        return new BuildingInstructionalCompliance(
                0L, "District", year == null ? 0L : year.id(),
                0, 0, 0, policy.maxForgivenDays(), 0, 0, policy.maxWaiverDays(), 0,
                0, 0, 0, policy.requiredInstructionalDays(), policy.requiredInstructionalDays(),
                BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                policy.requiredInstructionalHours(),
                policy.requiredInstructionalHours(),
                ComplianceStatus.DEFICIT_ACTION_REQUIRED);
    }

    private static BuildingComplianceRowModel toBuildingRow(BuildingInstructionalCompliance c) {
        boolean daysOk = c.projectedTotalDays() >= c.requiredDays();
        boolean hoursOk = c.projectedTotalHours().compareTo(c.requiredHours()) >= 0;
        String daysProg = daysOk ? "cal-progress--ok" : "cal-progress--danger";
        String hoursProg = hoursOk ? "cal-progress--ok" : "cal-progress--danger";
        String chipClass;
        String icon;
        String label;
        switch (c.status()) {
            case ON_TRACK -> {
                chipClass = "b3c-chip--ok";
                icon = "check_circle";
                label = "Compliant";
            }
            case WARNING_NEAR_CAP -> {
                chipClass = "b3c-chip--warn";
                icon = "warning";
                label = "Near cap";
            }
            case DEFICIT_ACTION_REQUIRED -> {
                chipClass = "b3c-chip--alert";
                icon = "error";
                label = "Shortfall";
            }
            default -> {
                chipClass = "b3c-chip";
                icon = "info";
                label = "Review";
            }
        }
        return new BuildingComplianceRowModel(
                c.schoolId(),
                c.schoolName(),
                c.projectedTotalDays(),
                c.requiredDays(),
                daysProg,
                c.projectedTotalDays() + " of " + c.requiredDays() + " instructional days",
                c.projectedTotalHours().toPlainString(),
                c.requiredHours().toPlainString(),
                formatHours(c.projectedTotalHours()),
                formatHours(c.requiredHours()),
                hoursProg,
                formatHours(c.projectedTotalHours()) + " of " + formatHours(c.requiredHours()) + " instructional hours",
                c.forgivenWeatherDaysUsed() + " weather · " + c.forgivenWaiverDaysUsed() + " waiver",
                c.daysBelowAttendanceThreshold(),
                c.status() == ComplianceStatus.ON_TRACK,
                c.status() == ComplianceStatus.WARNING_NEAR_CAP,
                chipClass,
                icon,
                label);
    }

    private record CellVisual(String cellClass, String chipClass, String chipIcon, String chipLabel) {}

    private static CellVisual describeDayType(String dayType, boolean outside, boolean weekend) {
        if (outside) {
            return new CellVisual("cal-cell--outside", null, null, null);
        }
        if (dayType == null) {
            return weekend
                    ? new CellVisual("cal-cell--weekend", null, null, null)
                    : new CellVisual("", null, null, null);
        }
        return switch (dayType) {
            case "instructional" -> new CellVisual("", "b3c-chip--ok", "event_available", "Instructional");
            case "count_day" -> new CellVisual("cal-cell--waiver", "b3c-chip--info", "fact_check", "Count day");
            case "forgiven_weather" -> new CellVisual("cal-cell--weather", "b3c-chip--warn", "cloud", "Snow day");
            case "forgiven_waiver" -> new CellVisual("cal-cell--waiver", "b3c-chip--info", "verified", "MDE waiver");
            case "no_school", "staff_only" -> new CellVisual("cal-cell--holiday", "", "event_busy",
                    "staff_only".equals(dayType) ? "Staff only" : "Holiday");
            case "half_day" -> new CellVisual("cal-cell--half", "b3c-chip--info", "schedule", "Half day");
            case "pd_counted" -> new CellVisual("cal-cell--pd", "", "school", "PD day");
            case "delayed_start" -> new CellVisual("cal-cell--delayed", "b3c-chip--warn", "timer", "Delayed start");
            case "early_release_weather" -> new CellVisual("cal-cell--delayed", "b3c-chip--warn", "schedule", "Early release");
            default -> new CellVisual("", "", "info", dayType);
        };
    }

    private static YearMonth resolveMonth(String monthParam, SchoolYearRecord year, LocalDate today) {
        YearMonth parsed = CalendarWebSupport.parseOptionalYearMonth(monthParam);
        if (parsed != null) {
            return parsed;
        }
        if (year != null && (today.isBefore(year.startsOn()) || today.isAfter(year.endsOn()))) {
            return YearMonth.from(year.startsOn());
        }
        return YearMonth.from(today);
    }

    private static List<OptionItem> buildMonthOptions(SchoolYearRecord year, YearMonth selected) {
        YearMonth start = year != null ? YearMonth.from(year.startsOn()) : selected.minusMonths(5);
        YearMonth end = year != null ? YearMonth.from(year.endsOn()) : selected.plusMonths(6);
        List<OptionItem> opts = new ArrayList<>();
        boolean foundSelected = false;
        for (YearMonth cur = start; !cur.isAfter(end); cur = cur.plusMonths(1)) {
            boolean isSel = cur.equals(selected);
            if (isSel) {
                foundSelected = true;
            }
            opts.add(new OptionItem(cur.toString(), MONTH_LABEL_FMT.format(cur.atDay(1)), isSel));
        }
        if (!foundSelected) {
            opts.add(new OptionItem(selected.toString(), MONTH_LABEL_FMT.format(selected.atDay(1)), true));
        }
        return opts;
    }

    private static String calendarUrl(long schoolYearId, Long schoolId, YearMonth month) {
        StringBuilder sb = new StringBuilder("/district/calendar?schoolYearId=").append(schoolYearId);
        if (schoolId != null) {
            sb.append("&schoolId=").append(schoolId);
        }
        if (month != null) {
            sb.append("&month=").append(month);
        }
        return sb.toString();
    }

    private static String buildReturnUrl(String schoolYearId, String schoolId, String month) {
        StringBuilder sb = new StringBuilder("/district/calendar");
        List<String> params = new ArrayList<>();
        Long sy = safeLong(schoolYearId);
        if (sy != null && sy > 0) {
            params.add("schoolYearId=" + sy);
        }
        Long sid = safeLong(schoolId);
        if (sid != null && sid > 0) {
            params.add("schoolId=" + sid);
        }
        YearMonth ym = CalendarWebSupport.parseOptionalYearMonth(month);
        if (ym != null) {
            params.add("month=" + ym);
        }
        if (!params.isEmpty()) {
            sb.append('?').append(String.join("&", params));
        }
        return sb.toString();
    }

    private static String weatherTileClass(int used, int cap) {
        if (used > cap) {
            return "cal-fig--danger";
        }
        if (cap > 0 && used >= Math.max(1, cap - 1)) {
            return "cal-fig--warn";
        }
        return "";
    }

    private static String waiverTileClass(int used, int cap) {
        if (used > cap) {
            return "cal-fig--danger";
        }
        if (cap > 0 && used >= cap) {
            return "cal-fig--warn";
        }
        return "";
    }

    private static String formatHours(BigDecimal value) {
        DecimalFormat fmt = new DecimalFormat("#,##0.0", DecimalFormatSymbols.getInstance(Locale.US));
        return fmt.format(value);
    }

    private static String formatTermKind(String kind) {
        if (kind == null) {
            return "Semester";
        }
        return switch (kind.toLowerCase(Locale.ROOT)) {
            case "year" -> "Full year";
            case "trimester" -> "Trimester";
            case "quarter" -> "Quarter";
            case "other" -> "Other";
            default -> "Semester";
        };
    }

    private static Long safeLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDate safeDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (Exception e) {
            return null;
        }
    }
}
