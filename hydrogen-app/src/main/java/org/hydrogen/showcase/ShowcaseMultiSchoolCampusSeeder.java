package org.hydrogen.showcase;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Showcase Seeder Part 3D: expands District A into a realistic 9-school, 3-multi-campus district
 * mixing schools on built-in HgLMS ({@code lms_enabled = 1}) and schools running their own external
 * LMS ({@code lms_enabled = 0} — Canvas, Google Classroom, Schoology) with scoped integration links,
 * multi-campus travel buffers, program links, EEM building codes, building staff, 360 additional
 * students ({@code A-4001}..{@code A-4360}), courses, sections, schedules, attendance, gradebook
 * scores, elementary AM/PM lunch rollcall, hall-pass destinations, and lockers.
 *
 * <p>Strictly idempotent and safe to run repeatedly on startup.
 */
public final class ShowcaseMultiSchoolCampusSeeder {

    private static final Logger log = LoggerFactory.getLogger(ShowcaseMultiSchoolCampusSeeder.class);

    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final LocalDate YEAR_START = LocalDate.of(2026, 8, 25);
    private static final int BATCH_SIZE = 200;

    private static final String[] FIRST_NAMES = {
        "Aaliyah", "Aaron", "Abigail", "Adam", "Addison", "Adrian", "Aiden", "Alana", "Alex", "Alexis",
        "Ali", "Alice", "Amara", "Amelia", "Amir", "Ananya", "Andrew", "Anna", "Anthony", "Aria",
        "Ariana", "Asher", "Aubrey", "Audrey", "Austin", "Autumn", "Ava", "Avery", "Beatrice", "Bella",
        "Benjamin", "Brianna", "Brody", "Brooklyn", "Caleb", "Camila", "Camden", "Caroline", "Carter", "Charlotte",
        "Chloe", "Christian", "Claire", "Clara", "Cole", "Colin", "Connor", "Cooper", "Daniel", "David",
        "Delilah", "Devon", "Diego", "Dominic", "Dylan", "Eleanor", "Elena", "Eli", "Elias", "Elijah",
        "Elizabeth", "Ella", "Ellie", "Emilia", "Emily", "Emma", "Ethan", "Eva", "Evan", "Evelyn",
        "Everett", "Ezra", "Faith", "Farah", "Fatima", "Felix", "Finn", "Gabriel", "Gabriella", "Gavin",
        "Genesis", "Georgia", "Gianna", "Grace", "Grayson", "Hailey", "Hannah", "Harper", "Harrison", "Hassan",
        "Hazel", "Henry", "Hudson", "Hunter", "Ian", "Ibrahim", "Isaac", "Isabella", "Isaiah", "Isla"
    };

    private static final String[] LAST_NAMES = {
        "Adams", "Al-Mansoor", "Alexander", "Allen", "Alvarez", "Anderson", "Bailey", "Baker", "Barnes", "Bell",
        "Bennett", "Brooks", "Brown", "Bryant", "Butler", "Campbell", "Carter", "Castillo", "Chavez", "Chen",
        "Clark", "Coleman", "Collins", "Cook", "Cooper", "Cox", "Cruz", "Davis", "Diaz", "Edwards",
        "Ellis", "Evans", "Fisher", "Flores", "Ford", "Foster", "Garcia", "Gomez", "Gonzalez", "Graham",
        "Grant", "Gray", "Green", "Griffin", "Hall", "Hamilton", "Harris", "Hayes", "Henderson", "Hernandez",
        "Hill", "Howard", "Hughes", "Jackson", "James", "Jenkins", "Johnson", "Jones", "Kelly", "Kennedy",
        "Kim", "King", "Lee", "Lewis", "Long", "Lopez", "Martin", "Martinez", "Mason", "Mendoza",
        "Miller", "Mitchell", "Moore", "Morales", "Morgan", "Morris", "Murphy", "Myers", "Nelson", "Nguyen"
    };

    private record SchoolSpec(
            String name,
            String entityType,
            String eemCode,
            String campusName,
            boolean lmsEnabled,
            String trackLabel,
            String attendanceMode,
            boolean lunchCountEnabled,
            String gradeRange,
            String[] grades,
            int targetNewStudents,
            String sisPrefixCode) {}

    private record StaffSpec(
            String email,
            String displayName,
            String firstName,
            String lastName,
            String roleKey,
            String schoolName,
            String jobTitle,
            String room,
            String pic) {}

    private record CourseSpec(
            String schoolName,
            String courseCode,
            String title,
            String department,
            String sectionNumber,
            String room,
            String teacherEmail,
            boolean highSchoolCredit) {}

    private static final List<SchoolSpec> NEW_SCHOOLS = List.of(
            new SchoolSpec(
                    "Maple Ridge Middle School",
                    "lea_school",
                    "04104",
                    "Alder Ridge Educational Park",
                    false,
                    "Own LMS · Canvas",
                    "period",
                    false,
                    "06-08",
                    new String[] {"06", "07", "08"},
                    60,
                    "MRMS"),
            new SchoolSpec(
                    "Alder Ridge Early Middle College",
                    "early_college",
                    "04105",
                    "Alder Ridge Educational Park",
                    true,
                    "HgLMS · Early College",
                    "period",
                    false,
                    "11-12",
                    new String[] {"11", "12"},
                    60,
                    "AREMC"),
            new SchoolSpec(
                    "Oakwood Virtual Academy",
                    "lea_school",
                    "04109",
                    null,
                    true,
                    "HgLMS · Full-Time Virtual 21f",
                    "period",
                    false,
                    "06-12",
                    new String[] {"06", "07", "08", "09", "10", "11", "12"},
                    60,
                    "OVA"),
            new SchoolSpec(
                    "Pinecrest Elementary",
                    "lea_school",
                    "04107",
                    "Westside K-8 Multi-Campus",
                    false,
                    "Own LMS · Google Classroom",
                    "elementary_ampm",
                    true,
                    "K-05",
                    new String[] {"K", "01", "02", "03", "04", "05"},
                    60,
                    "PCES"),
            new SchoolSpec(
                    "Pinecrest Middle Academy",
                    "lea_school",
                    "04108",
                    "Westside K-8 Multi-Campus",
                    false,
                    "Own LMS · Schoology",
                    "period",
                    false,
                    "06-08",
                    new String[] {"06", "07", "08"},
                    60,
                    "PCMA"),
            new SchoolSpec(
                    "Riverbend STEM High School",
                    "lea_school",
                    "04106",
                    "East Career & STEM Campus",
                    false,
                    "Own LMS · Canvas",
                    "period",
                    false,
                    "09-12",
                    new String[] {"09", "10", "11", "12"},
                    60,
                    "RSTEM"));

