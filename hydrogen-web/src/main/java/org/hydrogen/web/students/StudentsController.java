package org.hydrogen.web.students;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.enrollment.CreateStudentResult;
import org.hydrogen.domain.enrollment.Enrollment;
import org.hydrogen.domain.enrollment.EnrollmentService;
import org.hydrogen.domain.enrollment.HistoryPage;
import org.hydrogen.domain.enrollment.NewStudent;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.RecordHistoryService;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SearchPage;
import org.hydrogen.domain.enrollment.SearchQuery;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentEdit;
import org.hydrogen.domain.enrollment.StudentSearchService;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.lockers.LockerParkingModels.StudentProfileLockerParkingSummary;
import org.hydrogen.domain.lockers.LockerService;
import org.hydrogen.domain.lockers.ParkingPermitService;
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
 * The student list, the new-student form, and the record, edit and History tabs of one student.
 *
 * <p>The full profile is at {@code /students/{id}/record}, beside the walking-skeleton page at
 * {@code /students/{id}}, so the two never claim the same address. Every handler is audited: the FERPA
 * access log has a row for each request, including the ones that are refused.
 *
 * <p>Pages carry {@code Cache-Control: private, no-store} and {@code Vary: Cookie}. Changes need a signed-in
 * user (the sign-in layer sets the user on the request); the pages themselves can be read without one.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/students")
@AuditsStudentAccess(action = "students")
public class StudentsController {

    static final int PAGE_SIZE = 50;
    private static final int MAX_PAGE = 100_000;
    private static final int HISTORY_PAGE = 20;

    private final StudentWeb web;
    private final StudentService students;
    private final StudentSearchService search;
    private final EnrollmentService enrollments;
    private final RecordHistoryService history;
    private final SchoolDirectory schools;
    private final LockerService lockerService;
    private final ParkingPermitService parkingPermitService;

    @Autowired
    public StudentsController(
            StudentWeb web,
            StudentService students,
            StudentSearchService search,
            EnrollmentService enrollments,
            RecordHistoryService history,
            SchoolDirectory schools,
            ObjectProvider<LockerService> lockerService,
            ObjectProvider<ParkingPermitService> parkingPermitService) {
        this.web = web;
        this.students = students;
        this.search = search;
        this.enrollments = enrollments;
        this.history = history;
        this.schools = schools;
        this.lockerService = lockerService != null ? lockerService.getIfAvailable() : null;
        this.parkingPermitService = parkingPermitService != null ? parkingPermitService.getIfAvailable() : null;
    }

    public StudentsController(StudentWeb web, StudentService students, StudentSearchService search,
            EnrollmentService enrollments, RecordHistoryService history, SchoolDirectory schools) {
        this(web, students, search, enrollments, history, schools, null, null);
    }

    // ---- list -----------------------------------------------------------------------------------------

