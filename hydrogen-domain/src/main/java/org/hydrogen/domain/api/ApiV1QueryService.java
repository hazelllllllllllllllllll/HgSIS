package org.hydrogen.domain.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Scope- and reach-gated read-only queries for {@code /api/v1/**}.
 *
 * <p>Every query enforces:
 * <ol>
 *   <li>District database isolation (the caller passes the bound tenant's {@link DataSource});</li>
 *   <li>OAuth2 granted scope ({@code students:read}, {@code sections:read}, {@code enrollments:read});</li>
 *   <li>The token owner's FERPA data reach ({@link StudentScopeService} for office roles, taught-section roster
 *       reach for teachers, and {@link PortalAccessService} including the FERPA Age-18 gate for guardians and
 *       self-only reach for students).</li>
 * </ol>
 *
 * <p>No DTO here ever exposes sensitive identity/clinical columns, raw JSON bags, birth dates, or PII outside the
 * granted scope.
 */
public final class ApiV1QueryService {

    /** Scoped student representation for {@code students:read}. */
    public record StudentApiDto(
            long id,
            String sisId,
            String firstName,
            String lastName,
            String preferredFirstName,
            String gradeLevel,
            long schoolId,
            String status) {}

    /** Course section metadata representation for {@code sections:read} (contains zero student PII). */
    public record SectionApiDto(
            long id,
            long schoolId,
            long schoolYearId,
            Long termId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String room,
            boolean active) {}

    /** Enrollment representation for {@code enrollments:read} (contains zero student name/birthdate PII). */
    public record EnrollmentApiDto(
            long id,
            long studentId,
            long schoolId,
            Long schoolYearId,
            String gradeLevel,
            boolean primary,
            String enrollmentRole,
            BigDecimal fte,
            LocalDate startDate,
            LocalDate endDate,
            String status) {}

    private final StudentScopeService studentScope;
    private final PortalAccessService portalAccess;

    public ApiV1QueryService(StudentScopeService studentScope, PortalAccessService portalAccess) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
    }

    /** Lists all students visible to {@code userId} in the bound district. */
    public List<StudentApiDto> listStudents(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        Set<Long> visibleIds = resolveVisibleStudentIds(ds, userId);
        if (visibleIds.isEmpty()) {
            return List.of();
        }
        String placeholders = visibleIds.stream().map(id -> "?").collect(Collectors.joining(", "));
        return JdbcClient.create(ds).sql("""
                SELECT s.id, s.sis_id, s.first_name, s.last_name, s.preferred_first_name,
                       s.grade_level, s.school_id, s.status
                FROM dbo.students s
                WHERE s.id IN (""" + placeholders + ") ORDER BY s.id")
                .params(new ArrayList<>(visibleIds))
                .query(ApiV1QueryService::mapStudent)
                .list();
    }

    /** Loads one student by {@code studentId} if and only if visible to {@code userId} in the bound district. */
    public Optional<StudentApiDto> findStudent(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!canViewStudent(ds, userId, studentId)) {
            return Optional.empty();
        }
        return JdbcClient.create(ds).sql("""
                SELECT s.id, s.sis_id, s.first_name, s.last_name, s.preferred_first_name,
                       s.grade_level, s.school_id, s.status
                FROM dbo.students s
                WHERE s.id = ?
                """)
                .param(studentId)
                .query(ApiV1QueryService::mapStudent)
                .optional();
    }

    /** Lists course sections visible to {@code userId} in the bound district (zero student PII). */
    public List<SectionApiDto> listSections(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);

        ScopeFilter officeFilter = studentScope.viewFilter(ds, userId);
        if (officeFilter.isUnrestricted()) {
            return jdbc.sql("""
                    SELECT sec.id, sec.school_id, sec.school_year_id, sec.term_id,
                           c.course_code, c.title AS course_title, sec.section_number, sec.room, sec.active
                    FROM dbo.sections sec
                    JOIN dbo.courses c ON c.id = sec.course_id
                    ORDER BY sec.id
                    """)
                    .query(ApiV1QueryService::mapSection)
                    .list();
        }

        // School-wide staff roles with sections.view_any or open/all_enrollments at specific schools
        List<Long> scopedSchools = jdbc.sql("""
                SELECT DISTINCT ura.school_id
                FROM dbo.user_role_assignments ura
                JOIN dbo.roles r ON r.id = ura.role_id
                JOIN dbo.users u ON u.id = ura.user_id AND u.status = N'active'
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND (r.reach IN (N'open_enrollments', N'all_enrollments')
                       OR EXISTS (SELECT 1 FROM dbo.role_permissions rp
                                  WHERE rp.role_id = r.id AND rp.permission_key = N'sections.view_any'))
                """)
                .param(userId)
                .query((rs, n) -> {
                    long s = rs.getLong(1);
                    return rs.wasNull() ? -1L : s;
                })
                .list();

        if (scopedSchools.contains(-1L)) {
            return jdbc.sql("""
                    SELECT sec.id, sec.school_id, sec.school_year_id, sec.term_id,
                           c.course_code, c.title AS course_title, sec.section_number, sec.room, sec.active
                    FROM dbo.sections sec
                    JOIN dbo.courses c ON c.id = sec.course_id
                    ORDER BY sec.id
                    """)
                    .query(ApiV1QueryService::mapSection)
                    .list();
        }

        Set<Long> sectionIds = new LinkedHashSet<>();
        if (!scopedSchools.isEmpty()) {
            String ph = scopedSchools.stream().map(id -> "?").collect(Collectors.joining(", "));
            List<Object> schoolParams = new ArrayList<>(scopedSchools);
            schoolParams.addAll(scopedSchools);
            sectionIds.addAll(jdbc.sql("SELECT id FROM dbo.sections WHERE school_id IN (" + ph
                    + ") OR host_school_id IN (" + ph + ")")
                    .params(schoolParams)
                    .query(Long.class)
                    .list());
        }

        // Taught sections for teachers
        sectionIds.addAll(jdbc.sql("""
                SELECT st.section_id
                FROM dbo.section_teachers st
                JOIN dbo.users u ON u.id = st.user_id AND u.status = N'active'
                WHERE st.user_id = ? AND st.active = 1
                """)
                .param(userId)
                .query(Long.class)
                .list());

        // Active scheduled sections for portal-visible students (guardian/student tokens)
        List<Long> portalStudents = portalAccess.portalVisibleStudentIds(ds, userId);
        if (!portalStudents.isEmpty()) {
            String ph = portalStudents.stream().map(id -> "?").collect(Collectors.joining(", "));
            sectionIds.addAll(jdbc.sql("""
                    SELECT DISTINCT ss.section_id
                    FROM dbo.student_schedules ss
                    WHERE ss.status = N'active' AND ss.student_id IN (""" + ph + ")")
                    .params(new ArrayList<>(portalStudents))
                    .query(Long.class)
                    .list());
        }

        if (sectionIds.isEmpty()) {
            return List.of();
        }
        String ph = sectionIds.stream().map(id -> "?").collect(Collectors.joining(", "));
        return jdbc.sql("""
                SELECT sec.id, sec.school_id, sec.school_year_id, sec.term_id,
                       c.course_code, c.title AS course_title, sec.section_number, sec.room, sec.active
                FROM dbo.sections sec
                JOIN dbo.courses c ON c.id = sec.course_id
                WHERE sec.id IN (""" + ph + ") ORDER BY sec.id")
                .params(new ArrayList<>(sectionIds))
                .query(ApiV1QueryService::mapSection)
                .list();
    }

    /** Lists enrollments for students visible to {@code userId} in the bound district. */
    public List<EnrollmentApiDto> listEnrollments(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        Set<Long> visibleStudentIds = resolveVisibleStudentIds(ds, userId);
        if (visibleStudentIds.isEmpty()) {
            return List.of();
        }
        String ph = visibleStudentIds.stream().map(id -> "?").collect(Collectors.joining(", "));
        return JdbcClient.create(ds).sql("""
                SELECT e.id, e.student_id, e.school_id, e.school_year_id, e.grade_level,
                       e.is_primary, e.enrollment_role, e.fte, e.start_date, e.end_date, e.status
                FROM dbo.enrollments e
                WHERE e.student_id IN (""" + ph + ") ORDER BY e.id")
                .params(new ArrayList<>(visibleStudentIds))
                .query(ApiV1QueryService::mapEnrollment)
                .list();
    }

    private boolean canViewStudent(DataSource ds, long userId, long studentId) {
        if (studentScope.canView(ds, userId, studentId)) {
            return true;
        }
        if (portalAccess.authorizeStudentAccess(ds, userId, studentId).allowed()) {
            return true;
        }
        Integer teacherRoster = JdbcClient.create(ds).sql("""
                SELECT COUNT(*)
                FROM dbo.student_schedules ss
                JOIN dbo.section_teachers st ON st.section_id = ss.section_id AND st.active = 1
                JOIN dbo.user_role_assignments ura ON ura.user_id = st.user_id AND ura.active = 1
                     AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                JOIN dbo.users u ON u.id = st.user_id AND u.status = N'active'
                WHERE ss.student_id = ?
                  AND ss.status = N'active'
                  AND st.user_id = ?
                """)
                .params(studentId, userId)
                .query(Integer.class)
                .single();
        return teacherRoster != null && teacherRoster > 0;
    }

    private Set<Long> resolveVisibleStudentIds(DataSource ds, long userId) {
        Set<Long> visible = new LinkedHashSet<>(studentScope.visibleStudentIds(ds, userId));
        visible.addAll(portalAccess.portalVisibleStudentIds(ds, userId));
        visible.addAll(JdbcClient.create(ds).sql("""
                SELECT DISTINCT ss.student_id
                FROM dbo.student_schedules ss
                JOIN dbo.section_teachers st ON st.section_id = ss.section_id AND st.active = 1
                JOIN dbo.user_role_assignments ura ON ura.user_id = st.user_id AND ura.active = 1
                     AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                JOIN dbo.users u ON u.id = st.user_id AND u.status = N'active'
                WHERE ss.status = N'active'
                  AND st.user_id = ?
                """)
                .param(userId)
                .query(Long.class)
                .list());
        return visible;
    }

    private static StudentApiDto mapStudent(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new StudentApiDto(
                rs.getLong("id"),
                rs.getString("sis_id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getString("preferred_first_name"),
                rs.getString("grade_level"),
                rs.getLong("school_id"),
                rs.getString("status"));
    }

    private static SectionApiDto mapSection(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        long term = rs.getLong("term_id");
        Long termId = rs.wasNull() ? null : term;
        return new SectionApiDto(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getLong("school_year_id"),
                termId,
                rs.getString("course_code"),
                rs.getString("course_title"),
                rs.getString("section_number"),
                rs.getString("room"),
                rs.getBoolean("active"));
    }

    private static EnrollmentApiDto mapEnrollment(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        long year = rs.getLong("school_year_id");
        Long yearId = rs.wasNull() ? null : year;
        java.sql.Date end = rs.getDate("end_date");
        return new EnrollmentApiDto(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getLong("school_id"),
                yearId,
                rs.getString("grade_level"),
                rs.getBoolean("is_primary"),
                rs.getString("enrollment_role"),
                rs.getBigDecimal("fte"),
                rs.getDate("start_date").toLocalDate(),
                end == null ? null : end.toLocalDate(),
                rs.getString("status"));
    }
}
