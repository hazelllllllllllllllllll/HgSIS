package org.hydrogen.domain.scheduling;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Evaluates scheduling and cross-campus FERPA boundaries for master schedule pages, section rosters, and
 * student schedules.
 *
 * <p><b>Cross-campus FERPA rule:</b> Staff at a host building ({@code sections.host_school_id}) may view the
 * roster of sections hosted at their building (seeing visiting students' name, grade, home school, and seat
 * in that hosted section only), even when a visiting student also holds a non-primary {@code center_program}
 * enrollment at the host building. They may never view or mutate visiting students' full home-school schedules.
 *
 * <p>Student-level checks are SQL predicates on {@code dbo.students s}, so a roster or a search resolves in one
 * query whatever its size.
 */
public final class SchedulingScopeService {

    public static final String PERM_SCHEDULING_VIEW = "scheduling.view";
    public static final String PERM_SCHEDULING_EDIT_MASTER = "scheduling.edit_master";
    public static final String PERM_SCHEDULING_MANAGE_COURSES = "scheduling.manage_courses";
    public static final String PERM_SECTIONS_VIEW_ANY = "sections.view_any";
    public static final String PERM_DISTRICT_SETTINGS = "district.settings";

    /** Most search terms honoured by {@link #searchSchedulableStudents}. */
    private static final int MAX_SEARCH_TERMS = 4;

    public record SchoolScope(boolean unrestricted, Set<Long> schoolIds) {
        public SchoolScope {
            schoolIds = Set.copyOf(Objects.requireNonNull(schoolIds, "schoolIds"));
        }

        public boolean isNone() {
            return !unrestricted && schoolIds.isEmpty();
        }

        public boolean allows(long schoolId) {
            return unrestricted || schoolIds.contains(schoolId);
        }
    }

    private record Fragment(String sql, List<Object> params) {}

    private record RosterGrant(boolean wideReach, boolean schedulingPermission, boolean teaches) {}

    private final StudentScopeService studentScope;

    public SchedulingScopeService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    /** Schools whose master schedule the actor may view ({@code scheduling.view} or {@code scheduling.edit_master}). */
    public SchoolScope masterViewScope(DataSource ds, long userId) {
        return schoolScopeForPermissions(ds, userId, List.of(
                PERM_SCHEDULING_VIEW, PERM_SCHEDULING_EDIT_MASTER, PERM_DISTRICT_SETTINGS));
    }

    /** Schools whose master schedule sections the actor may create or edit ({@code scheduling.edit_master}). */
    public SchoolScope masterEditScope(DataSource ds, long userId) {
        return schoolScopeForPermissions(ds, userId, List.of(
                PERM_SCHEDULING_EDIT_MASTER, PERM_DISTRICT_SETTINGS));
    }

    public boolean canEditMasterAtSchool(DataSource ds, long userId, long schoolId) {
        return masterEditScope(ds, userId).allows(schoolId);
    }

    /** Whether {@code userId} may open {@code section}'s roster page at all (see {@link #rosterVisibility}). */
    public boolean canViewSectionRoster(DataSource ds, long userId, Section section) {
        return rosterVisibility(ds, userId, section).isPresent();
    }

