package org.hydrogen.domain.scheduling;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Evaluates scheduling and cross-campus FERPA boundaries for master schedule pages, section rosters, and
 * student schedules.
 *
 * <p><b>Cross-campus FERPA rule:</b> Staff at a host building ({@code sections.host_school_id}) may view the
 * roster of sections hosted at their building (seeing visiting students' name, grade, home school, and seat
 * in that hosted section only), even when a visiting student also holds a non-primary {@code center_program}
 * enrollment at the host building. They may never view or mutate visiting students' full home-school schedules.
 */
public final class SchedulingScopeService {

    public static final String PERM_SCHEDULING_VIEW = "scheduling.view";
    public static final String PERM_SCHEDULING_EDIT_MASTER = "scheduling.edit_master";
    public static final String PERM_SCHEDULING_MANAGE_COURSES = "scheduling.manage_courses";
    public static final String PERM_SECTIONS_VIEW_ANY = "sections.view_any";
    public static final String PERM_DISTRICT_SETTINGS = "district.settings";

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

    /**
     * Whether {@code userId} may view {@code section}'s roster:
     * <ul>
     *   <li>Office/scheduling staff with {@code open_enrollments}/{@code all_enrollments} reach or
     *       {@code sections.view_any}/{@code scheduling.view}/{@code scheduling.edit_master} covering either
     *       {@code section.schoolId()} or {@code section.hostSchoolId()}, OR
     *   <li>A teacher ({@code own_classes}) covering {@code section.schoolId()} or {@code section.hostSchoolId()}
     *       with an active, currently in-date {@code section_teachers} assignment on {@code section.id()}.
     * </ul>
     */
    public boolean canViewSectionRoster(DataSource ds, long userId, Section section) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(section, "section");
        JdbcClient jdbc = JdbcClient.create(ds);
        long offering = section.schoolId();
        long host = section.hostSchoolId() != null ? section.hostSchoolId() : offering;

        long wideReach = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.user_role_assignments ura
                JOIN dbo.roles r ON r.id = ura.role_id
                JOIN dbo.users u ON u.id = ura.user_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND u.status = N'active'
                  AND (ura.school_id IS NULL OR ura.school_id = ? OR ura.school_id = ?)
                  AND (
                      r.reach IN (N'open_enrollments', N'all_enrollments')
                      OR EXISTS (
                          SELECT 1 FROM dbo.role_permissions rp
                          WHERE rp.role_id = r.id
                            AND rp.permission_key IN (N'sections.view_any', N'scheduling.view', N'scheduling.edit_master', N'district.settings')
                      )
                  )
                """).params(userId, offering, host).query(Long.class).single();
        if (wideReach > 0) {
            return true;
        }

        long teacherReach = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.user_role_assignments ura
                JOIN dbo.roles r ON r.id = ura.role_id
                JOIN dbo.users u ON u.id = ura.user_id
                JOIN dbo.section_teachers st ON st.user_id = ura.user_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND u.status = N'active'
                  AND r.reach = N'own_classes'
                  AND (ura.school_id IS NULL OR ura.school_id = ? OR ura.school_id = ?)
                  AND st.section_id = ?
                  AND st.active = 1
                  AND (st.starts_on IS NULL OR st.starts_on <= CAST(SYSUTCDATETIME() AS DATE))
                  AND (st.ends_on IS NULL OR st.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                """).params(userId, offering, host, section.id()).query(Long.class).single();
        return teacherReach > 0;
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
        if (!studentScope.canView(ds, userId, studentId)) {
            return false;
        }
        return hasPrimaryStudentScheduleGrant(JdbcClient.create(ds), userId, studentId, false);
    }

    /**
     * Whether {@code userId} may add or drop sections on {@code studentId}'s schedule: requires full-schedule
     * reach at the student's primary school (or district-wide) plus {@code scheduling.view} or
     * {@code scheduling.edit_master}.
     */
    public boolean canEditStudentSchedule(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!studentScope.canView(ds, userId, studentId)) {
            return false;
        }
        return hasPrimaryStudentScheduleGrant(JdbcClient.create(ds), userId, studentId, true);
    }

    private static boolean hasPrimaryStudentScheduleGrant(
            JdbcClient jdbc, long userId, long studentId, boolean requireSchedulingPermission) {
        String permClause = requireSchedulingPermission
                ? """
                  AND EXISTS (
                      SELECT 1 FROM dbo.role_permissions rp
                      WHERE rp.role_id = r.id
                        AND rp.permission_key IN (N'scheduling.view', N'scheduling.edit_master', N'district.settings')
                  )
                  """
                : "";
        long matched = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.user_role_assignments ura
                JOIN dbo.roles r ON r.id = ura.role_id
                JOIN dbo.users u ON u.id = ura.user_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND u.status = N'active'
                  AND r.reach IN (N'open_enrollments', N'all_enrollments')
                """ + permClause + """
                  AND (
                      ura.school_id IS NULL
                      OR EXISTS (
                          SELECT 1 FROM dbo.enrollments e
                          WHERE e.student_id = ?
                            AND e.school_id = ura.school_id
                            AND e.is_primary = 1
                            AND (r.reach = N'all_enrollments' OR e.end_date IS NULL)
                      )
                      OR (
                          NOT EXISTS (SELECT 1 FROM dbo.enrollments ep WHERE ep.student_id = ? AND ep.is_primary = 1)
                          AND EXISTS (SELECT 1 FROM dbo.students s WHERE s.id = ? AND s.school_id = ura.school_id)
                      )
                  )
                """)
                .params(userId, studentId, studentId, studentId)
                .query(Long.class)
                .single();
        return matched > 0;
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
        List<Object> params = new java.util.ArrayList<>();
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