    private static final List<StaffSpec> NEW_STAFF = List.of(
            new StaffSpec("showcase.mrms.principal@a.test", "Marcus Reed", "Marcus", "Reed",
                    "school_admin", "Maple Ridge Middle School", "Middle School Principal", "100A", "7410401"),
            new StaffSpec("showcase.mrms.ela@a.test", "Hannah Morales", "Hannah", "Morales",
                    "teacher", "Maple Ridge Middle School", "7th/8th Grade ELA Teacher", "204", "7410402"),
            new StaffSpec("showcase.mrms.math@a.test", "David Okafor", "David", "Okafor",
                    "teacher", "Maple Ridge Middle School", "Middle School Math Teacher", "208", "7410403"),
            new StaffSpec("showcase.emc.director@a.test", "Dr. Priya Raman", "Priya", "Raman",
                    "school_admin", "Alder Ridge Early Middle College", "Early College Dean", "EC-101", "7410501"),
            new StaffSpec("showcase.emc.faculty@a.test", "Samuel Lindholm", "Samuel", "Lindholm",
                    "teacher", "Alder Ridge Early Middle College", "Dual-Credit Seminar Instructor", "EC-110", "7410502"),
            new StaffSpec("showcase.ova.principal@a.test", "Claire Novak", "Claire", "Novak",
                    "school_admin", "Oakwood Virtual Academy", "Virtual Academy Principal", "V-100", "7410901"),
            new StaffSpec("showcase.ova.mentor@a.test", "Tariq Al-Sayed", "Tariq", "Al-Sayed",
                    "teacher", "Oakwood Virtual Academy", "21f Virtual Learning Mentor", "V-104", "7410902"),
            new StaffSpec("showcase.pces.principal@a.test", "Rachel Alvarez", "Rachel", "Alvarez",
                    "school_admin", "Pinecrest Elementary", "Elementary Principal", "W-101", "7410701"),
            new StaffSpec("showcase.pces.teacher@a.test", "Megan Kowalski", "Megan", "Kowalski",
                    "teacher", "Pinecrest Elementary", "3rd Grade Lead Teacher", "W-112", "7410702"),
            new StaffSpec("showcase.pcma.principal@a.test", "Devon Washington", "Devon", "Washington",
                    "school_admin", "Pinecrest Middle Academy", "Middle Academy Principal", "W-201", "7410801"),
            new StaffSpec("showcase.pcma.teacher@a.test", "Keiko Takahashi", "Keiko", "Takahashi",
                    "teacher", "Pinecrest Middle Academy", "STEM & Humanities Teacher", "W-214", "7410802"),
            new StaffSpec("showcase.rstem.principal@a.test", "Elena Petrov", "Elena", "Petrov",
                    "school_admin", "Riverbend STEM High School", "STEM High Principal", "S-101", "7410601"),
            new StaffSpec("showcase.rstem.robotics@a.test", "Andre Baptiste", "Andre", "Baptiste",
                    "teacher", "Riverbend STEM High School", "Robotics & Engineering Lead", "S-118", "7410602"),
            new StaffSpec("showcase.rstem.math@a.test", "Sofia Delgado", "Sofia", "Delgado",
                    "teacher", "Riverbend STEM High School", "AP Calculus & Physics Teacher", "S-204", "7410603"));

    private static final List<CourseSpec> NEW_COURSES = List.of(
            // Maple Ridge Middle School (Canvas)
            new CourseSpec("Maple Ridge Middle School", "MS-ELA7", "Middle School English Language Arts", "English", "01", "204", "showcase.mrms.ela@a.test", false),
            new CourseSpec("Maple Ridge Middle School", "MS-MATH7", "Pre-Algebra & Problem Solving", "Mathematics", "01", "208", "showcase.mrms.math@a.test", false),
            new CourseSpec("Maple Ridge Middle School", "MS-SCI7", "Integrated Life & Earth Science", "Science", "01", "210", "showcase.mrms.math@a.test", false),
            new CourseSpec("Maple Ridge Middle School", "MS-SS7", "World Geography & Civics", "Social Studies", "01", "206", "showcase.mrms.ela@a.test", false),
            // Alder Ridge Early Middle College (HgLMS)
            new CourseSpec("Alder Ridge Early Middle College", "EMC-WRIT101", "College Composition I (Dual Credit)", "English", "01", "EC-110", "showcase.emc.faculty@a.test", true),
            new CourseSpec("Alder Ridge Early Middle College", "EMC-STAT201", "Introductory Statistics (Dual Credit)", "Mathematics", "01", "EC-112", "showcase.emc.faculty@a.test", true),
            new CourseSpec("Alder Ridge Early Middle College", "EMC-SEM13", "College Success & Transfer Seminar", "College Readiness", "01", "EC-114", "showcase.emc.director@a.test", true),
            new CourseSpec("Alder Ridge Early Middle College", "EMC-CS110", "Applied Data & Python Computing", "Computer Science", "01", "EC-116", "showcase.emc.faculty@a.test", true),
            // Oakwood Virtual Academy (HgLMS)
            new CourseSpec("Oakwood Virtual Academy", "OVA-ALG1", "Virtual Algebra I (21f)", "Mathematics", "01", "VIRTUAL", "showcase.ova.mentor@a.test", true),
            new CourseSpec("Oakwood Virtual Academy", "OVA-ELA10", "Virtual Literature & Composition", "English", "01", "VIRTUAL", "showcase.ova.mentor@a.test", true),
            new CourseSpec("Oakwood Virtual Academy", "OVA-BIO", "Virtual Biology with Digital Labs", "Science", "01", "VIRTUAL", "showcase.ova.mentor@a.test", true),
            new CourseSpec("Oakwood Virtual Academy", "OVA-CS", "Virtual Web & App Foundations", "Computer Science", "01", "VIRTUAL", "showcase.ova.mentor@a.test", true),
            // Pinecrest Elementary (Google Classroom)
            new CourseSpec("Pinecrest Elementary", "PC-HR-K2", "Pinecrest Lower Elementary Homeroom", "Elementary", "01", "W-108", "showcase.pces.teacher@a.test", false),
            new CourseSpec("Pinecrest Elementary", "PC-HR-35", "Pinecrest Upper Elementary Homeroom", "Elementary", "01", "W-112", "showcase.pces.teacher@a.test", false),
            new CourseSpec("Pinecrest Elementary", "PC-LIT", "Structured Literacy Workshop", "English", "01", "W-114", "showcase.pces.teacher@a.test", false),
            new CourseSpec("Pinecrest Elementary", "PC-STEM", "Elementary Makerspace & Science", "Science", "01", "W-116", "showcase.pces.teacher@a.test", false),
            // Pinecrest Middle Academy (Schoology)
            new CourseSpec("Pinecrest Middle Academy", "PCMA-HUM", "Westside Humanities Seminar", "English", "01", "W-214", "showcase.pcma.teacher@a.test", false),
            new CourseSpec("Pinecrest Middle Academy", "PCMA-MATH", "Connected Mathematics 6-8", "Mathematics", "01", "W-216", "showcase.pcma.teacher@a.test", false),
            new CourseSpec("Pinecrest Middle Academy", "PCMA-LAB", "Design Thinking & Science Lab", "Science", "01", "W-218", "showcase.pcma.teacher@a.test", false),
            new CourseSpec("Pinecrest Middle Academy", "PCMA-ADV", "Advisory & Digital Citizenship", "Advisory", "01", "W-210", "showcase.pcma.principal@a.test", false),
            // Riverbend STEM High School (Canvas)
            new CourseSpec("Riverbend STEM High School", "RSTEM-ROB", "Autonomous Robotics & Mechatronics", "Engineering", "01", "S-118", "showcase.rstem.robotics@a.test", true),
            new CourseSpec("Riverbend STEM High School", "RSTEM-CALC", "AP Calculus AB", "Mathematics", "01", "S-204", "showcase.rstem.math@a.test", true),
            new CourseSpec("Riverbend STEM High School", "RSTEM-PHYS", "AP Physics 1: Mechanics", "Science", "01", "S-206", "showcase.rstem.math@a.test", true),
            new CourseSpec("Riverbend STEM High School", "RSTEM-ENG", "Technical Writing & STEM Seminar", "English", "01", "S-112", "showcase.rstem.robotics@a.test", true));

