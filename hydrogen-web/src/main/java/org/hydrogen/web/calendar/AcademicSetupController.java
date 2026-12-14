package org.hydrogen.web.calendar;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.calendar.AcademicSetupService;
import org.hydrogen.domain.calendar.CalendarAccessDeniedException;
import org.hydrogen.domain.calendar.CalendarAccessService;
import org.hydrogen.domain.calendar.CalendarAccessService.SchoolScope;
import org.hydrogen.domain.calendar.CalendarConflictException;
import org.hydrogen.domain.calendar.CalendarNotFoundException;
import org.hydrogen.domain.calendar.CalendarSetupModels.AttendanceCodeRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.CreateGradingPeriodCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.GradingPeriodRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.GradingScaleBandInput;
import org.hydrogen.domain.calendar.CalendarSetupModels.GradingScaleRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.SaveAttendanceCodeCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.SaveGradingScaleCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.SchoolOption;
import org.hydrogen.domain.calendar.CalendarSetupModels.SchoolYearRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.TermRecord;
import org.hydrogen.domain.calendar.CalendarSetupService;
import org.hydrogen.domain.calendar.CalendarValidationException;
import org.hydrogen.domain.grading.gradebook.GradingScaleRules;
import org.hydrogen.spi.grading.GradeBand;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.calendar.CalendarPageModels.AttendanceCodeRowModel;
import org.hydrogen.web.calendar.CalendarPageModels.AttendanceCodesPageModel;
import org.hydrogen.web.calendar.CalendarPageModels.BandRowFormModel;
import org.hydrogen.web.calendar.CalendarPageModels.GradingPeriodRowModel;
import org.hydrogen.web.calendar.CalendarPageModels.GradingScaleRowModel;
import org.hydrogen.web.calendar.CalendarPageModels.GradingSetupPageModel;
import org.hydrogen.web.calendar.CalendarPageModels.OptionItem;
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
 * Web controller for Grading Periods, Contiguous Grading Scales ({@code /district/grading-setup}),
 * and Attendance Codes Administration ({@code /district/attendance-codes}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("District grading setup and attendance codes administration")
public class AcademicSetupController {

    private static final BigDecimal STEP_CENT = new BigDecimal("0.01");
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");

    private final CalendarWebSupport web;
    private final CalendarAccessService accessService;
    private final CalendarSetupService calendarService;
    private final AcademicSetupService academicService;

    public AcademicSetupController(
            CalendarWebSupport web,
            CalendarAccessService accessService,
            CalendarSetupService calendarService,
            AcademicSetupService academicService) {
        this.web = Objects.requireNonNull(web, "web");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.calendarService = Objects.requireNonNull(calendarService, "calendarService");
        this.academicService = Objects.requireNonNull(academicService, "academicService");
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

    // ---- GET /district/grading-setup ------------------------------------------------------------------------

    @GetMapping("/district/grading-setup")
    public String gradingSetup(
            @RequestParam(name = "schoolYearId", required = false) String schoolYearIdParam,
            @RequestParam(name = "scaleId", required = false) String scaleIdParam,
            @RequestParam(name = "unlockPeriodId", required = false) String unlockPeriodIdParam,
            @RequestParam(name = "extraRows", defaultValue = "0") int extraRows,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        web.noStore(response);
        long actor = web.requireActor(request);
        DataSource ds = web.ds();

        SchoolScope scope = accessService.requireGradingSetupView(ds, actor);

        List<SchoolYearRecord> years = calendarService.listSchoolYears(ds);
        Long requestedYearId = safeLong(schoolYearIdParam);
        SchoolYearRecord selectedYear = years.stream()
                .filter(y -> requestedYearId != null && y.id() == requestedYearId)
                .findFirst()
                .orElseGet(() -> years.stream().filter(SchoolYearRecord::current).findFirst()
                        .orElse(years.isEmpty() ? null : years.getFirst()));
        long selectedYearId = selectedYear == null ? 0L : selectedYear.id();

        List<SchoolOption> manageableSchools = calendarService.listActiveSchools(ds).stream()
                .filter(s -> scope.coversSchool(s.id()))
                .toList();

        List<TermRecord> terms = selectedYear == null
                ? List.of()
                : calendarService.listTerms(ds, selectedYearId, null);

        List<GradingPeriodRecord> rawPeriods = selectedYear == null
                ? List.of()
                : academicService.listGradingPeriods(ds, selectedYearId, null);

        List<GradingPeriodRowModel> periods = rawPeriods.stream()
                .filter(p -> p.schoolId() == null || scope.coversSchool(p.schoolId()))
                .map(p -> toPeriodRow(p, scope.coversSchool(p.schoolId())))
                .toList();

        Long unlockId = safeLong(unlockPeriodIdParam);
        GradingPeriodRowModel unlockingPeriod = unlockId == null ? null : periods.stream()
                .filter(p -> p.id() == unlockId.longValue() && p.canManage() && !"open".equals(p.status()))
                .findFirst()
                .orElse(null);

        List<GradingScaleRecord> rawScales = academicService.listGradingScales(ds, null).stream()
                .filter(s -> s.schoolId() == null || scope.coversSchool(s.schoolId()))
                .toList();

        List<GradingScaleRowModel> scales = rawScales.stream()
                .map(s -> new GradingScaleRowModel(
                        s.id(),
                        s.name(),
                        s.schoolName() != null ? s.schoolName() : "District-wide",
                        formatScaleType(s.scaleType()),
                        s.bands().size(),
                        s.isDefault(),
                        scope.coversSchool(s.schoolId())))
                .toList();

        // Populate band editor from selected scale or default Michigan 5-band starter
        Long editingScaleId = safeLong(scaleIdParam);
        GradingScaleRecord editingScale = editingScaleId == null ? null
                : rawScales.stream().filter(s -> s.id() == editingScaleId.longValue()).findFirst().orElse(null);

        int boundedExtra = Math.max(0, Math.min(extraRows, 12));
        List<BandRowFormModel> bandRows = buildBandRows(
                editingScale != null ? editingScale.bands() : defaultStarterBands(),
                boundedExtra);

        String addBandHref = "/district/grading-setup?schoolYearId=" + selectedYearId
                + (editingScale != null ? "&scaleId=" + editingScale.id() : "")
                + "&extraRows=" + (boundedExtra + 1) + "#cal-band-editor";

        List<OptionItem> yearOptions = years.stream()
                .map(y -> new OptionItem(String.valueOf(y.id()), y.name() + (y.current() ? " (current)" : ""), y.id() == selectedYearId))
                .toList();

        List<OptionItem> termOptions = terms.stream()
                .map(t -> new OptionItem(String.valueOf(t.id()), t.name() + (t.code() != null ? " (" + t.code() + ")" : ""), false))
                .toList();

        GradingSetupPageModel pageModel = new GradingSetupPageModel(
                web.tenant().displayName(),
                PrivacyBlurFilter.isBlurred(request),
                "/district/grading-setup",
                web.pivotPermissions(accessService, ds, actor),
                scope.districtWide(),
                web.takeFlash(request, PageKey.GRADING),
                selectedYearId,
                yearOptions,
                termOptions,
                manageableSchools,
                periods,
                unlockingPeriod,
                scales,
                editingScale != null ? editingScale.id() : null,
                editingScale != null ? String.valueOf(editingScale.id()) : "",
                editingScale != null ? editingScale.name() : "",
                editingScale != null ? editingScale.scaleType() : "letter",
                editingScale != null && editingScale.schoolId() != null ? String.valueOf(editingScale.schoolId()) : "",
                editingScale != null && editingScale.isDefault(),
                bandRows,
                addBandHref);

        model.addAttribute("page", pageModel);
        return "calendar/grading_setup";
    }

    @PostMapping("/district/grading-setup/periods")
    public String createGradingPeriod(
            @RequestParam(name = "schoolYearId") long schoolYearId,
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "termId", required = false) String termIdParam,
            @RequestParam(name = "code", defaultValue = "") String code,
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "startsOn", defaultValue = "") String startsOn,
            @RequestParam(name = "endsOn", defaultValue = "") String endsOn,
            @RequestParam(name = "gradesDueDate", required = false) String gradesDueDate,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            LocalDate dueDate = CalendarWebSupport.parseOptionalDate(gradesDueDate, "Grades due date");
            Instant dueAt = dueDate == null ? null : dueDate.atTime(LocalTime.of(23, 59)).toInstant(ZoneOffset.UTC);
            GradingPeriodRecord created = academicService.createGradingPeriod(
                    web.ds(), actor,
                    new CreateGradingPeriodCommand(
                            schoolYearId,
                            CalendarWebSupport.parseOptionalLong(schoolIdParam),
                            CalendarWebSupport.parseOptionalLong(termIdParam),
                            code,
                            name,
                            CalendarWebSupport.parseRequiredDate(startsOn, "Open date"),
                            CalendarWebSupport.parseRequiredDate(endsOn, "Close date"),
                            dueAt));
            web.flashSuccess(request, PageKey.GRADING, "Grading period added",
                    created.name() + " (" + created.code() + ") is open for grade entry.");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.GRADING, "Unable to add grading period", ex.getMessage());
        }
        return web.seeOther(request, "/district/grading-setup?schoolYearId=" + schoolYearId);
    }

    @PostMapping("/district/grading-setup/periods/{id}/status")
    public String transitionGradingPeriodStatus(
            @PathVariable("id") long id,
            @RequestParam(name = "action", defaultValue = "") String action,
            @RequestParam(name = "unlockReason", required = false) String unlockReason,
            @RequestParam(name = "schoolYearId", required = false) String schoolYearIdParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            String normalized = action.trim().toLowerCase(Locale.ROOT);
            GradingPeriodRecord updated = switch (normalized) {
                case "post" -> academicService.postGradingPeriod(web.ds(), actor, id);
                case "lock" -> academicService.lockGradingPeriod(web.ds(), actor, id);
                case "unlock" -> academicService.unlockGradingPeriod(web.ds(), actor, id, unlockReason);
                default -> throw new CalendarValidationException("Unsupported grading period action '" + action + "'.");
            };
            web.flashSuccess(request, PageKey.GRADING, "Grading period updated",
                    updated.name() + " status is now " + updated.status() + ".");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.GRADING, "Unable to update grading period status", ex.getMessage());
        }
        Long sy = safeLong(schoolYearIdParam);
        String suffix = sy != null && sy > 0 ? "?schoolYearId=" + sy : "";
        return web.seeOther(request, "/district/grading-setup" + suffix);
    }

    @PostMapping("/district/grading-setup/scales")
    public String saveGradingScale(
            @RequestParam(name = "schoolYearId", required = false) String schoolYearIdParam,
            @RequestParam(name = "scaleId", required = false) String scaleIdParam,
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "scaleType", defaultValue = "letter") String scaleType,
            @RequestParam(name = "isDefault", defaultValue = "false") boolean isDefault,
            @RequestParam(name = "bandLetter", required = false) List<String> bandLetters,
            @RequestParam(name = "bandMin", required = false) List<String> bandMins,
            @RequestParam(name = "bandMax", required = false) List<String> bandMaxes,
            @RequestParam(name = "bandGpa", required = false) List<String> bandGpas,
            @RequestParam(name = "bandHonorsGpa", required = false) List<String> bandHonorsGpas,
            @RequestParam(name = "bandApGpa", required = false) List<String> bandApGpas,
            @RequestParam(name = "bandEarnsCreditIdx", required = false) List<Integer> creditIndices,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        Long scaleId = null;
        try {
            scaleId = CalendarWebSupport.parseOptionalLong(scaleIdParam);
            Long schoolId = CalendarWebSupport.parseOptionalLong(schoolIdParam);
            Set<Integer> creditSet = creditIndices == null ? Set.of() : new HashSet<>(creditIndices);

            List<GradingScaleBandInput> bands = new ArrayList<>();
            int count = bandLetters == null ? 0 : bandLetters.size();
            for (int i = 0; i < count; i++) {
                String letter = valueAt(bandLetters, i);
                String minStr = valueAt(bandMins, i);
                String maxStr = valueAt(bandMaxes, i);
                String gpaStr = valueAt(bandGpas, i);
                String honStr = valueAt(bandHonorsGpas, i);
                String apStr = valueAt(bandApGpas, i);
                if (letter.isBlank() && minStr.isBlank() && gpaStr.isBlank()) {
                    continue; // Ignore completely blank trailing template rows.
                }
                BigDecimal minPct = CalendarWebSupport.parseRequiredDecimal(minStr, "Band " + (i + 1) + " min %");
                BigDecimal maxPct = CalendarWebSupport.parseOptionalDecimal(maxStr, "Band " + (i + 1) + " max %");
                BigDecimal gpa = CalendarWebSupport.parseRequiredDecimal(gpaStr, "Band " + (i + 1) + " GPA");
                BigDecimal hon = CalendarWebSupport.parseOptionalDecimal(honStr, "Band " + (i + 1) + " Honors GPA");
                BigDecimal ap = CalendarWebSupport.parseOptionalDecimal(apStr, "Band " + (i + 1) + " AP GPA");
                bands.add(new GradingScaleBandInput(letter, minPct, maxPct, gpa, hon, ap, creditSet.contains(i)));
            }

            SaveGradingScaleCommand cmd = new SaveGradingScaleCommand(scaleId, schoolId, name, isDefault, scaleType, bands);
            GradingScaleRecord saved = scaleId == null
                    ? academicService.createGradingScale(web.ds(), actor, cmd)
                    : academicService.updateGradingScale(web.ds(), actor, cmd);
            scaleId = saved.id();
            web.flashSuccess(request, PageKey.GRADING, "Grading scale saved",
                    saved.name() + " (" + saved.bands().size() + " contiguous bands) saved.");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.GRADING, "Grading scale validation error", ex.getMessage());
        }
        StringBuilder url = new StringBuilder("/district/grading-setup");
        List<String> params = new ArrayList<>();
        Long sy = safeLong(schoolYearIdParam);
        if (sy != null && sy > 0) {
            params.add("schoolYearId=" + sy);
        }
        if (scaleId != null) {
            params.add("scaleId=" + scaleId);
        }
        if (!params.isEmpty()) {
            url.append('?').append(String.join("&", params));
        }
        return web.seeOther(request, url.toString());
    }

    @PostMapping("/district/grading-setup/scales/{id}/default")
    public String setDefaultScale(
            @PathVariable("id") long id,
            @RequestParam(name = "schoolYearId", required = false) String schoolYearIdParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            GradingScaleRecord updated = academicService.setDefaultGradingScale(web.ds(), actor, id);
            web.flashSuccess(request, PageKey.GRADING, "Default grading scale updated",
                    updated.name() + " is now the default scale for its scope.");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.GRADING, "Unable to set default scale", ex.getMessage());
        }
        Long sy = safeLong(schoolYearIdParam);
        String suffix = sy != null && sy > 0 ? "?schoolYearId=" + sy : "";
        return web.seeOther(request, "/district/grading-setup" + suffix);
    }

    // ---- GET & POST /district/attendance-codes --------------------------------------------------------------

    @GetMapping("/district/attendance-codes")
    public String attendanceCodes(
            @RequestParam(name = "editId", required = false) String editIdParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        web.noStore(response);
        long actor = web.requireActor(request);
        DataSource ds = web.ds();

        accessService.requireAttendanceCodesManage(ds, actor);

        List<AttendanceCodeRecord> all = academicService.listAttendanceCodes(ds, true);
        int activeCount = (int) all.stream().filter(AttendanceCodeRecord::active).count();

        Long editId = safeLong(editIdParam);
        AttendanceCodeRecord editing = editId == null ? null
                : all.stream().filter(c -> c.id() == editId.longValue()).findFirst().orElse(null);

        List<AttendanceCodeRowModel> rows = all.stream()
                .map(c -> new AttendanceCodeRowModel(
                        c.id(),
                        c.code(),
                        c.label(),
                        c.category(),
                        formatCategory(c.category()),
                        c.countsAsPresent(),
                        c.countsForCountDay(),
                        isExcusedCategory(c.category()),
                        c.countsTowardTruancy(),
                        c.defaultPresent(),
                        c.requiresNote(),
                        c.teacherSelectable(),
                        c.sortOrder(),
                        c.active()))
                .toList();

        int nextSort = all.stream().mapToInt(AttendanceCodeRecord::sortOrder).max().orElse(80) + 10;

        AttendanceCodesPageModel pageModel = new AttendanceCodesPageModel(
                web.tenant().displayName(),
                PrivacyBlurFilter.isBlurred(request),
                "/district/attendance-codes",
                web.pivotPermissions(accessService, ds, actor),
                web.takeFlash(request, PageKey.ATTENDANCE_CODES),
                activeCount,
                all.size(),
                rows,
                editing != null,
                editing != null ? String.valueOf(editing.id()) : "",
                editing != null ? editing.code() : "",
                editing != null ? editing.label() : "",
                editing != null ? editing.category() : "absent_unexcused",
                editing != null ? editing.sortOrder() : nextSort,
                editing != null && editing.countsAsPresent(),
                editing != null && editing.countsForCountDay(),
                editing != null && editing.countsTowardTruancy(),
                editing != null && editing.defaultPresent(),
                editing != null && editing.requiresNote(),
                editing != null && editing.teacherSelectable(),
                editing == null || editing.active());

        model.addAttribute("page", pageModel);
        return "calendar/attendance_codes";
    }

    @PostMapping("/district/attendance-codes")
    public String saveAttendanceCode(
            @RequestParam(name = "id", required = false) String idParam,
            @RequestParam(name = "code", defaultValue = "") String code,
            @RequestParam(name = "label", defaultValue = "") String label,
            @RequestParam(name = "category", defaultValue = "") String category,
            @RequestParam(name = "sortOrder", defaultValue = "100") String sortOrderParam,
            @RequestParam(name = "countsAsPresent", defaultValue = "false") boolean countsAsPresent,
            @RequestParam(name = "countsForCountDay", defaultValue = "false") boolean countsForCountDay,
            @RequestParam(name = "countsTowardTruancy", defaultValue = "false") boolean countsTowardTruancy,
            @RequestParam(name = "defaultPresent", defaultValue = "false") boolean defaultPresent,
            @RequestParam(name = "requiresNote", defaultValue = "false") boolean requiresNote,
            @RequestParam(name = "teacherSelectable", defaultValue = "false") boolean teacherSelectable,
            @RequestParam(name = "active", defaultValue = "false") boolean active,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            Long id = CalendarWebSupport.parseOptionalLong(idParam);
            int sortOrder = CalendarWebSupport.parseRequiredInt(sortOrderParam, "Sort order");
            SaveAttendanceCodeCommand cmd = new SaveAttendanceCodeCommand(
                    id, code, label, category, countsAsPresent, countsForCountDay, countsTowardTruancy,
                    defaultPresent, requiresNote, teacherSelectable, sortOrder, active);
            AttendanceCodeRecord saved = id == null
                    ? academicService.createAttendanceCode(web.ds(), actor, cmd)
                    : academicService.updateAttendanceCode(web.ds(), actor, cmd);
            web.flashSuccess(request, PageKey.ATTENDANCE_CODES, "Attendance code saved",
                    saved.code() + " (" + saved.label() + ") updated.");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.ATTENDANCE_CODES, "Unable to save attendance code", ex.getMessage());
        }
        return web.seeOther(request, "/district/attendance-codes");
    }

    @PostMapping("/district/attendance-codes/{id}/toggle")
    public String toggleAttendanceCode(
            @PathVariable("id") long id,
            @RequestParam(name = "active") boolean active,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            AttendanceCodeRecord updated = academicService.toggleAttendanceCodeActive(web.ds(), actor, id, active);
            web.flashSuccess(request, PageKey.ATTENDANCE_CODES,
                    updated.active() ? "Attendance code activated" : "Attendance code deactivated",
                    updated.code() + " is now " + (updated.active() ? "active" : "inactive") + ".");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.ATTENDANCE_CODES, "Unable to update attendance code", ex.getMessage());
        }
        return web.seeOther(request, "/district/attendance-codes");
    }

    @PostMapping("/district/attendance-codes/{id}/delete")
    public String deleteAttendanceCode(
            @PathVariable("id") long id,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = web.requireActor(request);
        try {
            academicService.deleteAttendanceCode(web.ds(), actor, id);
            web.flashSuccess(request, PageKey.ATTENDANCE_CODES, "Attendance code deleted",
                    "The unreferenced attendance code was removed.");
        } catch (CalendarValidationException | CalendarConflictException ex) {
            web.flashError(request, PageKey.ATTENDANCE_CODES, "Unable to delete attendance code", ex.getMessage());
        }
        return web.seeOther(request, "/district/attendance-codes");
    }

    // ---- Helpers --------------------------------------------------------------------------------------------

    private static GradingPeriodRowModel toPeriodRow(GradingPeriodRecord p, boolean canManage) {
        String chipClass;
        String label;
        switch (p.status()) {
            case "locked" -> {
                chipClass = "b3c-chip--alert";
                label = "Locked";
            }
            case "posted" -> {
                chipClass = "b3c-chip--info";
                label = "Posted";
            }
            default -> {
                chipClass = "b3c-chip--ok";
                label = "Open";
            }
        }
        String dueIso = p.gradesDueAt() == null
                ? "—"
                : p.gradesDueAt().atZone(ZoneOffset.UTC).toLocalDate().toString();
        return new GradingPeriodRowModel(
                p.id(),
                p.name(),
                p.code(),
                p.schoolYearName(),
                p.termName() != null ? p.termName() : "—",
                p.schoolName() != null ? p.schoolName() : "District-wide",
                p.startsOn().toString(),
                p.endsOn().toString(),
                dueIso,
                p.status(),
                chipClass,
                label,
                p.unlockReason(),
                canManage);
    }

    private static List<GradeBand> defaultStarterBands() {
        return GradingScaleRules.MICHIGAN_DEFAULT_BANDS;
    }

    private static List<BandRowFormModel> buildBandRows(List<GradeBand> bands, int extraBlankRows) {
        List<BandRowFormModel> out = new ArrayList<>(bands.size() + extraBlankRows);
        for (int i = 0; i < bands.size(); i++) {
            GradeBand b = bands.get(i);
            BigDecimal maxPct = i == 0
                    ? HUNDRED
                    : bands.get(i - 1).minPercent().subtract(STEP_CENT).setScale(2, RoundingMode.HALF_UP);
            out.add(new BandRowFormModel(
                    i,
                    b.letter(),
                    b.minPercent().setScale(2, RoundingMode.HALF_UP).toPlainString(),
                    maxPct.toPlainString(),
                    b.gpaPoints().setScale(3, RoundingMode.HALF_UP).toPlainString(),
                    b.honorsGpaPoints().setScale(3, RoundingMode.HALF_UP).toPlainString(),
                    b.apGpaPoints().setScale(3, RoundingMode.HALF_UP).toPlainString(),
                    b.earnsCredit()));
        }
        for (int j = 0; j < extraBlankRows; j++) {
            int idx = bands.size() + j;
            out.add(new BandRowFormModel(idx, "", "", "", "", "", "", true));
        }
        return out;
    }

    private static String valueAt(List<String> list, int idx) {
        if (list == null || idx < 0 || idx >= list.size() || list.get(idx) == null) {
            return "";
        }
        return list.get(idx).trim();
    }

    private static String formatScaleType(String type) {
        if (type == null) {
            return "Letter";
        }
        return switch (type.toLowerCase(Locale.ROOT)) {
            case "pass_fail" -> "Pass-Fail";
            case "standards" -> "Standards";
            case "custom" -> "Custom";
            default -> "Letter";
        };
    }

    private static String formatCategory(String cat) {
        if (cat == null) {
            return "Other";
        }
        return switch (cat.toLowerCase(Locale.ROOT)) {
            case "present" -> "Present";
            case "absent_unexcused" -> "Absent (unexcused)";
            case "absent_excused" -> "Absent (excused)";
            case "tardy" -> "Tardy";
            case "tardy_excused" -> "Tardy (excused)";
            case "school_related" -> "Exempt (school related)";
            case "suspended" -> "Suspended";
            default -> cat;
        };
    }

    private static boolean isExcusedCategory(String cat) {
        return "absent_excused".equals(cat) || "tardy_excused".equals(cat) || "school_related".equals(cat);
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
}