    @GetMapping
    @AuditsStudentAccess(action = "searched_students")
    public ModelAndView index(
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "page", defaultValue = "1") int page,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        SearchQuery query = SearchQuery.parse(q);
        int pageNo = Math.min(Math.max(1, page), MAX_PAGE);
        SearchPage results = search.search(web.ds(), query, PAGE_SIZE, (pageNo - 1) * PAGE_SIZE, web.viewFilter(actor));
        long pages = Math.max(1, (results.total() + PAGE_SIZE - 1) / PAGE_SIZE);
        Map<String, Object> model = StudentWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("query", query);
        model.put("results", results);
        model.put("pageNo", pageNo);
        model.put("pageCount", pages);
        model.put("canEdit", web.canCreateAnyStudent(actor));
        return web.page("students/index", model);
    }

    // ---- new student ----------------------------------------------------------------------------------

    @GetMapping("/new")
    @AuditsStudentAccess(action = "opened_new_student_form")
    public ModelAndView newForm(HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        if (!web.canCreateAnyStudent(actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return web.page("students/new", newModel(request, actor,
                FormState.of(Map.of("entryDate", LocalDate.now().toString(), "fte", "1.00"), List.of()),
                List.of(), false));
    }

    @PostMapping
    @AuditsStudentAccess(action = "created_student")
    public ModelAndView create(
            @RequestParam Map<String, String> form, HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        if (!web.canCreateAnyStudent(actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        List<Problem> problems = new ArrayList<>();
        NewStudent student = newStudent(form, problems);
        if (student.schoolId() > 0 && !web.canCreateAtSchool(actor, student.schoolId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        if (!problems.isEmpty()) {
            return web.refused("students/new", newModel(request, actor, FormState.of(form, problems), List.of(), false));
        }
        CreateStudentResult result = students.create(web.ds(), actor, student, StudentWeb.ticked(form, "confirmNotDuplicate"),
                web.viewFilter(actor));
        if (result.created()) {
            return web.redirect("/students/" + result.studentId() + "/record?notice=created");
        }
        return web.refused("students/new",
                newModel(request, actor, FormState.of(form, result.problems()), result.duplicates(), result.canConfirm()));
    }

    private Map<String, Object> newModel(
            HttpServletRequest request, long actor, FormState form,
            List<org.hydrogen.domain.enrollment.DuplicateCandidate> duplicates, boolean canConfirm) {
        Map<String, Object> model = StudentWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("canEdit", web.canCreateAnyStudent(actor));
        model.put("form", form);
        model.put("duplicates", duplicates);
        model.put("canConfirm", canConfirm);
        model.put("schools", schools.active(web.ds()).stream()
                .filter(school -> web.canCreateAtSchool(actor, school.id()))
                .toList());
        model.put("grades", StudentWeb.grades());
        model.put("roles", EnrollmentService.ROLES);
        model.put("entryCodeHint", "");
        return model;
    }

    static NewStudent newStudent(Map<String, String> form, List<Problem> problems) {
        LocalDate born = StudentWeb.date(form, "birthDate", problems);
        LocalDate entry = StudentWeb.date(form, "entryDate", problems);
        Integer multiple = StudentWeb.integer(form, "multipleBirthOrder", problems);
        BigDecimal fte = fte(form, problems);
        long school = 0;
        String schoolText = StudentWeb.field(form, "schoolId");
        if (!schoolText.isEmpty()) {
            try {
                school = Long.parseLong(schoolText);
            } catch (NumberFormatException e) {
                problems.add(Problem.of("schoolId", "Choose a school from the list."));
            }
        }
        return NewStudent.builder(StudentWeb.field(form, "firstName"), StudentWeb.field(form, "lastName"), born)
                .middleName(StudentWeb.fieldOrNull(form, "middleName"))
                .generationCode(StudentWeb.fieldOrNull(form, "generationCode"))
                .preferredFirstName(StudentWeb.fieldOrNull(form, "preferredFirstName"))
                .gender(StudentWeb.fieldOrNull(form, "gender"))
                .multipleBirthOrder(multiple)
                .sisId(StudentWeb.fieldOrNull(form, "sisId"))
                .stateStudentId(StudentWeb.fieldOrNull(form, "stateStudentId"))
                .school(school)
                .grade(StudentWeb.field(form, "gradeLevel"))
                .entry(entry)
                .entryCode(StudentWeb.fieldOrNull(form, "entryCode"))
                .fte(fte)
                .role(StudentWeb.fieldOrNull(form, "role"))
                .build();
    }

    /** The FTE typed, or null for "not given" (full time); text that is not a number is a problem. */
    static BigDecimal fte(Map<String, String> form, List<Problem> problems) {
        String text = StudentWeb.field(form, "fte");
        if (text.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException e) {
            problems.add(Problem.of("fte", "Enter FTE as a number, such as 1.00 or 0.50."));
            return null;
        }
    }

    // ---- the record -----------------------------------------------------------------------------------

    @GetMapping("/{id}/record")
    @AuditsStudentAccess(action = "viewed_student")
    public ModelAndView record(
            @PathVariable("id") long id,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "notice", required = false) String notice,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireViewableStudent(actor, id);
        return web.page("students/show", showModel(request, actor, student, q, notice, FormState.empty(), false));
    }

    @GetMapping("/{id}/edit")
    @AuditsStudentAccess(action = "opened_student_edit_form")
    public ModelAndView editForm(
            @PathVariable("id") long id,
            @RequestParam(name = "q", defaultValue = "") String q,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        return web.page("students/show", showModel(request, actor, student, q, null, FormState.filled(editValues(student)), true));
    }

    @PostMapping("/{id}/edit")
    @AuditsStudentAccess(action = "updated_student")
    public ModelAndView edit(
            @PathVariable("id") long id,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        String q = StudentWeb.field(form, "q");
        List<Problem> problems = new ArrayList<>();
        StudentEdit edit = StudentEdit.of(student)
                .sisId(StudentWeb.field(form, "sisId"))
                .stateStudentId(StudentWeb.fieldOrNull(form, "stateStudentId"))
                .firstName(StudentWeb.field(form, "firstName"))
                .middleName(StudentWeb.fieldOrNull(form, "middleName"))
                .lastName(StudentWeb.field(form, "lastName"))
                .generationCode(StudentWeb.fieldOrNull(form, "generationCode"))
                .preferredFirstName(StudentWeb.fieldOrNull(form, "preferredFirstName"))
                .birthDate(StudentWeb.date(form, "birthDate", problems))
                .gender(StudentWeb.fieldOrNull(form, "gender"))
                .multipleBirthOrder(StudentWeb.integer(form, "multipleBirthOrder", problems))
                .graduationCohortYear(StudentWeb.integer(form, "graduationCohortYear", problems))
                .build();
        if (problems.isEmpty()) {
            ServiceResult<Void> result = students.update(web.ds(), actor, id, edit);
            if (result.ok()) {
                return web.redirect("/students/" + id + "/record?notice=saved" + qSuffix(q));
            }
            problems.addAll(result.problems());
        }
        return web.refused("students/show", showModel(request, actor, student, q, null, FormState.of(form, problems), true));
    }

    private Map<String, Object> showModel(
            HttpServletRequest request, long actor, Student student, String q, String notice, FormState form, boolean editing) {
        StudentFrame frame = web.frame(request, actor, student, "record", q, notice);
        List<Enrollment> all = enrollments.forStudent(web.ds(), student.id());
        Map<String, Object> model = StudentWeb.model();
        model.put("frame", frame);
        model.put("form", form);
        model.put("editing", editing);
        model.put("open", all.stream().filter(Enrollment::open).toList());
        StudentProfileLockerParkingSummary lockerParkingSummary = loadLockerParkingSummary(actor, student.id());
        if (lockerParkingSummary != null) {
            model.put("lockerParkingSummary", lockerParkingSummary);
        }
        return model;
    }

    private StudentProfileLockerParkingSummary loadLockerParkingSummary(long actor, long studentId) {
        try {
            if (lockerService != null) {
                return lockerService.loadStudentProfileSummary(web.ds(), actor, studentId);
            }
            if (parkingPermitService != null) {
                return parkingPermitService.loadStudentProfileSummary(web.ds(), actor, studentId);
            }
        } catch (RuntimeException ignored) {
            // Omit optional locker/parking card when unavailable in minimal test contexts.
        }
        return null;
    }

    private static Map<String, String> editValues(Student s) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("sisId", s.sisId());
        values.put("stateStudentId", s.stateStudentId());
        values.put("firstName", s.firstName());
        values.put("middleName", s.middleName());
        values.put("lastName", s.lastName());
        values.put("generationCode", s.generationCode());
        values.put("preferredFirstName", s.preferredFirstName());
        values.put("birthDate", s.birthDate() == null ? null : s.birthDate().toString());
        values.put("gender", s.gender());
        values.put("multipleBirthOrder", s.multipleBirthOrder() == null ? null : s.multipleBirthOrder().toString());
        values.put("graduationCohortYear", s.graduationCohortYear() == null ? null : s.graduationCohortYear().toString());
        values.values().removeIf(java.util.Objects::isNull);
        return values;
    }

    // ---- history --------------------------------------------------------------------------------------

    @GetMapping("/{id}/history")
    @AuditsStudentAccess(action = "viewed_student_history")
    public ModelAndView history(
            @PathVariable("id") long id,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "before", required = false) Long before,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireViewableStudent(actor, id);
        HistoryPage page = history.history(web.ds(), id, HISTORY_PAGE, before);
        Map<String, Object> model = StudentWeb.model();
        model.put("frame", web.frame(request, actor, student, "history", q, null));
        model.put("page", page);
        model.put("firstPage", before == null);
        return web.page("students/history", model);
    }

    static String qSuffix(String q) {
        return q == null || q.isBlank() ? "" : "&q=" + java.net.URLEncoder.encode(q, java.nio.charset.StandardCharsets.UTF_8);
    }
}