    private ShowcaseMultiSchoolCampusSeeder() {}

    public static void seed(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient db = JdbcClient.create(ds);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        LocalDate today = LocalDate.now(DISTRICT_ZONE);

        long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();
        long yearId = db.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class).single();
        long adminId = db.sql("SELECT TOP (1) id FROM dbo.users WHERE email = N'admin@a.test'")
                .query(Long.class).optional().orElse(1L);

        // 1. Multi-campus groupings (3 shared campuses)
        Map<String, Long> campusIds = seedCampuses(db, districtId);

        // 2. Upgrade existing 3 schools + create 6 new schools (total 9 schools: 4 HgLMS, 5 external LMS)
        Map<String, Long> schoolIds = seedSchoolsAndCampuses(db, districtId, campusIds);

        // 3. Multi-campus travel buffers, program links & EEM entities
        seedMultiCampusLinksAndEem(db, schoolIds, adminId);

        // 4. Per-school LMS integrations (Canvas connected for Canvas schools; Google Classroom for Elementary; Clever all)
        seedExternalLmsIntegrationScopes(db, schoolIds, adminId, now);

        // 5. Building staff (principals + teachers) for every new school
        Map<String, Long> staffUserIds = seedNewSchoolStaff(db, schoolIds, adminId);

        // 6. Courses & sections at every new school
        Map<Long, List<Long>> sectionsBySchool = seedCoursesAndSections(db, districtId, yearId, schoolIds, staffUserIds);

        // 7. 360 new students (A-4001..A-4360, 60 per new school) + households, guardians, emergency contacts, schedules
        seedNewSchoolStudentsAndAcademics(db, jdbc, yearId, today, now, adminId, schoolIds, sectionsBySchool);

        // 8. Hall pass destinations & lockers at new secondary schools
        seedNewSchoolCampusExtras(db, schoolIds, adminId);

