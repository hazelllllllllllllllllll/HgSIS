package org.hydrogen.web.scheduling;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.Neighbors;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.SearchQuery;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentSearchService;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.enrollment.StudentSummary;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.domain.scheduling.RosterEntry;
import org.hydrogen.domain.scheduling.SchedulingScopeService;
import org.hydrogen.domain.scheduling.Section;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Shared web helpers for scheduling controllers: primary district datasource lookup, FERPA no-store headers,
 * signed-in actor extraction, cross-campus student &amp; section scope checks, and form parsing.
 */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class SchedulingWeb {

    private static final Map<String, String> NOTICES = Map.of(
            "section_created", "Section created.",
            "student_enrolled", "Student enrolled in section.",
            "student_dropped", "Student dropped from section. History is preserved.",
            "section_added", "Class added to schedule.",
            "section_dropped", "Class dropped from schedule. History is preserved.");

    private final TenantPoolManager pools;
    private final StudentService students;
    private final StudentSearchService search;
    private final StudentScopeService studentScope;
    private final SchedulingScopeService schedulingScope;

    public SchedulingWeb(
            TenantPoolManager pools,
            StudentService students,
            StudentSearchService search,
            StudentScopeService studentScope,
            SchedulingScopeService schedulingScope) {
        this.pools = pools;
        this.students = students;
        this.search = search;
        this.studentScope = studentScope;
        this.schedulingScope = schedulingScope;
    }

    public TenantDescriptor tenant() {
        return TenantContext.requireCurrent();
    }

    public DataSource ds() {
        return pools.primaryFor(tenant());
    }

    public void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    public static long actor(HttpServletRequest request) {
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    public static String noticeText(String code) {
        return code == null ? null : NOTICES.get(code);
    }

    public Student requireViewableStudentSchedule(long actor, long studentId) {
        Student student = students.find(ds(), studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!schedulingScope.canViewStudentSchedule(ds(), actor, studentId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return student;
    }

    public Student requireEditableStudentSchedule(long actor, long studentId) {
        Student student = students.find(ds(), studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!schedulingScope.canEditStudentSchedule(ds(), actor, studentId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return student;
    }

    public Neighbors neighborsFor(long actor, Student student, String q) {
        String text = q == null ? "" : q.trim();
        SearchQuery query = SearchQuery.parse(text);
        ScopeFilter filter = studentScope.viewFilter(ds(), actor);
        Neighbors found = search.neighbors(ds(), query, student.id(), filter);
        if (found.position() == 0 && query.status() != SearchQuery.Status.ALL) {
            found = search.neighbors(ds(), query.withAllStatuses(), student.id(), filter);
        }
        return found.position() > 0 ? found : Neighbors.none();
    }

    /**
     * Returns the subset of roster student IDs whose full home-school schedule {@code actor} is permitted
     * to open. Host-building teachers and registrars viewing visiting students get no full-schedule links.
     */
    public Set<Long> viewableScheduleStudentIds(long actor, List<RosterEntry> roster) {
        Set<Long> allowed = new LinkedHashSet<>();
        for (RosterEntry entry : roster) {
            if (schedulingScope.canViewStudentSchedule(ds(), actor, entry.studentId())) {
                allowed.add(entry.studentId());
            }
        }
        return allowed;
    }

    /**
     * The roster as {@code actor} may see it across the cross-campus boundary: a visiting student's row keeps
     * name, grade, home school and seat, but the student number is dropped unless the actor may open that
     * student's own record.
     */
    public List<RosterEntry> rosterFor(long actor, List<RosterEntry> roster) {
        Set<Long> viewable = viewableScheduleStudentIds(actor, roster);
        return roster.stream()
                .map(entry -> viewable.contains(entry.studentId()) ? entry : entry.withoutStudentNumber())
                .toList();
    }

    public List<StudentSummary> schedulableStudents(long actor, Section section) {
        if (!schedulingScope.canEditMasterAtSchool(ds(), actor, section.schoolId())) {
            return List.of();
        }
        ScopeFilter filter = studentScope.viewFilter(ds(), actor);
        return search.search(ds(), SearchQuery.parse(""), 200, 0, filter).rows().stream()
                .filter(row -> schedulingScope.canEditStudentSchedule(ds(), actor, row.id()))
                .toList();
    }

    public ModelAndView page(String view, Map<String, Object> model) {
        return new ModelAndView(view, model);
    }

    public ModelAndView refused(String view, Map<String, Object> model) {
        return new ModelAndView(view, model, HttpStatus.UNPROCESSABLE_CONTENT);
    }

    public ModelAndView redirect(String path) {
        RedirectView view = new RedirectView(URI.create(path).toString(), true, false, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(view);
    }

    public static Map<String, Object> model() {
        return new LinkedHashMap<>();
    }

    public static String field(Map<String, String> form, String name) {
        String val = form.get(name);
        return val == null ? "" : val.trim();
    }

    public static String fieldOrNull(Map<String, String> form, String name) {
        String val = field(form, name);
        return val.isEmpty() ? null : val;
    }

    public static Long longOrNull(Map<String, String> form, String name, List<Problem> problems, String label) {
        String val = field(form, name);
        if (val.isEmpty()) {
            return null;
        }
        try {
            return Long.valueOf(val);
        } catch (NumberFormatException e) {
            problems.add(Problem.of(name, "Choose a valid " + label + "."));
            return null;
        }
    }

    public static long requiredLong(Map<String, String> form, String name, List<Problem> problems, String message) {
        String val = field(form, name);
        if (val.isEmpty()) {
            problems.add(Problem.of(name, message));
            return 0L;
        }
        try {
            return Long.parseLong(val);
        } catch (NumberFormatException e) {
            problems.add(Problem.of(name, message));
            return 0L;
        }
    }

    public static Integer integerOrNull(Map<String, String> form, String name, List<Problem> problems, String label) {
        String val = field(form, name);
        if (val.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(val);
        } catch (NumberFormatException e) {
            problems.add(Problem.of(name, "Enter a whole number for " + label + "."));
            return null;
        }
    }

    public static LocalDate dateOrDefault(
            Map<String, String> form, String name, LocalDate fallback, List<Problem> problems) {
        String val = field(form, name);
        if (val.isEmpty()) {
            return fallback;
        }
        try {
            return LocalDate.parse(val);
        } catch (DateTimeParseException e) {
            problems.add(Problem.of(name, "Use a date formatted as YYYY-MM-DD."));
            return null;
        }
    }
}
