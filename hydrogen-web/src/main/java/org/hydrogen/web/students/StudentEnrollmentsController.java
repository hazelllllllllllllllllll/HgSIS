package org.hydrogen.web.students;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.assets.AssetWithdrawalGuardService;
import org.hydrogen.domain.enrollment.Enrollment;
import org.hydrogen.domain.enrollment.EnrollmentChange;
import org.hydrogen.domain.enrollment.EnrollmentRequest;
import org.hydrogen.domain.enrollment.EnrollmentService;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.TransferRequest;
import org.hydrogen.domain.enrollment.WithdrawRequest;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.springframework.beans.factory.ObjectProvider;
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
 * The Enrollment &amp; FTE tab of a student: enroll, change grade or FTE or kind, transfer to another school,
 * and withdraw. An enrollment is closed with an exit code, never deleted, and the student stays. An enrollment
 * in an address must belong to the student in that address, or it is a 404.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/students/{id}/enrollments")
@AuditsStudentAccess(action = "students_enrollments")
public class StudentEnrollmentsController {

    private final StudentWeb web;
    private final EnrollmentService enrollments;
    private final SchoolDirectory schools;
    private final AssetWithdrawalGuardService assetGuard;

    public StudentEnrollmentsController(
            StudentWeb web,
            EnrollmentService enrollments,
            SchoolDirectory schools,
            ObjectProvider<AssetWithdrawalGuardService> assetGuardProvider) {
        this.web = web;
        this.enrollments = enrollments;
        this.schools = schools;
        this.assetGuard = assetGuardProvider != null ? assetGuardProvider.getIfAvailable() : null;
    }

