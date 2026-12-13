package org.hydrogen.web.students;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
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
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/**
 * What the student controllers share: the district database of the request, the signed-in person, the
 * response headers a page of student data must carry, the frame every student tab is built from, and the
 * small steps of reading a form.
 */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class StudentWeb {

    private final TenantPoolManager pools;
    private final StudentService students;
    private final StudentSearchService search;
    private final StudentScopeService scope;

    public StudentWeb(TenantPoolManager pools, StudentService students, StudentSearchService search,
            StudentScopeService scope) {
        this.pools = pools;
        this.students = students;
        this.search = search;
        this.scope = scope;
    }

    // ---- the request ----------------------------------------------------------------------------------

    TenantDescriptor tenant() {
        return TenantContext.requireCurrent();
    }

    /**
     * The district's primary database. Student pages read it, not a replica, so a page opened right after a
     * change shows the change.
     */
    DataSource ds() {
        return pools.primaryFor(tenant());
    }

    /** A page of student data is for one person and one request: never stored, never shared between users. */
    void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    /** The signed-in user's id, or null when nobody is signed in. */
    static Long actorOrNull(HttpServletRequest request) {
        return request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0
                ? id.longValue()
                : null;
    }

    /** The signed-in user's id; an unauthenticated request is refused with 401 before anything is read or written. */
    static long actor(HttpServletRequest request) {
        Long actor = actorOrNull(request);
        if (actor == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
        }
        return actor;
    }

    Student requireViewableStudent(long actor, long id) {
        Student student = students.find(ds(), id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!scope.canView(ds(), actor, id)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return student;
    }

    Student requireEditableStudent(long actor, long id) {
        Student student = students.find(ds(), id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!scope.canEdit(ds(), actor, id)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return student;
    }

    ScopeFilter viewFilter(long actor) {
        return scope.viewFilter(ds(), actor);
    }

    boolean canCreateAnyStudent(long actor) {
        return scope.canCreateAnyStudent(ds(), actor);
    }

    boolean canCreateAtSchool(long actor, long schoolId) {
        return scope.canCreateAtSchool(ds(), actor, schoolId);
    }

    boolean canRecordEnrollmentAtSchool(long actor, long schoolId) {
        return scope.canRecordEnrollmentAtSchool(ds(), actor, schoolId);
    }

    boolean canViewGuardian(long actor, long guardianId) {
        return scope.canViewGuardian(ds(), actor, guardianId);
    }

    boolean canViewHousehold(long actor, long householdId) {
        return scope.canViewHousehold(ds(), actor, householdId);
    }

    // ---- pages ----------------------------------------------------------------------------------------

    StudentFrame frame(HttpServletRequest request, long actor, Student student, String tab, String q, String notice) {
        String text = q == null ? "" : q.trim();
        Neighbors neighbors = Neighbors.none();
        SearchQuery query = SearchQuery.parse(text);
        ScopeFilter filter = viewFilter(actor);
        Neighbors found = search.neighbors(ds(), query, student.id(), filter);
        if (found.position() == 0 && query.status() != SearchQuery.Status.ALL) {
            found = search.neighbors(ds(), query.withAllStatuses(), student.id(), filter);
        }
        if (found.position() > 0) {
            neighbors = found;
        }
        return new StudentFrame(tenant().displayName(), PrivacyBlurFilter.isBlurred(request), student, tab, text, neighbors,
                Notices.text(notice), scope.canEdit(ds(), actor, student.id()));
    }

    ModelAndView page(String view, Map<String, Object> model) {
        return new ModelAndView(view, model);
    }

    /** A page that refuses what was sent: the same page again, with 422 and the problems on it. */
    ModelAndView refused(String view, Map<String, Object> model) {
        return new ModelAndView(view, model, HttpStatus.UNPROCESSABLE_ENTITY);
    }

    /** 303 See Other to a path on this site: after a change the browser asks for the page with GET. */
    ModelAndView redirect(String path) {
        RedirectView view = new RedirectView(URI.create(path).toString(), true, false, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(view);
    }

    static Map<String, Object> model() {
        return new LinkedHashMap<>();
    }

    // ---- forms ----------------------------------------------------------------------------------------

    /** The value, trimmed; empty when missing. */
    static String field(Map<String, String> form, String name) {
        String value = form.get(name);
        return value == null ? "" : value.trim();
    }

    static String fieldOrNull(Map<String, String> form, String name) {
        String value = field(form, name);
        return value.isEmpty() ? null : value;
    }

    /** A date typed as 2026-09-02; empty is null, and anything else that is not a date is a problem. */
    static LocalDate date(Map<String, String> form, String name, List<Problem> problems) {
        String value = field(form, name);
        if (value.isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            problems.add(Problem.of(name, "Use a date like 2026-09-02."));
            return null;
        }
    }

    static Integer integer(Map<String, String> form, String name, List<Problem> problems) {
        String value = field(form, name);
        if (value.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            problems.add(Problem.of(name, "Enter a whole number."));
            return null;
        }
    }

    static boolean ticked(Map<String, String> form, String name) {
        String value = field(form, name);
        return value.equals("on") || value.equals("true") || value.equals("yes") || value.equals("1");
    }

    /** The grades a picker offers. */
    static List<String> grades() {
        List<String> grades = new ArrayList<>(List.of("PK", "K"));
        for (int g = 1; g <= 12; g++) {
            grades.add(String.format("%02d", g));
        }
        return grades;
    }
}