        log.info("ShowcaseMultiSchoolCampusSeeder complete: {} schools across {} shared campuses",
                schoolIds.size(), campusIds.size());
    }

    private static Map<String, Long> seedCampuses(JdbcClient db, long districtId) {
        // Rename default 'Main Campus' -> 'Alder Ridge Educational Park' and 'East Career Wing' -> 'East Career & STEM Campus' if present
        db.sql("""
                        UPDATE dbo.campuses
                           SET name = N'Alder Ridge Educational Park',
                               passing_minutes = 6,
                               tsdl_reporting_mode = N'single_entry_pepe',
                               updated_at = SYSUTCDATETIME()
                         WHERE name = N'Main Campus'
                           AND NOT EXISTS (SELECT 1 FROM dbo.campuses WHERE name = N'Alder Ridge Educational Park')
                        """).update();
        db.sql("""
                        UPDATE dbo.campuses
                           SET name = N'East Career & STEM Campus',
                               passing_minutes = 8,
                               tsdl_reporting_mode = N'multi_entry_facility',
                               updated_at = SYSUTCDATETIME()
                         WHERE name = N'East Career Wing'
                           AND NOT EXISTS (SELECT 1 FROM dbo.campuses WHERE name = N'East Career & STEM Campus')
                        """).update();

        Map<String, Object[]> desiredCampuses = new LinkedHashMap<>();
        desiredCampuses.put("Alder Ridge Educational Park", new Object[] {6, "single_entry_pepe"});
        desiredCampuses.put("East Career & STEM Campus", new Object[] {8, "multi_entry_facility"});
        desiredCampuses.put("Westside K-8 Multi-Campus", new Object[] {5, "single_entry_pepe"});

        Map<String, Long> ids = new LinkedHashMap<>();
        for (var entry : desiredCampuses.entrySet()) {
            String name = entry.getKey();
            int passing = (Integer) entry.getValue()[0];
            String tsdl = (String) entry.getValue()[1];
            Long existing = db.sql("SELECT TOP (1) id FROM dbo.campuses WHERE name = ?")
                    .param(name).query(Long.class).optional().orElse(null);
            if (existing == null) {
                db.sql("""
                                INSERT INTO dbo.campuses (district_id, name, passing_minutes, tsdl_reporting_mode)
                                VALUES (?, ?, ?, ?)
                                """)
                        .params(districtId, name, passing, tsdl).update();
                existing = db.sql("SELECT TOP (1) id FROM dbo.campuses WHERE name = ?")
                        .param(name).query(Long.class).single();
            }
            ids.put(name, existing);
        }
        return ids;
    }

    private static Map<String, Long> seedSchoolsAndCampuses(
            JdbcClient db, long districtId, Map<String, Long> campusIds) {
        Long parkCampus = campusIds.get("Alder Ridge Educational Park");
        Long eastCampus = campusIds.get("East Career & STEM Campus");

        // Upgrade existing 3 schools with EEM codes, campus links, and explicit HgLMS / Own LMS labels
        db.sql("""
                        UPDATE dbo.schools
                           SET campus_id = ?,
                               state_school_code = COALESCE(state_school_code, N'04101'),
                               lms_enabled = 1,
                               track_label = N'HgLMS · Hybrid & AP',
                               updated_at = SYSUTCDATETIME()
                         WHERE name = N'Alder Ridge High School'
                        """).param(parkCampus).update();

        db.sql("""
                        UPDATE dbo.schools
                           SET state_school_code = COALESCE(state_school_code, N'04102'),
                               lms_enabled = 0,
                               track_label = N'Own LMS · Google Classroom',
                               attendance_mode = N'elementary_ampm',
                               lunch_count_enabled = 1,
                               updated_at = SYSUTCDATETIME()
                         WHERE name = N'Cedar Creek Elementary'
                        """).update();

        db.sql("""
                        UPDATE dbo.schools
                           SET campus_id = ?,
                               state_school_code = COALESCE(state_school_code, N'04103'),
                               lms_enabled = 1,
                               track_label = N'HgLMS · CTE & Dual Credit',
                               updated_at = SYSUTCDATETIME()
                         WHERE name = N'Lakeview Career Center'
                        """).param(eastCampus).update();

        for (SchoolSpec s : NEW_SCHOOLS) {
            Long cid = s.campusName() == null ? null : campusIds.get(s.campusName());
            Long existing = db.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ?")
                    .param(s.name()).query(Long.class).optional().orElse(null);
            if (existing == null) {
                db.sql("""
                                INSERT INTO dbo.schools (
                                    district_id, name, campus_id, entity_type, state_school_code,
                                    active, lms_enabled, track_label, attendance_mode, lunch_count_enabled
                                )
                                VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?)
                                """)
                        .params(
                                districtId,
                                s.name(),
                                cid,
                                s.entityType(),
                                s.eemCode(),
                                s.lmsEnabled(),
                                s.trackLabel(),
                                s.attendanceMode(),
                                s.lunchCountEnabled())
                        .update();
            } else {
                db.sql("""
                                UPDATE dbo.schools
                                   SET campus_id = ?,
                                       entity_type = ?,
                                       state_school_code = COALESCE(state_school_code, ?),
                                       lms_enabled = ?,
                                       track_label = ?,
                                       attendance_mode = ?,
                                       lunch_count_enabled = ?,
                                       updated_at = SYSUTCDATETIME()
                                 WHERE id = ?
                                """)
                        .params(
                                cid,
                                s.entityType(),
                                s.eemCode(),
                                s.lmsEnabled(),
                                s.trackLabel(),
                                s.attendanceMode(),
                                s.lunchCountEnabled(),
                                existing)
                        .update();
            }
        }

        Map<String, Long> schoolIds = new LinkedHashMap<>();
        db.sql("SELECT id, name FROM dbo.schools WHERE active = 1 ORDER BY id ASC")
                .query((rs, n) -> Map.entry(rs.getString("name"), rs.getLong("id")))
                .list()
                .forEach(e -> schoolIds.put(e.getKey(), e.getValue()));
        return schoolIds;
    }

    private static void seedMultiCampusLinksAndEem(
            JdbcClient db, Map<String, Long> schoolIds, long adminId) {
        String[][] travelPairs = {
            {"Alder Ridge High School", "Maple Ridge Middle School", "6"},
            {"Alder Ridge High School", "Alder Ridge Early Middle College", "5"},
            {"Maple Ridge Middle School", "Alder Ridge Early Middle College", "6"},
            {"Alder Ridge High School", "Riverbend STEM High School", "12"},
            {"Riverbend STEM High School", "Lakeview Career Center", "5"},
            {"Pinecrest Elementary", "Pinecrest Middle Academy", "5"}
        };
        for (String[] pair : travelPairs) {
            Long a = schoolIds.get(pair[0]);
            Long b = schoolIds.get(pair[1]);
            int mins = Integer.parseInt(pair[2]);
            if (a != null && b != null) {
                insertTravelBuffer(db, a, b, mins);
                insertTravelBuffer(db, b, a, mins);
            }
        }

        insertProgramLink(db, schoolIds.get("Riverbend STEM High School"), schoolIds.get("Lakeview Career Center"),
                "STEM & Career Technical Education", 8, "COOP-EAST-2026");
        insertProgramLink(db, schoolIds.get("Alder Ridge High School"), schoolIds.get("Alder Ridge Early Middle College"),
                "Early Middle College 5th-Year Pathway", 5, "EMC-PARK-2026");
        insertProgramLink(db, schoolIds.get("Maple Ridge Middle School"), schoolIds.get("Oakwood Virtual Academy"),
                "Section 21f Virtual Electives", 0, "V21F-DIST-2026");

        // Ensure EEM entity rows for all new schools
        for (SchoolSpec s : NEW_SCHOOLS) {
            Long sid = schoolIds.get(s.name());
            if (sid == null) {
                continue;
            }
            String eemType = "unique_education_provider".equals(s.entityType()) ? "program" : "school_building";
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.cepi_eem_entities WHERE entity_code = ?)
                                INSERT INTO dbo.cepi_eem_entities (
                                    entity_code, entity_name, entity_type, parent_district_code,
                                    school_id, grade_range, active, updated_by_user_id
                                )
                                VALUES (?, ?, ?, N'81010', ?, ?, 1, ?)
                            """)
                    .params(s.eemCode(), s.eemCode(), s.name(), eemType, sid, s.gradeRange(), adminId)
                    .update();
        }
    }

    private static void insertTravelBuffer(JdbcClient db, long fromId, long toId, int minutes) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.campus_travel_buffers
                            WHERE from_school_id = ? AND to_school_id = ?
                        )
                            INSERT INTO dbo.campus_travel_buffers (from_school_id, to_school_id, travel_minutes)
                            VALUES (?, ?, ?)
                        """)
                .params(fromId, toId, fromId, toId, minutes)
                .update();
    }

    private static void insertProgramLink(
            JdbcClient db, Long sendingId, Long hostId, String programName, int bufferMins, String ref) {
        if (sendingId == null || hostId == null) {
            return;
        }
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.school_program_links
                            WHERE sending_school_id = ? AND host_school_id = ?
                        )
                            INSERT INTO dbo.school_program_links (
                                sending_school_id, host_school_id, program_name,
                                travel_buffer_minutes, cooperative_agreement_ref, active
                            )
                            VALUES (?, ?, ?, ?, ?, 1)
                        """)
                .params(sendingId, hostId, sendingId, hostId, programName, bufferMins, ref)
                .update();
    }

    private static void seedExternalLmsIntegrationScopes(
            JdbcClient db, Map<String, Long> schoolIds, long adminId, Instant now) {
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);

        // Activate Canvas LMS connection in simulator mode for external-LMS schools
        db.sql("""
                        UPDATE dbo.integration_connections
                           SET status = N'connected',
                               endpoint_url = COALESCE(endpoint_url, N'https://alderridge.instructure.com'),
                               config_json = N'{"sisImportFormat":"oneroster_1_2","gradePassback":true,"scopedBuildingsOnly":true}',
                               last_sync_at = ?,
                               last_health_check_at = ?,
                               last_health_ok = 1,
                               last_health_latency_ms = 94,
                               last_health_summary = N'Canvas LMS connected for Maple Ridge Middle School and Riverbend STEM High School.',
                               updated_by_user_id = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE service_key = N'canvas'
                        """)
                .params(nowUtc.minusHours(2), nowUtc.minusMinutes(15), adminId)
                .update();

        Long canvasConnId = db.sql("SELECT TOP (1) id FROM dbo.integration_connections WHERE service_key = N'canvas'")
                .query(Long.class).optional().orElse(null);
        Long googleConnId = db.sql("SELECT TOP (1) id FROM dbo.integration_connections WHERE service_key = N'google'")
                .query(Long.class).optional().orElse(null);
        Long cleverConnId = db.sql("SELECT TOP (1) id FROM dbo.integration_connections WHERE service_key = N'clever'")
                .query(Long.class).optional().orElse(null);

        if (canvasConnId != null) {
            for (var entry : schoolIds.entrySet()) {
                String name = entry.getKey();
                long sid = entry.getValue();
                boolean useCanvas = "Maple Ridge Middle School".equals(name)
                        || "Riverbend STEM High School".equals(name);
                String extCode = "Maple Ridge Middle School".equals(name)
                        ? "CNV-MRMS-04"
                        : ("Riverbend STEM High School".equals(name) ? "CNV-RSTEM-06" : null);
                int linked = useCanvas ? 165 : 0;
                upsertIntegrationScope(db, canvasConnId, sid, useCanvas, extCode, linked, useCanvas ? nowUtc.minusHours(2) : null);
            }
        }

        if (googleConnId != null) {
            for (var entry : schoolIds.entrySet()) {
                String name = entry.getKey();
                long sid = entry.getValue();
                boolean useGoogle = "Cedar Creek Elementary".equals(name)
                        || "Pinecrest Elementary".equals(name);
                String extCode = "Cedar Creek Elementary".equals(name)
                        ? "GCL-CCES-02"
                        : ("Pinecrest Elementary".equals(name) ? "GCL-PCES-07" : null);
                int linked = useGoogle ? 140 : 0;
                upsertIntegrationScope(db, googleConnId, sid, useGoogle, extCode, linked, useGoogle ? nowUtc.minusHours(1) : null);
            }
        }

        if (cleverConnId != null) {
            int idx = 1;
            for (var entry : schoolIds.entrySet()) {
                upsertIntegrationScope(db, cleverConnId, entry.getValue(), true,
                        String.format(Locale.ROOT, "CLV-SCH-%02d", idx++), 85, nowUtc.minusHours(3));
            }
        }
    }

    private static void upsertIntegrationScope(
            JdbcClient db,
            long connectionId,
            long schoolId,
            boolean enabled,
            String externalCode,
            int linkedCount,
            LocalDateTime lastActivity) {
        Long existing = db.sql("""
                        SELECT TOP (1) id FROM dbo.integration_school_scopes
                        WHERE connection_id = ? AND school_id = ?
                        """)
                .params(connectionId, schoolId).query(Long.class).optional().orElse(null);
        if (existing == null) {
            db.sql("""
                            INSERT INTO dbo.integration_school_scopes (
                                connection_id, school_id, enabled, external_school_code,
                                linked_record_count, last_activity_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?)
                            """)
                    .params(connectionId, schoolId, enabled, externalCode, linkedCount, lastActivity)
                    .update();
        } else {
            db.sql("""
                            UPDATE dbo.integration_school_scopes
                               SET enabled = ?,
                                   external_school_code = COALESCE(?, external_school_code),
                                   linked_record_count = CASE WHEN ? > 0 THEN ? ELSE linked_record_count END,
                                   last_activity_at = COALESCE(?, last_activity_at),
                                   updated_at = SYSUTCDATETIME()
                             WHERE id = ?
                            """)
                    .params(enabled, externalCode, linkedCount, linkedCount, lastActivity, existing)
                    .update();
        }
    }

    private static Map<String, Long> seedNewSchoolStaff(
            JdbcClient db, Map<String, Long> schoolIds, long adminId) {
        Map<String, Long> userIds = new LinkedHashMap<>();
        for (StaffSpec st : NEW_STAFF) {
            Long schoolId = schoolIds.get(st.schoolName());
            if (schoolId == null) {
                continue;
            }
            Long uid = db.sql("SELECT TOP (1) id FROM dbo.users WHERE email = ?")
                    .param(st.email()).query(Long.class).optional().orElse(null);
            if (uid == null) {
                db.sql("""
                                INSERT INTO dbo.users (email, display_name, status)
                                VALUES (?, ?, N'active')
                                """)
                        .params(st.email(), st.displayName()).update();
                uid = db.sql("SELECT TOP (1) id FROM dbo.users WHERE email = ?")
                        .param(st.email()).query(Long.class).single();
            }
            userIds.put(st.email(), uid);

            Long roleId = db.sql("SELECT TOP (1) id FROM dbo.roles WHERE role_key = ?")
                    .param(st.roleKey()).query(Long.class).optional().orElse(null);
            if (roleId != null) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.user_role_assignments
                                    WHERE user_id = ? AND role_id = ? AND school_id = ? AND active = 1
                                )
                                    INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active, created_by_user_id)
                                    VALUES (?, ?, ?, 1, ?)
                                """)
                        .params(uid, roleId, schoolId, uid, roleId, schoolId, adminId)
                        .update();
            }

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.user_school_scopes WHERE user_id = ? AND school_id = ?)
                                INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)
                            """)
                    .params(uid, schoolId, uid, schoolId)
                    .update();

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.staff_profiles WHERE user_id = ?)
                                INSERT INTO dbo.staff_profiles (
                                    user_id, pic, employee_number, legal_first_name, legal_last_name,
                                    hire_date, employment_status, primary_school_id, fte, job_title, room_number
                                )
                                VALUES (?, ?, ?, ?, ?, '2022-08-18', N'active', ?, 1.00, ?, ?)
                            """)
                    .params(uid, uid, st.pic(), "EMP-" + st.pic(), st.firstName(), st.lastName(),
                            schoolId, st.jobTitle(), st.room())
                    .update();
        }
        return userIds;
    }

    private static Map<Long, List<Long>> seedCoursesAndSections(
            JdbcClient db,
            long districtId,
            long yearId,
            Map<String, Long> schoolIds,
            Map<String, Long> staffUserIds) {
        Long defaultTermId = db.sql("SELECT TOP (1) id FROM dbo.terms WHERE school_year_id = ? ORDER BY id ASC")
                .param(yearId).query(Long.class).optional().orElse(null);
        List<Long> periodIds = db.sql("SELECT id FROM dbo.bell_periods ORDER BY id ASC")
                .query(Long.class).list();

        Map<Long, List<Long>> sectionsBySchool = new LinkedHashMap<>();
        int idx = 0;
        for (CourseSpec c : NEW_COURSES) {
            Long schoolId = schoolIds.get(c.schoolName());
            Long teacherId = staffUserIds.get(c.teacherEmail());
            if (schoolId == null) {
                continue;
            }
            Long courseId = db.sql("SELECT TOP (1) id FROM dbo.courses WHERE course_code = ?")
                    .param(c.courseCode()).query(Long.class).optional().orElse(null);
            if (courseId == null) {
                db.sql("""
                                INSERT INTO dbo.courses (
                                    district_id, school_id, course_code, title, department,
                                    credits, gpa_weight_tier, high_school_credit, active
                                )
                                VALUES (?, ?, ?, ?, ?, ?, N'standard', ?, 1)
                                """)
                        .params(districtId, schoolId, c.courseCode(), c.title(), c.department(),
                                c.highSchoolCredit() ? new BigDecimal("1.00") : new BigDecimal("0.00"),
                                c.highSchoolCredit())
                        .update();
                courseId = db.sql("SELECT TOP (1) id FROM dbo.courses WHERE course_code = ?")
                        .param(c.courseCode()).query(Long.class).single();
            }

            Long sectionId = db.sql("""
                            SELECT TOP (1) id FROM dbo.sections
                            WHERE school_year_id = ? AND school_id = ? AND course_id = ? AND section_number = ?
                            """)
                    .params(yearId, schoolId, courseId, c.sectionNumber())
                    .query(Long.class).optional().orElse(null);
            if (sectionId == null) {
                Long periodId = periodIds.isEmpty() ? null : periodIds.get(idx % periodIds.size());
                db.sql("""
                                INSERT INTO dbo.sections (
                                    school_year_id, term_id, school_id, course_id, section_number,
                                    bell_period_id, room, max_enrollment, takes_attendance, active
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, 32, 1, 1)
                                """)
                        .params(yearId, defaultTermId, schoolId, courseId, c.sectionNumber(), periodId, c.room())
                        .update();
                sectionId = db.sql("""
                                SELECT TOP (1) id FROM dbo.sections
                                WHERE school_year_id = ? AND school_id = ? AND course_id = ? AND section_number = ?
                                """)
                        .params(yearId, schoolId, courseId, c.sectionNumber())
                        .query(Long.class).single();
            }
            if (teacherId != null) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.section_teachers
                                    WHERE section_id = ? AND user_id = ? AND active = 1
                                )
                                    INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active)
                                    VALUES (?, ?, N'primary', ?, 1)
                                """)
                        .params(sectionId, teacherId, sectionId, teacherId, Date.valueOf(YEAR_START))
                        .update();
            }
            sectionsBySchool.computeIfAbsent(schoolId, k -> new ArrayList<>()).add(sectionId);
            idx++;
        }
        return sectionsBySchool;
    }

    private static void seedNewSchoolStudentsAndAcademics(
            JdbcClient db,
            JdbcTemplate jdbc,
            long yearId,
            LocalDate today,
            Instant now,
            long adminId,
            Map<String, Long> schoolIds,
            Map<Long, List<Long>> sectionsBySchool) {
        Integer existing = db.sql("SELECT COUNT(*) FROM dbo.students WHERE sis_id LIKE N'A-4%'")
                .query(Integer.class).single();
        if (existing != null && existing >= 350) {
            return;
        }

        Random rng = new Random(2026122599L);
        String[] langs = {"en", "en", "en", "es", "ar", "bn"};
        String[] genders = {"F", "M", "X"};

        int seq = 4001;
        List<Object[]> studentRows = new ArrayList<>();
        List<Long> studentSchoolIds = new ArrayList<>();
        List<String> studentGrades = new ArrayList<>();
        List<String> studentSisIds = new ArrayList<>();

        for (SchoolSpec spec : NEW_SCHOOLS) {
            Long sid = schoolIds.get(spec.name());
            if (sid == null) {
                continue;
            }
            for (int i = 0; i < spec.targetNewStudents(); i++) {
                String sisId = "A-" + seq;
                String fn = FIRST_NAMES[rng.nextInt(FIRST_NAMES.length)];
                String ln = LAST_NAMES[rng.nextInt(LAST_NAMES.length)];
                String grade = spec.grades()[i % spec.grades().length];
                int ageYears = switch (grade) {
                    case "K" -> 5;
                    case "01" -> 6;
                    case "02" -> 7;
                    case "03" -> 8;
                    case "04" -> 9;
                    case "05" -> 10;
                    case "06" -> 11;
                    case "07" -> 12;
                    case "08" -> 13;
                    case "09" -> 14;
                    case "10" -> 15;
                    case "11" -> 16;
                    default -> 17;
                };
                LocalDate dob = LocalDate.of(2026 - ageYears, 1 + rng.nextInt(12), 1 + rng.nextInt(27));
                String uic = String.format(Locale.ROOT, "9954%06d", seq);
                String gender = genders[rng.nextInt(10) == 0 ? 2 : rng.nextInt(2)];
                String lang = langs[rng.nextInt(langs.length)];
                String stateJson = "{\"homeLanguage\":\"" + lang + "\",\"schoolTrack\":\"" + spec.sisPrefixCode() + "\"}";
                studentRows.add(new Object[] {
                    sid, sisId, uic, fn, ln, grade, Date.valueOf(dob), gender, stateJson
                });
                studentSchoolIds.add(sid);
                studentGrades.add(grade);
                studentSisIds.add(sisId);
                seq++;
            }
        }

        jdbc.batchUpdate("""
                        INSERT INTO dbo.students (
                            school_id, sis_id, uic, first_name, last_name, grade_level,
                            birth_date, gender, status, state_fields_json
                        )
                        SELECT ?, ?, ?, ?, ?, ?, ?, ?, N'active', ?
                        WHERE NOT EXISTS (SELECT 1 FROM dbo.students WHERE sis_id = ?)
                        """,
                studentRows.stream().map(r -> new Object[] {
                    r[0], r[1], r[2], r[3], r[4], r[5], r[6], r[7], r[8], r[1]
                }).toList());

        // Fetch inserted student IDs for A-4xxx
        record NewStu(long id, long schoolId, String sisId, String firstName, String lastName, String grade) {}
        List<NewStu> created = db.sql("""
                        SELECT id, school_id, sis_id, first_name, last_name, grade_level
                        FROM dbo.students
                        WHERE sis_id LIKE N'A-4%'
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> new NewStu(
                        rs.getLong("id"), rs.getLong("school_id"), rs.getString("sis_id"),
                        rs.getString("first_name"), rs.getString("last_name"), rs.getString("grade_level")))
                .list();

        // Enrollments
        List<Object[]> enrollRows = new ArrayList<>();
        for (NewStu s : created) {
            enrollRows.add(new Object[] {s.id(), s.schoolId(), yearId, Date.valueOf(YEAR_START), s.id(), yearId});
        }
        batchInChunks(jdbc, """
                        INSERT INTO dbo.enrollments (
                            student_id, school_id, school_year_id, start_date, is_primary, fte, enrollment_role
                        )
                        SELECT ?, ?, ?, ?, 1, 1.00, N'home'
                        WHERE NOT EXISTS (
                            SELECT 1 FROM dbo.enrollments
                            WHERE student_id = ? AND school_year_id = ? AND end_date IS NULL
                        )
                        """, enrollRows);

        // Map studentId -> enrollmentId
        Map<Long, Long> enrollIdByStudent = new LinkedHashMap<>();
        db.sql("""
                        SELECT e.student_id, e.id
                        FROM dbo.enrollments e
                        JOIN dbo.students s ON s.id = e.student_id
                        WHERE s.sis_id LIKE N'A-4%' AND e.end_date IS NULL
                        """)
                .query((rs, n) -> Map.entry(rs.getLong(1), rs.getLong(2)))
                .list()
                .forEach(e -> enrollIdByStudent.putIfAbsent(e.getKey(), e.getValue()));

        // Student schedules (enroll every student in all 4 sections of their school)
        List<Object[]> schedRows = new ArrayList<>();
        for (NewStu s : created) {
            List<Long> secs = sectionsBySchool.getOrDefault(s.schoolId(), List.of());
            Long eid = enrollIdByStudent.get(s.id());
            for (Long secId : secs) {
                schedRows.add(new Object[] {s.id(), secId, eid, Date.valueOf(YEAR_START), s.id(), secId});
            }
        }
        batchInChunks(jdbc, """
                        INSERT INTO dbo.student_schedules (student_id, section_id, enrollment_id, start_date, status)
                        SELECT ?, ?, ?, ?, N'active'
                        WHERE NOT EXISTS (
                            SELECT 1 FROM dbo.student_schedules WHERE student_id = ? AND section_id = ? AND end_date IS NULL
                        )
                        """, schedRows);

        // Attendance (last 5 weekdays across all 360 new students -> ~1,800 daily + ~3,600 period rows)
        List<LocalDate> weekdays = recentWeekdays(today, 5);
        Long presentCodeId = db.sql("SELECT TOP (1) id FROM dbo.attendance_codes WHERE code = N'P'")
                .query(Long.class).optional().orElse(null);
        Long unexcusedCodeId = db.sql("SELECT TOP (1) id FROM dbo.attendance_codes WHERE code = N'U'")
                .query(Long.class).optional().orElse(presentCodeId);
        Long tardyCodeId = db.sql("SELECT TOP (1) id FROM dbo.attendance_codes WHERE code = N'T'")
                .query(Long.class).optional().orElse(presentCodeId);

        if (presentCodeId != null) {
            List<Object[]> dailyAtt = new ArrayList<>();
            List<Object[]> periodAtt = new ArrayList<>();
            for (NewStu s : created) {
                List<Long> secs = sectionsBySchool.getOrDefault(s.schoolId(), List.of());
                for (LocalDate d : weekdays) {
                    int roll = rng.nextInt(100);
                    String status = roll < 92 ? "present" : (roll < 96 ? "absent_unexcused" : "tardy");
                    long codeId = "present".equals(status) ? presentCodeId : ("tardy".equals(status) ? tardyCodeId : unexcusedCodeId);
                    int minPresent = "present".equals(status) ? 360 : ("tardy".equals(status) ? 345 : 0);
                    BigDecimal ratio = "present".equals(status)
                            ? new BigDecimal("1.0000")
                            : ("tardy".equals(status) ? new BigDecimal("0.9583") : new BigDecimal("0.0000"));
                    dailyAtt.add(new Object[] {
                        s.id(), s.schoolId(), Date.valueOf(d), status, minPresent, 360, ratio,
                        s.id(), Date.valueOf(d)
                    });
                    for (int k = 0; k < Math.min(2, secs.size()); k++) {
                        long secId = secs.get(k);
                        periodAtt.add(new Object[] {
                            s.id(), s.schoolId(), secId, Date.valueOf(d), codeId, adminId,
                            s.id(), secId, Date.valueOf(d)
                        });
                    }
                }
            }
            batchInChunks(jdbc, """
                            INSERT INTO dbo.daily_attendances (
                                student_id, home_school_id, attendance_date, daily_status,
                                minutes_present, minutes_scheduled, attendance_ratio
                            )
                            SELECT ?, ?, ?, ?, ?, ?, ?
                            WHERE NOT EXISTS (
                                SELECT 1 FROM dbo.daily_attendances WHERE student_id = ? AND attendance_date = ?
                            )
                            """, dailyAtt);
            batchInChunks(jdbc, """
                            INSERT INTO dbo.attendance_records (
                                student_id, school_id, section_id, attendance_date, attendance_code_id, recorded_by_user_id
                            )
                            SELECT ?, ?, ?, ?, ?, ?
                            WHERE NOT EXISTS (
                                SELECT 1 FROM dbo.attendance_records
                                WHERE student_id = ? AND section_id = ? AND attendance_date = ?
                            )
                            """, periodAtt);
        }

        // Pinecrest Elementary AM/PM marks & daily lunch counts
        Long pinecrestElemId = schoolIds.get("Pinecrest Elementary");
        if (pinecrestElemId != null && presentCodeId != null) {
            List<Long> pcSecs = sectionsBySchool.getOrDefault(pinecrestElemId, List.of());
            Long homeroomId = pcSecs.isEmpty() ? null : pcSecs.getFirst();
            List<NewStu> pcStudents = created.stream().filter(s -> s.schoolId() == pinecrestElemId).toList();
            if (homeroomId != null && !pcStudents.isEmpty()) {
                List<Object[]> ampmRows = new ArrayList<>();
                for (LocalDate d : weekdays) {
                    int hot = 0, cold = 0, sack = 0, milk = 0, home = 0, absent = 0;
                    for (NewStu s : pcStudents) {
                        boolean isAbsent = rng.nextInt(20) == 0;
                        long amCode = isAbsent ? unexcusedCodeId : presentCodeId;
                        String lunch = null;
                        if (isAbsent) {
                            absent++;
                        } else {
                            lunch = switch (rng.nextInt(5)) {
                                case 0, 1 -> { hot++; yield "hot"; }
                                case 2 -> { cold++; yield "cold"; }
                                case 3 -> { sack++; yield "sack"; }
                                default -> {
                                    if (rng.nextBoolean()) { milk++; yield "milk"; }
                                    home++; yield "home";
                                }
                            };
                        }
                        ampmRows.add(new Object[] {
                            pinecrestElemId, homeroomId, s.id(), Date.valueOf(d), "AM", amCode, lunch, adminId,
                            s.id(), Date.valueOf(d), "AM"
                        });
                        ampmRows.add(new Object[] {
                            pinecrestElemId, homeroomId, s.id(), Date.valueOf(d), "PM", amCode, null, adminId,
                            s.id(), Date.valueOf(d), "PM"
                        });
                    }
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.daily_lunch_counts
                                        WHERE school_id = ? AND section_id = ? AND service_date = ?
                                    )
                                        INSERT INTO dbo.daily_lunch_counts (
                                            school_id, section_id, service_date,
                                            hot_count, cold_count, sack_count, milk_count, home_count,
                                            excluded_absent_count, submitted_by_user_id
                                        )
                                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                    """)
                            .params(pinecrestElemId, homeroomId, Date.valueOf(d),
                                    pinecrestElemId, homeroomId, Date.valueOf(d),
                                    hot, cold, sack, milk, home, absent, adminId)
                            .update();
                }
                batchInChunks(jdbc, """
                                INSERT INTO dbo.elementary_ampm_marks (
                                    school_id, section_id, student_id, attendance_date,
                                    session_slot, attendance_code_id, lunch_choice, recorded_by_user_id
                                )
                                SELECT ?, ?, ?, ?, ?, ?, ?, ?
                                WHERE NOT EXISTS (
                                    SELECT 1 FROM dbo.elementary_ampm_marks
                                    WHERE student_id = ? AND attendance_date = ? AND session_slot = ?
                                )
                                """, ampmRows);
            }
        }

        // Gradebook categories, 1 assignment per new section & scores for enrolled students
        Long gpId = db.sql("SELECT TOP (1) id FROM dbo.grading_periods ORDER BY id ASC")
                .query(Long.class).optional().orElse(null);
        if (gpId != null) {
            List<Object[]> scoreRows = new ArrayList<>();
            for (var entry : sectionsBySchool.entrySet()) {
                long sid = entry.getKey();
                List<NewStu> stuList = created.stream().filter(s -> s.schoolId() == sid).toList();
                for (Long secId : entry.getValue()) {
                    Long catId = db.sql("SELECT TOP (1) id FROM dbo.assignment_categories WHERE section_id = ?")
                            .param(secId).query(Long.class).optional().orElse(null);
                    if (catId == null) {
                        db.sql("""
                                        INSERT INTO dbo.assignment_categories (section_id, name, weight_percent, sort_order)
                                        VALUES (?, N'Classwork & Assessments', 100.00, 1)
                                        """).param(secId).update();
                        catId = db.sql("SELECT TOP (1) id FROM dbo.assignment_categories WHERE section_id = ?")
                                .param(secId).query(Long.class).single();
                    }
                    Long asgnId = db.sql("SELECT TOP (1) id FROM dbo.assignments WHERE section_id = ? AND title = N'Unit 2 Mastery Check'")
                            .param(secId).query(Long.class).optional().orElse(null);
                    if (asgnId == null) {
                        db.sql("""
                                        INSERT INTO dbo.assignments (
                                            section_id, category_id, grading_period_id, title,
                                            points_possible, due_date, published, created_by_user_id
                                        )
                                        VALUES (?, ?, ?, N'Unit 2 Mastery Check', 100.00, ?, 1, ?)
                                        """)
                                .params(secId, catId, gpId, Date.valueOf(today.minusDays(3)), adminId)
                                .update();
                        asgnId = db.sql("SELECT TOP (1) id FROM dbo.assignments WHERE section_id = ? AND title = N'Unit 2 Mastery Check'")
                                .param(secId).query(Long.class).single();
                    }
                    for (NewStu stu : stuList) {
                        BigDecimal score = BigDecimal.valueOf(68 + rng.nextInt(33));
                        scoreRows.add(new Object[] {asgnId, stu.id(), score, adminId, asgnId, stu.id()});
                    }
                }
            }
            batchInChunks(jdbc, """
                            INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code, recorded_by_user_id)
                            SELECT ?, ?, ?, N'scored', ?
                            WHERE NOT EXISTS (
                                SELECT 1 FROM dbo.gradebook_scores WHERE assignment_id = ? AND student_id = ?
                            )
                            """, scoreRows);
        }
    }

    private static void seedNewSchoolCampusExtras(
            JdbcClient db, Map<String, Long> schoolIds, long adminId) {
        String[] secondaryNames = {
            "Maple Ridge Middle School",
            "Alder Ridge Early Middle College",
            "Pinecrest Middle Academy",
            "Riverbend STEM High School"
        };
        String[][] destSpecs = {
            {"restroom", "Restroom", "restroom", "5", "0"},
            {"clinic", "Nurse / Clinic", "clinic", "15", "1"},
            {"front_desk", "Front Desk", "main_desk", "10", "0"},
            {"library", "Media Center", "library", "15", "0"}
        };
        for (String schoolName : secondaryNames) {
            Long sid = schoolIds.get(schoolName);
            if (sid == null) {
                continue;
            }
            for (int i = 0; i < destSpecs.length; i++) {
                String[] d = destSpecs[i];
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.hall_pass_destinations
                                    WHERE school_id = ? AND code = ?
                                )
                                    INSERT INTO dbo.hall_pass_destinations (
                                        school_id, code, name, category, max_concurrent_occupancy,
                                        max_duration_minutes, allow_student_self_request,
                                        is_clinic_handoff, active, sort_order
                                    )
                                    VALUES (?, ?, ?, ?, 4, ?, 1, ?, 1, ?)
                                """)
                        .params(sid, d[0], sid, d[0], d[1], d[2],
                                Integer.parseInt(d[3]), "1".equals(d[4]), (i + 1) * 10)
                        .update();
            }
        }

        // Add 30 lockers each at Maple Ridge Middle School and Riverbend STEM High School
        for (String schoolName : List.of("Maple Ridge Middle School", "Riverbend STEM High School")) {
            Long sid = schoolIds.get(schoolName);
            if (sid == null) {
                continue;
            }
            Integer cnt = db.sql("SELECT COUNT(*) FROM dbo.school_lockers WHERE school_id = ?")
                    .param(sid).query(Integer.class).single();
            if (cnt != null && cnt >= 30) {
                continue;
            }
            String prefix = "Maple Ridge Middle School".equals(schoolName) ? "MR" : "RS";
            String bldg = "Maple Ridge Middle School".equals(schoolName) ? "Maple Ridge Building" : "STEM Wing";
            for (int n = 1; n <= 30; n++) {
                String num = prefix + "-" + String.format(Locale.ROOT, "%03d", n);
                String combo = String.format(Locale.ROOT, "%02d-%02d-%02d", (n * 7) % 39 + 1, (n * 13) % 39 + 1, (n * 5) % 39 + 1);
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.school_lockers WHERE school_id = ? AND locker_number = ?
                                )
                                    INSERT INTO dbo.school_lockers (
                                        school_id, building, hallway, locker_number,
                                        current_combination, combination_slot, combination_history_json, out_of_service
                                    )
                                    VALUES (?, ?, N'Main Corridor', ?, ?, 1, N'[]', 0)
                                """)
                        .params(sid, num, sid, bldg, num, combo)
                        .update();
            }
        }
    }

    private static List<LocalDate> recentWeekdays(LocalDate today, int count) {
        List<LocalDate> out = new ArrayList<>(count);
        LocalDate d = today;
        while (out.size() < count) {
            if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY) {
                out.add(d);
            }
            d = d.minusDays(1);
        }
        return out;
    }

    private static void batchInChunks(JdbcTemplate jdbc, String sql, List<Object[]> rows) {
        for (int i = 0; i < rows.size(); i += BATCH_SIZE) {
            List<Object[]> chunk = rows.subList(i, Math.min(i + BATCH_SIZE, rows.size()));
            jdbc.batchUpdate(sql, chunk);
        }
    }
}
