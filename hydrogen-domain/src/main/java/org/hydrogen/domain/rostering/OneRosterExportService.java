package org.hydrogen.domain.rostering;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.sql.DataSource;
import org.hydrogen.domain.dataworkspace.DataWorkspaceCsvExporter;
import org.hydrogen.domain.rostering.RosteringModels.ExportBundleResult;
import org.hydrogen.domain.rostering.RosteringModels.ExportRunView;
import org.hydrogen.domain.rostering.RosteringModels.OneRosterCollectionPage;
import org.hydrogen.domain.rostering.RosteringModels.OneRosterVersion;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Generates live IMS OneRoster 1.1 and 1.2 REST JSON payloads and RFC-4180 formula-safe CSV ZIP
 * bundles directly from the district database, and records every bundle export in the append-only
 * {@code dbo.rostering_export_runs} audit ledger.
 */
@Service
public class OneRosterExportService {

    public static final int DEFAULT_LIMIT = 100;
    public static final int MAX_LIMIT = 1000;

    private static final DateTimeFormatter ISO_UTC = DateTimeFormatter.ISO_INSTANT;
    private static final DataWorkspaceCsvExporter CSV = new DataWorkspaceCsvExporter();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Lists a paginated OneRoster 1.1 or 1.2 REST collection. */
    public OneRosterCollectionPage listCollection(
            DataSource ds,
            OneRosterVersion version,
            String collection,
            Integer limitParam,
            Integer offsetParam,
            String statusFilter,
            Set<Long> schoolScopeIds) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(version, "version");
        Objects.requireNonNull(collection, "collection");

