package org.hydrogen.domain.rostering;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
 * Generates Clever Standard 5-File (+ {@code contacts.csv}) rostering ZIP bundles
 * ({@code schools.csv}, {@code students.csv}, {@code teachers.csv}, {@code sections.csv},
 * {@code enrollments.csv}, {@code contacts.csv}) with RFC-4180 spreadsheet formula-injection
 * neutralization.
 *
 * <p>Safety invariant: {@code contacts.csv} excludes ended guardian links ({@code ended_at IS NULL})
 * and any guardian link carrying a {@code no_contact} custody/safety flag.
 */
@Service
public class CleverExportService {

    public static final String EXPORT_FORMAT = "clever_5_file";

    private static final DataWorkspaceCsvExporter CSV = new DataWorkspaceCsvExporter();

    /**
     * Generates a Clever 5-file + {@code contacts.csv} ZIP bundle, computes its SHA-256 digest,
     * and appends an audit row to {@code dbo.rostering_export_runs}.
     */
    public ExportBundleResult exportCleverZip(
            DataSource ds, Long actorUserId, String triggerSource, Set<Long> schoolScopeIds) {
        Objects.requireNonNull(ds, "ds");
        Set<Long> scope = schoolScopeIds == null ? Set.of() : schoolScopeIds;
        String cleanTrigger = "scheduled".equalsIgnoreCase(triggerSource) ? "scheduled" : "manual";
        JdbcClient jdbc = JdbcClient.create(ds);

        List<Map<String, Object>> schools = loadSchools(jdbc, scope);
        List<Map<String, Object>> students = loadStudents(jdbc, scope);
        List<Map<String, Object>> teachers = loadTeachers(jdbc, scope);
        List<Map<String, Object>> sections = loadSections(jdbc, scope);
        List<Map<String, Object>> enrollments = loadEnrollments(jdbc, scope);
        List<Map<String, Object>> contacts = loadContacts(jdbc, scope);

        Map<String, String> files = new LinkedHashMap<>();
        files.put("schools.csv", CSV.export(List.of(
                "School_id", "School_name", "School_number", "State_id",
                "Low_grade", "High_grade", "Principal", "Principal_email",
                "School_address", "School_city", "School_state", "School_zip", "School_phone"), schools));
        files.put("students.csv", CSV.export(List.of(
                "School_id", "Student_id", "Student_number", "State_id",
                "Last_name", "Middle_name", "First_name", "Grade", "Gender",
                "Graduation_year", "DOB", "Race", "Hispanic_ethnicity", "Home_language",
                "Ell_status", "Frl_status", "IEP_status",
                "Student_street", "Student_city", "Student_state", "Student_zip",
                "Student_email", "Contact_relationship", "Contact_type", "Contact_name",
                "Contact_phone", "Contact_email", "Username", "Password"), students));
        files.put("teachers.csv", CSV.export(List.of(
                "School_id", "Teacher_id", "Teacher_number", "State_teacher_id",
                "Teacher_email", "First_name", "Middle_name", "Last_name",
                "Title", "Username", "Password"), teachers));
        files.put("sections.csv", CSV.export(List.of(
                "School_id", "Section_id", "Teacher_id", "Teacher_2_id", "Teacher_3_id",
                "Name", "Section_number", "Grade", "Course_name", "Course_number",
                "Course_description", "Period", "Subject", "Term_name", "Term_start", "Term_end"), sections));
        files.put("enrollments.csv", CSV.export(List.of(
                "School_id", "Section_id", "Student_id"), enrollments));
        files.put("contacts.csv", CSV.export(List.of(
                "Student_id", "Contact_type", "Contact_name", "Contact_relationship",
                "Contact_phone", "Contact_phone_type", "Contact_email", "Contact_sis_id"), contacts));

        byte[] zipBytes = OneRosterExportService.buildZip(files);
        String sha256Hex = OneRosterOAuthService.sha256Hex(zipBytes);

        int rowCount = schools.size() + students.size() + teachers.size()
                + sections.size() + enrollments.size() + contacts.size();
        String summary = String.format(
                Locale.ROOT,
                "Clever 5-file + contacts bundle (%d schools, %d students, %d teachers, %d sections, %d enrollments, %d contacts).",
                schools.size(), students.size(), teachers.size(), sections.size(), enrollments.size(), contacts.size());

        long runId = OneRosterExportService.recordExportRun(
                ds, EXPORT_FORMAT, cleanTrigger, actorUserId,
                schools.size(), rowCount, sha256Hex, zipBytes.length, "succeeded", summary);

        String dateStamp = LocalDate.now(ZoneOffset.UTC).toString();
        String filename = "hydrogen-clever-5-file-" + dateStamp + ".zip";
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
                    String stateCode = nullToEmpty(rs.getString("state_school_code"));
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("School_id", "school-" + id);
                    r.put("School_name", rs.getString("name"));
                    r.put("School_number", stateCode.isEmpty() ? String.valueOf(id) : stateCode);
                    r.put("State_id", stateCode);
                    r.put("Low_grade", "");
                    r.put("High_grade", "");
                    r.put("Principal", "");
                    r.put("Principal_email", "");
                    r.put("School_address", "");
                    r.put("School_city", "");
                    r.put("School_state", "");
                    r.put("School_zip", "");
                    r.put("School_phone", "");
                    return r;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private static List<Map<String, Object>> loadStudents(JdbcClient jdbc, Set<Long> scope) {
        Map<Long, String[]> addressesByStudent = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT hm.student_id, h.street_line_1, h.city, h.state_code, h.postal_code
                        FROM dbo.household_members AS hm
                        JOIN dbo.households AS h ON h.id = hm.household_id
                        WHERE hm.student_id IS NOT NULL
                        ORDER BY hm.id ASC
                        """)
                .query((rs, n) -> {
                    long sid = rs.getLong("student_id");
                    addressesByStudent.putIfAbsent(sid, new String[] {
                            nullToEmpty(rs.getString("street_line_1")),
                            nullToEmpty(rs.getString("city")),
                            nullToEmpty(rs.getString("state_code")),
                            nullToEmpty(rs.getString("postal_code"))
                    });
                    return null;
                })
                .list();

        return jdbc.sql("""
                        SELECT id, school_id, sis_id, state_student_id, first_name, middle_name,
                               last_name, grade_level, gender, graduation_cohort_year, birth_date
                        FROM dbo.students
                        WHERE status = N'active'
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    long id = rs.getLong("id");
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    String[] addr = addressesByStudent.getOrDefault(id, new String[] {"", "", "", ""});
                    short gradYear = rs.getShort("graduation_cohort_year");
                    String gradYearStr = rs.wasNull() ? "" : String.valueOf(gradYear);
                    String sisId = rs.getString("sis_id");

                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("School_id", "school-" + schoolId);
                    r.put("Student_id", "student-" + id);
                    r.put("Student_number", sisId);
                    r.put("State_id", nullToEmpty(rs.getString("state_student_id")));
                    r.put("Last_name", rs.getString("last_name"));
                    r.put("Middle_name", nullToEmpty(rs.getString("middle_name")));
                    r.put("First_name", rs.getString("first_name"));
                    r.put("Grade", nullToEmpty(rs.getString("grade_level")));
                    r.put("Gender", nullToEmpty(rs.getString("gender")));
                    r.put("Graduation_year", gradYearStr);
                    r.put("DOB", OneRosterExportService.isoDate(rs.getDate("birth_date")));
                    r.put("Race", "");
                    r.put("Hispanic_ethnicity", "");
                    r.put("Home_language", "");
                    r.put("Ell_status", "");
                    r.put("Frl_status", "");
                    r.put("IEP_status", "");
                    r.put("Student_street", addr[0]);
                    r.put("Student_city", addr[1]);
                    r.put("Student_state", addr[2]);
                    r.put("Student_zip", addr[3]);
                    r.put("Student_email", "");
                    r.put("Contact_relationship", "");
                    r.put("Contact_type", "");
                    r.put("Contact_name", "");
                    r.put("Contact_phone", "");
                    r.put("Contact_email", "");
                    r.put("Username", sisId);
                    r.put("Password", "");
                    return r;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private static List<Map<String, Object>> loadTeachers(JdbcClient jdbc, Set<Long> scope) {
        Map<Long, Long> primarySchoolByTeacher = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT st.user_id, sec.school_id
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS sec ON sec.id = st.section_id
                        WHERE st.active = 1
                        ORDER BY st.id ASC
                        """)
                .query((rs, n) -> {
                    long uid = rs.getLong("user_id");
                    long sid = rs.getLong("school_id");
                    if (scope.isEmpty() || scope.contains(sid)) {
                        primarySchoolByTeacher.putIfAbsent(uid, sid);
                    }
                    return null;
                })
                .list();

        jdbc.sql("""
                        SELECT ura.user_id, ura.school_id
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        WHERE ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND r.role_key COLLATE DATABASE_DEFAULT = N'teacher'
                          AND ura.school_id IS NOT NULL
                        ORDER BY ura.id ASC
                        """)
                .query((rs, n) -> {
                    long uid = rs.getLong("user_id");
                    long sid = rs.getLong("school_id");
                    if (scope.isEmpty() || scope.contains(sid)) {
                        primarySchoolByTeacher.putIfAbsent(uid, sid);
                    }
                    return null;
                })
                .list();

        if (primarySchoolByTeacher.isEmpty()) {
            return List.of();
        }

        return jdbc.sql("""
                        SELECT id, email, display_name, state_staff_id
                        FROM dbo.users
                        WHERE status = N'active'
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    long uid = rs.getLong("id");
                    Long schoolId = primarySchoolByTeacher.get(uid);
                    if (schoolId == null) {
                        return null;
                    }
                    String[] name = OneRosterExportService.splitDisplayName(rs.getString("display_name"));
                    String email = nullToEmpty(rs.getString("email"));
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("School_id", "school-" + schoolId);
                    r.put("Teacher_id", "user-" + uid);
                    r.put("Teacher_number", String.valueOf(uid));
                    r.put("State_teacher_id", nullToEmpty(rs.getString("state_staff_id")));
                    r.put("Teacher_email", email);
                    r.put("First_name", name[0]);
                    r.put("Middle_name", "");
                    r.put("Last_name", name[1]);
                    r.put("Title", "Teacher");
                    r.put("Username", email);
                    r.put("Password", "");
                    return r;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private static List<Map<String, Object>> loadSections(JdbcClient jdbc, Set<Long> scope) {
        Map<Long, List<Long>> teachersBySection = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT section_id, user_id
                        FROM dbo.section_teachers
                        WHERE active = 1
                        ORDER BY CASE WHEN teacher_role = N'primary' THEN 0 ELSE 1 END, id ASC
                        """)
                .query((rs, n) -> {
                    teachersBySection.computeIfAbsent(rs.getLong("section_id"), k -> new ArrayList<>())
                            .add(rs.getLong("user_id"));
                    return null;
                })
                .list();

        return jdbc.sql("""
                        SELECT s.id, s.school_id, s.section_number,
                               c.title AS course_title, c.course_code, c.department,
                               bp.code AS period_code,
                               t.name AS term_name, t.starts_on AS term_start, t.ends_on AS term_end
                        FROM dbo.sections AS s
                        JOIN dbo.courses AS c ON c.id = s.course_id
                        LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                        LEFT JOIN dbo.terms AS t ON t.id = s.term_id
                        WHERE s.active = 1
                        ORDER BY s.id ASC
                        """)
                .query((rs, n) -> {
                    long secId = rs.getLong("id");
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    List<Long> tIds = teachersBySection.getOrDefault(secId, List.of());
                    String courseTitle = rs.getString("course_title");
                    String secNum = rs.getString("section_number");

                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("School_id", "school-" + schoolId);
                    r.put("Section_id", "section-" + secId);
                    r.put("Teacher_id", !tIds.isEmpty() ? "user-" + tIds.get(0) : "");
                    r.put("Teacher_2_id", tIds.size() > 1 ? "user-" + tIds.get(1) : "");
                    r.put("Teacher_3_id", tIds.size() > 2 ? "user-" + tIds.get(2) : "");
                    r.put("Name", courseTitle + " (" + secNum + ")");
                    r.put("Section_number", secNum);
                    r.put("Grade", "");
                    r.put("Course_name", courseTitle);
                    r.put("Course_number", rs.getString("course_code"));
                    r.put("Course_description", "");
                    r.put("Period", nullToEmpty(rs.getString("period_code")));
                    r.put("Subject", nullToEmpty(rs.getString("department")));
                    r.put("Term_name", nullToEmpty(rs.getString("term_name")));
                    r.put("Term_start", OneRosterExportService.isoDate(rs.getDate("term_start")));
                    r.put("Term_end", OneRosterExportService.isoDate(rs.getDate("term_end")));
                    return r;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private static List<Map<String, Object>> loadEnrollments(JdbcClient jdbc, Set<Long> scope) {
        return jdbc.sql("""
                        SELECT ss.student_id, ss.section_id, sec.school_id
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id
                        WHERE ss.status = N'active'
                          AND sec.active = 1
                        ORDER BY ss.id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("School_id", "school-" + schoolId);
                    r.put("Section_id", "section-" + rs.getLong("section_id"));
                    r.put("Student_id", "student-" + rs.getLong("student_id"));
                    return r;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private static List<Map<String, Object>> loadContacts(JdbcClient jdbc, Set<Long> scope) {
        return jdbc.sql("""
                        SELECT sg.student_id, sg.guardian_id, sg.relationship, sg.flags_json,
                               st.school_id,
                               g.first_name, g.last_name, g.email,
                               g.phone_mobile, g.phone_home, g.phone_work, g.preferred_phone_kind
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        JOIN dbo.students AS st ON st.id = sg.student_id
                        WHERE sg.ended_at IS NULL
                          AND st.status = N'active'
                          AND NOT EXISTS (
                              SELECT 1
                              FROM OPENJSON(sg.flags_json) AS f
                              WHERE LOWER(LTRIM(RTRIM(CAST(f.[value] AS NVARCHAR(100))))) = N'no_contact'
                          )
                        ORDER BY sg.student_id ASC, sg.guardian_id ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.isEmpty() && !scope.contains(schoolId)) {
                        return null;
                    }
                    // Defense-in-depth Java guard alongside the SQL OPENJSON predicate.
                    if (OneRosterExportService.hasNoContactFlag(rs.getString("flags_json"))) {
                        return null;
                    }
                    String first = nullToEmpty(rs.getString("first_name"));
                    String last = nullToEmpty(rs.getString("last_name"));
                    String fullName = (first + " " + last).trim();
                    String prefKind = nullToEmpty(rs.getString("preferred_phone_kind"));
                    String phone = selectPhone(
                            prefKind,
                            rs.getString("phone_mobile"),
                            rs.getString("phone_home"),
                            rs.getString("phone_work"));

                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("Student_id", "student-" + rs.getLong("student_id"));
                    r.put("Contact_type", "parent/guardian");
                    r.put("Contact_name", fullName);
                    r.put("Contact_relationship", nullToEmpty(rs.getString("relationship")));
                    r.put("Contact_phone", phone);
                    r.put("Contact_phone_type", phone.isEmpty() ? "" : mapPhoneType(prefKind));
                    r.put("Contact_email", nullToEmpty(rs.getString("email")));
                    r.put("Contact_sis_id", "guardian-" + rs.getLong("guardian_id"));
                    return r;
                })
                .list()
                .stream()
                .filter(Objects::nonNull)
                .toList();
    }

    private static String selectPhone(String prefKind, String mobile, String home, String work) {
        String preferred = switch (prefKind.toLowerCase(Locale.ROOT)) {
            case "home" -> home;
            case "work" -> work;
            default -> mobile;
        };
        if (preferred != null && !preferred.isBlank()) {
            return preferred.trim();
        }
        for (String candidate : new String[] {mobile, home, work}) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate.trim();
            }
        }
        return "";
    }

    private static String mapPhoneType(String prefKind) {
        return switch (prefKind.toLowerCase(Locale.ROOT)) {
            case "home" -> "Home";
            case "work" -> "Work";
            default -> "Cell";
        };
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
