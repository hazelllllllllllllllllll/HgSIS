package org.hydrogen.web.attendance;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.attendance.AttendanceAccessService;
import org.hydrogen.domain.attendance.AttendanceQueryService;
import org.hydrogen.domain.attendance.TakeClassAttendanceService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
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
 * <p>Enforces authentication, section teacher assignment (active + in-date {@code dbo.section_teachers}) or
 * school clerk scope, FERPA access auditing, CSRF protection, and {@code Cache-Control: private, no-store}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/attendance/sections")
@AuditsStudentAccess(action = "attendance")
public class TeacherAttendanceController {

    private static final Pattern MARK_PARAM = Pattern.compile("^marks\\[(\\d+)]$");

    private final AttendanceWeb web;
    private final AttendanceAccessService access;
    private final AttendanceQueryService queries;
    private final TakeClassAttendanceService takeClass;

    public TeacherAttendanceController(
            AttendanceWeb web,
            AttendanceAccessService access,
            AttendanceQueryService queries,
            TakeClassAttendanceService takeClass) {
        this.web = web;
        this.access = access;
        this.queries = queries;
        this.takeClass = takeClass;
    }

    @GetMapping("/{sectionId}")
    @AuditsStudentAccess(action = "viewed_class_attendance")
    public ModelAndView show(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "date", required = false) String dateParam,
            @RequestParam(name = "saved", required = false) Integer savedCount,
            @RequestParam(name = "locked", required = false) Integer lockedCount,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        LocalDate date = AttendanceWeb.parseDateOrDefault(dateParam, LocalDate.now());

        // Access first: a section the user may not open is refused the same way whether or not it exists.
        if (!access.canTakeAttendanceForSection(web.ds(), actor, sectionId, date)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        AttendanceQueryService.SectionAttendanceSheet sheet = queries
                .loadSectionSheet(web.ds(), sectionId, date)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        String notice = null;
        if (savedCount != null) {
            int locked = lockedCount == null ? 0 : lockedCount;
            notice = locked > 0
                    ? "Saved " + savedCount + " marks. " + locked
                            + " locked by Attendance Desk were preserved unchanged."
                    : "Saved " + savedCount + " marks for " + date + ".";
        }

        return web.page("attendance/section_take", sheetModel(request, actor, sheet, notice, null));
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
        LocalDate date = AttendanceWeb.parseDateOrDefault(form.get("date"), LocalDate.now());

        // Access first: a section the user may not open is refused the same way whether or not it exists.
        if (!access.canTakeAttendanceForSection(web.ds(), actor, sectionId, date)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        AttendanceQueryService.SectionAttendanceSheet sheet = queries
                .loadSectionSheet(web.ds(), sectionId, date)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        Map<Long, TakeClassAttendanceService.MarkInput> marks = parseMarks(form);
        TakeClassAttendanceService.SubmitResult result =
                takeClass.submitSectionAttendance(web.ds(), actor, sectionId, date, marks);
        if (!result.ok()) {
            return web.refused("attendance/section_take", sheetModel(request, actor, sheet, null, result.error()));
        }

        return web.redirect("/attendance/sections/" + sectionId
                + "?date=" + date
                + "&saved=" + result.savedCount()
                + "&locked=" + result.skippedLockedCount());
    }

    private Map<String, Object> sheetModel(
            HttpServletRequest request,
            long actor,
            AttendanceQueryService.SectionAttendanceSheet sheet,
            String notice,
            String error) {
        Map<String, Object> model = AttendanceWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/attendance/sections/" + sheet.section().sectionId() + "?date=" + sheet.attendanceDate());
        model.put("sheet", sheet);
        model.put("notice", notice);
        model.put("error", error);
        model.put("canOpenDesk", access.canViewAttendanceDesk(web.ds(), actor));
        return model;
    }

    private static Map<Long, TakeClassAttendanceService.MarkInput> parseMarks(Map<String, String> form) {
        Map<Long, TakeClassAttendanceService.MarkInput> marks = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : form.entrySet()) {
            Matcher m = MARK_PARAM.matcher(entry.getKey());
            if (!m.matches()) {
                continue;
            }
            long studentId = Long.parseLong(m.group(1));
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