    @GetMapping
    @AuditsStudentAccess(action = "viewed_student_enrollments")
    public ModelAndView show(
            @PathVariable("id") long id,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "notice", required = false) String notice,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireViewableStudent(actor, id);
        return web.page("students/enrollments", model(request, actor, student, q, notice, FormState.empty(), "", 0));
    }

    @PostMapping
    @AuditsStudentAccess(action = "enrolled_student")
    public ModelAndView enroll(
            @PathVariable("id") long id, @RequestParam Map<String, String> form, HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        String q = StudentWeb.field(form, "q");
        List<Problem> problems = new ArrayList<>();
        long school = number(form, "schoolId", problems);
        if (!web.canCreateAnyStudent(actor) || (school > 0 && !web.canRecordEnrollmentAtSchool(actor, school))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        LocalDate start = StudentWeb.date(form, "startDate", problems);
        BigDecimal fte = StudentsController.fte(form, problems);
        Boolean primary = switch (StudentWeb.field(form, "primary")) {
            case "yes" -> Boolean.TRUE;
            case "no" -> Boolean.FALSE;
            default -> null;
        };
        ServiceResult<Long> result = problems.isEmpty()
                ? enrollments.enroll(web.ds(), actor, id, EnrollmentRequest.at(school, StudentWeb.field(form, "gradeLevel"), start)
                        .entryCode(StudentWeb.fieldOrNull(form, "entryCode"))
                        .fte(fte)
                        .role(StudentWeb.fieldOrNull(form, "role"))
                        .primary(primary)
                        .build())
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/students/" + id + "/enrollments?notice=enrolled" + StudentsController.qSuffix(q));
        }
        return web.refused("students/enrollments",
                model(request, actor, student, q, null, FormState.of(form, result.problems()), "enroll", 0));
    }

    @PostMapping("/{enrollmentId}")
    @AuditsStudentAccess(action = "updated_enrollment")
    public ModelAndView change(
            @PathVariable("id") long id, @PathVariable("enrollmentId") long enrollmentId, @RequestParam Map<String, String> form,
            HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        Enrollment current = owned(id, enrollmentId);
        if (!web.canRecordEnrollmentAtSchool(actor, current.schoolId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        String q = StudentWeb.field(form, "q");
        List<Problem> problems = new ArrayList<>();
        BigDecimal fte = StudentsController.fte(form, problems);
        ServiceResult<Void> result = problems.isEmpty()
                ? enrollments.update(web.ds(), actor, enrollmentId, EnrollmentChange.of(current)
                        .gradeLevel(StudentWeb.field(form, "gradeLevel"))
                        .fte(fte)
                        .role(StudentWeb.field(form, "role"))
                        .build())
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/students/" + id + "/enrollments?notice=enrollment_saved" + StudentsController.qSuffix(q));
        }
        return web.refused("students/enrollments",
                model(request, actor, student, q, null, FormState.of(form, result.problems()), "change", enrollmentId));
    }

    @PostMapping("/{enrollmentId}/transfer")
    @AuditsStudentAccess(action = "transferred_student")
    public ModelAndView transfer(
            @PathVariable("id") long id, @PathVariable("enrollmentId") long enrollmentId, @RequestParam Map<String, String> form,
            HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        Enrollment current = owned(id, enrollmentId);
        if (!web.canRecordEnrollmentAtSchool(actor, current.schoolId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        String q = StudentWeb.field(form, "q");
        List<Problem> problems = new ArrayList<>();
        long school = number(form, "schoolId", problems);
        if (school > 0 && !web.canRecordEnrollmentAtSchool(actor, school)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        LocalDate date = StudentWeb.date(form, "date", problems);
        ServiceResult<Long> result = problems.isEmpty()
                ? enrollments.transfer(web.ds(), actor, enrollmentId, new TransferRequest(school, date,
                        StudentWeb.fieldOrNull(form, "exitCode"), StudentWeb.fieldOrNull(form, "entryCode")))
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/students/" + id + "/enrollments?notice=transferred" + StudentsController.qSuffix(q));
        }
        return web.refused("students/enrollments",
                model(request, actor, student, q, null, FormState.of(form, result.problems()), "transfer", enrollmentId));
    }

    @PostMapping("/{enrollmentId}/withdraw")
    @AuditsStudentAccess(action = "withdrew_student")
    public ModelAndView withdraw(
            @PathVariable("id") long id, @PathVariable("enrollmentId") long enrollmentId, @RequestParam Map<String, String> form,
            HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        Enrollment current = owned(id, enrollmentId);
        if (!web.canRecordEnrollmentAtSchool(actor, current.schoolId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        String q = StudentWeb.field(form, "q");
        List<Problem> problems = new ArrayList<>();
        LocalDate date = StudentWeb.date(form, "date", problems);
        ServiceResult<Void> result = problems.isEmpty()
                ? enrollments.withdraw(web.ds(), actor, enrollmentId, new WithdrawRequest(date, StudentWeb.fieldOrNull(form, "exitCode")))
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/students/" + id + "/enrollments?notice=withdrawn" + StudentsController.qSuffix(q));
        }
        return web.refused("students/enrollments",
                model(request, actor, student, q, null, FormState.of(form, result.problems()), "withdraw", enrollmentId));
    }

    // ---- page model -----------------------------------------------------------------------------------

    private Map<String, Object> model(
            HttpServletRequest request, long actor, Student student, String q, String notice, FormState form, String activeForm,
            long activeEnrollment) {
        Map<String, Object> model = StudentWeb.model();
        model.put("frame", web.frame(request, actor, student, "enrollments", q, notice));
        model.put("enrollments", enrollments.forStudent(web.ds(), student.id()));
        model.put("schools", schools.active(web.ds()).stream()
                .filter(s -> web.canRecordEnrollmentAtSchool(actor, s.id()))
                .toList());
        model.put("exitCodes", enrollments.exitCodes());
        model.put("roles", EnrollmentService.ROLES);
        model.put("grades", StudentWeb.grades());
        model.put("form", form);
        model.put("activeForm", activeForm);
        model.put("activeEnrollment", activeEnrollment);
        model.put("today", LocalDate.now().toString());
        model.put("assetGuard", assetGuard != null ? assetGuard.previewWithdrawalGuard(web.ds(), student.id()).orElse(null) : null);
        return model;
    }

    private Enrollment owned(long studentId, long enrollmentId) {
        return enrollments.find(web.ds(), enrollmentId)
                .filter(e -> e.studentId() == studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private static long number(Map<String, String> form, String name, List<Problem> problems) {
        String text = StudentWeb.field(form, name);
        if (text.isEmpty()) {
            problems.add(Problem.of(name, "Choose a school."));
            return 0;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            problems.add(Problem.of(name, "Choose a school from the list."));
            return 0;
        }
    }
}
