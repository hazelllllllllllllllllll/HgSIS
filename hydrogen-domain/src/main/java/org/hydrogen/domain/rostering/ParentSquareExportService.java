package org.hydrogen.domain.rostering;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.dataworkspace.DataWorkspaceCsvExporter;
import org.hydrogen.domain.rostering.RosteringModels.ExportBundleResult;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Generates a ParentSquare-compatible 6-file rostering CSV ZIP bundle
 * ({@code schools.csv}, {@code staff.csv}, {@code students.csv}, {@code guardians.csv},
 * {@code sections.csv}, {@code enrollments.csv}) for districts transitioning off a prior SIS onto our
 * full SIS while finishing out a staggered ParentSquare contract.
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>All CSV values pass through {@link DataWorkspaceCsvExporter} RFC-4180 formula-injection neutralization.</li>
 *   <li>{@code guardians.csv} strictly excludes ended links ({@code ended_at IS NULL}) and any guardian link
 *       whose {@code flags_json} contains {@code no_contact} or is malformed.</li>
 *   <li>Logs every bundle digest to {@code dbo.rostering_export_runs} under {@code export_format = 'parentsquare_csv'}.</li>
 * </ul>
 */
@Service
public class ParentSquareExportService {

    public static final String EXPORT_FORMAT = "parentsquare_csv";

    private static final DataWorkspaceCsvExporter CSV = new DataWorkspaceCsvExporter();

    public ExportBundleResult exportParentSquareZip(
            DataSource ds, Long actorUserId, String triggerSource, Set<Long> schoolScopeIds) {
        Objects.requireNonNull(ds, "ds");
        Set<Long> scope = schoolScopeIds == null ? Set.of() : schoolScopeIds;
        String cleanTrigger = "scheduled".equalsIgnoreCase(triggerSource) ? "scheduled" : "manual";
        JdbcClient jdbc = JdbcClient.create(ds);

        List<Map<String, Object>> schools = loadSchools(jdbc, scope);
        List<Map<String, Object>> staff = loadStaff(jdbc, scope);
        List<Map<String, Object>> students = loadStudents(jdbc, scope);
        List<Map<String, Object>> guardians = loadGuardians(jdbc, scope);
        List<Map<String, Object>> sections = loadSections(jdbc, scope);
        List<Map<String, Object>> enrollments = loadEnrollments(jdbc, scope);

        Map<String, String> files = new LinkedHashMap<>();
        files.put("schools.csv", CSV.export(List.of(
                "school_id", "school_name", "school_code", "state_id"), schools));
        files.put("staff.csv", CSV.export(List.of(
                "school_id", "staff_id", "first_name", "last_name", "email", "title"), staff));
        files.put("students.csv", CSV.export(List.of(
                "school_id", "student_id", "student_number", "first_name", "last_name",
                "grade", "home_language", "email"), students));
        files.put("guardians.csv", CSV.export(List.of(
                "student_id", "guardian_id", "first_name", "last_name", "email",
                "phone_mobile", "phone_home", "preferred_language", "relationship"), guardians));
        files.put("sections.csv", CSV.export(List.of(
                "school_id", "section_id", "course_name", "section_name", "teacher_id", "period"), sections));
        files.put("enrollments.csv", CSV.export(List.of(
                "school_id", "section_id", "student_id"), enrollments));

        byte[] zipBytes = OneRosterExportService.buildZip(files);
        String sha256Hex = OneRosterOAuthService.sha256Hex(zipBytes);

        int rowCount = schools.size() + staff.size() + students.size()
                + guardians.size() + sections.size() + enrollments.size();
        String summary = String.format(
                Locale.ROOT,
                "ParentSquare 6-file crossover bundle (%d schools, %d staff, %d students, %d guardians, %d sections, %d enrollments).",
                schools.size(), staff.size(), students.size(), guardians.size(), sections.size(), enrollments.size());

        long runId = OneRosterExportService.recordExportRun(
                ds, EXPORT_FORMAT, cleanTrigger, actorUserId,
                schools.size(), rowCount, sha256Hex, zipBytes.length, "succeeded", summary);

        String dateStamp = LocalDate.now(ZoneOffset.UTC).toString();
        String filename = "parentsquare-roster-bridge-" + dateStamp + ".zip";
        return new ExportBundleResult(
                runId, EXPORT_FORMAT, filename, zipBytes, sha256Hex,
                schools.size(), rowCount, summary, Instant.now());
    }