    /**
     * What {@code userId} may see of {@code section}'s roster, or empty when the roster page is closed to them.
     * Every grant counted is active and covers the offering school, the host school, or the whole district.
     * <ul>
     *   <li><b>Every seat:</b> a role with {@code open_enrollments} or {@code all_enrollments} reach that also
     *       holds one of the permissions below (scheduling, registrar and admin staff, including host-building
     *       staff for a hosted section; a nurse or other wide-reach role without them sees nothing), or a teacher
     *       ({@code own_classes}) with an active, in-date {@code section_teachers} row on the section.
     *   <li><b>Only students in reach:</b> a role holding {@code sections.view_any}, {@code scheduling.view},
     *       {@code scheduling.edit_master} or {@code district.settings} whose reach is narrower (such as a
     *       {@code caseload} counselor). The page opens, but a seat shows only when
     *       {@link StudentScopeService#viewFilter} resolves its student for the viewer. Caseloads resolve no one
     *       yet, so a counselor sees the section with an empty roster (200, no rows) rather than a 403.
     * </ul>
     * The student number and the link to the student's schedule are kept only for students whose full schedule
     * the viewer may open ({@link #canViewStudentSchedule}).
     */
    public Optional<RosterVisibility> rosterVisibility(DataSource ds, long userId, Section section) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(section, "section");
        RosterGrant grant = rosterGrant(JdbcClient.create(ds), userId, section);
        boolean allRows = grant.wideReach() || grant.teaches();
        if (!allRows && !grant.schedulingPermission()) {
            return Optional.empty();
        }
        ScopeFilter view = studentScope.viewFilter(ds, userId);
        Fragment full = fullScheduleView(view, userId);
        Fragment edit = scheduleEdit(view, userId);
        return Optional.of(new RosterVisibility(
                allRows, view.sql(), view.params(), full.sql(), full.params(), edit.sql(), edit.params()));
    }

    /**
     * Whether {@code userId} may view {@code studentId}'s full schedule across all schools.
     *
     * <p>Requires {@link StudentScopeService#canView(DataSource, long, long)} AND an active assignment that
     * covers the student's <b>primary</b> enrollment school (or is district-wide), preventing a host-school
     * user at a career center from viewing a visiting student's home-school schedule.
     */
    public boolean canViewStudentSchedule(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        return matchesStudent(ds, studentId, fullScheduleView(studentScope.viewFilter(ds, userId), userId));
    }

    /**
     * Whether {@code userId} may add or drop sections on {@code studentId}'s schedule: requires full-schedule
     * reach at the student's primary school (or district-wide) plus {@code scheduling.view} or
     * {@code scheduling.edit_master}.
     */
    public boolean canEditStudentSchedule(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        return matchesStudent(ds, studentId, scheduleEdit(studentScope.viewFilter(ds, userId), userId));
    }

    /**
     * Students whose schedule {@code userId} may edit ({@link #canEditStudentSchedule}) matching every term of
     * {@code query} against last, first or preferred name or student number (prefix match), at most
     * {@code limit} of them, ordered by name. Scope and limit are applied in SQL. A blank query returns nothing.
     */
    public List<SchedulableStudent> searchSchedulableStudents(DataSource ds, long userId, String query, int limit) {
        Objects.requireNonNull(ds, "ds");
        List<String> terms = searchTerms(query);
        if (terms.isEmpty() || limit <= 0) {
            return List.of();
        }
        ScopeFilter view = studentScope.viewFilter(ds, userId);
        if (view.isNone()) {
            return List.of();
        }
        Fragment edit = scheduleEdit(view, userId);
        List<Object> params = new ArrayList<>();
        params.add(limit);
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (?) s.id, s.sis_id, s.first_name, s.last_name, s.preferred_first_name, s.grade_level
                FROM dbo.students s
                WHERE """).append(' ').append(edit.sql());
        params.addAll(edit.params());
        for (String term : terms) {
            String like = escapeLike(term) + "%";
            sql.append(" AND (s.last_name LIKE ? ESCAPE '\\' OR s.first_name LIKE ? ESCAPE '\\'"
                    + " OR s.preferred_first_name LIKE ? ESCAPE '\\' OR s.sis_id LIKE ? ESCAPE '\\')");
            params.add(like);
            params.add(like);
            params.add(like);
            params.add(like);
        }
        sql.append(" ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> {
            String first = rs.getString("first_name");
            String last = rs.getString("last_name");
            String preferred = rs.getString("preferred_first_name");
            String name = preferred != null && !preferred.isBlank() && !preferred.equals(first)
                    ? last + ", " + first + " (" + preferred + ")"
                    : last + ", " + first;
            return new SchedulableStudent(rs.getLong("id"), rs.getString("sis_id"), name, rs.getString("grade_level"));
        }).list();
    }

    // ---- predicates ---------------------------------------------------------------------------------

    /** In view reach AND primary-school schedule reach: the student's record and full schedule may be opened. */
    private static Fragment fullScheduleView(ScopeFilter view, long userId) {
        return both(view, primaryScheduleGrant(userId, false));
    }

    /** In view reach AND primary-school schedule reach with a scheduling permission: the schedule may be changed. */
    private static Fragment scheduleEdit(ScopeFilter view, long userId) {
        return both(view, primaryScheduleGrant(userId, true));
    }

    private static Fragment both(ScopeFilter view, Fragment grant) {
        if (view.isNone()) {
            return new Fragment("1 = 0", List.of());
        }
        List<Object> params = new ArrayList<>(view.params());
        params.addAll(grant.params());
        return new Fragment("(" + view.sql() + " AND " + grant.sql() + ")", params);
    }

    /**
     * True for students {@code s} whose primary enrollment school (or, with no primary enrollment, their
     * {@code students.school_id}) is covered by one of the user's active {@code open_enrollments}/
     * {@code all_enrollments} assignments, or who are covered by a district-wide one.
     */
    private static Fragment primaryScheduleGrant(long userId, boolean requireSchedulingPermission) {
        String permClause = requireSchedulingPermission
                ? " AND EXISTS (SELECT 1 FROM dbo.role_permissions rpg WHERE rpg.role_id = rg.id"
                        + " AND rpg.permission_key IN (N'scheduling.view', N'scheduling.edit_master', N'district.settings'))"
                : "";
        String sql = "EXISTS (SELECT 1 FROM dbo.user_role_assignments urg"
                + " JOIN dbo.roles rg ON rg.id = urg.role_id"
                + " JOIN dbo.users ug ON ug.id = urg.user_id"
                + " WHERE urg.user_id = ? AND urg.active = 1"
                + " AND (urg.ended_at IS NULL OR urg.ended_at > SYSUTCDATETIME())"
                + " AND ug.status = N'active'"
                + " AND rg.reach IN (N'open_enrollments', N'all_enrollments')"
                + permClause
                + " AND (urg.school_id IS NULL"
                + " OR EXISTS (SELECT 1 FROM dbo.enrollments eg WHERE eg.student_id = s.id"
                + " AND eg.school_id = urg.school_id AND eg.is_primary = 1"
                + " AND (rg.reach = N'all_enrollments' OR eg.end_date IS NULL))"
                + " OR (NOT EXISTS (SELECT 1 FROM dbo.enrollments epg WHERE epg.student_id = s.id AND epg.is_primary = 1)"
                + " AND s.school_id = urg.school_id)))";
        return new Fragment(sql, List.of(userId));
    }

    private static boolean matchesStudent(DataSource ds, long studentId, Fragment predicate) {
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        params.addAll(predicate.params());
        return JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.students s WHERE s.id = ? AND " + predicate.sql())
                .params(params)
                .query(Long.class)
                .single() > 0;
    }

    /** One query: the user's grants covering the section's offering or host school (or district-wide). */
    private static RosterGrant rosterGrant(JdbcClient jdbc, long userId, Section section) {
        long offering = section.schoolId();
        long host = section.effectiveSchoolId();
        return jdbc.sql("""
                SELECT COALESCE(MAX(CASE WHEN g.wide = 1 AND g.perm = 1 THEN 1 ELSE 0 END), 0) AS wide, COALESCE(MAX(g.perm), 0) AS perm, COALESCE(MAX(g.teaches), 0) AS teaches
                FROM (
                    SELECT CASE WHEN r.reach IN (N'open_enrollments', N'all_enrollments') THEN 1 ELSE 0 END AS wide,
                           CASE WHEN EXISTS (
                               SELECT 1 FROM dbo.role_permissions rp
                               WHERE rp.role_id = r.id
                                 AND rp.permission_key IN (N'sections.view_any', N'scheduling.view',
                                                           N'scheduling.edit_master', N'district.settings')
                           ) THEN 1 ELSE 0 END AS perm,
                           CASE WHEN r.reach = N'own_classes' AND EXISTS (
                               SELECT 1 FROM dbo.section_teachers st
                               WHERE st.user_id = ura.user_id
                                 AND st.section_id = ?
                                 AND st.active = 1
                                 AND (st.starts_on IS NULL OR st.starts_on <= CAST(SYSUTCDATETIME() AS DATE))
                                 AND (st.ends_on IS NULL OR st.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                           ) THEN 1 ELSE 0 END AS teaches
                    FROM dbo.user_role_assignments ura
                    JOIN dbo.roles r ON r.id = ura.role_id
                    JOIN dbo.users u ON u.id = ura.user_id
                    WHERE ura.user_id = ?
                      AND ura.active = 1
                      AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                      AND u.status = N'active'
                      AND (ura.school_id IS NULL OR ura.school_id = ? OR ura.school_id = ?)
                ) g
                """)
                .params(section.id(), userId, offering, host)
                .query((rs, n) -> new RosterGrant(rs.getInt("wide") == 1, rs.getInt("perm") == 1, rs.getInt("teaches") == 1))
                .single();
    }

    private static List<String> searchTerms(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        List<String> terms = new ArrayList<>();
        for (String raw : query.trim().split("[\\s,]+")) {
            String term = raw.trim();
            if (!term.isEmpty() && terms.size() < MAX_SEARCH_TERMS) {
                terms.add(term.length() > 60 ? term.substring(0, 60) : term);
            }
        }
        return terms;
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_").replace("[", "\\[");
    }

    private static SchoolScope schoolScopeForPermissions(DataSource ds, long userId, List<String> permissions) {
        Objects.requireNonNull(ds, "ds");
        String placeholders = String.join(", ", permissions.stream().map(p -> "?").toList());
        String sql = """
                SELECT ura.school_id
                FROM dbo.user_role_assignments ura
                JOIN dbo.roles r ON r.id = ura.role_id
                JOIN dbo.users u ON u.id = ura.user_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND u.status = N'active'
                  AND EXISTS (
                      SELECT 1 FROM dbo.role_permissions rp
                      WHERE rp.role_id = r.id
                        AND rp.permission_key IN (""" + placeholders + ") )";
        List<Object> params = new ArrayList<>();
        params.add(userId);
        params.addAll(permissions);

        List<Long> rows = JdbcClient.create(ds)
                .sql(sql)
                .params(params)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    return rs.wasNull() ? null : schoolId;
                })
                .list();
        if (rows.isEmpty()) {
            return new SchoolScope(false, Set.of());
        }
        Set<Long> schools = new LinkedHashSet<>();
        for (Long schoolId : rows) {
            if (schoolId == null) {
                return new SchoolScope(true, Set.of());
            }
            schools.add(schoolId);
        }
        return new SchoolScope(false, schools);
    }
}
