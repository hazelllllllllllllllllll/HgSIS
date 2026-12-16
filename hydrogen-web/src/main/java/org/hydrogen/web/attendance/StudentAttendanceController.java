package org.hydrogen.web.attendance;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.attendance.AttendanceAccessService;
import org.hydrogen.domain.attendance.AttendanceQueryService;
import org.hydrogen.domain.attendance.ReviewAbsenceExcuseService;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.students.StudentFrame;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Student Attendance Tab ({@code GET /students/{id}/attendance}), rendered using the reusable
 * {@code layout/student_header.jte} strip inside {@code layout/b3c_shell.jte}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/students")
@AuditsStudentAccess(action = "viewed_student_attendance")
public class StudentAttendanceController {

    private static final int HISTORY_LIMIT = 100;

    private final AttendanceWeb web;
    private final StudentService students;
    private final AttendanceAccessService access;
    private final AttendanceQueryService queries;
    private final ReviewAbsenceExcuseService excuses;

    public StudentAttendanceController(
            AttendanceWeb web,
            StudentService students,
            AttendanceAccessService access,
            AttendanceQueryService queries,
            ReviewAbsenceExcuseService excuses) {
        this.web = web;
        this.students = students;
        this.access = access;
        this.queries = queries;
        this.excuses = excuses;
    }

    @GetMapping("/{id}/attendance")
    @AuditsStudentAccess(action = "viewed_student_attendance")
    public ModelAndView show(
            @PathVariable("id") long id,
            @RequestParam(name = "q", defaultValue = "") String q,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = AttendanceWeb.actor(request);
        // Access first: a student outside the user's reach is refused the same way whether or not the id exists.
        if (!access.canViewStudentAttendance(web.ds(), actor, id)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Student student = students.find(web.ds(), id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        String qSuffix = StudentFrame.encodeQSuffix(q);
        Map<String, Object> model = AttendanceWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/students/" + id + "/attendance" + qSuffix);
        model.put("student", student);
        model.put("q", q == null ? "" : q.trim());
        model.put("qSuffix", qSuffix);
        model.put("neighbors", StudentFrame.resolveNeighbors(id, q));
        model.put("dailyRollups", queries.studentDailyRollups(web.ds(), id, HISTORY_LIMIT));
        model.put("periodMarks", queries.studentPeriodMarks(web.ds(), id, HISTORY_LIMIT));
        model.put("excuses", queries.studentExcuses(web.ds(), id));
        // Household siblings are other students' records: only attendance desk staff who record marks at the
        // student's school see them (to batch an excuse), and only siblings at schools they serve.
        AttendanceAccessService.SchoolAccess write = access.clerkWriteAccess(web.ds(), actor);
        Long home = excuses.homeSchoolOf(web.ds(), id).orElse(null);
        model.put("siblings", home != null && write.covers(home)
                ? excuses.findHouseholdSiblings(web.ds(), id).stream()
                        .filter(sibling -> write.covers(sibling.schoolId()))
                        .toList()
                : java.util.List.of());
        model.put("canRecordClerk", write.hasAny());
        return web.page("attendance/student_tab", model);
    }
}
