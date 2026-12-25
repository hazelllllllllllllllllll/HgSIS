package org.hydrogen.showcase;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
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
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Showcase Seeder Part 3: Scales District A to ~750 students and populates daily-ops and
 * family-engagement tables (V004/V005/V007/V009/V044/V079/V085/V086/V088/V089).
 *
 * <p>Strictly idempotent, batch-accelerated, and append-only safe.
 */
public final class ShowcaseScaleAndDailySeeder {

    private static final Logger log = LoggerFactory.getLogger(ShowcaseScaleAndDailySeeder.class);

    private static final long DETERMINISTIC_SEED = 20261225L;
    private static final int BATCH_SIZE = 250;
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final LocalDate YEAR_START = LocalDate.of(2026, 8, 25);

    private static final String HIGH_SCHOOL = "Alder Ridge High School";
    private static final String ELEM_SCHOOL = "Cedar Creek Elementary";
    private static final String CTE_SCHOOL = "Lakeview Career Center";

    private static final String[] STUDENT_FIRST_NAMES = {
        "Aaliyah", "Aaron", "Abigail", "Adam", "Addison", "Adrian", "Aiden", "Alana", "Alejandro", "Alexa",
        "Alexander", "Alina", "Alyssa", "Amara", "Amir", "Amira", "Ananya", "Andre", "Andrea", "Angel",
        "Anna", "Anthony", "Aria", "Ariana", "Arjun", "Asher", "Aubrey", "Audrey", "Austin", "Ava",
        "Avery", "Ayaan", "Beatrice", "Bella", "Benjamin", "Bilal", "Blake", "Brayden", "Brianna", "Brody",
        "Brooklyn", "Caleb", "Camila", "Camille", "Carlos", "Caroline", "Carson", "Carter", "Charlotte", "Chase",
        "Chloe", "Christian", "Claire", "Clara", "Cole", "Colin", "Connor", "Cooper", "Daniel", "Darius",
        "David", "Delilah", "Diego", "Dominic", "Dylan", "Easton", "Eden", "Elena", "Eli", "Eliana",
        "Elias", "Elijah", "Elise", "Elizabeth", "Ella", "Ellie", "Emilia", "Emily", "Emma", "Enzo",
        "Eric", "Ethan", "Eva", "Evan", "Evelyn", "Everett", "Ezra", "Faith", "Farah", "Fatima",
        "Felix", "Finn", "Fiona", "Gabriel", "Gabriella", "Gavin", "Genesis", "Gianna", "Grace", "Grayson",
        "Hailey", "Hana", "Hannah", "Harper", "Harrison", "Hassan", "Hazel", "Henry", "Hudson", "Hunter",
        "Ibrahim", "Imani", "Isaac", "Isabel", "Isabella", "Isaiah", "Isla", "Ivan", "Jace", "Jack",
        "Jackson", "Jacob", "Jada", "Jade", "Jaden", "James", "Jasmine", "Javier", "Jayden", "Jillian",
        "Joanna", "Jocelyn", "Joel", "Jonas", "Jonathan", "Jordan", "Jorge", "Joseph", "Josephine", "Joshua",
        "Josiah", "Jude", "Julia", "Julian", "Juliana", "Kaden", "Kai", "Kaia", "Kamil", "Karim",
        "Katherine", "Kayla", "Kaylee", "Keira", "Kendra", "Kennedy", "Kevin", "Kieran", "Kylie", "Laila",
        "Landon", "Lauren", "Layla", "Leah", "Leila", "Leo", "Leon", "Leonardo", "Levi", "Liam",
        "Lila", "Lillian", "Lily", "Lincoln", "Logan", "Lola", "London", "Lucas", "Lucia", "Lucy",
        "Luis", "Luke", "Luna", "Lydia", "Mackenzie", "Madeline", "Madelyn", "Madison", "Mahira", "Makayla",
        "Malik", "Marco", "Marcus", "Margaret", "Maria", "Mariam", "Marisol", "Mason", "Mateo", "Matteo",
        "Matthew", "Maya", "Mei", "Melanie", "Melody", "Mia", "Micah", "Michael", "Mila", "Miles",
        "Milo", "Miriam", "Mohamed", "Morgan", "Nadia", "Naomi", "Natalia", "Natalie", "Nathan", "Nathaniel",
        "Nevaeh", "Nicholas", "Nico", "Noah", "Nolan", "Noor", "Nora", "Norah", "Oliver", "Olivia",
        "Omar", "Owen", "Paige", "Paisley", "Parker", "Patrick", "Paul", "Penelope", "Peyton", "Piper",
        "Preston", "Priya", "Quinn", "Rachel", "Rafael", "Rami", "Rayan", "Reagan", "Rebecca", "Reese",
        "Riley", "Riya", "Robert", "Rohan", "Roman", "Rowan", "Ruby", "Ryan", "Ryder", "Sadie",
        "Safa", "Salma", "Sam", "Samantha", "Samir", "Samira", "Samuel", "Santiago", "Sara", "Sarah",
        "Savannah", "Sawyer", "Scarlett", "Sean", "Sebastian", "Selena", "Serenity", "Sienna", "Silas", "Skylar",
        "Sofia", "Sophia", "Stella", "Summer", "Sydney", "Tahmid", "Talia", "Tanya", "Tariq", "Taylor",
        "Teagan", "Tessa", "Theo", "Theodore", "Thomas", "Timothy", "Tristan", "Tyler", "Valeria", "Valerie",
        "Vanessa", "Victor", "Victoria", "Vincent", "Violet", "Vivian", "Wesley", "Weston", "William", "Willow",
        "Wyatt", "Xavier", "Yasmin", "Yusuf", "Zachary", "Zain", "Zainab", "Zara", "Zayden", "Zoe"
    };

    private static final String[] MIDDLE_NAMES = {
        "Alexander", "Ann", "Avery", "Benjamin", "Claire", "Daniel", "David", "Edward", "Elena", "Elizabeth",
        "Faith", "Frances", "Gabriel", "Grace", "Hannah", "Henry", "Imani", "James", "Jane", "Jean",
        "Joseph", "Jude", "June", "Karim", "Katherine", "Lee", "Louise", "Luis", "Lynn", "Mae",
        "Marie", "Michael", "Nadia", "Noor", "Owen", "Paul", "Quinn", "Rami", "Rayan", "Renee",
        "Robert", "Rose", "Samuel", "Sofia", "Thomas", "Victoria", "William", "Zain"
    };

    private static final String[] FAMILY_LAST_NAMES = {
        "Abadi", "Abbas", "Acosta", "Adams", "Aguilar", "Ahmed", "Akhtar", "Al-Hashimi", "Al-Mansoor", "Ali",
        "Allen", "Alvarado", "Alvarez", "Amin", "Anderson", "Andrade", "Arias", "Armstrong", "Arnold", "Austin",
        "Avery", "Ayala", "Aziz", "Bailey", "Baird", "Baker", "Banerjee", "Banks", "Barker", "Barnes",
        "Barnett", "Barrett", "Bauer", "Bautista", "Becker", "Begum", "Bell", "Benitez", "Bennett", "Benson",
        "Berger", "Berry", "Bhatia", "Bishop", "Black", "Blair", "Boerema", "Booker", "Bowen", "Boyd",
        "Bradley", "Brady", "Brennan", "Brewer", "Brooks", "Brown", "Bryant", "Burke", "Burns", "Burton",
        "Butler", "Cabrera", "Calderon", "Caldwell", "Camacho", "Cameron", "Campbell", "Campos", "Cardenas", "Carlson",
        "Carpenter", "Carr", "Carrillo", "Carroll", "Carter", "Castaneda", "Castillo", "Castro", "Chambers", "Chan",
        "Chandra", "Chang", "Chapman", "Chaudhry", "Chavez", "Chen", "Cheng", "Cho", "Choi", "Chowdhury",
        "Christensen", "Clark", "Clarke", "Clay", "Cole", "Coleman", "Collins", "Colon", "Contreras", "Cook",
        "Cooper", "Cortez", "Cox", "Craig", "Crawford", "Cross", "Cruz", "Cunningham", "Curtis", "Dabrowski",
        "Daniels", "Das", "Davidson", "Davis", "Dawson", "Day", "DeVries", "Dean", "Delgado", "Diaz",
        "Dixon", "Dominguez", "Douglas", "Doyle", "Duncan", "Dunn", "Duran", "Edwards", "El-Sayed", "Elliott",
        "Ellis", "Erickson", "Escobar", "Espinoza", "Estrada", "Evans", "Farah", "Farouk", "Ferguson", "Fernandez",
        "Fields", "Figueroa", "Fischer", "Fisher", "Fitzgerald", "Fleming", "Fletcher", "Flores", "Ford", "Foster",
        "Fowler", "Fox", "Francis", "Franco", "Frank", "Franklin", "Frazier", "Freeman", "Fuentes", "Fuller",
        "Gallagher", "Gallegos", "Garcia", "Gardner", "Garrett", "Garza", "George", "Ghosh", "Gibson", "Gilbert",
        "Gomez", "Gonzales", "Gonzalez", "Goodman", "Gordon", "Graham", "Grant", "Graves", "Gray", "Green",
        "Greene", "Gregory", "Griffin", "Guerrero", "Gupta", "Gutierrez", "Guzman", "Habib", "Haddad", "Hahn",
        "Hale", "Hall", "Hamid", "Hamilton", "Hammond", "Hampton", "Han", "Hancock", "Hansen", "Hanson",
        "Hardy", "Harmon", "Harper", "Harrington", "Harris", "Harrison", "Hart", "Harvey", "Hasan", "Hassan",
        "Hawkins", "Hayes", "Haynes", "Henderson", "Henry", "Hernandez", "Herrera", "Hicks", "Higgins", "Hill",
        "Hines", "Ho", "Hodges", "Hoffman", "Holland", "Holloway", "Holmes", "Holt", "Hopkins", "Horton",
        "Hossain", "House", "Howard", "Howell", "Huang", "Hubbard", "Hudson", "Huff", "Hughes", "Hunt",
        "Hunter", "Hussain", "Ibarra", "Ibrahim", "Ingram", "Iqbal", "Islam", "Jackson", "Jacobs", "Jain",
        "James", "Jankowski", "Jenkins", "Jennings", "Jensen", "Jimenez", "Johnson", "Johnston", "Jones", "Jordan",
        "Joseph", "Juarez", "Kaczmarek", "Kaminski", "Kang", "Kapoor", "Karim", "Kaur", "Keller", "Kelley",
        "Kelly", "Kennedy", "Kerr", "Khalil", "Khan", "Khoury", "Kim", "King", "Klein", "Knight",
        "Kowalczyk", "Kowalski", "Kramer", "Krishnan", "Kumar", "Lambert", "Lane", "Lara", "Larson", "Lawrence",
        "Lawson", "Le", "Leal", "Lee", "Leon", "Leonard", "Lewis", "Li", "Lin", "Lindsey",
        "Little", "Liu", "Lloyd", "Logan", "Long", "Lopez", "Love", "Lowe", "Lozano", "Lucas",
        "Luna", "Lynch", "Lyons", "Macias", "Mack", "Mahmood", "Maldonado", "Malik", "Mann", "Manning",
        "Mansour", "Marin", "Marquez", "Marsh", "Marshall", "Martin", "Martinez", "Mason", "Massey", "Mathews",
        "Mathis", "Matthews", "Maxwell", "May", "Mayer", "Maynard", "McBride", "McCarthy", "McClain", "McCoy",
        "McDonald", "McGee", "McGuire", "McIntosh", "McKenzie", "McKinney", "McLaughlin", "McLean", "Medina", "Mehta",
        "Mejia", "Melendez", "Mendez", "Mendoza", "Mercado", "Mercer", "Meyer", "Meza", "Miles", "Miller",
        "Mills", "Miranda", "Mitchell", "Molina", "Monroe", "Montes", "Montgomery", "Montoya", "Moody", "Moon",
        "Moore", "Morales", "Moran", "Moreno", "Morgan", "Morris", "Morrison", "Morrow", "Morse", "Morton",
        "Moses", "Mosley", "Moss", "Moyer", "Mueller", "Mullen", "Mullins", "Munoz", "Murphy", "Murray"
    };

    private static final String[] GUARDIAN_FIRST_A = {
        "Aisha", "Alicia", "Amina", "Andrea", "Angela", "Anika", "Anna", "Barbara", "Beatriz", "Bethany",
        "Brenda", "Carla", "Carmen", "Carolina", "Catherine", "Cheryl", "Christine", "Claudia", "Colleen", "Cynthia",
        "Danielle", "Deborah", "Denise", "Diana", "Elena", "Elizabeth", "Erica", "Farida", "Fatima", "Gabriela",
        "Gina", "Gloria", "Hannah", "Heather", "Holly", "Huda", "Ingrid", "Janet", "Jennifer", "Jessica",
        "Joanne", "Julie", "Karen", "Katherine", "Kathleen", "Kimberly", "Kristen", "Laura", "Leila", "Linda",
        "Lisa", "Lori", "Lubna", "Maria", "Marisol", "Mary", "Meera", "Melissa", "Michelle", "Mona",
        "Monica", "Nadia", "Nancy", "Naomi", "Nasrin", "Nicole", "Nora", "Patricia", "Paula", "Priya",
        "Rachel", "Rebecca", "Renee", "Rima", "Rosa", "Rukhsana", "Salma", "Sandra", "Sara", "Sarah",
        "Sharon", "Shirin", "Sonia", "Stephanie", "Sunita", "Susan", "Tanya", "Teresa", "Tiffany", "Valerie",
        "Vanessa", "Veronica", "Wendy", "Yasmin", "Yolanda", "Zainab"
    };

    private static final String[] GUARDIAN_FIRST_B = {
        "Aaron", "Abdul", "Ahmed", "Alan", "Alejandro", "Andrew", "Anthony", "Arjun", "Brandon", "Brian",
        "Carlos", "Charles", "Christopher", "Craig", "Daniel", "David", "Dennis", "Derek", "Donald", "Douglas",
        "Edward", "Eric", "Faisal", "Fernando", "Frank", "Gary", "George", "Gregory", "Hector", "Imran",
        "James", "Jason", "Javier", "Jeffrey", "Jeremy", "John", "Jonathan", "Jorge", "Joseph", "Joshua",
        "Kamrul", "Karim", "Keith", "Kenneth", "Kevin", "Khalid", "Lawrence", "Luis", "Marc", "Marco",
        "Mark", "Martin", "Matthew", "Michael", "Miguel", "Nabil", "Nathan", "Nicholas", "Omar", "Patrick",
        "Paul", "Peter", "Philip", "Rafael", "Rajesh", "Rami", "Raymond", "Ricardo", "Richard", "Robert",
        "Ronald", "Ryan", "Samir", "Samuel", "Scott", "Sean", "Sergio", "Shawn", "Stephen", "Steven",
        "Tariq", "Thomas", "Timothy", "Victor", "Vincent", "William", "Youssef", "Zahid"
    };

    private static final String[] EMERGENCY_FIRST_NAMES = {
        "Alice", "Arthur", "Beverly", "Bruce", "Carol", "Cesar", "Diane", "Dolores", "Donald", "Doris",
        "Eduardo", "Eileen", "Elaine", "Farah", "Frank", "Gerald", "Gloria", "Greg", "Hana", "Helen",
        "Irene", "Jamal", "Janice", "Jerry", "Joan", "Joyce", "Judith", "Karima", "Keith", "Lillian",
        "Lois", "Lucia", "Manuel", "Margaret", "Marilyn", "Marlene", "Martha", "Nasir", "Norma", "Oscar",
        "Pamela", "Peggy", "Phyllis", "Ralph", "Ramon", "Roger", "Ronald", "Rosemary", "Ruben", "Ruth",
        "Salim", "Shirley", "Sylvia", "Tariq", "Virginia", "Walter"
    };

    private static final String[] STREETS = {
        "Maple Ridge Rd", "Birchwood Ln", "Huron River Dr", "Oak Valley Ct", "Cedar Creek Blvd",
        "Washtenaw Ave", "Plymouth Trail", "Cherry Hill Rd", "Lilley Creek Dr", "Sheldon Park Way",
        "Ann Arbor Trl", "Saginaw Way", "Haggerty Crossing", "Beck Hollow Ln", "Ridgewood Terrace",
        "Canton Woods Dr", "Northville Pines Ct", "Saline Meadow Rd", "Willow Run Pkwy", "Lakeshore Crest Dr",
        "Ford Rd", "Joy Creek Ln", "Warren Woods Blvd", "Geddes Glen Ct", "Dexter Meadow Dr",
        "Six Mile Trail", "Seven Mile Hollow", "Farmington Ridge Rd", "Barton Hills Way", "Liberty Crossing Dr"
    };

    private static final String[] CITIES = {
        "Plymouth", "Canton", "Northville", "Ann Arbor", "Saline", "Livonia", "Novi", "Ypsilanti", "Dearborn", "Dexter"
    };

    private static final String[] ZIPS = {
        "48170", "48187", "48167", "48104", "48176", "48150", "48375", "48197", "48124", "48130"
    };

    private static final String[] ETHNICITIES = {
        "Not Hispanic or Latino", "Not Hispanic or Latino", "Not Hispanic or Latino",
        "Hispanic or Latino", "Not Hispanic or Latino"
    };

    private static final String[] RACES = {
        "White", "Black or African American", "Asian", "Two or More Races",
        "White", "White", "Middle Eastern or North African", "Asian"
    };

    private ShowcaseScaleAndDailySeeder() {}

