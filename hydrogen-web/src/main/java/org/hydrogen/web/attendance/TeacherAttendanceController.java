package org.hydrogen.web.attendance;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.attendance.AttendanceAccessService;
import org.hydrogen.domain.attendance.AttendanceCode;
import org.hydrogen.domain.attendance.AttendanceQueryService;
import org.hydrogen.domain.attendance.TakeClassAttendanceService;
import org.hydrogen.domain.classes.ClassWorkspaceModels;
import org.hydrogen.domain.classes.ClassWorkspaceService;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection;
import org.hydrogen.domain.grading.gradebook.GradebookService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Teacher Take-Attendance screen ({@code GET /attendance/sections/{sectionId}} and
 * {@code POST /attendance/sections/{sectionId}}).
 *
 * <p>Enforces authentication, section teacher assignment (active + in-date {@code dbo.section_teachers} with a
 * teaching role) or school clerk scope, FERPA access auditing, CSRF protection, and
 * {@code Cache-Control: private, no-store}. A teacher may submit for today and the 7 days before it, never a future
 * date; the Attendance Desk may submit any date.
 *
 * <p>The sheet may be on a classroom smart board, so it shows roll-call only: no marks from other periods, no desk
 * codes, no comments, no links into student records, and SIS IDs only when the user has turned them on and privacy
 * blur is off.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/attendance/sections")
@AuditsStudentAccess(action = "attendance")
public class TeacherAttendanceController {

    /** How many days back a teacher may still submit. */
    static final int TEACHER_DAYS_BACK = 7;

    private static final Pattern MARK_PARAM = Pattern.compile("^marks\\[(.*)]$");

    /** One teacher-selectable code as the sheet shows it, with its keyboard shortcut (null when none is free). */
    public record CodeOption(String code, String label, String shortcut, boolean defaultPresent) {}

    private final AttendanceWeb web;
    private final AttendanceAccessService access;
    private final AttendanceQueryService queries;
    private final TakeClassAttendanceService takeClass;
    private final GradebookService gradebook;
    private final ClassWorkspaceService classWorkspace;

    public TeacherAttendanceController(
            AttendanceWeb web,
            AttendanceAccessService access,
            AttendanceQueryService queries,
            TakeClassAttendanceService takeClass) {
        this(web, access, queries, takeClass, null, null);
    }

    public TeacherAttendanceController(
            AttendanceWeb web,
            AttendanceAccessService access,
            AttendanceQueryService queries,
            TakeClassAttendanceService takeClass,
            ObjectProvider<GradebookService> gradebookProvider) {
        this(web, access, queries, takeClass, gradebookProvider, null);
    }

    @Autowired
    public TeacherAttendanceController(
            AttendanceWeb web,
            AttendanceAccessService access,
            AttendanceQueryService queries,
            TakeClassAttendanceService takeClass,
            ObjectProvider<GradebookService> gradebookProvider,
            ObjectProvider<ClassWorkspaceService> classWorkspaceProvider) {
        this.web = web;
        this.access = access;
        this.queries = queries;
        this.takeClass = takeClass;
        this.gradebook = gradebookProvider != null ? gradebookProvider.getIfAvailable() : null;
        this.classWorkspace = classWorkspaceProvider != null ? classWorkspaceProvider.getIfAvailable() : null;
    }

    @GetMapping("/switch")
    @AuditsStudentAccess(action = "switched_class_attendance_section")
    public ModelAndView switchSection(
            @RequestParam(name = "sectionId", required = false) String sectionIdParam,
            @RequestParam(name = "date", required = false) String dateParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        AttendanceWeb.actor(request);
        Long targetSectionId = AttendanceWeb.parseLongOrNull(sectionIdParam);
        if (targetSectionId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid class.");
        }
        LocalDate parsedDate = AttendanceWeb.parseDateOrNull(dateParam);
        String target = parsedDate != null
                ? "/attendance/sections/" + targetSectionId + "?date=" + parsedDate
                : "/attendance/sections/" + targetSectionId;
        return web.redirect(target);
    }

    @GetMapping("/{sectionId}")
    @AuditsStudentAccess(action = "viewed_class_attendance")
    public ModelAndView show(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "date", required = false) String dateParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        LocalDate date = AttendanceWeb.parseDateOrDefault(dateParam, access.today());

        // Access first: a section the user may not open is refused the same way whether or not it exists.
        if (!access.canTakeAttendanceForSection(web.ds(), actor, sectionId, date)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        AttendanceQueryService.SectionAttendanceSheet sheet = queries
                .loadSectionSheet(web.ds(), sectionId, date)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return web.page("attendance/section_take",
                sheetModel(request, actor, sheet, AttendanceWeb.takeNotice(request, AttendanceWeb.NoticePage.SHEET), null));
    }

