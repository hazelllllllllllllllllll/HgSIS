package org.hydrogen.domain.search;

import java.sql.Date;
import java.time.LocalDate;
import java.time.Period;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.domain.enrollment.ScreenMatch;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.domain.search.UnifiedSearchModels.ClassSearchHit;
import org.hydrogen.domain.search.UnifiedSearchModels.ScreenSearchHit;
import org.hydrogen.domain.search.UnifiedSearchModels.StudentSearchHit;
import org.hydrogen.domain.search.UnifiedSearchModels.UnifiedSearchResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Scope-enforced unified search across students, active current-year classes, and permitted screens.
 *
 * <p>Every student query strictly applies {@link StudentScopeService#viewFilter(DataSource, long)} on
 * {@code dbo.students s}. Photo availability and homeroom labels are hydrated in single batched
 * {@code IN (...)} queries with zero N+1 round-trips.
 */
@Service
public class UnifiedSearchService {

    private static final int DEFAULT_ALL_LIMIT = 10;
    private static final int DEFAULT_STUDENTS_LIMIT = 15;
    private static final int MAX_STUDENT_LIMIT = 30;
    private static final int MAX_CLASS_HITS = 6;
    private static final int MAX_SCREEN_HITS = 6;
    private static final int MAX_QUERY_TOKENS = 8;
    private static final int AVATAR_TONE_COUNT = 6;

    private static final DateTimeFormatter US_DOB_FMT = DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US);
    private static final Pattern US_DATE_TOKEN = Pattern.compile("^(\\d{1,2})/(\\d{1,2})/(\\d{4})$");

    private final StudentScopeService scopeService;
    private final StudentPhotoService photoService;

    @Autowired
    public UnifiedSearchService(StudentScopeService scopeService, StudentPhotoService photoService) {
        this.scopeService = Objects.requireNonNull(scopeService, "scopeService");
        this.photoService = Objects.requireNonNull(photoService, "photoService");
    }

    /**
     * Executes unified search for {@code actorUserId}.
     *
     * @param ds district {@link DataSource}
     * @param actorUserId signed-in user id
     * @param rawQuery free-text query (multi-token AND semantics; blank supported in {@code "students"} mode)
     * @param scopeMode {@code "students"} (students only, skips classes &amp; screens) or {@code "all"} (default)
     * @param schoolIdFilter optional school id restriction
     * @param limit requested student hit cap (default 10 for {@code "all"}, 15 for {@code "students"}, clamped 1..30)
     * @param privacyBlurred whether caller requested privacy-blurred presentation metadata
     * @param permittedScreens caller's permission-filtered screen catalog
     */
    public UnifiedSearchResponse search(
            DataSource ds,
            long actorUserId,
            String rawQuery,
            String scopeMode,
            Long schoolIdFilter,
            int limit,
            boolean privacyBlurred,
            List<ScreenMatch> permittedScreens) {
        Objects.requireNonNull(ds, "ds");

        String normalizedQuery = normalizeQuery(rawQuery);
        boolean studentsOnly = "students".equalsIgnoreCase(scopeMode == null ? "" : scopeMode.trim());
        int effectiveLimit = resolveLimit(limit, studentsOnly);
        List<String> tokens = tokenize(normalizedQuery);

        if (tokens.isEmpty() && !studentsOnly) {
            return new UnifiedSearchResponse(
                    normalizedQuery, privacyBlurred, List.of(), List.of(), List.of(), 0);
        }

        JdbcClient jdbc = JdbcClient.create(ds);

        StudentSearchResult studentResult = searchStudents(
                ds, jdbc, actorUserId, normalizedQuery, tokens, schoolIdFilter, effectiveLimit);

        List<ClassSearchHit> classes = (!studentsOnly && !tokens.isEmpty() && actorUserId > 0)
                ? searchClasses(jdbc, actorUserId, normalizedQuery, tokens, schoolIdFilter)
                : List.of();

        List<ScreenSearchHit> screens = (!studentsOnly && !tokens.isEmpty())
                ? searchScreens(normalizedQuery, tokens, permittedScreens)
                : List.of();

        return new UnifiedSearchResponse(
                normalizedQuery,
                privacyBlurred,
                studentResult.hits(),
                classes,
                screens,
                studentResult.totalStudents());
    }

    // ---- Student Search ---------------------------------------------------------------------------------

    private record StudentRow(
            long studentId,
            String firstName,
            String lastName,
            String preferredFirstName,
            String localId,
            String stateId,
            LocalDate birthDate,
            String gradeLevel,
            Long schoolId,
            String schoolName,
            String enrollmentStatus) {}

    private record StudentSearchResult(List<StudentSearchHit> hits, int totalStudents) {}

    private StudentSearchResult searchStudents(
            DataSource ds,
            JdbcClient jdbc,
            long actorUserId,
            String normalizedQuery,
            List<String> tokens,
            Long schoolIdFilter,
            int effectiveLimit) {
        if (actorUserId <= 0) {
            return new StudentSearchResult(List.of(), 0);
        }
        ScopeFilter scope = scopeService.viewFilter(ds, actorUserId);
        if (scope.isNone()) {
            return new StudentSearchResult(List.of(), 0);
        }

        String fromSql = """
                FROM dbo.students AS s
                OUTER APPLY (
                    SELECT TOP (1) e.school_id, e.grade_level, e.status AS enrollment_status
                    FROM dbo.enrollments AS e
                    WHERE e.student_id = s.id
                      AND (e.is_primary = 1 OR e.enrollment_role <> N'center_program')
                    ORDER BY CASE WHEN e.end_date IS NULL THEN 0 ELSE 1 END,
                             CASE WHEN e.is_primary = 1 THEN 0 ELSE 1 END,
                             e.start_date DESC, e.id DESC
                ) AS enr
                LEFT JOIN dbo.schools AS sc ON sc.id = COALESCE(enr.school_id, s.school_id)
                """;

        List<String> clauses = new ArrayList<>();
        List<Object> whereParams = new ArrayList<>();

        if (!scope.isUnrestricted()) {
            clauses.add("(" + scope.sql() + ")");
            whereParams.addAll(scope.params());
        }
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            clauses.add("COALESCE(enr.school_id, s.school_id) = ?");
            whereParams.add(schoolIdFilter);
        }
        if (tokens.isEmpty()) {
            // Blank picker mode lists active students alphabetically.
            clauses.add("s.status = N'active'");
        } else {
            for (String token : tokens) {
                String pattern = "%" + escapeLike(token) + "%";
                String usDobPattern = "%" + escapeLike(normalizeUsDateToken(token)) + "%";
                clauses.add("""
                        (s.first_name LIKE ? ESCAPE N'\\'
                         OR s.last_name LIKE ? ESCAPE N'\\'
                         OR COALESCE(s.preferred_first_name, N'') LIKE ? ESCAPE N'\\'
                         OR s.sis_id LIKE ? ESCAPE N'\\'
                         OR COALESCE(s.state_student_id, N'') LIKE ? ESCAPE N'\\'
                         OR COALESCE(s.uic, N'') LIKE ? ESCAPE N'\\'
                         OR COALESCE(CONVERT(NVARCHAR(10), s.birth_date, 101), N'') LIKE ? ESCAPE N'\\'
                         OR COALESCE(CONVERT(NVARCHAR(10), s.birth_date, 23), N'') LIKE ? ESCAPE N'\\'
                         OR COALESCE(NULLIF(LTRIM(RTRIM(enr.grade_level)), N''), s.grade_level, N'') LIKE ? ESCAPE N'\\'
                         OR COALESCE(sc.name, N'') COLLATE Latin1_General_100_CI_AI LIKE ? ESCAPE N'\\')
                        """);
                whereParams.add(pattern); // first_name
                whereParams.add(pattern); // last_name
                whereParams.add(pattern); // preferred_first_name
                whereParams.add(pattern); // sis_id
                whereParams.add(pattern); // state_student_id
                whereParams.add(pattern); // uic
                whereParams.add(usDobPattern); // MM/DD/YYYY
                whereParams.add(pattern); // YYYY-MM-DD
                whereParams.add(pattern); // grade_level
                whereParams.add(pattern); // school_name
            }
        }

        String whereSql = clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses);

        Integer totalCount = jdbc.sql("SELECT COUNT(*) " + fromSql + whereSql)
                .params(whereParams)
                .query(Integer.class)
                .single();
        int total = totalCount == null ? 0 : totalCount;
        if (total == 0) {
            return new StudentSearchResult(List.of(), 0);
        }

        List<Object> selectParams = new ArrayList<>();
        selectParams.add(effectiveLimit);
        selectParams.addAll(whereParams);

        StringBuilder selectSql = new StringBuilder("""
                SELECT TOP (?)
                       s.id AS student_id,
                       s.first_name,
                       s.last_name,
                       s.preferred_first_name,
                       s.sis_id,
                       COALESCE(NULLIF(LTRIM(RTRIM(s.state_student_id)), N''), NULLIF(LTRIM(RTRIM(s.uic)), N'')) AS state_id,
                       s.birth_date,
                       COALESCE(NULLIF(LTRIM(RTRIM(enr.grade_level)), N''), NULLIF(LTRIM(RTRIM(s.grade_level)), N''), N'') AS grade_level,
                       COALESCE(enr.school_id, s.school_id) AS school_id,
                       COALESCE(sc.name, N'') AS school_name,
                       COALESCE(NULLIF(LTRIM(RTRIM(enr.enrollment_status)), N''), NULLIF(LTRIM(RTRIM(s.status)), N''), N'active') AS enrollment_status
                """);
        selectSql.append(fromSql).append(whereSql);
        if (tokens.isEmpty()) {
            selectSql.append(" ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC");
        } else {
            selectSql.append("""
                     ORDER BY CASE WHEN s.sis_id = ? OR s.state_student_id = ? OR s.uic = ? THEN 0 ELSE 1 END,
                              CASE WHEN s.status = N'active' THEN 0 ELSE 1 END,
                              s.last_name ASC, s.first_name ASC, s.id ASC
                    """);
            selectParams.add(normalizedQuery);
            selectParams.add(normalizedQuery);
            selectParams.add(normalizedQuery);
        }

        List<StudentRow> rows = jdbc.sql(selectSql.toString())
                .params(selectParams)
                .query((rs, rowNum) -> {
                    Date dobSql = rs.getDate("birth_date");
                    long rawSchoolId = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : rawSchoolId;
                    return new StudentRow(
                            rs.getLong("student_id"),
                            nz(rs.getString("first_name")),
                            nz(rs.getString("last_name")),
                            trimToNull(rs.getString("preferred_first_name")),
                            nz(rs.getString("sis_id")),
                            trimToNull(rs.getString("state_id")),
                            dobSql == null ? null : dobSql.toLocalDate(),
                            nz(rs.getString("grade_level")),
                            schoolId,
                            nz(rs.getString("school_name")),
                            nz(rs.getString("enrollment_status")));
                })
                .list();

        if (rows.isEmpty()) {
            return new StudentSearchResult(List.of(), total);
        }

        List<Long> studentIds = rows.stream().map(StudentRow::studentId).toList();
        Set<Long> photoIds = photoService.findStudentIdsWithPhotos(ds, studentIds);
        Map<Long, String> homerooms = loadHomeroomsBatched(jdbc, studentIds);

        LocalDate today = LocalDate.now();
        List<StudentSearchHit> hits = new ArrayList<>(rows.size());
        for (StudentRow row : rows) {
            String displayName = formatDisplayName(row.firstName(), row.lastName(), row.preferredFirstName());
            String initials = computeInitials(row.firstName(), row.lastName(), row.preferredFirstName());
            String dateOfBirth = row.birthDate() == null ? null : row.birthDate().format(US_DOB_FMT);
            String isoDob = row.birthDate() == null ? null : row.birthDate().format(DateTimeFormatter.ISO_LOCAL_DATE);
            Integer ageYears = row.birthDate() == null
                    ? null
                    : Math.max(0, Period.between(row.birthDate(), today).getYears());
            long id = row.studentId();
            hits.add(new StudentSearchHit(
                    id,
                    displayName,
                    row.preferredFirstName(),
                    initials,
                    row.localId(),
                    row.stateId(),
                    dateOfBirth,
                    isoDob,
                    ageYears,
                    row.gradeLevel(),
                    row.schoolId(),
                    row.schoolName(),
                    homerooms.get(id),
                    row.enrollmentStatus(),
                    photoIds.contains(id),
                    "/students/" + id + "/photo",
                    Math.floorMod(id, AVATAR_TONE_COUNT),
                    "/students/" + id + "/record"));
        }

        return new StudentSearchResult(hits, total);
    }

    private Map<Long, String> loadHomeroomsBatched(JdbcClient jdbc, List<Long> studentIds) {
        if (studentIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(", ", Collections.nCopies(studentIds.size(), "?"));
        String sql = """
                SELECT ss.student_id,
                       sec.room,
                       sec.section_number,
                       c.title AS course_title,
                       pt.teacher_name
                FROM dbo.student_schedules AS ss
                JOIN dbo.sections AS sec ON sec.id = ss.section_id
                JOIN dbo.courses AS c ON c.id = sec.course_id
                LEFT JOIN dbo.bell_periods AS bp ON bp.id = sec.bell_period_id
                LEFT JOIN dbo.school_years AS sy ON sy.id = sec.school_year_id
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
                WHERE ss.student_id IN (""" + placeholders + """
                )
                  AND ss.status = N'active'
                  AND (ss.end_date IS NULL OR ss.end_date >= CAST(SYSUTCDATETIME() AS DATE))
                  AND sec.active = 1
                  AND (sec.is_homeroom = 1 OR COALESCE(bp.is_homeroom, 0) = 1)
                ORDER BY CASE WHEN COALESCE(sy.is_current, 0) = 1 THEN 0 ELSE 1 END,
                         ss.start_date DESC, ss.id DESC
                """;

        record HomeroomRow(long studentId, String label) {}

        List<HomeroomRow> rows = jdbc.sql(sql)
                .params(studentIds)
                .query((rs, rowNum) -> new HomeroomRow(
                        rs.getLong("student_id"),
                        formatHomeroomLabel(
                                rs.getString("room"),
                                rs.getString("teacher_name"),
                                rs.getString("course_title"),
                                rs.getString("section_number"))))
                .list();

        Map<Long, String> byStudent = new HashMap<>();
        for (HomeroomRow row : rows) {
            if (row.label() != null) {
                byStudent.putIfAbsent(row.studentId(), row.label());
            }
        }
        return byStudent;
    }

    // ---- Class Search -----------------------------------------------------------------------------------

    private List<ClassSearchHit> searchClasses(
            JdbcClient jdbc,
            long actorUserId,
            String normalizedQuery,
            List<String> tokens,
            Long schoolIdFilter) {
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (?)
                       sec.id AS section_id,
                       c.course_code,
                       c.title AS course_title,
                       sec.section_number,
                       COALESCE(NULLIF(LTRIM(RTRIM(bp.name COLLATE DATABASE_DEFAULT)), N''), NULLIF(LTRIM(RTRIM(bp.code COLLATE DATABASE_DEFAULT)), N''), N'') AS period_label,
                       COALESCE(sec.room, N'') AS room,
                       COALESCE(sc.name, N'') AS school_name,
                       COALESCE(pt.teacher_name, N'') AS teacher_name,
                       (SELECT COUNT(*)
                        FROM dbo.student_schedules AS ss
                        WHERE ss.section_id = sec.id
                          AND ss.status = N'active'
                          AND (ss.end_date IS NULL OR ss.end_date >= CAST(SYSUTCDATETIME() AS DATE))) AS enrolled_count
                FROM dbo.sections AS sec
                JOIN dbo.school_years AS sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                JOIN dbo.courses AS c ON c.id = sec.course_id
                JOIN dbo.schools AS sc ON sc.id = sec.school_id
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
                  AND (
                      EXISTS (
                          SELECT 1
                          FROM dbo.section_teachers AS st_me
                          JOIN dbo.users AS u_me ON u_me.id = st_me.user_id AND u_me.status = N'active'
                          WHERE st_me.section_id = sec.id
                            AND st_me.user_id = ?
                            AND st_me.active = 1
                      )
                      OR EXISTS (
                          SELECT 1
                          FROM dbo.user_role_assignments AS ura
                          JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                          JOIN dbo.users AS u_me ON u_me.id = ura.user_id AND u_me.status = N'active'
                          WHERE ura.user_id = ?
                            AND ura.active = 1
                            AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                            AND (ura.school_id IS NULL OR ura.school_id = sec.school_id OR ura.school_id = sec.host_school_id)
                            AND rp.permission_key IN (N'sections.view_any', N'attendance.desk', N'gradebook.cover', N'students.menu')
                      )
                  )
                """);

        List<Object> params = new ArrayList<>();
        params.add(MAX_CLASS_HITS);
        params.add(actorUserId);
        params.add(actorUserId);

        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND (sec.school_id = ? OR sec.host_school_id = ?)");
            params.add(schoolIdFilter);
            params.add(schoolIdFilter);
        }

        for (String token : tokens) {
            String pattern = "%" + escapeLike(token) + "%";
            sql.append("""
                     AND (
                         c.course_code LIKE ? ESCAPE N'\\'
                         OR c.title LIKE ? ESCAPE N'\\'
                         OR sec.section_number LIKE ? ESCAPE N'\\'
                         OR COALESCE(bp.name, N'') LIKE ? ESCAPE N'\\'
                         OR COALESCE(bp.code, N'') LIKE ? ESCAPE N'\\'
                         OR COALESCE(sec.room, N'') LIKE ? ESCAPE N'\\'
                         OR COALESCE(sc.name, N'') COLLATE Latin1_General_100_CI_AI LIKE ? ESCAPE N'\\'
                         OR COALESCE(pt.teacher_name, N'') COLLATE Latin1_General_100_CI_AI LIKE ? ESCAPE N'\\'
                     )
                    """);
            for (int i = 0; i < 8; i++) {
                params.add(pattern);
            }
        }

        sql.append("""
                 ORDER BY CASE WHEN c.course_code = ? THEN 0 ELSE 1 END,
                          c.course_code ASC, sec.section_number ASC, sec.id ASC
                """);
        params.add(normalizedQuery);

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, rowNum) -> {
                    long sectionId = rs.getLong("section_id");
                    return new ClassSearchHit(
                            sectionId,
                            nz(rs.getString("course_code")),
                            nz(rs.getString("course_title")),
                            nz(rs.getString("section_number")),
                            nz(rs.getString("period_label")),
                            nz(rs.getString("room")),
                            nz(rs.getString("school_name")),
                            nz(rs.getString("teacher_name")),
                            rs.getInt("enrolled_count"),
                            "/classes/" + sectionId);
                })
                .list();
    }

    // ---- Screen Search ----------------------------------------------------------------------------------

    private record RankedScreen(int rank, ScreenSearchHit hit) {}

    private List<ScreenSearchHit> searchScreens(
            String normalizedQuery, List<String> tokens, List<ScreenMatch> permittedScreens) {
        if (permittedScreens == null || permittedScreens.isEmpty() || tokens.isEmpty()) {
            return List.of();
        }
        String fullLower = normalizedQuery.toLowerCase(Locale.ROOT);
        List<String> lowerTokens = tokens.stream()
                .map(t -> t.toLowerCase(Locale.ROOT))
                .toList();

        Map<String, RankedScreen> deduped = new LinkedHashMap<>();
        for (ScreenMatch candidate : permittedScreens) {
            if (!isSafeScreen(candidate)) {
                continue;
            }
            String title = candidate.title().trim();
            String path = candidate.path().trim();
            String titleLower = title.toLowerCase(Locale.ROOT);
            String pathLower = path.toLowerCase(Locale.ROOT);

            boolean allMatch = true;
            for (String tok : lowerTokens) {
                if (!titleLower.contains(tok) && !pathLower.contains(tok)) {
                    allMatch = false;
                    break;
                }
            }
            if (!allMatch) {
                continue;
            }

            int rank;
            if (titleLower.equals(fullLower)) {
                rank = 0;
            } else if (titleLower.startsWith(fullLower)) {
                rank = 1;
            } else if (pathLower.equals(fullLower) || wordStartsWith(titleLower, lowerTokens.get(0))) {
                rank = 2;
            } else if (titleLower.contains(fullLower)) {
                rank = 3;
            } else {
                rank = 4;
            }

            ScreenSearchHit hit = new ScreenSearchHit(title, path, inferArea(path));
            RankedScreen existing = deduped.get(pathLower);
            if (existing == null || rank < existing.rank()) {
                deduped.put(pathLower, new RankedScreen(rank, hit));
            }
        }

        return deduped.values().stream()
                .sorted(Comparator.comparingInt(RankedScreen::rank)
                        .thenComparing(r -> r.hit().label(), String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(r -> r.hit().href()))
                .limit(MAX_SCREEN_HITS)
                .map(RankedScreen::hit)
                .toList();
    }

    static String inferArea(String path) {
        if (path == null || path.isBlank() || "/".equals(path) || path.startsWith("/home")) {
            return "Home";
        }
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.startsWith("/students")) {
            return "Students";
        }
        if (lower.startsWith("/classes") || lower.startsWith("/gradebook") || lower.startsWith("/standards")) {
            return "Classes & Grades";
        }
        if (lower.startsWith("/attendance")) {
            return "Attendance";
        }
        if (lower.startsWith("/scheduling") || lower.startsWith("/schedule")) {
            return "Scheduling";
        }
        if (lower.startsWith("/transcripts") || lower.startsWith("/report-cards")) {
            return "Academic Records";
        }
        if (lower.startsWith("/sped")) {
            return "Special Programs";
        }
        if (lower.startsWith("/health")) {
            return "Health & Clinic";
        }
        if (lower.startsWith("/visitors")) {
            return "Front Desk";
        }
        if (lower.startsWith("/transportation") || lower.startsWith("/dismissal")) {
            return "Transportation";
        }
        if (lower.startsWith("/cafeteria")) {
            return "Cafeteria";
        }
        if (lower.startsWith("/fees") || lower.startsWith("/athletics")) {
            return "Fees & Athletics";
        }
        if (lower.startsWith("/counseling")) {
            return "Counseling";
        }
        if (lower.startsWith("/discipline")) {
            return "Behavior";
        }
        if (lower.startsWith("/assets")) {
            return "Devices";
        }
        if (lower.startsWith("/substitutes")) {
            return "Substitutes";
        }
        if (lower.startsWith("/outreach")) {
            return "Outreach";
        }
        if (lower.startsWith("/data") || lower.startsWith("/reports") || lower.startsWith("/ai")) {
            return "Data & Reports";
        }
        if (lower.startsWith("/printing") || lower.startsWith("/print")) {
            return "Print Center";
        }
        if (lower.startsWith("/consortium")) {
            return "Consortium";
        }
        if (lower.startsWith("/district")
                || lower.startsWith("/staff")
                || lower.startsWith("/admin")
                || lower.startsWith("/onboarding")
                || lower.startsWith("/integrations")
                || lower.startsWith("/settings")) {
            return "District & Staff";
        }
        return "Workspace";
    }

    // ---- Formatting & Normalization Helpers -------------------------------------------------------------

    private static int resolveLimit(int requestedLimit, boolean studentsOnly) {
        if (requestedLimit <= 0) {
            return studentsOnly ? DEFAULT_STUDENTS_LIMIT : DEFAULT_ALL_LIMIT;
        }
        return Math.min(MAX_STUDENT_LIMIT, requestedLimit);
    }

    private static String normalizeQuery(String rawQuery) {
        if (rawQuery == null) {
            return "";
        }
        return rawQuery.trim().replaceAll("\\s+", " ");
    }

    private static List<String> tokenize(String normalizedQuery) {
        if (normalizedQuery.isEmpty()) {
            return List.of();
        }
        String[] parts = normalizedQuery.split("\\s+");
        List<String> tokens = new ArrayList<>(Math.min(parts.length, MAX_QUERY_TOKENS));
        for (String part : parts) {
            if (tokens.size() >= MAX_QUERY_TOKENS) {
                break;
            }
            String cleaned = part.replaceAll("^,+|,+$", "");
            if (!cleaned.isEmpty()) {
                tokens.add(cleaned);
            } else if (!part.isEmpty()) {
                tokens.add(part);
            }
        }
        return tokens;
    }

    private static String normalizeUsDateToken(String token) {
        Matcher m = US_DATE_TOKEN.matcher(token);
        if (!m.matches()) {
            return token;
        }
        String month = m.group(1).length() == 1 ? "0" + m.group(1) : m.group(1);
        String day = m.group(2).length() == 1 ? "0" + m.group(2) : m.group(2);
        return month + "/" + day + "/" + m.group(3);
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
                .replace("[", "\\[");
    }

    private static String formatDisplayName(String firstName, String lastName, String preferredFirstName) {
        String effectiveFirst = !firstName.isBlank() ? firstName : (preferredFirstName == null ? "" : preferredFirstName);
        String full = (effectiveFirst + " " + lastName).trim();
        return full.isEmpty() ? "Student" : full;
    }

    private static String computeInitials(String firstName, String lastName, String preferredFirstName) {
        String first = (preferredFirstName != null && !preferredFirstName.isBlank()) ? preferredFirstName : firstName;
        StringBuilder sb = new StringBuilder(2);
        if (first != null && !first.isBlank()) {
            sb.append(Character.toUpperCase(first.trim().charAt(0)));
        }
        if (lastName != null && !lastName.isBlank()) {
            sb.append(Character.toUpperCase(lastName.trim().charAt(0)));
        }
        return sb.isEmpty() ? "?" : sb.toString();
    }

    private static String formatHomeroomLabel(
            String room, String teacherName, String courseTitle, String sectionNumber) {
        String cleanRoom = trimToNull(room);
        String cleanTeacher = trimToNull(teacherName);
        if (cleanRoom != null && cleanTeacher != null) {
            return "Rm " + cleanRoom + " · " + cleanTeacher;
        }
        if (cleanRoom != null) {
            return "Rm " + cleanRoom;
        }
        if (cleanTeacher != null) {
            return cleanTeacher;
        }
        String cleanTitle = trimToNull(courseTitle);
        if (cleanTitle != null) {
            String cleanSec = trimToNull(sectionNumber);
            return cleanSec == null ? cleanTitle : cleanTitle + " (" + cleanSec + ")";
        }
        return null;
    }

    private static boolean isSafeScreen(ScreenMatch candidate) {
        if (candidate == null || candidate.title() == null || candidate.title().isBlank()) {
            return false;
        }
        String path = candidate.path();
        if (path == null || !path.startsWith("/") || path.startsWith("//")) {
            return false;
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '\\' || c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        return true;
    }

    private static boolean wordStartsWith(String titleLower, String prefix) {
        if (titleLower.startsWith(prefix)) {
            return true;
        }
        for (String word : titleLower.split("[\\s/&\\-]+")) {
            if (word.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static String nz(String value) {
        return value == null ? "" : value.trim();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