    /**
     * Scales District A up to ~750 students and populates all empty daily-ops and family-engagement
     * tables idempotently. Safe to invoke repeatedly.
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

        if (districtId == null || yearId == null || highSchoolId == null || elemSchoolId == null) {
            log.warn("ShowcaseScaleAndDailySeeder skipped: District A baseline entities not initialized yet.");
            return;
        }
        long resolvedCteId = cteSchoolId != null ? cteSchoolId : highSchoolId;

        // Ensure Cedar Creek Elementary has elementary_ampm attendance mode and lunch counts enabled.
        db.sql("""
                        UPDATE dbo.schools
                           SET attendance_mode = N'elementary_ampm',
                               lunch_count_enabled = 1,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                           AND (attendance_mode <> N'elementary_ampm' OR lunch_count_enabled = 0)
                        """)
                .param(elemSchoolId)
                .update();

        SeedContext ctx = new SeedContext(
                districtId, yearId, highSchoolId, elemSchoolId, resolvedCteId, today, now, rng);

        loadUsersAndStaff(ctx, db);
        seedTermsAndGradingScales(ctx, db);
        seedScaledStudentsHouseholdsAndContacts(ctx, db, jt);
        seedElemSpecialsAndStudentSchedules(ctx, db, jt);
        seedGradebookVolume(ctx, db, jt);
        seedAttendanceAndElementaryMarks(ctx, db, jt);
        seedMorningBriefingAndLunchRollcall(ctx, db, jt);
        seedStudentGroups(ctx, db, jt);
        seedDigitalHallPassAndClinicEPass(ctx, db, jt);
        seedFamilyMessagingAndWeeklyDigests(ctx, db, jt);
        seedParentTeacherConferences(ctx, db, jt);

        long elapsedMs = System.currentTimeMillis() - startedAtMs;
        log.info("ShowcaseScaleAndDailySeeder completed for District A in {} ms", elapsedMs);
    }

    // ---- Shared Context & Internal Records ---------------------------------------------------------

    private static final class SeedContext {
        final long districtId;
        final long schoolYearId;
        final long highSchoolId;
        final long elemSchoolId;
        final long cteSchoolId;
        final LocalDate today;
        final Instant now;
        final Random rng;

        final Map<String, Long> userIdByEmail = new HashMap<>();
        long adminUserId;
        long registrarUserId;
        long schoolAdminUserId;
        long clerkUserId;
        long counselorUserId;
        long nurseUserId;
        long defaultTeacherUserId;

        Long s1TermId;
        Long s2TermId;
        Long q1PeriodId;

        final Map<String, Long> sectionIdByKey = new HashMap<>();
        final Map<Long, Long> sectionSchoolById = new HashMap<>();
        final Map<Long, Long> sectionPrimaryTeacherById = new HashMap<>();
        final Map<Long, String> sectionRoomById = new HashMap<>();
        final List<Long> elemHomeroomSectionIds = new ArrayList<>();

        // Recent weekdays (last 5 weekdays + today) for elementary AM/PM marks, lunch counts, briefing
        final List<LocalDate> recentSixDays = new ArrayList<>();
        // Cached daily lunch totals per (sectionId, date) computed from AM marks
        final Map<String, LunchTally> lunchTallies = new HashMap<>();

        SeedContext(
                long districtId,
                long schoolYearId,
                long highSchoolId,
                long elemSchoolId,
                long cteSchoolId,
                LocalDate today,
                Instant now,
                Random rng) {
            this.districtId = districtId;
            this.schoolYearId = schoolYearId;
            this.highSchoolId = highSchoolId;
            this.elemSchoolId = elemSchoolId;
            this.cteSchoolId = cteSchoolId;
            this.today = today;
            this.now = now;
            this.rng = rng;
        }
    }

    private record LunchTally(int hot, int cold, int sack, int milk, int home, int excludedAbsent) {
        int totalMeals() {
            return hot + cold + sack + milk;
        }
    }

    private record StudentRow(
            long id, long schoolId, String sisId, String firstName, String lastName, String gradeLevel) {}

    private record GuardianStudentPair(
            long guardianId,
            Long guardianUserId,
            String guardianEmail,
            String guardianFirst,
            String guardianLast,
            String preferredLanguage,
            long studentId,
            long schoolId,
            String studentSisId,
            String studentFirst,
            String studentLast,
            String gradeLevel) {}

    // ---- 0. Load Users & Staff References ----------------------------------------------------------

    private static void loadUsersAndStaff(SeedContext ctx, JdbcClient db) {
        db.sql("SELECT email, id FROM dbo.users WHERE status = N'active'")
                .query((rs, n) -> Map.entry(rs.getString(1).toLowerCase(Locale.ROOT), rs.getLong(2)))
                .list()
                .forEach(e -> ctx.userIdByEmail.put(e.getKey(), e.getValue()));

        long anyUser = ctx.userIdByEmail.values().stream().findFirst().orElse(1L);
        ctx.adminUserId = pickUser(ctx, anyUser, "admin@a.test");
        ctx.registrarUserId = pickUser(ctx, ctx.adminUserId, "registrar.a@a.test", "registrar@a.test");
        ctx.schoolAdminUserId = pickUser(ctx, ctx.adminUserId, "schooladmin@a.test", "principal.a@a.test");
        ctx.clerkUserId = pickUser(ctx, ctx.adminUserId, "clerk.a@a.test", "attendance.a@a.test");
        ctx.counselorUserId = pickUser(ctx, ctx.adminUserId, "showcase.c01@a.test", "counselor.a@a.test");
        ctx.nurseUserId = pickUser(ctx, ctx.adminUserId, "showcase.n01@a.test", "nurse.a@a.test");
        ctx.defaultTeacherUserId = pickUser(ctx, ctx.adminUserId, "showcase.t01@a.test", "teacher.a@a.test");
    }

    private static long pickUser(SeedContext ctx, long fallback, String... emails) {
        for (String e : emails) {
            Long id = ctx.userIdByEmail.get(e.toLowerCase(Locale.ROOT));
            if (id != null) {
                return id;
            }
        }
        return fallback;
    }

    // ---- 1. Terms & Grading Scales (V004 / V007 / V009) --------------------------------------------

    private static void seedTermsAndGradingScales(SeedContext ctx, JdbcClient db) {
        Integer termCount = db.sql("SELECT COUNT(*) FROM dbo.terms WHERE school_year_id = ?")
                .param(ctx.schoolYearId)
                .query(Integer.class)
                .single();

        if (termCount == null || termCount == 0) {
            record TermDef(String code, String name, String kind, LocalDate start, LocalDate end) {}
            List<TermDef> defs = List.of(
                    new TermDef("S1", "Semester 1", "semester", LocalDate.of(2026, 8, 25), LocalDate.of(2027, 1, 15)),
                    new TermDef("S2", "Semester 2", "semester", LocalDate.of(2027, 1, 19), LocalDate.of(2027, 6, 11)),
                    new TermDef("Q1", "Quarter 1", "quarter", LocalDate.of(2026, 8, 25), LocalDate.of(2026, 10, 30)),
                    new TermDef("Q2", "Quarter 2", "quarter", LocalDate.of(2026, 11, 2), LocalDate.of(2027, 1, 15)),
                    new TermDef("Q3", "Quarter 3", "quarter", LocalDate.of(2027, 1, 19), LocalDate.of(2027, 3, 26)),
                    new TermDef("Q4", "Quarter 4", "quarter", LocalDate.of(2027, 4, 5), LocalDate.of(2027, 6, 11))
            );
            for (TermDef td : defs) {
                boolean isCurrent = (!ctx.today.isBefore(td.start()) && !ctx.today.isAfter(td.end()))
                        || (ctx.today.isBefore(YEAR_START) && ("S1".equals(td.code()) || "Q1".equals(td.code())));
                db.sql("""
                                INSERT INTO dbo.terms (
                                    school_year_id, school_id, code, name, term_kind, starts_on, ends_on, is_current
                                )
                                VALUES (?, NULL, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(ctx.schoolYearId, td.code(), td.name(), td.kind(),
                                Date.valueOf(td.start()), Date.valueOf(td.end()), isCurrent ? 1 : 0)
                        .update();
            }
        }

        ctx.s1TermId = db.sql("""
                        SELECT TOP (1) id FROM dbo.terms
                        WHERE school_year_id = ? AND (code = N'S1' OR name LIKE N'Semester 1%')
                        ORDER BY id ASC
                        """)
                .param(ctx.schoolYearId).query(Long.class).optional().orElse(null);
        ctx.s2TermId = db.sql("""
                        SELECT TOP (1) id FROM dbo.terms
                        WHERE school_year_id = ? AND (code = N'S2' OR name LIKE N'Semester 2%')
                        ORDER BY id ASC
                        """)
                .param(ctx.schoolYearId).query(Long.class).optional().orElse(null);

        ctx.q1PeriodId = db.sql("""
                        SELECT TOP (1) id FROM dbo.grading_periods
                        WHERE school_year_id = ? AND code = N'Q1'
                        ORDER BY id ASC
                        """)
                .param(ctx.schoolYearId).query(Long.class).optional().orElse(null);
        if (ctx.q1PeriodId == null) {
            ctx.q1PeriodId = db.sql("""
                            SELECT TOP (1) id FROM dbo.grading_periods
                            WHERE school_year_id = ?
                            ORDER BY starts_on ASC, id ASC
                            """)
                    .param(ctx.schoolYearId).query(Long.class).optional().orElse(null);
        }

        // Seed dbo.grading_scales if empty: Standard A-F Letter Scale (district-wide) + K-5 Standards 1-4 Scale.
        Integer scaleCount = db.sql("SELECT COUNT(*) FROM dbo.grading_scales")
                .query(Integer.class).single();
        if (scaleCount == null || scaleCount == 0) {
            String letterRulesJson = """
                    [
                      {"letter":"A","min_percent":93.00,"gpa_points":4.000,"honors_gpa_points":4.500,"ap_gpa_points":5.000,"earns_credit":true},
                      {"letter":"A-","min_percent":90.00,"gpa_points":3.700,"honors_gpa_points":4.200,"ap_gpa_points":4.700,"earns_credit":true},
                      {"letter":"B+","min_percent":87.00,"gpa_points":3.300,"honors_gpa_points":3.800,"ap_gpa_points":4.300,"earns_credit":true},
                      {"letter":"B","min_percent":83.00,"gpa_points":3.000,"honors_gpa_points":3.500,"ap_gpa_points":4.000,"earns_credit":true},
                      {"letter":"B-","min_percent":80.00,"gpa_points":2.700,"honors_gpa_points":3.200,"ap_gpa_points":3.700,"earns_credit":true},
                      {"letter":"C+","min_percent":77.00,"gpa_points":2.300,"honors_gpa_points":2.800,"ap_gpa_points":3.300,"earns_credit":true},
                      {"letter":"C","min_percent":73.00,"gpa_points":2.000,"honors_gpa_points":2.500,"ap_gpa_points":3.000,"earns_credit":true},
                      {"letter":"C-","min_percent":70.00,"gpa_points":1.700,"honors_gpa_points":2.200,"ap_gpa_points":2.700,"earns_credit":true},
                      {"letter":"D+","min_percent":67.00,"gpa_points":1.300,"honors_gpa_points":1.800,"ap_gpa_points":2.300,"earns_credit":true},
                      {"letter":"D","min_percent":63.00,"gpa_points":1.000,"honors_gpa_points":1.500,"ap_gpa_points":2.000,"earns_credit":true},
                      {"letter":"D-","min_percent":60.00,"gpa_points":0.700,"honors_gpa_points":1.200,"ap_gpa_points":1.700,"earns_credit":true},
                      {"letter":"F","min_percent":0.00,"gpa_points":0.000,"honors_gpa_points":0.000,"ap_gpa_points":0.000,"earns_credit":false}
                    ]
                    """.replaceAll("\\s+", "");

            String standardsRulesJson = """
                    [
                      {"letter":"4","label":"Exceeds Standard","min_percent":90.00,"gpa_points":4.000,"honors_gpa_points":4.000,"ap_gpa_points":4.000,"earns_credit":true},
                      {"letter":"3","label":"Meets Standard","min_percent":75.00,"gpa_points":3.000,"honors_gpa_points":3.000,"ap_gpa_points":3.000,"earns_credit":true},
                      {"letter":"2","label":"Approaching Standard","min_percent":60.00,"gpa_points":2.000,"honors_gpa_points":2.000,"ap_gpa_points":2.000,"earns_credit":true},
                      {"letter":"1","label":"Beginning","min_percent":0.00,"gpa_points":1.000,"honors_gpa_points":1.000,"ap_gpa_points":1.000,"earns_credit":false}
                    ]
                    """.replaceAll("\\s+", "");

            db.sql("""
                            INSERT INTO dbo.grading_scales (school_id, name, is_default, scale_type, rules_json)
                            VALUES (NULL, N'Standard A-F Letter Scale', 1, N'letter', ?)
                            """)
                    .param(letterRulesJson)
                    .update();

            db.sql("""
                            INSERT INTO dbo.grading_scales (school_id, name, is_default, scale_type, rules_json)
                            VALUES (?, N'K-5 Standards 1-4 Scale', 1, N'standards', ?)
                            """)
                    .params(ctx.elemSchoolId, standardsRulesJson)
                    .update();
        }
    }

    // ---- 2. Scale Students (A-3001..A-3600), Households, Guardians, Emergency Contacts, Portal Accts

    private static void seedScaledStudentsHouseholdsAndContacts(
            SeedContext ctx, JdbcClient db, JdbcTemplate jt) {

        Integer currentStudentCount = db.sql("SELECT COUNT(*) FROM dbo.students")
                .query(Integer.class).single();
        Integer existingScaleCount = db.sql("SELECT COUNT(*) FROM dbo.students WHERE sis_id LIKE N'A-3%'")
                .query(Integer.class).single();

        boolean shouldScaleStudents = (currentStudentCount == null || currentStudentCount < 700)
                || (existingScaleCount != null && existingScaleCount > 0 && existingScaleCount < 600);

        // 390 households: 150 with 2 siblings (300), 30 with 3 siblings (90), 210 single-child (210) -> 600 students!
        final int totalHouseholds = 390;
        final int totalNewStudents = 600;

        record HouseholdDef(int idx, String street, String city, String zip, String lastName, String lang) {}
        record StudentDef(
                String sisId,
                String uic,
                String firstName,
                String middleName,
                String lastName,
                String gradeLevel,
                LocalDate birthDate,
                String gender,
                Integer cohortYear,
                long schoolId,
                int householdIdx,
                String stateFieldsJson) {}
        record GuardianDef(
                int householdIdx,
                String email,
                String firstName,
                String lastName,
                String phone,
                String lang,
                boolean interpreterNeeded,
                String relationship,
                int priority,
                boolean provisionUser) {}

        // Build deterministic household metadata (always built so sibling/guardian/portal passes are idempotent).
        List<HouseholdDef> hhDefs = new ArrayList<>(totalHouseholds);
        for (int h = 0; h < totalHouseholds; h++) {
            int houseNo = 3100 + (h * 13);
            String street = houseNo + " " + STREETS[h % STREETS.length];
            String city = CITIES[h % CITIES.length];
            String zip = ZIPS[h % ZIPS.length];
            String lastName = FAMILY_LAST_NAMES[h % FAMILY_LAST_NAMES.length];
            int langRoll = h % 100;
            String lang;
            if (langRoll < 12) {
                lang = "es";
            } else if (langRoll < 21) {
                lang = "ar";
            } else if (langRoll < 28) {
                lang = "bn";
            } else {
                lang = "en";
            }
            hhDefs.add(new HouseholdDef(h, street, city, zip, lastName, lang));
        }

        // Build household assignment slots for 600 students (~46% multi-sibling households).
        int[] studentHouseholdIdx = new int[totalNewStudents];
        int slot = 0;
        for (int h = 0; h < 150; h++) {
            studentHouseholdIdx[slot++] = h;
            studentHouseholdIdx[slot++] = h;
        }
        for (int h = 150; h < 180; h++) {
            studentHouseholdIdx[slot++] = h;
            studentHouseholdIdx[slot++] = h;
            studentHouseholdIdx[slot++] = h;
        }
        for (int h = 180; h < 390; h++) {
            studentHouseholdIdx[slot++] = h;
        }

        // School & grade allocation for 600 students:
        // 260 Alder Ridge HS (09-12: 65 each), 250 Cedar Creek Elem (K:40, 01-05:42 each), 90 Lakeview CTE (10:25, 11:35, 12:30).
        String[] gradeSlots = new String[totalNewStudents];
        long[] schoolSlots = new long[totalNewStudents];
        int gCursor = 0;
        String[] hsGrades = {"09", "10", "11", "12"};
        for (String g : hsGrades) {
            for (int k = 0; k < 65; k++) {
                gradeSlots[gCursor] = g;
                schoolSlots[gCursor] = ctx.highSchoolId;
                gCursor++;
            }
        }
        String[] elemGrades = {"K", "01", "02", "03", "04", "05"};
        int[] elemCounts = {40, 42, 42, 42, 42, 42};
        for (int gi = 0; gi < elemGrades.length; gi++) {
            for (int k = 0; k < elemCounts[gi]; k++) {
                gradeSlots[gCursor] = elemGrades[gi];
                schoolSlots[gCursor] = ctx.elemSchoolId;
                gCursor++;
            }
        }
        String[] cteGrades = {"10", "11", "12"};
        int[] cteCounts = {25, 35, 30};
        for (int gi = 0; gi < cteGrades.length; gi++) {
            for (int k = 0; k < cteCounts[gi]; k++) {
                gradeSlots[gCursor] = cteGrades[gi];
                schoolSlots[gCursor] = ctx.cteSchoolId;
                gCursor++;
            }
        }

        // Interleave studentHouseholdIdx deterministically so sibling households span HS + Elementary + CTE.
        List<StudentDef> studentDefs = new ArrayList<>(totalNewStudents);
        for (int i = 0; i < totalNewStudents; i++) {
            int hhIdx = studentHouseholdIdx[(i * 73 + 19) % totalNewStudents];
            HouseholdDef hh = hhDefs.get(hhIdx);
            String sisId = "A-" + (3001 + i);
            String uic = String.format(Locale.ROOT, "994040%04d", i + 1);
            String firstName = STUDENT_FIRST_NAMES[(i * 7 + ctx.rng.nextInt(5)) % STUDENT_FIRST_NAMES.length];
            String middleName = MIDDLE_NAMES[(i + ctx.rng.nextInt(MIDDLE_NAMES.length)) % MIDDLE_NAMES.length];
            String grade = gradeSlots[i];
            long schId = schoolSlots[i];
            Integer cohortYear = cohortYearForGrade(grade);
            LocalDate dob = birthDateForGrade(grade, ctx.rng);
            int gRoll = ctx.rng.nextInt(100);
            String gender = gRoll < 49 ? "F" : (gRoll < 98 ? "M" : "X");
            String ethnicity = "es".equals(hh.lang())
                    ? "Hispanic or Latino"
                    : ETHNICITIES[ctx.rng.nextInt(ETHNICITIES.length)];
            String race = switch (hh.lang()) {
                case "bn" -> "Asian";
                case "ar" -> "Middle Eastern or North African";
                case "es" -> "White";
                default -> RACES[ctx.rng.nextInt(RACES.length)];
            };
            String stateFieldsJson = "{\"ethnicity\":\"" + ethnicity
                    + "\",\"race\":\"" + race
                    + "\",\"home_language\":\"" + hh.lang() + "\"}";
            studentDefs.add(new StudentDef(
                    sisId, uic, firstName, middleName, hh.lastName(),
                    grade, dob, gender, cohortYear, schId, hhIdx, stateFieldsJson));
        }

        // 2a. Batch-insert missing scaled students (only when scaling needed).
        if (shouldScaleStudents) {
            Set<String> existingScaleSis = new HashSet<>(db.sql(
                            "SELECT sis_id FROM dbo.students WHERE sis_id LIKE N'A-3%'")
                    .query(String.class).list());
            List<StudentDef> missingStudents = studentDefs.stream()
                    .filter(s -> !existingScaleSis.contains(s.sisId()))
                    .toList();
            if (!missingStudents.isEmpty()) {
                jt.batchUpdate("""
                        INSERT INTO dbo.students (
                            school_id, sis_id, uic, state_student_id, first_name, middle_name, last_name,
                            birth_date, gender, grade_level, graduation_cohort_year, state_fields_json, status
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'active')
                        """,
                        missingStudents,
                        BATCH_SIZE,
                        (ps, s) -> {
                            ps.setLong(1, s.schoolId());
                            ps.setString(2, s.sisId());
                            ps.setString(3, s.uic());
                            ps.setString(4, s.uic());
                            ps.setString(5, s.firstName());
                            ps.setString(6, s.middleName());
                            ps.setString(7, s.lastName());
                            ps.setDate(8, Date.valueOf(s.birthDate()));
                            ps.setString(9, s.gender());
                            ps.setString(10, s.gradeLevel());
                            if (s.cohortYear() != null) {
                                ps.setShort(11, s.cohortYear().shortValue());
                            } else {
                                ps.setNull(11, Types.SMALLINT);
                            }
                            ps.setString(12, s.stateFieldsJson());
                        });
            }
        }

        // Load scaled student IDs map.
        Map<String, Long> scaleStudentIdBySis = new LinkedHashMap<>();
        db.sql("SELECT sis_id, id FROM dbo.students WHERE sis_id LIKE N'A-3%' ORDER BY sis_id ASC")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                .list()
                .forEach(e -> scaleStudentIdBySis.put(e.getKey(), e.getValue()));

        // 2b. Batch-insert missing active primary enrollments for scaled students.
        Set<Long> enrolledScaleIds = new HashSet<>(db.sql("""
                        SELECT e.student_id
                        FROM dbo.enrollments e
                        JOIN dbo.students s ON s.id = e.student_id
                        WHERE s.sis_id LIKE N'A-3%' AND e.end_date IS NULL
                        """)
                .query(Long.class).list());
        List<StudentDef> missingEnrollments = studentDefs.stream()
                .filter(s -> {
                    Long sid = scaleStudentIdBySis.get(s.sisId());
                    return sid != null && !enrolledScaleIds.contains(sid);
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
                        ps.setLong(1, scaleStudentIdBySis.get(s.sisId()));
                        ps.setLong(2, s.schoolId());
                        ps.setLong(3, ctx.schoolYearId);
                        ps.setString(4, s.gradeLevel());
                        ps.setDate(5, Date.valueOf(YEAR_START));
                        ps.setBigDecimal(6, new BigDecimal("1.00"));
                    });
        }

        // 2c. Batch-insert 390 households.
        Map<String, Long> householdIdByStreet = new HashMap<>();
        db.sql("SELECT street_line_1, id FROM dbo.households WHERE street_line_1 IS NOT NULL")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                .list()
                .forEach(e -> householdIdByStreet.put(e.getKey(), e.getValue()));

        List<HouseholdDef> missingHouseholds = hhDefs.stream()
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
                        ps.setDate(4, Date.valueOf(LocalDate.of(2026, 8, 14)));
                    });
            db.sql("SELECT street_line_1, id FROM dbo.households WHERE street_line_1 IS NOT NULL")
                    .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)))
                    .list()
                    .forEach(e -> householdIdByStreet.put(e.getKey(), e.getValue()));
        }

        // 2d. Batch-insert 600 guardians (210 two-guardian households + 180 single-guardian households).
        // Provision real dbo.users accounts for the first 36 primary guardians so 2-way messaging has
        // distinct authentic guardian sender_user_ids across en/es/ar/bn.
        List<GuardianDef> guardianDefs = new ArrayList<>(600);
        int gSeq = 1;
        for (int h = 0; h < totalHouseholds; h++) {
            HouseholdDef hh = hhDefs.get(h);
            boolean interp = !"en".equals(hh.lang());
            boolean provisionUser = h < 42;
            guardianDefs.add(new GuardianDef(
                    h,
                    String.format(Locale.ROOT, "scale.g%04d@family.test", gSeq),
                    GUARDIAN_FIRST_A[h % GUARDIAN_FIRST_A.length],
                    hh.lastName(),
                    String.format(Locale.ROOT, "+1734556%04d", gSeq),
                    hh.lang(),
                    interp,
                    "Mother",
                    1,
                    provisionUser));
            gSeq++;
            if (h < 210) {
                guardianDefs.add(new GuardianDef(
                        h,
                        String.format(Locale.ROOT, "scale.g%04d@family.test", gSeq),
                        GUARDIAN_FIRST_B[h % GUARDIAN_FIRST_B.length],
                        hh.lastName(),
                        String.format(Locale.ROOT, "+1734556%04d", gSeq),
                        hh.lang(),
                        interp,
                        "Father",
                        2,
                        false));
                gSeq++;
            }
        }

        // Create dbo.users for the 36 portal-enabled primary guardians.
        List<GuardianDef> guardianUsersToCreate = guardianDefs.stream()
                .filter(g -> g.provisionUser() && !ctx.userIdByEmail.containsKey(g.email()))
                .toList();
        if (!guardianUsersToCreate.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.users (email, display_name, status)
                    VALUES (?, ?, N'active')
                    """,
                    guardianUsersToCreate,
                    BATCH_SIZE,
                    (ps, g) -> {
                        ps.setString(1, g.email());
                        ps.setString(2, g.firstName() + " " + g.lastName());
                    });
            db.sql("SELECT email, id FROM dbo.users WHERE email LIKE N'scale.g%@family.test'")
                    .query((rs, n) -> Map.entry(rs.getString(1).toLowerCase(Locale.ROOT), rs.getLong(2)))
                    .list()
                    .forEach(e -> ctx.userIdByEmail.put(e.getKey(), e.getValue()));
        }

        Map<String, Long> guardianIdByEmail = new HashMap<>();
        db.sql("SELECT email, id FROM dbo.guardians WHERE email LIKE N'scale.g%@family.test'")
                .query((rs, n) -> Map.entry(rs.getString(1).toLowerCase(Locale.ROOT), rs.getLong(2)))
                .list()
                .forEach(e -> guardianIdByEmail.put(e.getKey(), e.getValue()));

        List<GuardianDef> missingGuardians = guardianDefs.stream()
                .filter(g -> !guardianIdByEmail.containsKey(g.email()))
                .toList();
        if (!missingGuardians.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.guardians (
                        user_id, first_name, last_name, email, phone_mobile, preferred_phone_kind,
                        preferred_language, interpreter_needed
                    )
                    VALUES (?, ?, ?, ?, ?, N'mobile', ?, ?)
                    """,
                    missingGuardians,
                    BATCH_SIZE,
                    (ps, g) -> {
                        Long uid = g.provisionUser() ? ctx.userIdByEmail.get(g.email()) : null;
                        if (uid != null) {
                            ps.setLong(1, uid);
                        } else {
                            ps.setNull(1, Types.BIGINT);
                        }
                        ps.setString(2, g.firstName());
                        ps.setString(3, g.lastName());
                        ps.setString(4, g.email());
                        ps.setString(5, g.phone());
                        ps.setString(6, g.lang());
                        ps.setBoolean(7, g.interpreterNeeded());
                    });
            db.sql("SELECT email, id FROM dbo.guardians WHERE email LIKE N'scale.g%@family.test'")
                    .query((rs, n) -> Map.entry(rs.getString(1).toLowerCase(Locale.ROOT), rs.getLong(2)))
                    .list()
                    .forEach(e -> guardianIdByEmail.put(e.getKey(), e.getValue()));
        }

        // 2e. Batch-insert household_members (students and guardians).
        Set<String> existingStuHh = new HashSet<>(db.sql(
                        "SELECT CONCAT(household_id, ':', student_id) FROM dbo.household_members WHERE student_id IS NOT NULL")
                .query(String.class).list());
        List<long[]> missingStuHh = new ArrayList<>();
        for (StudentDef s : studentDefs) {
            Long stuId = scaleStudentIdBySis.get(s.sisId());
            Long hhId = householdIdByStreet.get(hhDefs.get(s.householdIdx()).street());
            if (stuId != null && hhId != null && existingStuHh.add(hhId + ":" + stuId)) {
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

        Set<String> existingGuardHh = new HashSet<>(db.sql(
                        "SELECT CONCAT(household_id, ':', guardian_id) FROM dbo.household_members WHERE guardian_id IS NOT NULL")
                .query(String.class).list());
        List<long[]> missingGuardHh = new ArrayList<>();
        for (GuardianDef g : guardianDefs) {
            Long gid = guardianIdByEmail.get(g.email());
            Long hhId = householdIdByStreet.get(hhDefs.get(g.householdIdx()).street());
            if (gid != null && hhId != null && existingGuardHh.add(hhId + ":" + gid)) {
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

        // 2f. Batch-insert student_guardians links.
        Map<Integer, List<GuardianDef>> guardiansByHousehold = new HashMap<>();
        for (GuardianDef g : guardianDefs) {
            guardiansByHousehold.computeIfAbsent(g.householdIdx(), k -> new ArrayList<>()).add(g);
        }
        Set<String> existingSg = new HashSet<>(db.sql(
                        "SELECT CONCAT(student_id, ':', guardian_id) FROM dbo.student_guardians WHERE ended_at IS NULL")
                .query(String.class).list());
        record SgLink(long studentId, long guardianId, String relationship, int priority) {}
        List<SgLink> missingSg = new ArrayList<>();
        for (StudentDef s : studentDefs) {
            Long stuId = scaleStudentIdBySis.get(s.sisId());
            if (stuId == null) {
                continue;
            }
            for (GuardianDef g : guardiansByHousehold.getOrDefault(s.householdIdx(), List.of())) {
                Long gid = guardianIdByEmail.get(g.email());
                if (gid != null && existingSg.add(stuId + ":" + gid)) {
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

        // 2g. Batch-insert dbo.emergency_contacts: 2 emergency contacts per student for first 250 students (500 rows).
        Set<Long> studentsWithEc = new HashSet<>(db.sql(
                        "SELECT DISTINCT student_id FROM dbo.emergency_contacts")
                .query(Long.class).list());
        List<StudentRow> first250 = db.sql("""
                        SELECT TOP (250) id, school_id, sis_id, first_name, last_name, grade_level
                        FROM dbo.students
                        WHERE status = N'active'
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> new StudentRow(
                        rs.getLong("id"), rs.getLong("school_id"), rs.getString("sis_id"),
                        rs.getString("first_name"), rs.getString("last_name"), rs.getString("grade_level")))
                .list();

        String[] primaryRels = {"Aunt", "Uncle", "Grandmother", "Grandfather", "Older Sibling"};
        String[] secondaryRels = {"Family Friend", "Neighbor", "Aunt", "Uncle", "Godparent"};
        record EcRow(
                long studentId, String firstName, String lastName, String relationship,
                String phonePrimary, String phoneAlt, int priority, boolean canPickUp, String notes) {}
        List<EcRow> missingEc = new ArrayList<>();
        int ecIdx = 0;
        for (StudentRow st : first250) {
            ecIdx++;
            if (studentsWithEc.contains(st.id())) {
                continue;
            }
            String rel1 = primaryRels[ecIdx % primaryRels.length];
            String rel2 = secondaryRels[ecIdx % secondaryRels.length];
            String first1 = EMERGENCY_FIRST_NAMES[(ecIdx * 3) % EMERGENCY_FIRST_NAMES.length];
            String first2 = EMERGENCY_FIRST_NAMES[(ecIdx * 5 + 11) % EMERGENCY_FIRST_NAMES.length];
            String last2 = FAMILY_LAST_NAMES[(ecIdx * 11 + 7) % FAMILY_LAST_NAMES.length];
            missingEc.add(new EcRow(
                    st.id(), first1, st.lastName(), rel1,
                    String.format(Locale.ROOT, "+1734557%04d", 1000 + ecIdx),
                    String.format(Locale.ROOT, "+1734558%04d", 1000 + ecIdx),
                    1, true, "Authorized for emergency dismissal pickup with photo ID."));
            missingEc.add(new EcRow(
                    st.id(), first2, last2, rel2,
                    String.format(Locale.ROOT, "+1734559%04d", 1000 + ecIdx),
                    null,
                    2, ecIdx % 2 == 0, "Secondary daytime contact if primary guardians are unavailable."));
        }
        if (!missingEc.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.emergency_contacts (
                        student_id, first_name, last_name, relationship,
                        phone_primary, phone_alternate, priority, can_pick_up, notes
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    missingEc,
                    BATCH_SIZE,
                    (ps, r) -> {
                        ps.setLong(1, r.studentId());
                        ps.setString(2, r.firstName());
                        ps.setString(3, r.lastName());
                        ps.setString(4, r.relationship());
                        ps.setString(5, r.phonePrimary());
                        if (r.phoneAlt() != null) {
                            ps.setString(6, r.phoneAlt());
                        } else {
                            ps.setNull(6, Types.NVARCHAR);
                        }
                        ps.setByte(7, (byte) r.priority());
                        ps.setBoolean(8, r.canPickUp());
                        ps.setString(9, r.notes());
                    });
        }

        // 2h. Provision dbo.student_portal_accounts for new students (A-3001..A-3600).
        Set<Long> existingPortalStudentIds = new HashSet<>(db.sql(
                        "SELECT student_id FROM dbo.student_portal_accounts")
                .query(Long.class).list());
        Map<String, Long> portalUserByEmail = new HashMap<>();
        db.sql("SELECT email, id FROM dbo.users WHERE email LIKE N'a-3%@students.a.test'")
                .query((rs, n) -> Map.entry(rs.getString(1).toLowerCase(Locale.ROOT), rs.getLong(2)))
                .list()
                .forEach(e -> portalUserByEmail.put(e.getKey(), e.getValue()));

        record PortalUserSpec(long studentId, String email, String displayName) {}
        List<PortalUserSpec> needUsers = new ArrayList<>();
        List<PortalUserSpec> needAccounts = new ArrayList<>();
        for (StudentDef s : studentDefs) {
            Long stuId = scaleStudentIdBySis.get(s.sisId());
            if (stuId == null || existingPortalStudentIds.contains(stuId)) {
                continue;
            }
            String email = s.sisId().toLowerCase(Locale.ROOT) + "@students.a.test";
            String displayName = s.firstName() + " " + s.lastName();
            PortalUserSpec spec = new PortalUserSpec(stuId, email, displayName);
            if (!portalUserByEmail.containsKey(email)) {
                needUsers.add(spec);
            }
            needAccounts.add(spec);
        }
        if (!needUsers.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.users (email, display_name, status)
                    VALUES (?, ?, N'active')
                    """,
                    needUsers,
                    BATCH_SIZE,
                    (ps, u) -> {
                        ps.setString(1, u.email());
                        ps.setString(2, u.displayName());
                    });
            db.sql("SELECT email, id FROM dbo.users WHERE email LIKE N'a-3%@students.a.test'")
                    .query((rs, n) -> Map.entry(rs.getString(1).toLowerCase(Locale.ROOT), rs.getLong(2)))
                    .list()
                    .forEach(e -> portalUserByEmail.put(e.getKey(), e.getValue()));
        }

        if (!needAccounts.isEmpty()) {
            Set<Long> usedPortalUserIds = new HashSet<>(db.sql(
                            "SELECT user_id FROM dbo.student_portal_accounts")
                    .query(Long.class).list());
            List<PortalUserSpec> filteredAccounts = needAccounts.stream()
                    .filter(a -> {
                        Long uid = portalUserByEmail.get(a.email());
                        return uid != null && usedPortalUserIds.add(uid);
                    })
                    .toList();
            Timestamp provTs = utcTs(ctx.now.minus(14, ChronoUnit.DAYS));
            if (!filteredAccounts.isEmpty()) {
                jt.batchUpdate("""
                        INSERT INTO dbo.student_portal_accounts (
                            student_id, user_id, email, enabled, provisioned_by_user_id,
                            provisioned_at, last_invite_sent_at
                        )
                        VALUES (?, ?, ?, 1, ?, ?, ?)
                        """,
                        filteredAccounts,
                        BATCH_SIZE,
                        (ps, a) -> {
                            ps.setLong(1, a.studentId());
                            ps.setLong(2, portalUserByEmail.get(a.email()));
                            ps.setString(3, a.email());
                            ps.setLong(4, ctx.registrarUserId);
                            ps.setTimestamp(5, provTs);
                            ps.setTimestamp(6, provTs);
                        });
                // Sync students.custom_fields_json $.portalUserId when currently NULL.
                jt.batchUpdate("""
                        UPDATE dbo.students
                           SET custom_fields_json = ?
                         WHERE id = ? AND custom_fields_json IS NULL
                        """,
                        filteredAccounts,
                        BATCH_SIZE,
                        (ps, a) -> {
                            ps.setString(1, "{\"portalUserId\":" + portalUserByEmail.get(a.email()) + "}");
                            ps.setLong(2, a.studentId());
                        });
            }
        }
    }

    // ---- 3. Elementary Specials & Student Schedules (V007) -----------------------------------------

    private static void seedElemSpecialsAndStudentSchedules(
            SeedContext ctx, JdbcClient db, JdbcTemplate jt) {

        // Ensure Elementary Specials courses & sections exist so K-5 students have homeroom + specials.
        Object[][] elemSpecials = {
            {"ART-E", "Elementary Visual Art", "Fine Arts", "55154", "01", "Art 112", "showcase.t08@a.test"},
            {"MUS-E", "Elementary General Music", "Fine Arts", "55113", "01", "Music 115", "showcase.t09@a.test"},
            {"PE-E", "Elementary Physical Education", "Physical Education", "58001", "01", "Gym A", "showcase.t10@a.test"}
        };
        Long elemBellPeriodId = db.sql("""
                        SELECT TOP (1) bp.id
                        FROM dbo.bell_periods bp
                        JOIN dbo.bell_schedules bs ON bs.id = bp.bell_schedule_id
                        WHERE bs.school_id = ? AND bs.school_year_id = ?
                        ORDER BY bp.sort_order ASC, bp.id ASC
                        """)
                .params(ctx.elemSchoolId, ctx.schoolYearId)
                .query(Long.class).optional().orElse(null);

        for (Object[] sp : elemSpecials) {
            String code = (String) sp[0];
            String title = (String) sp[1];
            String dept = (String) sp[2];
            String sced = (String) sp[3];
            String secNum = (String) sp[4];
            String room = (String) sp[5];
            String tEmail = (String) sp[6];

            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.courses WHERE course_code = ? AND school_id IS NULL)
                                INSERT INTO dbo.courses (
                                    district_id, school_id, course_code, title, department,
                                    sced_code, credits, gpa_weight_tier, high_school_credit, active
                                )
                                VALUES (?, NULL, ?, ?, ?, ?, 0.00, N'none', 0, 1)
                            """)
                    .params(code, ctx.districtId, code, title, dept, sced)
                    .update();

            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sections s
                                JOIN dbo.courses c ON c.id = s.course_id
                                WHERE s.school_year_id = ? AND c.course_code = ? AND s.section_number = ?
                            )
                                INSERT INTO dbo.sections (
                                    school_year_id, term_id, school_id, host_school_id, course_id, section_number,
                                    bell_period_id, room, max_enrollment, takes_attendance, is_homeroom, active
                                )
                                SELECT ?, ?, ?, NULL, c.id, ?, ?, ?, 300, 0, 0, 1
                                FROM dbo.courses c
                                WHERE c.course_code = ? AND c.school_id IS NULL
                            """)
                    .params(ctx.schoolYearId, code, secNum,
                            ctx.schoolYearId,
                            nullableBigint(ctx.s1TermId),
                            ctx.elemSchoolId,
                            secNum,
                            nullableBigint(elemBellPeriodId),
                            room,
                            code)
                    .update();

            Long secId = db.sql("""
                            SELECT TOP (1) s.id
                            FROM dbo.sections s
                            JOIN dbo.courses c ON c.id = s.course_id
                            WHERE s.school_year_id = ? AND c.course_code = ? AND s.section_number = ?
                            """)
                    .params(ctx.schoolYearId, code, secNum)
                    .query(Long.class).optional().orElse(null);
            Long tId = ctx.userIdByEmail.getOrDefault(tEmail, ctx.defaultTeacherUserId);
            if (secId != null) {
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.section_teachers
                                    WHERE section_id = ? AND user_id = ? AND teacher_role = N'primary' AND active = 1
                                )
                                    INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active)
                                    VALUES (?, ?, N'primary', ?, 1)
                                """)
                        .params(secId, tId, secId, tId, Date.valueOf(YEAR_START))
                        .update();
            }
        }

        // Load all active current-year sections, schools, rooms, homerooms, and primary teachers.
        db.sql("""
                        SELECT s.id, s.school_id, s.host_school_id, s.room, s.is_homeroom,
                               CONCAT(c.course_code, N'-', s.section_number) AS sec_key
                        FROM dbo.sections s
                        JOIN dbo.courses c ON c.id = s.course_id
                        WHERE s.school_year_id = ? AND s.active = 1
                        ORDER BY s.id ASC
                        """)
                .param(ctx.schoolYearId)
                .query((rs, n) -> {
                    long id = rs.getLong("id");
                    long schId = rs.getLong("school_id");
                    long hostId = rs.getLong("host_school_id");
                    long effectiveSch = rs.wasNull() ? schId : hostId;
                    String room = rs.getString("room");
                    boolean isHr = rs.getBoolean("is_homeroom");
                    String key = rs.getString("sec_key");
                    ctx.sectionIdByKey.put(key, id);
                    ctx.sectionSchoolById.put(id, effectiveSch);
                    if (room != null) {
                        ctx.sectionRoomById.put(id, room);
                    }
                    if (isHr && schId == ctx.elemSchoolId) {
                        ctx.elemHomeroomSectionIds.add(id);
                    }
                    return id;
                })
                .list();

        db.sql("""
                        SELECT section_id, user_id
                        FROM dbo.section_teachers
                        WHERE active = 1 AND teacher_role = N'primary'
                        """)
                .query((rs, n) -> Map.entry(rs.getLong(1), rs.getLong(2)))
                .list()
                .forEach(e -> ctx.sectionPrimaryTeacherById.putIfAbsent(e.getKey(), e.getValue()));

        // Enroll all scaled students (A-3001..A-3600) into school sections (4-6 for HS/CTE, homeroom + specials for Elem).
        List<StudentRow> scaledStudents = db.sql("""
                        SELECT id, school_id, sis_id, first_name, last_name, grade_level
                        FROM dbo.students
                        WHERE sis_id LIKE N'A-3%' AND status = N'active'
                        ORDER BY sis_id ASC
                        """)
                .query((rs, n) -> new StudentRow(
                        rs.getLong("id"), rs.getLong("school_id"), rs.getString("sis_id"),
                        rs.getString("first_name"), rs.getString("last_name"), rs.getString("grade_level")))
                .list();

        Map<Long, Long> enrollmentIdByStudent = new HashMap<>();
        db.sql("""
                        SELECT e.student_id, e.id
                        FROM dbo.enrollments e
                        JOIN dbo.students s ON s.id = e.student_id
                        WHERE s.sis_id LIKE N'A-3%' AND e.end_date IS NULL AND e.is_primary = 1
                        """)
                .query((rs, n) -> Map.entry(rs.getLong(1), rs.getLong(2)))
                .list()
                .forEach(e -> enrollmentIdByStudent.put(e.getKey(), e.getValue()));

        Set<String> existingSched = new HashSet<>(db.sql("""
                        SELECT CONCAT(ss.student_id, ':', ss.section_id)
                        FROM dbo.student_schedules ss
                        JOIN dbo.students st ON st.id = ss.student_id
                        WHERE st.sis_id LIKE N'A-3%' AND ss.status = N'active'
                        """)
                .query(String.class).list());

        Map<String, List<String>> hsGradeTemplatesA = Map.of(
                "09", List.of("ALG1-01", "ENG9-01", "BIO1-01", "WHIST-01", "SPAN1-03", "CS1-02"),
                "10", List.of("ENG10-01", "GEOM-01", "USHIST-01", "CS1-01", "BIO1-02", "SPAN1-04"),
                "11", List.of("ENG11-03", "SPAN1-01", "ALG2-02", "CHEM1-01", "USHIST-02"),
                "12", List.of("WHIST-02", "ENG12-01", "SPAN1-02", "CS1-01", "ALG2-03", "CHEM1-02")
        );
        Map<String, List<String>> hsGradeTemplatesB = Map.of(
                "09", List.of("ALG1-01", "ENG9-01", "BIO1-02", "WHIST-01", "SPAN1-04"),
                "10", List.of("ENG10-01", "GEOM-01", "USHIST-01", "BIO1-01", "CS1-02"),
                "11", List.of("ENG11-02", "ALG2-01", "CHEM1-01", "USHIST-02", "SPAN1-01"),
                "12", List.of("ENG12-01", "ALG2-03", "CHEM1-02", "WHIST-02", "CS1-01")
        );
        Map<String, String> elemHomeroomByGrade = Map.of(
                "K", "HRK-01",
                "01", "HR1-01",
                "02", "HR2-01",
                "03", "HR3-01",
                "04", "HR4-01",
                "05", "HR5-02"
        );

        record SchedRow(long studentId, long sectionId, Long enrollmentId) {}
        List<SchedRow> missingSchedules = new ArrayList<>();

        int idx = 0;
        for (StudentRow st : scaledStudents) {
            idx++;
            Long enrId = enrollmentIdByStudent.get(st.id());
            List<String> keys = new ArrayList<>();
            if (st.schoolId() == ctx.elemSchoolId) {
                String hrKey = elemHomeroomByGrade.getOrDefault(st.gradeLevel(), "HR3-01");
                if (!ctx.sectionIdByKey.containsKey(hrKey) && "HR5-02".equals(hrKey)) {
                    hrKey = "HR5-01";
                }
                keys.add(hrKey);
                keys.add("ART-E-01");
                keys.add("MUS-E-01");
                if (idx % 2 == 0) {
                    keys.add("PE-E-01");
                }
            } else if (st.schoolId() == ctx.cteSchoolId) {
                if (ctx.sectionIdByKey.containsKey("ROBOT1-01")) {
                    keys.add("ROBOT1-01");
                }
                List<String> core = switch (st.gradeLevel()) {
                    case "10" -> List.of("ENG10-01", "GEOM-01", "USHIST-01", "CS1-01");
                    case "11" -> List.of("ENG11-03", "ALG2-02", "CHEM1-01", "USHIST-02");
                    default -> List.of("ENG12-01", "ALG2-03", "WHIST-02", "CS1-01");
                };
                keys.addAll(core);
            } else {
                Map<String, List<String>> tpl = (idx % 2 == 0) ? hsGradeTemplatesA : hsGradeTemplatesB;
                keys.addAll(tpl.getOrDefault(st.gradeLevel(), List.of("ALG1-01", "ENG9-01", "BIO1-01", "WHIST-01")));
            }

            for (String secKey : keys) {
                Long secId = ctx.sectionIdByKey.get(secKey);
                if (secId != null && existingSched.add(st.id() + ":" + secId)) {
                    missingSchedules.add(new SchedRow(st.id(), secId, enrId));
                }
            }
        }

        if (!missingSchedules.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.student_schedules (student_id, section_id, enrollment_id, start_date, status)
                    VALUES (?, ?, ?, ?, N'active')
                    """,
                    missingSchedules,
                    BATCH_SIZE,
                    (ps, r) -> {
                        ps.setLong(1, r.studentId());
                        ps.setLong(2, r.sectionId());
                        if (r.enrollmentId() != null) {
                            ps.setLong(3, r.enrollmentId());
                        } else {
                            ps.setNull(3, Types.BIGINT);
                        }
                        ps.setDate(4, Date.valueOf(YEAR_START));
                    });
        }
    }

    // ---- 4. Gradebook Volume: 30+ Extra Assignments & 4,000+ Realistic Scores (V009) ---------------

    private static void seedGradebookVolume(SeedContext ctx, JdbcClient db, JdbcTemplate jt) {
        if (ctx.q1PeriodId == null) {
            return;
        }

        List<String> targetSectionKeys = List.of(
                "ALG1-01", "GEOM-01", "ALG2-01", "ALG2-02", "ALG2-03",
                "ENG9-01", "ENG10-01", "ENG11-02", "ENG11-03", "ENG12-01",
                "BIO1-01", "BIO1-02", "CHEM1-01", "CHEM1-02",
                "USHIST-01", "USHIST-02", "WHIST-01", "WHIST-02",
                "SPAN1-01", "SPAN1-02", "SPAN1-03", "SPAN1-04",
                "CS1-01", "CS1-02", "ROBOT1-01"
        );

        String[][] categories = {
            {"Homework", "20.000", "10"},
            {"Quizzes", "30.000", "20"},
            {"Assessments", "50.000", "30"}
        };

        // 2 extra assignments per section across up to 25 sections = 50 extra assignments (> 30!).
        Object[][] extraTemplates = {
            {"Homework", "Unit 3 Applied Practice", "25.00", LocalDate.of(2026, 10, 8), 70},
            {"Quizzes", "Standards Mastery Check 2", "40.00", LocalDate.of(2026, 10, 15), 80},
            {"Assessments", "Unit 2 Synthesis Project", "100.00", LocalDate.of(2026, 10, 26), 90}
        };

        List<Long> gradedSectionIds = new ArrayList<>();
        for (String secKey : targetSectionKeys) {
            Long secId = ctx.sectionIdByKey.get(secKey);
            if (secId == null) {
                continue;
            }
            gradedSectionIds.add(secId);
            long teacherId = ctx.sectionPrimaryTeacherById.getOrDefault(secId, ctx.defaultTeacherUserId);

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
                        .params(secId, cat[0]).query(Long.class).optional().orElse(null);
                if (cid != null) {
                    catIds.put(cat[0], cid);
                }
            }

            String prefix = secKey.split("-")[0];
            for (Object[] tpl : extraTemplates) {
                String catName = (String) tpl[0];
                String title = prefix + " - " + tpl[1];
                BigDecimal pts = new BigDecimal((String) tpl[2]);
                LocalDate due = (LocalDate) tpl[3];
                int sort = (Integer) tpl[4];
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
                                secId, ctx.q1PeriodId, nullableBigint(catId), title, pts,
                                Date.valueOf(due), utcTs(ctx.now.minus(4, ChronoUnit.DAYS)), teacherId, sort)
                        .update();
            }
        }

        // Check if we already have >= 4,500 gradebook_scores (fast idempotency exit).
        Integer existingScoreTotal = db.sql("SELECT COUNT(*) FROM dbo.gradebook_scores")
                .query(Integer.class).single();
        if (existingScoreTotal != null && existingScoreTotal >= 4500) {
            return;
        }

        // Load active published assignments per section (up to 4 per section so volume is ~6,000-7,500 scores).
        record AssignMeta(long id, long sectionId, BigDecimal pointsPossible) {}
        Map<Long, List<AssignMeta>> assignsBySection = new HashMap<>();
        db.sql("""
                        SELECT id, section_id, points_possible
                        FROM dbo.assignments
                        WHERE grading_period_id = ? AND active = 1 AND published = 1
                        ORDER BY section_id ASC, sort_order ASC, id ASC
                        """)
                .param(ctx.q1PeriodId)
                .query((rs, n) -> new AssignMeta(rs.getLong("id"), rs.getLong("section_id"), rs.getBigDecimal("points_possible")))
                .list()
                .forEach(a -> {
                    List<AssignMeta> list = assignsBySection.computeIfAbsent(a.sectionId(), k -> new ArrayList<>());
                    if (list.size() < 4) {
                        list.add(a);
                    }
                });

        // Load active rosters for graded sections.
        Map<Long, List<Long>> rosterBySection = new HashMap<>();
        db.sql("""
                        SELECT ss.section_id, ss.student_id
                        FROM dbo.student_schedules ss
                        JOIN dbo.students st ON st.id = ss.student_id
                        WHERE ss.status = N'active' AND st.status = N'active'
                        """)
                .query((rs, n) -> new long[] {rs.getLong(1), rs.getLong(2)})
                .list()
                .forEach(pair -> {
                    if (assignsBySection.containsKey(pair[0])) {
                        rosterBySection.computeIfAbsent(pair[0], k -> new ArrayList<>()).add(pair[1]);
                    }
                });

        Set<String> existingScores = new HashSet<>(db.sql(
                        "SELECT CONCAT(assignment_id, ':', student_id) FROM dbo.gradebook_scores")
                .query(String.class).list());

        record ScoreRow(long assignmentId, long studentId, BigDecimal rawScore, String statusCode, long recorderId) {}
        List<ScoreRow> scoreBatch = new ArrayList<>(6500);
        final int maxNewScores = 6500;

        for (Long secId : gradedSectionIds) {
            List<AssignMeta> secAssigns = assignsBySection.getOrDefault(secId, List.of());
            List<Long> students = rosterBySection.getOrDefault(secId, List.of());
            long teacherId = ctx.sectionPrimaryTeacherById.getOrDefault(secId, ctx.defaultTeacherUserId);
            for (Long stuId : students) {
                int basePct = 66 + (int) ((stuId * 17) % 31); // 66..96 deterministic aptitude
                for (AssignMeta a : secAssigns) {
                    if (scoreBatch.size() >= maxNewScores) {
                        break;
                    }
                    if (!existingScores.add(a.id() + ":" + stuId)) {
                        continue;
                    }
                    int roll = ctx.rng.nextInt(100);
                    String statusCode;
                    BigDecimal rawScore;
                    if (roll < 5) {
                        statusCode = "missing";
                        rawScore = null;
                    } else if (roll < 8) {
                        statusCode = "exempt";
                        rawScore = null;
                    } else if (roll < 10) {
                        statusCode = "incomplete";
                        rawScore = null;
                    } else if (roll < 16) {
                        statusCode = "late";
                        int pct = Math.max(52, Math.min(95, basePct - 7 + ctx.rng.nextInt(11)));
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
                    scoreBatch.add(new ScoreRow(a.id(), stuId, rawScore, statusCode, teacherId));
                }
                if (scoreBatch.size() >= maxNewScores) {
                    break;
                }
            }
            if (scoreBatch.size() >= maxNewScores) {
                break;
            }
        }

        if (!scoreBatch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.gradebook_scores (
                        assignment_id, student_id, raw_score, status_code, recorded_by_user_id
                    )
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
                        ps.setLong(5, r.recorderId());
                    });
        }
    }

    // ---- 5. Attendance Volume (10 weekdays) & Elementary AM/PM Marks (V007 / V088) -----------------

    private static void seedAttendanceAndElementaryMarks(
            SeedContext ctx, JdbcClient db, JdbcTemplate jt) {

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

        // Last 10 instructional weekdays before today (for scaled attendance_records + daily_attendances).
        List<LocalDate> tenWeekdays = new ArrayList<>(10);
        LocalDate cursor = ctx.today.minusDays(1);
        while (tenWeekdays.size() < 10 && !cursor.isBefore(YEAR_START)) {
            DayOfWeek dow = cursor.getDayOfWeek();
            if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY && !blockedDates.contains(cursor)) {
                tenWeekdays.add(cursor);
            }
            cursor = cursor.minusDays(1);
        }
        Collections.reverse(tenWeekdays);

        // Last 5 weekdays + today (6 days) for Elementary AM/PM marks, daily_lunch_counts & briefings.
        ctx.recentSixDays.clear();
        int takePrev = Math.min(5, tenWeekdays.size());
        for (int i = tenWeekdays.size() - takePrev; i < tenWeekdays.size(); i++) {
            ctx.recentSixDays.add(tenWeekdays.get(i));
        }
        ctx.recentSixDays.add(ctx.today);

        // Ensure calendar_days exist for all dates used.
        Set<LocalDate> allDates = new HashSet<>(tenWeekdays);
        allDates.addAll(ctx.recentSixDays);
        for (LocalDate d : allDates) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.calendar_days
                                WHERE school_year_id = ? AND school_id IS NULL AND calendar_date = ?
                            )
                                INSERT INTO dbo.calendar_days (
                                    school_year_id, school_id, calendar_date, day_type, label, instructional_minutes
                                )
                                VALUES (?, NULL, ?, N'instructional', N'Regular Instructional Day', 375)
                            """)
                    .params(ctx.schoolYearId, Date.valueOf(d), ctx.schoolYearId, Date.valueOf(d))
                    .update();
        }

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

        // 5a. Scaled attendance_records + daily_attendances (~9,000-10,000 period marks across 10 weekdays).
        Integer existingScaleAr = db.sql("""
                        SELECT COUNT(*)
                        FROM dbo.attendance_records ar
                        JOIN dbo.students st ON st.id = ar.student_id
                        WHERE st.sis_id LIKE N'A-3%'
                        """)
                .query(Integer.class).single();

        if ((existingScaleAr == null || existingScaleAr < 7000) && !tenWeekdays.isEmpty()) {
            // Select 180 HS/CTE + 100 Elementary scaled students = 280 students (~10,000 period marks over 10 days).
            List<StudentRow> hsSlice = db.sql("""
                            SELECT TOP (180) id, school_id, sis_id, first_name, last_name, grade_level
                            FROM dbo.students
                            WHERE sis_id LIKE N'A-3%' AND school_id IN (?, ?) AND status = N'active'
                            ORDER BY sis_id ASC
                            """)
                    .params(ctx.highSchoolId, ctx.cteSchoolId)
                    .query((rs, n) -> new StudentRow(
                            rs.getLong("id"), rs.getLong("school_id"), rs.getString("sis_id"),
                            rs.getString("first_name"), rs.getString("last_name"), rs.getString("grade_level")))
                    .list();
            List<StudentRow> elemSlice = db.sql("""
                            SELECT TOP (100) id, school_id, sis_id, first_name, last_name, grade_level
                            FROM dbo.students
                            WHERE sis_id LIKE N'A-3%' AND school_id = ? AND status = N'active'
                            ORDER BY sis_id ASC
                            """)
                    .param(ctx.elemSchoolId)
                    .query((rs, n) -> new StudentRow(
                            rs.getLong("id"), rs.getLong("school_id"), rs.getString("sis_id"),
                            rs.getString("first_name"), rs.getString("last_name"), rs.getString("grade_level")))
                    .list();

            List<StudentRow> attSlice = new ArrayList<>(hsSlice.size() + elemSlice.size());
            attSlice.addAll(hsSlice);
            attSlice.addAll(elemSlice);

            Map<Long, List<Long>> studentSections = new HashMap<>();
            db.sql("""
                            SELECT ss.student_id, ss.section_id
                            FROM dbo.student_schedules ss
                            JOIN dbo.sections sec ON sec.id = ss.section_id
                            JOIN dbo.students st ON st.id = ss.student_id
                            WHERE st.sis_id LIKE N'A-3%' AND ss.status = N'active' AND sec.takes_attendance = 1
                            """)
                    .query((rs, n) -> new long[] {rs.getLong(1), rs.getLong(2)})
                    .list()
                    .forEach(p -> studentSections.computeIfAbsent(p[0], k -> new ArrayList<>()).add(p[1]));

            LocalDate minD = tenWeekdays.getFirst();
            LocalDate maxD = tenWeekdays.getLast();
            Set<String> existingAr = new HashSet<>(db.sql("""
                            SELECT CONCAT(ar.student_id, ':', ar.section_id, ':', CONVERT(VARCHAR(10), ar.attendance_date, 23))
                            FROM dbo.attendance_records ar
                            JOIN dbo.students st ON st.id = ar.student_id
                            WHERE st.sis_id LIKE N'A-3%' AND ar.attendance_date BETWEEN ? AND ?
                            """)
                    .params(Date.valueOf(minD), Date.valueOf(maxD))
                    .query(String.class).list());

            Set<String> existingDa = new HashSet<>(db.sql("""
                            SELECT CONCAT(da.student_id, ':', CONVERT(VARCHAR(10), da.attendance_date, 23))
                            FROM dbo.daily_attendances da
                            JOIN dbo.students st ON st.id = da.student_id
                            WHERE st.sis_id LIKE N'A-3%' AND da.attendance_date BETWEEN ? AND ?
                            """)
                    .params(Date.valueOf(minD), Date.valueOf(maxD))
                    .query(String.class).list());

            record ArRow(
                    long studentId, long sectionId, long schoolId, LocalDate date, long codeId,
                    int minsPresent, int minsPossible, String source, long recorderId, boolean clerkLocked) {}
            record DaRow(
                    long studentId, long homeSchoolId, LocalDate date, String dailyStatus,
                    int minsPresent, int minsScheduled, BigDecimal ratio) {}

            List<ArRow> arBatch = new ArrayList<>(10500);
            List<DaRow> daBatch = new ArrayList<>(2800);

            for (LocalDate day : tenWeekdays) {
                String dayStr = day.toString();
                for (StudentRow st : attSlice) {
                    List<Long> secIds = studentSections.getOrDefault(st.id(), List.of());
                    if (secIds.isEmpty()) {
                        continue;
                    }
                    // ~93% present, ~4% absent (2.5% E, 1.5% A), ~3% tardy.
                    int roll = ctx.rng.nextInt(1000);
                    String outcome;
                    if (roll < 930) {
                        outcome = "P";
                    } else if (roll < 960) {
                        outcome = "T";
                    } else if (roll < 985) {
                        outcome = "E";
                    } else {
                        outcome = "A";
                    }

                    boolean isElem = st.schoolId() == ctx.elemSchoolId;
                    int totalPresent = 0;
                    int totalScheduled = 0;
                    int periodIdx = 0;

                    for (Long secId : secIds) {
                        long markSchoolId = ctx.sectionSchoolById.getOrDefault(secId, st.schoolId());
                        int minsPossible = isElem ? 360 : (markSchoolId == ctx.cteSchoolId ? 120 : 55);
                        String pCode = ("T".equals(outcome) && periodIdx > 0) ? "P" : outcome;
                        int minsPresent = switch (pCode) {
                            case "P" -> minsPossible;
                            case "T" -> Math.max(0, minsPossible - 10);
                            default -> 0;
                        };
                        totalPresent += minsPresent;
                        totalScheduled += minsPossible;

                        long codeId = switch (pCode) {
                            case "T" -> tardyCodeId;
                            case "E" -> excusedCodeId;
                            case "A" -> unexcusedCodeId;
                            default -> presentCodeId;
                        };
                        boolean locked = "E".equals(pCode);
                        String source = locked ? "clerk" : "teacher";
                        long recorderId = locked
                                ? ctx.clerkUserId
                                : ctx.sectionPrimaryTeacherById.getOrDefault(secId, ctx.defaultTeacherUserId);

                        if (existingAr.add(st.id() + ":" + secId + ":" + dayStr)) {
                            arBatch.add(new ArRow(st.id(), secId, markSchoolId, day, codeId,
                                    minsPresent, minsPossible, source, recorderId, locked));
                        }
                        periodIdx++;
                    }

                    if (totalScheduled > 0 && existingDa.add(st.id() + ":" + dayStr)) {
                        String dailyStatus = switch (outcome) {
                            case "T" -> "tardy";
                            case "E" -> "absent_excused";
                            case "A" -> "absent_unexcused";
                            default -> "present";
                        };
                        BigDecimal ratio = BigDecimal.valueOf(totalPresent)
                                .divide(BigDecimal.valueOf(totalScheduled), 4, RoundingMode.HALF_UP);
                        daBatch.add(new DaRow(st.id(), st.schoolId(), day, dailyStatus,
                                totalPresent, totalScheduled, ratio));
                    }
                }
            }

            Timestamp nowTs = utcTs(ctx.now);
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
                            ps.setLong(9, r.recorderId());
                            ps.setBoolean(10, r.clerkLocked());
                            if (r.clerkLocked()) {
                                ps.setLong(11, ctx.clerkUserId);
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
                            ps.setString(4, r.dailyStatus());
                            ps.setInt(5, r.minsPresent());
                            ps.setInt(6, r.minsScheduled());
                            ps.setBigDecimal(7, r.ratio());
                            ps.setTimestamp(8, nowTs);
                        });
            }
        }

        // 5b. Seed dbo.elementary_ampm_marks (Cedar Creek Elementary homerooms, last 5 weekdays + today).
        if (ctx.elemHomeroomSectionIds.isEmpty()) {
            return;
        }
        Map<Long, List<Long>> elemRosterByHomeroom = new LinkedHashMap<>();
        db.sql("""
                        SELECT ss.section_id, ss.student_id
                        FROM dbo.student_schedules ss
                        JOIN dbo.sections sec ON sec.id = ss.section_id
                        JOIN dbo.students st ON st.id = ss.student_id
                        WHERE sec.school_id = ? AND sec.is_homeroom = 1 AND sec.active = 1
                          AND ss.status = N'active' AND st.status = N'active'
                        ORDER BY ss.section_id ASC, st.id ASC
                        """)
                .param(ctx.elemSchoolId)
                .query((rs, n) -> new long[] {rs.getLong(1), rs.getLong(2)})
                .list()
                .forEach(pair -> {
                    List<Long> roster = elemRosterByHomeroom.computeIfAbsent(pair[0], k -> new ArrayList<>());
                    if (roster.size() < 24) {
                        roster.add(pair[1]);
                    }
                });

        Set<String> existingAmPm = new HashSet<>(db.sql("""
                        SELECT CONCAT(student_id, ':', section_id, ':', CONVERT(VARCHAR(10), attendance_date, 23), ':', RTRIM(session_slot))
                        FROM dbo.elementary_ampm_marks
                        WHERE school_id = ?
                        """)
                .param(ctx.elemSchoolId)
                .query(String.class).list());

        record AmPmRow(
                long schoolId, long sectionId, long studentId, LocalDate date, String slot,
                long codeId, String lunchChoice, long recorderId, Timestamp recordedAt) {}
        List<AmPmRow> amPmBatch = new ArrayList<>();

        for (LocalDate day : ctx.recentSixDays) {
            String dayStr = day.toString();
            Timestamp amTs = utcTs(day, 8, 22);
            Timestamp pmTs = utcTs(day, 12, 48);

            for (Map.Entry<Long, List<Long>> entry : elemRosterByHomeroom.entrySet()) {
                long secId = entry.getKey();
                long teacherId = ctx.sectionPrimaryTeacherById.getOrDefault(secId, ctx.defaultTeacherUserId);
                int hot = 0;
                int cold = 0;
                int sack = 0;
                int milk = 0;
                int home = 0;
                int excludedAbsent = 0;

                for (Long stuId : entry.getValue()) {
                    int roll = ctx.rng.nextInt(100);
                    long amCodeId;
                    long pmCodeId;
                    String lunchChoice;
                    if (roll < 92) {
                        amCodeId = presentCodeId;
                        pmCodeId = presentCodeId;
                        int lRoll = ctx.rng.nextInt(100);
                        if (lRoll < 52) {
                            lunchChoice = "hot";
                            hot++;
                        } else if (lRoll < 70) {
                            lunchChoice = "cold";
                            cold++;
                        } else if (lRoll < 80) {
                            lunchChoice = "sack";
                            sack++;
                        } else if (lRoll < 88) {
                            lunchChoice = "milk";
                            milk++;
                        } else {
                            lunchChoice = "home";
                            home++;
                        }
                    } else if (roll < 95) {
                        amCodeId = tardyCodeId;
                        pmCodeId = presentCodeId;
                        lunchChoice = "hot";
                        hot++;
                    } else if (roll < 98) {
                        amCodeId = excusedCodeId;
                        pmCodeId = excusedCodeId;
                        lunchChoice = null;
                        excludedAbsent++;
                    } else {
                        amCodeId = unexcusedCodeId;
                        pmCodeId = unexcusedCodeId;
                        lunchChoice = null;
                        excludedAbsent++;
                    }

                    if (existingAmPm.add(stuId + ":" + secId + ":" + dayStr + ":AM")) {
                        amPmBatch.add(new AmPmRow(ctx.elemSchoolId, secId, stuId, day, "AM",
                                amCodeId, lunchChoice, teacherId, amTs));
                    }
                    if (existingAmPm.add(stuId + ":" + secId + ":" + dayStr + ":PM")) {
                        amPmBatch.add(new AmPmRow(ctx.elemSchoolId, secId, stuId, day, "PM",
                                pmCodeId, null, teacherId, pmTs));
                    }
                }
                ctx.lunchTallies.put(secId + ":" + dayStr, new LunchTally(hot, cold, sack, milk, home, excludedAbsent));
            }
        }

        if (!amPmBatch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.elementary_ampm_marks (
                        school_id, section_id, student_id, attendance_date, session_slot,
                        attendance_code_id, lunch_choice, clerk_locked, recorded_by_user_id, recorded_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
                    """,
                    amPmBatch,
                    BATCH_SIZE,
                    (ps, r) -> {
                        ps.setLong(1, r.schoolId());
                        ps.setLong(2, r.sectionId());
                        ps.setLong(3, r.studentId());
                        ps.setDate(4, Date.valueOf(r.date()));
                        ps.setString(5, r.slot());
                        ps.setLong(6, r.codeId());
                        if (r.lunchChoice() != null) {
                            ps.setString(7, r.lunchChoice());
                        } else {
                            ps.setNull(7, Types.NVARCHAR);
                        }
                        ps.setLong(8, r.recorderId());
                        ps.setTimestamp(9, r.recordedAt());
                    });
        }
    }

    // ---- 6. Morning Briefing & Elementary Lunch Rollcall (V088) ------------------------------------

    private static void seedMorningBriefingAndLunchRollcall(
            SeedContext ctx, JdbcClient db, JdbcTemplate jt) {

        // 6a. dbo.daily_lunch_counts (Cedar Creek Elementary homerooms for last 5 weekdays + today).
        Set<String> existingLunch = new HashSet<>(db.sql("""
                        SELECT CONCAT(school_id, ':', section_id, ':', CONVERT(VARCHAR(10), service_date, 23))
                        FROM dbo.daily_lunch_counts
                        WHERE school_id = ?
                        """)
                .param(ctx.elemSchoolId)
                .query(String.class).list());

        record LunchRow(
                long schoolId, long sectionId, LocalDate date, LunchTally tally,
                String notes, long submitterId, Timestamp submittedAt, Timestamp syncedAt) {}
        List<LunchRow> lunchBatch = new ArrayList<>();

        Map<LocalDate, int[]> elemDailyTotals = new HashMap<>(); // [hot, cold, sack, milk, home, absent, rooms]
        for (LocalDate day : ctx.recentSixDays) {
            String dayStr = day.toString();
            int[] dayAgg = new int[7];
            int roomIndex = 0;
            for (Long secId : ctx.elemHomeroomSectionIds) {
                roomIndex++;
                LunchTally tally = ctx.lunchTallies.getOrDefault(
                        secId + ":" + dayStr,
                        new LunchTally(12, 4, 2, 2, 3, 1));
                dayAgg[0] += tally.hot();
                dayAgg[1] += tally.cold();
                dayAgg[2] += tally.sack();
                dayAgg[3] += tally.milk();
                dayAgg[4] += tally.home();
                dayAgg[5] += tally.excludedAbsent();
                dayAgg[6] += 1;

                if (!existingLunch.add(ctx.elemSchoolId + ":" + secId + ":" + dayStr)) {
                    continue;
                }
                long teacherId = ctx.sectionPrimaryTeacherById.getOrDefault(secId, ctx.defaultTeacherUserId);
                Timestamp subAt = utcTs(day, 8, 30 + (roomIndex * 2));
                boolean isUnsyncedToday = day.equals(ctx.today) && roomIndex == ctx.elemHomeroomSectionIds.size();
                Timestamp syncAt = isUnsyncedToday ? null : utcTs(day, 8, 48 + roomIndex);
                String notes = roomIndex == 1
                        ? "Allergy-safe alternate table confirmed with kitchen lead."
                        : (roomIndex == 3 ? "Two milk-only requests added for afternoon snack." : null);
                lunchBatch.add(new LunchRow(
                        ctx.elemSchoolId, secId, day, tally, notes, teacherId, subAt, syncAt));
            }
            elemDailyTotals.put(day, dayAgg);
        }

        if (!lunchBatch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.daily_lunch_counts (
                        school_id, section_id, service_date,
                        hot_count, cold_count, sack_count, milk_count, home_count, excluded_absent_count,
                        notes, submitted_by_user_id, submitted_at, synced_to_cafeteria_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    lunchBatch,
                    BATCH_SIZE,
                    (ps, r) -> {
                        ps.setLong(1, r.schoolId());
                        ps.setLong(2, r.sectionId());
                        ps.setDate(3, Date.valueOf(r.date()));
                        ps.setInt(4, r.tally().hot());
                        ps.setInt(5, r.tally().cold());
                        ps.setInt(6, r.tally().sack());
                        ps.setInt(7, r.tally().milk());
                        ps.setInt(8, r.tally().home());
                        ps.setInt(9, r.tally().excludedAbsent());
                        if (r.notes() != null) {
                            ps.setString(10, r.notes());
                        } else {
                            ps.setNull(10, Types.NVARCHAR);
                        }
                        ps.setLong(11, r.submitterId());
                        ps.setTimestamp(12, r.submittedAt());
                        if (r.syncedAt() != null) {
                            ps.setTimestamp(13, r.syncedAt());
                        } else {
                            ps.setNull(13, Types.TIMESTAMP);
                        }
                    });
        }

        // 6b. dbo.principal_briefing_snapshots (last 5 weekdays + today across all 3 schools = 18 rows).
        Set<String> existingSnaps = new HashSet<>(db.sql(
                        "SELECT CONCAT(school_id, ':', CONVERT(VARCHAR(10), briefing_date, 23)) FROM dbo.principal_briefing_snapshots")
                .query(String.class).list());

        record SchoolBriefInfo(long schoolId, String name, int expectedSections) {}
        List<SchoolBriefInfo> schools = new ArrayList<>();
        schools.add(new SchoolBriefInfo(ctx.highSchoolId, HIGH_SCHOOL, 24));
        schools.add(new SchoolBriefInfo(ctx.elemSchoolId, ELEM_SCHOOL, Math.max(6, ctx.elemHomeroomSectionIds.size())));
        if (ctx.cteSchoolId != ctx.highSchoolId) {
            schools.add(new SchoolBriefInfo(ctx.cteSchoolId, CTE_SCHOOL, 4));
        }

        record SnapRow(
                long schoolId, LocalDate date, Timestamp capturedAt, long capturedBy,
                int unsub, int uncoveredSubs, int chronicMovers, int clinicVisits,
                int behaviorIncidents, int lunchTotalMeals, String payloadJson) {}
        List<SnapRow> snapBatch = new ArrayList<>();

        for (LocalDate day : ctx.recentSixDays) {
            boolean isToday = day.equals(ctx.today);
            for (SchoolBriefInfo sch : schools) {
                if (!existingSnaps.add(sch.schoolId() + ":" + day)) {
                    continue;
                }
                int unsub = isToday
                        ? (sch.schoolId() == ctx.highSchoolId ? 2 : (sch.schoolId() == ctx.elemSchoolId ? 1 : 0))
                        : 0;
                int submitted = Math.max(0, sch.expectedSections() - unsub);
                int uncoveredSubs = isToday && sch.schoolId() == ctx.highSchoolId ? 1 : 0;
                int chronicMovers = sch.schoolId() == ctx.highSchoolId
                        ? (3 + ctx.rng.nextInt(4))
                        : (sch.schoolId() == ctx.elemSchoolId ? (1 + ctx.rng.nextInt(3)) : ctx.rng.nextInt(2));
                int clinicVisits = sch.schoolId() == ctx.highSchoolId
                        ? (4 + ctx.rng.nextInt(5))
                        : (sch.schoolId() == ctx.elemSchoolId ? (3 + ctx.rng.nextInt(4)) : (1 + ctx.rng.nextInt(2)));
                int behaviorIncidents = sch.schoolId() == ctx.highSchoolId
                        ? (1 + ctx.rng.nextInt(3))
                        : (sch.schoolId() == ctx.elemSchoolId ? ctx.rng.nextInt(2) : 0);

                int hot = 0, cold = 0, sack = 0, milk = 0, home = 0, absent = 0, rooms = 0, totalMeals = 0;
                if (sch.schoolId() == ctx.elemSchoolId) {
                    int[] agg = elemDailyTotals.getOrDefault(day, new int[] {72, 24, 12, 10, 18, 6, 6});
                    hot = agg[0];
                    cold = agg[1];
                    sack = agg[2];
                    milk = agg[3];
                    home = agg[4];
                    absent = agg[5];
                    rooms = agg[6];
                    totalMeals = hot + cold + sack + milk;
                }

                Timestamp capturedAt = utcTs(day, 8, 32);
                String capturedIso = capturedAt.toLocalDateTime().toInstant(ZoneOffset.UTC).toString();
                String payloadJson = "{"
                        + "\"schoolId\":" + sch.schoolId()
                        + ",\"schoolName\":\"" + escapeJson(sch.name()) + "\""
                        + ",\"briefingDate\":\"" + day + "\""
                        + ",\"capturedAtUtc\":\"" + capturedIso + "\""
                        + ",\"expectedAttendanceSections\":" + sch.expectedSections()
                        + ",\"submittedAttendanceSections\":" + submitted
                        + ",\"unsubmittedSectionsCount\":" + unsub
                        + ",\"uncoveredSubCount\":" + uncoveredSubs
                        + ",\"chronicMoversCount\":" + chronicMovers
                        + ",\"clinicVisitsToday\":" + clinicVisits
                        + ",\"clinicBaselineDailyAvg\":\"3.25\""
                        + ",\"behaviorIncidentsToday\":" + behaviorIncidents
                        + ",\"behaviorBaselineDailyAvg\":\"1.40\""
                        + ",\"lunchTotalMeals\":" + totalMeals
                        + ",\"lunchHotTotal\":" + hot
                        + ",\"lunchColdTotal\":" + cold
                        + ",\"lunchSackTotal\":" + sack
                        + ",\"lunchMilkTotal\":" + milk
                        + ",\"lunchHomeTotal\":" + home
                        + ",\"lunchExcludedAbsentCount\":" + absent
                        + ",\"lunchSubmittedRooms\":" + rooms
                        + "}";

                snapBatch.add(new SnapRow(
                        sch.schoolId(), day, capturedAt, ctx.schoolAdminUserId,
                        unsub, uncoveredSubs, chronicMovers, clinicVisits,
                        behaviorIncidents, totalMeals, payloadJson));
            }
        }

        if (!snapBatch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.principal_briefing_snapshots (
                        school_id, briefing_date, captured_at, captured_by_user_id,
                        unsubmitted_sections_count, uncovered_sub_count, chronic_movers_count,
                        clinic_visits_today, behavior_incidents_today, lunch_total_meals, payload_json
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    snapBatch,
                    BATCH_SIZE,
                    (ps, r) -> {
                        ps.setLong(1, r.schoolId());
                        ps.setDate(2, Date.valueOf(r.date()));
                        ps.setTimestamp(3, r.capturedAt());
                        ps.setLong(4, r.capturedBy());
                        ps.setInt(5, r.unsub());
                        ps.setInt(6, r.uncoveredSubs());
                        ps.setInt(7, r.chronicMovers());
                        ps.setInt(8, r.clinicVisits());
                        ps.setInt(9, r.behaviorIncidents());
                        ps.setInt(10, r.lunchTotalMeals());
                        ps.setString(11, r.payloadJson());
                    });
        }

        // 6c. dbo.briefing_rollcall_nudges (8 realistic sent nudges across HS & Elementary).
        Integer nudgeCount = db.sql("SELECT COUNT(*) FROM dbo.briefing_rollcall_nudges")
                .query(Integer.class).single();
        if (nudgeCount == null || nudgeCount == 0) {
            record NudgeDef(String secKey, long schoolId, int dayOffsetFromEnd, String channel, int minuteAfter8) {}
            List<NudgeDef> defs = List.of(
                    new NudgeDef("CS1-02", ctx.highSchoolId, 0, "in_app", 24),
                    new NudgeDef("ALG2-03", ctx.highSchoolId, 0, "email", 29),
                    new NudgeDef("HR5-02", ctx.elemSchoolId, 0, "in_app", 26),
                    new NudgeDef("BIO1-02", ctx.highSchoolId, 1, "in_app", 22),
                    new NudgeDef("HR3-01", ctx.elemSchoolId, 1, "in_app", 25),
                    new NudgeDef("SPAN1-04", ctx.highSchoolId, 2, "email", 27),
                    new NudgeDef("HR2-01", ctx.elemSchoolId, 3, "in_app", 23),
                    new NudgeDef("WHIST-02", ctx.highSchoolId, 4, "in_app", 28)
            );
            int daysLen = ctx.recentSixDays.size();
            for (NudgeDef nd : defs) {
                Long secId = ctx.sectionIdByKey.get(nd.secKey());
                if (secId == null || daysLen == 0) {
                    continue;
                }
                int idx = Math.max(0, daysLen - 1 - nd.dayOffsetFromEnd());
                LocalDate d = ctx.recentSixDays.get(idx);
                Long targetUser = ctx.sectionPrimaryTeacherById.getOrDefault(secId, ctx.defaultTeacherUserId);
                db.sql("""
                                INSERT INTO dbo.briefing_rollcall_nudges (
                                    school_id, section_id, attendance_date, target_user_id,
                                    nudged_by_user_id, channel, nudged_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(nd.schoolId(), secId, Date.valueOf(d), targetUser,
                                ctx.schoolAdminUserId, nd.channel(), utcTs(d, 8, nd.minuteAfter8()))
                        .update();
            }
        }
    }

    // ---- 7. Student Action Center & Groups (V079) --------------------------------------------------

    private static void seedStudentGroups(SeedContext ctx, JdbcClient db, JdbcTemplate jt) {
        record GroupDef(String name, String description) {}
        List<GroupDef> groupDefs = List.of(
                new GroupDef("Honor Roll Watch",
                        "Secondary students tracking 3.5+ GPA for semester honor roll recognition."),
                new GroupDef("Chronic Absence Outreach",
                        "Students approaching or above the 10% absence threshold prioritized for family check-ins."),
                new GroupDef("9th Grade On-Track",
                        "Freshman cohort monitored for full credit attainment and first-year transition support."),
                new GroupDef("Varsity Athletes",
                        "Student-athletes subject to weekly academic eligibility checks and game-day release rosters."),
                new GroupDef("Bus Riders - Route 4",
                        "Active riders assigned to afternoon Route 4 for dismissal verification and delay notices."),
                new GroupDef("Reading Intervention Tier 2",
                        "Elementary students receiving targeted small-group literacy intervention under IRIP plans."),
                new GroupDef("Dual Enrollment Seniors",
                        "Grade 12 students enrolled in postsecondary partner coursework and campus release blocks."),
                new GroupDef("New Enrollees 2026-27",
                        "Students newly enrolled for the 2026-27 school year awaiting 30-day onboarding check-in.")
        );

        Map<String, Long> groupIdByName = new LinkedHashMap<>();
        for (GroupDef gd : groupDefs) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.student_groups WHERE name = ?)
                                INSERT INTO dbo.student_groups (name, description, created_by_user_id)
                                VALUES (?, ?, ?)
                            """)
                    .params(gd.name(), gd.name(), gd.description(), ctx.counselorUserId)
                    .update();
            Long gid = db.sql("SELECT TOP (1) id FROM dbo.student_groups WHERE name = ?")
                    .param(gd.name()).query(Long.class).optional().orElse(null);
            if (gid != null) {
                groupIdByName.put(gd.name(), gid);
            }
        }

        // Load active students grouped by school/grade for realistic memberships (~190 total).
        List<StudentRow> allActive = db.sql("""
                        SELECT id, school_id, sis_id, first_name, last_name, grade_level
                        FROM dbo.students
                        WHERE status = N'active'
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> new StudentRow(
                        rs.getLong("id"), rs.getLong("school_id"), rs.getString("sis_id"),
                        rs.getString("first_name"), rs.getString("last_name"), rs.getString("grade_level")))
                .list();

        List<Long> hsAll = new ArrayList<>();
        List<Long> grade09 = new ArrayList<>();
        List<Long> grades10to12 = new ArrayList<>();
        List<Long> grade12 = new ArrayList<>();
        List<Long> elemReading = new ArrayList<>();
        List<Long> newEnrollees = new ArrayList<>();
        List<Long> allIds = new ArrayList<>();

        for (StudentRow s : allActive) {
            allIds.add(s.id());
            if (s.schoolId() == ctx.highSchoolId || s.schoolId() == ctx.cteSchoolId) {
                hsAll.add(s.id());
            }
            if ("09".equals(s.gradeLevel())) {
                grade09.add(s.id());
            }
            if ("10".equals(s.gradeLevel()) || "11".equals(s.gradeLevel()) || "12".equals(s.gradeLevel())) {
                grades10to12.add(s.id());
            }
            if ("12".equals(s.gradeLevel())) {
                grade12.add(s.id());
            }
            if (s.schoolId() == ctx.elemSchoolId
                    && ("01".equals(s.gradeLevel()) || "02".equals(s.gradeLevel())
                            || "03".equals(s.gradeLevel()) || "04".equals(s.gradeLevel()))) {
                elemReading.add(s.id());
            }
            if (s.sisId().startsWith("A-3")) {
                newEnrollees.add(s.id());
            }
        }

        Map<String, List<Long>> memberships = new LinkedHashMap<>();
        memberships.put("Honor Roll Watch", slice(hsAll, 0, 30));
        memberships.put("Chronic Absence Outreach", sliceStride(allIds, 3, 7, 22));
        memberships.put("9th Grade On-Track", slice(grade09, 0, 28));
        memberships.put("Varsity Athletes", sliceStride(grades10to12, 2, 3, 25));
        memberships.put("Bus Riders - Route 4", sliceStride(allIds, 5, 9, 25));
        memberships.put("Reading Intervention Tier 2", slice(elemReading, 0, 20));
        memberships.put("Dual Enrollment Seniors", slice(grade12, 0, 15));
        memberships.put("New Enrollees 2026-27", slice(newEnrollees, 0, 25));

        Set<String> existingMembers = new HashSet<>(db.sql(
                        "SELECT CONCAT(group_id, ':', student_id) FROM dbo.student_group_members")
                .query(String.class).list());

        List<long[]> batch = new ArrayList<>();
        for (Map.Entry<String, List<Long>> e : memberships.entrySet()) {
            Long gid = groupIdByName.get(e.getKey());
            if (gid == null) {
                continue;
            }
            for (Long stuId : e.getValue()) {
                if (existingMembers.add(gid + ":" + stuId)) {
                    batch.add(new long[] {gid, stuId});
                }
            }
        }

        if (!batch.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.student_group_members (group_id, student_id, added_by_user_id)
                    VALUES (?, ?, ?)
                    """,
                    batch,
                    BATCH_SIZE,
                    (ps, row) -> {
                        ps.setLong(1, row[0]);
                        ps.setLong(2, row[1]);
                        ps.setLong(3, ctx.counselorUserId);
                    });
        }
    }

    // ---- 8. Digital Hall Pass & Clinic e-Pass (V085) -----------------------------------------------

    private static void seedDigitalHallPassAndClinicEPass(
            SeedContext ctx, JdbcClient db, JdbcTemplate jt) {

        record DestDef(
                long schoolId, String code, String name, String category,
                int maxOcc, int maxDur, boolean selfReq, boolean clinicHandoff, int sortOrder) {}

        List<DestDef> destDefs = new ArrayList<>();
        // Alder Ridge High School (all 8 destinations; strictly "Front Desk", never banned terms)
        destDefs.add(new DestDef(ctx.highSchoolId, "RR-NORTH", "Restroom North", "restroom", 3, 8, true, false, 10));
        destDefs.add(new DestDef(ctx.highSchoolId, "RR-SOUTH", "Restroom South", "restroom", 3, 8, true, false, 20));
        destDefs.add(new DestDef(ctx.highSchoolId, "CLINIC", "Nurse / Clinic", "clinic", 4, 20, false, true, 30));
        destDefs.add(new DestDef(ctx.highSchoolId, "FRONT-DESK", "Front Desk", "main_desk", 3, 12, false, false, 40));
        destDefs.add(new DestDef(ctx.highSchoolId, "COUNSELING", "Counseling Center", "counseling", 4, 25, false, false, 50));
        destDefs.add(new DestDef(ctx.highSchoolId, "MEDIA-CTR", "Media Center / Library", "library", 6, 20, true, false, 60));
        destDefs.add(new DestDef(ctx.highSchoolId, "WATER", "Water Fountain", "water", 2, 5, true, false, 70));
        destDefs.add(new DestDef(ctx.highSchoolId, "BAND-RM", "Band Room", "other", 4, 15, false, false, 80));

        // Cedar Creek Elementary (8 destinations)
        destDefs.add(new DestDef(ctx.elemSchoolId, "RR-NORTH", "Restroom North", "restroom", 2, 7, true, false, 10));
        destDefs.add(new DestDef(ctx.elemSchoolId, "RR-SOUTH", "Restroom South", "restroom", 2, 7, true, false, 20));
        destDefs.add(new DestDef(ctx.elemSchoolId, "CLINIC", "Nurse / Clinic", "clinic", 4, 20, false, true, 30));
        destDefs.add(new DestDef(ctx.elemSchoolId, "FRONT-DESK", "Front Desk", "main_desk", 2, 10, false, false, 40));
        destDefs.add(new DestDef(ctx.elemSchoolId, "COUNSELING", "Counseling Center", "counseling", 2, 20, false, false, 50));
        destDefs.add(new DestDef(ctx.elemSchoolId, "MEDIA-CTR", "Media Center / Library", "library", 4, 15, true, false, 60));
        destDefs.add(new DestDef(ctx.elemSchoolId, "WATER", "Water Fountain", "water", 2, 5, true, false, 70));
        destDefs.add(new DestDef(ctx.elemSchoolId, "BAND-RM", "Band Room", "other", 3, 15, false, false, 80));

        if (ctx.cteSchoolId != ctx.highSchoolId) {
            destDefs.add(new DestDef(ctx.cteSchoolId, "RR-NORTH", "Restroom North", "restroom", 2, 8, true, false, 10));
            destDefs.add(new DestDef(ctx.cteSchoolId, "CLINIC", "Nurse / Clinic", "clinic", 3, 20, false, true, 20));
            destDefs.add(new DestDef(ctx.cteSchoolId, "FRONT-DESK", "Front Desk", "main_desk", 2, 12, false, false, 30));
        }

        for (DestDef d : destDefs) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.hall_pass_destinations WHERE school_id = ? AND code = ?
                            )
                                INSERT INTO dbo.hall_pass_destinations (
                                    school_id, code, name, category, max_concurrent_occupancy,
                                    max_duration_minutes, allow_student_self_request, is_clinic_handoff,
                                    active, sort_order
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                            """)
                    .params(d.schoolId(), d.code(),
                            d.schoolId(), d.code(), d.name(), d.category(), d.maxOcc(),
                            d.maxDur(), d.selfReq() ? 1 : 0, d.clinicHandoff() ? 1 : 0, d.sortOrder())
                    .update();
        }

        Map<String, Long> destIdByKey = new HashMap<>();
        db.sql("SELECT school_id, code, id FROM dbo.hall_pass_destinations WHERE active = 1")
                .query((rs, n) -> Map.entry(rs.getLong(1) + ":" + rs.getString(2), rs.getLong(3)))
                .list()
                .forEach(e -> destIdByKey.put(e.getKey(), e.getValue()));

        // Load active HS & Elementary students for encounter guards and passes.
        List<Long> hsStudentIds = db.sql("""
                        SELECT TOP (80) id FROM dbo.students
                        WHERE school_id = ? AND status = N'active'
                        ORDER BY id ASC
                        """)
                .param(ctx.highSchoolId).query(Long.class).list();
        List<Long> elemStudentIds = db.sql("""
                        SELECT TOP (40) id FROM dbo.students
                        WHERE school_id = ? AND status = N'active'
                        ORDER BY id ASC
                        """)
                .param(ctx.elemSchoolId).query(Long.class).list();

        // 8b. dbo.hall_pass_encounter_guards (4 active keep-apart student pairs, canonical student_a_id < student_b_id).
        Integer guardCount = db.sql("SELECT COUNT(*) FROM dbo.hall_pass_encounter_guards")
                .query(Integer.class).single();
        Set<Long> guardedStudentIds = new HashSet<>();
        if ((guardCount == null || guardCount == 0) && hsStudentIds.size() >= 30 && elemStudentIds.size() >= 15) {
            Object[][] pairs = {
                {ctx.highSchoolId, hsStudentIds.get(20), hsStudentIds.get(21), "safety_separation",
                        "Keep hallway movement separated between passing periods per counselor safety plan."},
                {ctx.highSchoolId, hsStudentIds.get(22), hsStudentIds.get(23), "peer_conflict",
                        "Restorative mediation scheduled; stagger restroom and water passes."},
                {ctx.highSchoolId, hsStudentIds.get(24), hsStudentIds.get(25), "administrative_plan",
                        "No simultaneous unsupervised passes in north wing."},
                {ctx.elemSchoolId, elemStudentIds.get(10), elemStudentIds.get(11), "peer_conflict",
                        "Grade 4 recess follow-up; separate hallway transitions."}
            };
            for (Object[] p : pairs) {
                long schId = (Long) p[0];
                long rawA = (Long) p[1];
                long rawB = (Long) p[2];
                long a = Math.min(rawA, rawB);
                long b = Math.max(rawA, rawB);
                guardedStudentIds.add(a);
                guardedStudentIds.add(b);
                db.sql("""
                                IF NOT EXISTS (
                                    SELECT 1 FROM dbo.hall_pass_encounter_guards
                                    WHERE school_id = ? AND student_a_id = ? AND student_b_id = ? AND active = 1
                                )
                                    INSERT INTO dbo.hall_pass_encounter_guards (
                                        school_id, student_a_id, student_b_id, reason_code, admin_notes,
                                        active, starts_on, ends_on, created_by_user_id
                                    )
                                    VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?)
                                """)
                        .params(schId, a, b,
                                schId, a, b, p[3], p[4],
                                Date.valueOf(ctx.today.minusDays(14)),
                                Date.valueOf(ctx.today.plusDays(60)),
                                ctx.schoolAdminUserId)
                        .update();
            }
        }

        // 8c. dbo.hall_passes (45 passes: 6 active in-hall, 2 overdue, 2 clinic e-passes, 35 completed).
        Integer passCount = db.sql("SELECT COUNT(*) FROM dbo.hall_passes")
                .query(Integer.class).single();
        if ((passCount == null || passCount == 0) && hsStudentIds.size() >= 20 && elemStudentIds.size() >= 10) {
            // Map a sample active section per school for realistic origin_section_id & origin_room.
            List<Long> hsSecs = new ArrayList<>();
            List<Long> elemSecs = new ArrayList<>();
            for (Map.Entry<Long, Long> e : ctx.sectionSchoolById.entrySet()) {
                if (e.getValue() == ctx.highSchoolId) {
                    hsSecs.add(e.getKey());
                } else if (e.getValue() == ctx.elemSchoolId) {
                    elemSecs.add(e.getKey());
                }
            }

            record PassRow(
                    long schoolId, long studentId, Long originSectionId, long destId, String originRoom,
                    String initiatedByRole, long issuedByUserId, String status,
                    Timestamp issuedAt, Timestamp expectedReturnAt, Timestamp returnedAt, Long returnedByUserId,
                    String clinicArrivalStatus) {}
            List<PassRow> passes = new ArrayList<>(45);

            // Helper lambda style via inline variables: first 10 distinct non-guarded students for live/overdue/clinic.
            List<Long> liveHsStudents = hsStudentIds.stream().filter(id -> !guardedStudentIds.contains(id)).toList();
            List<Long> liveElemStudents = elemStudentIds.stream().filter(id -> !guardedStudentIds.contains(id)).toList();

            // 6 active in-hall passes (4 HS + 2 Elem)
            String[] activeCodes = {"RR-NORTH", "RR-SOUTH", "MEDIA-CTR", "COUNSELING", "RR-NORTH", "WATER"};
            for (int i = 0; i < 6; i++) {
                boolean isElem = i >= 4;
                long schId = isElem ? ctx.elemSchoolId : ctx.highSchoolId;
                long stuId = isElem ? liveElemStudents.get(i - 4) : liveHsStudents.get(i);
                Long secId = isElem
                        ? (elemSecs.isEmpty() ? null : elemSecs.get(i % elemSecs.size()))
                        : (hsSecs.isEmpty() ? null : hsSecs.get(i % hsSecs.size()));
                long destId = destIdByKey.getOrDefault(schId + ":" + activeCodes[i], destIdByKey.values().iterator().next());
                String room = secId != null ? ctx.sectionRoomById.getOrDefault(secId, "Room 201") : "Room 201";
                long issuer = secId != null ? ctx.sectionPrimaryTeacherById.getOrDefault(secId, ctx.defaultTeacherUserId) : ctx.defaultTeacherUserId;
                Instant issued = ctx.now.minus(2 + i, ChronoUnit.MINUTES);
                Instant expected = issued.plus(10, ChronoUnit.MINUTES);
                passes.add(new PassRow(schId, stuId, secId, destId, room,
                        i % 2 == 0 ? "student" : "teacher", issuer, "active",
                        utcTs(issued), utcTs(expected), null, null, "none"));
            }

            // 2 overdue passes (2 HS distinct students)
            String[] overdueCodes = {"RR-NORTH", "FRONT-DESK"};
            for (int i = 0; i < 2; i++) {
                long stuId = liveHsStudents.get(4 + i);
                Long secId = hsSecs.isEmpty() ? null : hsSecs.get((i + 3) % hsSecs.size());
                long destId = destIdByKey.getOrDefault(ctx.highSchoolId + ":" + overdueCodes[i], destIdByKey.values().iterator().next());
                String room = secId != null ? ctx.sectionRoomById.getOrDefault(secId, "Room 114") : "Room 114";
                long issuer = secId != null ? ctx.sectionPrimaryTeacherById.getOrDefault(secId, ctx.defaultTeacherUserId) : ctx.defaultTeacherUserId;
                Instant issued = ctx.now.minus(17 + (i * 4L), ChronoUnit.MINUTES);
                Instant expected = issued.plus(8, ChronoUnit.MINUTES);
                passes.add(new PassRow(ctx.highSchoolId, stuId, secId, destId, room,
                        "student", issuer, "overdue",
                        utcTs(issued), utcTs(expected), null, null, "none"));
            }

            // 2 active clinic e-passes (1 HS pending_clinic, 1 Elementary arrived_clinic)
            {
                long stuHs = liveHsStudents.get(6);
                Long secHs = hsSecs.isEmpty() ? null : hsSecs.get(1 % hsSecs.size());
                long clinicHs = destIdByKey.getOrDefault(ctx.highSchoolId + ":CLINIC", destIdByKey.values().iterator().next());
                String roomHs = secHs != null ? ctx.sectionRoomById.getOrDefault(secHs, "Lab 302") : "Lab 302";
                long issuerHs = secHs != null ? ctx.sectionPrimaryTeacherById.getOrDefault(secHs, ctx.defaultTeacherUserId) : ctx.defaultTeacherUserId;
                Instant issuedHs = ctx.now.minus(3, ChronoUnit.MINUTES);
                passes.add(new PassRow(ctx.highSchoolId, stuHs, secHs, clinicHs, roomHs,
                        "teacher", issuerHs, "active",
                        utcTs(issuedHs), utcTs(issuedHs.plus(20, ChronoUnit.MINUTES)),
                        null, null, "pending_clinic"));

                long stuEl = liveElemStudents.get(2);
                Long secEl = elemSecs.isEmpty() ? null : elemSecs.get(0);
                long clinicEl = destIdByKey.getOrDefault(ctx.elemSchoolId + ":CLINIC", clinicHs);
                String roomEl = secEl != null ? ctx.sectionRoomById.getOrDefault(secEl, "Room 103") : "Room 103";
                long issuerEl = secEl != null ? ctx.sectionPrimaryTeacherById.getOrDefault(secEl, ctx.defaultTeacherUserId) : ctx.defaultTeacherUserId;
                Instant issuedEl = ctx.now.minus(8, ChronoUnit.MINUTES);
                passes.add(new PassRow(ctx.elemSchoolId, stuEl, secEl, clinicEl, roomEl,
                        "teacher", issuerEl, "active",
                        utcTs(issuedEl), utcTs(issuedEl.plus(20, ChronoUnit.MINUTES)),
                        null, null, "arrived_clinic"));
            }

            // 35 completed passes today & earlier this week (mix of regular + 4 completed clinic e-passes).
            String[] histCodes = {"RR-NORTH", "RR-SOUTH", "WATER", "MEDIA-CTR", "FRONT-DESK", "COUNSELING", "BAND-RM", "CLINIC"};
            for (int i = 0; i < 35; i++) {
                boolean isElem = i % 3 == 0;
                long schId = isElem ? ctx.elemSchoolId : ctx.highSchoolId;
                long stuId = isElem
                        ? elemStudentIds.get((i + 4) % elemStudentIds.size())
                        : hsStudentIds.get((i + 10) % hsStudentIds.size());
                Long secId = isElem
                        ? (elemSecs.isEmpty() ? null : elemSecs.get(i % elemSecs.size()))
                        : (hsSecs.isEmpty() ? null : hsSecs.get(i % hsSecs.size()));
                String code = (i < 4) ? "CLINIC" : histCodes[i % (histCodes.length - 1)];
                long destId = destIdByKey.getOrDefault(schId + ":" + code, destIdByKey.values().iterator().next());
                String room = secId != null ? ctx.sectionRoomById.getOrDefault(secId, "Room 205") : "Room 205";
                long issuer = secId != null ? ctx.sectionPrimaryTeacherById.getOrDefault(secId, ctx.defaultTeacherUserId) : ctx.defaultTeacherUserId;

                int dayBack = i % 4;
                int hour = 9 + (i % 5);
                int min = 5 + ((i * 7) % 40);
                LocalDate passDate = ctx.today.minusDays(dayBack);
                Instant issued = ZonedDateTime.of(passDate, LocalTime.of(hour, min), DISTRICT_ZONE).toInstant();
                if (issued.isAfter(ctx.now.minus(30, ChronoUnit.MINUTES))) {
                    issued = ctx.now.minus(40 + (i * 3L), ChronoUnit.MINUTES);
                }
                int dur = "CLINIC".equals(code) ? 20 : 10;
                int actualMins = "CLINIC".equals(code) ? (10 + (i % 8)) : (4 + (i % 5));
                String clinicStatus = "CLINIC".equals(code) ? "returned_from_clinic" : "none";
                long returner = "CLINIC".equals(code) ? ctx.nurseUserId : issuer;

                passes.add(new PassRow(schId, stuId, secId, destId, room,
                        i % 3 == 0 ? "teacher" : "student", issuer, "completed",
                        utcTs(issued), utcTs(issued.plus(dur, ChronoUnit.MINUTES)),
                        utcTs(issued.plus(actualMins, ChronoUnit.MINUTES)), returner, clinicStatus));
            }

            jt.batchUpdate("""
                    INSERT INTO dbo.hall_passes (
                        school_id, student_id, origin_section_id, destination_id, origin_room,
                        initiated_by_role, issued_by_user_id, status, issued_at, expected_return_at,
                        returned_at, returned_by_user_id, clinic_arrival_status
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    passes,
                    BATCH_SIZE,
                    (ps, p) -> {
                        ps.setLong(1, p.schoolId());
                        ps.setLong(2, p.studentId());
                        if (p.originSectionId() != null) {
                            ps.setLong(3, p.originSectionId());
                        } else {
                            ps.setNull(3, Types.BIGINT);
                        }
                        ps.setLong(4, p.destId());
                        ps.setString(5, p.originRoom());
                        ps.setString(6, p.initiatedByRole());
                        ps.setLong(7, p.issuedByUserId());
                        ps.setString(8, p.status());
                        ps.setTimestamp(9, p.issuedAt());
                        ps.setTimestamp(10, p.expectedReturnAt());
                        if (p.returnedAt() != null) {
                            ps.setTimestamp(11, p.returnedAt());
                        } else {
                            ps.setNull(11, Types.TIMESTAMP);
                        }
                        if (p.returnedByUserId() != null) {
                            ps.setLong(12, p.returnedByUserId());
                        } else {
                            ps.setNull(12, Types.BIGINT);
                        }
                        ps.setString(13, p.clinicArrivalStatus());
                    });
        }

        // 8d. dbo.campus_pass_freezes (1 historical ended safety drill freeze from earlier this week).
        Integer freezeCount = db.sql("SELECT COUNT(*) FROM dbo.campus_pass_freezes")
                .query(Integer.class).single();
        if (freezeCount == null || freezeCount == 0) {
            LocalDate drillDay = ctx.today.minusDays(2);
            db.sql("""
                            INSERT INTO dbo.campus_pass_freezes (
                                school_id, active, freeze_kind, reason,
                                activated_by_user_id, activated_at, lifted_by_user_id, lifted_at
                            )
                            VALUES (?, 0, N'hold',
                                    N'Scheduled building safety drill: hallways cleared and verified in 14 minutes.',
                                    ?, ?, ?, ?)
                            """)
                    .params(ctx.highSchoolId,
                            ctx.schoolAdminUserId,
                            utcTs(drillDay, 10, 15),
                            ctx.schoolAdminUserId,
                            utcTs(drillDay, 10, 29))
                    .update();
        }
    }

    // ---- 9. Two-Way Family Messaging & Weekly Digests (V089) ---------------------------------------

    private static void seedFamilyMessagingAndWeeklyDigests(
            SeedContext ctx, JdbcClient db, JdbcTemplate jt) {

        // Load eligible guardian-student pairs with a real guardian user_id (preferring under-18 students).
        List<GuardianStudentPair> portalPairs = db.sql("""
                        SELECT g.id AS guardian_id, g.user_id AS guardian_user_id, g.email AS guardian_email,
                               g.first_name AS g_first, g.last_name AS g_last,
                               COALESCE(NULLIF(LOWER(LTRIM(RTRIM(g.preferred_language))), N''), N'en') AS pref_lang,
                               s.id AS student_id, s.school_id, s.sis_id,
                               s.first_name AS s_first, s.last_name AS s_last, s.grade_level
                        FROM dbo.student_guardians sg
                        JOIN dbo.guardians g ON g.id = sg.guardian_id
                        JOIN dbo.students s ON s.id = sg.student_id
                        WHERE sg.ended_at IS NULL
                          AND g.user_id IS NOT NULL
                          AND s.status = N'active'
                        ORDER BY g.id ASC, s.id ASC
                        """)
                .query((rs, n) -> new GuardianStudentPair(
                        rs.getLong("guardian_id"),
                        rs.getLong("guardian_user_id"),
                        rs.getString("guardian_email"),
                        rs.getString("g_first"),
                        rs.getString("g_last"),
                        normalizeLang(rs.getString("pref_lang")),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        rs.getString("sis_id"),
                        rs.getString("s_first"),
                        rs.getString("s_last"),
                        rs.getString("grade_level")))
                .list();

        // Deduplicate by guardianId so each thread involves a distinct family.
        Map<String, List<GuardianStudentPair>> pairsByLang = new LinkedHashMap<>();
        pairsByLang.put("en", new ArrayList<>());
        pairsByLang.put("es", new ArrayList<>());
        pairsByLang.put("ar", new ArrayList<>());
        pairsByLang.put("bn", new ArrayList<>());
        Set<Long> seenGuardians = new HashSet<>();
        for (GuardianStudentPair p : portalPairs) {
            if (seenGuardians.add(p.guardianId())) {
                pairsByLang.get(p.preferredLanguage()).add(p);
            }
        }

        // 9a. Seed 18 family_message_threads + 72 family_messages across en, es, ar, bn.
        Integer threadCount = db.sql("SELECT COUNT(*) FROM dbo.family_message_threads")
                .query(Integer.class).single();
        if ((threadCount == null || threadCount == 0) && !portalPairs.isEmpty()) {
            record ThreadBlueprint(
                    String lang,
                    String staffEmail,
                    String sectionKey,
                    String subject,
                    String staffMsg1,
                    String staffMsg1Trans,
                    String guardianMsg1,
                    String guardianMsg1Trans,
                    String staffMsg2,
                    String staffMsg2Trans,
                    String guardianMsg2,
                    String guardianMsg2Trans,
                    boolean leaveUnreadByStaff) {}

            List<ThreadBlueprint> blueprints = List.of(
                    // 8 English threads
                    new ThreadBlueprint("en", "showcase.t01@a.test", "ALG1-01",
                            "Algebra I Quiz Retake & Extra Help",
                            "Hello! Your student showed strong improvement on linear functions this week and is eligible for Tuesday's quiz retake after school in Room 201.",
                            null,
                            "Thank you for letting us know! We will make sure transportation is arranged so they can stay until 3:30 PM on Tuesday.",
                            null,
                            "Wonderful — I have printed a short review sheet with worked examples so they can focus on graphing slope-intercept form.",
                            null,
                            "Got the review sheet from their backpack tonight. We appreciate the clear practice guide!",
                            null, true),
                    new ThreadBlueprint("en", "showcase.t03@a.test", "ENG9-01",
                            "English 9 Analytical Essay Feedback",
                            "Hi there, I wanted to share how thoughtful your student's thesis statement was on the Unit 1 literary essay. One quick revision to citations will bring it to full credit.",
                            null,
                            "That is great news! When is the final revision window open?",
                            null,
                            "Revisions are open through Friday at 4:00 PM in the portal, and I am available during morning homeroom for a five-minute check.",
                            null,
                            "Thanks so much — they plan to stop by Thursday morning before first period.",
                            null, false),
                    new ThreadBlueprint("en", "showcase.t05@a.test", "BIO1-01",
                            "Biology Lab Safety Contract & Microscope Unit",
                            "Good afternoon! Next week we begin our cellular respiration microscopy lab. Please confirm your student has signed the lab safety sheet in their folder.",
                            null,
                            "We signed both pages last night and placed it in the front pocket of their science binder.",
                            null,
                            "Received it this morning — thank you for the quick turnaround!",
                            null,
                            "Happy to help! They are really excited about using the digital microscopes.",
                            null, false),
                    new ThreadBlueprint("en", "showcase.c01@a.test", null,
                            "Four-Year Academic Plan & Career Pathway Check-In",
                            "Hello! I met with your student today to review their Michigan Merit Curriculum credits and update their Educational Development Plan for next year.",
                            null,
                            "Thank you for sending an update. Are they still on track to take Computer Science Principles next fall?",
                            null,
                            "Yes, they have all prerequisites met and we listed Computer Science Principles as their top elective priority.",
                            null,
                            "That sounds ideal. Could we schedule a brief follow-up during conferences as well?",
                            null, true),
                    new ThreadBlueprint("en", "showcase.t06@a.test", "USHIST-01",
                            "U.S. History Primary Source Presentation",
                            "Hi! Your student's group is presenting their primary source exhibit next Wednesday. They volunteered to bring printed timeline cards.",
                            null,
                            "Thanks for the heads-up! Do they need poster board or just index cards?",
                            null,
                            "Standard index cards are perfect — we have display boards ready in Room 218.",
                            null,
                            "Great, we will pick up a pack of lined index cards this evening.",
                            null, false),
                    new ThreadBlueprint("en", "showcase.t08@a.test", "HR1-01",
                            "Grade 1 Reading Fluency Celebration",
                            "Good afternoon! I wanted to share a bright spot: your child read an entire Level G story aloud today with wonderful expression.",
                            null,
                            "That makes our whole evening! They have been practicing ten minutes every night before bedtime.",
                            null,
                            "It really shows in small-group reading! I am sending home two new nonfiction books in their Friday folder.",
                            null,
                            "Thank you — they love animal nonfiction books and cannot wait to read them.",
                            null, false),
                    new ThreadBlueprint("en", "showcase.t02@a.test", "CS1-01",
                            "Computer Science App Showcase Invitation",
                            "Hello! Our Computer Science Principles class is hosting a student app showcase in Room 124 next Thursday from 2:00 to 2:45 PM.",
                            null,
                            "We would love to attend! Should guests check in at the Front Desk first?",
                            null,
                            "Yes, please bring a photo ID to the Front Desk about ten minutes early for a visitor badge.",
                            null,
                            "Sounds easy — we will be there at 1:50 PM!",
                            null, false),
                    new ThreadBlueprint("en", "schooladmin@a.test", null,
                            "Senior Graduation Timeline & Cap/Gown Sizing",
                            "Hello! As we approach winter term, please verify your student's diploma name spelling and cap-and-gown sizing form by next Friday.",
                            null,
                            "Thank you for the reminder. We verified the middle name spelling and submitted the sizing form today.",
                            null,
                            "Confirmed on our registrar checklist — thank you for taking care of that early!",
                            null,
                            "Appreciate the clear timeline and updates all semester.",
                            null, false),

                    // 4 Spanish threads (en <-> es with realistic ZDR translations)
                    new ThreadBlueprint("es", "showcase.t07@a.test", "SPAN1-01",
                            "Spanish I Oral Presentation & Study Guide",
                            "Hello! Next Thursday students will complete a two-minute conversational check-in. I sent home a vocabulary review sheet today.",
                            "¡Hola! El próximo jueves los estudiantes completarán una presentación oral de dos minutos. Hoy envié a casa una guía de vocabulario.",
                            "¡Muchas gracias maestra! Estuvimos practicando los diálogos en casa esta tarde y se siente más seguro.",
                            "Thank you very much teacher! We practiced the dialogues at home this afternoon and they feel more confident.",
                            "That is wonderful to hear! Let me know if any extra pronunciation audio links would help.",
                            "¡Qué alegría escuchar eso! Avíseme si le ayudan enlaces adicionales de audio para pronunciación.",
                            "Sí por favor, los enlaces de audio serían muy útiles para repasar el fin de semana.",
                            "Yes please, the audio links would be very helpful to review over the weekend.",
                            true),
                    new ThreadBlueprint("es", "showcase.t10@a.test", "HR3-01",
                            "Grade 3 Multiplication Facts Progress",
                            "Good afternoon! Your child mastered their 6s and 7s multiplication facts this week and earned a classroom leadership badge.",
                            "¡Buenas tardes! Su hijo dominó las tablas del 6 y del 7 esta semana y recibió una insignia de liderazgo en el aula.",
                            "¡Qué orgullo! En casa jugamos con tarjetas de multiplicación después de la cena.",
                            "How proud we are! At home we play with multiplication flashcards after dinner.",
                            "Keep up that fun routine — next week we begin area models and word problems.",
                            "Sigan con esa divertida rutina — la próxima semana comenzamos modelos de área y problemas escritos.",
                            "Gracias por mantenernos informados cada semana.",
                            "Thank you for keeping us informed every week.",
                            false),
                    new ThreadBlueprint("es", "schooladmin@a.test", null,
                            "Morning Arrival Support & Attendance Check-In",
                            "Hello! We noticed two morning tardies this week and wanted to check if our early bus stop or breakfast line schedule could help your family.",
                            "¡Hola! Notamos dos llegadas tarde esta semana y queríamos verificar si el horario del autobús o del desayuno escolar puede apoyar a su familia.",
                            "Gracias por preguntar. Tuvimos un problema con el auto esta semana, pero ya quedó reparado hoy.",
                            "Thank you for asking. We had a car issue this week, and it was repaired today.",
                            "I am glad to hear that is resolved! Please reach out anytime if transportation assistance is needed.",
                            "¡Me alegra saber que ya se resolvió! Comuníquese en cualquier momento si necesita apoyo de transporte.",
                            "Muchas gracias por su comprensión y apoyo.",
                            "Thank you very much for your understanding and support.",
                            false),
                    new ThreadBlueprint("es", "showcase.t04@a.test", "ENG12-01",
                            "Senior Capstone Research Outline",
                            "Hi! Your student selected an excellent community engineering topic for their Senior Capstone paper. The first source list is due Monday.",
                            "¡Hola! Su estudiante eligió un excelente tema de ingeniería comunitaria para su proyecto final. La lista inicial de fuentes se entrega el lunes.",
                            "Perfecto, hoy vamos a la biblioteca pública para buscar dos artículos adicionales.",
                            "Perfect, today we are going to the public library to find two additional articles.",
                            "Wonderful plan — I also shared our school media center database login in class.",
                            "Excelente plan — también compartí en clase el acceso a la base de datos del centro multimedia escolar.",
                            "Ya lo tiene anotado en su cuaderno. ¡Gracias!",
                            "They already wrote it down in their notebook. Thank you!",
                            false),

                    // 3 Arabic threads (en <-> ar with realistic ZDR translations)
                    new ThreadBlueprint("ar", "showcase.t09@a.test", "HR2-01",
                            "Grade 2 Literacy Folder & Library Day",
                            "Hello! Every Wednesday is our Media Center checkout day. Your child chose two great adventure books to share at home.",
                            "مرحباً! يوم الأربعاء هو يوم استعارة الكتب من المكتبة المدرسية. اختار طفلكم كتابين رائعين للقراءة في المنزل.",
                            "شكراً جزيلاً على الرسالة! قرأنا الفصل الأول معاً هذا المساء وكان متحمساً جداً.",
                            "Thank you very much for the message! We read the first chapter together this evening and they were very excited.",
                            "That is wonderful! Please return both library books in the canvas pouch next Wednesday.",
                            "هذا رائع! يرجى إعادة الكتابين في الحقيبة القماشية يوم الأربعاء القادم.",
                            "بالتأكيد، وضعنا تذكيراً على التقويم المنزلي.",
                            "Certainly, we placed a reminder on our home calendar.",
                            true),
                    new ThreadBlueprint("ar", "showcase.t02@a.test", "ALG2-02",
                            "Algebra II Quadratic Unit Review Session",
                            "Good afternoon! Your student is doing well with factoring quadratics. I am hosting an optional study session Wednesday morning at 7:30 AM.",
                            "مساء الخير! يؤدي طالبكم بشكل جيد في تحليل المعادلات التربيعية. سأعقد جلسة مراجعة اختيارية صباح الأربعاء الساعة 7:30.",
                            "شكراً لكم، سيحضر جلسة المراجعة صباح الأربعاء قبل الحصة الأولى.",
                            "Thank you, they will attend the review session Wednesday morning before first period.",
                            "Great — I will have extra practice sets ready in Room 205.",
                            "ممتاز — سأجهز أوراق تدريب إضافية في الغرفة 205.",
                            "نقدر اهتمامكم ودعمكم المستمر.",
                            "We appreciate your care and ongoing support.",
                            false),
                    new ThreadBlueprint("ar", "showcase.c01@a.test", null,
                            "Robotics Career Pathway & Dual Enrollment Options",
                            "Hello! Your student expressed strong interest in the Lakeview Career Center Robotics block for next year. Would you like an informational brochure in Arabic?",
                            "مرحباً! أبدى طالبكم اهتماماً كبيراً ببرنامج الروبوتات في مركز ليكفيو المهني للعام القادم. هل تودون نسخة تعريفية باللغة العربية؟",
                            "نعم من فضلكم، نود قراءة تفاصيل البرنامج ومواعيد الحافلات بين المبنيين.",
                            "Yes please, we would love to read the program details and the shuttle schedule between buildings.",
                            "I have uploaded the translated program guide and shuttle timetable to your family portal.",
                            "قمت برفع دليل البرنامج المترجم وجدول الحافلات إلى بوابة الأسرة الخاصة بكم.",
                            "وصلتنا الملفات وسنراجعها معاً هذا الأسبوع. شكراً جزيلاً!",
                            "We received the files and will review them together this week. Thank you very much!",
                            false),

                    // 3 Bengali threads (en <-> bn with realistic ZDR translations)
                    new ThreadBlueprint("bn", "showcase.t05@a.test", "CHEM1-01",
                            "Chemistry Lab Report & Science Fair Opportunity",
                            "Hello! Your student wrote one of the clearest stoichiometry lab reports in class this week. I invited them to join our regional science fair team.",
                            "হ্যালো! আপনার সন্তান এই সপ্তাহে ক্লাসের অন্যতম সেরা রসায়ন ল্যাব রিপোর্ট লিখেছে। আমি তাদের আঞ্চলিক বিজ্ঞান মেলা দলে যোগ দেওয়ার আমন্ত্রণ জানিয়েছি।",
                            "এই সুখবরের জন্য অনেক ধন্যবাদ! তারা বিজ্ঞান মেলায় অংশ নিতে খুবই আগ্রহী।",
                            "Thank you very much for this wonderful news! They are very excited to participate in the science fair.",
                            "Fantastic! Our kickoff meeting is next Tuesday right after school in Lab 302.",
                            "দারুণ! আমাদের প্রথম সভা আগামী মঙ্গলবার স্কুল ছুটির পরপরই ল্যাব ৩০২-এ অনুষ্ঠিত হবে।",
                            "আমরা মঙ্গলবার বিকেলে তাদের নিতে স্কুলে আসব।",
                            "We will come to school Tuesday afternoon to pick them up.",
                            true),
                    new ThreadBlueprint("bn", "showcase.t11@a.test", "HR4-01",
                            "Grade 4 Science Museum Field Trip Permission",
                            "Good afternoon! Our Grade 4 classes are visiting the Hands-On Museum next Friday. Please sign and return the blue permission form by Wednesday.",
                            "শুভ অপরাহ্ণ! আমাদের চতুর্থ শ্রেণির শিক্ষার্থীরা আগামী শুক্রবার সায়েন্স মিউজিয়ামে যাবে। অনুগ্রহ করে বুধবারের মধ্যে অনুমতিপত্রে স্বাক্ষর করে পাঠাবেন।",
                            "আমরা আজ ফর্মটি স্বাক্ষর করেছি। কি বাসা থেকে দুপুরের খাবার পাঠাতে হবে?",
                            "We signed the form today. Should we send lunch from home?",
                            "Students may bring a lunch from home or select a school sack lunch during morning roll-call.",
                            "শিক্ষার্থীরা বাসা থেকে খাবার আনতে পারে অথবা সকালের হাজিরার সময় স্কুলের স্যাক লাঞ্চ বেছে নিতে পারে।",
                            "ধন্যবাদ, তারা স্কুলের স্যাক লাঞ্চ নেবে।",
                            "Thank you, they will choose the school sack lunch.",
                            false),
                    new ThreadBlueprint("bn", "showcase.t06@a.test", "WHIST-01",
                            "World History Research Project Check-In",
                            "Hi! Your student submitted their World History outline ahead of schedule. Everything looks thorough and well organized.",
                            "হ্যালো! আপনার সন্তান নির্ধারিত সময়ের আগেই বিশ্ব ইতিহাসের রূপরেখা জমা দিয়েছে। কাজটি খুবই সুসংগঠিত হয়েছে।",
                            "শুনে খুব ভালো লাগল! চূড়ান্ত উপস্থাপনা কবে হবে?",
                            "Very happy to hear that! When will the final presentation take place?",
                            "Presentations begin Thursday, November 19 during Period 4.",
                            "আগামী বৃহস্পতিবার, ১৯ নভেম্বর পিরিয়ড ৪-এ উপস্থাপনা শুরু হবে।",
                            "ধন্যবাদ, আমরা বাসায় অনুশীলনে সাহায্য করব।",
                            "Thank you, we will help them practice at home.",
                            false)
            );

            Map<String, Integer> langCursor = new HashMap<>();
            Set<String> usedOpenThreads = new HashSet<>();
            int fallbackCursor = 0;
            int threadIdx = 0;

            for (ThreadBlueprint bp : blueprints) {
                threadIdx++;
                List<GuardianStudentPair> pool = pairsByLang.getOrDefault(bp.lang(), List.of());
                int pos = langCursor.getOrDefault(bp.lang(), 0);
                GuardianStudentPair pair;
                if (pos < pool.size()) {
                    pair = pool.get(pos);
                    langCursor.put(bp.lang(), pos + 1);
                } else {
                    pair = portalPairs.get(fallbackCursor % portalPairs.size());
                    fallbackCursor++;
                }

                long staffId = ctx.userIdByEmail.getOrDefault(bp.staffEmail(), ctx.defaultTeacherUserId);
                Long secId = bp.sectionKey() != null ? ctx.sectionIdByKey.get(bp.sectionKey()) : null;
                if (!usedOpenThreads.add(pair.studentId() + ":" + pair.guardianId() + ":" + staffId + ":" + secId)) {
                    continue;
                }
                boolean translated = !"en".equals(bp.lang());
                String provider = translated ? "bedrock_zdr" : "none";

                Instant t1 = ctx.now.minus(3L + (threadIdx % 4), ChronoUnit.DAYS).minus(4, ChronoUnit.HOURS);
                Instant t2 = t1.plus(3, ChronoUnit.HOURS);
                Instant t3 = t2.plus(14, ChronoUnit.HOURS);
                Instant t4 = t3.plus(5, ChronoUnit.HOURS);
                if (t4.isAfter(ctx.now.minus(15, ChronoUnit.MINUTES))) {
                    t4 = ctx.now.minus(20L + threadIdx, ChronoUnit.MINUTES);
                    t3 = t4.minus(4, ChronoUnit.HOURS);
                    t2 = t3.minus(6, ChronoUnit.HOURS);
                    t1 = t2.minus(3, ChronoUnit.HOURS);
                }

                Long threadId = db.sql("""
                                INSERT INTO dbo.family_message_threads (
                                    school_id, student_id, guardian_id, section_id, staff_user_id,
                                    subject, status, last_message_at, staff_last_read_at, guardian_last_read_at,
                                    created_at, updated_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, N'open', ?, ?, ?, ?, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                                """)
                        .params(pair.schoolId(),
                                pair.studentId(),
                                pair.guardianId(),
                                nullableBigint(secId),
                                staffId,
                                bp.subject(),
                                utcTs(t4),
                                utcTs(bp.leaveUnreadByStaff() ? t3 : t4),
                                utcTs(t4),
                                utcTs(t1),
                                utcTs(t4))
                        .query(Long.class)
                        .single();

                // 4 messages per thread (72 messages total!)
                insertFamilyMessage(db, threadId, "staff", staffId, "en", bp.staffMsg1(),
                        translated ? bp.lang() : null, translated ? bp.staffMsg1Trans() : null,
                        provider, "sent", t1);
                insertFamilyMessage(db, threadId, "guardian", pair.guardianUserId(), bp.lang(), bp.guardianMsg1(),
                        translated ? "en" : null, translated ? bp.guardianMsg1Trans() : null,
                        provider, "sent", t2);
                insertFamilyMessage(db, threadId, "staff", staffId, "en", bp.staffMsg2(),
                        translated ? bp.lang() : null, translated ? bp.staffMsg2Trans() : null,
                        provider, "sent", t3);
                insertFamilyMessage(db, threadId, "guardian", pair.guardianUserId(), bp.lang(), bp.guardianMsg2(),
                        translated ? "en" : null, translated ? bp.guardianMsg2Trans() : null,
                        provider, "sent", t4);
            }
        }

        // 9b. Seed 60 dbo.family_digest_preferences across en/es/ar/bn guardians.
        Integer prefCount = db.sql("SELECT COUNT(*) FROM dbo.family_digest_preferences")
                .query(Integer.class).single();
        if (prefCount == null || prefCount < 60) {
            Set<Long> existingPrefGuardians = new HashSet<>(db.sql(
                            "SELECT guardian_id FROM dbo.family_digest_preferences WHERE student_id IS NULL")
                    .query(Long.class).list());

            record GuardLang(long guardianId, String lang) {}
            List<GuardLang> candidates = db.sql("""
                            SELECT TOP (80) id,
                                   COALESCE(NULLIF(LOWER(LTRIM(RTRIM(preferred_language))), N''), N'en') AS lang
                            FROM dbo.guardians
                            WHERE email IS NOT NULL
                            ORDER BY id ASC
                            """)
                    .query((rs, n) -> new GuardLang(rs.getLong(1), normalizeLang(rs.getString(2))))
                    .list();

            record PrefRow(long guardianId, String channel, String lang, boolean balances) {}
            List<PrefRow> prefBatch = new ArrayList<>();
            int idx = 0;
            for (GuardLang gl : candidates) {
                if (existingPrefGuardians.size() + prefBatch.size() >= 60) {
                    break;
                }
                if (!existingPrefGuardians.add(gl.guardianId())) {
                    continue;
                }
                idx++;
                String channel = (idx % 5 == 0) ? "portal_only" : ((idx % 3 == 0) ? "email_and_sms" : "email");
                prefBatch.add(new PrefRow(gl.guardianId(), channel, gl.lang(), idx % 6 != 0));
            }
            if (!prefBatch.isEmpty()) {
                jt.batchUpdate("""
                        INSERT INTO dbo.family_digest_preferences (
                            guardian_id, student_id, enabled, delivery_channel, preferred_language,
                            include_grades, include_attendance, include_balances, updated_by_user_id
                        )
                        VALUES (?, NULL, 1, ?, ?, 1, 1, ?, ?)
                        """,
                        prefBatch,
                        BATCH_SIZE,
                        (ps, r) -> {
                            ps.setLong(1, r.guardianId());
                            ps.setString(2, r.channel());
                            ps.setString(3, r.lang());
                            ps.setBoolean(4, r.balances());
                            ps.setLong(5, ctx.adminUserId);
                        });
            }
        }

        // 9c. Seed dbo.family_digest_runs (4 completed weekly Friday digest runs across 30 families = 120 rows; append-only!).
        Integer runCount = db.sql("SELECT COUNT(*) FROM dbo.family_digest_runs")
                .query(Integer.class).single();
        if (runCount == null || runCount == 0) {
            record DigestTarget(long schoolId, long studentId, long guardianId, String email, String lang, String prefChannel) {}
            List<DigestTarget> targets = db.sql("""
                            SELECT TOP (30) s.school_id, s.id AS student_id, g.id AS guardian_id,
                                   COALESCE(g.email, CONCAT(N'guardian-', g.id, N'@family.test')) AS email,
                                   p.preferred_language, p.delivery_channel
                            FROM dbo.family_digest_preferences p
                            JOIN dbo.guardians g ON g.id = p.guardian_id
                            JOIN dbo.student_guardians sg ON sg.guardian_id = g.id AND sg.ended_at IS NULL
                            JOIN dbo.students s ON s.id = sg.student_id AND s.status = N'active'
                            WHERE p.enabled = 1 AND p.student_id IS NULL
                            ORDER BY p.id ASC, s.id ASC
                            """)
                    .query((rs, n) -> new DigestTarget(
                            rs.getLong("school_id"),
                            rs.getLong("student_id"),
                            rs.getLong("guardian_id"),
                            rs.getString("email"),
                            normalizeLang(rs.getString("preferred_language")),
                            rs.getString("delivery_channel")))
                    .list();

            // Compute last 4 completed Fridays (on or before today).
            LocalDate latestFriday = ctx.today.with(TemporalAdjusters.previousOrSame(DayOfWeek.FRIDAY));
            List<LocalDate> fridays = List.of(
                    latestFriday.minusWeeks(3),
                    latestFriday.minusWeeks(2),
                    latestFriday.minusWeeks(1),
                    latestFriday
            );

            record DigestRunRow(
                    LocalDate weekEnding, long schoolId, long studentId, long guardianId,
                    String lang, String channel, String recipientHash, String status,
                    String summaryJson, String providerMsgId, Timestamp createdAt) {}
            List<DigestRunRow> runsBatch = new ArrayList<>();
            Set<String> dedup = new HashSet<>();

            int runNum = 0;
            for (LocalDate friday : fridays) {
                runNum++;
                Timestamp runTs = utcTs(friday, 16, 5);
                int tIdx = 0;
                for (DigestTarget t : targets) {
                    tIdx++;
                    String channel = switch (t.prefChannel()) {
                        case "portal_only" -> "portal_only";
                        case "email_and_sms" -> (tIdx % 2 == 0) ? "sms" : "email";
                        default -> "email";
                    };
                    if (!dedup.add(friday + ":" + t.studentId() + ":" + t.guardianId() + ":" + channel)) {
                        continue;
                    }
                    String status = (tIdx == 28 && runNum == 2)
                            ? "suppressed_quiet_hours"
                            : ((tIdx == 29 && runNum == 3) ? "skipped_opted_out" : "sent");
                    int missing = (tIdx + runNum) % 4 == 0 ? 1 : 0;
                    int absences = (tIdx + runNum) % 7 == 0 ? 1 : 0;
                    boolean balanceDue = (tIdx % 5 == 0);
                    String summaryJson = "{\"missing_count\":" + missing
                            + ",\"absences_count\":" + absences
                            + ",\"has_balance_due\":" + balanceDue + "}";
                    String hash = sha256Hex(channel + ":" + t.email());
                    String providerId = "sent".equals(status)
                            ? String.format(Locale.ROOT, "dg-%s-%03d", friday, tIdx)
                            : null;
                    runsBatch.add(new DigestRunRow(
                            friday, t.schoolId(), t.studentId(), t.guardianId(),
                            t.lang(), channel, hash, status, summaryJson, providerId, runTs));
                }
            }

            if (!runsBatch.isEmpty()) {
                jt.batchUpdate("""
                        INSERT INTO dbo.family_digest_runs (
                            week_ending_date, school_id, student_id, guardian_id, language_code, channel,
                            recipient_hash_sha256, status, summary_counts_json, provider_message_id, created_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        runsBatch,
                        BATCH_SIZE,
                        (ps, r) -> {
                            ps.setDate(1, Date.valueOf(r.weekEnding()));
                            ps.setLong(2, r.schoolId());
                            ps.setLong(3, r.studentId());
                            ps.setLong(4, r.guardianId());
                            ps.setString(5, r.lang());
                            ps.setString(6, r.channel());
                            ps.setString(7, r.recipientHash());
                            ps.setString(8, r.status());
                            ps.setString(9, r.summaryJson());
                            if (r.providerMsgId() != null) {
                                ps.setString(10, r.providerMsgId());
                            } else {
                                ps.setNull(10, Types.NVARCHAR);
                            }
                            ps.setTimestamp(11, r.createdAt());
                        });
            }
        }
    }

    private static void insertFamilyMessage(
            JdbcClient db,
            long threadId,
            String senderRole,
            long senderUserId,
            String originalLang,
            String originalBody,
            String translatedLang,
            String translatedBody,
            String provider,
            String notifyStatus,
            Instant createdAt) {
        db.sql("""
                        INSERT INTO dbo.family_messages (
                            thread_id, sender_role, sender_user_id, original_language, original_body,
                            translated_language, translated_body, translation_provider, notify_status, created_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(threadId, senderRole, senderUserId, originalLang, originalBody,
                        nullableText(translatedLang), nullableText(translatedBody),
                        provider, notifyStatus, utcTs(createdAt))
                .update();
    }

    // ---- 10. Parent-Teacher Conferences (V086) -----------------------------------------------------

    private static void seedParentTeacherConferences(
            SeedContext ctx, JdbcClient db, JdbcTemplate jt) {

        Integer eventCount = db.sql("SELECT COUNT(*) FROM dbo.conference_events")
                .query(Integer.class).single();
        if (eventCount != null && eventCount > 0) {
            return;
        }

        // Event 1: Fall 2026 Family-Teacher Conferences (Alder Ridge High School)
        LocalDate fallStart = LocalDate.of(2026, 11, 12);
        LocalDate fallEnd = LocalDate.of(2026, 11, 13);
        Long fallEventId = db.sql("""
                        INSERT INTO dbo.conference_events (
                            school_id, school_year_id, term_id, title, description,
                            starts_on, ends_on, booking_opens_at, booking_closes_at,
                            default_slot_minutes, min_sibling_buffer_minutes, allow_virtual,
                            reminder_hours_before, status, created_by_user_id
                        )
                        VALUES (
                            ?, ?, ?, N'Fall 2026 Family-Teacher Conferences',
                            N'Semester 1 family conferences with subject teachers and counselors. In-person and video options with free language interpreter scheduling.',
                            ?, ?, ?, ?, 15, 10, 1, 24, N'open', ?
                        );
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(ctx.highSchoolId, ctx.schoolYearId, nullableBigint(ctx.s1TermId),
                        Date.valueOf(fallStart), Date.valueOf(fallEnd),
                        utcTs(LocalDate.of(2026, 10, 26), 8, 0),
                        utcTs(LocalDate.of(2026, 11, 11), 20, 0),
                        ctx.schoolAdminUserId)
                .query(Long.class)
                .single();

        // Event 2: Spring 2027 Student-Led Conferences (Cedar Creek Elementary)
        LocalDate springStart = LocalDate.of(2027, 3, 18);
        LocalDate springEnd = LocalDate.of(2027, 3, 19);
        Long springEventId = db.sql("""
                        INSERT INTO dbo.conference_events (
                            school_id, school_year_id, term_id, title, description,
                            starts_on, ends_on, booking_opens_at, booking_closes_at,
                            default_slot_minutes, min_sibling_buffer_minutes, allow_virtual,
                            reminder_hours_before, status, created_by_user_id
                        )
                        VALUES (
                            ?, ?, ?, N'Spring 2027 Student-Led Conferences',
                            N'K-5 student-led portfolio conferences highlighting literacy, math standards, and spring learning goals.',
                            ?, ?, ?, ?, 15, 15, 1, 24, N'open', ?
                        );
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(ctx.elemSchoolId, ctx.schoolYearId, nullableBigint(ctx.s2TermId),
                        Date.valueOf(springStart), Date.valueOf(springEnd),
                        utcTs(LocalDate.of(2027, 2, 22), 8, 0),
                        utcTs(LocalDate.of(2027, 3, 17), 20, 0),
                        ctx.schoolAdminUserId)
                .query(Long.class)
                .single();

        // Collect HS teachers (up to 8) and Elementary teachers (up to 5).
        List<Long> hsTeachers = resolveTeachersByEmails(ctx,
                "showcase.t01@a.test", "showcase.t02@a.test", "showcase.t03@a.test", "showcase.t04@a.test",
                "showcase.t05@a.test", "showcase.t06@a.test", "showcase.t07@a.test", "teacher.a@a.test");
        List<Long> elemTeachers = resolveTeachersByEmails(ctx,
                "showcase.t08@a.test", "showcase.t09@a.test", "showcase.t10@a.test",
                "showcase.t11@a.test", "showcase.t12@a.test");

        String[] hsRooms = {"Room 201", "Room 205", "Room 110", "Room 114", "Lab 302", "Room 218", "Room 122", "Room 204"};
        String[] elemRooms = {"Room 101", "Room 103", "Room 104", "Room 106", "Room 107"};

        // Build 80 conference_teacher_slots: 45 for Fall (HS) + 35 for Spring (Elementary).
        record SlotSpec(
                long eventId, long schoolId, long teacherId, LocalDate slotDate,
                Timestamp startsAt, Timestamp endsAt, String location,
                String meetingMode, String virtualUrl, String status) {}
        List<SlotSpec> slotSpecs = new ArrayList<>(80);

        // 45 HS slots across up to 8 teachers (5-6 slots each across 2 conference evenings).
        int hsSlotTarget = 45;
        for (int s = 0; s < hsSlotTarget; s++) {
            int tIdx = s % hsTeachers.size();
            int perTeacherSeq = s / hsTeachers.size();
            LocalDate date = (perTeacherSeq % 2 == 0) ? fallStart : fallEnd;
            int slotIdxOnDay = perTeacherSeq / 2;
            Instant startInst = ZonedDateTime.of(date, LocalTime.of(16, 0), DISTRICT_ZONE)
                    .toInstant().plus(slotIdxOnDay * 20L, ChronoUnit.MINUTES);
            Timestamp startTs = utcTs(startInst);
            Timestamp endTs = utcTs(startInst.plus(15, ChronoUnit.MINUTES));
            String mode = (s % 4 == 0) ? "virtual" : ((s % 5 == 0) ? "hybrid" : "in_person");
            String url = "in_person".equals(mode)
                    ? null
                    : String.format(Locale.ROOT, "https://meet.district-a.edu/conferences/fall-2026/t%02d-s%02d", tIdx + 1, s + 1);
            String status = (s == 43 || s == 44) ? "blocked" : "open";
            slotSpecs.add(new SlotSpec(
                    fallEventId, ctx.highSchoolId, hsTeachers.get(tIdx), date,
                    startTs, endTs, hsRooms[tIdx % hsRooms.length], mode, url, status));
        }

        // 35 Elementary slots across 5 teachers (7 slots each across 2 conference days).
        int elemSlotTarget = 35;
        for (int s = 0; s < elemSlotTarget; s++) {
            int tIdx = s % elemTeachers.size();
            int perTeacherSeq = s / elemTeachers.size();
            LocalDate date = (perTeacherSeq % 2 == 0) ? springStart : springEnd;
            int slotIdxOnDay = perTeacherSeq / 2;
            Instant startInst = ZonedDateTime.of(date, LocalTime.of(15, 30), DISTRICT_ZONE)
                    .toInstant().plus(slotIdxOnDay * 20L, ChronoUnit.MINUTES);
            Timestamp startTs = utcTs(startInst);
            Timestamp endTs = utcTs(startInst.plus(15, ChronoUnit.MINUTES));
            String mode = (s % 3 == 0) ? "virtual" : "in_person";
            String url = "in_person".equals(mode)
                    ? null
                    : String.format(Locale.ROOT, "https://meet.district-a.edu/conferences/spring-2027/e%02d-s%02d", tIdx + 1, s + 1);
            String status = (s == 34) ? "blocked" : "open";
            slotSpecs.add(new SlotSpec(
                    springEventId, ctx.elemSchoolId, elemTeachers.get(tIdx), date,
                    startTs, endTs, elemRooms[tIdx % elemRooms.length], mode, url, status));
        }

        jt.batchUpdate("""
                INSERT INTO dbo.conference_teacher_slots (
                    event_id, school_id, teacher_user_id, slot_date, starts_at, ends_at,
                    location_label, meeting_mode, virtual_meeting_url, status
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                slotSpecs,
                BATCH_SIZE,
                (ps, r) -> {
                    ps.setLong(1, r.eventId());
                    ps.setLong(2, r.schoolId());
                    ps.setLong(3, r.teacherId());
                    ps.setDate(4, Date.valueOf(r.slotDate()));
                    ps.setTimestamp(5, r.startsAt());
                    ps.setTimestamp(6, r.endsAt());
                    ps.setString(7, r.location());
                    ps.setString(8, r.meetingMode());
                    if (r.virtualUrl() != null) {
                        ps.setString(9, r.virtualUrl());
                    } else {
                        ps.setNull(9, Types.NVARCHAR);
                    }
                    ps.setString(10, r.status());
                });

        // Reload open slots for both events to create 45 guardian bookings (25 Fall HS + 20 Spring Elementary),
        // including 8 requesting Spanish/Arabic/Bengali interpreters!
        record OpenSlot(long id, long eventId, long schoolId, String meetingMode, String virtualUrl, Timestamp startsAt) {}
        List<OpenSlot> fallSlots = db.sql("""
                        SELECT id, event_id, school_id, meeting_mode, virtual_meeting_url, starts_at
                        FROM dbo.conference_teacher_slots
                        WHERE event_id = ? AND status = N'open'
                        ORDER BY id ASC
                        """)
                .param(fallEventId)
                .query((rs, n) -> new OpenSlot(
                        rs.getLong("id"), rs.getLong("event_id"), rs.getLong("school_id"),
                        rs.getString("meeting_mode"), rs.getString("virtual_meeting_url"), rs.getTimestamp("starts_at")))
                .list();

        List<OpenSlot> springSlots = db.sql("""
                        SELECT id, event_id, school_id, meeting_mode, virtual_meeting_url, starts_at
                        FROM dbo.conference_teacher_slots
                        WHERE event_id = ? AND status = N'open'
                        ORDER BY id ASC
                        """)
                .param(springEventId)
                .query((rs, n) -> new OpenSlot(
                        rs.getLong("id"), rs.getLong("event_id"), rs.getLong("school_id"),
                        rs.getString("meeting_mode"), rs.getString("virtual_meeting_url"), rs.getTimestamp("starts_at")))
                .list();

        List<ConfFamilyTarget> hsFamilies = loadConferenceFamilies(db, ctx.highSchoolId, 30);
        List<ConfFamilyTarget> elemFamilies = loadConferenceFamilies(db, ctx.elemSchoolId, 25);

        record BookingRow(
                long eventId, long slotId, long studentId, long guardianId, Long bookedByUserId,
                String meetingMode, String virtualUrl, boolean interpNeeded, String interpLang,
                String interpStatus, String interpAssignedTo, String checkinStatus, Timestamp checkedInAt,
                String guardianNotes) {}
        List<BookingRow> bookings = new ArrayList<>(45);

        String[] interpLanguages = {"Spanish", "Arabic", "Bengali", "Spanish", "Arabic", "Spanish", "Bengali", "Arabic"};
        String[] interpNames = {
            "Elena Fuentes (District Bilingual Liaison)",
            "Nadia Haddad (Arabic Family Interpreter)",
            "Tahmina Rahman (Bengali Language Specialist)"
        };
        String[] notesPool = {
            "Would like to review Q1 progress and homework routines.",
            "Interested in honors course recommendations for next semester.",
            "Looking forward to seeing student writing samples and portfolio work.",
            "Please share reading fluency goals for winter term.",
            "Questions about math study resources and extra help hours."
        };

        int interpCounter = 0;

        // 25 Fall HS bookings (first 4 request interpreters)
        int fallCount = Math.min(25, Math.min(fallSlots.size(), hsFamilies.size()));
        for (int i = 0; i < fallCount; i++) {
            OpenSlot sl = fallSlots.get(i);
            ConfFamilyTarget fam = hsFamilies.get(i);
            String mode = "virtual".equals(sl.meetingMode()) ? "virtual"
                    : ("hybrid".equals(sl.meetingMode()) && i % 2 == 0 ? "virtual" : "in_person");
            String url = "virtual".equals(mode)
                    ? (sl.virtualUrl() != null ? sl.virtualUrl() : "https://meet.district-a.edu/conferences/fall-2026/room-" + sl.id())
                    : null;

            boolean needInterp = i < 4;
            String iLang = null;
            String iStatus = "not_needed";
            String iAssigned = null;
            if (needInterp) {
                iLang = interpLanguages[interpCounter % interpLanguages.length];
                iStatus = (interpCounter % 3 == 0) ? "confirmed" : ((interpCounter % 3 == 1) ? "assigned" : "requested");
                if (!"requested".equals(iStatus)) {
                    iAssigned = "Spanish".equals(iLang) ? interpNames[0]
                            : ("Arabic".equals(iLang) ? interpNames[1] : interpNames[2]);
                }
                interpCounter++;
            }

            String checkinStatus = (i < 16) ? "completed" : ((i < 20) ? "checked_in" : ((i == 20) ? "no_show" : "pending"));
            Timestamp checkedInAt = ("completed".equals(checkinStatus) || "checked_in".equals(checkinStatus))
                    ? sl.startsAt()
                    : null;

            bookings.add(new BookingRow(
                    sl.eventId(), sl.id(), fam.studentId(), fam.guardianId(),
                    fam.guardianUserId() != null ? fam.guardianUserId() : ctx.schoolAdminUserId,
                    mode, url, needInterp, iLang, iStatus, iAssigned,
                    checkinStatus, checkedInAt, notesPool[i % notesPool.length]));
        }

        // 20 Spring Elementary bookings (first 4 request interpreters -> 8 total interpreter bookings!)
        int springCount = Math.min(20, Math.min(springSlots.size(), elemFamilies.size()));
        for (int i = 0; i < springCount; i++) {
            OpenSlot sl = springSlots.get(i);
            ConfFamilyTarget fam = elemFamilies.get(i);
            String mode = "virtual".equals(sl.meetingMode()) ? "virtual" : "in_person";
            String url = "virtual".equals(mode)
                    ? (sl.virtualUrl() != null ? sl.virtualUrl() : "https://meet.district-a.edu/conferences/spring-2027/room-" + sl.id())
                    : null;

            boolean needInterp = i < 4;
            String iLang = null;
            String iStatus = "not_needed";
            String iAssigned = null;
            if (needInterp) {
                iLang = interpLanguages[interpCounter % interpLanguages.length];
                iStatus = (interpCounter % 3 == 0) ? "confirmed" : ((interpCounter % 3 == 1) ? "assigned" : "requested");
                if (!"requested".equals(iStatus)) {
                    iAssigned = "Spanish".equals(iLang) ? interpNames[0]
                            : ("Arabic".equals(iLang) ? interpNames[1] : interpNames[2]);
                }
                interpCounter++;
            }

            bookings.add(new BookingRow(
                    sl.eventId(), sl.id(), fam.studentId(), fam.guardianId(),
                    fam.guardianUserId() != null ? fam.guardianUserId() : ctx.schoolAdminUserId,
                    mode, url, needInterp, iLang, iStatus, iAssigned,
                    "pending", null, notesPool[(i + 2) % notesPool.length]));
        }

        if (!bookings.isEmpty()) {
            jt.batchUpdate("""
                    INSERT INTO dbo.conference_bookings (
                        event_id, slot_id, student_id, guardian_id, booked_by_user_id,
                        meeting_mode, virtual_meeting_url, interpreter_needed, interpreter_language,
                        interpreter_status, interpreter_assigned_to, checkin_status, checked_in_at,
                        guardian_notes, status
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'confirmed')
                    """,
                    bookings,
                    BATCH_SIZE,
                    (ps, b) -> {
                        ps.setLong(1, b.eventId());
                        ps.setLong(2, b.slotId());
                        ps.setLong(3, b.studentId());
                        ps.setLong(4, b.guardianId());
                        if (b.bookedByUserId() != null) {
                            ps.setLong(5, b.bookedByUserId());
                        } else {
                            ps.setNull(5, Types.BIGINT);
                        }
                        ps.setString(6, b.meetingMode());
                        if (b.virtualUrl() != null) {
                            ps.setString(7, b.virtualUrl());
                        } else {
                            ps.setNull(7, Types.NVARCHAR);
                        }
                        ps.setBoolean(8, b.interpNeeded());
                        if (b.interpLang() != null) {
                            ps.setString(9, b.interpLang());
                        } else {
                            ps.setNull(9, Types.NVARCHAR);
                        }
                        ps.setString(10, b.interpStatus());
                        if (b.interpAssignedTo() != null) {
                            ps.setString(11, b.interpAssignedTo());
                        } else {
                            ps.setNull(11, Types.NVARCHAR);
                        }
                        ps.setString(12, b.checkinStatus());
                        if (b.checkedInAt() != null) {
                            ps.setTimestamp(13, b.checkedInAt());
                        } else {
                            ps.setNull(13, Types.TIMESTAMP);
                        }
                        ps.setString(14, b.guardianNotes());
                    });
        }
    }

    // ---- Helper Methods ----------------------------------------------------------------------------

    private static List<Long> resolveTeachersByEmails(SeedContext ctx, String... emails) {
        List<Long> ids = new ArrayList<>();
        for (String email : emails) {
            Long id = ctx.userIdByEmail.get(email.toLowerCase(Locale.ROOT));
            if (id != null && !ids.contains(id)) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            ids.add(ctx.defaultTeacherUserId);
        }
        return ids;
    }

    private record ConfFamilyTarget(long studentId, long guardianId, Long guardianUserId, String lang) {}

    private static List<ConfFamilyTarget> loadConferenceFamilies(JdbcClient db, long schoolId, int limit) {
        List<ConfFamilyTarget> raw = db.sql("""
                        SELECT TOP (120) s.id AS student_id, g.id AS guardian_id, g.user_id,
                               COALESCE(NULLIF(LOWER(LTRIM(RTRIM(g.preferred_language))), N''), N'en') AS lang
                        FROM dbo.students s
                        JOIN dbo.student_guardians sg ON sg.student_id = s.id AND sg.ended_at IS NULL
                        JOIN dbo.guardians g ON g.id = sg.guardian_id
                        WHERE s.school_id = ? AND s.status = N'active'
                        ORDER BY CASE WHEN COALESCE(g.preferred_language, N'en') <> N'en' THEN 0 ELSE 1 END,
                                 s.id ASC, sg.emergency_priority ASC
                        """)
                .param(schoolId)
                .query((rs, n) -> {
                    long uid = rs.getLong("user_id");
                    Long userId = rs.wasNull() ? null : uid;
                    return new ConfFamilyTarget(
                            rs.getLong("student_id"),
                            rs.getLong("guardian_id"),
                            userId,
                            normalizeLang(rs.getString("lang")));
                })
                .list();

        List<ConfFamilyTarget> deduped = new ArrayList<>(limit);
        Set<Long> seenStudents = new HashSet<>();
        for (ConfFamilyTarget t : raw) {
            if (seenStudents.add(t.studentId())) {
                deduped.add(t);
                if (deduped.size() >= limit) {
                    break;
                }
            }
        }
        return deduped;
    }

    private static Long schoolId(JdbcClient db, String name) {
        return db.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ? ORDER BY id ASC")
                .param(name)
                .query(Long.class)
                .optional()
                .orElse(null);
    }

    private static Integer cohortYearForGrade(String grade) {
        return switch (grade) {
            case "09" -> 2030;
            case "10" -> 2029;
            case "11" -> 2028;
            case "12" -> 2027;
            default -> null;
        };
    }

    private static LocalDate birthDateForGrade(String grade, Random rng) {
        int baseYear = switch (grade) {
            case "K" -> 2021;
            case "01" -> 2020;
            case "02" -> 2019;
            case "03" -> 2018;
            case "04" -> 2017;
            case "05" -> 2016;
            case "09" -> 2012;
            case "10" -> 2011;
            case "11" -> 2010;
            case "12" -> 2009;
            default -> 2014;
        };
        int month = 1 + rng.nextInt(12);
        int day = 1 + rng.nextInt(28);
        return LocalDate.of(baseYear, month, day);
    }

    private static String normalizeLang(String raw) {
        if (raw == null) {
            return "en";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "es", "spanish" -> "es";
            case "ar", "arabic" -> "ar";
            case "bn", "bengali" -> "bn";
            default -> "en";
        };
    }

    private static List<Long> slice(List<Long> src, int start, int count) {
        if (src.isEmpty() || start >= src.size()) {
            return List.of();
        }
        int end = Math.min(src.size(), start + count);
        return src.subList(start, end);
    }

    private static List<Long> sliceStride(List<Long> src, int offset, int stride, int count) {
        List<Long> out = new ArrayList<>(count);
        for (int i = offset; i < src.size() && out.size() < count; i += stride) {
            out.add(src.get(i));
        }
        return out;
    }

    private static Timestamp utcTs(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC));
    }

    private static Timestamp utcTs(LocalDate date, int localHour, int localMinute) {
        Instant inst = ZonedDateTime.of(date, LocalTime.of(localHour, localMinute), DISTRICT_ZONE).toInstant();
        return utcTs(inst);
    }

    private static Object nullableBigint(Long val) {
        return val == null ? new SqlParameterValue(Types.BIGINT, null) : val;
    }

    private static Object nullableText(String val) {
        return val == null ? new SqlParameterValue(Types.NVARCHAR, null) : val;
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
