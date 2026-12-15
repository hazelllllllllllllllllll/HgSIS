package org.hydrogen.showcase;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Date;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.hydrogen.domain.reportcards.ReportCardAccessService;
import org.hydrogen.domain.reportcards.ReportCardModels.SnapshotDoc;
import org.hydrogen.domain.reportcards.ReportCardModels.SnapshotRow;
import org.hydrogen.domain.reportcards.ReportCardPublishingService;
import org.hydrogen.domain.sped.SpedDomainConfig;
import org.hydrogen.domain.sped.StabilityLiaisonService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Showcase Seeder Part 1: Core Academics, Special Programs, and Counseling for District A.
 *
 * <p>Populates District A with a deterministic, realistic Michigan district dataset while preserving
 * all baseline conformance records ({@code A-1001}..{@code A-1003} and the 20 baseline demo users):
 * <ul>
 *   <li>100 students ({@code A-2001}..{@code A-2100}), 80 households (20 multi-sibling), and 135 guardians.</li>
 *   <li>18 additional staff ({@code showcase.*@a.test}) with roles, profiles, Michigan PICs, credentials, and REP rows.</li>
 *   <li>Full HS &amp; K-5 master schedule, 100 student rosters, 60 course requests, and a schedule builder scenario.</li>
 *   <li>11 days of live attendance (last 10 instructional weekdays + today), daily rollups, and 6 pending excuses.</li>
 *   <li>Weighted gradebook categories, 48 assignments, 720 scores, 120 term marks, and 330 historical transcript entries.</li>
 *   <li>K-5 standards evidence/term marks and 25 published multilingual report card snapshots ({@code en/es/ar/bn}).</li>
 *   <li>Special Programs Phases 1-3: 12 active IEP/504 plans, 5 referrals/evaluations, 4 PWNs, 4 consents, 1 MDR,
 *       20 service sessions (4 pending co-sign), 6 progress reports, 8 accommodation receipts, 8 Medicaid consents +
 *       draft 837P batch, 8 EL profiles, 10 program enrollments, and 2 conformance-encrypted stability cases.</li>
 *   <li>Counseling: A-L / M-Z caseload rules, 30 Michigan 7-12 EDPs, 20 EWS snapshots, 8 MTSS/IRIP plans with
 *       progress probes &amp; fidelity logs, 10 counselor conferences, and 5 support referrals.</li>
 * </ul>
 *
 * <p>Strictly idempotent and append-only safe (never updates or deletes immutable ledgers).
 */
public final class ShowcaseCoreAcademicsSeeder {

    private static final Logger log = LoggerFactory.getLogger(ShowcaseCoreAcademicsSeeder.class);

    private static final long DETERMINISTIC_SEED = 20261214L;
    private static final int BATCH_SIZE = 250;
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final LocalDate YEAR_START = LocalDate.of(2026, 8, 25);

    private static final String HIGH_SCHOOL = "Alder Ridge High School";
    private static final String ELEM_SCHOOL = "Cedar Creek Elementary";
    private static final String CTE_SCHOOL = "Lakeview Career Center";

    private static final String CONFORMANCE_STABILITY_KEK_LABEL =
            "hydrogen-conformance-only-sped-stability-liaison-kek";
    private static final byte ENVELOPE_FORMAT_V2 = 2;
    private static final int GCM_NONCE_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom SEED_CRYPTO_RANDOM = new SecureRandom();

    private static final String[] FIRST_NAMES = {
        "Aaliyah", "Adam", "Aiden", "Amira", "Ananya", "Andre", "Aria", "Asher", "Ava", "Beatrice",
        "Benjamin", "Brayden", "Caleb", "Camila", "Carter", "Chloe", "Clara", "Daniel", "Darius", "David",
        "Elena", "Eli", "Elijah", "Ella", "Emily", "Emma", "Ethan", "Eva", "Evelyn", "Ezra",
        "Farah", "Fatima", "Gabriel", "Gianna", "Grace", "Hannah", "Harper", "Hassan", "Henry", "Ibrahim",
        "Isaac", "Isabella", "Isla", "Jada", "Jackson", "Jacob", "James", "Jasmine", "Jayden", "Jonas",
        "Jordan", "Joseph", "Julia", "Julian", "Kai", "Kamil", "Kayla", "Kendra", "Kieran", "Layla",
        "Leah", "Leo", "Levi", "Lillian", "Logan", "Lucas", "Lucy", "Lydia", "Madison", "Malik",
        "Mateo", "Maya", "Mei", "Mia", "Micah", "Milo", "Nadia", "Naomi", "Natalie", "Nathan",
        "Noah", "Nolan", "Nora", "Oliver", "Omar", "Owen", "Paige", "Priya", "Quinn", "Rafael",
        "Reagan", "Rohan", "Ruby", "Samira", "Samuel", "Savannah", "Sofia", "Tariq", "Wyatt", "Zoe"
    };

    private static final String[] FAMILY_LAST_NAMES = {
        "Al-Mansoor", "Alvarez", "Anderson", "Baird", "Baker", "Bennett", "Bhatia", "Boerema", "Caldwell", "Campbell",
        "Carter", "Chavez", "Chen", "Clark", "Collins", "Cruz", "Davis", "DeVries", "Diaz", "Edwards",
        "Farouk", "Flores", "Foster", "Garcia", "Gomez", "Grant", "Green", "Haddad", "Hall", "Harris",
        "Hayes", "Henderson", "Hill", "Howard", "Hughes", "Ibrahim", "Jackson", "James", "Jenkins", "Kaczmarek",
        "Khoury", "Kim", "King", "Kowalczyk", "Lee", "Lewis", "Lopez", "Martin", "Mehta", "Miller",
        "Mitchell", "Moore", "Morales", "Morgan", "Murphy", "Nelson", "Nguyen", "Nowak", "O'Brien", "Ortiz",
        "Parker", "Patel", "Perez", "Rahman", "Reyes", "Robinson", "Ross", "Saeed", "Sanchez", "Schmidt",
        "Sharma", "Singh", "Smith", "Taylor", "Thomas", "Torres", "Vandermeer", "Washington", "Williams", "Zielinski"
    };

    private static final String[] GUARDIAN_FIRST_NAMES_A = {
        "Amina", "Angela", "Brenda", "Carmen", "Catherine", "Christine", "Cynthia", "Danielle", "Deborah", "Denise",
        "Diana", "Elizabeth", "Farida", "Heather", "Huda", "Jennifer", "Jessica", "Karen", "Katherine", "Kimberly",
        "Laura", "Leila", "Linda", "Lisa", "Lori", "Maria", "Marisol", "Mary", "Meera", "Melissa",
        "Michelle", "Mona", "Nadia", "Nancy", "Nicole", "Patricia", "Priya", "Rachel", "Rebecca", "Renee",
        "Rosa", "Salma", "Sandra", "Sara", "Sarah", "Sharon", "Stephanie", "Sunita", "Susan", "Tanya",
        "Teresa", "Tiffany", "Valerie", "Vanessa", "Veronica", "Wendy", "Yasmin", "Yolanda", "Zainab", "Aisha",
        "Andrea", "Anika", "Barbara", "Bethany", "Carla", "Cheryl", "Claudia", "Colleen", "Erica", "Gina",
        "Hannah", "Holly", "Ingrid", "Janet", "Joanne", "Julie", "Kathleen", "Kristen", "Monica", "Naomi"
    };

    private static final String[] GUARDIAN_FIRST_NAMES_B = {
        "Aaron", "Ahmed", "Alan", "Alejandro", "Andrew", "Anthony", "Arjun", "Brandon", "Brian", "Carlos",
        "Charles", "Christopher", "Craig", "Daniel", "David", "Dennis", "Derek", "Donald", "Douglas", "Edward",
        "Eric", "Faisal", "Fernando", "Frank", "Gary", "George", "Gregory", "Hector", "Imran", "James",
        "Jason", "Javier", "Jeffrey", "Jeremy", "John", "Jonathan", "Jorge", "Joseph", "Joshua", "Karim",
        "Keith", "Kenneth", "Kevin", "Khalid", "Lawrence", "Luis", "Marc", "Marco", "Mark", "Martin",
        "Matthew", "Michael", "Miguel", "Nabil", "Nathan", "Nicholas", "Omar", "Patrick", "Paul", "Peter",
        "Philip", "Rajesh", "Rami", "Raymond", "Ricardo", "Richard", "Robert", "Ronald", "Ryan", "Samir",
        "Samuel", "Scott", "Sean", "Sergio", "Shawn", "Stephen", "Steven", "Thomas", "Timothy", "Victor"
    };

    private static final String[] MICHIGAN_STREETS = {
        "Maple Ridge Rd", "Birchwood Ln", "Huron River Dr", "Oak Valley Ct", "Cedar Creek Blvd",
        "Washtenaw Ave", "Plymouth Trail", "Cherry Hill Rd", "Lilley Creek Dr", "Sheldon Park Way",
        "Ann Arbor Trl", "Saginaw Way", "Haggerty Crossing", "Beck Hollow Ln", "Ridgewood Terrace",
        "Canton Woods Dr", "Northville Pines Ct", "Saline Meadow Rd", "Willow Run Pkwy", "Lakeshore Crest Dr"
    };

    private static final String[] MICHIGAN_CITIES = {"Plymouth", "Canton", "Northville", "Ann Arbor", "Saline"};
    private static final String[] MICHIGAN_ZIPS = {"48170", "48187", "48167", "48104", "48176"};

    private ShowcaseCoreAcademicsSeeder() {}

    /**
     * Seeds the District A showcase dataset idempotently. Safe to invoke repeatedly.
     *
     * @param ds District A SQL Server DataSource
     */
    public static void seed(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        long startedAtMs = System.currentTimeMillis();
        JdbcClient db = JdbcClient.create(ds);
        JdbcTemplate jt = new JdbcTemplate(ds);

        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        LocalDate today = LocalDate.now(DISTRICT_ZONE);
        Random rng = new Random(DETERMINISTIC_SEED);

        Long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts WHERE slug = N'district-a' ORDER BY id ASC")
                .query(Long.class).optional().orElse(null);
        Long yearId = db.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id ASC")
                .query(Long.class).optional().orElse(null);
        Long highSchoolId = schoolId(db, HIGH_SCHOOL);
        Long elemSchoolId = schoolId(db, ELEM_SCHOOL);
        Long cteSchoolId = schoolId(db, CTE_SCHOOL);
        Long q1Id = db.sql("""
                        SELECT TOP (1) gp.id
                        FROM dbo.grading_periods gp
                        JOIN dbo.school_years sy ON sy.id = gp.school_year_id
                        WHERE sy.is_current = 1 AND gp.school_id IS NULL AND gp.code = N'Q1'
                        ORDER BY gp.id ASC
                        """)
                .query(Long.class).optional().orElse(null);

        if (districtId == null || yearId == null || highSchoolId == null || elemSchoolId == null || q1Id == null) {
            log.warn("ShowcaseCoreAcademicsSeeder skipped: District A baseline entities not initialized yet.");
            return;
        }

        SeedContext ctx = new SeedContext(
                districtId, "district-a", yearId, highSchoolId, elemSchoolId, cteSchoolId, q1Id, today, now, rng);

        seedStaff(ctx, db);
        seedStudentsAndGuardians(ctx, db, jt);
        seedMasterScheduleAndRequests(ctx, db, jt);
        seedAttendance(ctx, db, jt);
        seedGradebookAndTranscripts(ctx, db, jt);
        seedStandardsAndReportCards(ds, ctx, db, jt);
        seedSpecialProgramsSuite(ctx, db);
        seedCounselingEdpEwsMtss(ctx, db);

        long elapsedMs = System.currentTimeMillis() - startedAtMs;
        log.info("ShowcaseCoreAcademicsSeeder completed for District A in {} ms", elapsedMs);
    }

    // ---- Shared Context & Internal Records ---------------------------------------------------------

    private static final class SeedContext {
        final long districtId;
        final String districtSlug;
        final long schoolYearId;
        final long highSchoolId;
        final long elemSchoolId;
        final Long cteSchoolId;
        final long q1PeriodId;
        final LocalDate today;
        final Instant now;
        final Random rng;

        final Map<String, Long> userIds = new HashMap<>();
        final Map<String, Long> roleIds = new HashMap<>();
        final Map<String, Long> studentIds = new LinkedHashMap<>();
        final Map<String, Long> studentSchoolIds = new HashMap<>();
        final Map<String, String> studentGrades = new HashMap<>();
        final Map<String, String> studentFirstNames = new HashMap<>();
        final Map<String, String> studentLastNames = new HashMap<>();
        final Map<String, Long> primaryGuardianIdBySisId = new HashMap<>();
        final Map<String, String> primaryGuardianNameBySisId = new HashMap<>();
        final Map<String, String> studentLanguageBySisId = new HashMap<>();
        final Map<String, Long> courseIds = new HashMap<>();
        final Map<String, Long> sectionIds = new HashMap<>();
        final Map<String, List<String>> studentSectionKeys = new HashMap<>();
        final Map<String, String> sectionTeacherEmail = new HashMap<>();

        SeedContext(
                long districtId,
                String districtSlug,
                long schoolYearId,
                long highSchoolId,
                long elemSchoolId,
                Long cteSchoolId,
                long q1PeriodId,
                LocalDate today,
                Instant now,
                Random rng) {
            this.districtId = districtId;
            this.districtSlug = districtSlug;
            this.schoolYearId = schoolYearId;
            this.highSchoolId = highSchoolId;
            this.elemSchoolId = elemSchoolId;
            this.cteSchoolId = cteSchoolId;
            this.q1PeriodId = q1PeriodId;
            this.today = today;
            this.now = now;
            this.rng = rng;
        }
    }

    private record StaffSpec(
            String email,
            String firstName,
            String lastName,
            String roleKey,
            String schoolName,
            String pic,
            String empNo,
            String jobTitle,
            String phone,
            String room,
            int yearsService,
            String repCode,
            String repField,
            String gradeSpan) {}

    private record StudentSpec(
            String sisId,
            String uic,
            String firstName,
            String lastName,
            String gradeLevel,
            LocalDate birthDate,
            String gender,
            Integer cohortYear,
            long schoolId,
            int householdIndex,
            String languageCode) {}

    private record CourseSpec(
            String code,
            String title,
            String department,
            String scedCode,
            String mmcArea,
            boolean hsCredit,
            BigDecimal credits) {}

    private record SectionSpec(
            String courseCode,
            String sectionNumber,
            long schoolId,
            String bellScheduleName,
            String periodCode,
            String room,
            int maxEnrollment,
            boolean isHomeroom,
            String teacherEmail) {
        String key() {
            return courseCode + "-" + sectionNumber;
        }
    }

    // ---- 1. Staff Members, PICs, Credentials & REP Assignments (V004 / V005 / V041) ----------------

