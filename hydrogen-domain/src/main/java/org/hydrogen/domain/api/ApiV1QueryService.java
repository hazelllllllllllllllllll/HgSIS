package org.hydrogen.domain.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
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
 *   <li>The token owner's FERPA data reach: {@link StudentScopeService} is the single source of truth for staff
 *       student visibility (there is no separate teacher-roster path), plus {@link PortalAccessService} including
 *       the FERPA Age-18 gate for guardians and self-only reach for students.</li>
 * </ol>
 *
 * <p>Every list is bounded: {@code limit} defaults to {@value #DEFAULT_LIMIT} and is capped at
 * {@value #MAX_LIMIT}, results are ordered by id behind an {@code afterId} keyset cursor, and any {@code IN (...)}
 * list is chunked to {@value #MAX_IN_CHUNK} ids so a large district never nears SQL Server's 2,100-parameter limit.
 *
 * <p>No DTO here ever exposes sensitive identity/clinical columns, raw JSON bags, birth dates, or PII outside the
 * granted scope.
 */
public final class ApiV1QueryService {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;
    public static final int MAX_IN_CHUNK = 500;

    /** One bounded page; {@code nextAfterId} is the cursor for the next page, or null on the last page. */
    public record Page<T>(List<T> data, int limit, Long nextAfterId) {
        public Page {
            data = List.copyOf(data);
        }
    }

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

    private static final String STUDENT_COLUMNS = """
            s.id, s.sis_id, s.first_name, s.last_name, s.preferred_first_name,
            s.grade_level, s.school_id, s.status""";
    private static final String ENROLLMENT_COLUMNS = """
            e.id, e.student_id, e.school_id, e.school_year_id, e.grade_level,
            e.is_primary, e.enrollment_role, e.fte, e.start_date, e.end_date, e.status""";
    private static final String SECTION_COLUMNS = """
            sec.id, sec.school_id, sec.school_year_id, sec.term_id,
            c.course_code, c.title AS course_title, sec.section_number, sec.room, sec.active""";

    private final StudentScopeService studentScope;
    private final PortalAccessService portalAccess;

    public ApiV1QueryService(StudentScopeService studentScope, PortalAccessService portalAccess) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
    }

    /** Normalizes a requested page size: null is {@value #DEFAULT_LIMIT}, above {@value #MAX_LIMIT} is capped. */
    public static int clampLimit(Integer requested) {
        if (requested == null) {
            return DEFAULT_LIMIT;
        }
        if (requested < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        return Math.min(requested, MAX_LIMIT);
    }

    /** Normalizes the keyset cursor: null starts at the beginning, negative is rejected. */
    public static long cursor(Long afterId) {
        if (afterId == null) {
            return 0L;
        }
        if (afterId < 0) {
            throw new IllegalArgumentException("afterId must not be negative");
        }
        return afterId;
    }

    /** Lists one page of students visible to {@code userId} in the bound district. */
    public Page<StudentApiDto> listStudents(DataSource ds, long userId, Integer limit, Long afterId) {
        Objects.requireNonNull(ds, "ds");
        int lim = clampLimit(limit);
        long after = cursor(afterId);
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<Long, StudentApiDto> found = new TreeMap<>();

        ScopeFilter filter = studentScope.viewFilter(ds, userId);
        if (!filter.isNone()) {
            List<Object> params = new ArrayList<>();
            params.add(lim + 1);
            params.add(after);
            params.addAll(filter.params());
            jdbc.sql("SELECT TOP (?) " + STUDENT_COLUMNS + " FROM dbo.students s WHERE s.id > ? AND ("
                            + filter.sql() + ") ORDER BY s.id")
                    .params(params)
                    .query(ApiV1QueryService::mapStudent)
                    .list()
                    .forEach(dto -> found.put(dto.id(), dto));
        }
        for (List<Long> chunk : chunks(portalAccess.portalVisibleStudentIds(ds, userId))) {
            List<Object> params = new ArrayList<>();
            params.add(lim + 1);
            params.add(after);
            params.addAll(chunk);
            jdbc.sql("SELECT TOP (?) " + STUDENT_COLUMNS + " FROM dbo.students s WHERE s.id > ? AND s.id IN ("
                            + placeholders(chunk.size()) + ") ORDER BY s.id")
                    .params(params)
                    .query(ApiV1QueryService::mapStudent)
                    .list()
                    .forEach(dto -> found.put(dto.id(), dto));
        }
        return toPage(found, lim, StudentApiDto::id);
    }

    /** Loads one student by {@code studentId} if and only if visible to {@code userId} in the bound district. */
    public Optional<StudentApiDto> findStudent(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!canViewStudent(ds, userId, studentId)) {
            return Optional.empty();
        }
        return JdbcClient.create(ds)
                .sql("SELECT " + STUDENT_COLUMNS + " FROM dbo.students s WHERE s.id = ?")
                .param(studentId)
                .query(ApiV1QueryService::mapStudent)
                .optional();
    }

    /** Lists one page of course sections visible to {@code userId} in the bound district (zero student PII). */
    public Page<SectionApiDto> listSections(DataSource ds, long userId, Integer limit, Long afterId) {
        Objects.requireNonNull(ds, "ds");
        int lim = clampLimit(limit);
        long after = cursor(afterId);
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<Long, SectionApiDto> found = new TreeMap<>();

        if (studentScope.viewFilter(ds, userId).isUnrestricted()) {
            return toPage(fetchSections(jdbc, "1 = 1", List.of(), lim, after), lim, SectionApiDto::id);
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
            return toPage(fetchSections(jdbc, "1 = 1", List.of(), lim, after), lim, SectionApiDto::id);
        }

        for (List<Long> chunk : chunks(scopedSchools)) {
            String ph = placeholders(chunk.size());
            List<Object> params = new ArrayList<>(chunk);
            params.addAll(chunk);
            found.putAll(fetchSections(jdbc,
                    "(sec.school_id IN (" + ph + ") OR sec.host_school_id IN (" + ph + "))", params, lim, after));
        }

        // Sections the person is assigned to teach (course metadata only; this is not student visibility).
        found.putAll(fetchSections(jdbc, """
                sec.id IN (SELECT st.section_id
                           FROM dbo.section_teachers st
                           JOIN dbo.users u ON u.id = st.user_id AND u.status = N'active'
                           WHERE st.user_id = ? AND st.active = 1)""", List.of(userId), lim, after));

        // Active scheduled sections for portal-visible students (guardian/student tokens)
        for (List<Long> chunk : chunks(portalAccess.portalVisibleStudentIds(ds, userId))) {
            found.putAll(fetchSections(jdbc,
                    "sec.id IN (SELECT ss.section_id FROM dbo.student_schedules ss WHERE ss.status = N'active'"
                            + " AND ss.student_id IN (" + placeholders(chunk.size()) + "))",
                    new ArrayList<>(chunk), lim, after));
        }
        return toPage(found, lim, SectionApiDto::id);
    }

    /** Lists one page of enrollments for students visible to {@code userId} in the bound district. */
    public Page<EnrollmentApiDto> listEnrollments(DataSource ds, long userId, Integer limit, Long afterId) {
        Objects.requireNonNull(ds, "ds");
        int lim = clampLimit(limit);
        long after = cursor(afterId);
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<Long, EnrollmentApiDto> found = new TreeMap<>();

        ScopeFilter filter = studentScope.viewFilter(ds, userId);
        if (!filter.isNone()) {
            List<Object> params = new ArrayList<>();
            params.add(lim + 1);
            params.add(after);
            params.addAll(filter.params());
            jdbc.sql("SELECT TOP (?) " + ENROLLMENT_COLUMNS + " FROM dbo.enrollments e"
                            + " JOIN dbo.students s ON s.id = e.student_id WHERE e.id > ? AND ("
                            + filter.sql() + ") ORDER BY e.id")
                    .params(params)
                    .query(ApiV1QueryService::mapEnrollment)
                    .list()
                    .forEach(dto -> found.put(dto.id(), dto));
        }
        for (List<Long> chunk : chunks(portalAccess.portalVisibleStudentIds(ds, userId))) {
            List<Object> params = new ArrayList<>();
            params.add(lim + 1);
            params.add(after);
            params.addAll(chunk);
            jdbc.sql("SELECT TOP (?) " + ENROLLMENT_COLUMNS + " FROM dbo.enrollments e WHERE e.id > ?"
                            + " AND e.student_id IN (" + placeholders(chunk.size()) + ") ORDER BY e.id")
                    .params(params)
                    .query(ApiV1QueryService::mapEnrollment)
                    .list()
                    .forEach(dto -> found.put(dto.id(), dto));
        }
        return toPage(found, lim, EnrollmentApiDto::id);
    }

    private Map<Long, SectionApiDto> fetchSections(
            JdbcClient jdbc, String predicate, List<Object> predicateParams, int limit, long after) {
        List<Object> params = new ArrayList<>();
        params.add(limit + 1);
        params.add(after);
        params.addAll(predicateParams);
        Map<Long, SectionApiDto> out = new TreeMap<>();
        jdbc.sql("SELECT TOP (?) " + SECTION_COLUMNS + " FROM dbo.sections sec"
                        + " JOIN dbo.courses c ON c.id = sec.course_id WHERE sec.id > ? AND (" + predicate
                        + ") ORDER BY sec.id")
                .params(params)
                .query(ApiV1QueryService::mapSection)
                .list()
                .forEach(dto -> out.put(dto.id(), dto));
        return out;
    }

    /** Staff reach comes only from {@link StudentScopeService}; guardians and students come from portal links. */
    private boolean canViewStudent(DataSource ds, long userId, long studentId) {
        return studentScope.canView(ds, userId, studentId)
                || portalAccess.authorizeStudentAccess(ds, userId, studentId).allowed();
    }

    private static <T> Page<T> toPage(Map<Long, T> sortedById, int limit, java.util.function.ToLongFunction<T> idOf) {
        List<T> data = new ArrayList<>(Math.min(sortedById.size(), limit));
        boolean more = false;
        for (T item : sortedById.values()) {
            if (data.size() == limit) {
                more = true;
                break;
            }
            data.add(item);
        }
        Long next = more ? idOf.applyAsLong(data.get(data.size() - 1)) : null;
        return new Page<>(data, limit, next);
    }

    private static List<List<Long>> chunks(List<Long> ids) {
        List<Long> distinct = ids.stream().distinct().collect(Collectors.toList());
        List<List<Long>> out = new ArrayList<>();
        for (int i = 0; i < distinct.size(); i += MAX_IN_CHUNK) {
            out.add(distinct.subList(i, Math.min(distinct.size(), i + MAX_IN_CHUNK)));
        }
        return out;
    }

    private static String placeholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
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
