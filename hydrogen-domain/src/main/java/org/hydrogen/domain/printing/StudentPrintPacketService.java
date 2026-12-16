package org.hydrogen.domain.printing;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.domain.printing.StudentPrintPacketModels.OptionItem;
import org.hydrogen.domain.printing.StudentPrintPacketModels.PrintCenterSnapshot;
import org.hydrogen.domain.printing.StudentPrintPacketModels.PrintFilter;
import org.hydrogen.domain.printing.StudentPrintPacketModels.PrintableStudentPacket;
import org.hydrogen.domain.printing.StudentPrintPacketModels.ScheduleEntry;
import org.hydrogen.domain.printing.StudentPrintPacketModels.SortOrder;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Batched domain packet assembler for Print Center Student Schedules and First Day Sheets.
 *
 * <p><b>FERPA &amp; Privacy Guardrails:</b>
 * <ul>
 *   <li>Every query strictly enforces {@link StudentScopeService#viewFilter(DataSource, long)} so staff can
 *       only inspect and print students within their authorized school or caseload reach.</li>
 *   <li>Reads ONLY standard operational tables ({@code dbo.students}, {@code dbo.enrollments},
 *       {@code dbo.schools}, {@code dbo.school_years}, {@code dbo.terms}, {@code dbo.student_schedules},
 *       {@code dbo.sections}, {@code dbo.courses}, {@code dbo.bell_periods}, {@code dbo.section_teachers},
 *       {@code dbo.users}, {@code dbo.student_transport_assignments}, {@code dbo.transport_routes},
 *       {@code dbo.transport_stops}, {@code dbo.student_transport_profiles}, {@code dbo.student_portal_accounts},
 *       {@code dbo.student_counselor_assignments}, and {@code dbo.counselor_caseload_rules}).</li>
 *   <li>NEVER reads confidential transportation arrangements, stability cases, health/allergy/clinical records,
 *       SpEd/IEP status, or meal eligibility.</li>
 *   <li>Zero N+1 queries: all student enrichments execute in batched {@code IN (...)} chunks of 200.</li>
 * </ul>
 */
@Service
public class StudentPrintPacketService {

    public static final int MAX_BULK_STUDENTS = 1_000;
    private static final int BATCH_CHUNK_SIZE = 200;
    private static final int SQL_INVALID_OBJECT_NAME = 208;
    private static final String UNASSIGNED = "Unassigned";
    private static final DateTimeFormatter TIME_12H = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{InCombiningDiacriticalMarks}+");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Logger log = LoggerFactory.getLogger(StudentPrintPacketService.class);

    private final StudentScopeService studentScope;

    public StudentPrintPacketService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    // ---- Public API -------------------------------------------------------------------------------------

    /**
     * Loads the Print Center filter dropdown options alongside matched student print packets for the actor.
     */
    public PrintCenterSnapshot loadCenter(DataSource ds, long actorUserId, PrintFilter rawFilter) {
        Objects.requireNonNull(ds, "ds");
        PrintFilter filter = normalizeFilter(rawFilter);
        JdbcClient jdbc = JdbcClient.create(ds);

        List<SchoolYearRow> schoolYears = loadSchoolYears(jdbc);
        SchoolYearRow selectedYear = resolveSchoolYear(schoolYears, filter.schoolYearId());
        Long selectedYearId = selectedYear != null ? selectedYear.id() : null;
        String schoolYearName = selectedYear != null ? selectedYear.name() : "";

        ScopeFilter scope = studentScope.viewFilter(ds, actorUserId);
        List<OptionItem> yearOptions = schoolYears.stream()
                .map(y -> new OptionItem(Long.toString(y.id()), y.name()))
                .toList();

        if (scope.isNone()) {
            List<TermRow> terms = selectedYearId == null
                    ? List.of()
                    : loadTerms(jdbc, selectedYearId, null, List.of(), true);
            TermSelection termSelection = resolveTerm(terms, filter.termId());
            return new PrintCenterSnapshot(
                    schoolYearName,
                    selectedYearId,
                    termSelection.label(),
                    termSelection.selectedTermId(),
                    List.of(),
                    yearOptions,
                    toTermOptions(terms),
                    List.of(),
                    List.of(),
                    0,
                    List.of());
        }

        List<OptionItem> schools = loadScopedSchools(jdbc, scope);
        List<Long> visibleSchoolIds = schools.stream()
                .map(item -> Long.parseLong(item.value()))
                .toList();

        Long effectiveSchoolFilter = filter.schoolId();
        List<TermRow> terms = selectedYearId == null
                ? List.of()
                : loadTerms(jdbc, selectedYearId, effectiveSchoolFilter, visibleSchoolIds, scope.isUnrestricted());
        TermSelection termSelection = resolveTerm(terms, filter.termId());

        List<String> grades = loadScopedGrades(jdbc, scope, selectedYearId, effectiveSchoolFilter);
        List<OptionItem> homerooms = selectedYearId == null
                ? List.of()
                : loadScopedHomerooms(jdbc, scope, selectedYearId, termSelection.selectedTermId(), effectiveSchoolFilter);

        StudentBatch batch = loadBaseStudents(jdbc, scope, selectedYearId, filter, true);
        List<PrintableStudentPacket> packets = assemblePackets(
                jdbc, batch.students(), selectedYearId, termSelection.selectedTermId(), filter.sortBy());

        return new PrintCenterSnapshot(
                schoolYearName,
                selectedYearId,
                termSelection.label(),
                termSelection.selectedTermId(),
                schools,
                yearOptions,
                toTermOptions(terms),
                grades,
                homerooms,
                batch.totalMatched(),
                packets);
    }

    /**
     * Assembles up to {@value #MAX_BULK_STUDENTS} student print packets matching {@code filter} within the
     * actor's authorized {@link StudentScopeService} reach, using batched {@code IN (...)} queries in chunks of 200.
     */
    public List<PrintableStudentPacket> assembleBulk(DataSource ds, long actorUserId, PrintFilter rawFilter) {
        Objects.requireNonNull(ds, "ds");
        PrintFilter filter = normalizeFilter(rawFilter);
        ScopeFilter scope = studentScope.viewFilter(ds, actorUserId);
        if (scope.isNone()) {
            return List.of();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Long selectedYearId = resolveSchoolYearId(jdbc, filter.schoolYearId());
        StudentBatch batch = loadBaseStudents(jdbc, scope, selectedYearId, filter, false);
        if (batch.students().isEmpty()) {
            return List.of();
        }
        return assemblePackets(jdbc, batch.students(), selectedYearId, filter.termId(), filter.sortBy());
    }

    /**
     * Assembles a single student's print packet if the student exists and is within the actor's
     * {@link StudentScopeService} reach; returns {@link Optional#empty()} otherwise.
     */
    public Optional<PrintableStudentPacket> assembleSingle(
            DataSource ds, long actorUserId, long studentId, Long schoolYearId, Long termId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            return Optional.empty();
        }
        ScopeFilter scope = studentScope.viewFilter(ds, actorUserId);
        if (scope.isNone()) {
            return Optional.empty();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Long selectedYearId = resolveSchoolYearId(jdbc, schoolYearId);
        PrintFilter singleFilter = new PrintFilter(
                null,
                selectedYearId,
                termId,
                null,
                null,
                List.of(studentId),
                SortOrder.LAST_NAME,
                null);
        StudentBatch batch = loadBaseStudents(jdbc, scope, selectedYearId, singleFilter, false);
        if (batch.students().isEmpty()) {
            return Optional.empty();
        }
        List<PrintableStudentPacket> packets = assemblePackets(
                jdbc, batch.students(), selectedYearId, termId, SortOrder.LAST_NAME);
        return packets.isEmpty() ? Optional.empty() : Optional.of(packets.get(0));
    }

    // ---- Internal Records -------------------------------------------------------------------------------

    private record SchoolYearRow(long id, String name, boolean current) {}

    private record TermRow(long id, String name, boolean current) {}

    private record TermSelection(Long selectedTermId, String label) {}

    private record BaseStudent(
            long studentId,
            String firstName,
            String lastName,
            String preferredFirstName,
            String localId,
            String gradeLevel,
            long schoolId,
            String schoolName,
            Integer graduationCohortYear,
            String customFieldsJson) {}

    private record StudentBatch(int totalMatched, List<BaseStudent> students) {}

    private record RawScheduleRow(
            long studentId,
            long sectionId,
            String sectionNumber,
            String room,
            String rotationDayCode,
            boolean sectionIsHomeroom,
            String courseCode,
            String courseTitle,
            Integer periodNumber,
            String periodCode,
            String periodName,
            LocalTime startsAt,
            LocalTime endsAt,
            boolean periodIsHomeroom,
            Integer periodSortOrder,
            String teacherName) {}

    private record TransportAssignmentRow(
            long studentId,
            String legType,
            String routeCode,
            String routeName,
            String busNumber,
            String stopDescription,
            LocalTime stopTime) {}

    private record TransportProfileRow(
            long studentId,
            String defaultAmMode,
            String defaultPmMode) {}

    private record PortalAccountRow(
            long studentId,
            String email,
            boolean provisioned) {}

    private record CounselorOverrideRow(
            long studentId,
            boolean primary,
            String counselorName) {}

    private record CounselorRuleRow(
            long schoolId,
            int priority,
            long id,
            String gradeLevelsCsv,
            String lastNameStart,
            String lastNameEnd,
            Integer graduationCohortYear,
            String customFieldKey,
            String customFieldValue,
            String counselorName) {}

    // ---- School Year, Term, and Filter Option Loaders ---------------------------------------------------

    private List<SchoolYearRow> loadSchoolYears(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT id, name, is_current
                        FROM dbo.school_years
                        ORDER BY is_current DESC, starts_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearRow(
                        rs.getLong("id"),
                        nz(rs.getString("name")),
                        rs.getBoolean("is_current")))
                .list();
    }

    private Long resolveSchoolYearId(JdbcClient jdbc, Long requestedSchoolYearId) {
        if (requestedSchoolYearId != null) {
            return requestedSchoolYearId;
        }
        return jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.school_years
                        ORDER BY is_current DESC, starts_on DESC, id DESC
                        """)
                .query(Long.class)
                .optional()
                .orElse(null);
    }

    private static SchoolYearRow resolveSchoolYear(List<SchoolYearRow> years, Long requestedId) {
        if (years.isEmpty()) {
            return null;
        }
        if (requestedId != null) {
            for (SchoolYearRow y : years) {
                if (y.id() == requestedId) {
                    return y;
                }
            }
        }
        for (SchoolYearRow y : years) {
            if (y.current()) {
                return y;
            }
        }
        return years.get(0);
    }

    private List<TermRow> loadTerms(
            JdbcClient jdbc,
            long schoolYearId,
            Long schoolFilterId,
            List<Long> visibleSchoolIds,
            boolean unrestricted) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, name, is_current
                FROM dbo.terms
                WHERE school_year_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(schoolYearId);
        if (schoolFilterId != null) {
            sql.append(" AND (school_id IS NULL OR school_id = ?)");
            params.add(schoolFilterId);
        } else if (!unrestricted) {
            if (visibleSchoolIds.isEmpty()) {
                sql.append(" AND school_id IS NULL");
            } else {
                sql.append(" AND (school_id IS NULL OR school_id IN (")
                        .append(placeholders(visibleSchoolIds.size()))
                        .append("))");
                params.addAll(visibleSchoolIds);
            }
        }
        sql.append(" ORDER BY starts_on ASC, id ASC");
        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new TermRow(
                        rs.getLong("id"),
                        nz(rs.getString("name")),
                        rs.getBoolean("is_current")))
                .list();
    }

    private static TermSelection resolveTerm(List<TermRow> terms, Long requestedTermId) {
        if (requestedTermId == null) {
            return new TermSelection(null, "All Terms");
        }
        for (TermRow t : terms) {
            if (t.id() == requestedTermId) {
                return new TermSelection(t.id(), t.name());
            }
        }
        return new TermSelection(requestedTermId, "");
    }

    private static List<OptionItem> toTermOptions(List<TermRow> terms) {
        return terms.stream()
                .map(t -> new OptionItem(Long.toString(t.id()), t.name()))
                .toList();
    }

    private List<OptionItem> loadScopedSchools(JdbcClient jdbc, ScopeFilter scope) {
        if (scope.isUnrestricted()) {
            return jdbc.sql("""
                            SELECT id, name
                            FROM dbo.schools
                            WHERE active = 1
                            ORDER BY name ASC, id ASC
                            """)
                    .query((rs, n) -> new OptionItem(Long.toString(rs.getLong("id")), nz(rs.getString("name"))))
                    .list();
        }
        return jdbc.sql("""
                        SELECT DISTINCT sc.id, sc.name
                        FROM dbo.schools AS sc
                        WHERE sc.active = 1
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.students AS s
                              OUTER APPLY (
                                  SELECT TOP (1) enr_i.school_id
                                  FROM dbo.enrollments AS enr_i
                                  WHERE enr_i.student_id = s.id
                                    AND enr_i.end_date IS NULL
                                    AND (enr_i.is_primary = 1 OR enr_i.enrollment_role <> N'center_program')
                                  ORDER BY CASE WHEN enr_i.is_primary = 1 THEN 0 ELSE 1 END,
                                           enr_i.start_date DESC, enr_i.id DESC
                              ) AS enr
                              WHERE COALESCE(enr.school_id, s.school_id) = sc.id
                                AND (""" + scope.sql() + """
                        )
                          )
                        ORDER BY sc.name ASC, sc.id ASC
                        """)
                .params(scope.params())
                .query((rs, n) -> new OptionItem(Long.toString(rs.getLong("id")), nz(rs.getString("name"))))
                .list();
    }

    private List<String> loadScopedGrades(
            JdbcClient jdbc, ScopeFilter scope, Long schoolYearId, Long schoolId) {
        StringBuilder sql = new StringBuilder();
        List<Object> params = new ArrayList<>();
        sql.append("SELECT DISTINCT COALESCE(NULLIF(LTRIM(RTRIM(enr.grade_level)), N''), NULLIF(LTRIM(RTRIM(s.grade_level)), N'')) AS grade_level ");
        sql.append("FROM dbo.students AS s ");
        appendEnrollmentOuterApply(sql, params, schoolYearId);
        sql.append("WHERE s.status = N'active' AND (").append(scope.sql()).append(") ");
        params.addAll(scope.params());
        if (schoolId != null) {
            sql.append("AND COALESCE(enr.school_id, s.school_id) = ? ");
            params.add(schoolId);
        }

        List<String> raw = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> rs.getString("grade_level"))
                .list();

        Set<String> deduped = new LinkedHashSet<>();
        for (String g : raw) {
            if (g != null && !g.isBlank()) {
                deduped.add(g.trim());
            }
        }
        List<String> sorted = new ArrayList<>(deduped);
        sorted.sort(Comparator.comparingInt(StudentPrintPacketService::gradeSortRank)
                .thenComparing(String.CASE_INSENSITIVE_ORDER));
        return sorted;
    }

    private List<OptionItem> loadScopedHomerooms(
            JdbcClient jdbc,
            ScopeFilter scope,
            long schoolYearId,
            Long termId,
            Long schoolId) {
        StringBuilder sql = new StringBuilder("""
                SELECT sec.id,
                       sec.room,
                       sec.section_number,
                       c.title AS course_title,
                       pt.teacher_name
                FROM dbo.sections AS sec
                JOIN dbo.courses AS c ON c.id = sec.course_id
                LEFT JOIN dbo.bell_periods AS bp ON bp.id = sec.bell_period_id
                OUTER APPLY (
                    SELECT TOP (1) u.display_name AS teacher_name
                    FROM dbo.section_teachers AS st
                    JOIN dbo.users AS u ON u.id = st.user_id
                    WHERE st.section_id = sec.id
                      AND st.active = 1
                    ORDER BY CASE st.teacher_role
                                 WHEN N'primary' THEN 0
                                 WHEN N'co_teacher' THEN 1
                                 WHEN N'substitute' THEN 2
                                 ELSE 3
                             END,
                             st.id ASC
                ) AS pt
                WHERE sec.active = 1
                  AND sec.school_year_id = ?
                  AND (sec.is_homeroom = 1 OR COALESCE(bp.is_homeroom, 0) = 1)
                """);
        List<Object> params = new ArrayList<>();
        params.add(schoolYearId);
        if (termId != null) {
            sql.append(" AND (sec.term_id IS NULL OR sec.term_id = ?)");
            params.add(termId);
        }
        if (schoolId != null) {
            sql.append(" AND sec.school_id = ?");
            params.add(schoolId);
        }
        if (!scope.isUnrestricted()) {
            sql.append("""
                     AND EXISTS (
                         SELECT 1
                         FROM dbo.student_schedules AS ss
                         JOIN dbo.students AS s ON s.id = ss.student_id
                         WHERE ss.section_id = sec.id
                           AND ss.status = N'active'
                           AND (""").append(scope.sql()).append("))");
            params.addAll(scope.params());
        }

        List<OptionItem> items = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long secId = rs.getLong("id");
                    String label = formatHomeroomOptionLabel(
                            rs.getString("room"),
                            rs.getString("teacher_name"),
                            rs.getString("course_title"),
                            rs.getString("section_number"));
                    return new OptionItem(Long.toString(secId), label);
                })
                .list();

        List<OptionItem> sorted = new ArrayList<>(items);
        sorted.sort(Comparator.comparing(OptionItem::label, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(OptionItem::value));
        return sorted;
    }

    // ---- Base Student Loading (Scoped & Capped at 1,000) ------------------------------------------------

    private StudentBatch loadBaseStudents(
            JdbcClient jdbc,
            ScopeFilter scope,
            Long schoolYearId,
            PrintFilter filter,
            boolean needExactCount) {
        List<Long> requestedIds = sanitizeStudentIds(filter.studentIds());
        if (!requestedIds.isEmpty()) {
            List<BaseStudent> matched = new ArrayList<>();
            for (List<Long> chunk : partition(requestedIds, BATCH_CHUNK_SIZE)) {
                matched.addAll(queryBaseStudentChunk(jdbc, scope, schoolYearId, filter, chunk));
            }
            return new StudentBatch(matched.size(), matched);
        }

        int totalMatched = 0;
        if (needExactCount) {
            StringBuilder countSql = new StringBuilder("SELECT COUNT(*) FROM dbo.students AS s ");
            List<Object> countParams = new ArrayList<>();
            appendEnrollmentOuterApply(countSql, countParams, schoolYearId);
            countSql.append("JOIN dbo.schools AS sc ON sc.id = COALESCE(enr.school_id, s.school_id) ");
            countSql.append("WHERE s.status = N'active' AND (").append(scope.sql()).append(") ");
            countParams.addAll(scope.params());
            appendFilterPredicates(countSql, countParams, filter);
            totalMatched = jdbc.sql(countSql.toString())
                    .params(countParams)
                    .query(Integer.class)
                    .single();
            if (totalMatched == 0) {
                return new StudentBatch(0, List.of());
            }
        }

        StringBuilder selectSql = new StringBuilder("SELECT TOP (" + MAX_BULK_STUDENTS + ") ");
        selectSql.append(BASE_STUDENT_COLUMNS);
        selectSql.append(" FROM dbo.students AS s ");
        List<Object> params = new ArrayList<>();
        appendEnrollmentOuterApply(selectSql, params, schoolYearId);
        selectSql.append("JOIN dbo.schools AS sc ON sc.id = COALESCE(enr.school_id, s.school_id) ");
        selectSql.append("WHERE s.status = N'active' AND (").append(scope.sql()).append(") ");
        params.addAll(scope.params());
        appendFilterPredicates(selectSql, params, filter);
        selectSql.append("ORDER BY s.last_name ASC, s.first_name ASC, s.sis_id ASC, s.id ASC");

        List<BaseStudent> students = jdbc.sql(selectSql.toString())
                .params(params)
                .query(StudentPrintPacketService::mapBaseStudent)
                .list();

        return new StudentBatch(needExactCount ? totalMatched : students.size(), students);
    }

    private List<BaseStudent> queryBaseStudentChunk(
            JdbcClient jdbc,
            ScopeFilter scope,
            Long schoolYearId,
            PrintFilter filter,
            List<Long> idChunk) {
        StringBuilder sql = new StringBuilder("SELECT ");
        sql.append(BASE_STUDENT_COLUMNS);
        sql.append(" FROM dbo.students AS s ");
        List<Object> params = new ArrayList<>();
        appendEnrollmentOuterApply(sql, params, schoolYearId);
        sql.append("JOIN dbo.schools AS sc ON sc.id = COALESCE(enr.school_id, s.school_id) ");
        sql.append("WHERE s.id IN (").append(placeholders(idChunk.size())).append(") ");
        params.addAll(idChunk);
        sql.append("AND (").append(scope.sql()).append(") ");
        params.addAll(scope.params());
        appendFilterPredicates(sql, params, filter);
        sql.append("ORDER BY s.last_name ASC, s.first_name ASC, s.sis_id ASC, s.id ASC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query(StudentPrintPacketService::mapBaseStudent)
                .list();
    }

    private static final String BASE_STUDENT_COLUMNS = """
            s.id AS student_id,
            s.first_name,
            s.last_name,
            s.preferred_first_name,
            s.sis_id,
            COALESCE(NULLIF(LTRIM(RTRIM(enr.grade_level)), N''), NULLIF(LTRIM(RTRIM(s.grade_level)), N''), N'') AS grade_level,
            COALESCE(enr.school_id, s.school_id) AS school_id,
            sc.name AS school_name,
            s.graduation_cohort_year,
            s.custom_fields_json
            """;

    private static void appendEnrollmentOuterApply(StringBuilder sql, List<Object> params, Long schoolYearId) {
        sql.append("OUTER APPLY ( ");
        sql.append("SELECT TOP (1) e.school_id, e.grade_level ");
        sql.append("FROM dbo.enrollments AS e ");
        sql.append("WHERE e.student_id = s.id ");
        sql.append("AND (e.is_primary = 1 OR e.enrollment_role <> N'center_program') ");
        if (schoolYearId != null) {
            sql.append("AND (e.school_year_id = ? OR e.end_date IS NULL) ");
            params.add(schoolYearId);
            sql.append("ORDER BY CASE WHEN e.school_year_id = ? THEN 0 WHEN e.school_year_id IS NULL THEN 1 ELSE 2 END, ");
            params.add(schoolYearId);
        } else {
            sql.append("ORDER BY ");
        }
        sql.append("CASE WHEN e.end_date IS NULL THEN 0 ELSE 1 END, ");
        sql.append("CASE WHEN e.is_primary = 1 THEN 0 ELSE 1 END, ");
        sql.append("e.start_date DESC, e.id DESC ");
        sql.append(") AS enr ");
    }

    private static void appendFilterPredicates(StringBuilder sql, List<Object> params, PrintFilter filter) {
        if (filter.schoolId() != null) {
            sql.append("AND COALESCE(enr.school_id, s.school_id) = ? ");
            params.add(filter.schoolId());
        }
        if (filter.gradeLevel() != null && !filter.gradeLevel().isBlank()) {
            List<String> candidates = gradeFilterCandidates(filter.gradeLevel());
            sql.append("AND UPPER(LTRIM(RTRIM(COALESCE(NULLIF(LTRIM(RTRIM(enr.grade_level)), N''), s.grade_level, N'')))) IN (")
                    .append(placeholders(candidates.size()))
                    .append(") ");
            params.addAll(candidates);
        }
        if (filter.homeroomSectionId() != null) {
            sql.append("""
                    AND EXISTS (
                        SELECT 1
                        FROM dbo.student_schedules AS ss_hr
                        JOIN dbo.sections AS sec_hr ON sec_hr.id = ss_hr.section_id
                        WHERE ss_hr.student_id = s.id
                          AND ss_hr.section_id = ?
                          AND ss_hr.status = N'active'
                          AND sec_hr.active = 1
                    ) """);
            params.add(filter.homeroomSectionId());
        }
        if (filter.searchQuery() != null && !filter.searchQuery().isBlank()) {
            String pattern = "%" + escapeLike(filter.searchQuery().trim()) + "%";
            sql.append("""
                    AND (s.first_name LIKE ? ESCAPE N'\\'
                         OR s.last_name LIKE ? ESCAPE N'\\'
                         OR s.preferred_first_name LIKE ? ESCAPE N'\\'
                         OR s.sis_id LIKE ? ESCAPE N'\\'
                         OR CONCAT(s.first_name, N' ', s.last_name) LIKE ? ESCAPE N'\\'
                         OR CONCAT(s.last_name, N', ', s.first_name) LIKE ? ESCAPE N'\\') """);
            for (int i = 0; i < 6; i++) {
                params.add(pattern);
            }
        }
    }

    private static BaseStudent mapBaseStudent(ResultSet rs, int rowNum) throws SQLException {
        int cohortRaw = rs.getInt("graduation_cohort_year");
        Integer cohort = rs.wasNull() ? null : cohortRaw;
        return new BaseStudent(
                rs.getLong("student_id"),
                nz(rs.getString("first_name")),
                nz(rs.getString("last_name")),
                nz(rs.getString("preferred_first_name")),
                nz(rs.getString("sis_id")),
                nz(rs.getString("grade_level")),
                rs.getLong("school_id"),
                nz(rs.getString("school_name")),
                cohort,
                rs.getString("custom_fields_json"));
    }

    // ---- Batched Enrichment (Chunks of 200, Zero N+1 Queries) -------------------------------------------

    private List<PrintableStudentPacket> assemblePackets(
            JdbcClient jdbc,
            List<BaseStudent> baseStudents,
            Long schoolYearId,
            Long termId,
            SortOrder sortBy) {
        if (baseStudents.isEmpty()) {
            return List.of();
        }

        List<Long> allIds = baseStudents.stream().map(BaseStudent::studentId).toList();
        Map<Long, List<RawScheduleRow>> schedulesByStudent = loadSchedulesBatched(jdbc, allIds, schoolYearId, termId);
        Map<Long, Map<String, TransportAssignmentRow>> transportByStudent =
                loadTransportAssignmentsBatched(jdbc, allIds, schoolYearId);
        Map<Long, TransportProfileRow> transportProfilesByStudent =
                loadTransportProfilesBatched(jdbc, allIds, schoolYearId);
        Map<Long, PortalAccountRow> portalByStudent = loadPortalAccountsBatched(jdbc, allIds);
        Map<Long, String> counselorByStudent = loadCounselorsBatched(jdbc, baseStudents, allIds, schoolYearId);

        List<PrintableStudentPacket> packets = new ArrayList<>(baseStudents.size());
        for (BaseStudent student : baseStudents) {
            List<RawScheduleRow> rawSchedule = schedulesByStudent.getOrDefault(student.studentId(), List.of());
            String homeroomLabel = resolveHomeroomLabel(rawSchedule);
            List<ScheduleEntry> scheduleEntries = rawSchedule.stream()
                    .map(StudentPrintPacketService::toScheduleEntry)
                    .toList();

            Map<String, TransportAssignmentRow> legs =
                    transportByStudent.getOrDefault(student.studentId(), Map.of());
            TransportProfileRow profile = transportProfilesByStudent.get(student.studentId());
            String amBusSummary = resolveBusSummary(
                    legs.get("am"), profile != null ? profile.defaultAmMode() : null);
            String pmBusSummary = resolveBusSummary(
                    legs.get("pm"), profile != null ? profile.defaultPmMode() : null);

            PortalAccountRow portal = portalByStudent.get(student.studentId());
            boolean portalProvisioned = portal != null && portal.provisioned();
            String portalEmail = portalProvisioned ? portal.email() : "";

            String counselorName = counselorByStudent.getOrDefault(student.studentId(), "");
            String effectiveFirst = !student.preferredFirstName().isBlank()
                    ? student.preferredFirstName()
                    : student.firstName();
            String displayName = (effectiveFirst + " " + student.lastName()).trim();

            packets.add(new PrintableStudentPacket(
                    student.studentId(),
                    displayName,
                    student.lastName(),
                    student.firstName(),
                    student.localId(),
                    student.gradeLevel(),
                    student.schoolId(),
                    student.schoolName(),
                    homeroomLabel,
                    counselorName,
                    amBusSummary,
                    pmBusSummary,
                    portalEmail,
                    portalProvisioned,
                    scheduleEntries));
        }

        packets.sort(comparatorFor(sortBy));
        return List.copyOf(packets);
    }

    private Map<Long, List<RawScheduleRow>> loadSchedulesBatched(
            JdbcClient jdbc, List<Long> studentIds, Long schoolYearId, Long termId) {
        Map<Long, List<RawScheduleRow>> result = new HashMap<>();
        for (List<Long> chunk : partition(studentIds, BATCH_CHUNK_SIZE)) {
            StringBuilder sql = new StringBuilder("""
                    SELECT ss.student_id,
                           sec.id AS section_id,
                           sec.section_number,
                           sec.room,
                           sec.rotation_day_code,
                           sec.is_homeroom AS section_is_homeroom,
                           c.course_code,
                           c.title AS course_title,
                           bp.period_number,
                           bp.code AS period_code,
                           bp.name AS period_name,
                           bp.starts_at,
                           bp.ends_at,
                           COALESCE(bp.is_homeroom, 0) AS period_is_homeroom,
                           bp.sort_order AS period_sort_order,
                           pt.teacher_name
                    FROM dbo.student_schedules AS ss
                    JOIN dbo.sections AS sec ON sec.id = ss.section_id
                    JOIN dbo.courses AS c ON c.id = sec.course_id
                    LEFT JOIN dbo.bell_periods AS bp ON bp.id = sec.bell_period_id
                    OUTER APPLY (
                        SELECT TOP (1) u.display_name AS teacher_name
                        FROM dbo.section_teachers AS st
                        JOIN dbo.users AS u ON u.id = st.user_id
                        WHERE st.section_id = sec.id
                          AND st.active = 1
                        ORDER BY CASE st.teacher_role
                                     WHEN N'primary' THEN 0
                                     WHEN N'co_teacher' THEN 1
                                     WHEN N'substitute' THEN 2
                                     ELSE 3
                                 END,
                                 st.id ASC
                    ) AS pt
                    WHERE ss.student_id IN (""").append(placeholders(chunk.size())).append("""
                    )
                      AND ss.status = N'active'
                      AND sec.active = 1
                    """);
            List<Object> params = new ArrayList<>(chunk);
            if (schoolYearId != null) {
                sql.append(" AND sec.school_year_id = ?");
                params.add(schoolYearId);
            }
            if (termId != null) {
                sql.append(" AND (sec.term_id IS NULL OR sec.term_id = ?)");
                params.add(termId);
            }
            sql.append("""
                     ORDER BY ss.student_id ASC,
                              COALESCE(bp.sort_order, 999999) ASC,
                              COALESCE(bp.period_number, 999999) ASC,
                              bp.starts_at ASC,
                              c.course_code ASC,
                              sec.id ASC
                    """);

            List<RawScheduleRow> rows = jdbc.sql(sql.toString())
                    .params(params)
                    .query((rs, n) -> {
                        int pNum = rs.getInt("period_number");
                        Integer periodNumber = rs.wasNull() ? null : pNum;
                        int pOrder = rs.getInt("period_sort_order");
                        Integer periodSortOrder = rs.wasNull() ? null : pOrder;
                        return new RawScheduleRow(
                                rs.getLong("student_id"),
                                rs.getLong("section_id"),
                                nz(rs.getString("section_number")),
                                nz(rs.getString("room")),
                                nz(rs.getString("rotation_day_code")),
                                rs.getBoolean("section_is_homeroom"),
                                nz(rs.getString("course_code")),
                                nz(rs.getString("course_title")),
                                periodNumber,
                                nz(rs.getString("period_code")),
                                nz(rs.getString("period_name")),
                                readLocalTime(rs, "starts_at"),
                                readLocalTime(rs, "ends_at"),
                                rs.getBoolean("period_is_homeroom"),
                                periodSortOrder,
                                nz(rs.getString("teacher_name")));
                    })
                    .list();

            for (RawScheduleRow row : rows) {
                result.computeIfAbsent(row.studentId(), k -> new ArrayList<>()).add(row);
            }
        }
        return result;
    }

    private Map<Long, Map<String, TransportAssignmentRow>> loadTransportAssignmentsBatched(
            JdbcClient jdbc, List<Long> studentIds, Long schoolYearId) {
        if (schoolYearId == null) {
            return Map.of();
        }
        Map<Long, Map<String, TransportAssignmentRow>> result = new HashMap<>();
        try {
            for (List<Long> chunk : partition(studentIds, BATCH_CHUNK_SIZE)) {
                String sql = """
                        SELECT sta.student_id,
                               LOWER(sta.leg_type) AS leg_type,
                               tr.route_code,
                               tr.route_name,
                               tr.bus_number,
                               ts.description AS stop_description,
                               ts.scheduled_time AS stop_time
                        FROM dbo.student_transport_assignments AS sta
                        JOIN dbo.transport_routes AS tr ON tr.id = sta.route_id
                        LEFT JOIN dbo.transport_stops AS ts ON ts.id = sta.stop_id AND ts.active = 1
                        WHERE sta.student_id IN (""" + placeholders(chunk.size()) + """
                        )
                          AND sta.school_year_id = ?
                          AND sta.active = 1
                          AND tr.active = 1
                          AND sta.leg_type IN (N'am', N'pm')
                          AND (sta.effective_to IS NULL OR sta.effective_to >= CAST(SYSUTCDATETIME() AS DATE))
                        ORDER BY sta.student_id ASC,
                                 LOWER(sta.leg_type) ASC,
                                 CASE WHEN sta.effective_from <= CAST(SYSUTCDATETIME() AS DATE) THEN 0 ELSE 1 END ASC,
                                 sta.effective_from DESC,
                                 sta.id DESC
                        """;
                List<Object> params = new ArrayList<>(chunk);
                params.add(schoolYearId);

                List<TransportAssignmentRow> rows = jdbc.sql(sql)
                        .params(params)
                        .query((rs, n) -> new TransportAssignmentRow(
                                rs.getLong("student_id"),
                                nz(rs.getString("leg_type")).toLowerCase(Locale.ROOT),
                                nz(rs.getString("route_code")),
                                nz(rs.getString("route_name")),
                                nz(rs.getString("bus_number")),
                                nz(rs.getString("stop_description")),
                                readLocalTime(rs, "stop_time")))
                        .list();

                for (TransportAssignmentRow row : rows) {
                    result.computeIfAbsent(row.studentId(), k -> new HashMap<>())
                            .putIfAbsent(row.legType(), row);
                }
            }
        } catch (DataAccessException e) {
            if (isMissingObject(e)) {
                log.debug("Transportation assignment tables unavailable; skipping bus summaries.");
                return Map.of();
            }
            throw e;
        }
        return result;
    }

    private Map<Long, TransportProfileRow> loadTransportProfilesBatched(
            JdbcClient jdbc, List<Long> studentIds, Long schoolYearId) {
        if (schoolYearId == null) {
            return Map.of();
        }
        Map<Long, TransportProfileRow> result = new HashMap<>();
        try {
            for (List<Long> chunk : partition(studentIds, BATCH_CHUNK_SIZE)) {
                String sql = """
                        SELECT stp.student_id,
                               stp.default_am_mode,
                               stp.default_pm_mode
                        FROM dbo.student_transport_profiles AS stp
                        WHERE stp.student_id IN (""" + placeholders(chunk.size()) + """
                        )
                          AND stp.school_year_id = ?
                        """;
                List<Object> params = new ArrayList<>(chunk);
                params.add(schoolYearId);

                List<TransportProfileRow> rows = jdbc.sql(sql)
                        .params(params)
                        .query((rs, n) -> new TransportProfileRow(
                                rs.getLong("student_id"),
                                nz(rs.getString("default_am_mode")),
                                nz(rs.getString("default_pm_mode"))))
                        .list();
                for (TransportProfileRow row : rows) {
                    result.put(row.studentId(), row);
                }
            }
        } catch (DataAccessException e) {
            if (isMissingObject(e)) {
                log.debug("Transportation profile table unavailable; skipping transport mode fallbacks.");
                return Map.of();
            }
            throw e;
        }
        return result;
    }

    private Map<Long, PortalAccountRow> loadPortalAccountsBatched(JdbcClient jdbc, List<Long> studentIds) {
        Map<Long, PortalAccountRow> result = new HashMap<>();
        try {
            for (List<Long> chunk : partition(studentIds, BATCH_CHUNK_SIZE)) {
                String sql = """
                        SELECT spa.student_id,
                               spa.email,
                               spa.enabled,
                               u.status AS user_status
                        FROM dbo.student_portal_accounts AS spa
                        LEFT JOIN dbo.users AS u ON u.id = spa.user_id
                        WHERE spa.student_id IN (""" + placeholders(chunk.size()) + ")";

                List<PortalAccountRow> rows = jdbc.sql(sql)
                        .params(chunk)
                        .query((rs, n) -> {
                            boolean enabled = rs.getBoolean("enabled");
                            String userStatus = rs.getString("user_status");
                            boolean provisioned = enabled
                                    && (userStatus == null || "active".equalsIgnoreCase(userStatus.trim()));
                            return new PortalAccountRow(
                                    rs.getLong("student_id"),
                                    nz(rs.getString("email")),
                                    provisioned);
                        })
                        .list();
                for (PortalAccountRow row : rows) {
                    result.put(row.studentId(), row);
                }
            }
        } catch (DataAccessException e) {
            if (isMissingObject(e)) {
                log.debug("Student portal accounts table unavailable; skipping portal email lookup.");
                return Map.of();
            }
            throw e;
        }
        return result;
    }

    private Map<Long, String> loadCounselorsBatched(
            JdbcClient jdbc,
            List<BaseStudent> students,
            List<Long> studentIds,
            Long schoolYearId) {
        if (schoolYearId == null) {
            return Map.of();
        }
        Map<Long, String> resolved = new HashMap<>();
        Map<Long, String> secondaryFallback = new HashMap<>();

        // Layer 1: Explicit active student_counselor_assignments overrides (primary suppresses rules).
        try {
            for (List<Long> chunk : partition(studentIds, BATCH_CHUNK_SIZE)) {
                String sql = """
                        SELECT sca.student_id,
                               sca.is_primary,
                               u.display_name AS counselor_name
                        FROM dbo.student_counselor_assignments AS sca
                        JOIN dbo.users AS u ON u.id = sca.counselor_user_id
                        WHERE sca.student_id IN (""" + placeholders(chunk.size()) + """
                        )
                          AND sca.school_year_id = ?
                          AND sca.active = 1
                          AND (sca.effective_to IS NULL OR sca.effective_to >= CAST(SYSUTCDATETIME() AS DATE))
                        ORDER BY sca.student_id ASC,
                                 CASE WHEN sca.effective_from <= CAST(SYSUTCDATETIME() AS DATE) THEN 0 ELSE 1 END ASC,
                                 CASE WHEN sca.is_primary = 1 THEN 0 ELSE 1 END ASC,
                                 sca.effective_from DESC,
                                 sca.id DESC
                        """;
                List<Object> params = new ArrayList<>(chunk);
                params.add(schoolYearId);

                List<CounselorOverrideRow> rows = jdbc.sql(sql)
                        .params(params)
                        .query((rs, n) -> new CounselorOverrideRow(
                                rs.getLong("student_id"),
                                rs.getBoolean("is_primary"),
                                nz(rs.getString("counselor_name"))))
                        .list();
                for (CounselorOverrideRow row : rows) {
                    if (row.counselorName().isBlank()) {
                        continue;
                    }
                    if (row.primary()) {
                        resolved.putIfAbsent(row.studentId(), row.counselorName());
                    } else {
                        secondaryFallback.putIfAbsent(row.studentId(), row.counselorName());
                    }
                }
            }
        } catch (DataAccessException e) {
            if (isMissingObject(e)) {
                log.debug("Counselor assignments table unavailable; skipping counselor names.");
                return Map.of();
            }
            throw e;
        }

        // Layer 2: Priority-ordered counselor_caseload_rules for students without a primary override.
        Set<Long> schoolsNeedingRules = new LinkedHashSet<>();
        for (BaseStudent student : students) {
            if (!resolved.containsKey(student.studentId())) {
                schoolsNeedingRules.add(student.schoolId());
            }
        }
        if (!schoolsNeedingRules.isEmpty()) {
            Map<Long, List<CounselorRuleRow>> rulesBySchool =
                    loadCounselorRulesBySchool(jdbc, schoolsNeedingRules, schoolYearId);
            for (BaseStudent student : students) {
                if (resolved.containsKey(student.studentId())) {
                    continue;
                }
                List<CounselorRuleRow> schoolRules = rulesBySchool.getOrDefault(student.schoolId(), List.of());
                String matched = matchCounselorRule(student, schoolRules);
                if (matched != null && !matched.isBlank()) {
                    resolved.put(student.studentId(), matched);
                } else if (secondaryFallback.containsKey(student.studentId())) {
                    resolved.put(student.studentId(), secondaryFallback.get(student.studentId()));
                }
            }
        }
        return resolved;
    }

    private Map<Long, List<CounselorRuleRow>> loadCounselorRulesBySchool(
            JdbcClient jdbc, Set<Long> schoolIds, long schoolYearId) {
        Map<Long, List<CounselorRuleRow>> bySchool = new HashMap<>();
        try {
            List<Long> idList = new ArrayList<>(schoolIds);
            for (List<Long> chunk : partition(idList, BATCH_CHUNK_SIZE)) {
                String sql = """
                        SELECT r.school_id,
                               r.priority,
                               r.id,
                               r.grade_levels_csv,
                               r.last_name_start,
                               r.last_name_end,
                               r.graduation_cohort_year,
                               r.custom_field_key,
                               r.custom_field_value,
                               u.display_name AS counselor_name
                        FROM dbo.counselor_caseload_rules AS r
                        JOIN dbo.users AS u ON u.id = r.counselor_user_id
                        WHERE r.school_year_id = ?
                          AND r.active = 1
                          AND r.school_id IN (""" + placeholders(chunk.size()) + """
                        )
                        ORDER BY r.school_id ASC, r.priority ASC, r.id ASC
                        """;
                List<Object> params = new ArrayList<>();
                params.add(schoolYearId);
                params.addAll(chunk);

                List<CounselorRuleRow> rows = jdbc.sql(sql)
                        .params(params)
                        .query((rs, n) -> {
                            int cohortRaw = rs.getInt("graduation_cohort_year");
                            Integer cohort = rs.wasNull() ? null : cohortRaw;
                            return new CounselorRuleRow(
                                    rs.getLong("school_id"),
                                    rs.getInt("priority"),
                                    rs.getLong("id"),
                                    rs.getString("grade_levels_csv"),
                                    rs.getString("last_name_start"),
                                    rs.getString("last_name_end"),
                                    cohort,
                                    rs.getString("custom_field_key"),
                                    rs.getString("custom_field_value"),
                                    nz(rs.getString("counselor_name")));
                        })
                        .list();
                for (CounselorRuleRow row : rows) {
                    bySchool.computeIfAbsent(row.schoolId(), k -> new ArrayList<>()).add(row);
                }
            }
        } catch (DataAccessException e) {
            if (isMissingObject(e)) {
                log.debug("Counselor caseload rules table unavailable; skipping rule evaluation.");
                return Map.of();
            }
            throw e;
        }
        return bySchool;
    }

    private static String matchCounselorRule(BaseStudent student, List<CounselorRuleRow> rules) {
        if (rules.isEmpty()) {
            return null;
        }
        String normalizedGrade = normalizeGradeToken(student.gradeLevel());
        String foldedLastName = foldForPrefix(student.lastName());
        JsonNode customFields = null;
        boolean parsedJson = false;

        for (CounselorRuleRow rule : rules) {
            if (rule.gradeLevelsCsv() != null && !rule.gradeLevelsCsv().isBlank()) {
                if (!gradeCsvContains(rule.gradeLevelsCsv(), normalizedGrade)) {
                    continue;
                }
            }
            if (rule.lastNameStart() != null && !rule.lastNameStart().isBlank()) {
                String start = foldForPrefix(rule.lastNameStart());
                String prefix = foldedLastName.length() > start.length()
                        ? foldedLastName.substring(0, start.length())
                        : foldedLastName;
                if (prefix.compareTo(start) < 0) {
                    continue;
                }
            }
            if (rule.lastNameEnd() != null && !rule.lastNameEnd().isBlank()) {
                String end = foldForPrefix(rule.lastNameEnd());
                String prefix = foldedLastName.length() > end.length()
                        ? foldedLastName.substring(0, end.length())
                        : foldedLastName;
                if (prefix.compareTo(end) > 0) {
                    continue;
                }
            }
            if (rule.graduationCohortYear() != null) {
                if (!rule.graduationCohortYear().equals(student.graduationCohortYear())) {
                    continue;
                }
            }
            if (rule.customFieldKey() != null && !rule.customFieldKey().isBlank()) {
                if (!parsedJson) {
                    parsedJson = true;
                    customFields = parseJsonQuietly(student.customFieldsJson());
                }
                if (customFields == null || !customFields.isObject()) {
                    continue;
                }
                JsonNode val = customFields.get(rule.customFieldKey());
                if (val == null || val.isNull()
                        || !foldForPrefix(nz(val.asString())).equals(foldForPrefix(nz(rule.customFieldValue())))) {
                    continue;
                }
            }
            return rule.counselorName();
        }
        return null;
    }

    // ---- Formatting & Sorting Helpers -------------------------------------------------------------------

    private static ScheduleEntry toScheduleEntry(RawScheduleRow row) {
        return new ScheduleEntry(
                formatPeriodLabel(row),
                formatTimeRange(row.startsAt(), row.endsAt()),
                row.courseCode(),
                row.courseTitle(),
                row.sectionNumber(),
                row.teacherName(),
                row.room(),
                row.rotationDayCode().isBlank() ? "Daily" : row.rotationDayCode());
    }

    private static String formatPeriodLabel(RawScheduleRow row) {
        if (!row.periodName().isBlank()) {
            return row.periodName();
        }
        if (!row.periodCode().isBlank()) {
            return row.periodCode();
        }
        if (row.periodNumber() != null) {
            return "Period " + row.periodNumber();
        }
        return "";
    }

    private static String formatTimeRange(LocalTime startsAt, LocalTime endsAt) {
        if (startsAt == null || endsAt == null) {
            return "";
        }
        return TIME_12H.format(startsAt) + " \u2013 " + TIME_12H.format(endsAt);
    }

    private static String resolveHomeroomLabel(List<RawScheduleRow> schedule) {
        if (schedule.isEmpty()) {
            return UNASSIGNED;
        }
        RawScheduleRow chosen = null;
        for (RawScheduleRow row : schedule) {
            if (row.periodIsHomeroom()) {
                chosen = row;
                break;
            }
        }
        if (chosen == null) {
            for (RawScheduleRow row : schedule) {
                if (row.sectionIsHomeroom()) {
                    chosen = row;
                    break;
                }
            }
        }
        if (chosen == null) {
            chosen = schedule.get(0);
        }
        return formatHomeroomLabel(chosen.room(), chosen.teacherName());
    }

    private static String formatHomeroomLabel(String rawRoom, String rawTeacher) {
        String room = formatRoomPrefix(rawRoom);
        String teacher = nz(rawTeacher);
        if (!room.isBlank() && !teacher.isBlank()) {
            return room + " \u00B7 " + teacher;
        }
        if (!room.isBlank()) {
            return room;
        }
        if (!teacher.isBlank()) {
            return teacher;
        }
        return UNASSIGNED;
    }

    private static String formatHomeroomOptionLabel(
            String rawRoom, String rawTeacher, String courseTitle, String sectionNumber) {
        String label = formatHomeroomLabel(rawRoom, rawTeacher);
        if (!UNASSIGNED.equals(label)) {
            return label;
        }
        String course = nz(courseTitle);
        String sec = nz(sectionNumber);
        if (!course.isBlank() && !sec.isBlank()) {
            return course + " (" + sec + ")";
        }
        return !course.isBlank() ? course : (!sec.isBlank() ? "Section " + sec : UNASSIGNED);
    }

    private static String formatRoomPrefix(String rawRoom) {
        String room = nz(rawRoom);
        if (room.isBlank()) {
            return "";
        }
        String lower = room.toLowerCase(Locale.ROOT);
        if (lower.startsWith("rm ") || lower.startsWith("rm.") || lower.startsWith("room ")) {
            return room;
        }
        return "Rm " + room;
    }

    private static String resolveBusSummary(TransportAssignmentRow assignment, String defaultMode) {
        if (assignment != null) {
            String routePart = formatRouteLabel(assignment);
            String stopPart = assignment.stopDescription();
            String timePart = assignment.stopTime() != null ? "(" + TIME_12H.format(assignment.stopTime()) + ")" : "";

            StringBuilder sb = new StringBuilder();
            if (!routePart.isBlank()) {
                sb.append(routePart);
            }
            if (!stopPart.isBlank()) {
                if (sb.length() > 0) {
                    sb.append(" \u00B7 ");
                }
                sb.append(stopPart);
            }
            if (!timePart.isBlank()) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(timePart);
            }
            if (sb.length() > 0) {
                return sb.toString();
            }
        }
        return formatTransportModeFallback(defaultMode);
    }

    private static String formatRouteLabel(TransportAssignmentRow assignment) {
        if (!assignment.routeCode().isBlank()) {
            String code = assignment.routeCode();
            if (code.toLowerCase(Locale.ROOT).startsWith("route ")) {
                return code;
            }
            return "Route " + code;
        }
        if (!assignment.routeName().isBlank()) {
            return assignment.routeName();
        }
        if (!assignment.busNumber().isBlank()) {
            return "Bus " + assignment.busNumber();
        }
        return "";
    }

    private static String formatTransportModeFallback(String rawMode) {
        if (rawMode == null || rawMode.isBlank()) {
            return "";
        }
        return switch (rawMode.trim().toLowerCase(Locale.ROOT)) {
            case "carline" -> "Carline";
            case "walker" -> "Walker";
            case "aftercare" -> "Aftercare";
            case "parent_pickup" -> "Parent Pickup";
            case "student_driver" -> "Student Driver";
            case "other" -> "Other";
            case "bus" -> "";
            default -> rawMode.trim();
        };
    }

    private static Comparator<PrintableStudentPacket> comparatorFor(SortOrder sortBy) {
        SortOrder effective = sortBy == null ? SortOrder.LAST_NAME : sortBy;
        Comparator<PrintableStudentPacket> byName = Comparator
                .comparing((PrintableStudentPacket p) -> nz(p.lastName()), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(p -> nz(p.firstName()), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(p -> nz(p.localId()), String.CASE_INSENSITIVE_ORDER)
                .thenComparingLong(PrintableStudentPacket::studentId);

        return switch (effective) {
            case HOMEROOM -> Comparator
                    .comparingInt((PrintableStudentPacket p) -> isUnassigned(p.homeroomLabel()) ? 1 : 0)
                    .thenComparing(p -> nz(p.homeroomLabel()), String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(byName);
            case GRADE -> Comparator
                    .comparingInt((PrintableStudentPacket p) -> gradeSortRank(p.gradeLevel()))
                    .thenComparing(p -> nz(p.gradeLevel()), String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(byName);
            case LAST_NAME -> byName;
        };
    }

    private static boolean isUnassigned(String homeroomLabel) {
        return homeroomLabel == null || homeroomLabel.isBlank() || UNASSIGNED.equalsIgnoreCase(homeroomLabel.trim());
    }

    static int gradeSortRank(String rawGrade) {
        if (rawGrade == null || rawGrade.isBlank()) {
            return 999;
        }
        String g = rawGrade.trim().toUpperCase(Locale.ROOT);
        return switch (g) {
            case "EE", "EC", "ECSE", "PK", "PREK", "PRE-K" -> -2;
            case "TK", "DK", "Y5", "YOUNG 5", "YOUNG 5S" -> -1;
            case "K", "KG", "KINDERGARTEN" -> 0;
            default -> {
                String digits = g.startsWith("GRADE ") ? g.substring(6).trim() : g;
                try {
                    yield Integer.parseInt(digits);
                } catch (NumberFormatException ignored) {
                    yield 900;
                }
            }
        };
    }

    private static List<String> gradeFilterCandidates(String rawGrade) {
        String g = rawGrade.trim().toUpperCase(Locale.ROOT);
        if (g.length() == 1 && g.charAt(0) >= '1' && g.charAt(0) <= '9') {
            return List.of(g, "0" + g);
        }
        if (g.length() == 2 && g.charAt(0) == '0' && g.charAt(1) >= '1' && g.charAt(1) <= '9') {
            return List.of(g, g.substring(1));
        }
        return List.of(g);
    }

    private static String normalizeGradeToken(String rawGrade) {
        if (rawGrade == null || rawGrade.isBlank()) {
            return "";
        }
        String g = rawGrade.trim().toUpperCase(Locale.ROOT);
        if (g.length() == 1 && g.charAt(0) >= '0' && g.charAt(0) <= '9') {
            return "0" + g;
        }
        return g;
    }

    private static boolean gradeCsvContains(String csv, String normalizedGrade) {
        if (normalizedGrade.isBlank()) {
            return false;
        }
        for (String part : csv.split(",")) {
            if (normalizedGrade.equals(normalizeGradeToken(part))) {
                return true;
            }
        }
        return false;
    }

    private static String foldForPrefix(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String decomposed = Normalizer.normalize(text.trim(), Normalizer.Form.NFD);
        return COMBINING_MARKS.matcher(decomposed).replaceAll("").toUpperCase(Locale.ROOT);
    }

    private static JsonNode parseJsonQuietly(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(json);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static PrintFilter normalizeFilter(PrintFilter raw) {
        if (raw == null) {
            return new PrintFilter(null, null, null, null, null, List.of(), SortOrder.LAST_NAME, null);
        }
        SortOrder sort = raw.sortBy() == null ? SortOrder.LAST_NAME : raw.sortBy();
        return new PrintFilter(
                raw.schoolId(),
                raw.schoolYearId(),
                raw.termId(),
                raw.gradeLevel(),
                raw.homeroomSectionId(),
                raw.studentIds(),
                sort,
                raw.searchQuery());
    }

    private static List<Long> sanitizeStudentIds(List<Long> rawIds) {
        if (rawIds == null || rawIds.isEmpty()) {
            return List.of();
        }
        Set<Long> unique = new LinkedHashSet<>();
        for (Long id : rawIds) {
            if (id != null && id > 0) {
                unique.add(id);
                if (unique.size() >= MAX_BULK_STUDENTS) {
                    break;
                }
            }
        }
        return new ArrayList<>(unique);
    }

    private static <T> List<List<T>> partition(List<T> items, int chunkSize) {
        if (items.isEmpty()) {
            return List.of();
        }
        List<List<T>> chunks = new ArrayList<>((items.size() + chunkSize - 1) / chunkSize);
        for (int i = 0; i < items.size(); i += chunkSize) {
            chunks.add(items.subList(i, Math.min(i + chunkSize, items.size())));
        }
        return chunks;
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
                .replace("[", "\\[");
    }

    private static LocalTime readLocalTime(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalTime.class);
    }

    private static boolean isMissingObject(DataAccessException e) {
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == SQL_INVALID_OBJECT_NAME) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }
}