        int limit = limitParam == null ? DEFAULT_LIMIT : limitParam;
        int offset = offsetParam == null ? 0 : offsetParam;
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT + ".");
        }
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be >= 0.");
        }
        String normalizedStatus = normalizeStatusFilter(statusFilter);
        Set<Long> scope = schoolScopeIds == null ? Set.of() : schoolScopeIds;

        List<Map<String, Object>> all = loadAllRecords(ds, version, collection, scope);
        if (normalizedStatus != null) {
            all = all.stream()
                    .filter(row -> normalizedStatus.equalsIgnoreCase(String.valueOf(row.get("status"))))
                    .toList();
        }
        int total = all.size();
        int from = Math.min(offset, total);
        int to = Math.min(from + limit, total);
        return new OneRosterCollectionPage(collection, all.subList(from, to), total);
    }

    /** Finds a single OneRoster record by {@code sourcedId}. */
    public Optional<Map<String, Object>> findBySourcedId(
            DataSource ds,
            OneRosterVersion version,
            String collection,
            String sourcedId,
            Set<Long> schoolScopeIds) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(version, "version");
        if (sourcedId == null || sourcedId.isBlank()) {
            return Optional.empty();
        }
        Set<Long> scope = schoolScopeIds == null ? Set.of() : schoolScopeIds;
        return loadAllRecords(ds, version, collection, scope).stream()
                .filter(row -> sourcedId.equals(row.get("sourcedId")))
                .findFirst();
    }

    /** Singular JSON wrapper key for single-entity GET responses. */
    public static String singularKeyFor(String collection) {
        return switch (collection) {
            case "orgs" -> "org";
            case "academicSessions" -> "academicSession";
            case "courses" -> "course";
            case "classes" -> "class";
            case "users" -> "user";
            case "enrollments" -> "enrollment";
            case "demographics" -> "demographics";
            case "categories" -> "category";
            case "lineItems" -> "lineItem";
            case "results" -> "result";
            default -> throw new IllegalArgumentException("Unknown OneRoster collection: " + collection);
        };
    }

    /**
     * Builds a OneRoster 1.1 or 1.2 bulk CSV ZIP bundle, computes its SHA-256 digest, and appends
     * an audit row into {@code dbo.rostering_export_runs}.
     */
    public ExportBundleResult exportCsvZip(
            DataSource ds,
            OneRosterVersion version,
            Long actorUserId,
            String triggerSource,
            Set<Long> schoolScopeIds) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(version, "version");
        Set<Long> scope = schoolScopeIds == null ? Set.of() : schoolScopeIds;
        String cleanTrigger = "scheduled".equalsIgnoreCase(triggerSource) ? "scheduled" : "manual";

        List<Map<String, Object>> orgs = loadOrgs(ds, scope);
        List<Map<String, Object>> sessions = loadAcademicSessions(ds, scope);
        List<Map<String, Object>> courses = loadCourses(ds, scope);
        List<Map<String, Object>> classes = loadClasses(ds, scope);
        List<Map<String, Object>> users = loadUsers(ds, version, scope);
        List<Map<String, Object>> enrollments = loadEnrollments(ds, scope);
        List<Map<String, Object>> demographics = loadDemographics(ds, scope);

        Map<String, String> files = new LinkedHashMap<>();
        files.put("manifest.csv", buildManifestCsv(version));
        files.put("orgs.csv", buildOrgsCsv(orgs));
        files.put("academicSessions.csv", buildAcademicSessionsCsv(sessions));
        files.put("courses.csv", buildCoursesCsv(courses));
        files.put("classes.csv", buildClassesCsv(classes));
        files.put("users.csv", version == OneRosterVersion.V1P2 ? buildUsers12Csv(users) : buildUsers11Csv(users));
        if (version == OneRosterVersion.V1P2) {
            files.put("roles.csv", buildRoles12Csv(users));
        }
        files.put("enrollments.csv", buildEnrollmentsCsv(enrollments));
        files.put("demographics.csv", buildDemographicsCsv(demographics));

        byte[] zipBytes = buildZip(files);
        String sha256Hex = OneRosterOAuthService.sha256Hex(zipBytes);

        int schoolCount = (int) orgs.stream().filter(o -> "school".equals(o.get("type"))).count();
        int rowCount = orgs.size() + sessions.size() + courses.size() + classes.size()
                + users.size() + enrollments.size() + demographics.size();
        String summary = String.format(
                Locale.ROOT,
                "OneRoster %s bulk CSV bundle (%d schools, %d courses, %d classes, %d users, %d enrollments).",
                version.versionNumber(), schoolCount, courses.size(), classes.size(), users.size(), enrollments.size());

        long runId = recordExportRun(
                ds, version.exportFormat(), cleanTrigger, actorUserId,
                schoolCount, rowCount, sha256Hex, zipBytes.length, "succeeded", summary);

        String dateStamp = LocalDate.now(ZoneOffset.UTC).toString();
        String filename = "hydrogen-oneroster-" + version.pathSegment() + "-" + dateStamp + ".zip";
        return new ExportBundleResult(
                runId, version.exportFormat(), filename, zipBytes, sha256Hex,
                schoolCount, rowCount, summary, Instant.now());
    }

    /** Returns the most recent export runs from append-only {@code dbo.rostering_export_runs}. */
    public List<ExportRunView> listRecentExportRuns(DataSource ds, int limit) {
        Objects.requireNonNull(ds, "ds");
        int capped = Math.max(1, Math.min(limit, 200));
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (?) r.id, r.export_format, r.trigger_source, r.actor_user_id,
                               u.display_name AS actor_display_name,
                               r.school_count, r.row_count, r.sha256_hex, r.byte_size,
                               r.status, r.summary, r.created_at
                        FROM dbo.rostering_export_runs AS r
                        LEFT JOIN dbo.users AS u ON u.id = r.actor_user_id
                        ORDER BY r.id DESC
                        """)
                .param(capped)
                .query((rs, n) -> {
                    long actorId = rs.getLong("actor_user_id");
                    Long actorObj = rs.wasNull() ? null : actorId;
                    return new ExportRunView(
                            rs.getLong("id"),
                            rs.getString("export_format"),
                            rs.getString("trigger_source"),
                            actorObj,
                            rs.getString("actor_display_name"),
                            rs.getInt("school_count"),
                            rs.getInt("row_count"),
                            rs.getString("sha256_hex"),
                            rs.getLong("byte_size"),
                            rs.getString("status"),
                            rs.getString("summary"),
                            toInstant(rs.getTimestamp("created_at")));
                })
                .list();
    }

    /** Package-private shared audit writer used by both OneRoster and Clever exporters. */
    static long recordExportRun(
            DataSource ds,
            String exportFormat,
            String triggerSource,
            Long actorUserId,
            int schoolCount,
            int rowCount,
            String sha256Hex,
            long byteSize,
            String status,
            String summary) {
        JdbcClient jdbc = JdbcClient.create(ds);
        jdbc.sql("""
                        INSERT INTO dbo.rostering_export_runs
                            (export_format, trigger_source, actor_user_id, school_count, row_count,
                             sha256_hex, byte_size, status, summary)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(exportFormat, triggerSource, actorUserId, schoolCount, rowCount,
                        sha256Hex, byteSize, status, truncate(summary, 600))
                .update();
        return jdbc.sql("SELECT MAX(id) FROM dbo.rostering_export_runs")
                .query(Long.class)
                .single();
    }

    static byte[] buildZip(Map<String, String> csvFiles) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> entry : csvFiles.entrySet()) {
                ZipEntry ze = new ZipEntry(entry.getKey());
                zos.putNextEntry(ze);
                zos.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to build rostering ZIP bundle.", ex);
        }
        return baos.toByteArray();
    }

    // ---- Collection Loaders -----------------------------------------------------------------------------

    private List<Map<String, Object>> loadAllRecords(
            DataSource ds, OneRosterVersion version, String collection, Set<Long> scope) {
        return switch (collection) {
            case "orgs" -> loadOrgs(ds, scope);
            case "academicSessions" -> loadAcademicSessions(ds, scope);
            case "courses" -> loadCourses(ds, scope);
            case "classes" -> loadClasses(ds, scope);
            case "users" -> loadUsers(ds, version, scope);
            case "enrollments" -> loadEnrollments(ds, scope);
            case "demographics" -> loadDemographics(ds, scope);
            case "categories" -> loadCategories(ds, scope);
            case "lineItems" -> loadLineItems(ds, scope);
            case "results" -> loadResults(ds, scope);
            default -> throw new IllegalArgumentException("Unsupported OneRoster collection: " + collection);
        };
    }

    private List<Map<String, Object>> loadOrgs(DataSource ds, Set<Long> scope) {
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Map<String, Object>> out = new ArrayList<>();

        jdbc.sql("SELECT id, slug, name, updated_at FROM dbo.districts ORDER BY id ASC")
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", "district-" + rs.getLong("id"));
                    m.put("status", "active");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("name", rs.getString("name"));
                    m.put("type", "district");
                    m.put("identifier", rs.getString("slug"));
                    m.put("parent", null);
                    return m;
                })
                .list()
                .forEach(out::add);

        jdbc.sql("""
                        SELECT id, district_id, name, state_school_code, active, updated_at
                        FROM dbo.schools
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", "school-" + schoolId);
                    m.put("status", rs.getBoolean("active") ? "active" : "tobedeleted");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("name", rs.getString("name"));
                    m.put("type", "school");
                    String code = rs.getString("state_school_code");
                    m.put("identifier", code != null && !code.isBlank() ? code : "school-" + schoolId);
                    m.put("parent", guidRef("district-" + rs.getLong("district_id"), "org"));
                    return m;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .forEach(out::add);

        return out;
    }

    private List<Map<String, Object>> loadAcademicSessions(DataSource ds, Set<Long> scope) {
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Map<String, Object>> out = new ArrayList<>();

        Map<Long, String> schoolYearEndYears = new LinkedHashMap<>();

        jdbc.sql("SELECT id, name, starts_on, ends_on, updated_at FROM dbo.school_years ORDER BY id ASC")
                .query((rs, n) -> {
                    long id = rs.getLong("id");
                    Date ends = rs.getDate("ends_on");
                    String syYear = ends != null ? String.valueOf(ends.toLocalDate().getYear()) : "";
                    schoolYearEndYears.put(id, syYear);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", "sy-" + id);
                    m.put("status", "active");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("title", rs.getString("name"));
                    m.put("type", "schoolYear");
                    m.put("startDate", isoDate(rs.getDate("starts_on")));
                    m.put("endDate", isoDate(ends));
                    m.put("schoolYear", syYear);
                    m.put("parent", null);
                    return m;
                })
                .list()
                .forEach(out::add);

        jdbc.sql("""
                        SELECT id, school_year_id, school_id, name, term_kind, starts_on, ends_on, updated_at
                        FROM dbo.terms
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    long schoolIdVal = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : schoolIdVal;
                    if (!scope.isEmpty() && schoolId != null && !scope.contains(schoolId)) {
                        return null;
                    }
                    long syId = rs.getLong("school_year_id");
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", "term-" + rs.getLong("id"));
                    m.put("status", "active");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("title", rs.getString("name"));
                    m.put("type", mapTermKind(rs.getString("term_kind")));
                    m.put("startDate", isoDate(rs.getDate("starts_on")));
                    m.put("endDate", isoDate(rs.getDate("ends_on")));
                    m.put("schoolYear", schoolYearEndYears.getOrDefault(syId, ""));
                    m.put("parent", guidRef("sy-" + syId, "academicSession"));
                    return m;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .forEach(out::add);

        jdbc.sql("""
                        SELECT id, school_year_id, school_id, term_id, name, starts_on, ends_on, updated_at
                        FROM dbo.grading_periods
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    long schoolIdVal = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : schoolIdVal;
                    if (!scope.isEmpty() && schoolId != null && !scope.contains(schoolId)) {
                        return null;
                    }
                    long syId = rs.getLong("school_year_id");
                    long termVal = rs.getLong("term_id");
                    Long termId = rs.wasNull() ? null : termVal;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", "gp-" + rs.getLong("id"));
                    m.put("status", "active");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("title", rs.getString("name"));
                    m.put("type", "gradingPeriod");
                    m.put("startDate", isoDate(rs.getDate("starts_on")));
                    m.put("endDate", isoDate(rs.getDate("ends_on")));
                    m.put("schoolYear", schoolYearEndYears.getOrDefault(syId, ""));
                    m.put("parent", guidRef(termId != null ? "term-" + termId : "sy-" + syId, "academicSession"));
                    return m;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .forEach(out::add);

        return out;
    }

    private List<Map<String, Object>> loadCourses(DataSource ds, Set<Long> scope) {
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Long> currentSyId = jdbc.sql(
                        "SELECT TOP 1 id FROM dbo.school_years ORDER BY is_current DESC, id DESC")
                .query(Long.class)
                .optional();

        return jdbc.sql("""
                        SELECT id, district_id, school_id, course_code, title, department, sced_code, active, updated_at
                        FROM dbo.courses
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    long schoolVal = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : schoolVal;
                    if (!scope.isEmpty() && schoolId != null && !scope.contains(schoolId)) {
                        return null;
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", "course-" + rs.getLong("id"));
                    m.put("status", rs.getBoolean("active") ? "active" : "tobedeleted");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("title", rs.getString("title"));
                    m.put("courseCode", rs.getString("course_code"));
                    if (currentSyId.isPresent()) {
                        m.put("schoolYear", guidRef("sy-" + currentSyId.get(), "academicSession"));
                    }
                    m.put("org", guidRef(
                            schoolId != null ? "school-" + schoolId : "district-" + rs.getLong("district_id"),
                            "org"));
                    String dept = rs.getString("department");
                    m.put("subjects", dept != null && !dept.isBlank() ? List.of(dept) : List.of());
                    String sced = rs.getString("sced_code");
                    m.put("subjectCodes", sced != null && !sced.isBlank() ? List.of(sced) : List.of());
                    m.put("grades", List.of());
                    return m;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private List<Map<String, Object>> loadClasses(DataSource ds, Set<Long> scope) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT s.id, s.school_year_id, s.term_id, s.school_id, s.course_id,
                               s.section_number, s.room, s.active, s.updated_at,
                               c.course_code, c.title AS course_title, c.department, c.sced_code,
                               bp.code AS period_code
                        FROM dbo.sections AS s
                        JOIN dbo.courses AS c ON c.id = s.course_id
                        LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                        ORDER BY s.id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    long termVal = rs.getLong("term_id");
                    Long termId = rs.wasNull() ? null : termVal;
                    String sectionNumber = rs.getString("section_number");
                    String courseTitle = rs.getString("course_title");
                    String courseCode = rs.getString("course_code");
                    String periodCode = rs.getString("period_code");

                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", "section-" + rs.getLong("id"));
                    m.put("status", rs.getBoolean("active") ? "active" : "tobedeleted");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("title", courseTitle + " (" + sectionNumber + ")");
                    m.put("classCode", courseCode + "-" + sectionNumber);
                    m.put("classType", "scheduled");
                    m.put("location", nullToEmpty(rs.getString("room")));
                    m.put("grades", List.of());
                    m.put("course", guidRef("course-" + rs.getLong("course_id"), "course"));
                    m.put("school", guidRef("school-" + schoolId, "org"));
                    m.put("terms", List.of(guidRef(
                            termId != null ? "term-" + termId : "sy-" + rs.getLong("school_year_id"),
                            "academicSession")));
                    String dept = rs.getString("department");
                    m.put("subjects", dept != null && !dept.isBlank() ? List.of(dept) : List.of());
                    String sced = rs.getString("sced_code");
                    m.put("subjectCodes", sced != null && !sced.isBlank() ? List.of(sced) : List.of());
                    m.put("periods", periodCode != null && !periodCode.isBlank() ? List.of(periodCode) : List.of());
                    return m;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private List<Map<String, Object>> loadUsers(DataSource ds, OneRosterVersion version, Set<Long> scope) {
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Map<String, Object>> out = new ArrayList<>();

        Long defaultDistrictId = jdbc.sql("SELECT TOP 1 id FROM dbo.districts ORDER BY id ASC")
                .query(Long.class)
                .optional()
                .orElse(1L);

        // Map student -> active guardian sourcedIds (excluding ended or no_contact links)
        Map<Long, List<String>> studentAgents = new LinkedHashMap<>();
        Map<Long, List<String>> guardianStudents = new LinkedHashMap<>();
        Map<Long, Long> guardianPrimarySchool = new LinkedHashMap<>();

        jdbc.sql("""
                        SELECT sg.student_id, sg.guardian_id, sg.flags_json, st.school_id
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.students AS st ON st.id = sg.student_id
                        WHERE sg.ended_at IS NULL
                        ORDER BY sg.student_id ASC, sg.guardian_id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    if (hasNoContactFlag(rs.getString("flags_json"))) {
                        return null;
                    }
                    long sid = rs.getLong("student_id");
                    long gid = rs.getLong("guardian_id");
                    studentAgents.computeIfAbsent(sid, k -> new ArrayList<>()).add("guardian-" + gid);
                    guardianStudents.computeIfAbsent(gid, k -> new ArrayList<>()).add("student-" + sid);
                    guardianPrimarySchool.putIfAbsent(gid, schoolId);
                    return null;
                })
                .list();

        // 1. Students
        jdbc.sql("""
                        SELECT id, school_id, sis_id, state_student_id, first_name, middle_name,
                               last_name, preferred_first_name, grade_level, status, updated_at
                        FROM dbo.students
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    long studentId = rs.getLong("id");
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    boolean active = "active".equalsIgnoreCase(rs.getString("status"));
                    String sisId = rs.getString("sis_id");
                    String stateId = rs.getString("state_student_id");
                    String identifier = stateId != null && !stateId.isBlank() ? stateId : sisId;
                    String orgSourcedId = "school-" + schoolId;
                    String grade = rs.getString("grade_level");
                    List<String> agentIds = studentAgents.getOrDefault(studentId, List.of());

                    return buildUserObject(
                            version,
                            "student-" + studentId,
                            active,
                            rs.getTimestamp("updated_at"),
                            sisId,
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("middle_name"),
                            rs.getString("preferred_first_name"),
                            identifier,
                            "",
                            "",
                            "student",
                            List.of(orgSourcedId),
                            orgSourcedId,
                            grade != null && !grade.isBlank() ? List.of(grade) : List.of(),
                            agentIds);
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .forEach(out::add);

        // 2. Staff / Teachers from dbo.users (excluding guardian portal accounts)
        Map<Long, Set<Long>> userSchools = new LinkedHashMap<>();
        Map<Long, String> userRoleKind = new LinkedHashMap<>();

        jdbc.sql("""
                        SELECT st.user_id, sec.school_id
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS sec ON sec.id = st.section_id
                        WHERE st.active = 1
                        """)
                .query((rs, n) -> {
                    long uid = rs.getLong("user_id");
                    long sid = rs.getLong("school_id");
                    if (scope.isEmpty() || scope.contains(sid)) {
                        userSchools.computeIfAbsent(uid, k -> new LinkedHashSet<>()).add(sid);
                        userRoleKind.put(uid, "teacher");
                    }
                    return null;
                })
                .list();

        jdbc.sql("""
                        SELECT ura.user_id, ura.school_id, r.role_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        WHERE ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        """)
                .query((rs, n) -> {
                    long uid = rs.getLong("user_id");
                    long sidVal = rs.getLong("school_id");
                    Long sid = rs.wasNull() ? null : sidVal;
                    String roleKey = rs.getString("role_key");
                    if (sid != null && (scope.isEmpty() || scope.contains(sid))) {
                        userSchools.computeIfAbsent(uid, k -> new LinkedHashSet<>()).add(sid);
                    }
                    userRoleKind.putIfAbsent(uid, mapUserRoleToOneRoster(roleKey));
                    return null;
                })
                .list();

        jdbc.sql("""
                        SELECT u.id, u.email, u.display_name, u.status, u.state_staff_id, u.updated_at
                        FROM dbo.users AS u
                        WHERE NOT EXISTS (SELECT 1 FROM dbo.guardians AS g WHERE g.user_id = u.id)
                        ORDER BY u.id ASC
                        """)
                .query((rs, n) -> {
                    long uid = rs.getLong("id");
                    Set<Long> schools = userSchools.getOrDefault(uid, Set.of());
                    if (!scope.isEmpty() && schools.isEmpty() && !userRoleKind.containsKey(uid)) {
                        return null;
                    }
                    String[] nameParts = splitDisplayName(rs.getString("display_name"));
                    boolean active = "active".equalsIgnoreCase(rs.getString("status"));
                    String email = nullToEmpty(rs.getString("email"));
                    String stateStaffId = rs.getString("state_staff_id");
                    String identifier = stateStaffId != null && !stateStaffId.isBlank() ? stateStaffId : "user-" + uid;
                    String roleName = userRoleKind.getOrDefault(uid, "teacher");
                    List<String> orgIds = schools.isEmpty()
                            ? List.of("district-" + defaultDistrictId)
                            : schools.stream().map(sid -> "school-" + sid).toList();

                    return buildUserObject(
                            version,
                            "user-" + uid,
                            active,
                            rs.getTimestamp("updated_at"),
                            email,
                            nameParts[0],
                            nameParts[1],
                            "",
                            null,
                            identifier,
                            email,
                            "",
                            roleName,
                            orgIds,
                            orgIds.getFirst(),
                            List.of(),
                            List.of());
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .forEach(out::add);

        // 3. Guardians with at least one open non-no_contact link to an in-scope student
        if (!guardianStudents.isEmpty()) {
            jdbc.sql("""
                            SELECT id, first_name, last_name, email, phone_mobile, phone_home, phone_work, updated_at
                            FROM dbo.guardians
                            ORDER BY id ASC
                            """)
                    .query((rs, n) -> {
                        long gid = rs.getLong("id");
                        List<String> linkedStudents = guardianStudents.get(gid);
                        if (linkedStudents == null || linkedStudents.isEmpty()) {
                            return null;
                        }
                        String email = nullToEmpty(rs.getString("email"));
                        String phone = firstNonBlank(
                                rs.getString("phone_mobile"),
                                rs.getString("phone_home"),
                                rs.getString("phone_work"));
                        Long schoolId = guardianPrimarySchool.get(gid);
                        String orgSourcedId = schoolId != null ? "school-" + schoolId : "district-" + defaultDistrictId;

                        return buildUserObject(
                                version,
                                "guardian-" + gid,
                                true,
                                rs.getTimestamp("updated_at"),
                                email.isEmpty() ? "guardian-" + gid : email,
                                nullToEmpty(rs.getString("first_name")),
                                nullToEmpty(rs.getString("last_name")),
                                "",
                                null,
                                "guardian-" + gid,
                                email,
                                phone,
                                "guardian",
                                List.of(orgSourcedId),
                                orgSourcedId,
                                List.of(),
                                linkedStudents);
                    })
                    .list()
                    .stream()
                    .filter(Objects::nonNull)
                    .forEach(out::add);
        }

        return out;
    }

    private static Map<String, Object> buildUserObject(
            OneRosterVersion version,
            String sourcedId,
            boolean active,
            Timestamp updatedAt,
            String username,
            String givenName,
            String familyName,
            String middleName,
            String preferredFirstName,
            String identifier,
            String email,
            String phone,
            String oneRosterRole,
            List<String> orgSourcedIds,
            String primaryOrgSourcedId,
            List<String> grades,
            List<String> agentSourcedIds) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sourcedId", sourcedId);
        m.put("status", active ? "active" : "tobedeleted");
        m.put("dateLastModified", isoTimestamp(updatedAt));
        m.put("enabledUser", active);
        m.put("username", nullToEmpty(username));
        m.put("userIds", List.of(Map.of("type", "SIS", "identifier", nullToEmpty(identifier))));
        m.put("givenName", nullToEmpty(givenName));
        m.put("familyName", nullToEmpty(familyName));
        m.put("middleName", nullToEmpty(middleName));
        m.put("identifier", nullToEmpty(identifier));
        m.put("email", nullToEmpty(email));
        m.put("sms", "");
        m.put("phone", nullToEmpty(phone));
        m.put("grades", grades);
        m.put("agents", agentSourcedIds.stream().map(id -> guidRef(id, "user")).toList());
        m.put("orgs", orgSourcedIds.stream().map(id -> guidRef(id, "org")).toList());

        if (version == OneRosterVersion.V1P1) {
            // OneRoster 1.1: singular "role" string field
            m.put("role", oneRosterRole);
        } else {
            // OneRoster 1.2: "roles" array + userMasterIdentifier + primaryOrg + preferredFirstName
            List<Map<String, Object>> roles = new ArrayList<>();
            for (int i = 0; i < orgSourcedIds.size(); i++) {
                Map<String, Object> roleObj = new LinkedHashMap<>();
                roleObj.put("roleType", i == 0 ? "primary" : "secondary");
                roleObj.put("role", oneRosterRole);
                roleObj.put("org", guidRef(orgSourcedIds.get(i), "org"));
                roles.add(roleObj);
            }
            m.put("roles", roles);
            m.put("userMasterIdentifier", nullToEmpty(identifier));
            m.put("primaryOrg", guidRef(primaryOrgSourcedId, "org"));
            m.put("preferredFirstName", nullToEmpty(preferredFirstName));
        }
        return m;
    }

    private List<Map<String, Object>> loadEnrollments(DataSource ds, Set<Long> scope) {
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Map<String, Object>> out = new ArrayList<>();

        jdbc.sql("""
                        SELECT ss.id, ss.student_id, ss.section_id, ss.start_date, ss.end_date,
                               ss.status, ss.updated_at, sec.school_id
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id
                        ORDER BY ss.id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", "enr-s-" + rs.getLong("id"));
                    m.put("status", "active".equalsIgnoreCase(rs.getString("status")) ? "active" : "tobedeleted");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("role", "student");
                    m.put("primary", true);
                    m.put("user", guidRef("student-" + rs.getLong("student_id"), "user"));
                    m.put("class", guidRef("section-" + rs.getLong("section_id"), "class"));
                    m.put("school", guidRef("school-" + schoolId, "org"));
                    m.put("beginDate", isoDate(rs.getDate("start_date")));
                    m.put("endDate", isoDate(rs.getDate("end_date")));
                    return m;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .forEach(out::add);

        jdbc.sql("""
                        SELECT st.id, st.user_id, st.section_id, st.teacher_role, st.starts_on,
                               st.ends_on, st.active, st.updated_at, sec.school_id
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS sec ON sec.id = st.section_id
                        ORDER BY st.id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", "enr-t-" + rs.getLong("id"));
                    m.put("status", rs.getBoolean("active") ? "active" : "tobedeleted");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("role", "teacher");
                    m.put("primary", "primary".equalsIgnoreCase(rs.getString("teacher_role")));
                    m.put("user", guidRef("user-" + rs.getLong("user_id"), "user"));
                    m.put("class", guidRef("section-" + rs.getLong("section_id"), "class"));
                    m.put("school", guidRef("school-" + schoolId, "org"));
                    m.put("beginDate", isoDate(rs.getDate("starts_on")));
                    m.put("endDate", isoDate(rs.getDate("ends_on")));
                    return m;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .forEach(out::add);

        return out;
    }

    private List<Map<String, Object>> loadDemographics(DataSource ds, Set<Long> scope) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, school_id, birth_date, gender, status, updated_at
                        FROM dbo.students
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", "student-" + rs.getLong("id"));
                    m.put("status", "active".equalsIgnoreCase(rs.getString("status")) ? "active" : "tobedeleted");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("birthDate", isoDate(rs.getDate("birth_date")));
                    m.put("sex", mapSex(rs.getString("gender")));
                    return m;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private List<Map<String, Object>> loadCategories(DataSource ds, Set<Long> scope) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT ac.id, ac.name, ac.weight_percent, ac.active, ac.updated_at, s.school_id
                        FROM dbo.assignment_categories AS ac
                        JOIN dbo.sections AS s ON s.id = ac.section_id
                        ORDER BY ac.id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", "cat-" + rs.getLong("id"));
                    m.put("status", rs.getBoolean("active") ? "active" : "tobedeleted");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("title", rs.getString("name"));
                    m.put("weight", rs.getBigDecimal("weight_percent"));
                    return m;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private List<Map<String, Object>> loadLineItems(DataSource ds, Set<Long> scope) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT a.id, a.section_id, a.grading_period_id, a.category_id, a.title,
                               a.description, a.points_possible, a.due_date, a.active, a.created_at, a.updated_at,
                               s.school_id,
                               l.sourced_id AS ext_sourced_id, l.result_value_min, l.result_value_max
                        FROM dbo.assignments AS a
                        JOIN dbo.sections AS s ON s.id = a.section_id
                        LEFT JOIN dbo.oneroster_line_item_links AS l ON l.assignment_id = a.id
                        ORDER BY a.id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    long assignmentId = rs.getLong("id");
                    String extSourcedId = rs.getString("ext_sourced_id");
                    long catVal = rs.getLong("category_id");
                    Long categoryId = rs.wasNull() ? null : catVal;
                    BigDecimal minVal = rs.getBigDecimal("result_value_min");
                    BigDecimal maxVal = rs.getBigDecimal("result_value_max");
                    if (minVal == null) {
                        minVal = BigDecimal.ZERO;
                    }
                    if (maxVal == null) {
                        maxVal = rs.getBigDecimal("points_possible");
                    }
                    Timestamp createdAt = rs.getTimestamp("created_at");
                    String assignDate = createdAt == null
                            ? ""
                            : createdAt.toInstant().atZone(ZoneOffset.UTC).toLocalDate().toString();

                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", extSourcedId != null ? extSourcedId : "li-" + assignmentId);
                    m.put("status", rs.getBoolean("active") ? "active" : "tobedeleted");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("title", rs.getString("title"));
                    m.put("description", nullToEmpty(rs.getString("description")));
                    m.put("assignDate", assignDate);
                    m.put("dueDate", isoDate(rs.getDate("due_date")));
                    m.put("class", guidRef("section-" + rs.getLong("section_id"), "class"));
                    m.put("category", categoryId != null ? guidRef("cat-" + categoryId, "category") : null);
                    m.put("gradingPeriod", guidRef("gp-" + rs.getLong("grading_period_id"), "academicSession"));
                    m.put("resultValueMin", minVal);
                    m.put("resultValueMax", maxVal);
                    return m;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private List<Map<String, Object>> loadResults(DataSource ds, Set<Long> scope) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT gs.id, gs.assignment_id, gs.student_id, gs.raw_score, gs.status_code,
                               gs.comment, gs.recorded_at, gs.updated_at,
                               s.school_id,
                               l.sourced_id AS ext_sourced_id
                        FROM dbo.gradebook_scores AS gs
                        JOIN dbo.assignments AS a ON a.id = gs.assignment_id
                        JOIN dbo.sections AS s ON s.id = a.section_id
                        LEFT JOIN dbo.oneroster_line_item_links AS l ON l.assignment_id = a.id
                        ORDER BY gs.id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    String extSourcedId = rs.getString("ext_sourced_id");
                    String lineItemSourcedId = extSourcedId != null ? extSourcedId : "li-" + rs.getLong("assignment_id");

                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sourcedId", "res-" + rs.getLong("id"));
                    m.put("status", "active");
                    m.put("dateLastModified", isoTimestamp(rs.getTimestamp("updated_at")));
                    m.put("lineItem", guidRef(lineItemSourcedId, "lineItem"));
                    m.put("student", guidRef("student-" + rs.getLong("student_id"), "user"));
                    m.put("scoreStatus", mapScoreStatusToOneRoster(rs.getString("status_code")));
                    m.put("score", rs.getBigDecimal("raw_score"));
                    m.put("scoreDate", isoTimestamp(rs.getTimestamp("recorded_at")));
                    m.put("comment", nullToEmpty(rs.getString("comment")));
                    return m;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    // ---- CSV Builders (Formula-Safe RFC-4180) -----------------------------------------------------------

    private static String buildManifestCsv(OneRosterVersion version) {
        List<String> cols = List.of("propertyName", "value");
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(Map.of("propertyName", "manifest.version", "value", "1.0"));
        rows.add(Map.of("propertyName", "oneroster.version", "value", version.versionNumber()));
        rows.add(Map.of("propertyName", "file.academicSessions", "value", "bulk"));
        rows.add(Map.of("propertyName", "file.classes", "value", "bulk"));
        rows.add(Map.of("propertyName", "file.courses", "value", "bulk"));
        rows.add(Map.of("propertyName", "file.demographics", "value", "bulk"));
        rows.add(Map.of("propertyName", "file.enrollments", "value", "bulk"));
        rows.add(Map.of("propertyName", "file.orgs", "value", "bulk"));
        if (version == OneRosterVersion.V1P2) {
            rows.add(Map.of("propertyName", "file.roles", "value", "bulk"));
        }
        rows.add(Map.of("propertyName", "file.users", "value", "bulk"));
        rows.add(Map.of("propertyName", "source.systemName", "value", "Hydrogen SIS"));
        rows.add(Map.of("propertyName", "source.systemCode", "value", "hydrogen-sis"));
        return CSV.export(cols, rows);
    }

    private static String buildOrgsCsv(List<Map<String, Object>> orgs) {
        List<String> cols = List.of(
                "sourcedId", "status", "dateLastModified", "name", "type", "identifier", "parentSourcedId");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> o : orgs) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("sourcedId", o.get("sourcedId"));
            r.put("status", o.get("status"));
            r.put("dateLastModified", o.get("dateLastModified"));
            r.put("name", o.get("name"));
            r.put("type", o.get("type"));
            r.put("identifier", o.get("identifier"));
            r.put("parentSourcedId", extractRefId(o.get("parent")));
            rows.add(r);
        }
        return CSV.export(cols, rows);
    }

    private static String buildAcademicSessionsCsv(List<Map<String, Object>> sessions) {
        List<String> cols = List.of(
                "sourcedId", "status", "dateLastModified", "title", "type",
                "startDate", "endDate", "parentSourcedId", "schoolYear");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> s : sessions) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("sourcedId", s.get("sourcedId"));
            r.put("status", s.get("status"));
            r.put("dateLastModified", s.get("dateLastModified"));
            r.put("title", s.get("title"));
            r.put("type", s.get("type"));
            r.put("startDate", s.get("startDate"));
            r.put("endDate", s.get("endDate"));
            r.put("parentSourcedId", extractRefId(s.get("parent")));
            r.put("schoolYear", s.get("schoolYear"));
            rows.add(r);
        }
        return CSV.export(cols, rows);
    }

    private static String buildCoursesCsv(List<Map<String, Object>> courses) {
        List<String> cols = List.of(
                "sourcedId", "status", "dateLastModified", "schoolYearSourcedId",
                "title", "courseCode", "grades", "orgSourcedId", "subjects", "subjectCodes");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> c : courses) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("sourcedId", c.get("sourcedId"));
            r.put("status", c.get("status"));
            r.put("dateLastModified", c.get("dateLastModified"));
            r.put("schoolYearSourcedId", extractRefId(c.get("schoolYear")));
            r.put("title", c.get("title"));
            r.put("courseCode", c.get("courseCode"));
            r.put("grades", joinStrings(c.get("grades")));
            r.put("orgSourcedId", extractRefId(c.get("org")));
            r.put("subjects", joinStrings(c.get("subjects")));
            r.put("subjectCodes", joinStrings(c.get("subjectCodes")));
            rows.add(r);
        }
        return CSV.export(cols, rows);
    }

    private static String buildClassesCsv(List<Map<String, Object>> classes) {
        List<String> cols = List.of(
                "sourcedId", "status", "dateLastModified", "title", "grades", "courseSourcedId",
                "classCode", "classType", "location", "schoolSourcedId", "termSourcedIds",
                "subjects", "subjectCodes", "periods");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> cl : classes) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("sourcedId", cl.get("sourcedId"));
            r.put("status", cl.get("status"));
            r.put("dateLastModified", cl.get("dateLastModified"));
            r.put("title", cl.get("title"));
            r.put("grades", joinStrings(cl.get("grades")));
            r.put("courseSourcedId", extractRefId(cl.get("course")));
            r.put("classCode", cl.get("classCode"));
            r.put("classType", cl.get("classType"));
            r.put("location", cl.get("location"));
            r.put("schoolSourcedId", extractRefId(cl.get("school")));
            r.put("termSourcedIds", joinRefIds(cl.get("terms")));
            r.put("subjects", joinStrings(cl.get("subjects")));
            r.put("subjectCodes", joinStrings(cl.get("subjectCodes")));
            r.put("periods", joinStrings(cl.get("periods")));
            rows.add(r);
        }
        return CSV.export(cols, rows);
    }

    private static String buildUsers11Csv(List<Map<String, Object>> users) {
        List<String> cols = List.of(
                "sourcedId", "status", "dateLastModified", "enabledUser", "orgSourcedIds",
                "role", "username", "userIds", "givenName", "familyName", "middleName",
                "identifier", "email", "sms", "phone", "agentSourcedIds", "grades", "password");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> u : users) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("sourcedId", u.get("sourcedId"));
            r.put("status", u.get("status"));
            r.put("dateLastModified", u.get("dateLastModified"));
            r.put("enabledUser", u.get("enabledUser"));
            r.put("orgSourcedIds", joinRefIds(u.get("orgs")));
            r.put("role", u.get("role"));
            r.put("username", u.get("username"));
            r.put("userIds", "{SIS:" + nullToEmpty(String.valueOf(u.get("identifier"))) + "}");
            r.put("givenName", u.get("givenName"));
            r.put("familyName", u.get("familyName"));
            r.put("middleName", u.get("middleName"));
            r.put("identifier", u.get("identifier"));
            r.put("email", u.get("email"));
            r.put("sms", u.get("sms"));
            r.put("phone", u.get("phone"));
            r.put("agentSourcedIds", joinRefIds(u.get("agents")));
            r.put("grades", joinStrings(u.get("grades")));
            r.put("password", "");
            rows.add(r);
        }
        return CSV.export(cols, rows);
    }

    private static String buildUsers12Csv(List<Map<String, Object>> users) {
        List<String> cols = List.of(
                "sourcedId", "status", "dateLastModified", "enabledUser", "username", "userIds",
                "givenName", "familyName", "middleName", "identifier", "email", "sms", "phone",
                "agentSourcedIds", "grades", "password", "userMasterIdentifier",
                "preferredFirstName", "preferredMiddleName", "preferredLastName", "pronouns",
                "primaryOrgSourcedId");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> u : users) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("sourcedId", u.get("sourcedId"));
            r.put("status", u.get("status"));
            r.put("dateLastModified", u.get("dateLastModified"));
            r.put("enabledUser", u.get("enabledUser"));
            r.put("username", u.get("username"));
            r.put("userIds", "{SIS:" + nullToEmpty(String.valueOf(u.get("identifier"))) + "}");
            r.put("givenName", u.get("givenName"));
            r.put("familyName", u.get("familyName"));
            r.put("middleName", u.get("middleName"));
            r.put("identifier", u.get("identifier"));
            r.put("email", u.get("email"));
            r.put("sms", u.get("sms"));
            r.put("phone", u.get("phone"));
            r.put("agentSourcedIds", joinRefIds(u.get("agents")));
            r.put("grades", joinStrings(u.get("grades")));
            r.put("password", "");
            r.put("userMasterIdentifier", u.get("userMasterIdentifier"));
            r.put("preferredFirstName", u.get("preferredFirstName"));
            r.put("preferredMiddleName", "");
            r.put("preferredLastName", "");
            r.put("pronouns", "");
            r.put("primaryOrgSourcedId", extractRefId(u.get("primaryOrg")));
            rows.add(r);
        }
        return CSV.export(cols, rows);
    }

    @SuppressWarnings("unchecked")
    private static String buildRoles12Csv(List<Map<String, Object>> users) {
        List<String> cols = List.of(
                "sourcedId", "status", "dateLastModified", "userSourcedId",
                "roleType", "role", "beginDate", "endDate", "orgSourcedId", "userProfileSourcedId");
        List<Map<String, Object>> rows = new ArrayList<>();
        int seq = 0;
        for (Map<String, Object> u : users) {
            Object rolesObj = u.get("roles");
            if (!(rolesObj instanceof List<?> rolesList)) {
                continue;
            }
            for (Object item : rolesList) {
                if (!(item instanceof Map<?, ?> roleMap)) {
                    continue;
                }
                seq++;
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("sourcedId", "role-" + seq + "-" + u.get("sourcedId"));
                r.put("status", u.get("status"));
                r.put("dateLastModified", u.get("dateLastModified"));
                r.put("userSourcedId", u.get("sourcedId"));
                r.put("roleType", roleMap.get("roleType"));
                r.put("role", roleMap.get("role"));
                r.put("beginDate", "");
                r.put("endDate", "");
                r.put("orgSourcedId", extractRefId(((Map<String, Object>) roleMap).get("org")));
                r.put("userProfileSourcedId", "");
                rows.add(r);
            }
        }
        return CSV.export(cols, rows);
    }

    private static String buildEnrollmentsCsv(List<Map<String, Object>> enrollments) {
        List<String> cols = List.of(
                "sourcedId", "status", "dateLastModified", "classSourcedId",
                "schoolSourcedId", "userSourcedId", "role", "primary", "beginDate", "endDate");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> e : enrollments) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("sourcedId", e.get("sourcedId"));
            r.put("status", e.get("status"));
            r.put("dateLastModified", e.get("dateLastModified"));
            r.put("classSourcedId", extractRefId(e.get("class")));
            r.put("schoolSourcedId", extractRefId(e.get("school")));
            r.put("userSourcedId", extractRefId(e.get("user")));
            r.put("role", e.get("role"));
            r.put("primary", e.get("primary"));
            r.put("beginDate", e.get("beginDate"));
            r.put("endDate", e.get("endDate"));
            rows.add(r);
        }
        return CSV.export(cols, rows);
    }

    private static String buildDemographicsCsv(List<Map<String, Object>> demographics) {
        List<String> cols = List.of(
                "sourcedId", "status", "dateLastModified", "birthDate", "sex",
                "americanIndianOrAlaskaNative", "asian", "blackOrAfricanAmerican",
                "nativeHawaiianOrOtherPacificIslander", "white", "demographicRaceTwoOrMoreRaces",
                "hispanicOrLatinoEthnicity", "countryOfBirthCode", "stateOfBirthAbbreviation",
                "cityOfBirth", "publicSchoolResidenceStatus");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> d : demographics) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("sourcedId", d.get("sourcedId"));
            r.put("status", d.get("status"));
            r.put("dateLastModified", d.get("dateLastModified"));
            r.put("birthDate", d.get("birthDate"));
            r.put("sex", d.get("sex"));
            r.put("americanIndianOrAlaskaNative", "");
            r.put("asian", "");
            r.put("blackOrAfricanAmerican", "");
            r.put("nativeHawaiianOrOtherPacificIslander", "");
            r.put("white", "");
            r.put("demographicRaceTwoOrMoreRaces", "");
            r.put("hispanicOrLatinoEthnicity", "");
            r.put("countryOfBirthCode", "");
            r.put("stateOfBirthAbbreviation", "");
            r.put("cityOfBirth", "");
            r.put("publicSchoolResidenceStatus", "");
            rows.add(r);
        }
        return CSV.export(cols, rows);
    }

    // ---- Shared Mapping Helpers -------------------------------------------------------------------------

    static Map<String, Object> guidRef(String sourcedId, String type) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("sourcedId", sourcedId);
        ref.put("type", type);
        return ref;
    }

    static String mapScoreStatusToOneRoster(String statusCode) {
        if (statusCode == null) {
            return "not submitted";
        }
        return switch (statusCode.trim().toLowerCase(Locale.ROOT)) {
            case "scored" -> "fully graded";
            case "exempt" -> "exempt";
            case "missing" -> "not submitted";
            case "incomplete" -> "partially graded";
            case "late" -> "submitted";
            default -> "fully graded";
        };
    }

    static boolean hasNoContactFlag(String flagsJson) {
        if (flagsJson == null || flagsJson.isBlank()) {
            return false;
        }
        try {
            JsonNode node = JSON.readTree(flagsJson);
            if (node != null && node.isArray()) {
                for (JsonNode item : node) {
                    if (item.isString() && "no_contact".equalsIgnoreCase(item.asString().trim())) {
                        return true;
                    }
                }
            }
        } catch (RuntimeException ex) {
            return flagsJson.toLowerCase(Locale.ROOT).contains("no_contact");
        }
        return false;
    }

    static String[] splitDisplayName(String displayName) {
        String clean = displayName == null ? "" : displayName.trim();
        if (clean.isEmpty()) {
            return new String[] {"", ""};
        }
        int idx = clean.indexOf(' ');
        if (idx < 0) {
            return new String[] {clean, clean};
        }
        return new String[] {clean.substring(0, idx).trim(), clean.substring(idx + 1).trim()};
    }

    private static String mapTermKind(String termKind) {
        if (termKind == null) {
            return "term";
        }
        return switch (termKind.trim().toLowerCase(Locale.ROOT)) {
            case "year" -> "schoolYear";
            case "semester" -> "semester";
            case "quarter", "trimester" -> "gradingPeriod";
            default -> "term";
        };
    }

    private static String mapUserRoleToOneRoster(String roleKey) {
        if (roleKey == null) {
            return "teacher";
        }
        return switch (roleKey.trim().toLowerCase(Locale.ROOT)) {
            case "district_admin", "school_admin", "registrar", "it_technician" -> "administrator";
            case "teacher", "counselor", "sped_case_manager" -> "teacher";
            default -> "aide";
        };
    }

    private static String mapSex(String gender) {
        if (gender == null || gender.isBlank()) {
            return "";
        }
        String g = gender.trim().toLowerCase(Locale.ROOT);
        if (g.equals("m") || g.equals("male")) {
            return "male";
        }
        if (g.equals("f") || g.equals("female")) {
            return "female";
        }
        return "other";
    }

    private static String normalizeStatusFilter(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String s = status.trim().toLowerCase(Locale.ROOT);
        if (!"active".equals(s) && !"tobedeleted".equals(s)) {
            throw new IllegalArgumentException("status filter must be 'active' or 'tobedeleted'.");
        }
        return s;
    }

    private static String extractRefId(Object refObj) {
        if (refObj instanceof Map<?, ?> map) {
            Object sid = map.get("sourcedId");
            return sid == null ? "" : sid.toString();
        }
        return "";
    }

    private static String joinRefIds(Object listObj) {
        if (!(listObj instanceof Collection<?> col) || col.isEmpty()) {
            return "";
        }
        List<String> ids = new ArrayList<>();
        for (Object item : col) {
            String sid = extractRefId(item);
            if (!sid.isEmpty()) {
                ids.add(sid);
            }
        }
        return String.join(",", ids);
    }

    private static String joinStrings(Object listObj) {
        if (!(listObj instanceof Collection<?> col) || col.isEmpty()) {
            return "";
        }
        List<String> items = new ArrayList<>();
        for (Object item : col) {
            if (item != null && !item.toString().isBlank()) {
                items.add(item.toString());
            }
        }
        return String.join(",", items);
    }

    static String isoTimestamp(Timestamp ts) {
        return ts == null ? "" : ISO_UTC.format(ts.toInstant());
    }

    static String isoDate(Date d) {
        return d == null ? "" : d.toLocalDate().toString();
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