    private static List<Map<String, Object>> loadSchools(JdbcClient jdbc, Set<Long> scope) {
        return jdbc.sql("""
                        SELECT id, name, state_school_code
                        FROM dbo.schools
                        WHERE active = 1
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    long id = rs.getLong("id");
                    if (!scope.isEmpty() && !scope.contains(id)) {
                        return null;
                    }
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("school_id", String.valueOf(id));
                    r.put("school_name", nullToEmpty(rs.getString("name")));
                    r.put("school_code", nullToEmpty(rs.getString("state_school_code")));
                    r.put("state_id", nullToEmpty(rs.getString("state_school_code")));
                    return r;
                })
                .list().stream().filter(Objects::nonNull).toList();
    }

    private static List<Map<String, Object>> loadStaff(JdbcClient jdbc, Set<Long> scope) {
        return jdbc.sql("""
                        SELECT DISTINCT u.id, ura.school_id, u.display_name, u.email, r.name AS role_name
                        FROM dbo.users u
                        JOIN dbo.user_role_assignments ura ON ura.user_id = u.id
                             AND ura.active = 1
                             AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        JOIN dbo.roles r ON r.id = ura.role_id
                        WHERE u.status = N'active'
                        ORDER BY u.id ASC
                        """)
                .query((rs, n) -> {
                    long sidObj = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : sidObj;
                    if (!scope.isEmpty() && schoolId != null && !scope.contains(schoolId)) {
                        return null;
                    }
                    String display = nullToEmpty(rs.getString("display_name"));
                    String[] parts = splitName(display);
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("school_id", schoolId == null ? "" : String.valueOf(schoolId));
                    r.put("staff_id", String.valueOf(rs.getLong("id")));
                    r.put("first_name", parts[0]);
                    r.put("last_name", parts[1]);
                    r.put("email", nullToEmpty(rs.getString("email")));
                    r.put("title", nullToEmpty(rs.getString("role_name")));
                    return r;
                })
                .list().stream().filter(Objects::nonNull).toList();
    }

    private static List<Map<String, Object>> loadStudents(JdbcClient jdbc, Set<Long> scope) {
        return jdbc.sql("""
                        SELECT s.id, s.school_id, s.sis_id, s.first_name, s.last_name, s.grade_level
                        FROM dbo.students s
                        WHERE s.status = N'active'
                        ORDER BY s.school_id ASC, s.last_name ASC, s.first_name ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("school_id", String.valueOf(schoolId));
                    r.put("student_id", String.valueOf(rs.getLong("id")));
                    r.put("student_number", nullToEmpty(rs.getString("sis_id")));
                    r.put("first_name", nullToEmpty(rs.getString("first_name")));
                    r.put("last_name", nullToEmpty(rs.getString("last_name")));
                    r.put("grade", nullToEmpty(rs.getString("grade_level")));
                    r.put("home_language", "");
                    r.put("email", "");
                    return r;
                })
                .list().stream().filter(Objects::nonNull).toList();
    }

    private static List<Map<String, Object>> loadGuardians(JdbcClient jdbc, Set<Long> scope) {
        return jdbc.sql("""
                        SELECT DISTINCT sg.student_id, s.school_id, g.id AS guardian_id,
                               g.first_name, g.last_name, g.email, g.phone_mobile, g.phone_home,
                               g.preferred_language, sg.relationship, sg.flags_json, sg.educational_rights
                        FROM dbo.student_guardians sg
                        JOIN dbo.guardians g ON g.id = sg.guardian_id
                        JOIN dbo.students s ON s.id = sg.student_id AND s.status = N'active'
                        WHERE sg.ended_at IS NULL
                          AND (
                              s.birth_date IS NULL
                              OR DATEADD(YEAR, 18, s.birth_date) > CAST(SYSUTCDATETIME() AS DATE)
                              OR EXISTS (
                                  SELECT 1 FROM dbo.student_ferpa_waivers fw
                                  WHERE fw.student_id = s.id
                                    AND fw.guardian_id = g.id
                                    AND fw.revoked_at IS NULL
                                    AND fw.effective_on <= CAST(SYSUTCDATETIME() AS DATE)
                                    AND (fw.expires_on IS NULL OR fw.expires_on >= CAST(SYSUTCDATETIME() AS DATE))
                              )
                          )
                        ORDER BY sg.student_id ASC, g.id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    // Fail-closed custody / no_contact filter
                    String flagsJson = rs.getString("flags_json");
                    if (isNoContactFlagged(flagsJson)) {
                        return null;
                    }
                    Boolean edRights = rs.getObject("educational_rights", Boolean.class);
                    if (Boolean.FALSE.equals(edRights)) {
                        return null;
                    }
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("student_id", String.valueOf(rs.getLong("student_id")));
                    r.put("guardian_id", String.valueOf(rs.getLong("guardian_id")));
                    r.put("first_name", nullToEmpty(rs.getString("first_name")));
                    r.put("last_name", nullToEmpty(rs.getString("last_name")));
                    r.put("email", nullToEmpty(rs.getString("email")));
                    r.put("phone_mobile", nullToEmpty(rs.getString("phone_mobile")));
                    r.put("phone_home", nullToEmpty(rs.getString("phone_home")));
                    r.put("preferred_language", nullToEmpty(rs.getString("preferred_language")));
                    r.put("relationship", nullToEmpty(rs.getString("relationship")));
                    return r;
                })
                .list().stream().filter(Objects::nonNull).toList();
    }

    private static List<Map<String, Object>> loadSections(JdbcClient jdbc, Set<Long> scope) {
        return jdbc.sql("""
                        SELECT sec.id, sec.school_id, c.title AS course_name, sec.section_number,
                               bp.code AS period_label,
                               (SELECT TOP (1) st.user_id FROM dbo.section_teachers st
                                 WHERE st.section_id = sec.id AND st.active = 1
                                 ORDER BY CASE WHEN st.teacher_role = N'primary' THEN 0 ELSE 1 END, st.id ASC) AS teacher_id
                        FROM dbo.sections sec
                        JOIN dbo.courses c ON c.id = sec.course_id
                        LEFT JOIN dbo.bell_periods bp ON bp.id = sec.bell_period_id
                        WHERE sec.active = 1
                        ORDER BY sec.school_id ASC, sec.id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    long tid = rs.getLong("teacher_id");
                    String teacherId = rs.wasNull() ? "" : String.valueOf(tid);
                    String courseName = nullToEmpty(rs.getString("course_name"));
                    String secNum = nullToEmpty(rs.getString("section_number"));
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("school_id", String.valueOf(schoolId));
                    r.put("section_id", String.valueOf(rs.getLong("id")));
                    r.put("course_name", courseName);
                    r.put("section_name", secNum.isEmpty() ? courseName : courseName + " (" + secNum + ")");
                    r.put("teacher_id", teacherId);
                    r.put("period", nullToEmpty(rs.getString("period_label")));
                    return r;
                })
                .list().stream().filter(Objects::nonNull).toList();
    }

    private static List<Map<String, Object>> loadEnrollments(JdbcClient jdbc, Set<Long> scope) {
        return jdbc.sql("""
                        SELECT sec.school_id, ss.section_id, ss.student_id
                        FROM dbo.student_schedules ss
                        JOIN dbo.sections sec ON sec.id = ss.section_id AND sec.active = 1
                        JOIN dbo.students s ON s.id = ss.student_id AND s.status = N'active'
                        WHERE ss.status = N'active'
                        ORDER BY sec.school_id ASC, ss.section_id ASC, ss.student_id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("school_id", String.valueOf(schoolId));
                    r.put("section_id", String.valueOf(rs.getLong("section_id")));
                    r.put("student_id", String.valueOf(rs.getLong("student_id")));
                    return r;
                })
                .list().stream().filter(Objects::nonNull).toList();
    }

    private static boolean isNoContactFlagged(String flagsJson) {
        if (flagsJson == null || flagsJson.isBlank()) {
            return false;
        }
        String lower = flagsJson.trim().toLowerCase(Locale.ROOT);
        if (!lower.startsWith("[") || !lower.endsWith("]")) {
            // Malformed JSON fails closed
            return true;
        }
        return lower.contains("no_contact")
                || lower.contains("custody_restricted")
                || lower.contains("restraining_order");
    }

    private static String[] splitName(String display) {
        if (display == null || display.isBlank()) {
            return new String[] {"", ""};
        }
        String trimmed = display.trim();
        int idx = trimmed.indexOf(' ');
        if (idx < 0) {
            return new String[] {trimmed, ""};
        }
        return new String[] {trimmed.substring(0, idx).trim(), trimmed.substring(idx + 1).trim()};
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s.trim();
    }
}