    private static void seedStaff(SeedContext ctx, JdbcClient db) {
        db.sql("SELECT role_key, id FROM dbo.roles")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                .list()
                .forEach(e -> ctx.roleIds.put(e.getKey(), e.getValue()));

        List<StaffSpec> staff = List.of(
                new StaffSpec("showcase.t01@a.test", "Rachel", "Kowalski", "teacher", HIGH_SCHOOL,
                        "483001", "EMP-2001", "Mathematics Teacher", "734-555-2001", "Room 201", 7, "00001", "EX", "9-12"),
                new StaffSpec("showcase.t02@a.test", "Marcus", "Delgado", "teacher", HIGH_SCHOOL,
                        "483002", "EMP-2002", "Mathematics & CS Teacher", "734-555-2002", "Room 205", 5, "00001", "EX", "9-12"),
                new StaffSpec("showcase.t03@a.test", "Hannah", "Al-Mansoor", "teacher", HIGH_SCHOOL,
                        "483003", "EMP-2003", "English Language Arts Teacher", "734-555-2003", "Room 110", 9, "00001", "BA", "9-12"),
                new StaffSpec("showcase.t04@a.test", "David", "O'Brien", "teacher", HIGH_SCHOOL,
                        "483004", "EMP-2004", "Senior English Teacher", "734-555-2004", "Room 114", 11, "00001", "BA", "9-12"),
                new StaffSpec("showcase.t05@a.test", "Priya", "Subramanian", "teacher", HIGH_SCHOOL,
                        "483005", "EMP-2005", "Biology & Chemistry Teacher", "734-555-2005", "Lab 302", 6, "00001", "DX", "9-12"),
                new StaffSpec("showcase.t06@a.test", "Nathan", "Vandermeer", "teacher", HIGH_SCHOOL,
                        "483006", "EMP-2006", "Social Studies Teacher", "734-555-2006", "Room 218", 8, "00001", "RX", "9-12"),
                new StaffSpec("showcase.t07@a.test", "Camila", "Reyes", "teacher", HIGH_SCHOOL,
                        "483007", "EMP-2007", "World Languages Teacher", "734-555-2007", "Room 122", 4, "00001", "FF", "9-12"),
                new StaffSpec("showcase.t08@a.test", "Lauren", "Baird", "teacher", ELEM_SCHOOL,
                        "483008", "EMP-2008", "Kindergarten & Grade 1 Teacher", "734-555-2008", "Room 101", 10, "00001", "ZG", "K-5"),
                new StaffSpec("showcase.t09@a.test", "Aisha", "Rahman", "teacher", ELEM_SCHOOL,
                        "483009", "EMP-2009", "Grade 2 Homeroom Teacher", "734-555-2009", "Room 103", 5, "00001", "ZG", "K-5"),
                new StaffSpec("showcase.t10@a.test", "Trevor", "Caldwell", "teacher", ELEM_SCHOOL,
                        "483010", "EMP-2010", "Grade 3 Homeroom Teacher", "734-555-2010", "Room 104", 6, "00001", "ZG", "K-5"),
                new StaffSpec("showcase.t11@a.test", "Mei", "Lin", "teacher", ELEM_SCHOOL,
                        "483011", "EMP-2011", "Grade 4 Homeroom Teacher", "734-555-2011", "Room 106", 7, "00001", "ZG", "K-5"),
                // Intentionally left WITHOUT a PIC so the PIC audit & Smart Home To-Do trigger realistically.
                new StaffSpec("showcase.t12@a.test", "Devon", "Mercer", "teacher", ELEM_SCHOOL,
                        null, "EMP-2012", "Grade 5 Homeroom Teacher", "734-555-2012", "Room 107", 1, "00001", "ZG", "K-5"),
                new StaffSpec("showcase.c01@a.test", "Elena", "Morales", "counselor", HIGH_SCHOOL,
                        "483012", "EMP-2013", "High School Counselor (M-Z)", "734-555-2013", "Suite 106", 6, "00201", "NT", "9-12"),
                new StaffSpec("showcase.n01@a.test", "Kendra", "Washington", "school_nurse", ELEM_SCHOOL,
                        "483013", "EMP-2014", "Elementary School Nurse", "734-555-2014", "Clinic B", 5, "00215", "SN", "K-5"),
                new StaffSpec("showcase.ot01@a.test", "Claire", "DeVries", "related_service_provider", ELEM_SCHOOL,
                        "483014", "EMP-2015", "Occupational Therapist (COTA)", "734-555-2015", "Suite 119", 3, "00193", "OT", "K-12"),
                new StaffSpec("showcase.sub01@a.test", "Garrett", "Hayes", "substitute", HIGH_SCHOOL,
                        "483015", "EMP-2016", "Building Substitute Teacher", "734-555-2016", "Faculty Lounge", 2, "00002", "ZG", "K-12"),
                new StaffSpec("showcase.drv01@a.test", "Derrick", "Nowak", "bus_driver", null,
                        "483016", "EMP-2017", "District Bus Driver", "734-555-2017", "Garage Bay 3", 9, null, null, null),
                new StaffSpec("showcase.cash01@a.test", "Rosa", "Sanchez", "cafeteria_cashier", HIGH_SCHOOL,
                        "483017", "EMP-2018", "Cafeteria Cashier", "734-555-2018", "Commons Line 2", 4, null, null, null)
        );

        for (StaffSpec s : staff) {
            String displayName = s.firstName() + " " + s.lastName();
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.users WHERE email = ?)
                                INSERT INTO dbo.users (email, display_name, status)
                                VALUES (?, ?, N'active')
                            """)
                    .params(s.email(), s.email(), displayName)
                    .update();

            Long uid = db.sql("SELECT TOP (1) id FROM dbo.users WHERE email = ?")
                    .param(s.email()).query(Long.class).single();
            ctx.userIds.put(s.email(), uid);

            // Sync users.state_staff_id for staff with PIC (leave showcase.t12@a.test NULL).
            if (s.pic() != null) {
                db.sql("""
                                UPDATE dbo.users
                                   SET state_staff_id = ?, updated_at = SYSUTCDATETIME()
                                 WHERE id = ? AND state_staff_id IS NULL
                                """)
                        .params(s.pic(), uid)
                        .update();
            }

            // Role assignment.
            Long roleId = ctx.roleIds.get(s.roleKey());
            if (roleId != null) {
                Long scopedSchoolId = s.schoolName() == null ? null : schoolIdByName(ctx, s.schoolName());
                if (scopedSchoolId == null) {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.user_role_assignments
                                        WHERE user_id = ? AND role_id = ? AND school_id IS NULL AND active = 1
                                    )
                                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                                        VALUES (?, ?, NULL)
                                    """)
                            .params(uid, roleId, uid, roleId)
                            .update();
                } else {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.user_role_assignments
                                        WHERE user_id = ? AND role_id = ? AND school_id = ? AND active = 1
                                    )
                                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                                        VALUES (?, ?, ?)
                                    """)
                            .params(uid, roleId, scopedSchoolId, uid, roleId, scopedSchoolId)
                            .update();
                }
            }

            // Staff profile (V041).
            long primarySchool = s.schoolName() == null ? ctx.highSchoolId : schoolIdByName(ctx, s.schoolName());
            LocalDate hireDate = ctx.today.minusYears(s.yearsService());
            if (s.pic() != null) {
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.staff_profiles WHERE user_id = ?)
                                    INSERT INTO dbo.staff_profiles (
                                        user_id, pic, employee_number, legal_first_name, legal_last_name,
                                        hire_date, employment_status, primary_school_id, fte, job_title, phone, room_number
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, N'active', ?, ?, ?, ?, ?)
                                """)
                        .params(uid, uid, s.pic(), s.empNo(), s.firstName(), s.lastName(),
                                Date.valueOf(hireDate), primarySchool, new BigDecimal("1.00"),
                                s.jobTitle(), s.phone(), s.room())
                        .update();
            } else {
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.staff_profiles WHERE user_id = ?)
                                    INSERT INTO dbo.staff_profiles (
                                        user_id, employee_number, legal_first_name, legal_last_name,
                                        hire_date, employment_status, primary_school_id, fte, job_title, phone, room_number
                                    )
                                    VALUES (?, ?, ?, ?, ?, N'active', ?, ?, ?, ?, ?)
                                """)
                        .params(uid, uid, s.empNo(), s.firstName(), s.lastName(),
                                Date.valueOf(hireDate), primarySchool, new BigDecimal("1.00"),
                                s.jobTitle(), s.phone(), s.room())
                        .update();
            }

            // REP assignment (V041) for instructional/certified staff.
            if (s.repCode() != null) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.staff_rep_assignments
                                    WHERE user_id = ? AND school_year_id = ? AND rep_assignment_code = ? AND active = 1
                                )
                                    INSERT INTO dbo.staff_rep_assignments (
                                        user_id, school_year_id, school_id, rep_assignment_code,
                                        rep_field_code, grade_span, fte, active
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, 1)
                                """)
                        .params(uid, ctx.schoolYearId, s.repCode(),
                                uid, ctx.schoolYearId, primarySchool, s.repCode(),
                                s.repField(), s.gradeSpan(), new BigDecimal("1.00"))
                        .update();
            }
        }

        // Load baseline user IDs into ctx.userIds as well for later cross-references.
        db.sql("SELECT email, id FROM dbo.users")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                .list()
                .forEach(e -> ctx.userIds.put(e.getKey(), e.getValue()));

        // Seed MDE staff credentials: active certs, 3 expiring within 18/35/52 days, 1 daily permit, 1 expired cert.
        LocalDate t = ctx.today;
        seedCredential(db, ctx.userIds.get("showcase.t01@a.test"), "MI-PRO-483001", "professional_teaching",
                t.minusYears(2), t.plusYears(3), "[\"EX\"]", "active", "Secondary Mathematics endorsement");
        seedCredential(db, ctx.userIds.get("showcase.t02@a.test"), "MI-STD-483002", "standard_teaching",
                t.minusYears(1), t.plusYears(4), "[\"EX\",\"NR\"]", "active", "Mathematics & Computer Science");
        // Expiring in 18 days
        seedCredential(db, ctx.userIds.get("showcase.t03@a.test"), "MI-PRO-483003", "professional_teaching",
                t.minusYears(5).plusDays(18), t.plusDays(18), "[\"BA\"]", "active", "Urgent renewal: 18 days remaining");
        seedCredential(db, ctx.userIds.get("showcase.t04@a.test"), "MI-ADV-483004", "advanced_professional",
                t.minusYears(2), t.plusYears(3), "[\"BA\",\"BX\"]", "active", "Advanced Professional ELA");
        seedCredential(db, ctx.userIds.get("showcase.t05@a.test"), "MI-PRO-483005", "professional_teaching",
                t.minusYears(3), t.plusYears(2), "[\"DX\",\"DA\",\"DC\"]", "active", "Integrated Science, Biology & Chemistry");
        // Expiring in 35 days
        seedCredential(db, ctx.userIds.get("showcase.t06@a.test"), "MI-STD-483006", "standard_teaching",
                t.minusYears(5).plusDays(35), t.plusDays(35), "[\"RX\",\"CC\"]", "active", "Social Studies renewal due in 35 days");
        seedCredential(db, ctx.userIds.get("showcase.t07@a.test"), "MI-STD-483007", "standard_teaching",
                t.minusYears(2), t.plusYears(3), "[\"FF\"]", "active", "Spanish K-12 endorsement");
        seedCredential(db, ctx.userIds.get("showcase.t08@a.test"), "MI-PRO-483008", "professional_teaching",
                t.minusYears(2), t.plusYears(3), "[\"ZG\",\"ZS\"]", "active", "Early Childhood & Elementary Education");
        // Expiring in 52 days
        seedCredential(db, ctx.userIds.get("showcase.t09@a.test"), "MI-PRO-483009", "professional_teaching",
                t.minusYears(5).plusDays(52), t.plusDays(52), "[\"ZG\"]", "active", "SCECH renewal submitted; 52 days left");
        seedCredential(db, ctx.userIds.get("showcase.t10@a.test"), "MI-PRO-483010", "professional_teaching",
                t.minusYears(1), t.plusYears(4), "[\"ZG\",\"BT\"]", "active", "Elementary & Reading Specialist");
        // Expired cert (-25 days)
        seedCredential(db, ctx.userIds.get("showcase.t11@a.test"), "MI-STD-483011", "standard_teaching",
                t.minusYears(5).minusDays(25), t.minusDays(25), "[\"ZG\"]", "expired", "Expired certificate awaiting MDE verification");
        // showcase.t12@a.test intentionally has NO credential and NO PIC for audit alert visibility.
        seedCredential(db, ctx.userIds.get("showcase.c01@a.test"), "MI-SC-483012", "school_counselor",
                t.minusYears(2), t.plusYears(3), "[\"NT\"]", "active", "Michigan School Counselor License");
        seedCredential(db, ctx.userIds.get("showcase.n01@a.test"), "MI-RN-483013", "related_service",
                t.minusYears(1), t.plusYears(2), "[\"SN\"]", "active", "Registered Nurse & School Nurse Approval");
        seedCredential(db, ctx.userIds.get("showcase.ot01@a.test"), "MI-OT-483014", "related_service",
                t.minusYears(1), t.plusYears(2), "[\"OT\"]", "active", "Certified Occupational Therapy Assistant (supervised)");
        // Daily substitute permit
        seedCredential(db, ctx.userIds.get("showcase.sub01@a.test"), "MI-PRM-483015", "daily_permit",
                YEAR_START, LocalDate.of(2027, 6, 30), "[]", "active", "2026-27 Daily Substitute Permit");
    }

    private static void seedCredential(
            JdbcClient db,
            Long userId,
            String credNo,
            String credType,
            LocalDate issuedOn,
            LocalDate expiresOn,
            String endorsementsJson,
            String status,
            String notes) {
        if (userId == null) {
            return;
        }
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.staff_credentials WHERE credential_number = ?)
                            INSERT INTO dbo.staff_credentials (
                                user_id, credential_number, credential_type, issued_on, expires_on,
                                endorsements_json, status, notes
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(credNo, userId, credNo, credType, Date.valueOf(issuedOn), Date.valueOf(expiresOn),
                        endorsementsJson, status, notes)
                .update();
    }

    // ---- 2. 100 Students (A-2001..A-2100), Households & 135 Guardians (V005) -----------------------

    private static void seedStudentsAndGuardians(SeedContext ctx, JdbcClient db, JdbcTemplate jt) {
        // Assign 100 students across 80 households (first 20 HS students share a household with 20 Elementary siblings).
        List<StudentSpec> specs = new ArrayList<>(100);
        String[] hsGrades = {"09", "10", "11", "12"};
        String[] elemGrades = {"K", "01", "02", "03", "04", "05"};
        int[] elemGradeCounts = {6, 7, 7, 7, 6, 7}; // sum = 40

        // Household preferred languages (mostly en, with realistic es/ar/bn families for EL & multilingual report cards).
        String[] householdLanguages = new String[80];
        for (int h = 0; h < 80; h++) {
            if (h == 4 || h == 13 || h == 28 || h == 61 || h == 64 || h == 69 || h == 73) {
                householdLanguages[h] = "es";
            } else if (h == 0 || h == 20 || h == 35 || h == 62 || h == 66 || h == 71) {
                householdLanguages[h] = "ar";
            } else if (h == 40 || h == 63 || h == 68 || h == 74) {
                householdLanguages[h] = "bn";
            } else {
                householdLanguages[h] = "en";
            }
        }

        // Build 60 HS students (A-2001..A-2060), households 0..59.
        for (int i = 0; i < 60; i++) {
            int num = 2001 + i;
            String sisId = "A-" + num;
            String uic = String.format(Locale.ROOT, "994030%04d", i + 1);
            int gradeIdx = i / 15; // 15 per grade 09..12
            String grade = hsGrades[gradeIdx];
            int cohortYear = 2030 - gradeIdx;
            int birthYear = 2012 - gradeIdx - (ctx.rng.nextInt(10) < 3 ? 1 : 0);
            int birthMonth = 1 + ctx.rng.nextInt(12);
            int birthDay = 1 + ctx.rng.nextInt(28);
            String firstName = FIRST_NAMES[i];
            String lastName = FAMILY_LAST_NAMES[i];
            String gender = (i % 2 == 0) ? "F" : "M";
            specs.add(new StudentSpec(
                    sisId, uic, firstName, lastName, grade,
                    LocalDate.of(birthYear, birthMonth, birthDay), gender, cohortYear,
                    ctx.highSchoolId, i, householdLanguages[i]));
        }

        // Build 40 Elementary students (A-2061..A-2100):
        // First 20 (indices 60..79) live in households 60..79; last 20 (indices 80..99) are younger siblings in households 0..19!
        int elemCursor = 0;
        for (int gIdx = 0; gIdx < elemGrades.length; gIdx++) {
            for (int c = 0; c < elemGradeCounts[gIdx]; c++) {
                int i = 60 + elemCursor;
                int num = 2001 + i;
                String sisId = "A-" + num;
                String uic = String.format(Locale.ROOT, "994030%04d", i + 1);
                String grade = elemGrades[gIdx];
                int birthYear = 2021 - gIdx - (ctx.rng.nextInt(10) < 3 ? 1 : 0);
                int birthMonth = 1 + ctx.rng.nextInt(12);
                int birthDay = 1 + ctx.rng.nextInt(28);
                int hhIdx = (elemCursor < 20) ? (60 + elemCursor) : (elemCursor - 20);
                String firstName = FIRST_NAMES[i];
                String lastName = FAMILY_LAST_NAMES[hhIdx];
                String gender = (i % 2 == 0) ? "M" : "F";
                specs.add(new StudentSpec(
                        sisId, uic, firstName, lastName, grade,
                        LocalDate.of(birthYear, birthMonth, birthDay), gender, null,
                        ctx.elemSchoolId, hhIdx, householdLanguages[hhIdx]));
                elemCursor++;
            }
        }

        // 2a. Batch-insert missing students.
        Set<String> existingSisIds = new HashSet<>(db.sql("SELECT sis_id FROM dbo.students WHERE sis_id LIKE N'A-2%'")
                .query(String.class).list());
        List<StudentSpec> missingStudents = specs.stream()
                .filter(s -> !existingSisIds.contains(s.sisId()))
                .toList();
        if (!missingStudents.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.students (
                        school_id, sis_id, uic, state_student_id, first_name, last_name,
                        birth_date, gender, grade_level, graduation_cohort_year, status
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'active')
                    """,
                    missingStudents,
                    BATCH_SIZE,
                    (ps, s) -> {
                        ps.setLong(1, s.schoolId());
                        ps.setString(2, s.sisId());
                        ps.setString(3, s.uic());
                        ps.setString(4, s.uic());
                        ps.setString(5, s.firstName());
                        ps.setString(6, s.lastName());
                        ps.setDate(7, Date.valueOf(s.birthDate()));
                        ps.setString(8, s.gender());
                        ps.setString(9, s.gradeLevel());
                        if (s.cohortYear() != null) {
                            ps.setShort(10, s.cohortYear().shortValue());
                        } else {
                            ps.setNull(10, Types.SMALLINT);
                        }
                    });
        }

        // Load all showcase student IDs & metadata into SeedContext.
        db.sql("""
                        SELECT sis_id, id, school_id, grade_level, first_name, last_name
                        FROM dbo.students
                        WHERE sis_id LIKE N'A-2%'
                        ORDER BY sis_id ASC
                        """)
                .query((rs, n) -> {
                    String sis = rs.getString("sis_id");
                    ctx.studentIds.put(sis, rs.getLong("id"));
                    ctx.studentSchoolIds.put(sis, rs.getLong("school_id"));
                    ctx.studentGrades.put(sis, rs.getString("grade_level"));
                    ctx.studentFirstNames.put(sis, rs.getString("first_name"));
                    ctx.studentLastNames.put(sis, rs.getString("last_name"));
                    return sis;
                })
                .list();

        for (StudentSpec s : specs) {
            ctx.studentLanguageBySisId.put(s.sisId(), s.languageCode());
        }

        // 2b. Batch-insert missing active primary enrollments.
        Set<Long> enrolledStudentIds = new HashSet<>(db.sql("""
                        SELECT e.student_id
                        FROM dbo.enrollments e
                        JOIN dbo.students s ON s.id = e.student_id
                        WHERE s.sis_id LIKE N'A-2%' AND e.end_date IS NULL
                        """)
                .query(Long.class).list());
        List<StudentSpec> missingEnrollments = specs.stream()
                .filter(s -> {
                    Long sid = ctx.studentIds.get(s.sisId());
                    return sid != null && !enrolledStudentIds.contains(sid);
                })
                .toList();
        if (!missingEnrollments.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.enrollments (
                        student_id, school_id, school_year_id, grade_level, start_date,
                        status, is_primary, enrollment_role, fte, entry_code
                    )
                    VALUES (?, ?, ?, ?, ?, N'active', 1, N'home', ?, N'E1')
                    """,
                    missingEnrollments,
                    BATCH_SIZE,
                    (ps, s) -> {
                        ps.setLong(1, ctx.studentIds.get(s.sisId()));
                        ps.setLong(2, s.schoolId());
                        ps.setLong(3, ctx.schoolYearId);
                        ps.setString(4, s.gradeLevel());
                        ps.setDate(5, Date.valueOf(YEAR_START));
                        ps.setBigDecimal(6, new BigDecimal("1.00"));
                    });
        }

        // 2c. Seed 80 households (deterministic unique street_line_1 values).
        record HouseholdSpec(int index, String street, String city, String zip, String lang) {}
        List<HouseholdSpec> hhSpecs = new ArrayList<>(80);
        for (int h = 0; h < 80; h++) {
            int houseNum = 1040 + (h * 17);
            String street = houseNum + " " + MICHIGAN_STREETS[h % MICHIGAN_STREETS.length];
            String city = MICHIGAN_CITIES[h % MICHIGAN_CITIES.length];
            String zip = MICHIGAN_ZIPS[h % MICHIGAN_ZIPS.length];
            hhSpecs.add(new HouseholdSpec(h, street, city, zip, householdLanguages[h]));
        }

        Map<String, Long> householdIdByStreet = new HashMap<>();
        db.sql("SELECT street_line_1, id FROM dbo.households WHERE street_line_1 IS NOT NULL")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                .list()
                .forEach(e -> householdIdByStreet.put(e.getKey(), e.getValue()));

        List<HouseholdSpec> missingHouseholds = hhSpecs.stream()
                .filter(h -> !householdIdByStreet.containsKey(h.street()))
                .toList();
        if (!missingHouseholds.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.households (street_line_1, city, state_code, postal_code, residency_verified_on)
                    VALUES (?, ?, N'MI', ?, ?)
                    """,
                    missingHouseholds,
                    BATCH_SIZE,
                    (ps, h) -> {
                        ps.setString(1, h.street());
                        ps.setString(2, h.city());
                        ps.setString(3, h.zip());
                        ps.setDate(4, Date.valueOf(LocalDate.of(2026, 8, 12)));
                    });
            db.sql("SELECT street_line_1, id FROM dbo.households WHERE street_line_1 IS NOT NULL")
                    .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                    .list()
                    .forEach(e -> householdIdByStreet.put(e.getKey(), e.getValue()));
        }

        // 2d. Seed 135 guardians (all user_id IS NULL so /portals/invitations has rich unlinked guardians).
        // Households 0..54 have 2 guardians (110); households 55..79 have 1 guardian (25) -> 135 total.
        record GuardianSpec(
                int householdIndex,
                String email,
                String firstName,
                String lastName,
                String phoneMobile,
                String lang,
                boolean interpreterNeeded,
                String relationship,
                int priority) {}
        List<GuardianSpec> gSpecs = new ArrayList<>(135);
        int gCounter = 1;
        for (int h = 0; h < 80; h++) {
            String lastName = FAMILY_LAST_NAMES[h];
            String lang = householdLanguages[h];
            boolean interp = !"en".equals(lang);
            gSpecs.add(new GuardianSpec(
                    h,
                    String.format(Locale.ROOT, "showcase.g%03d@family.test", gCounter),
                    GUARDIAN_FIRST_NAMES_A[h],
                    lastName,
                    String.format(Locale.ROOT, "+1734555%04d", 1000 + gCounter),
                    lang,
                    interp,
                    "Mother",
                    1));
            gCounter++;
            if (h < 55) {
                gSpecs.add(new GuardianSpec(
                        h,
                        String.format(Locale.ROOT, "showcase.g%03d@family.test", gCounter),
                        GUARDIAN_FIRST_NAMES_B[h],
                        lastName,
                        String.format(Locale.ROOT, "+1734555%04d", 1000 + gCounter),
                        lang,
                        interp,
                        "Father",
                        2));
                gCounter++;
            }
        }

        Map<String, Long> guardianIdByEmail = new HashMap<>();
        db.sql("SELECT email, id FROM dbo.guardians WHERE email LIKE N'showcase.g%@family.test'")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                .list()
                .forEach(e -> guardianIdByEmail.put(e.getKey(), e.getValue()));

        List<GuardianSpec> missingGuardians = gSpecs.stream()
                .filter(g -> !guardianIdByEmail.containsKey(g.email()))
                .toList();
        if (!missingGuardians.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.guardians (
                        first_name, last_name, email, phone_mobile, preferred_phone_kind,
                        preferred_language, interpreter_needed
                    )
                    VALUES (?, ?, ?, ?, N'mobile', ?, ?)
                    """,
                    missingGuardians,
                    BATCH_SIZE,
                    (ps, g) -> {
                        ps.setString(1, g.firstName());
                        ps.setString(2, g.lastName());
                        ps.setString(3, g.email());
                        ps.setString(4, g.phoneMobile());
                        ps.setString(5, g.lang());
                        ps.setBoolean(6, g.interpreterNeeded());
                    });
            db.sql("SELECT email, id FROM dbo.guardians WHERE email LIKE N'showcase.g%@family.test'")
                    .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                    .list()
                    .forEach(e -> guardianIdByEmail.put(e.getKey(), e.getValue()));
        }

        // Index guardians by household index.
        Map<Integer, List<GuardianSpec>> guardiansByHousehold = new HashMap<>();
        for (GuardianSpec g : gSpecs) {
            guardiansByHousehold.computeIfAbsent(g.householdIndex(), k -> new ArrayList<>()).add(g);
        }

        // 2e. Link household_members (students and guardians).
        Set<String> existingStuHh = new HashSet<>(db.sql("""
                        SELECT CONCAT(household_id, ':', student_id)
                        FROM dbo.household_members
                        WHERE student_id IS NOT NULL
                        """)
                .query(String.class).list());
        List<long[]> missingStuHh = new ArrayList<>();
        for (StudentSpec s : specs) {
            Long stuId = ctx.studentIds.get(s.sisId());
            Long hhId = householdIdByStreet.get(hhSpecs.get(s.householdIndex()).street());
            if (stuId != null && hhId != null && !existingStuHh.contains(hhId + ":" + stuId)) {
                missingStuHh.add(new long[] {hhId, stuId});
            }
        }
        if (!missingStuHh.isEmpty()) {
            jt.batchUpdate(
                    "INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)",
                    missingStuHh,
                    BATCH_SIZE,
                    (ps, row) -> {
                        ps.setLong(1, row[0]);
                        ps.setLong(2, row[1]);
                    });
        }

        Set<String> existingGuardHh = new HashSet<>(db.sql("""
                        SELECT CONCAT(household_id, ':', guardian_id)
                        FROM dbo.household_members
                        WHERE guardian_id IS NOT NULL
                        """)
                .query(String.class).list());
        List<long[]> missingGuardHh = new ArrayList<>();
        for (GuardianSpec g : gSpecs) {
            Long gid = guardianIdByEmail.get(g.email());
            Long hhId = householdIdByStreet.get(hhSpecs.get(g.householdIndex()).street());
            if (gid != null && hhId != null && !existingGuardHh.contains(hhId + ":" + gid)) {
                missingGuardHh.add(new long[] {hhId, gid});
            }
        }
        if (!missingGuardHh.isEmpty()) {
            jt.batchUpdate(
                    "INSERT INTO dbo.household_members (household_id, guardian_id) VALUES (?, ?)",
                    missingGuardHh,
                    BATCH_SIZE,
                    (ps, row) -> {
                        ps.setLong(1, row[0]);
                        ps.setLong(2, row[1]);
                    });
        }

        // 2f. Link student_guardians.
        Set<String> existingSg = new HashSet<>(db.sql("""
                        SELECT CONCAT(student_id, ':', guardian_id)
                        FROM dbo.student_guardians
                        WHERE ended_at IS NULL
                        """)
                .query(String.class).list());
        record SgLink(long studentId, long guardianId, String relationship, int priority) {}
        List<SgLink> missingSg = new ArrayList<>();
        for (StudentSpec s : specs) {
            Long stuId = ctx.studentIds.get(s.sisId());
            List<GuardianSpec> hhGuardians = guardiansByHousehold.getOrDefault(s.householdIndex(), List.of());
            for (GuardianSpec g : hhGuardians) {
                Long gid = guardianIdByEmail.get(g.email());
                if (gid != null && g.priority() == 1) {
                    ctx.primaryGuardianIdBySisId.put(s.sisId(), gid);
                    ctx.primaryGuardianNameBySisId.put(s.sisId(), g.firstName() + " " + g.lastName());
                }
                if (stuId != null && gid != null && !existingSg.contains(stuId + ":" + gid)) {
                    missingSg.add(new SgLink(stuId, gid, g.relationship(), g.priority()));
                }
            }
        }
        if (!missingSg.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.student_guardians (
                        student_id, guardian_id, relationship, educational_rights, lives_with,
                        emergency_priority, flags_json
                    )
                    VALUES (?, ?, ?, 1, 1, ?, N'["has_portal_access","pickup_allowed"]')
                    """,
                    missingSg,
                    BATCH_SIZE,
                    (ps, l) -> {
                        ps.setLong(1, l.studentId());
                        ps.setLong(2, l.guardianId());
                        ps.setString(3, l.relationship());
                        ps.setByte(4, (byte) l.priority());
                    });
        }
    }

    // ---- 3. Full Master Schedule, Sections, Rosters & Course Requests (V007 + V016) ----------------

    private static void seedMasterScheduleAndRequests(SeedContext ctx, JdbcClient db, JdbcTemplate jt) {
        // 3a. Extend Alder Ridge HS Regular Bell with Periods 4, 5, 6 (P1-P3 already exist).
        seedBellPeriod(db, HIGH_SCHOOL, "Regular Bell", 4, "P4", "Period 4", "11:15:00", "12:10:00", 55, 40);
        seedBellPeriod(db, HIGH_SCHOOL, "Regular Bell", 5, "P5", "Period 5", "12:45:00", "13:40:00", 55, 50);
        seedBellPeriod(db, HIGH_SCHOOL, "Regular Bell", 6, "P6", "Period 6", "13:50:00", "14:45:00", 55, 60);

        // 3b. Courses (13 HS + 6 Elementary Homerooms; existing ALG2, ENG11, HR5 are skipped by IF NOT EXISTS).
        List<CourseSpec> courses = List.of(
                new CourseSpec("ALG1", "Algebra I", "Mathematics", "02052", "math", true, new BigDecimal("1.00")),
                new CourseSpec("GEOM", "Geometry", "Mathematics", "02072", "math", true, new BigDecimal("1.00")),
                new CourseSpec("ALG2", "Algebra II", "Mathematics", "02056", "math", true, new BigDecimal("1.00")),
                new CourseSpec("ENG9", "English 9", "English", "01001", "ela", true, new BigDecimal("1.00")),
                new CourseSpec("ENG10", "English 10", "English", "01002", "ela", true, new BigDecimal("1.00")),
                new CourseSpec("ENG11", "English 11", "English", "01003", "ela", true, new BigDecimal("1.00")),
                new CourseSpec("ENG12", "English 12", "English", "01004", "ela", true, new BigDecimal("1.00")),
                new CourseSpec("BIO1", "Biology", "Science", "03051", "science", true, new BigDecimal("1.00")),
                new CourseSpec("CHEM1", "Chemistry", "Science", "03101", "science", true, new BigDecimal("1.00")),
                new CourseSpec("USHIST", "U.S. History", "Social Studies", "04101", "social_studies", true, new BigDecimal("1.00")),
                new CourseSpec("WHIST", "World History", "Social Studies", "04051", "social_studies", true, new BigDecimal("1.00")),
                new CourseSpec("SPAN1", "Spanish I", "World Languages", "24052", "world_language", true, new BigDecimal("1.00")),
                new CourseSpec("CS1", "Computer Science Principles", "Technology", "10011", "elective", true, new BigDecimal("1.00")),
                new CourseSpec("HRK", "Kindergarten Homeroom", "Elementary", "51001", "ela", false, new BigDecimal("0.00")),
                new CourseSpec("HR1", "Grade 1 Homeroom", "Elementary", "51002", "ela", false, new BigDecimal("0.00")),
                new CourseSpec("HR2", "Grade 2 Homeroom", "Elementary", "51003", "ela", false, new BigDecimal("0.00")),
                new CourseSpec("HR3", "Grade 3 Homeroom", "Elementary", "51004", "ela", false, new BigDecimal("0.00")),
                new CourseSpec("HR4", "Grade 4 Homeroom", "Elementary", "51005", "ela", false, new BigDecimal("0.00")),
                new CourseSpec("HR5", "Grade 5 Homeroom", "Elementary", "51006", "ela", false, new BigDecimal("0.00"))
        );

        for (CourseSpec c : courses) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.courses WHERE course_code = ? AND school_id IS NULL)
                                INSERT INTO dbo.courses (
                                    district_id, school_id, course_code, title, department,
                                    sced_code, credits, gpa_weight_tier, mmc_requirement_area, high_school_credit, active
                                )
                                VALUES (?, NULL, ?, ?, ?, ?, ?, N'standard', ?, ?, 1)
                            """)
                    .params(c.code(), ctx.districtId, c.code(), c.title(), c.department(),
                            c.scedCode(), c.credits(), c.mmcArea(), c.hsCredit() ? 1 : 0)
                    .update();
        }
        db.sql("SELECT course_code, id FROM dbo.courses WHERE school_id IS NULL")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                .list()
                .forEach(e -> ctx.courseIds.put(e.getKey(), e.getValue()));

        // 3c. Conflict-free HS sections across P1-P6 + 6 Elementary Homeroom sections (K-5).
        List<SectionSpec> sections = List.of(
                // HS Grade 9-12 core & elective sections (zero teacher period collisions, zero student period collisions)
                new SectionSpec("ALG1", "01", ctx.highSchoolId, "Regular Bell", "P1", "201", 28, false, "showcase.t01@a.test"),
                new SectionSpec("GEOM", "01", ctx.highSchoolId, "Regular Bell", "P2", "201", 28, false, "showcase.t01@a.test"),
                new SectionSpec("ALG2", "02", ctx.highSchoolId, "Regular Bell", "P3", "205", 28, false, "showcase.t02@a.test"),
                new SectionSpec("ALG2", "03", ctx.highSchoolId, "Regular Bell", "P5", "205", 28, false, "showcase.t02@a.test"),
                new SectionSpec("ENG10", "01", ctx.highSchoolId, "Regular Bell", "P1", "110", 28, false, "showcase.t03@a.test"),
                new SectionSpec("ENG9", "01", ctx.highSchoolId, "Regular Bell", "P2", "110", 28, false, "showcase.t03@a.test"),
                new SectionSpec("ENG11", "03", ctx.highSchoolId, "Regular Bell", "P1", "114", 28, false, "showcase.t04@a.test"),
                new SectionSpec("ENG12", "01", ctx.highSchoolId, "Regular Bell", "P2", "114", 28, false, "showcase.t04@a.test"),
                new SectionSpec("BIO1", "01", ctx.highSchoolId, "Regular Bell", "P3", "302", 28, false, "showcase.t05@a.test"),
                new SectionSpec("CHEM1", "01", ctx.highSchoolId, "Regular Bell", "P4", "302", 28, false, "showcase.t05@a.test"),
                new SectionSpec("BIO1", "02", ctx.highSchoolId, "Regular Bell", "P5", "302", 28, false, "showcase.t05@a.test"),
                new SectionSpec("CHEM1", "02", ctx.highSchoolId, "Regular Bell", "P6", "302", 28, false, "showcase.t05@a.test"),
                new SectionSpec("WHIST", "02", ctx.highSchoolId, "Regular Bell", "P1", "218", 28, false, "showcase.t06@a.test"),
                new SectionSpec("USHIST", "01", ctx.highSchoolId, "Regular Bell", "P3", "218", 28, false, "showcase.t06@a.test"),
                new SectionSpec("WHIST", "01", ctx.highSchoolId, "Regular Bell", "P4", "218", 28, false, "showcase.t06@a.test"),
                new SectionSpec("USHIST", "02", ctx.highSchoolId, "Regular Bell", "P5", "218", 28, false, "showcase.t06@a.test"),
                new SectionSpec("SPAN1", "01", ctx.highSchoolId, "Regular Bell", "P2", "122", 28, false, "showcase.t07@a.test"),
                new SectionSpec("SPAN1", "02", ctx.highSchoolId, "Regular Bell", "P3", "122", 28, false, "showcase.t07@a.test"),
                new SectionSpec("SPAN1", "03", ctx.highSchoolId, "Regular Bell", "P5", "122", 28, false, "showcase.t07@a.test"),
                new SectionSpec("SPAN1", "04", ctx.highSchoolId, "Regular Bell", "P6", "122", 28, false, "showcase.t07@a.test"),
                new SectionSpec("CS1", "01", ctx.highSchoolId, "Regular Bell", "P4", "124", 32, false, "showcase.t02@a.test"),
                new SectionSpec("CS1", "02", ctx.highSchoolId, "Regular Bell", "P6", "124", 28, false, "showcase.t02@a.test"),
                // Elementary K-5 Homeroom sections
                new SectionSpec("HRK", "01", ctx.elemSchoolId, "Elementary Bell", "HR", "101", 24, true, "showcase.t08@a.test"),
                new SectionSpec("HR1", "01", ctx.elemSchoolId, "Elementary Bell", "HR", "102", 24, true, "showcase.t08@a.test"),
                new SectionSpec("HR2", "01", ctx.elemSchoolId, "Elementary Bell", "HR", "103", 24, true, "showcase.t09@a.test"),
                new SectionSpec("HR3", "01", ctx.elemSchoolId, "Elementary Bell", "HR", "104", 24, true, "showcase.t10@a.test"),
                new SectionSpec("HR4", "01", ctx.elemSchoolId, "Elementary Bell", "HR", "106", 24, true, "showcase.t11@a.test"),
                new SectionSpec("HR5", "02", ctx.elemSchoolId, "Elementary Bell", "HR", "107", 24, true, "showcase.t12@a.test")
        );

        for (SectionSpec sec : sections) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sections s
                                JOIN dbo.courses c ON c.id = s.course_id
                                WHERE s.school_year_id = ? AND c.course_code = ? AND s.section_number = ?
                            )
                                INSERT INTO dbo.sections (
                                    school_year_id, school_id, host_school_id, course_id, section_number,
                                    bell_period_id, room, max_enrollment, takes_attendance, is_homeroom, active
                                )
                                SELECT ?, ?, NULL, c.id, ?, bp.id, ?, ?, 1, ?, 1
                                FROM dbo.courses c
                                JOIN dbo.bell_schedules bs
                                  ON bs.school_id = ? AND bs.school_year_id = ? AND bs.name = ?
                                JOIN dbo.bell_periods bp
                                  ON bp.bell_schedule_id = bs.id AND bp.code = ?
                                WHERE c.course_code = ? AND c.school_id IS NULL
                            """)
                    .params(ctx.schoolYearId, sec.courseCode(), sec.sectionNumber(),
                            ctx.schoolYearId, sec.schoolId(), sec.sectionNumber(), sec.room(),
                            sec.maxEnrollment(), sec.isHomeroom() ? 1 : 0,
                            sec.schoolId(), ctx.schoolYearId, sec.bellScheduleName(), sec.periodCode(),
                            sec.courseCode())
                    .update();
            ctx.sectionTeacherEmail.put(sec.key(), sec.teacherEmail());
        }

        // Reload all current-year sections into ctx.sectionIds.
        db.sql("""
                        SELECT CONCAT(c.course_code, N'-', s.section_number) AS sec_key, s.id
                        FROM dbo.sections s
                        JOIN dbo.courses c ON c.id = s.course_id
                        WHERE s.school_year_id = ? AND s.active = 1
                        """)
                .param(ctx.schoolYearId)
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                .list()
                .forEach(e -> ctx.sectionIds.put(e.getKey(), e.getValue()));

        // 3d. Assign section_teachers.
        for (SectionSpec sec : sections) {
            Long secId = ctx.sectionIds.get(sec.key());
            Long teacherId = ctx.userIds.get(sec.teacherEmail());
            if (secId != null && teacherId != null) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.section_teachers
                                    WHERE section_id = ? AND user_id = ? AND teacher_role = N'primary' AND active = 1
                                )
                                    INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active)
                                    VALUES (?, ?, N'primary', ?, 1)
                                """)
                        .params(secId, teacherId, secId, teacherId, Date.valueOf(YEAR_START))
                        .update();
            }
        }

        // 3e. Enroll all 100 students into realistic conflict-free class schedules.
        Map<String, List<String>> gradeToSections = Map.of(
                "09", List.of("ALG1-01", "ENG9-01", "BIO1-01", "WHIST-01", "SPAN1-03", "CS1-02"),
                "10", List.of("ENG10-01", "GEOM-01", "USHIST-01", "CS1-01", "BIO1-02", "SPAN1-04"),
                "11", List.of("ENG11-03", "SPAN1-01", "ALG2-02", "CHEM1-01", "USHIST-02"),
                "12", List.of("WHIST-02", "ENG12-01", "SPAN1-02", "CS1-01", "ALG2-03", "CHEM1-02"),
                "K", List.of("HRK-01"),
                "01", List.of("HR1-01"),
                "02", List.of("HR2-01"),
                "03", List.of("HR3-01"),
                "04", List.of("HR4-01"),
                "05", List.of("HR5-02")
        );

        Set<String> cteRoboticSisIds = Set.of("A-2031", "A-2035", "A-2040", "A-2047", "A-2052", "A-2056");
        Set<String> existingSched = new HashSet<>(db.sql("""
                        SELECT CONCAT(ss.student_id, ':', ss.section_id)
                        FROM dbo.student_schedules ss
                        JOIN dbo.students st ON st.id = ss.student_id
                        WHERE st.sis_id LIKE N'A-2%' AND ss.status = N'active'
                        """)
                .query(String.class).list());

        List<long[]> missingSchedules = new ArrayList<>();
        for (Map.Entry<String, Long> entry : ctx.studentIds.entrySet()) {
            String sisId = entry.getKey();
            long studentId = entry.getValue();
            String grade = ctx.studentGrades.get(sisId);
            List<String> keys = new ArrayList<>(gradeToSections.getOrDefault(grade, List.of()));
            if (cteRoboticSisIds.contains(sisId) && ctx.sectionIds.containsKey("ROBOT1-01")) {
                keys.add("ROBOT1-01");
            }
            ctx.studentSectionKeys.put(sisId, keys);
            for (String secKey : keys) {
                Long secId = ctx.sectionIds.get(secKey);
                if (secId != null && !existingSched.contains(studentId + ":" + secId)) {
                    missingSchedules.add(new long[] {studentId, secId});
                }
            }
        }
        if (!missingSchedules.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                    VALUES (?, ?, ?, N'active')
                    """,
                    missingSchedules,
                    BATCH_SIZE,
                    (ps, row) -> {
                        ps.setLong(1, row[0]);
                        ps.setLong(2, row[1]);
                        ps.setDate(3, Date.valueOf(YEAR_START));
                    });
        }

        // 3f. Seed 60 next-year course requests (V016) + 1 showcase schedule builder scenario with draft sections & placements.
        Long registrarId = ctx.userIds.get("registrar.a@a.test");
        if (registrarId == null) {
            registrarId = ctx.userIds.get("admin@a.test");
        }
        if (registrarId != null) {
            Set<String> existingReqs = new HashSet<>(db.sql("""
                            SELECT CONCAT(cr.student_id, ':', cr.course_id)
                            FROM dbo.course_requests cr
                            JOIN dbo.students st ON st.id = cr.student_id
                            WHERE st.sis_id LIKE N'A-2%' AND cr.school_year_id = ? AND cr.request_status = N'active'
                            """)
                    .param(ctx.schoolYearId).query(String.class).list());

            String[][] reqPlanByGrade = {
                {"GEOM", "ENG10", "CHEM1", "CS1"},    // rising 10th (currently Gr 09)
                {"ALG2", "ENG11", "USHIST", "SPAN1"}, // rising 11th (currently Gr 10)
                {"ENG12", "CHEM1", "CS1", "WHIST"}    // rising 12th (currently Gr 11)
            };
            record ReqRow(long studentId, long courseId, String priority) {}
            List<ReqRow> missingReqs = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                String sisId = "A-" + (2001 + i);
                Long stuId = ctx.studentIds.get(sisId);
                if (stuId == null) {
                    continue;
                }
                int planIdx = i < 15 ? 0 : 1;
                String[] codes = reqPlanByGrade[planIdx];
                for (int cIdx = 0; cIdx < 3; cIdx++) {
                    Long cid = ctx.courseIds.get(codes[cIdx]);
                    if (cid != null && !existingReqs.contains(stuId + ":" + cid)) {
                        missingReqs.add(new ReqRow(stuId, cid, cIdx < 2 ? "primary" : "alternate"));
                    }
                }
            }
            long reqActorId = registrarId;
            if (!missingReqs.isEmpty()) {
                jt.batchUpdate("""
                        INSERT INTO dbo.course_requests (
                            school_id, school_year_id, student_id, course_id, priority, request_status, requested_by_user_id
                        )
                        VALUES (?, ?, ?, ?, ?, N'active', ?)
                        """,
                        missingReqs,
                        BATCH_SIZE,
                        (ps, r) -> {
                            ps.setLong(1, ctx.highSchoolId);
                            ps.setLong(2, ctx.schoolYearId);
                            ps.setLong(3, r.studentId());
                            ps.setLong(4, r.courseId());
                            ps.setString(5, r.priority());
                            ps.setLong(6, reqActorId);
                        });
            }

            // Showcase schedule builder scenario.
            String scenarioName = "2026-27 Showcase Master Draft";
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.schedule_scenarios
                                WHERE school_id = ? AND school_year_id = ? AND name = ?
                            )
                                INSERT INTO dbo.schedule_scenarios (
                                    school_id, school_year_id, name, status, last_loaded_at,
                                    placement_rate_pct, created_by_user_id
                                )
                                VALUES (?, ?, ?, N'draft', ?, ?, ?)
                            """)
                    .params(ctx.highSchoolId, ctx.schoolYearId, scenarioName,
                            ctx.highSchoolId, ctx.schoolYearId, scenarioName,
                            utc(ctx.now.minus(2, ChronoUnit.DAYS)), new BigDecimal("94.50"), reqActorId)
                    .update();

            Long scenarioId = db.sql("""
                            SELECT TOP (1) id FROM dbo.schedule_scenarios
                            WHERE school_id = ? AND school_year_id = ? AND name = ?
                            ORDER BY id ASC
                            """)
                    .params(ctx.highSchoolId, ctx.schoolYearId, scenarioName)
                    .query(Long.class).optional().orElse(null);

            if (scenarioId != null) {
                Object[][] draftSecs = {
                    {"GEOM", "01", "P1", "showcase.t01@a.test", "201", 28},
                    {"ENG10", "01", "P2", "showcase.t03@a.test", "110", 28},
                    {"CHEM1", "01", "P3", "showcase.t05@a.test", "302", 28},
                    {"ALG2", "01", "P4", "showcase.t02@a.test", "205", 28},
                    {"ENG11", "01", "P5", "showcase.t04@a.test", "114", 28},
                    {"USHIST", "01", "P6", "showcase.t06@a.test", "218", 28}
                };
                Map<String, Long> draftSecIds = new HashMap<>();
                for (Object[] ds : draftSecs) {
                    Long cid = ctx.courseIds.get(ds[0]);
                    Long tid = ctx.userIds.get(ds[3]);
                    if (cid == null || tid == null) {
                        continue;
                    }
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.scenario_sections
                                        WHERE scenario_id = ? AND course_id = ? AND section_number = ?
                                    )
                                        INSERT INTO dbo.scenario_sections (
                                            scenario_id, course_id, section_number, bell_period_id,
                                            teacher_user_id, room, max_seats
                                        )
                                        SELECT ?, ?, ?, bp.id, ?, ?, ?
                                        FROM dbo.bell_schedules bs
                                        JOIN dbo.bell_periods bp ON bp.bell_schedule_id = bs.id AND bp.code = ?
                                        WHERE bs.school_id = ? AND bs.school_year_id = ? AND bs.name = N'Regular Bell'
                                    """)
                            .params(scenarioId, cid, ds[1],
                                    scenarioId, cid, ds[1], tid, ds[4], ds[5],
                                    ds[2], ctx.highSchoolId, ctx.schoolYearId)
                            .update();
                    Long ssid = db.sql("""
                                    SELECT TOP (1) id FROM dbo.scenario_sections
                                    WHERE scenario_id = ? AND course_id = ? AND section_number = ?
                                    """)
                            .params(scenarioId, cid, ds[1])
                            .query(Long.class).optional().orElse(null);
                    if (ssid != null) {
                        draftSecIds.put((String) ds[0], ssid);
                    }
                }

                Set<String> existingPl = new HashSet<>(db.sql("""
                                SELECT CONCAT(student_id, ':', scenario_section_id)
                                FROM dbo.scenario_placements
                                WHERE scenario_id = ?
                                """)
                        .param(scenarioId).query(String.class).list());
                List<long[]> missingPl = new ArrayList<>();
                for (int i = 0; i < 15; i++) {
                    Long stuId = ctx.studentIds.get("A-" + (2001 + i));
                    if (stuId == null) {
                        continue;
                    }
                    for (String code : List.of("GEOM", "ENG10")) {
                        Long ssid = draftSecIds.get(code);
                        if (ssid != null && !existingPl.contains(stuId + ":" + ssid)) {
                            missingPl.add(new long[] {scenarioId, stuId, ssid});
                        }
                    }
                }
                if (!missingPl.isEmpty()) {
                    jt.batchUpdate("""
                            INSERT INTO dbo.scenario_placements (scenario_id, student_id, scenario_section_id, placement_status)
                            VALUES (?, ?, ?, N'placed')
                            """,
                            missingPl,
                            BATCH_SIZE,
                            (ps, row) -> {
                                ps.setLong(1, row[0]);
                                ps.setLong(2, row[1]);
                                ps.setLong(3, row[2]);
                            });
                }
            }
        }
    }

    // ---- 4. Live Multi-Week & Today's Attendance + 6 Pending Excuses (V007) ------------------------

    private static void seedAttendance(SeedContext ctx, JdbcClient db, JdbcTemplate jt) {
        // Load existing non-instructional dates (e.g., forgiven_weather snow days) so we never place attendance on them.
        Set<LocalDate> blockedDates = new HashSet<>(db.sql("""
                        SELECT calendar_date
                        FROM dbo.calendar_days
                        WHERE school_year_id = ?
                          AND school_id IS NULL
                          AND day_type IN (N'forgiven_weather', N'forgiven_waiver', N'no_school', N'staff_only')
                        """)
                .param(ctx.schoolYearId)
                .query((rs, n) -> rs.getDate(1).toLocalDate())
                .list());

        // Collect last 10 instructional weekdays before today, plus today itself.
        List<LocalDate> dates = new ArrayList<>(11);
        LocalDate cursor = ctx.today.minusDays(1);
        while (dates.size() < 10 && !cursor.isBefore(YEAR_START)) {
            DayOfWeek dow = cursor.getDayOfWeek();
            if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY && !blockedDates.contains(cursor)) {
                dates.add(cursor);
            }
            cursor = cursor.minusDays(1);
        }
        Collections.reverse(dates);
        dates.add(ctx.today);

        // Ensure all 11 dates have calendar_days rows (preserving any existing count_day/instructional rows).
        for (LocalDate d : dates) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.calendar_days
                                WHERE school_year_id = ? AND school_id IS NULL AND calendar_date = ?
                            )
                                INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type, label, instructional_minutes)
                                VALUES (?, NULL, ?, N'instructional', N'Regular Instructional Day', 375)
                            """)
                    .params(ctx.schoolYearId, Date.valueOf(d), ctx.schoolYearId, Date.valueOf(d))
                    .update();
        }

        // Load attendance_code IDs.
        Map<String, Long> codeIds = new HashMap<>();
        db.sql("SELECT code, id FROM dbo.attendance_codes WHERE active = 1")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                .list()
                .forEach(e -> codeIds.put(e.getKey(), e.getValue()));

        Long presentCodeId = codeIds.get("P");
        Long tardyCodeId = codeIds.get("T");
        Long excusedCodeId = codeIds.get("E");
        Long unexcusedCodeId = codeIds.get("A");
        if (presentCodeId == null || tardyCodeId == null || excusedCodeId == null || unexcusedCodeId == null) {
            return;
        }

        Long clerkId = ctx.userIds.getOrDefault("clerk.a@a.test", ctx.userIds.get("admin@a.test"));

        // Higher-absence cohort so EWS, chronic absenteeism, and Attendance Desk have realistic flagged students.
        Set<String> chronicWatchSis = Set.of(
                "A-2004", "A-2011", "A-2019", "A-2027", "A-2034", "A-2042", "A-2050", "A-2058");

        // Load existing showcase attendance_records & daily_attendances keys once for O(1) idempotency.
        LocalDate minDate = dates.getFirst();
        LocalDate maxDate = dates.getLast();
        Set<String> existingAr = new HashSet<>(db.sql("""
                        SELECT CONCAT(ar.student_id, ':', ar.section_id, ':', CONVERT(VARCHAR(10), ar.attendance_date, 23))
                        FROM dbo.attendance_records ar
                        JOIN dbo.students st ON st.id = ar.student_id
                        WHERE st.sis_id LIKE N'A-2%' AND ar.attendance_date BETWEEN ? AND ?
                        """)
                .params(Date.valueOf(minDate), Date.valueOf(maxDate))
                .query(String.class).list());

        Set<String> existingDa = new HashSet<>(db.sql("""
                        SELECT CONCAT(da.student_id, ':', CONVERT(VARCHAR(10), da.attendance_date, 23))
                        FROM dbo.daily_attendances da
                        JOIN dbo.students st ON st.id = da.student_id
                        WHERE st.sis_id LIKE N'A-2%' AND da.attendance_date BETWEEN ? AND ?
                        """)
                .params(Date.valueOf(minDate), Date.valueOf(maxDate))
                .query(String.class).list());

        record ArRow(
                long studentId, long sectionId, long schoolId, LocalDate date, long codeId,
                int minsPresent, int minsPossible, String source, Long recorderId, boolean clerkLocked) {}
        record DaRow(
                long studentId, long homeSchoolId, LocalDate date, String status,
                int minsPresent, int minsScheduled, BigDecimal ratio) {}

        List<ArRow> arBatch = new ArrayList<>();
        List<DaRow> daBatch = new ArrayList<>();
        Map<String, Integer> submissionCounts = new HashMap<>(); // sectionId:date -> count

        for (LocalDate day : dates) {
            String dayStr = day.toString();
            for (Map.Entry<String, Long> stEntry : ctx.studentIds.entrySet()) {
                String sisId = stEntry.getKey();
                long studentId = stEntry.getValue();
                long homeSchoolId = ctx.studentSchoolIds.get(sisId);
                List<String> secKeys = ctx.studentSectionKeys.getOrDefault(sisId, List.of());
                if (secKeys.isEmpty()) {
                    continue;
                }

                // Deterministic roll per student-day: ~92% P, ~3% T, ~3% E, ~2% A (higher for chronic cohort).
                int roll = ctx.rng.nextInt(100);
                String dayOutcome;
                if (chronicWatchSis.contains(sisId)) {
                    if (roll < 74) {
                        dayOutcome = "P";
                    } else if (roll < 83) {
                        dayOutcome = "T";
                    } else if (roll < 90) {
                        dayOutcome = "E";
                    } else {
                        dayOutcome = "A";
                    }
                } else {
                    if (roll < 92) {
                        dayOutcome = "P";
                    } else if (roll < 95) {
                        dayOutcome = "T";
                    } else if (roll < 98) {
                        dayOutcome = "E";
                    } else {
                        dayOutcome = "A";
                    }
                }

                int totalPresent = 0;
                int totalScheduled = 0;
                boolean isElem = homeSchoolId == ctx.elemSchoolId;
                int periodIdx = 0;

                for (String secKey : secKeys) {
                    Long secId = ctx.sectionIds.get(secKey);
                    if (secId == null) {
                        continue;
                    }
                    int minsPossible = isElem ? 360 : ("ROBOT1-01".equals(secKey) ? 120 : 55);
                    String periodCode = dayOutcome;
                    // For HS tardies, only period 1 is marked T and remaining periods are P.
                    if ("T".equals(dayOutcome) && periodIdx > 0) {
                        periodCode = "P";
                    }
                    int minsPresent = switch (periodCode) {
                        case "P" -> minsPossible;
                        case "T" -> Math.max(0, minsPossible - 10);
                        default -> 0;
                    };
                    totalPresent += minsPresent;
                    totalScheduled += minsPossible;

                    long codeId = switch (periodCode) {
                        case "T" -> tardyCodeId;
                        case "E" -> excusedCodeId;
                        case "A" -> unexcusedCodeId;
                        default -> presentCodeId;
                    };
                    boolean locked = "E".equals(periodCode);
                    String source = locked ? "clerk" : "teacher";
                    String tEmail = ctx.sectionTeacherEmail.getOrDefault(secKey, "teacher.a@a.test");
                    Long recorderId = locked ? clerkId : ctx.userIds.getOrDefault(tEmail, clerkId);
                    long markSchoolId = "ROBOT1-01".equals(secKey) && ctx.cteSchoolId != null
                            ? ctx.cteSchoolId : homeSchoolId;

                    String arKey = studentId + ":" + secId + ":" + dayStr;
                    if (!existingAr.contains(arKey)) {
                        arBatch.add(new ArRow(studentId, secId, markSchoolId, day, codeId,
                                minsPresent, minsPossible, source, recorderId, locked));
                    }
                    String subKey = secId + ":" + dayStr;
                    submissionCounts.merge(subKey, 1, Integer::sum);
                    periodIdx++;
                }

                String daKey = studentId + ":" + dayStr;
                if (!existingDa.contains(daKey) && totalScheduled > 0) {
                    String dailyStatus = switch (dayOutcome) {
                        case "T" -> "tardy";
                        case "E" -> "absent_excused";
                        case "A" -> "absent_unexcused";
                        default -> "present";
                    };
                    BigDecimal ratio = BigDecimal.valueOf(totalPresent)
                            .divide(BigDecimal.valueOf(totalScheduled), 4, RoundingMode.HALF_UP);
                    daBatch.add(new DaRow(studentId, homeSchoolId, day, dailyStatus, totalPresent, totalScheduled, ratio));
                }
            }
        }

        Timestamp nowTs = Timestamp.valueOf(utc(ctx.now));
        if (!arBatch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.attendance_records (
                        student_id, section_id, school_id, attendance_date, attendance_code_id,
                        minutes_present, minutes_possible, source, recorded_by_user_id,
                        clerk_locked, locked_by_user_id, locked_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    arBatch,
                    BATCH_SIZE,
                    (ps, r) -> {
                        ps.setLong(1, r.studentId());
                        ps.setLong(2, r.sectionId());
                        ps.setLong(3, r.schoolId());
                        ps.setDate(4, Date.valueOf(r.date()));
                        ps.setLong(5, r.codeId());
                        ps.setInt(6, r.minsPresent());
                        ps.setInt(7, r.minsPossible());
                        ps.setString(8, r.source());
                        if (r.recorderId() != null) {
                            ps.setLong(9, r.recorderId());
                        } else {
                            ps.setNull(9, Types.BIGINT);
                        }
                        boolean lock = r.clerkLocked() && clerkId != null;
                        ps.setBoolean(10, lock);
                        if (lock) {
                            ps.setLong(11, clerkId);
                            ps.setTimestamp(12, nowTs);
                        } else {
                            ps.setNull(11, Types.BIGINT);
                            ps.setNull(12, Types.TIMESTAMP);
                        }
                    });
        }

        if (!daBatch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.daily_attendances (
                        student_id, home_school_id, attendance_date, daily_status,
                        minutes_present, minutes_scheduled, attendance_ratio, computed_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    daBatch,
                    BATCH_SIZE,
                    (ps, r) -> {
                        ps.setLong(1, r.studentId());
                        ps.setLong(2, r.homeSchoolId());
                        ps.setDate(3, Date.valueOf(r.date()));
                        ps.setString(4, r.status());
                        ps.setInt(5, r.minsPresent());
                        ps.setInt(6, r.minsScheduled());
                        ps.setBigDecimal(7, r.ratio());
                        ps.setTimestamp(8, nowTs);
                    });
        }

        // Batch-insert attendance_submissions for seeded sections/dates (leave CS1-02 today unsubmitted for To-Do realism).
        Set<String> existingSubs = new HashSet<>(db.sql("""
                        SELECT CONCAT(section_id, ':', CONVERT(VARCHAR(10), attendance_date, 23))
                        FROM dbo.attendance_submissions
                        WHERE attendance_date BETWEEN ? AND ?
                        """)
                .params(Date.valueOf(minDate), Date.valueOf(maxDate))
                .query(String.class).list());

        Long skipSubSecId = ctx.sectionIds.get("CS1-02");
        Long defaultSubmitterId = ctx.userIds.getOrDefault("showcase.t01@a.test", clerkId);
        record SubRow(long sectionId, LocalDate date, long submitterId, int count) {}
        List<SubRow> subBatch = new ArrayList<>();
        for (Map.Entry<String, Integer> e : submissionCounts.entrySet()) {
            if (existingSubs.contains(e.getKey())) {
                continue;
            }
            String[] parts = e.getKey().split(":", 2);
            long secId = Long.parseLong(parts[0]);
            LocalDate d = LocalDate.parse(parts[1]);
            if (skipSubSecId != null && secId == skipSubSecId && d.equals(ctx.today)) {
                continue;
            }
            if (defaultSubmitterId != null) {
                subBatch.add(new SubRow(secId, d, defaultSubmitterId, e.getValue()));
            }
        }
        if (!subBatch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.attendance_submissions (section_id, attendance_date, submitted_by_user_id, student_count)
                    VALUES (?, ?, ?, ?)
                    """,
                    subBatch,
                    BATCH_SIZE,
                    (ps, s) -> {
                        ps.setLong(1, s.sectionId());
                        ps.setDate(2, Date.valueOf(s.date()));
                        ps.setLong(3, s.submitterId());
                        ps.setInt(4, s.count());
                    });
        }

        // Seed 6 pending guardian absence excuses (dbo.absence_excuses) for /attendance/excuses live approval queue.
        Object[][] excuses = {
            {"A-2002", ctx.today, ctx.today, "medical", "Orthodontist follow-up appointment during morning periods."},
            {"A-2015", ctx.today, ctx.today, "illness", "Mild fever and sore throat; resting at home today."},
            {"A-2024", ctx.today.plusDays(1), ctx.today.plusDays(1), "family", "Out-of-town family bereavement travel."},
            {"A-2046", ctx.today.plusDays(1), ctx.today.plusDays(2), "college_visit", "Scheduled Michigan State University campus tour."},
            {"A-2063", ctx.today, ctx.today, "illness", "Stomach bug overnight; keeping student home for 24 hours."},
            {"A-2079", ctx.today.plusDays(2), ctx.today.plusDays(2), "medical", "Pediatric vision and routine physical exam."}
        };
        for (Object[] ex : excuses) {
            String sisId = (String) ex[0];
            Long stuId = ctx.studentIds.get(sisId);
            Long schId = ctx.studentSchoolIds.get(sisId);
            if (stuId == null || schId == null) {
                continue;
            }
            LocalDate start = (LocalDate) ex[1];
            LocalDate end = (LocalDate) ex[2];
            String guardianName = ctx.primaryGuardianNameBySisId.getOrDefault(sisId, "Parent Guardian");
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.absence_excuses
                                WHERE student_id = ? AND reason_category = ? AND reason_note = ?
                            )
                                INSERT INTO dbo.absence_excuses (
                                    student_id, school_id, start_date, end_date,
                                    reason_category, reason_note, submitted_by_name, status
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, N'pending')
                            """)
                    .params(stuId, ex[3], ex[4],
                            stuId, schId, Date.valueOf(start), Date.valueOf(end),
                            ex[3], ex[4], guardianName)
                    .update();
        }
    }

    // ---- 5. Rich Gradebook, Assignments, Scores & Historical Transcripts (V009) --------------------

    private static void seedGradebookAndTranscripts(SeedContext ctx, JdbcClient db, JdbcTemplate jt) {
        List<String> gbSections = List.of(
                "ALG1-01", "GEOM-01", "ALG2-02", "ENG9-01", "ENG10-01", "ENG11-03", "BIO1-01", "USHIST-01");

        String[][] categories = {
            {"Homework", "20.000", "10"},
            {"Quizzes", "30.000", "20"},
            {"Assessments", "50.000", "30"}
        };

        Object[][] assignmentTemplates = {
            {"Homework", "Unit 1 Practice Set A", "20.00", LocalDate.of(2026, 9, 10), 10},
            {"Homework", "Unit 2 Guided Problem Set", "20.00", LocalDate.of(2026, 9, 24), 20},
            {"Quizzes", "Checkpoint Quiz 1", "30.00", LocalDate.of(2026, 9, 18), 30},
            {"Quizzes", "Mid-Quarter Mastery Quiz", "30.00", LocalDate.of(2026, 10, 6), 40},
            {"Assessments", "Unit 1 Summative Exam", "100.00", LocalDate.of(2026, 10, 2), 50},
            {"Assessments", "Quarter 1 Performance Task", "100.00", LocalDate.of(2026, 10, 22), 60}
        };

        record AssignmentRef(long id, String categoryName, BigDecimal pointsPossible) {}
        Map<String, List<AssignmentRef>> assignmentsBySec = new LinkedHashMap<>();

        for (String secKey : gbSections) {
            Long secId = ctx.sectionIds.get(secKey);
            if (secId == null) {
                continue;
            }
            Long teacherId = ctx.userIds.getOrDefault(
                    ctx.sectionTeacherEmail.getOrDefault(secKey, "showcase.t01@a.test"),
                    ctx.userIds.get("admin@a.test"));

            Map<String, Long> catIds = new HashMap<>();
            for (String[] cat : categories) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.assignment_categories
                                    WHERE section_id = ? AND name = ? AND active = 1
                                )
                                    INSERT INTO dbo.assignment_categories (section_id, name, weight_percent, sort_order, active)
                                    VALUES (?, ?, ?, ?, 1)
                                """)
                        .params(secId, cat[0], secId, cat[0], new BigDecimal(cat[1]), Integer.parseInt(cat[2]))
                        .update();
                Long cid = db.sql("""
                                SELECT TOP (1) id FROM dbo.assignment_categories
                                WHERE section_id = ? AND name = ? AND active = 1
                                """)
                        .params(secId, cat[0]).query(Long.class).single();
                catIds.put(cat[0], cid);
            }

            List<AssignmentRef> secAssignments = new ArrayList<>();
            for (Object[] at : assignmentTemplates) {
                String catName = (String) at[0];
                String title = secKey.split("-")[0] + " - " + at[1];
                BigDecimal pts = new BigDecimal((String) at[2]);
                LocalDate due = (LocalDate) at[3];
                int sort = (Integer) at[4];
                Long catId = catIds.get(catName);

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.assignments
                                    WHERE section_id = ? AND grading_period_id = ? AND title = ?
                                )
                                    INSERT INTO dbo.assignments (
                                        section_id, grading_period_id, category_id, title, points_possible,
                                        due_date, published, published_at, created_by_user_id, sort_order, active
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?, ?, 1)
                                """)
                        .params(secId, ctx.q1PeriodId, title,
                                secId, ctx.q1PeriodId, catId, title, pts,
                                Date.valueOf(due), utc(ctx.now.minus(5, ChronoUnit.DAYS)), teacherId, sort)
                        .update();

                Long aid = db.sql("""
                                SELECT TOP (1) id FROM dbo.assignments
                                WHERE section_id = ? AND grading_period_id = ? AND title = ?
                                """)
                        .params(secId, ctx.q1PeriodId, title).query(Long.class).single();
                secAssignments.add(new AssignmentRef(aid, catName, pts));
            }
            assignmentsBySec.put(secKey, secAssignments);
        }

        // Load existing gradebook_scores & term_marks for showcase students.
        Set<String> existingScores = new HashSet<>(db.sql("""
                        SELECT CONCAT(gs.assignment_id, ':', gs.student_id)
                        FROM dbo.gradebook_scores gs
                        JOIN dbo.students st ON st.id = gs.student_id
                        WHERE st.sis_id LIKE N'A-2%'
                        """)
                .query(String.class).list());
        Set<String> existingMarks = new HashSet<>(db.sql("""
                        SELECT CONCAT(tm.student_id, ':', tm.section_id)
                        FROM dbo.term_marks tm
                        JOIN dbo.students st ON st.id = tm.student_id
                        WHERE st.sis_id LIKE N'A-2%' AND tm.grading_period_id = ?
                        """)
                .param(ctx.q1PeriodId).query(String.class).list());

        Set<String> strugglingSis = Set.of("A-2004", "A-2011", "A-2019", "A-2027", "A-2034", "A-2042");

        record ScoreRow(long assignmentId, long studentId, BigDecimal rawScore, String statusCode, Long recorderId) {}
        record MarkRow(
                long studentId, long sectionId, BigDecimal pct, String letter, BigDecimal gpa,
                BigDecimal creditsEarned, String comment, Long posterId) {}

        List<ScoreRow> scoreBatch = new ArrayList<>();
        List<MarkRow> markBatch = new ArrayList<>();

        for (String secKey : gbSections) {
            Long secId = ctx.sectionIds.get(secKey);
            List<AssignmentRef> secAssignments = assignmentsBySec.get(secKey);
            if (secId == null || secAssignments == null) {
                continue;
            }
            Long teacherId = ctx.userIds.getOrDefault(
                    ctx.sectionTeacherEmail.getOrDefault(secKey, "showcase.t01@a.test"),
                    ctx.userIds.get("admin@a.test"));

            // Find all showcase students enrolled in this section.
            for (Map.Entry<String, List<String>> en : ctx.studentSectionKeys.entrySet()) {
                String sisId = en.getKey();
                if (!en.getValue().contains(secKey)) {
                    continue;
                }
                Long studentId = ctx.studentIds.get(sisId);
                if (studentId == null) {
                    continue;
                }

                // Student base aptitude 62-97% (lower for struggling cohort so EWS failing_course_count aligns).
                int basePct = strugglingSis.contains(sisId)
                        ? 54 + ctx.rng.nextInt(14)
                        : 73 + ctx.rng.nextInt(25);

                BigDecimal earnedSum = BigDecimal.ZERO;
                BigDecimal possibleSum = BigDecimal.ZERO;

                for (AssignmentRef a : secAssignments) {
                    int specialRoll = ctx.rng.nextInt(100);
                    String statusCode;
                    BigDecimal rawScore;
                    if (specialRoll < 5) {
                        statusCode = "missing";
                        rawScore = null;
                    } else if (specialRoll < 10) {
                        statusCode = "late";
                        int pct = Math.max(55, Math.min(95, basePct - 6 + ctx.rng.nextInt(11)));
                        rawScore = a.pointsPossible()
                                .multiply(BigDecimal.valueOf(pct))
                                .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
                    } else {
                        statusCode = "scored";
                        int pct = Math.max(55, Math.min(100, basePct - 5 + ctx.rng.nextInt(11)));
                        rawScore = a.pointsPossible()
                                .multiply(BigDecimal.valueOf(pct))
                                .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
                    }

                    possibleSum = possibleSum.add(a.pointsPossible());
                    if (rawScore != null) {
                        earnedSum = earnedSum.add(rawScore);
                    }

                    if (!existingScores.contains(a.id() + ":" + studentId)) {
                        scoreBatch.add(new ScoreRow(a.id(), studentId, rawScore, statusCode, teacherId));
                    }
                }

                if (!existingMarks.contains(studentId + ":" + secId) && possibleSum.compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal pct = earnedSum.multiply(BigDecimal.valueOf(100))
                            .divide(possibleSum, 3, RoundingMode.HALF_UP);
                    GradeLetter gl = letterFromPercentage(pct);
                    BigDecimal earnedCredits = "F".equals(gl.letter())
                            ? new BigDecimal("0.00") : new BigDecimal("0.50");
                    String comment = pct.compareTo(new BigDecimal("90.000")) >= 0
                            ? "Strong mastery of Q1 standards and consistent participation."
                            : pct.compareTo(new BigDecimal("75.000")) >= 0
                                    ? "Steady progress; regular homework review continues to reinforce concepts."
                                    : "Needs targeted review of missing assignments and quiz corrections.";
                    markBatch.add(new MarkRow(studentId, secId, pct, gl.letter(), gl.gpa(), earnedCredits, comment, teacherId));
                }
            }
        }

        if (!scoreBatch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code, recorded_by_user_id)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    scoreBatch,
                    BATCH_SIZE,
                    (ps, r) -> {
                        ps.setLong(1, r.assignmentId());
                        ps.setLong(2, r.studentId());
                        if (r.rawScore() != null) {
                            ps.setBigDecimal(3, r.rawScore());
                        } else {
                            ps.setNull(3, Types.DECIMAL);
                        }
                        ps.setString(4, r.statusCode());
                        if (r.recorderId() != null) {
                            ps.setLong(5, r.recorderId());
                        } else {
                            ps.setNull(5, Types.BIGINT);
                        }
                    });
        }

        Timestamp postedTs = Timestamp.valueOf(utc(ctx.now.minus(2, ChronoUnit.DAYS)));
        if (!markBatch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.term_marks (
                        student_id, section_id, grading_period_id, school_year_id, school_id,
                        percentage, letter_grade, gpa_points, credits_attempted, credits_earned,
                        comment, status, posted_by_user_id, posted_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'posted', ?, ?)
                    """,
                    markBatch,
                    BATCH_SIZE,
                    (ps, m) -> {
                        ps.setLong(1, m.studentId());
                        ps.setLong(2, m.sectionId());
                        ps.setLong(3, ctx.q1PeriodId);
                        ps.setLong(4, ctx.schoolYearId);
                        ps.setLong(5, ctx.highSchoolId);
                        ps.setBigDecimal(6, m.pct());
                        ps.setString(7, m.letter());
                        ps.setBigDecimal(8, m.gpa());
                        ps.setBigDecimal(9, new BigDecimal("0.50"));
                        ps.setBigDecimal(10, m.creditsEarned());
                        ps.setString(11, m.comment());
                        if (m.posterId() != null) {
                            ps.setLong(12, m.posterId());
                        } else {
                            ps.setNull(12, Types.BIGINT);
                        }
                        ps.setTimestamp(13, postedTs);
                    });
        }

        // Seed posted historical transcript_entries for Grades 10-12 (A-2016..A-2060).
        Set<String> existingTx = new HashSet<>(db.sql("""
                        SELECT te.student_id, te.course_code, te.term_label
                        FROM dbo.transcript_entries te
                        JOIN dbo.students st ON st.id = te.student_id
                        WHERE st.sis_id LIKE N'A-2%'
                        """)
                .query((rs, n) -> rs.getLong(1) + ":" + rs.getString(2) + ":" + rs.getString(3))
                .list());

        Long registrarId = ctx.userIds.getOrDefault("registrar.a@a.test", ctx.userIds.get("admin@a.test"));

        String[][] gr9Hist = {
            {"ALG1", "Algebra I", "02052", "math", "09", "1.00"},
            {"ENG9", "English 9", "01001", "ela", "09", "1.00"},
            {"BIO1", "Biology", "03051", "science", "09", "1.00"},
            {"WHIST", "World History", "04051", "social_studies", "09", "1.00"}
        };
        String[][] gr10Hist = {
            {"GEOM", "Geometry", "02072", "math", "10", "1.00"},
            {"ENG10", "English 10", "01002", "ela", "10", "1.00"},
            {"CHEM1", "Chemistry", "03101", "science", "10", "1.00"},
            {"SPAN1", "Spanish I", "24052", "world_language", "10", "1.00"}
        };
        String[][] gr11Hist = {
            {"ALG2", "Algebra II", "02056", "math", "11", "1.00"},
            {"ENG11", "English 11", "01003", "ela", "11", "1.00"},
            {"USHIST", "U.S. History", "04101", "social_studies", "11", "1.00"},
            {"PEHLTH", "Physical Education & Health", "08001", "pe_health", "11", "1.00"},
            {"VPART1", "Studio Visual Arts", "05154", "vp_arts", "11", "1.00"}
        };

        record TxRow(
                long studentId, String code, String title, String sced, String subject, String gradeLvl,
                String termLabel, String letter, BigDecimal pct, BigDecimal gpa, BigDecimal weightedGpa,
                BigDecimal credits, String courseLevel) {}
        List<TxRow> txBatch = new ArrayList<>();

        for (int i = 15; i < 60; i++) {
            String sisId = "A-" + (2001 + i);
            Long stuId = ctx.studentIds.get(sisId);
            if (stuId == null) {
                continue;
            }
            String currentGrade = ctx.studentGrades.get(sisId);
            int basePct = strugglingSis.contains(sisId) ? 68 + ctx.rng.nextInt(12) : 78 + ctx.rng.nextInt(20);

            List<Object[]> coursesToPost = new ArrayList<>();
            if ("10".equals(currentGrade)) {
                for (String[] r : gr9Hist) {
                    coursesToPost.add(new Object[] {r, "2025-26 Full Year"});
                }
            } else if ("11".equals(currentGrade)) {
                for (String[] r : gr9Hist) {
                    coursesToPost.add(new Object[] {r, "2024-25 Full Year"});
                }
                for (String[] r : gr10Hist) {
                    coursesToPost.add(new Object[] {r, "2025-26 Full Year"});
                }
            } else if ("12".equals(currentGrade)) {
                for (String[] r : gr9Hist) {
                    coursesToPost.add(new Object[] {r, "2023-24 Full Year"});
                }
                for (String[] r : gr10Hist) {
                    coursesToPost.add(new Object[] {r, "2024-25 Full Year"});
                }
                for (String[] r : gr11Hist) {
                    coursesToPost.add(new Object[] {r, "2025-26 Full Year"});
                }
            }

            for (Object[] item : coursesToPost) {
                String[] c = (String[]) item[0];
                String termLabel = (String) item[1];
                if (existingTx.contains(stuId + ":" + c[0] + ":" + termLabel)) {
                    continue;
                }
                int scorePct = Math.max(62, Math.min(99, basePct - 4 + ctx.rng.nextInt(9)));
                BigDecimal pct = BigDecimal.valueOf(scorePct).setScale(3, RoundingMode.HALF_UP);
                GradeLetter gl = letterFromPercentage(pct);
                boolean honors = ("ENG11".equals(c[0]) || "CHEM1".equals(c[0])) && scorePct >= 88;
                BigDecimal weighted = honors ? gl.gpa().add(new BigDecimal("0.500")) : gl.gpa();
                txBatch.add(new TxRow(
                        stuId, c[0], c[1], c[2], c[3], c[4], termLabel,
                        gl.letter(), pct, gl.gpa(), weighted, new BigDecimal(c[5]),
                        honors ? "honors" : "regular"));
            }
        }

        if (!txBatch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.transcript_entries (
                        student_id, school_year_id, school_id, course_code, course_title, sced_code,
                        subject_area, grade_level, term_label, letter_grade, percentage,
                        gpa_points, weighted_gpa_points, credits_attempted, credits_earned,
                        course_level, is_transfer, status, posted_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, N'posted', ?)
                    """,
                    txBatch,
                    BATCH_SIZE,
                    (ps, t) -> {
                        ps.setLong(1, t.studentId());
                        ps.setLong(2, ctx.schoolYearId);
                        ps.setLong(3, ctx.highSchoolId);
                        ps.setString(4, t.code());
                        ps.setString(5, t.title());
                        ps.setString(6, t.sced());
                        ps.setString(7, t.subject());
                        ps.setString(8, t.gradeLvl());
                        ps.setString(9, t.termLabel());
                        ps.setString(10, t.letter());
                        ps.setBigDecimal(11, t.pct());
                        ps.setBigDecimal(12, t.gpa());
                        ps.setBigDecimal(13, t.weightedGpa());
                        ps.setBigDecimal(14, t.credits());
                        ps.setBigDecimal(15, t.credits());
                        ps.setString(16, t.courseLevel());
                        if (registrarId != null) {
                            ps.setLong(17, registrarId);
                        } else {
                            ps.setNull(17, Types.BIGINT);
                        }
                    });
        }
    }

    // ---- 6. K-5 Standards Gradebook & Multilingual Report Cards (V020) -----------------------------

    private static void seedStandardsAndReportCards(
            DataSource ds, SeedContext ctx, JdbcClient db, JdbcTemplate jt) {
        // Load existing reporting standards from MI-G5-DEMO (seeded by RichModuleDemoSeeder).
        record StdInfo(long id, String code, String domainCode, long domainId, String labelEn) {}
        List<StdInfo> standards = db.sql("""
                        SELECT rs.id, rs.code, sd.code AS domain_code, sd.id AS domain_id, rs.label_en
                        FROM dbo.reporting_standards rs
                        JOIN dbo.standards_domains sd ON sd.id = rs.domain_id
                        JOIN dbo.standards_frameworks f ON f.id = sd.framework_id
                        WHERE f.code = N'MI-G5-DEMO' AND rs.active = 1
                        ORDER BY sd.sort_order ASC, rs.sort_order ASC
                        """)
                .query((rs, n) -> new StdInfo(
                        rs.getLong("id"), rs.getString("code"), rs.getString("domain_code"),
                        rs.getLong("domain_id"), rs.getString("label_en")))
                .list();
        if (standards.isEmpty()) {
            return;
        }

        // Map HRK, HR1, HR2, HR3, HR4 to the existing domains so K-5 standards gradebook surfaces them cleanly.
        Set<Long> domainIds = new HashSet<>();
        standards.forEach(s -> domainIds.add(s.domainId()));
        for (String hrCode : List.of("HRK", "HR1", "HR2", "HR3", "HR4")) {
            Long cid = ctx.courseIds.get(hrCode);
            if (cid == null) {
                continue;
            }
            for (Long did : domainIds) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.course_standard_domains
                                    WHERE course_id = ? AND domain_id = ? AND applies_to_grade_level IS NULL
                                )
                                    INSERT INTO dbo.course_standard_domains (course_id, domain_id, applies_to_grade_level, active)
                                    VALUES (?, ?, NULL, 1)
                                """)
                        .params(cid, did, cid, did)
                        .update();
            }
        }

        // Create 2 published evidence items per homeroom section (HRK-01, HR1-01, HR2-01, HR3-01) covering A-2061..A-2085.
        Long adminId = ctx.userIds.get("admin@a.test");
        if (adminId == null) {
            return;
        }
        Map<String, Long> stdIdByCode = new HashMap<>();
        standards.forEach(s -> stdIdByCode.put(s.code(), s.id()));

        List<String> targetElemSections = List.of("HRK-01", "HR1-01", "HR2-01", "HR3-01");
        record EvRef(long itemId, long standardId, String standardCode) {}
        Map<String, List<EvRef>> evidenceBySec = new HashMap<>();

        Object[][] evDefs = {
            {"Q1 Literacy Reading Response Check", LocalDate.of(2026, 10, 9), "ELA.5.RL1"},
            {"Q1 Math Operations & Reasoning Check", LocalDate.of(2026, 10, 16), "MATH.5.NBT"}
        };

        for (String secKey : targetElemSections) {
            Long secId = ctx.sectionIds.get(secKey);
            if (secId == null) {
                continue;
            }
            Long teacherId = ctx.userIds.getOrDefault(ctx.sectionTeacherEmail.get(secKey), adminId);
            List<EvRef> refs = new ArrayList<>();
            for (Object[] ed : evDefs) {
                String title = secKey + ": " + ed[0];
                Long stdId = stdIdByCode.get((String) ed[2]);
                if (stdId == null) {
                    continue;
                }
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.standards_evidence_items
                                    WHERE section_id = ? AND grading_period_id = ? AND title = ?
                                )
                                    INSERT INTO dbo.standards_evidence_items (
                                        section_id, grading_period_id, title, evidence_date,
                                        published_to_portal, published_at, created_by_user_id, active
                                    )
                                    VALUES (?, ?, ?, ?, 1, ?, ?, 1)
                                """)
                        .params(secId, ctx.q1PeriodId, title,
                                secId, ctx.q1PeriodId, title, Date.valueOf((LocalDate) ed[1]),
                                utc(ctx.now.minus(3, ChronoUnit.DAYS)), teacherId)
                        .update();

                Long itemId = db.sql("""
                                SELECT TOP (1) id FROM dbo.standards_evidence_items
                                WHERE section_id = ? AND grading_period_id = ? AND title = ?
                                """)
                        .params(secId, ctx.q1PeriodId, title).query(Long.class).single();

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.standards_evidence_standards
                                    WHERE evidence_item_id = ? AND reporting_standard_id = ?
                                )
                                    INSERT INTO dbo.standards_evidence_standards (evidence_item_id, reporting_standard_id)
                                    VALUES (?, ?)
                                """)
                        .params(itemId, stdId, itemId, stdId)
                        .update();
                refs.add(new EvRef(itemId, stdId, (String) ed[2]));
            }
            evidenceBySec.put(secKey, refs);
        }

        // Score 25 elementary students (A-2061..A-2085) across evidence scores, term marks, and general narratives.
        Set<String> existingEvScores = new HashSet<>(db.sql("""
                        SELECT CONCAT(sc.evidence_item_id, ':', sc.reporting_standard_id, ':', sc.student_id)
                        FROM dbo.standards_evidence_scores sc
                        JOIN dbo.students st ON st.id = sc.student_id
                        WHERE st.sis_id BETWEEN N'A-2061' AND N'A-2085'
                        """)
                .query(String.class).list());
        Set<String> existingStdMarks = new HashSet<>(db.sql("""
                        SELECT CONCAT(tm.student_id, ':', tm.reporting_standard_id)
                        FROM dbo.standards_term_marks tm
                        JOIN dbo.students st ON st.id = tm.student_id
                        WHERE st.sis_id BETWEEN N'A-2061' AND N'A-2085' AND tm.grading_period_id = ?
                        """)
                .param(ctx.q1PeriodId).query(String.class).list());

        record EvScoreRow(long itemId, long stdId, long studentId, String prof, BigDecimal rank, String note, long userId) {}
        record StdTermRow(long studentId, long secId, long stdId, String prof, BigDecimal rank, long userId) {}

        List<EvScoreRow> evScoreBatch = new ArrayList<>();
        List<StdTermRow> stdMarkBatch = new ArrayList<>();
        Map<String, Map<String, String>> studentMarksBySis = new LinkedHashMap<>();

        for (int num = 2061; num <= 2085; num++) {
            String sisId = "A-" + num;
            Long stuId = ctx.studentIds.get(sisId);
            List<String> secs = ctx.studentSectionKeys.getOrDefault(sisId, List.of());
            if (stuId == null || secs.isEmpty()) {
                continue;
            }
            String secKey = secs.getFirst();
            Long secId = ctx.sectionIds.get(secKey);
            if (secId == null) {
                continue;
            }
            Long teacherId = ctx.userIds.getOrDefault(ctx.sectionTeacherEmail.get(secKey), adminId);

            // Evidence scores
            for (EvRef ev : evidenceBySec.getOrDefault(secKey, List.of())) {
                int rankVal = 2 + ctx.rng.nextInt(3); // 2, 3, or 4
                String prof = String.valueOf(rankVal);
                String key = ev.itemId() + ":" + ev.standardId() + ":" + stuId;
                if (!existingEvScores.contains(key)) {
                    evScoreBatch.add(new EvScoreRow(
                            ev.itemId(), ev.standardId(), stuId, prof,
                            BigDecimal.valueOf(rankVal).setScale(2, RoundingMode.HALF_UP),
                            rankVal >= 3 ? "Demonstrated clear proficiency with independent work."
                                    : "Building fluency with guided small-group practice.",
                            teacherId));
                }
            }

            // Term marks for all 6 reporting standards
            Map<String, String> markMap = new LinkedHashMap<>();
            for (StdInfo st : standards) {
                String prof;
                BigDecimal rank;
                if ("HABITS".equals(st.domainCode())) {
                    boolean consistent = ctx.rng.nextInt(10) < 8;
                    prof = consistent ? "C" : "D";
                    rank = consistent ? new BigDecimal("3.00") : new BigDecimal("2.00");
                } else {
                    int r = 2 + ctx.rng.nextInt(3);
                    prof = String.valueOf(r);
                    rank = BigDecimal.valueOf(r).setScale(2, RoundingMode.HALF_UP);
                }
                markMap.put(st.code(), prof);
                if (!existingStdMarks.contains(stuId + ":" + st.id())) {
                    stdMarkBatch.add(new StdTermRow(stuId, secId, st.id(), prof, rank, teacherId));
                }
            }
            studentMarksBySis.put(sisId, markMap);

            // General homeroom comment
            String firstName = ctx.studentFirstNames.get(sisId);
            String narrative = firstName + " shows curiosity and steady growth across reading, math, and collaborative classroom routines during Quarter 1.";
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.standards_domain_comments
                                WHERE student_id = ? AND section_id = ? AND grading_period_id = ? AND domain_id IS NULL
                            )
                                INSERT INTO dbo.standards_domain_comments (
                                    student_id, section_id, grading_period_id, domain_id,
                                    snippet_ids_json, free_text_en, translations_json, updated_by_user_id
                                )
                                VALUES (?, ?, ?, NULL, N'[]', ?, N'{}', ?)
                            """)
                    .params(stuId, secId, ctx.q1PeriodId, stuId, secId, ctx.q1PeriodId, narrative, teacherId)
                    .update();
        }

        Timestamp recTs = Timestamp.valueOf(utc(ctx.now.minus(3, ChronoUnit.DAYS)));
        if (!evScoreBatch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.standards_evidence_scores (
                        evidence_item_id, reporting_standard_id, student_id,
                        proficiency_code, numeric_rank, status_code, note, recorded_by_user_id, recorded_at
                    )
                    VALUES (?, ?, ?, ?, ?, N'scored', ?, ?, ?)
                    """,
                    evScoreBatch,
                    BATCH_SIZE,
                    (ps, r) -> {
                        ps.setLong(1, r.itemId());
                        ps.setLong(2, r.stdId());
                        ps.setLong(3, r.studentId());
                        ps.setString(4, r.prof());
                        ps.setBigDecimal(5, r.rank());
                        ps.setString(6, r.note());
                        ps.setLong(7, r.userId());
                        ps.setTimestamp(8, recTs);
                    });
        }

        Timestamp postTs = Timestamp.valueOf(utc(ctx.now.minus(2, ChronoUnit.DAYS)));
        if (!stdMarkBatch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.standards_term_marks (
                        student_id, section_id, grading_period_id, school_year_id, school_id,
                        reporting_standard_id, proficiency_code, numeric_rank, suggested_code,
                        is_override, accommodated_flag, status, posted_by_user_id, posted_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, N'posted', ?, ?)
                    """,
                    stdMarkBatch,
                    BATCH_SIZE,
                    (ps, m) -> {
                        ps.setLong(1, m.studentId());
                        ps.setLong(2, m.secId());
                        ps.setLong(3, ctx.q1PeriodId);
                        ps.setLong(4, ctx.schoolYearId);
                        ps.setLong(5, ctx.elemSchoolId);
                        ps.setLong(6, m.stdId());
                        ps.setString(7, m.prof());
                        ps.setBigDecimal(8, m.rank());
                        ps.setString(9, m.prof());
                        ps.setLong(10, m.userId());
                        ps.setTimestamp(11, postTs);
                    });
        }

        // Publish Q1 Multilingual K-5 Standards Report Card Run & 25 immutable snapshots (en, es, ar, bn).
        if (adminId == null) {
            return;
        }
        String runLabel = "Q1 2026-27 Showcase K-5 Multilingual Report Cards";
        LocalDateTime releaseAt = utc(ctx.now.minus(1, ChronoUnit.HOURS));
        Long runId = db.sql("""
                        SELECT TOP (1) id FROM dbo.report_card_runs
                        WHERE school_id = ? AND grading_period_id = ? AND run_label = ?
                        ORDER BY id ASC
                        """)
                .params(ctx.elemSchoolId, ctx.q1PeriodId, runLabel)
                .query(Long.class).optional().orElse(null);

        if (runId == null) {
            db.sql("""
                            INSERT INTO dbo.report_card_runs (
                                school_id, school_year_id, grading_period_id, run_kind, run_label,
                                status, portal_release_at, student_count, published_by_user_id, published_at
                            )
                            VALUES (?, ?, ?, N'report_card', ?, N'published', ?, 25, ?, ?)
                            """)
                    .params(ctx.elemSchoolId, ctx.schoolYearId, ctx.q1PeriodId, runLabel,
                            releaseAt, adminId, utc(ctx.now.minus(2, ChronoUnit.HOURS)))
                    .update();
            runId = db.sql("""
                            SELECT TOP (1) id FROM dbo.report_card_runs
                            WHERE school_id = ? AND grading_period_id = ? AND run_label = ?
                            ORDER BY id DESC
                            """)
                    .params(ctx.elemSchoolId, ctx.q1PeriodId, runLabel)
                    .query(Long.class).single();
        }

        Set<Long> existingSnaps = new HashSet<>(db.sql("""
                        SELECT student_id FROM dbo.report_card_snapshots
                        WHERE grading_period_id = ? AND card_kind = N'k5_standards'
                        """)
                .param(ctx.q1PeriodId).query(Long.class).list());

        ReportCardPublishingService publisher =
                new ReportCardPublishingService(new ReportCardAccessService(), Clock.systemUTC());
        LocalDate issuedDate = LocalDate.now(ZoneOffset.UTC);

        // Deterministic multilingual distribution across the 25 students: 13 en, 5 es, 4 ar, 3 bn.
        String[] langs25 = {
            "en", "es", "ar", "bn", "en", "en", "es", "en", "ar", "en",
            "en", "bn", "en", "es", "en", "en", "ar", "en", "es", "en",
            "bn", "en", "ar", "es", "en"
        };

        int idx = 0;
        for (Map.Entry<String, Map<String, String>> entry : studentMarksBySis.entrySet()) {
            String sisId = entry.getKey();
            Long stuId = ctx.studentIds.get(sisId);
            String lang = langs25[idx % langs25.length];
            idx++;
            if (stuId == null || existingSnaps.contains(stuId)) {
                continue;
            }
            String first = ctx.studentFirstNames.get(sisId);
            String last = ctx.studentLastNames.get(sisId);
            String grade = ctx.studentGrades.get(sisId);
            Map<String, String> m = entry.getValue();
            String renderFormat = ("en".equals(lang) || "es".equals(lang)) ? "pdf" : "html_print";
            String pdfLang = ("es".equals(lang)) ? "es" : "en";

            String payloadJson = """
                    {
                      "schemaVersion": 1,
                      "cardKind": "k5_standards",
                      "version": 1,
                      "revised": false,
                      "amendmentReason": "",
                      "issuedDate": "%s",
                      "district": "District A",
                      "school": "Cedar Creek Elementary",
                      "schoolYear": "2026-27",
                      "period": {"id": %d, "code": "Q1", "name": "Q1 (Semester 1)"},
                      "periodColumns": ["Q1"],
                      "student": {"name": "%s", "sisId": "%s", "grade": "%s"},
                      "homeroomTeacher": "Cedar Creek Elementary Team",
                      "schoolMessage": {
                        "en": "Thank you for partnering with Cedar Creek Elementary this quarter.",
                        "es": "Gracias por colaborar con Cedar Creek Elementary este trimestre.",
                        "ar": "شكرا لشراكتكم مع مدرسة سيدار كريك الابتدائية هذا الفصل.",
                        "bn": "এই ত্রৈমাসিকে সিডার ক্রিক এলিমেন্টারির সাথে অংশীদারিত্বের জন্য ধন্যবাদ।"
                      },
                      "generalComment": {
                        "en": "%s shows curiosity and steady growth across reading, math, and collaborative classroom routines."
                      },
                      "hasAccommodated": false,
                      "language": "%s",
                      "domains": [
                        {
                          "code": "ELA",
                          "kind": "core",
                          "names": {"en": "English Language Arts", "es": "Artes del Lenguaje Ingles"},
                          "teacher": "Cedar Creek Elementary Team",
                          "comment": {},
                          "standards": [
                            {"code": "ELA.5.RL1", "labels": {"en": "Quote accurately from a text when explaining what the text says explicitly"}, "marks": {"Q1": "%s"}, "accommodated": {"Q1": false}},
                            {"code": "ELA.5.W1", "labels": {"en": "Write opinion pieces on topics or texts, supporting a point of view with reasons"}, "marks": {"Q1": "%s"}, "accommodated": {"Q1": false}}
                          ]
                        },
                        {
                          "code": "MATH",
                          "kind": "core",
                          "names": {"en": "Mathematics", "es": "Matematicas"},
                          "teacher": "Cedar Creek Elementary Team",
                          "comment": {},
                          "standards": [
                            {"code": "MATH.5.NBT", "labels": {"en": "Add, subtract, multiply, and divide decimals to hundredths using models"}, "marks": {"Q1": "%s"}, "accommodated": {"Q1": false}},
                            {"code": "MATH.5.NF", "labels": {"en": "Add and subtract fractions with unlike denominators in word problems"}, "marks": {"Q1": "%s"}, "accommodated": {"Q1": false}}
                          ]
                        },
                        {
                          "code": "HABITS",
                          "kind": "learner_habits",
                          "names": {"en": "Learner & Work Habits", "es": "Habitos de Aprendizaje"},
                          "teacher": "Cedar Creek Elementary Team",
                          "comment": {},
                          "standards": [
                            {"code": "HAB.5.COL", "labels": {"en": "Collaborates respectfully and contributes during small-group learning"}, "marks": {"Q1": "%s"}, "accommodated": {"Q1": false}},
                            {"code": "HAB.5.PER", "labels": {"en": "Demonstrates persistence and uses feedback to revise work"}, "marks": {"Q1": "%s"}, "accommodated": {"Q1": false}}
                          ]
                        }
                      ]
                    }
                    """.formatted(
                    issuedDate, ctx.q1PeriodId, escapeJson(first + " " + last), sisId, grade,
                    escapeJson(first), lang,
                    m.getOrDefault("ELA.5.RL1", "3"), m.getOrDefault("ELA.5.W1", "3"),
                    m.getOrDefault("MATH.5.NBT", "3"), m.getOrDefault("MATH.5.NF", "3"),
                    m.getOrDefault("HAB.5.COL", "C"), m.getOrDefault("HAB.5.PER", "C"));

            SnapshotRow synthetic = new SnapshotRow(
                    0L, runId, stuId, sisId, first, last, grade, "k5_standards",
                    1, true, "ar", "html_print", issuedDate, 1, false, ctx.elemSchoolId);
            byte[] pdfBytes = publisher.pdfBytes(new SnapshotDoc(synthetic, payloadJson, new byte[0]), pdfLang);
            String pdfSha = sha256BytesHex(pdfBytes);

            db.sql("""
                            INSERT INTO dbo.report_card_snapshots (
                                run_id, student_id, school_id, school_year_id, grading_period_id,
                                card_kind, version_number, language_code, render_format, issued_date,
                                snapshot_payload_json, pdf_bytes, pdf_sha256, page_count, published_by_user_id
                            )
                            VALUES (?, ?, ?, ?, ?, N'k5_standards', 1, ?, ?, ?, ?, ?, ?, 1, ?)
                            """)
                    .params(runId, stuId, ctx.elemSchoolId, ctx.schoolYearId, ctx.q1PeriodId,
                            lang, renderFormat, Date.valueOf(issuedDate), payloadJson, pdfBytes, pdfSha, adminId)
                    .update();
        }
    }

    // ---- 7. Special Programs Suite Phases 1-3 (V012 + V038) ----------------------------------------

    private static void seedSpecialProgramsSuite(SeedContext ctx, JdbcClient db) {
        Long spedId = ctx.userIds.get("sped@a.test");
        Long slpId = ctx.userIds.get("slp@a.test");
        Long otId = ctx.userIds.get("showcase.ot01@a.test");
        Long counselor1Id = ctx.userIds.get("counselor@a.test");
        Long counselor2Id = ctx.userIds.get("showcase.c01@a.test");
        Long liaisonId = ctx.userIds.get("liaison@a.test");
        if (spedId == null || slpId == null || otId == null || counselor1Id == null) {
            return;
        }

        // 7a. 12 Active Support Plans (9 IEPs + 3 Section 504 plans).
        record PlanSpec(
                String sisId, String planType, String disability, String lre, BigDecimal genEdPct,
                int reviewDueDays, int reevalDueDays, long caseManagerId, boolean useOt,
                String goalDomain, String goalText, String serviceType, String discipline, String cpt, BigDecimal minsPerWeek) {}

        List<PlanSpec> planSpecs = List.of(
                // 9 IEPs (first 5 use SLP independent; next 4 use OT supervised requiring co-sign)
                new PlanSpec("A-2003", "iep", "SLD", "A", new BigDecimal("82.00"), 22, 410, spedId, false,
                        "Reading Comprehension", "Identify main idea and two supporting details in grade-level informational text with 80% accuracy.",
                        "Speech-language therapy: expressive & academic vocabulary", "slp", "92507", new BigDecimal("60.00")),
                new PlanSpec("A-2010", "iep", "OHI", "A", new BigDecimal("86.00"), 40, 520, spedId, false,
                        "Executive Functioning", "Complete multi-step assignments using a structured checklist in 4 of 5 weekly trials.",
                        "Speech-language therapy: pragmatic language & organization", "slp", "92507", new BigDecimal("60.00")),
                new PlanSpec("A-2018", "iep", "EI", "B", new BigDecimal("74.00"), 15, 290, spedId, false,
                        "Self-Regulation", "Use agreed calm-down break protocol instead of verbal escalation in 85% of challenging transitions.",
                        "Speech-language therapy: social communication", "slp", "92507", new BigDecimal("60.00")),
                new PlanSpec("A-2025", "iep", "SLI", "A", new BigDecimal("90.00"), 95, 600, spedId, false,
                        "Written Expression", "Compose structured 5-sentence argumentative paragraphs with transition phrases at 80% rubric mastery.",
                        "Speech-language therapy: receptive/expressive syntax", "slp", "92507", new BigDecimal("60.00")),
                new PlanSpec("A-2033", "iep", "SLD", "A", new BigDecimal("80.00"), 140, 480, spedId, false,
                        "Mathematics", "Solve two-step algebraic equations with worked examples at 80% accuracy across 4 consecutive probes.",
                        "Speech-language therapy: math discourse & comprehension", "slp", "92507", new BigDecimal("60.00")),
                new PlanSpec("A-2048", "iep", "ASD", "B", new BigDecimal("76.00"), 28, 340, spedId, true,
                        "Transition & Daily Living", "Independently plan weekly schedule, transit steps, and classroom accommodations in 4 of 5 weeks.",
                        "Occupational therapy: sensory regulation & fine motor planning", "ot", "97530", new BigDecimal("45.00")),
                new PlanSpec("A-2065", "iep", "SLI", "A", new BigDecimal("88.00"), 60, 510, spedId, true,
                        "Fine Motor & Handwriting", "Write legible two-sentence responses with consistent spacing in 4 of 5 classroom samples.",
                        "Occupational therapy: fine motor & visual-motor integration", "ot", "97530", new BigDecimal("45.00")),
                new PlanSpec("A-2076", "iep", "ASD", "B", new BigDecimal("72.00"), 12, 240, spedId, true,
                        "Sensory & Classroom Participation", "Sustain small-group academic participation for 15 minutes with visual timer support.",
                        "Occupational therapy: sensory processing & task engagement", "ot", "97530", new BigDecimal("60.00")),
                new PlanSpec("A-2090", "iep", "OHI", "A", new BigDecimal("84.00"), 110, 620, spedId, true,
                        "Mathematics Fluency", "Solve multi-digit addition and subtraction problems with 85% accuracy using graphic organizers.",
                        "Occupational therapy: visual-spatial & organizational skills", "ot", "97530", new BigDecimal("45.00")),
                // 3 Section 504 Plans
                new PlanSpec("A-2008", "plan_504", null, null, null, 85, 0, counselor1Id, false,
                        null, null, null, null, null, null),
                new PlanSpec("A-2039", "plan_504", null, null, null, 32, 0, counselor2Id != null ? counselor2Id : counselor1Id, false,
                        null, null, null, null, null, null),
                new PlanSpec("A-2082", "plan_504", null, null, null, 120, 0, counselor1Id, false,
                        null, null, null, null, null, null)
        );

        Map<String, Long> planIdBySis = new LinkedHashMap<>();
        Map<String, Long> psmIdBySis = new LinkedHashMap<>();

        for (PlanSpec ps : planSpecs) {
            Long stuId = ctx.studentIds.get(ps.sisId());
            Long schId = ctx.studentSchoolIds.get(ps.sisId());
            if (stuId == null || schId == null) {
                continue;
            }
            boolean isIep = "iep".equals(ps.planType());
            LocalDate reviewDue = ctx.today.plusDays(ps.reviewDueDays());
            LocalDate reevalDue = isIep ? ctx.today.plusDays(ps.reevalDueDays()) : null;
            String grade = ctx.studentGrades.get(ps.sisId());
            boolean transitionReq = isIep && ("11".equals(grade) || "12".equals(grade));

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.support_plans
                                WHERE student_id = ? AND plan_type = ? AND status = N'active'
                            )
                                INSERT INTO dbo.support_plans (
                                    student_id, school_id, school_year_id, plan_type, status,
                                    effective_on, annual_review_due_on, reeval_due_on,
                                    case_manager_user_id, primary_disability_code, lre_code, lre_gen_ed_pct,
                                    esy_required, plaafp_academic, plaafp_functional, plaafp_parent_input,
                                    plaafp_student_strengths, state_assessment_pathway, transition_required,
                                    parent_consent_status, parent_consented_at, summary_json, created_by_user_id
                                )
                                VALUES (
                                    ?, ?, ?, ?, N'active',
                                    ?, ?, ?,
                                    ?, ?, ?, ?,
                                    0, ?, ?, ?,
                                    ?, N'standard_with_accomm', ?,
                                    N'consented', ?, ?, ?
                                )
                            """)
                    .params(stuId, ps.planType(),
                            stuId, schId, ctx.schoolYearId, ps.planType(),
                            Date.valueOf(YEAR_START), Date.valueOf(reviewDue),
                            new SqlParameterValue(Types.DATE, reevalDue != null ? Date.valueOf(reevalDue) : null),
                            ps.caseManagerId(),
                            new SqlParameterValue(Types.NVARCHAR, ps.disability()),
                            new SqlParameterValue(Types.NVARCHAR, ps.lre()),
                            new SqlParameterValue(Types.DECIMAL, ps.genEdPct()),
                            "Student demonstrates grade-level strengths with structured visual models and extended assessment time.",
                            "Collaborates effectively in small groups; benefits from explicit transition cues and organizer checklists.",
                            "Family reports strong motivation at home when assignments are chunked into clear milestones.",
                            "Positive peer relationships, curiosity in hands-on projects, and strong oral participation.",
                            transitionReq ? 1 : 0,
                            utc(ctx.now.minus(25, ChronoUnit.DAYS)),
                            "{\"showcaseSeed\":true}",
                            ps.caseManagerId())
                    .update();

            Long planId = db.sql("""
                            SELECT TOP (1) id FROM dbo.support_plans
                            WHERE student_id = ? AND plan_type = ? AND status = N'active'
                            ORDER BY id ASC
                            """)
                    .params(stuId, ps.planType()).query(Long.class).single();
            planIdBySis.put(ps.sisId(), planId);

            // Accommodations (2 per plan)
            String[][] accs = {
                {"testing", "Extended time 1.5x on classroom and state assessments", "all", "m_step", "EXT_TIME_150"},
                {"instructional", "Preferential seating near instruction with printed graphic organizers", "classroom", null, null}
            };
            int sortOrder = 10;
            for (String[] a : accs) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.plan_accommodations
                                    WHERE support_plan_id = ? AND description = ?
                                )
                                    INSERT INTO dbo.plan_accommodations (
                                        support_plan_id, category, description, applies_to_host_schools,
                                        accommodation_scope, state_assessment_program, state_accommodation_code,
                                        is_modification, sort_order, active
                                    )
                                    VALUES (?, ?, ?, 1, ?, ?, ?, 0, ?, 1)
                                """)
                        .params(planId, a[1],
                                planId, a[0], a[1], a[2],
                                new SqlParameterValue(Types.NVARCHAR, a[3]),
                                new SqlParameterValue(Types.NVARCHAR, a[4]),
                                sortOrder)
                        .update();
                sortOrder += 10;
            }

            if (isIep) {
                // Goal + 2 Benchmarks
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.plan_goals
                                    WHERE support_plan_id = ? AND domain = ?
                                )
                                    INSERT INTO dbo.plan_goals (
                                        support_plan_id, goal_number, domain, goal_text, baseline,
                                        target_criteria, progress_status, target_date, evaluation_method,
                                        progress_reporting_schedule, responsible_role, sort_order, active
                                    )
                                    VALUES (?, 1, ?, ?, N'58% baseline on fall probes',
                                            N'80% accuracy across 4 of 5 trials', N'on_track', ?,
                                            N'Curriculum-based measurement & provider work samples',
                                            N'each_grading_period', N'Special education team', 10, 1)
                                """)
                        .params(planId, ps.goalDomain(),
                                planId, ps.goalDomain(), ps.goalText(), Date.valueOf(reviewDue))
                        .update();

                Long goalId = db.sql("""
                                SELECT TOP (1) id FROM dbo.plan_goals
                                WHERE support_plan_id = ? AND domain = ?
                                ORDER BY id ASC
                                """)
                        .params(planId, ps.goalDomain()).query(Long.class).optional().orElse(null);
                if (goalId != null) {
                    Object[][] bms = {
                        {1, "Benchmark 1: Reach 70% accuracy with guided visual checklist.", "70% across 3 weekly probes", LocalDate.of(2026, 11, 20), "met"},
                        {2, "Benchmark 2: Reach 80% accuracy independently.", "80% across 4 of 5 trials", LocalDate.of(2027, 3, 15), "in_progress"}
                    };
                    for (Object[] bm : bms) {
                        db.sql("""
                                        IF NOT EXISTS (
                                            SELECT 1 FROM dbo.plan_goal_benchmarks
                                            WHERE plan_goal_id = ? AND sequence_number = ?
                                        )
                                            INSERT INTO dbo.plan_goal_benchmarks (
                                                plan_goal_id, sequence_number, benchmark_text, target_criteria,
                                                target_date, status, active
                                            )
                                            VALUES (?, ?, ?, ?, ?, ?, 1)
                                        """)
                                .params(goalId, bm[0],
                                        goalId, bm[0], bm[1], bm[2], Date.valueOf((LocalDate) bm[3]), bm[4])
                                .update();
                    }
                }

                // Prescribed service minutes + provider assignment
                long providerId = ps.useOt() ? otId : slpId;
                String providerNpi = ps.useOt() ? "1497758544" : "1245319599";
                boolean requiresCosign = ps.useOt();
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.plan_service_minutes
                                    WHERE support_plan_id = ? AND service_type = ?
                                )
                                    INSERT INTO dbo.plan_service_minutes (
                                        support_plan_id, service_type, provider_role, minutes_per_period,
                                        frequency_unit, setting, service_category, provider_discipline,
                                        primary_provider_user_id, starts_on, is_group_eligible,
                                        medicaid_billable_candidate, default_cpt_code, active
                                    )
                                    VALUES (?, ?, ?, ?, N'week', N'Therapy room / Push-in', N'related_service', ?, ?, ?, 1, 1, ?, 1)
                                """)
                        .params(planId, ps.serviceType(),
                                planId, ps.serviceType(), ps.useOt() ? "Occupational Therapist" : "Speech-Language Pathologist",
                                ps.minsPerWeek(), ps.discipline(), providerId, Date.valueOf(YEAR_START), ps.cpt())
                        .update();

                Long psmId = db.sql("""
                                SELECT TOP (1) id FROM dbo.plan_service_minutes
                                WHERE support_plan_id = ? AND active = 1 ORDER BY id ASC
                                """)
                        .param(planId).query(Long.class).single();
                psmIdBySis.put(ps.sisId(), psmId);

                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.plan_service_providers
                                    WHERE support_plan_id = ? AND provider_user_id = ? AND discipline = ?
                                )
                                    INSERT INTO dbo.plan_service_providers (
                                        support_plan_id, plan_service_minutes_id, student_id, provider_user_id,
                                        discipline, provider_npi, requires_cosign, supervisor_user_id,
                                        starts_on, active, assigned_by_user_id
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                                """)
                        .params(planId, providerId, ps.discipline(),
                                planId, psmId, stuId, providerId, ps.discipline(), providerNpi,
                                requiresCosign ? 1 : 0,
                                new SqlParameterValue(Types.BIGINT, requiresCosign ? spedId : null),
                                Date.valueOf(YEAR_START), spedId)
                        .update();
            }
        }

        // 7b. 5 Child Find Referrals + Evaluations spanning on-track, approaching, and overdue MARSE 10/30-day clocks.
        record RefEvalSpec(
                String sisId, String track, String source, String refStatus,
                LocalDate receivedOn, LocalDate responseDueOn, LocalDate respondedOn,
                String evalType, String evalStatus, String clockBasis, LocalDate statutoryDueOn,
                String summary, String assessDomain, String instrument) {}
        LocalDate t = ctx.today;
        List<RefEvalSpec> refSpecs = List.of(
                // 1. On-track 30-school-day eval clock (+22 weekdays)
                new RefEvalSpec("A-2006", "idea_initial", "teacher_staff", "evaluating",
                        t.minusDays(18), addWeekdays(t.minusDays(18), 10), t.minusDays(11),
                        "initial_iep", "assessing", "mi_30_school_days", addWeekdays(t, 22),
                        "Persistent math calculation and reading fluency gaps despite Tier-2 math lab.",
                        "academic", "Woodcock-Johnson IV Tests of Achievement"),
                // 2. Approaching 30-school-day eval clock (+4 weekdays)
                new RefEvalSpec("A-2021", "idea_initial", "counseling_mtss", "evaluating",
                        t.minusDays(42), addWeekdays(t.minusDays(42), 10), t.minusDays(36),
                        "initial_iep", "assessing", "mi_30_school_days", addWeekdays(t, 4),
                        "Written expression and processing speed concerns escalated from MTSS Tier-3.",
                        "speech_language", "CELF-5 Language Battery"),
                // 3. Overdue 30-school-day eval clock (-4 days past due!)
                new RefEvalSpec("A-2037", "idea_initial", "parent_request", "evaluating",
                        t.minusDays(56), addWeekdays(t.minusDays(56), 10), t.minusDays(48),
                        "initial_iep", "assessing", "mi_30_school_days", t.minusDays(4),
                        "Parent-requested multidisciplinary evaluation for reading comprehension and executive skills.",
                        "cognitive_psych", "WISC-V Cognitive Assessment"),
                // 4. Approaching Section 504 evaluation
                new RefEvalSpec("A-2069", "section_504", "parent_request", "reed_in_progress",
                        t.minusDays(8), addWeekdays(t, 3), null,
                        "initial_504", "awaiting_consent", "section_504_reasonable", addWeekdays(t, 20),
                        "Parent submitted physician documentation for attention and classroom accommodation review.",
                        "observation", "Structured Classroom Observation"),
                // 5. Overdue 10-school-day referral notice clock (-4 days past response_due_on!)
                new RefEvalSpec("A-2084", "idea_initial", "teacher_staff", "received",
                        t.minusDays(18), t.minusDays(4), null,
                        "initial_iep", "reed_open", "mi_30_school_days", null,
                        "Kindergarten-to-Grade-3 literacy screening and fine-motor referral awaiting REED scheduling.",
                        "occupational_therapy", "Beery VMI Visual-Motor Integration")
        );

        Map<String, Long> refIdBySis = new HashMap<>();
        Map<String, Long> evalIdBySis = new HashMap<>();
        for (RefEvalSpec r : refSpecs) {
            Long stuId = ctx.studentIds.get(r.sisId());
            Long schId = ctx.studentSchoolIds.get(r.sisId());
            if (stuId == null || schId == null) {
                continue;
            }
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_referrals
                                WHERE student_id = ? AND school_year_id = ? AND referral_track = ?
                            )
                                INSERT INTO dbo.sped_referrals (
                                    student_id, school_id, school_year_id, referral_track, referral_source,
                                    received_on, response_due_on, responded_on, status, reason_summary,
                                    mtss_evidence_json, assigned_user_id, created_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'{"tier2Weeks":8}', ?, ?)
                            """)
                    .params(stuId, ctx.schoolYearId, r.track(),
                            stuId, schId, ctx.schoolYearId, r.track(), r.source(),
                            Date.valueOf(r.receivedOn()), Date.valueOf(r.responseDueOn()),
                            new SqlParameterValue(Types.DATE, r.respondedOn() != null ? Date.valueOf(r.respondedOn()) : null),
                            r.refStatus(), r.summary(), spedId, counselor1Id)
                    .update();

            Long refId = db.sql("""
                            SELECT TOP (1) id FROM dbo.sped_referrals
                            WHERE student_id = ? AND school_year_id = ? AND referral_track = ?
                            ORDER BY id ASC
                            """)
                    .params(stuId, ctx.schoolYearId, r.track()).query(Long.class).single();
            refIdBySis.put(r.sisId(), refId);

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_evaluations
                                WHERE student_id = ? AND school_year_id = ? AND evaluation_type = ?
                            )
                                INSERT INTO dbo.sped_evaluations (
                                    student_id, school_id, school_year_id, referral_id, evaluation_type,
                                    status, reed_completed_on, additional_data_needed, reed_summary_json,
                                    consent_requested_on, parent_consent_received_on, clock_basis,
                                    statutory_due_on, lead_evaluator_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, 1, N'{"domainsRequested":["academic"]}', ?, ?, ?, ?, ?)
                            """)
                    .params(stuId, ctx.schoolYearId, r.evalType(),
                            stuId, schId, ctx.schoolYearId, refId, r.evalType(), r.evalStatus(),
                            new SqlParameterValue(Types.DATE, r.respondedOn() != null ? Date.valueOf(r.respondedOn()) : null),
                            new SqlParameterValue(Types.DATE, r.respondedOn() != null ? Date.valueOf(r.respondedOn()) : null),
                            new SqlParameterValue(Types.DATE, "assessing".equals(r.evalStatus()) ? Date.valueOf(r.respondedOn().plusDays(2)) : null),
                            r.clockBasis(),
                            new SqlParameterValue(Types.DATE, r.statutoryDueOn() != null ? Date.valueOf(r.statutoryDueOn()) : null),
                            spedId)
                    .update();

            Long evalId = db.sql("""
                            SELECT TOP (1) id FROM dbo.sped_evaluations
                            WHERE student_id = ? AND school_year_id = ? AND evaluation_type = ?
                            ORDER BY id ASC
                            """)
                    .params(stuId, ctx.schoolYearId, r.evalType()).query(Long.class).single();
            evalIdBySis.put(r.sisId(), evalId);

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_evaluation_assessments
                                WHERE evaluation_id = ? AND domain = ?
                            )
                                INSERT INTO dbo.sped_evaluation_assessments (
                                    evaluation_id, student_id, domain, instrument_name, evaluator_user_id,
                                    evaluator_name, status, is_tier3_sealed, educational_summary
                                )
                                VALUES (?, ?, ?, ?, ?, N'Casey SpEdDirector', N'in_progress', 0,
                                        N'Standardized assessment battery in progress per REED determination.')
                            """)
                    .params(evalId, r.assessDomain(),
                            evalId, stuId, r.assessDomain(), r.instrument(), spedId)
                    .update();
        }

        // 7c. 4 Prior Written Notices (2 finalized immutable + 2 draft). Guarded by IF NOT EXISTS against THROW 51022.
        seedPwn(ctx, db, "A-2003", planIdBySis.get("A-2003"), null, null, "annual_iep_revision", true, spedId,
                "Continue annual IEP services with 60 min/week speech-language support and 1.5x extended assessment time.");
        seedPwn(ctx, db, "A-2010", planIdBySis.get("A-2010"), null, null, "initial_iep_offer", true, spedId,
                "Propose initial IEP placement under Other Health Impairment with executive-function and testing supports.");
        seedPwn(ctx, db, "A-2006", null, refIdBySis.get("A-2006"), evalIdBySis.get("A-2006"), "initial_evaluation", false, spedId,
                "Propose full multidisciplinary evaluation in reading fluency and mathematics under Michigan MARSE timelines.");
        seedPwn(ctx, db, "A-2069", null, refIdBySis.get("A-2069"), evalIdBySis.get("A-2069"), "section_504_notice", false, spedId,
                "Propose Section 504 eligibility evaluation and classroom accommodation review.");

        // 7d. 4 Append-Only Consent Signatures (THROW 51022 on UPDATE/DELETE -> strictly IF NOT EXISTS INSERT).
        seedConsentSignature(ctx, db, "A-2003", "annual_iep_ack", planIdBySis.get("A-2003"), null, "acknowledged", spedId);
        seedConsentSignature(ctx, db, "A-2010", "initial_iep_services", planIdBySis.get("A-2010"), null, "consented", spedId);
        seedConsentSignature(ctx, db, "A-2006", "initial_evaluation", null, evalIdBySis.get("A-2006"), "consented", spedId);
        seedConsentSignature(ctx, db, "A-2008", "section_504_plan", planIdBySis.get("A-2008"), null, "consented", counselor1Id);

        // 7e. 1 IDEA Manifestation Determination Review (MDR) on A-2018.
        Long a2018Id = ctx.studentIds.get("A-2018");
        Long a2018Plan = planIdBySis.get("A-2018");
        if (a2018Id != null && a2018Plan != null) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_mdr_reviews
                                WHERE student_id = ? AND school_year_id = ? AND trigger_basis = N'pattern_of_removals'
                            )
                                INSERT INTO dbo.sped_mdr_reviews (
                                    student_id, school_id, school_year_id, support_plan_id, trigger_basis,
                                    cumulative_removal_days, removal_decision_on, mdr_due_on, status,
                                    parent_safeguards_provided_on, lead_user_id
                                )
                                VALUES (?, ?, ?, ?, N'pattern_of_removals', ?, ?, ?, N'scheduled', ?, ?)
                            """)
                    .params(a2018Id, ctx.schoolYearId,
                            a2018Id, ctx.highSchoolId, ctx.schoolYearId, a2018Plan,
                            new BigDecimal("8.00"), Date.valueOf(t.minusDays(2)), Date.valueOf(addWeekdays(t, 8)),
                            Date.valueOf(t.minusDays(2)), spedId)
                    .update();
        }

        // 7f. 20 Related-Service Delivery Sessions: 10 individual, 4 small_group, 2 makeup-owed, 4 pending_cosign!
        List<Long> billableSlpSessionIds = new ArrayList<>();
        String[] slpStudents = {"A-2003", "A-2010", "A-2018", "A-2025", "A-2033"};
        int sesIdx = 1;
        // 10 individual SLP sessions (2 each)
        for (String sisId : slpStudents) {
            for (int k = 0; k < 2; k++) {
                String tag = String.format(Locale.ROOT, "[SC-SES-%02d]", sesIdx++);
                Long sessId = seedServiceSession(ctx, db, sisId, planIdBySis.get(sisId), psmIdBySis.get(sisId),
                        slpId, t.minusDays(12 - (k * 5)), "09:00:00", "09:30:00",
                        "individual", null, 1, "delivered", new BigDecimal("30.00"), new BigDecimal("0.00"),
                        "92507", "F80.9", "not_required",
                        tag + " Individual SLP therapy focusing on academic vocabulary and structured verbal explanations.");
                if (sessId != null && billableSlpSessionIds.size() < 6) {
                    billableSlpSessionIds.add(sessId);
                }
            }
        }
        // 4 small-group SLP sessions (2 pairs sharing group_session_key)
        String[][] groupPairs = {
            {"A-2003", "A-2010", "showcase-slp-grp-01"},
            {"A-2025", "A-2033", "showcase-slp-grp-02"}
        };
        for (int g = 0; g < groupPairs.length; g++) {
            for (int m = 0; m < 2; m++) {
                String sisId = groupPairs[g][m];
                String gKey = groupPairs[g][2];
                String tag = String.format(Locale.ROOT, "[SC-SES-%02d]", sesIdx++);
                seedServiceSession(ctx, db, sisId, planIdBySis.get(sisId), psmIdBySis.get(sisId),
                        slpId, t.minusDays(3 + g), "10:15:00", "10:45:00",
                        "small_group", gKey, 2, "delivered", new BigDecimal("30.00"), new BigDecimal("0.00"),
                        "92508", "F80.9", "not_required",
                        tag + " Small-group pragmatic language and collaborative problem-solving therapy (2 students).");
            }
        }
        // 2 missed / makeup-owed sessions so Service Variance alerts populate realistically
        for (String sisId : List.of("A-2018", "A-2033")) {
            String tag = String.format(Locale.ROOT, "[SC-SES-%02d]", sesIdx++);
            seedServiceSession(ctx, db, sisId, planIdBySis.get(sisId), psmIdBySis.get(sisId),
                    slpId, t.minusDays(2), "11:00:00", "11:30:00",
                    "individual", null, 1, "provider_absent", new BigDecimal("0.00"), new BigDecimal("30.00"),
                    "92507", "F80.9", "not_required",
                    tag + " Provider absent for district training; 30 makeup minutes scheduled for next week.");
        }
        // 4 pending_cosign supervised OT sessions (showcase.ot01@a.test -> /sped/services/cosign live queue!)
        String[] otStudents = {"A-2048", "A-2065", "A-2076", "A-2090"};
        for (int i = 0; i < otStudents.length; i++) {
            String sisId = otStudents[i];
            String tag = String.format(Locale.ROOT, "[SC-SES-%02d]", sesIdx++);
            seedServiceSession(ctx, db, sisId, planIdBySis.get(sisId), psmIdBySis.get(sisId),
                    otId, t.minusDays(i + 1), "13:15:00", "13:45:00",
                    "individual", null, 1, "delivered", new BigDecimal("30.00"), new BigDecimal("0.00"),
                    "97530", "F82", "pending_cosign",
                    tag + " Supervised COTA occupational therapy session targeting fine-motor fluency and sensory regulation.");
        }

        // 7g. 6 Published Goal Progress Reports + Entries (Q1).
        String[] progressSis = {"A-2003", "A-2010", "A-2018", "A-2025", "A-2033", "A-2048"};
        String[] progressCodes = {"sufficient_progress", "sufficient_progress", "emerging_progress",
                "mastered", "sufficient_progress", "emerging_progress"};
        BigDecimal[] probeVals = {
            new BigDecimal("78.00"), new BigDecimal("82.00"), new BigDecimal("68.00"),
            new BigDecimal("90.00"), new BigDecimal("76.00"), new BigDecimal("71.00")
        };
        for (int i = 0; i < progressSis.length; i++) {
            String sisId = progressSis[i];
            Long stuId = ctx.studentIds.get(sisId);
            Long schId = ctx.studentSchoolIds.get(sisId);
            Long planId = planIdBySis.get(sisId);
            if (stuId == null || schId == null || planId == null) {
                continue;
            }
            String pdfSha = sha256Hex("showcase-goal-progress|plan=" + planId + "|period=" + ctx.q1PeriodId);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_goal_progress_reports
                                WHERE support_plan_id = ? AND grading_period_id = ?
                            )
                                INSERT INTO dbo.sped_goal_progress_reports (
                                    support_plan_id, student_id, school_id, grading_period_id,
                                    status, published_to_portal, published_at, published_by_user_id, pdf_sha256_hex
                                )
                                VALUES (?, ?, ?, ?, N'published', 1, ?, ?, ?)
                            """)
                    .params(planId, ctx.q1PeriodId,
                            planId, stuId, schId, ctx.q1PeriodId,
                            utc(ctx.now.minus(3, ChronoUnit.DAYS)), spedId, pdfSha)
                    .update();

            Long reportId = db.sql("""
                            SELECT TOP (1) id FROM dbo.sped_goal_progress_reports
                            WHERE support_plan_id = ? AND grading_period_id = ?
                            """)
                    .params(planId, ctx.q1PeriodId).query(Long.class).single();

            List<Long> goalIds = db.sql("SELECT id FROM dbo.plan_goals WHERE support_plan_id = ? AND active = 1")
                    .param(planId).query(Long.class).list();
            for (Long gid : goalIds) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.sped_goal_progress_entries
                                    WHERE progress_report_id = ? AND plan_goal_id = ?
                                )
                                    INSERT INTO dbo.sped_goal_progress_entries (
                                        progress_report_id, plan_goal_id, progress_code,
                                        probe_score_value, probe_score_unit, narrative, recorded_by_user_id
                                    )
                                    VALUES (?, ?, ?, ?, N'% accuracy',
                                            N'Consistent quarterly growth observed across curriculum probes with accommodations in place.', ?)
                                """)
                        .params(reportId, gid, reportId, gid, progressCodes[i], probeVals[i], spedId)
                        .update();
            }
        }

        // 7h. 8 Teacher Accommodation Read-Receipts (exact computePlanRevisionSha256).
        int receiptCount = 0;
        for (PlanSpec ps : planSpecs) {
            if (receiptCount >= 8) {
                break;
            }
            Long planId = planIdBySis.get(ps.sisId());
            Long stuId = ctx.studentIds.get(ps.sisId());
            List<String> secKeys = ctx.studentSectionKeys.getOrDefault(ps.sisId(), List.of());
            if (planId == null || stuId == null || secKeys.isEmpty()) {
                continue;
            }
            String secKey = secKeys.getFirst();
            Long secId = ctx.sectionIds.get(secKey);
            Long teacherId = ctx.userIds.get(ctx.sectionTeacherEmail.get(secKey));
            if (secId == null || teacherId == null) {
                continue;
            }
            String revSha = computePlanRevisionSha256(db, planId);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.plan_accommodation_receipts
                                WHERE support_plan_id = ? AND teacher_user_id = ? AND plan_revision_sha256 = ?
                            )
                                INSERT INTO dbo.plan_accommodation_receipts (
                                    support_plan_id, student_id, school_year_id, teacher_user_id,
                                    section_id, plan_revision_sha256, acknowledged_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(planId, teacherId, revSha,
                            planId, stuId, ctx.schoolYearId, teacherId, secId, revSha,
                            utc(ctx.now.minus(5, ChronoUnit.DAYS)))
                    .update();
            receiptCount++;
        }

        // 7i. 8 Medicaid SBS Consents + 1 Draft Claim Batch + Claim Lines.
        String[] medicaidSis = {"A-2003", "A-2010", "A-2018", "A-2025", "A-2033", "A-2048", "A-2065", "A-2076"};
        for (int i = 0; i < medicaidSis.length; i++) {
            Long stuId = ctx.studentIds.get(medicaidSis[i]);
            if (stuId == null) {
                continue;
            }
            String beneId = String.format(Locale.ROOT, "MI88421%03d", i + 1);
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.sped_medicaid_consents WHERE student_id = ?)
                                INSERT INTO dbo.sped_medicaid_consents (
                                    student_id, medicaid_beneficiary_id, consent_status,
                                    consented_on, last_annual_notice_on, physician_referral_on, physician_npi
                                )
                                VALUES (?, ?, N'consented', ?, ?, ?, N'1780639450')
                            """)
                    .params(stuId, stuId, beneId,
                            Date.valueOf(t.minusDays(28)), Date.valueOf(t.minusDays(28)), Date.valueOf(t.minusDays(34)))
                    .update();
        }

        String batchCode = "SBS-2026-SHOWCASE-01";
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.sped_medicaid_claim_batches WHERE batch_code = ?)
                            INSERT INTO dbo.sped_medicaid_claim_batches (
                                school_year_id, batch_code, export_format, service_from_date, service_to_date,
                                status, line_count, total_units, created_by_user_id
                            )
                            VALUES (?, ?, N'csv_837p', ?, ?, N'draft', 0, 0.00, ?)
                        """)
                .params(batchCode, ctx.schoolYearId, batchCode,
                        Date.valueOf(t.minusDays(21)), Date.valueOf(t), spedId)
                .update();

        Long batchId = db.sql("SELECT TOP (1) id FROM dbo.sped_medicaid_claim_batches WHERE batch_code = ?")
                .param(batchCode).query(Long.class).optional().orElse(null);
        if (batchId != null) {
            for (Long sessId : billableSlpSessionIds) {
                db.sql("""
                                IF NOT EXISTS (SELECT 1 FROM dbo.sped_medicaid_claim_lines WHERE service_delivery_session_id = ?)
                                    INSERT INTO dbo.sped_medicaid_claim_lines (
                                        batch_id, service_delivery_session_id, student_id, service_date,
                                        cpt_hcpcs_code, icd10_code, service_units,
                                        rendering_provider_user_id, rendering_provider_npi, finalized
                                    )
                                    SELECT ?, s.id, s.student_id, s.session_date,
                                           COALESCE(s.cpt_hcpcs_code, N'92507'), COALESCE(s.icd10_code, N'F80.9'),
                                           CAST(2.00 AS DECIMAL(6,2)), s.provider_user_id, N'1245319599', 0
                                    FROM dbo.sped_service_delivery_sessions s
                                    WHERE s.id = ?
                                """)
                        .params(sessId, batchId, sessId)
                        .update();
            }
            // Refresh totals on draft batch only (never touches finalized batches).
            db.sql("""
                            UPDATE b
                               SET b.line_count = (SELECT COUNT(*) FROM dbo.sped_medicaid_claim_lines l WHERE l.batch_id = b.id),
                                   b.total_units = COALESCE((SELECT SUM(l.service_units) FROM dbo.sped_medicaid_claim_lines l WHERE l.batch_id = b.id), 0.00)
                              FROM dbo.sped_medicaid_claim_batches b
                             WHERE b.id = ? AND b.status = N'draft'
                            """)
                    .param(batchId)
                    .update();
        }

        // 7j. 8 English Learner (EL / WIDA) Profiles (ar, es, bn, vi — 5 active_el + 3 flep_monitoring Y1-Y3).
        Object[][] elProfiles = {
            {"A-2005", "es", "active_el", null, "3.20", "3.60", "3.10", "3.00", "2.90", "TITLE_III_ELD"},
            {"A-2014", "es", "active_el", null, "3.50", "3.90", "3.40", "3.30", "3.20", "TITLE_III_ELD"},
            {"A-2029", "ar", "active_el", null, "2.90", "3.20", "2.80", "2.70", "2.60", "TITLE_III_ELD"},
            {"A-2062", "ar", "active_el", null, "3.10", "3.40", "3.00", "2.90", "2.80", "TITLE_III_ELD"},
            {"A-2070", "bn", "active_el", null, "3.60", "4.00", "3.50", "3.40", "3.30", "TITLE_III_ELD"},
            {"A-2041", "bn", "flep_monitoring", 1, "4.90", "5.10", "4.80", "4.90", "4.80", "TITLE_III_MONITOR"},
            {"A-2075", "vi", "flep_monitoring", 2, "5.10", "5.30", "5.00", "5.10", "4.90", "TITLE_III_MONITOR"},
            {"A-2092", "es", "flep_monitoring", 3, "5.20", "5.40", "5.10", "5.20", "5.00", "TITLE_III_MONITOR"}
        };
        for (Object[] el : elProfiles) {
            String sisId = (String) el[0];
            Long stuId = ctx.studentIds.get(sisId);
            Long schId = ctx.studentSchoolIds.get(sisId);
            if (stuId == null || schId == null) {
                continue;
            }
            Integer flepYr = (Integer) el[3];
            LocalDate exitDate = flepYr != null ? LocalDate.of(2026 - flepYr, 5, 20) : null;
            LocalDate flepEnds = exitDate != null ? exitDate.plusYears(4) : null;

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.student_el_profiles WHERE student_id = ?)
                                INSERT INTO dbo.student_el_profiles (
                                    student_id, school_id, home_language_code, primary_language_code,
                                    hls_completed_on, el_status, entry_date, exit_date,
                                    flep_monitoring_year, flep_monitoring_ends_on, latest_wida_year,
                                    wida_composite_score, wida_listening_score, wida_speaking_score,
                                    wida_reading_score, wida_writing_score, title_iii_program_code,
                                    parent_waived_el_services, last_title_iii_notice_on
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 2025, ?, ?, ?, ?, ?, ?, 0, ?)
                            """)
                    .params(stuId, stuId, schId, el[1], el[1],
                            Date.valueOf(LocalDate.of(2023, 9, 5)), el[2],
                            Date.valueOf(LocalDate.of(2023, 9, 12)),
                            new SqlParameterValue(Types.DATE, exitDate != null ? Date.valueOf(exitDate) : null),
                            new SqlParameterValue(Types.TINYINT, flepYr),
                            new SqlParameterValue(Types.DATE, flepEnds != null ? Date.valueOf(flepEnds) : null),
                            new BigDecimal((String) el[4]), new BigDecimal((String) el[5]),
                            new BigDecimal((String) el[6]), new BigDecimal((String) el[7]),
                            new BigDecimal((String) el[8]), el[9],
                            Date.valueOf(t.minusDays(20)))
                    .update();
        }

        // 7k. 10 Special Program Enrollments (gifted_alp, title_i_targeted, section_31a, migrant_ed per ck_spe_code).
        String[][] progRows = {
            {"A-2001", "gifted_alp", "STEM Mathematics & Robotics Acceleration"},
            {"A-2017", "gifted_alp", "Humanities Seminar & Debate"},
            {"A-2067", "gifted_alp", "Early Elementary Math Enrichment"},
            {"A-2064", "title_i_targeted", "Targeted Early Literacy Intervention"},
            {"A-2071", "title_i_targeted", "Title I Reading Fluency Small Group"},
            {"A-2078", "title_i_targeted", "Title I Foundational Math Lab"},
            {"A-2004", "section_31a", "Michigan Section 31a Academic Literacy"},
            {"A-2019", "section_31a", "Michigan Section 31a Algebra Mastery Lab"},
            {"A-2022", "migrant_ed", "Migrant Education Academic Continuity"},
            {"A-2088", "migrant_ed", "Migrant Education Bilingual Support"}
        };
        for (String[] pr : progRows) {
            Long stuId = ctx.studentIds.get(pr[0]);
            Long schId = ctx.studentSchoolIds.get(pr[0]);
            if (stuId == null || schId == null) {
                continue;
            }
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_program_enrollments
                                WHERE student_id = ? AND school_year_id = ? AND program_code = ?
                            )
                                INSERT INTO dbo.student_program_enrollments (
                                    student_id, school_id, school_year_id, program_code, status,
                                    identified_on, area_or_focus, coordinator_user_id, summary_json
                                )
                                VALUES (?, ?, ?, ?, N'active', ?, ?, ?, N'{"serviceModel":"Scheduled small-group support"}')
                            """)
                    .params(stuId, ctx.schoolYearId, pr[1],
                            stuId, schId, ctx.schoolYearId, pr[1],
                            Date.valueOf(LocalDate.of(2026, 9, 15)), pr[2], counselor1Id)
                    .update();
        }

        // 7l. 2 Additional Conformance AES-256-GCM Encrypted Tier-3B Stability Cases (mckinney_vento + foster_care).
        if (liaisonId != null) {
            seedSealedStabilityCase(ctx, db, "A-2012", "mckinney_vento", "hotel_motel", liaisonId,
                    "Family residing in temporary extended-stay lodging following residential fire. "
                            + "Best-interest determination confirmed continuity at Alder Ridge High School (school of origin). "
                            + "Confidential liaison transportation and free school meals activated.");
            seedSealedStabilityCase(ctx, db, "A-2068", "foster_care", "foster_home", liaisonId,
                    "Student placed in licensed Wayne County foster home; MDHHS caseworker and district liaison completed "
                            + "joint best-interest review confirming Cedar Creek Elementary remains school of origin. "
                            + "Title I transportation cost-sharing and school supplies coordinated.");
        }
    }

    private static void seedPwn(
            SeedContext ctx, JdbcClient db, String sisId, Long planId, Long referralId, Long evalId,
            String category, boolean finalized, long authorId, String actionProposed) {
        Long stuId = ctx.studentIds.get(sisId);
        Long schId = ctx.studentSchoolIds.get(sisId);
        if (stuId == null || schId == null) {
            return;
        }
        String why = "Multidisciplinary team data and progress probes support the proposed special education action.";
        String basis = "Curriculum-based measures, classroom assessments, teacher input, and parent conference notes.";
        String options = "General education without specialized support was considered and rejected based on baseline progress data.";
        String factors = "Student transition goals and full participation in least restrictive environment considered.";
        String safeguards = "Parents have protections under the IDEA Procedural Safeguards Notice (34 CFR 300.504).";
        String contacts = "District A Special Programs Department (734-555-0180); Michigan Alliance for Families (800-552-4821).";

        if (finalized) {
            Instant finAt = ctx.now.minus(6, ChronoUnit.DAYS);
            String snapJson = "{\"studentId\":" + stuId + ",\"schoolId\":" + schId
                    + ",\"noticeActionCategory\":\"" + category + "\",\"languageCode\":\"en\""
                    + ",\"actionProposedOrRefused\":\"" + escapeJson(actionProposed) + "\""
                    + ",\"finalizedAtUtc\":\"" + finAt + "\"}";
            String sha = sha256Hex(snapJson);
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_prior_written_notices
                                WHERE student_id = ? AND notice_action_category = ? AND status = N'finalized'
                            )
                                INSERT INTO dbo.sped_prior_written_notices (
                                    student_id, school_id, support_plan_id, referral_id, evaluation_id,
                                    notice_action_category, status, language_code,
                                    action_proposed_or_refused, explanation_why, evaluation_basis,
                                    other_options_considered, other_relevant_factors, safeguards_statement,
                                    parent_assistance_contacts, finalized_snapshot_json, snapshot_sha256_hex,
                                    finalized_by_user_id, finalized_at, delivered_to_portal_at, delivery_method,
                                    created_by_user_id
                                )
                                VALUES (
                                    ?, ?, ?, ?, ?, ?, N'finalized', N'en',
                                    ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'portal', ?
                                )
                            """)
                    .params(stuId, category,
                            stuId, schId,
                            new SqlParameterValue(Types.BIGINT, planId),
                            new SqlParameterValue(Types.BIGINT, referralId),
                            new SqlParameterValue(Types.BIGINT, evalId),
                            category, actionProposed, why, basis, options, factors, safeguards, contacts,
                            snapJson, sha, authorId, utc(finAt), utc(finAt), authorId)
                    .update();
        } else {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sped_prior_written_notices
                                WHERE student_id = ? AND notice_action_category = ? AND status = N'draft'
                            )
                                INSERT INTO dbo.sped_prior_written_notices (
                                    student_id, school_id, support_plan_id, referral_id, evaluation_id,
                                    notice_action_category, status, language_code,
                                    action_proposed_or_refused, explanation_why, evaluation_basis,
                                    other_options_considered, other_relevant_factors, safeguards_statement,
                                    parent_assistance_contacts, created_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, N'draft', N'en', ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(stuId, category,
                            stuId, schId,
                            new SqlParameterValue(Types.BIGINT, planId),
                            new SqlParameterValue(Types.BIGINT, referralId),
                            new SqlParameterValue(Types.BIGINT, evalId),
                            category, actionProposed, why, basis, options, factors, safeguards, contacts, authorId)
                    .update();
        }
    }

    private static void seedConsentSignature(
            SeedContext ctx, JdbcClient db, String sisId, String purpose,
            Long planId, Long evalId, String decision, long recorderId) {
        Long stuId = ctx.studentIds.get(sisId);
        Long schId = ctx.studentSchoolIds.get(sisId);
        if (stuId == null || schId == null) {
            return;
        }
        Long guardId = ctx.primaryGuardianIdBySisId.get(sisId);
        String guardName = ctx.primaryGuardianNameBySisId.getOrDefault(sisId, "Parent Guardian");
        Instant signedAt = ctx.now.minus(5, ChronoUnit.DAYS);
        String docSha = sha256Hex("showcase-consent|" + sisId + "|" + purpose);
        String recSha = sha256Hex(stuId + "|" + purpose + "|" + decision + "|" + guardName + "|" + docSha);

        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.sped_consent_signatures
                            WHERE student_id = ? AND consent_purpose = ?
                        )
                            INSERT INTO dbo.sped_consent_signatures (
                                student_id, school_id, consent_purpose, support_plan_id, evaluation_id,
                                decision, capture_channel, signer_role, signer_guardian_id,
                                typed_signature_name, age18_rights_transferred, language_code,
                                document_sha256_hex, receipt_sha256_hex, recorded_by_user_id, signed_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, N'in_person_wet_ink_logged', N'guardian', ?, ?, 0, N'en', ?, ?, ?, ?)
                        """)
                .params(stuId, purpose,
                        stuId, schId, purpose,
                        new SqlParameterValue(Types.BIGINT, planId),
                        new SqlParameterValue(Types.BIGINT, evalId),
                        decision,
                        new SqlParameterValue(Types.BIGINT, guardId),
                        guardName, docSha, recSha, recorderId, utc(signedAt))
                .update();
    }

    private static Long seedServiceSession(
            SeedContext ctx, JdbcClient db, String sisId, Long planId, Long psmId, long providerId,
            LocalDate sessionDate, String startTime, String endTime, String mode, String groupKey, int groupSize,
            String status, BigDecimal deliveredMins, BigDecimal makeupOwed, String cpt, String icd10,
            String cosignStatus, String note) {
        Long stuId = ctx.studentIds.get(sisId);
        Long schId = ctx.studentSchoolIds.get(sisId);
        if (stuId == null || schId == null || planId == null || psmId == null) {
            return null;
        }
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.sped_service_delivery_sessions
                            WHERE support_plan_id = ? AND session_note = ?
                        )
                            INSERT INTO dbo.sped_service_delivery_sessions (
                                support_plan_id, plan_service_minutes_id, student_id, school_id,
                                provider_user_id, session_date, start_time_local, end_time_local,
                                delivery_mode, group_session_key, group_size, session_status,
                                delivered_minutes, is_makeup_session, makeup_owed_minutes,
                                cpt_hcpcs_code, icd10_code, session_note, cosign_status
                            )
                            VALUES (
                                ?, ?, ?, ?, ?, ?,
                                CAST(? AS TIME(0)), CAST(? AS TIME(0)),
                                ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?
                            )
                        """)
                .params(planId, note,
                        planId, psmId, stuId, schId, providerId, Date.valueOf(sessionDate),
                        startTime, endTime, mode,
                        new SqlParameterValue(Types.NVARCHAR, groupKey),
                        groupSize, status, deliveredMins, makeupOwed, cpt, icd10, note, cosignStatus)
                .update();
        return db.sql("""
                        SELECT TOP (1) id FROM dbo.sped_service_delivery_sessions
                        WHERE support_plan_id = ? AND session_note = ?
                        ORDER BY id ASC
                        """)
                .params(planId, note).query(Long.class).optional().orElse(null);
    }

    private static void seedSealedStabilityCase(
            SeedContext ctx, JdbcClient db, String sisId, String programType, String nighttimeCode,
            long liaisonId, String narrative) {
        Long stuId = ctx.studentIds.get(sisId);
        Long schId = ctx.studentSchoolIds.get(sisId);
        if (stuId == null || schId == null) {
            return;
        }
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_stability_cases
                            WHERE student_id = ? AND school_year_id = ? AND program_type = ?
                        )
                            INSERT INTO dbo.student_stability_cases (
                                student_id, school_year_id, program_type, status, identified_on,
                                nighttime_residence_code, unaccompanied_youth, school_of_origin_id,
                                best_interest_determined_on, liaison_user_id
                            )
                            VALUES (?, ?, ?, N'active', ?, ?, 0, ?, ?, ?)
                        """)
                .params(stuId, ctx.schoolYearId, programType,
                        stuId, ctx.schoolYearId, programType, Date.valueOf(ctx.today.minusDays(16)),
                        nighttimeCode, schId, Date.valueOf(ctx.today.minusDays(14)), liaisonId)
                .update();

        record CaseRow(long id, String ciphertext) {}
        CaseRow existing = db.sql("""
                        SELECT TOP (1) id, notes_ciphertext
                        FROM dbo.student_stability_cases
                        WHERE student_id = ? AND school_year_id = ? AND program_type = ?
                        ORDER BY id ASC
                        """)
                .params(stuId, ctx.schoolYearId, programType)
                .query((rs, n) -> new CaseRow(rs.getLong(1), rs.getString(2)))
                .optional().orElse(null);

        if (existing != null && (existing.ciphertext() == null || existing.ciphertext().isBlank())) {
            String aadContext = StabilityLiaisonService.caseAadContext(ctx.districtSlug, existing.id(), stuId);
            String envelopeJson = encryptConformanceStabilityEnvelope(ctx.districtSlug, aadContext, narrative);
            db.sql("""
                            UPDATE dbo.student_stability_cases
                               SET notes_ciphertext = ?,
                                   kek_version = ?,
                                   updated_at = ?
                             WHERE id = ? AND notes_ciphertext IS NULL
                            """)
                    .params(envelopeJson, SpedDomainConfig.DEFAULT_KEK_VERSION, utc(ctx.now), existing.id())
                    .update();
        }
    }

    // ---- 8. Counseling, EDP, EWS & MTSS / Michigan IRIP (V030) -------------------------------------

    private static void seedCounselingEdpEwsMtss(SeedContext ctx, JdbcClient db) {
        Long c1Id = ctx.userIds.get("counselor@a.test");
        Long c2Id = ctx.userIds.get("showcase.c01@a.test");
        if (c1Id == null) {
            return;
        }
        long secondaryCounselorId = c2Id != null ? c2Id : c1Id;

        // 8a. Alpha Caseload Rules (A-L -> counselor@a.test, M-Z -> showcase.c01@a.test) at priority 1 & 2.
        Object[][] alphaRules = {
            {c1Id, "Alder Ridge A-L Caseload", 1, "A", "L"},
            {secondaryCounselorId, "Alder Ridge M-Z Caseload", 2, "M", "Z"}
        };
        for (Object[] r : alphaRules) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.counselor_caseload_rules
                                WHERE school_id = ? AND school_year_id = ? AND rule_name = ?
                            )
                                INSERT INTO dbo.counselor_caseload_rules (
                                    school_id, school_year_id, counselor_user_id, rule_name,
                                    priority, last_name_start, last_name_end, active
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, 1)
                            """)
                    .params(ctx.highSchoolId, ctx.schoolYearId, r[1],
                            ctx.highSchoolId, ctx.schoolYearId, r[0], r[1], r[2], r[3], r[4])
                    .update();
        }

        // 8b. 30 Michigan 7-12 EDPs (spread across grades 09-12) + career planned courses.
        String[] pathways = {
            "engineering_manufacturing", "health_sciences", "business_management_tech",
            "arts_communication", "human_services", "natural_resources_agriscience"
        };
        String[] postsecGoals = {
            "four_year_university", "community_college", "apprenticeship_trades",
            "cte_certification", "military", "workforce"
        };
        String[] interestArrays = {
            "[\"Mechanical Engineering\",\"Robotics\",\"CAD Design\"]",
            "[\"Nursing\",\"Biomedical Science\",\"Physical Therapy\"]",
            "[\"Finance\",\"Software Development\",\"Entrepreneurship\"]",
            "[\"Digital Media\",\"Graphic Design\",\"Journalism\"]",
            "[\"Education\",\"Social Work\",\"Public Policy\"]",
            "[\"Environmental Science\",\"Agribusiness\",\"Veterinary Tech\"]"
        };

        List<String> edpSisIds = new ArrayList<>(30);
        // 8 from Gr 09, 8 from Gr 10, 7 from Gr 11, 7 from Gr 12
        for (int i = 0; i < 8; i++) edpSisIds.add("A-" + (2001 + i));
        for (int i = 0; i < 8; i++) edpSisIds.add("A-" + (2016 + i));
        for (int i = 0; i < 7; i++) edpSisIds.add("A-" + (2031 + i));
        for (int i = 0; i < 7; i++) edpSisIds.add("A-" + (2046 + i));

        for (int i = 0; i < edpSisIds.size(); i++) {
            String sisId = edpSisIds.get(i);
            Long stuId = ctx.studentIds.get(sisId);
            if (stuId == null) {
                continue;
            }
            String p1 = pathways[i % pathways.length];
            String p2 = pathways[(i + 2) % pathways.length];
            String goal = postsecGoals[i % postsecGoals.length];
            String interests = interestArrays[i % interestArrays.length];
            String status = i < 20 ? "reviewed_current_year" : (i < 27 ? "in_progress" : "not_started");
            long reviewerId = (i % 2 == 0) ? c1Id : secondaryCounselorId;

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_edps
                                WHERE student_id = ? AND school_year_id = ?
                            )
                                INSERT INTO dbo.student_edps (
                                    student_id, school_id, school_year_id,
                                    primary_pathway_code, secondary_pathway_code, postsecondary_goal_code,
                                    career_interests_json, personal_curriculum_active, status,
                                    reviewed_on, reviewed_by_user_id, counselor_summary
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?)
                            """)
                    .params(stuId, ctx.schoolYearId,
                            stuId, ctx.highSchoolId, ctx.schoolYearId, p1, p2, goal, interests, status,
                            new SqlParameterValue(Types.DATE, "reviewed_current_year".equals(status) ? Date.valueOf(ctx.today.minusDays(10 + i)) : null),
                            new SqlParameterValue(Types.BIGINT, "reviewed_current_year".equals(status) ? reviewerId : null),
                            "Annual Michigan EDP aligned to Michigan Merit Curriculum and postsecondary career pathway.")
                    .update();

            Long edpId = db.sql("SELECT TOP (1) id FROM dbo.student_edps WHERE student_id = ? AND school_year_id = ?")
                    .params(stuId, ctx.schoolYearId).query(Long.class).single();

            String grade = ctx.studentGrades.get(sisId);
            String nextGrade = "09".equals(grade) ? "10" : ("10".equals(grade) ? "11" : "12");
            Object[][] planned = {
                {grade, "full_year", "ENG" + Integer.parseInt(grade), "English " + Integer.parseInt(grade), "ela", "scheduled", 10},
                {nextGrade, "full_year", "CS1", "Computer Science Principles", "elective", "planned", 20}
            };
            for (Object[] pc : planned) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.student_edp_planned_courses
                                    WHERE edp_id = ? AND course_code = ?
                                )
                                    INSERT INTO dbo.student_edp_planned_courses (
                                        edp_id, student_id, target_grade_level, term_slot,
                                        course_code, course_title, mmc_requirement_area,
                                        planned_credits, status, sort_order
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(edpId, pc[2],
                                edpId, stuId, pc[0], pc[1], pc[2], pc[3], pc[4],
                                new BigDecimal("1.00"), pc[5], pc[6])
                        .update();
            }
        }

        // 8c. 20 Early Warning System (ABC) Snapshots across High / Moderate / Watch / On-Track risk tiers.
        Object[][] ewsSpecs = {
            // 5 high_risk
            {"A-2004", "high_risk", "high_risk", "moderate", "high_risk", 1420, 3, 7, 1, "1.00", 2, "1.850", "2.450", "at_risk", "unreviewed"},
            {"A-2011", "high_risk", "high_risk", "on_track", "high_risk", 1280, 2, 6, 0, "0.00", 2, "1.920", "2.600", "at_risk", "intervening"},
            {"A-2019", "high_risk", "moderate", "high_risk", "high_risk", 960, 2, 5, 2, "2.00", 2, "2.050", "2.700", "at_risk", "unreviewed"},
            {"A-2027", "high_risk", "high_risk", "watch", "moderate", 1350, 3, 8, 1, "0.50", 1, "2.180", "2.750", "at_risk", "intervening"},
            {"A-2034", "high_risk", "high_risk", "on_track", "high_risk", 1190, 2, 5, 0, "0.00", 2, "1.980", "2.550", "at_risk", "unreviewed"},
            // 7 moderate
            {"A-2042", "moderate", "moderate", "on_track", "moderate", 780, 1, 5, 0, "0.00", 1, "2.340", "2.820", "watch", "monitoring"},
            {"A-2050", "moderate", "moderate", "watch", "on_track", 820, 1, 6, 1, "0.00", 0, "2.680", "2.900", "on_track", "unreviewed"},
            {"A-2058", "moderate", "moderate", "on_track", "watch", 740, 1, 4, 0, "0.00", 1, "2.510", "2.880", "watch", "monitoring"},
            {"A-2007", "moderate", "watch", "moderate", "on_track", 560, 0, 4, 1, "1.00", 0, "2.800", "2.950", "on_track", "intervening"},
            {"A-2016", "moderate", "moderate", "on_track", "moderate", 690, 1, 3, 0, "0.00", 1, "2.420", "2.850", "watch", "monitoring"},
            {"A-2064", "moderate", "moderate", "on_track", "watch", 640, 1, 4, 0, "0.00", 0, "0.000", "0.000", "on_track", "intervening"},
            {"A-2071", "moderate", "moderate", "on_track", "watch", 610, 1, 3, 0, "0.00", 0, "0.000", "0.000", "on_track", "monitoring"},
            // 4 watch
            {"A-2023", "watch", "watch", "on_track", "on_track", 480, 0, 4, 0, "0.00", 0, "3.050", "3.150", "on_track", "monitoring"},
            {"A-2038", "watch", "on_track", "watch", "on_track", 310, 0, 2, 1, "0.00", 0, "3.120", "3.200", "on_track", "monitoring"},
            {"A-2078", "watch", "watch", "on_track", "on_track", 450, 0, 3, 0, "0.00", 0, "0.000", "0.000", "on_track", "monitoring"},
            {"A-2085", "watch", "watch", "on_track", "on_track", 420, 0, 2, 0, "0.00", 0, "0.000", "0.000", "on_track", "monitoring"},
            // 4 on_track
            {"A-2001", "on_track", "on_track", "on_track", "on_track", 110, 0, 0, 0, "0.00", 0, "3.880", "3.820", "on_track", "resolved"},
            {"A-2018", "on_track", "on_track", "on_track", "on_track", 180, 0, 1, 0, "0.00", 0, "3.450", "3.400", "on_track", "resolved"},
            {"A-2031", "on_track", "on_track", "on_track", "on_track", 90, 0, 0, 0, "0.00", 0, "3.920", "3.900", "on_track", "resolved"},
            {"A-2046", "on_track", "on_track", "on_track", "on_track", 140, 0, 0, 0, "0.00", 0, "3.760", "3.700", "on_track", "resolved"}
        };
        for (Object[] e : ewsSpecs) {
            String sisId = (String) e[0];
            Long stuId = ctx.studentIds.get(sisId);
            Long schId = ctx.studentSchoolIds.get(sisId);
            if (stuId == null || schId == null) {
                continue;
            }
            boolean isElem = schId == ctx.elemSchoolId;
            boolean reviewed = !"unreviewed".equals(e[14]);
            String indicatorsJson = "{\"reasons\":[\"ABC risk tier: " + e[1] + "\",\"Absence rate " + e[5] + " bps\"]}";

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_ews_snapshots
                                WHERE student_id = ? AND school_year_id = ?
                            )
                                INSERT INTO dbo.student_ews_snapshots (
                                    student_id, school_id, school_year_id,
                                    risk_tier, attendance_tier, behavior_tier, course_tier,
                                    absence_rate_bps, unexcused_streak_days, tardies_20d,
                                    major_incident_count, removal_days_ytd, failing_course_count,
                                    current_gpa, prior_gpa, mmc_status, indicators_json,
                                    review_status, reviewed_by_user_id, reviewed_at, computed_at
                                )
                                VALUES (
                                    ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
                                )
                            """)
                    .params(stuId, ctx.schoolYearId,
                            stuId, schId, ctx.schoolYearId,
                            e[1], e[2], e[3], e[4], e[5], e[6], e[7], e[8], new BigDecimal((String) e[9]), e[10],
                            new SqlParameterValue(Types.DECIMAL, isElem ? null : new BigDecimal((String) e[11])),
                            new SqlParameterValue(Types.DECIMAL, isElem ? null : new BigDecimal((String) e[12])),
                            e[13], indicatorsJson, e[14],
                            new SqlParameterValue(Types.BIGINT, reviewed ? c1Id : null),
                            new SqlParameterValue(Types.TIMESTAMP, reviewed ? Timestamp.valueOf(utc(ctx.now.minus(1, ChronoUnit.DAYS))) : null),
                            utc(ctx.now.minus(4, ChronoUnit.HOURS)))
                    .update();
        }

        // 8d. 8 Active MTSS Tier 2-3 & K-3 Michigan IRIP Plans + Staff + 24 Progress Probes + 16 Fidelity Logs.
        record MtssSpec(
                String sisId, String tier, String domain, String iripFocus,
                String goal, String strategy, String metricName, String metricUnit,
                BigDecimal baseline, BigDecimal target, long leadUserId) {}
        List<MtssSpec> mtssSpecs = List.of(
                // 4 K-3 Michigan Read by Grade Three IRIP plans
                new MtssSpec("A-2064", "tier_2", "reading_irip", "phonemic_awareness",
                        "Increase phoneme segmentation fluency from 24 to 45 sounds/min by spring benchmark.",
                        "Daily 25-minute explicit phonemic awareness and sound-box blending small group.",
                        "DIBELS PSF", "sounds/min", new BigDecimal("24.00"), new BigDecimal("45.00"), c1Id),
                new MtssSpec("A-2071", "tier_2", "reading_irip", "phonics",
                        "Increase nonsense word decoding fluency from 32 to 58 CLS with 95% accuracy.",
                        "Orton-Gillingham structured phonics intervention 4x/week for 30 minutes.",
                        "DIBELS NWF", "CLS", new BigDecimal("32.00"), new BigDecimal("58.00"), c1Id),
                new MtssSpec("A-2078", "tier_3", "reading_irip", "fluency",
                        "Increase oral reading fluency from 48 to 84 WCPM on Grade 2 narrative passages.",
                        "Intensive 1:2 guided repeated oral reading with decodable texts 5x/week.",
                        "DIBELS ORF", "WCPM", new BigDecimal("48.00"), new BigDecimal("84.00"), c1Id),
                new MtssSpec("A-2085", "tier_2", "reading_irip", "comprehension",
                        "Demonstrate 80% accuracy on literal and inferential retell prompts across weekly probes.",
                        "Small-group reciprocal teaching and story-map comprehension routines 3x/week.",
                        "Maze Comprehension", "correct", new BigDecimal("11.00"), new BigDecimal("20.00"), c1Id),
                // 4 HS / Upper-Elem Tier 2-3 MTSS plans
                new MtssSpec("A-2004", "tier_3", "attendance_support", null,
                        "Achieve 90%+ daily attendance across 6 consecutive instructional weeks.",
                        "Check-In/Check-Out morning mentor greeting and biweekly family attendance coaching.",
                        "Weekly Attendance Rate", "%", new BigDecimal("74.00"), new BigDecimal("92.00"), c1Id),
                new MtssSpec("A-2019", "tier_2", "math", null,
                        "Improve Geometry formative quiz mastery from 58% to 78% average.",
                        "After-school math lab 3x/week with worked-example scaffolds and error analysis.",
                        "Formative Quiz Average", "%", new BigDecimal("58.00"), new BigDecimal("78.00"), secondaryCounselorId),
                new MtssSpec("A-2034", "tier_3", "credit_recovery", null,
                        "Complete 100% of Algebra II recovery modules and maintain C- or above in Q1.",
                        "Structured daily credit-recovery block with weekly counselor progress audit.",
                        "Module Completion", "%", new BigDecimal("25.00"), new BigDecimal("100.00"), secondaryCounselorId),
                new MtssSpec("A-2091", "tier_2", "behavior_cico", null,
                        "Earn 80%+ daily Check-In/Check-Out goal points across 4 consecutive weeks.",
                        "Daily point-sheet check-in with homeroom teacher and afternoon reinforcement review.",
                        "Daily CICO Points", "%", new BigDecimal("62.00"), new BigDecimal("85.00"), c1Id)
        );

        for (MtssSpec ms : mtssSpecs) {
            Long stuId = ctx.studentIds.get(ms.sisId());
            Long schId = ctx.studentSchoolIds.get(ms.sisId());
            if (stuId == null || schId == null) {
                continue;
            }
            boolean isIrip = "reading_irip".equals(ms.domain());
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.mtss_intervention_plans
                                WHERE student_id = ? AND school_year_id = ? AND domain = ?
                            )
                                INSERT INTO dbo.mtss_intervention_plans (
                                    student_id, school_id, school_year_id, tier, domain, status,
                                    goal_statement, strategy_summary, classroom_supports_summary,
                                    applies_to_host_schools, metric_name, metric_unit,
                                    baseline_score, target_score, monitoring_cadence_days,
                                    starts_on, target_end_on, irip_identified_on, irip_parent_notified_on,
                                    irip_read_at_home_provided, irip_focus_area, lead_user_id
                                )
                                VALUES (
                                    ?, ?, ?, ?, ?, N'active',
                                    ?, ?, N'Pre-teach vocabulary, chunk tasks, and provide weekly family updates.',
                                    0, ?, ?, ?, ?, 14,
                                    ?, ?, ?, ?, ?, ?, ?
                                )
                            """)
                    .params(stuId, ctx.schoolYearId, ms.domain(),
                            stuId, schId, ctx.schoolYearId, ms.tier(), ms.domain(),
                            ms.goal(), ms.strategy(), ms.metricName(), ms.metricUnit(),
                            ms.baseline(), ms.target(),
                            Date.valueOf(LocalDate.of(2026, 9, 14)), Date.valueOf(LocalDate.of(2027, 5, 28)),
                            new SqlParameterValue(Types.DATE, isIrip ? Date.valueOf(LocalDate.of(2026, 9, 4)) : null),
                            new SqlParameterValue(Types.DATE, isIrip ? Date.valueOf(LocalDate.of(2026, 9, 10)) : null),
                            isIrip ? 1 : 0,
                            new SqlParameterValue(Types.NVARCHAR, ms.iripFocus()),
                            ms.leadUserId())
                    .update();

            Long planId = db.sql("""
                            SELECT TOP (1) id FROM dbo.mtss_intervention_plans
                            WHERE student_id = ? AND school_year_id = ? AND domain = ?
                            ORDER BY id ASC
                            """)
                    .params(stuId, ctx.schoolYearId, ms.domain()).query(Long.class).single();

            // Plan staff
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.mtss_plan_staff
                                WHERE plan_id = ? AND user_id = ? AND active = 1
                            )
                                INSERT INTO dbo.mtss_plan_staff (plan_id, user_id, staff_role, active)
                                VALUES (?, ?, N'counselor', 1)
                            """)
                    .params(planId, ms.leadUserId(), planId, ms.leadUserId())
                    .update();

            // 3 progress probes per plan (24 total)
            BigDecimal span = ms.target().subtract(ms.baseline());
            LocalDate[] probeDates = {
                LocalDate.of(2026, 9, 28), LocalDate.of(2026, 10, 12), LocalDate.of(2026, 10, 26)
            };
            String[] trends = {"on_aimline", "above_aimline", "above_aimline"};
            for (int p = 0; p < 3; p++) {
                BigDecimal aim = ms.baseline().add(span.multiply(BigDecimal.valueOf((p + 1) * 0.20))
                        .setScale(2, RoundingMode.HALF_UP));
                BigDecimal val = aim.add(BigDecimal.valueOf(p == 0 ? 0.50 : 1.50)).setScale(2, RoundingMode.HALF_UP);
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.mtss_progress_points
                                    WHERE plan_id = ? AND recorded_on = ?
                                )
                                    INSERT INTO dbo.mtss_progress_points (
                                        plan_id, student_id, recorded_on, score_value, target_aimline_value,
                                        trend_status, observation_note, recorded_by_user_id
                                    )
                                    VALUES (?, ?, ?, ?, ?, ?, N'Biweekly progress probe logged; positive response to intervention.', ?)
                                """)
                        .params(planId, Date.valueOf(probeDates[p]),
                                planId, stuId, Date.valueOf(probeDates[p]), val, aim, trends[p], ms.leadUserId())
                        .update();
            }

            // 2 fidelity logs per plan (16 total)
            LocalDate[] fidDates = {LocalDate.of(2026, 10, 14), LocalDate.of(2026, 10, 21)};
            for (LocalDate fd : fidDates) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.mtss_fidelity_logs
                                    WHERE plan_id = ? AND session_date = ?
                                )
                                    INSERT INTO dbo.mtss_fidelity_logs (
                                        plan_id, student_id, session_date, planned_minutes, delivered_minutes,
                                        student_attendance, fidelity_met, provider_user_id, notes
                                    )
                                    VALUES (?, ?, ?, 30, 30, N'present', 1, ?, N'Full intervention protocol delivered with high engagement.')
                                """)
                        .params(planId, Date.valueOf(fd), planId, stuId, Date.valueOf(fd), ms.leadUserId())
                        .update();
            }
        }

        // 8e. 10 Counselor Conferences (dbo.counseling_conference_logs).
        Object[][] conferences = {
            {"A-2004", 12, "phone", "attendance", "Reviewed morning attendance barriers and set daily CICO mentor schedule."},
            {"A-2011", 10, "in_person", "academic_progress", "Met with parent and student to build missing-work recovery checklist."},
            {"A-2019", 9, "video", "mtss_irip", "Reviewed MTSS math lab progress and shared home practice resources."},
            {"A-2027", 8, "phone", "attendance", "Coordinated transportation morning reminder and clinic check-in support."},
            {"A-2034", 7, "in_person", "academic_progress", "Established credit-recovery milestones toward Michigan Merit Curriculum."},
            {"A-2046", 6, "in_person", "college_financial_aid", "Completed FAFSA timeline checklist and Michigan Achievement Scholarship review."},
            {"A-2049", 5, "video", "edp_career", "Updated senior EDP with community college transfer pathway and CTE credits."},
            {"A-2064", 4, "in_person", "mtss_irip", "Delivered Read-at-Home kit and reviewed Grade K IRIP phonemic awareness goals."},
            {"A-2078", 3, "phone", "mtss_irip", "Shared 6-week DIBELS oral reading fluency growth above aimline."},
            {"A-2001", 2, "email", "edp_career", "Confirmed Grade 9 engineering pathway electives and dual-enrollment eligibility."}
        };
        for (int i = 0; i < conferences.length; i++) {
            Object[] cf = conferences[i];
            String sisId = (String) cf[0];
            Long stuId = ctx.studentIds.get(sisId);
            Long schId = ctx.studentSchoolIds.get(sisId);
            if (stuId == null || schId == null) {
                continue;
            }
            LocalDate occOn = ctx.today.minusDays((Integer) cf[1]);
            Long guardId = ctx.primaryGuardianIdBySisId.get(sisId);
            String guardName = ctx.primaryGuardianNameBySisId.getOrDefault(sisId, "Parent Guardian");
            long recBy = (i % 2 == 0) ? c1Id : secondaryCounselorId;

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.counseling_conference_logs
                                WHERE student_id = ? AND school_year_id = ? AND summary = ?
                            )
                                INSERT INTO dbo.counseling_conference_logs (
                                    student_id, school_id, school_year_id, occurred_on,
                                    contact_method, topic_category, guardian_id, attendees_text,
                                    summary, follow_up_due_on, recorded_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)
                    .params(stuId, ctx.schoolYearId, cf[4],
                            stuId, schId, ctx.schoolYearId, Date.valueOf(occOn),
                            cf[2], cf[3],
                            new SqlParameterValue(Types.BIGINT, guardId),
                            guardName + ", School Counselor", cf[4],
                            Date.valueOf(occOn.plusDays(14)), recBy)
                    .update();
        }

        // 8f. 5 Counseling Support Referrals (dbo.counseling_support_referrals).
        String[][] referrals = {
            {"A-2011", "iep_evaluation", "submitted", "Sustained Tier-2/3 reading & math gaps despite 8 weeks of documented MTSS intervention."},
            {"A-2027", "plan_504", "under_review", "Family requested Section 504 classroom and testing accommodation evaluation."},
            {"A-2042", "plan_504", "submitted", "Chronic medical fatigue impacting timed exam completion; counselor handoff for 504 team review."},
            {"A-2071", "iep_evaluation", "under_review", "Limited decoding acceleration on Grade 1 IRIP phonics probes after 10 weeks of Tier-2 support."},
            {"A-2078", "iep_evaluation", "accepted_plan_started", "Tier-3 IRIP reading fluency referral accepted by Special Education team for Child Find REED."}
        };
        for (int i = 0; i < referrals.length; i++) {
            String[] rf = referrals[i];
            Long stuId = ctx.studentIds.get(rf[0]);
            Long schId = ctx.studentSchoolIds.get(rf[0]);
            if (stuId == null || schId == null) {
                continue;
            }
            long subBy = (i % 2 == 0) ? c1Id : secondaryCounselorId;
            boolean reviewed = !"submitted".equals(rf[2]);
            Long spedId = ctx.userIds.get("sped@a.test");

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.counseling_support_referrals
                                WHERE student_id = ? AND school_year_id = ? AND referral_type = ?
                            )
                                INSERT INTO dbo.counseling_support_referrals (
                                    student_id, school_id, school_year_id, referral_type, status,
                                    concern_summary, mtss_evidence_json, submitted_by_user_id,
                                    submitted_at, reviewed_by_user_id, reviewed_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, N'{"weeksIntervened":8,"probesLogged":4}', ?, ?, ?, ?)
                            """)
                    .params(stuId, ctx.schoolYearId, rf[1],
                            stuId, schId, ctx.schoolYearId, rf[1], rf[2], rf[3], subBy,
                            utc(ctx.now.minus(5 - i, ChronoUnit.DAYS)),
                            new SqlParameterValue(Types.BIGINT, reviewed ? spedId : null),
                            new SqlParameterValue(Types.TIMESTAMP, reviewed ? Timestamp.valueOf(utc(ctx.now.minus(2, ChronoUnit.DAYS))) : null))
                    .update();
        }
    }

    // ---- Helpers ------------------------------------------------------------------------------------

    private record GradeLetter(String letter, BigDecimal gpa) {}

    private static GradeLetter letterFromPercentage(BigDecimal pct) {
        double p = pct.doubleValue();
        if (p >= 93.0) return new GradeLetter("A", new BigDecimal("4.000"));
        if (p >= 90.0) return new GradeLetter("A-", new BigDecimal("3.700"));
        if (p >= 87.0) return new GradeLetter("B+", new BigDecimal("3.300"));
        if (p >= 83.0) return new GradeLetter("B", new BigDecimal("3.000"));
        if (p >= 80.0) return new GradeLetter("B-", new BigDecimal("2.700"));
        if (p >= 77.0) return new GradeLetter("C+", new BigDecimal("2.300"));
        if (p >= 73.0) return new GradeLetter("C", new BigDecimal("2.000"));
        if (p >= 70.0) return new GradeLetter("C-", new BigDecimal("1.700"));
        if (p >= 67.0) return new GradeLetter("D+", new BigDecimal("1.300"));
        if (p >= 60.0) return new GradeLetter("D", new BigDecimal("1.000"));
        return new GradeLetter("F", new BigDecimal("0.000"));
    }

    private static void seedBellPeriod(
            JdbcClient db, String schoolName, String scheduleName, int periodNumber, String code,
            String name, String startsAt, String endsAt, int minutes, int sortOrder) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.bell_periods bp
                            JOIN dbo.bell_schedules bs ON bs.id = bp.bell_schedule_id
                            JOIN dbo.schools s ON s.id = bs.school_id
                            WHERE s.name = ? AND bs.name = ? AND bp.code = ?
                        )
                            INSERT INTO dbo.bell_periods (
                                bell_schedule_id, period_number, code, name, starts_at, ends_at,
                                instructional_minutes, is_attendance_period, sort_order
                            )
                            SELECT bs.id, ?, ?, ?, CAST(? AS TIME(0)), CAST(? AS TIME(0)), ?, 1, ?
                            FROM dbo.bell_schedules bs
                            JOIN dbo.schools s ON s.id = bs.school_id
                            JOIN dbo.school_years sy ON sy.id = bs.school_year_id
                            WHERE s.name = ? AND bs.name = ? AND sy.is_current = 1
                        """)
                .params(schoolName, scheduleName, code, periodNumber, code, name, startsAt, endsAt,
                        minutes, sortOrder, schoolName, scheduleName)
                .update();
    }

    private static long schoolIdByName(SeedContext ctx, String schoolName) {
        if (HIGH_SCHOOL.equals(schoolName)) {
            return ctx.highSchoolId;
        }
        if (ELEM_SCHOOL.equals(schoolName)) {
            return ctx.elemSchoolId;
        }
        if (CTE_SCHOOL.equals(schoolName) && ctx.cteSchoolId != null) {
            return ctx.cteSchoolId;
        }
        return ctx.highSchoolId;
    }

    private static Long schoolId(JdbcClient db, String name) {
        return db.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ?")
                .param(name).query(Long.class).optional().orElse(null);
    }

    /**
     * Computes the exact deterministic {@code plan_revision_sha256} matching
     * {@code SpedAccommodationReceiptService.computePlanRevisionSha256(...)}.
     */
    private static String computePlanRevisionSha256(JdbcClient db, long supportPlanId) {
        List<String> lines = db.sql("""
                        SELECT id, category, description, applies_to_host_schools,
                               accommodation_scope, state_assessment_program,
                               state_accommodation_code, is_modification,
                               frequency_or_condition, sort_order
                        FROM dbo.plan_accommodations
                        WHERE support_plan_id = ? AND active = 1
                        ORDER BY sort_order ASC, id ASC
                        """)
                .param(supportPlanId)
                .query((rs, n) -> rs.getLong("id")
                        + "|" + safeTrim(rs.getString("category"))
                        + "|" + safeTrim(rs.getString("description"))
                        + "|" + (rs.getBoolean("applies_to_host_schools") ? "1" : "0")
                        + "|" + safeTrim(rs.getString("accommodation_scope"))
                        + "|" + safeTrim(rs.getString("state_assessment_program"))
                        + "|" + safeTrim(rs.getString("state_accommodation_code"))
                        + "|" + (rs.getBoolean("is_modification") ? "1" : "0")
                        + "|" + safeTrim(rs.getString("frequency_or_condition"))
                        + "|" + rs.getInt("sort_order"))
                .list();
        StringBuilder canonical = new StringBuilder("v1|plan=").append(supportPlanId).append('\n');
        for (String line : lines) {
            canonical.append(line).append('\n');
        }
        return sha256Hex(canonical.toString());
    }

    /**
     * Produces a format-v2 AES-256-GCM envelope byte-compatible with {@code DistrictEnvelopeCipher} +
     * {@code WrappedDek} + {@code StabilityLiaisonService.decryptEnvelope(...)} using the conformance-only
     * stability-liaison KEK from {@code SpedDomainConfig}.
     */
    private static String encryptConformanceStabilityEnvelope(
            String districtSlug, String aadContext, String plaintext) {
        String slug = districtSlug.trim().toLowerCase(Locale.ROOT);
        String kekVersion = SpedDomainConfig.DEFAULT_KEK_VERSION;
        String purpose = StabilityLiaisonService.CRYPTO_PURPOSE;

        byte[] kekKey = sha256Bytes(CONFORMANCE_STABILITY_KEK_LABEL + ":" + kekVersion);
        byte[] dekBytes = new byte[32];
        byte[] dekIdBytes = new byte[8];
        try {
            SEED_CRYPTO_RANDOM.nextBytes(dekBytes);
            SEED_CRYPTO_RANDOM.nextBytes(dekIdBytes);
            String dekId = HexFormat.of().formatHex(dekIdBytes);

            byte[] wrapHeader = new byte[] {ENVELOPE_FORMAT_V2};
            byte[] wrapAad = concatBytes(
                    wrapHeader,
                    ("hydrogen-dr/dek-wrap/v2:" + slug + ":" + kekVersion + ":" + purpose + ":" + dekId)
                            .getBytes(StandardCharsets.UTF_8));
            byte[] wrappedBlob = aesGcmSeal(kekKey, wrapHeader, dekBytes, wrapAad);
            String encodedDek = "wdek2:" + slug + ":" + kekVersion + ":" + purpose + ":" + dekId + ":"
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(wrappedBlob);

            byte[] dataHeader = new byte[1 + dekIdBytes.length];
            dataHeader[0] = ENVELOPE_FORMAT_V2;
            System.arraycopy(dekIdBytes, 0, dataHeader, 1, dekIdBytes.length);
            byte[] dataAad = concatBytes(
                    dataHeader,
                    ("hydrogen-dr/data/v2:" + slug + ":" + purpose + ":" + aadContext)
                            .getBytes(StandardCharsets.UTF_8));
            byte[] sealedData = aesGcmSeal(
                    dekBytes, dataHeader, plaintext.getBytes(StandardCharsets.UTF_8), dataAad);
            String encodedCt = Base64.getUrlEncoder().withoutPadding().encodeToString(sealedData);

            return "{\"v\":2,\"dek\":\"" + encodedDek + "\",\"ct\":\"" + encodedCt + "\"}";
        } finally {
            Arrays.fill(kekKey, (byte) 0);
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    private static byte[] aesGcmSeal(byte[] keyBytes, byte[] header, byte[] plaintext, byte[] aad) {
        byte[] nonce = new byte[GCM_NONCE_BYTES];
        SEED_CRYPTO_RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, nonce));
            cipher.updateAAD(aad);
            byte[] sealed = cipher.doFinal(plaintext);
            byte[] out = new byte[header.length + GCM_NONCE_BYTES + sealed.length];
            System.arraycopy(header, 0, out, 0, header.length);
            System.arraycopy(nonce, 0, out, header.length, GCM_NONCE_BYTES);
            System.arraycopy(sealed, 0, out, header.length + GCM_NONCE_BYTES, sealed.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-256-GCM encryption failed while seeding stability case", e);
        }
    }

    private static byte[] concatBytes(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] sha256Bytes(String input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha256Hex(String input) {
        return sha256BytesHex(input.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256BytesHex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static LocalDate addWeekdays(LocalDate start, int businessDays) {
        LocalDate cursor = start;
        int remaining = Math.max(0, businessDays);
        while (remaining > 0) {
            cursor = cursor.plusDays(1);
            DayOfWeek dow = cursor.getDayOfWeek();
            if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) {
                remaining--;
            }
        }
        return cursor;
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