    @PostMapping("/{sectionId}")
    @AuditsStudentAccess(action = "recorded_class_attendance")
    public ModelAndView submit(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        LocalDate today = access.today();
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), today);
        Map<Long, TakeClassAttendanceService.MarkInput> marks = parseMarks(form);

        // Access first: a section the user may not open is refused the same way whether or not it exists. A teacher
        // inside the date window costs one query; the desk check runs only when that is not enough.
        boolean teacher = access.isAssignedTeacher(web.ds(), actor, sectionId, date);
        boolean inWindow = !date.isAfter(today) && !date.isBefore(today.minusDays(TEACHER_DAYS_BACK));
        if (!(teacher && inWindow) && !access.canRecordClerkMarksForSection(web.ds(), actor, sectionId)) {
            if (!teacher) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            String why = date.isAfter(today)
                    ? "Attendance can't be taken for a future date (" + date + ")."
                    : "Attendance for " + date + " is more than " + TEACHER_DAYS_BACK
                            + " days ago; ask the Attendance Desk to change it.";
            return web.refused("attendance/section_take", sheetModel(request, actor, loadSheet(sectionId, date), null, why));
        }

        TakeClassAttendanceService.SubmitResult result =
                takeClass.submitSectionAttendance(web.ds(), actor, sectionId, date, marks);
        if (!result.ok()) {
            return web.refused("attendance/section_take",
                    sheetModel(request, actor, loadSheet(sectionId, date), null, result.error()));
        }

        AttendanceWeb.flashNotice(request, AttendanceWeb.NoticePage.SHEET, result.skippedLockedCount() > 0
                ? "Attendance submitted for " + date + ": " + result.savedCount() + " marks saved. "
                        + result.skippedLockedCount() + " locked by Attendance Desk were preserved unchanged."
                : "Attendance submitted for " + date + ": " + result.savedCount() + " marks saved.");
        return web.redirect("/attendance/sections/" + sectionId + "?date=" + date);
    }

    /** Turns SIS IDs on or off on the class sheet for this user, then goes back to the sheet. */
    @PostMapping("/{sectionId}/ids")
    @AuditsStudentAccess(action = "changed_class_sheet_id_display")
    public ModelAndView showIds(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), access.today());
        if (!access.canTakeAttendanceForSection(web.ds(), actor, sectionId, date)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        AttendanceWeb.setShowIds(request, response, actor, AttendanceWeb.ticked(form.get("show")));
        return web.redirect("/attendance/sections/" + sectionId + "?date=" + date);
    }

    private AttendanceQueryService.SectionAttendanceSheet loadSheet(long sectionId, LocalDate date) {
        return queries.loadSectionSheet(web.ds(), sectionId, date)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private Map<String, Object> sheetModel(
            HttpServletRequest request,
            long actor,
            AttendanceQueryService.SectionAttendanceSheet sheet,
            String notice,
            String error) {
        boolean blurred = PrivacyBlurFilter.isBlurred(request);
        Map<String, Object> model = AttendanceWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", blurred);
        model.put("currentPath", "/attendance/sections/" + sheet.section().sectionId() + "?date=" + sheet.attendanceDate());
        model.put("sheet", sheet);
        model.put("codeOptions", codeOptions(sheet.teacherCodes()));
        model.put("accessibleSections", loadAccessibleSections(actor));
        model.put("classHeader", loadClassHeader(actor, sheet.section().sectionId()));
        model.put("idsToggleOn", AttendanceWeb.showIdsOn(request, actor));
        model.put("showIds", !blurred && AttendanceWeb.showIdsOn(request, actor));
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    private List<AccessibleSection> loadAccessibleSections(long actor) {
        if (gradebook == null) {
            return List.of();
        }
        return gradebook.listAccessibleSections(web.ds(), actor);
    }

    private ClassWorkspaceModels.ClassHeaderContext loadClassHeader(long actor, long sectionId) {
        if (classWorkspace == null) {
            return null;
        }
        return classWorkspace.loadHeaderContext(web.ds(), actor, sectionId).orElse(null);
    }

    /**
     * The teacher codes with a one-key shortcut each: the code's first letter, or when another code already has it,
     * the next free letter of the code, then of its label. A code with no free letter has no shortcut.
     */
    static List<CodeOption> codeOptions(List<AttendanceCode> codes) {
        Set<String> used = new LinkedHashSet<>();
        List<CodeOption> options = new ArrayList<>(codes.size());
        for (AttendanceCode c : codes) {
            String shortcut = null;
            for (char ch : (c.code() + (c.label() == null ? "" : c.label())).toUpperCase(Locale.ROOT).toCharArray()) {
                String key = String.valueOf(ch);
                if (ch >= 'A' && ch <= 'Z' && used.add(key)) {
                    shortcut = key;
                    break;
                }
            }
            options.add(new CodeOption(c.code(), c.label(), shortcut, c.defaultPresent()));
        }
        return List.copyOf(options);
    }

    /** {@code marks[<studentId>]=<code>} fields; an id that is not a positive whole number is a 400. */
    static Map<Long, TakeClassAttendanceService.MarkInput> parseMarks(Map<String, String> form) {
        Map<Long, TakeClassAttendanceService.MarkInput> marks = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : form.entrySet()) {
            Matcher m = MARK_PARAM.matcher(entry.getKey());
            if (!m.matches()) {
                continue;
            }
            long studentId;
            try {
                studentId = Long.parseLong(m.group(1));
            } catch (NumberFormatException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid student in the marks.");
            }
            if (studentId <= 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid student in the marks.");
            }
            String code = AttendanceWeb.clean(entry.getValue());
            Integer minutesPresent = AttendanceWeb.parseIntOrNull(form.get("minutes[" + studentId + "]"));
            String commentKey = "comments[" + studentId + "]";
            boolean hasComment = form.containsKey(commentKey);
            String comment = hasComment ? form.get(commentKey) : null;
            marks.put(studentId, new TakeClassAttendanceService.MarkInput(code, minutesPresent, comment, hasComment));
        }
        return marks;
    }
}
