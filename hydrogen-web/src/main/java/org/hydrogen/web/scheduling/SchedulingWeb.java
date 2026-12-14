package org.hydrogen.web.scheduling;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.domain.scheduling.SchedulingScopeService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
        this(pools, students, search, studentScope, schedulingScope, SchedulingClock.DISTRICT_ZONE.getId());
    }

    @Autowired
    public SchedulingWeb(
            TenantPoolManager pools,
            StudentService students,
            StudentSearchService search,
            StudentScopeService studentScope,
            SchedulingScopeService schedulingScope,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String districtTimeZone) {
        this.pools = pools;
        this.students = students;
        this.search = search;
        this.studentScope = studentScope;
        this.schedulingScope = schedulingScope;
        if (districtTimeZone != null && !districtTimeZone.isBlank()) {
            SchedulingClock.configureDistrictZone(ZoneId.of(districtTimeZone.trim()));
        }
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

    private static final String TODAY_ATTRIBUTE = SchedulingWeb.class.getName() + ".TODAY";

    /**
     * The district's today ({@link org.hydrogen.domain.scheduling.SchedulingClock}), computed once per request so
     * the seat count, roster, student tab and form defaults all use the same date.
     */
    public static LocalDate today(HttpServletRequest request) {
        if (request.getAttribute(TODAY_ATTRIBUTE) instanceof LocalDate cached) {
            return cached;
        }
        LocalDate today = org.hydrogen.domain.scheduling.SchedulingClock.today();
        request.setAttribute(TODAY_ATTRIBUTE, today);
        return today;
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
