package org.hydrogen;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Builds the two-district world the language-agnostic conformance suite runs against, on a SQL Server
 * that has nothing of ours on it yet (or has this world from an earlier run).
 *
 * <p>{@link #seed()} creates the {@code hydrogen_control}, {@code hydrogen_ops}, {@code district_a} and
 * {@code district_b} databases when missing, migrates all four, registers both districts and their hosts
 * in the control database, seeds schools, current school year, users with role assignments, and students
 * with open enrollments (giving each district a distinct student with id 1). When {@code seedCount > 0},
 * it also batch-seeds District A up to {@code seedCount} students for latency benchmarks.
 *
 * <p>It is only ever created by {@link ConformanceConfig}, which is only active under the
 * {@code conformance} profile. Its passwords are the SQL Server login's, so nothing here is for production.
 */
final class DevSeedRunner implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DevSeedRunner.class);

    static final String CONTROL_DB = "hydrogen_control";
    static final String OPS_DB = "hydrogen_ops";

    private static final Pattern DB_PREFIX_PATTERN = Pattern.compile("[a-z0-9_]{0,24}");
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final String CURRENT_YEAR_NAME = "2026-27";
    private static final LocalDate YEAR_START = LocalDate.of(2026, 8, 25);
    private static final LocalDate YEAR_END = LocalDate.of(2027, 6, 12);

    /** One seeded district: its registry row, its database, schools, users and students. */
    record SeedDistrict(
            String slug,
            String displayName,
            String hostname,
            String database,
            List<String> schools,
            List<SeedUser> users,
            List<SeedStudent> students) {}

    record SeedUser(String email, String displayName, String roleKey, String schoolName) {}

    record SeedStudent(
            String sisId, String uic, String firstName, String lastName, String grade,
            LocalDate birthDate, String schoolName) {}

    static final List<SeedDistrict> DISTRICTS = List.of(
            new SeedDistrict(
                    "district-a",
                    "District A",
                    "district-a.localtest.me",
                    "district_a",
                    List.of("Alder Ridge High School", "Cedar Creek Elementary", "Lakeview Career Center"),
                    List.of(
                            new SeedUser("admin@a.test", "Dana Admin", "district_admin", null),
                            new SeedUser("registrar.a@a.test", "Riley Registrar", "registrar", "Alder Ridge High School"),
                            new SeedUser("schooladmin.a@a.test", "Sam SchoolAdmin", "school_admin", "Alder Ridge High School"),
                            new SeedUser("staff.a@a.test", "Taylor Staff", null, null),
                            new SeedUser("clerk.a@a.test", "Casey Clerk", "attendance_clerk", "Alder Ridge High School"),
                            new SeedUser("teacher.a@a.test", "Morgan Teacher", "teacher", "Alder Ridge High School"),
                            new SeedUser("host.registrar@a.test", "Jordan HostRegistrar", "registrar", "Lakeview Career Center"),
                            new SeedUser("host.teacher@a.test", "Alex HostTeacher", "teacher", "Lakeview Career Center"),
                            // Added with the M3 to M5 demo data. Keep it last so the earlier users' ids never move.
                            new SeedUser("sped@a.test", "Casey SpEdDirector", "sped_director", null),
                            new SeedUser("nurse.a@a.test", "Nadia Nurse", "school_nurse", null),
                            new SeedUser("transport@a.test", "Sam TransportCoord", "transportation_coordinator", null),
                            new SeedUser("driver@a.test", "Pat BusDriver", "bus_driver", null),
                            new SeedUser("parent.a@a.test", "Elena Hernandez", null, null),
                            new SeedUser("student.a@a.test", "Maya Hernandez", null, null),
                            // Wave 9 rich demo personas (append only so existing user IDs never shift).
                            new SeedUser("cafeteria@a.test", "Jamie Rivera", "food_service_director", null),
                            new SeedUser("bookkeeper@a.test", "Morgan Brooks", "bookkeeper", null),
                            new SeedUser("counselor@a.test", "Jordan Ellis", "counselor", null),
                            new SeedUser("it@a.test", "Alex Rivera", "it_technician", null),
                            // Wave 13B Special Programs Suite demo personas (append only so existing user IDs never shift).
                            new SeedUser("slp@a.test", "Sasha SLP", "related_service_provider", "Alder Ridge High School"),
                            new SeedUser("liaison@a.test", "Taylor StabilityLiaison", "student_stability_liaison", null)),
                    List.of(
                            new SeedStudent("A-1001", "9940281741", "Maya", "Hernandez", "11",
                                    LocalDate.of(2010, 3, 14), "Alder Ridge High School"),
                            new SeedStudent("A-1002", null, "Noor", "Plainwell", "10",
                                    LocalDate.of(2011, 5, 22), "Alder Ridge High School"),
                            new SeedStudent("A-1003", "9940281743", "Liam", "Brooks", "05",
                                    LocalDate.of(2015, 6, 21), "Cedar Creek Elementary"))),
            new SeedDistrict(
                    "district-b",
                    "District B",
                    "district-b.localtest.me",
                    "district_b",
                    List.of("Birchwood Middle School"),
                    List.of(
                            new SeedUser("admin@b.test", "Devon Admin", "district_admin", null),
                            new SeedUser("clerk.b@b.test", "Blake Clerk", "attendance_clerk", "Birchwood Middle School"),
                            new SeedUser("teacher.b@b.test", "Bailey Teacher", "teacher", "Birchwood Middle School")),
                    List.of(
                            new SeedStudent("B-2001", "1234567890", "Devon", "Patel", "07",
                                    LocalDate.of(2014, 1, 19), "Birchwood Middle School"),
                            new SeedStudent("B-2002", null, "Ingrid", "Solheim", "08",
                                    LocalDate.of(2013, 8, 3), "Birchwood Middle School"))));

    private static final String[] BENCH_FIRST_NAMES = {
        "Aiden", "Amara", "Aria", "Ben", "Camila", "Caleb", "Chloe", "Clara", "Daniel", "Elena",
        "Eli", "Emma", "Ethan", "Eva", "Gabriel", "Grace", "Hannah", "Harper", "Henry", "Isaac",
        "Isla", "Jack", "Jonas", "Julia", "Kai", "Layla", "Leo", "Lucas", "Mateo", "Mia",
        "Milo", "Nadia", "Noah", "Nora", "Oliver", "Owen", "Priya", "Ruby", "Samuel", "Zoe"
    };

    private static final String[] BENCH_LAST_NAMES = {
        "Abbott", "Alvarez", "Anderson", "Baird", "Baker", "Bennett", "Caldwell", "Campbell", "Carter", "Chavez",
        "Chen", "Clark", "Collins", "Cruz", "Davis", "Diaz", "Edwards", "Ellis", "Flores", "Foster",
        "Garcia", "Gomez", "Grant", "Green", "Hall", "Harris", "Hayes", "Henderson", "Hill", "Howard",
        "Hughes", "Jackson", "James", "Jenkins", "Kim", "King", "Lee", "Lewis", "Lopez", "Martin",
        "Miller", "Mitchell", "Moore", "Morales", "Morgan", "Murphy", "Nelson", "Nguyen", "Ortiz", "Parker"
    };

    private static final String[] HIGH_GRADES = {"09", "10", "11", "12"};
    private static final String[] ELEM_GRADES = {"K", "01", "02", "03", "04", "05"};

    private static final int CONNECT_ATTEMPTS = 30;
    private static final long CONNECT_RETRY_MILLIS = 2_000;
    private static final int BATCH_CHUNK_SIZE = 200;

    private final String serverUrl;
    private final String username;
    private final String password;
    private final int seedCount;
    private final String dbPrefix;
    private final boolean richShowcase;
    private HikariDataSource controlPool;
    private HikariDataSource opsPool;

    DevSeedRunner(String serverUrl, String username, String password) {
        this(serverUrl, username, password, 0, "", false);
    }

    DevSeedRunner(String serverUrl, String username, String password, int seedCount) {
        this(serverUrl, username, password, seedCount, "", false);
    }

    DevSeedRunner(String serverUrl, String username, String password, int seedCount, String dbPrefix) {
        this(serverUrl, username, password, seedCount, dbPrefix, false);
    }

    /**
     * @param serverUrl a SQL Server JDBC URL that names no database, such as
     *     {@code jdbc:sqlserver://localhost:1433;encrypt=true;trustServerCertificate=true}
     * @param seedCount optional total student target in District A for latency benchmarking (0 disables bulk seed)
     * @param dbPrefix optional database-name prefix ({@code [a-z0-9_]{0,24}}) for isolated test runs
     * @param richShowcase when true, populates District A with ~100 students, extra staff, and full-district daily ops
     */
    DevSeedRunner(
            String serverUrl,
            String username,
            String password,
            int seedCount,
            String dbPrefix,
            boolean richShowcase) {
        this.serverUrl = Objects.requireNonNull(serverUrl, "serverUrl");
        this.username = Objects.requireNonNull(username, "username");
        this.password = Objects.requireNonNull(password, "password");
        this.seedCount = Math.max(0, seedCount);
        String prefix = dbPrefix == null ? "" : dbPrefix.trim();
        if (!DB_PREFIX_PATTERN.matcher(prefix).matches()) {
            throw new IllegalArgumentException("dbPrefix must match [a-z0-9_]{0,24}, was: " + prefix);
        }
        this.dbPrefix = prefix;
        this.richShowcase = richShowcase;
    }

    private String dbName(String base) {
        return dbPrefix + base;
    }

    void seed() {
        awaitServer();
        for (String database : databaseNames()) {
            createDatabaseIfMissing(database);
        }

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateControl(plain(dbName(CONTROL_DB)));
        migrator.migrateOps(plain(dbName(OPS_DB)));
        migrator.migrateAllDistricts(districtDescriptors(), DISTRICTS.size());

        for (SeedDistrict district : DISTRICTS) {
            registerInControlDatabase(district);
            seedDistrict(district);
            seedM2DistrictData(district);
            seedM3ToM5DistrictData(district);
            seedHealthPhase1DistrictData(district);
            if ("district-a".equals(district.slug())) {
                try (HikariDataSource pooledDistrictDs = pool("seed-" + district.slug(), dbName(district.database()), 4)) {
                    RichModuleDemoSeeder.seed(pooledDistrictDs);
                    if (richShowcase) {
                        org.hydrogen.showcase.ShowcaseCoreAcademicsSeeder.seed(pooledDistrictDs);
                        org.hydrogen.showcase.ShowcaseOperationsSeeder.seed(pooledDistrictDs);
                        org.hydrogen.showcase.ShowcaseModernFeaturesSeeder.seed(pooledDistrictDs);
                    }
                }
            }
            if ("district-a".equals(district.slug()) && seedCount > district.students().size()) {
                seedBenchmarkStudents(district, seedCount);
            }
        }
        log.info("Conformance seed ready: {} districts, control and ops databases migrated", DISTRICTS.size());
    }

    /** A pool on {@code hydrogen_control}; owned by this runner and closed with it. */
    synchronized HikariDataSource controlPool() {
        if (controlPool == null) {
            controlPool = pool("hydrogen-control", dbName(CONTROL_DB), 2);
        }
        return controlPool;
    }

    /** A pool on {@code hydrogen_ops}; owned by this runner and closed with it. */
    synchronized HikariDataSource opsPool() {
        if (opsPool == null) {
            opsPool = pool("hydrogen-ops", dbName(OPS_DB), 10);
        }
        return opsPool;
    }

    @Override
    public synchronized void close() {
        if (controlPool != null) {
            controlPool.close();
            controlPool = null;
        }
        if (opsPool != null) {
            opsPool.close();
            opsPool = null;
        }
    }

    // ---- databases and migrations -----------------------------------------------------------------

    private List<String> databaseNames() {
        return java.util.stream.Stream.concat(
                        java.util.stream.Stream.of(dbName(CONTROL_DB), dbName(OPS_DB)),
                        DISTRICTS.stream().map(d -> dbName(d.database())))
                .toList();
    }

    private String urlFor(String database) {
        return serverUrl + (serverUrl.endsWith(";") ? "" : ";") + "databaseName=" + database;
    }

    private DriverManagerDataSource plain(String database) {
        return new DriverManagerDataSource(urlFor(database), username, password);
    }

    private HikariDataSource pool(String name, String database, int maxSize) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(name);
        config.setJdbcUrl(urlFor(database));
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(maxSize);
        config.setMinimumIdle(1);
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    /** SQL Server in a container takes a while to accept logins; wait for it rather than fail the boot. */
    private void awaitServer() {
        SQLException last = null;
        for (int attempt = 1; attempt <= CONNECT_ATTEMPTS; attempt++) {
            try (Connection ignored = DriverManager.getConnection(serverUrl, username, password)) {
                return;
            } catch (SQLException e) {
                last = e;
                log.info("Waiting for SQL Server ({}/{}): {}", attempt, CONNECT_ATTEMPTS, e.getMessage());
                try {
                    Thread.sleep(CONNECT_RETRY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting for SQL Server", interrupted);
                }
            }
        }
        throw new IllegalStateException("SQL Server did not accept a login at " + serverUrl, last);
    }

    private void createDatabaseIfMissing(String database) {
        // Names come from the constants above, never from input, so they are safe to put in the statement.
        try (Connection connection = DriverManager.getConnection(serverUrl, username, password);
                Statement statement = connection.createStatement()) {
            statement.execute("IF DB_ID(N'" + database + "') IS NULL CREATE DATABASE [" + database + "]");
        } catch (SQLException e) {
            throw new IllegalStateException("Could not create database " + database, e);
        }
    }

    private List<TenantDescriptor> districtDescriptors() {
        return DISTRICTS.stream().map(this::descriptorOf).toList();
    }

    private TenantDescriptor descriptorOf(SeedDistrict district) {
        return new TenantDescriptor(district.slug(), district.displayName(), Set.of(district.hostname()),
                urlFor(dbName(district.database())), null, username, password, null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    // ---- rows ---------------------------------------------------------------------------------------

    private void registerInControlDatabase(SeedDistrict district) {
        JdbcClient control = JdbcClient.create(plain(dbName(CONTROL_DB)));
        String jdbcUrl = urlFor(dbName(district.database()));
        int updated = control.sql("""
                        UPDATE dbo.districts
                           SET display_name = ?, jdbc_url = ?, username = ?, password = ?, status = N'active',
                               updated_at = SYSUTCDATETIME()
                         WHERE slug = ?
                        """)
                .params(district.displayName(), jdbcUrl, username, password, district.slug())
                .update();
        if (updated == 0) {
            control.sql("INSERT INTO dbo.districts (slug, display_name, jdbc_url, username, password) "
                            + "VALUES (?, ?, ?, ?, ?)")
                    .params(district.slug(), district.displayName(), jdbcUrl, username, password)
                    .update();
        }
        control.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.district_hostnames WHERE hostname = ?)
                            INSERT INTO dbo.district_hostnames (hostname, district_id)
                            SELECT ?, id FROM dbo.districts WHERE slug = ?
                        """)
                .params(district.hostname(), district.hostname(), district.slug())
                .update();
    }

    /** District row, current school year, schools, users + roles, then students + enrollments. */
    private void seedDistrict(SeedDistrict district) {
        JdbcClient db = JdbcClient.create(plain(dbName(district.database())));
        db.sql("IF NOT EXISTS (SELECT 1 FROM dbo.districts WHERE slug = ?) "
                        + "INSERT INTO dbo.districts (slug, name) VALUES (?, ?)")
                .params(district.slug(), district.slug(), district.displayName())
                .update();
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.school_years WHERE is_current = 1)
                            INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                            VALUES (?, ?, ?, 1)
                        """)
                .params(CURRENT_YEAR_NAME, YEAR_START, YEAR_END)
                .update();
        for (String schoolName : district.schools()) {
            db.sql("IF NOT EXISTS (SELECT 1 FROM dbo.schools WHERE name = ?) "
                            + "INSERT INTO dbo.schools (district_id, name) "
                            + "SELECT id, ? FROM dbo.districts WHERE slug = ?")
                    .params(schoolName, schoolName, district.slug())
                    .update();
        }
        for (SeedUser user : district.users()) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.users WHERE email = ?)
                                INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active')
                            """)
                    .params(user.email(), user.email(), user.displayName())
                    .update();
            if (user.roleKey() != null) {
                if (user.schoolName() == null) {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.user_role_assignments a
                                        JOIN dbo.users u ON u.id = a.user_id
                                        JOIN dbo.roles r ON r.id = a.role_id
                                        WHERE u.email = ? AND r.role_key = ? AND a.school_id IS NULL AND a.active = 1
                                    )
                                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                                        SELECT u.id, r.id, NULL
                                        FROM dbo.users u, dbo.roles r
                                        WHERE u.email = ? AND r.role_key = ?
                                    """)
                            .params(user.email(), user.roleKey(), user.email(), user.roleKey())
                            .update();
                } else {
                    db.sql("""
                                    IF NOT EXISTS (
                                        SELECT 1 FROM dbo.user_role_assignments a
                                        JOIN dbo.users u ON u.id = a.user_id
                                        JOIN dbo.roles r ON r.id = a.role_id
                                        JOIN dbo.schools s ON s.id = a.school_id
                                        WHERE u.email = ? AND r.role_key = ? AND s.name = ? AND a.active = 1
                                    )
                                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                                        SELECT u.id, r.id, s.id
                                        FROM dbo.users u, dbo.roles r, dbo.schools s
                                        WHERE u.email = ? AND r.role_key = ? AND s.name = ?
                                    """)
                            .params(user.email(), user.roleKey(), user.schoolName(),
                                    user.email(), user.roleKey(), user.schoolName())
                            .update();
                }
            }
        }
        for (SeedStudent student : district.students()) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.students WHERE sis_id = ?)
                                INSERT INTO dbo.students
                                    (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status)
                                SELECT id, ?, ?, ?, ?, ?, ?, ?, N'active' FROM dbo.schools WHERE name = ?
                            """)
                    .params(student.sisId(), student.sisId(), student.uic(), student.uic(),
                            student.firstName(), student.lastName(), student.birthDate(), student.grade(),
                            student.schoolName())
                    .update();
            // Backfill state_student_id and birth_date if an earlier conformance DB already had the row.
            if (student.uic() != null) {
                db.sql("UPDATE dbo.students SET state_student_id = COALESCE(state_student_id, ?), "
                                + "birth_date = COALESCE(birth_date, ?) WHERE sis_id = ?")
                        .params(student.uic(), student.birthDate(), student.sisId())
                        .update();
            }
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.enrollments e
                                JOIN dbo.students s ON s.id = e.student_id
                                WHERE s.sis_id = ? AND e.end_date IS NULL
                            )
                                INSERT INTO dbo.enrollments
                                    (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                                SELECT s.id, s.school_id, sy.id, s.grade_level, ?, N'active', 1, N'home', 1.00
                                FROM dbo.students s
                                CROSS JOIN dbo.school_years sy
                                WHERE s.sis_id = ? AND sy.is_current = 1
                            """)
                    .params(student.sisId(), YEAR_START, student.sisId())
                    .update();
        }

        SeedStudent first = district.students().getFirst();
        String lastNameOfId1 = db.sql("SELECT last_name FROM dbo.students WHERE id = 1")
                .query(String.class)
                .optional()
                .orElse(null);
        if (!first.lastName().equals(lastNameOfId1)) {
            throw new IllegalStateException("Expected " + dbName(district.database()) + " to hold " + first.lastName()
                    + " as student 1 but found " + lastNameOfId1
                    + "; drop the database so the conformance seed can start from empty");
        }
    }

    /**
     * Seeds idempotent M2 scheduling, attendance, and Smart Home conformance fixtures on each district.
     * District A gets a full multi-school setup including a cross-campus hosted Career Center section;
     * District B gets distinct courses and sections so cross-tenant isolation is verifiable across M2 routes.
     */
    private void seedM2DistrictData(SeedDistrict district) {
        JdbcClient db = JdbcClient.create(plain(dbName(district.database())));
        LocalDate today = LocalDate.now(DISTRICT_ZONE);
        LocalDate countDay = today.minusDays(5).isBefore(YEAR_START) ? YEAR_START : today.minusDays(5);
        LocalDate yesterday = today.minusDays(1).isBefore(YEAR_START) ? YEAR_START : today.minusDays(1);
        LocalDate tomorrow = today.plusDays(1).isAfter(YEAR_END) ? YEAR_END : today.plusDays(1);

        // Mark today instructional (so Teacher Now and Attendance run even on weekends) and seed a Count Day in window.
        seedCalendarDay(db, today, "instructional", "Conformance instructional day");
        if (!countDay.equals(today)) {
            seedCalendarDay(db, countDay, "count_day", "Conformance Count Day");
        }

        if ("district-a".equals(district.slug())) {
            db.sql("UPDATE dbo.schools SET entity_type = N'unique_education_provider' WHERE name = N'Lakeview Career Center'")
                    .update();
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.school_program_links l
                                JOIN dbo.schools s1 ON s1.id = l.sending_school_id
                                JOIN dbo.schools s2 ON s2.id = l.host_school_id
                                WHERE s1.name = N'Alder Ridge High School' AND s2.name = N'Lakeview Career Center'
                            )
                                INSERT INTO dbo.school_program_links (sending_school_id, host_school_id, program_name, travel_buffer_minutes, active)
                                SELECT s1.id, s2.id, N'Career Technical Education', 20, 1
                                FROM dbo.schools s1, dbo.schools s2
                                WHERE s1.name = N'Alder Ridge High School' AND s2.name = N'Lakeview Career Center'
                            """)
                    .update();

            seedBellSchedule(db, "Alder Ridge High School", "Regular Bell");
            seedBellPeriod(db, "Alder Ridge High School", "Regular Bell", 1, "P1", "Period 1", "08:00:00", "08:55:00", 55, 10);
            seedBellPeriod(db, "Alder Ridge High School", "Regular Bell", 2, "P2", "Period 2", "09:05:00", "10:00:00", 55, 20);
            seedBellPeriod(db, "Alder Ridge High School", "Regular Bell", 3, "P3", "Period 3", "10:10:00", "11:05:00", 55, 30);

            seedBellSchedule(db, "Lakeview Career Center", "CTE Block Bell");
            seedBellPeriod(db, "Lakeview Career Center", "CTE Block Bell", 4, "CTE-PM", "Afternoon CTE Block", "12:30:00", "14:30:00", 120, 40);

            seedCourse(db, district.slug(), "ALG2", "Algebra II");
            seedCourse(db, district.slug(), "ENG11", "English 11");
            seedCourse(db, district.slug(), "ROBOT1", "Robotics & Automation");

            seedSection(db, "Alder Ridge High School", null, "ALG2", "01", "Alder Ridge High School", "Regular Bell", "P1", "204", 28);
            seedSection(db, "Alder Ridge High School", null, "ENG11", "02", "Alder Ridge High School", "Regular Bell", "P2", "112", 28);
            seedSection(db, "Alder Ridge High School", "Lakeview Career Center", "ROBOT1", "01", "Lakeview Career Center", "CTE Block Bell", "CTE-PM", "Lab B", 20);

            seedSectionTeacher(db, "ALG2", "01", "teacher.a@a.test");
            seedSectionTeacher(db, "ENG11", "02", "teacher.a@a.test");
            seedSectionTeacher(db, "ROBOT1", "01", "host.teacher@a.test");

            seedStudentSchedule(db, "A-1001", "ALG2", "01", YEAR_START);
            seedStudentSchedule(db, "A-1001", "ENG11", "02", YEAR_START);
            seedStudentSchedule(db, "A-1001", "ROBOT1", "01", YEAR_START);
            seedStudentSchedule(db, "A-1002", "ALG2", "01", yesterday);
            seedStudentSchedule(db, "A-1002", "ENG11", "02", YEAR_START);

            seedAttendanceRecord(db, "A-1001", "ALG2", "01", yesterday, "P", 55, 55);
            seedAttendanceRecord(db, "A-1002", "ALG2", "01", yesterday, "T", 45, 55);

            seedPendingExcuse(db, "A-1001", "Alder Ridge High School", tomorrow, "medical", "Dental appointment", "Elena Hernandez");
        } else if ("district-b".equals(district.slug())) {
            seedBellSchedule(db, "Birchwood Middle School", "Middle Regular");
            seedBellPeriod(db, "Birchwood Middle School", "Middle Regular", 1, "P1", "Period 1", "08:15:00", "09:05:00", 50, 10);

            seedCourse(db, district.slug(), "SCI7", "Life Science 7");
            seedSection(db, "Birchwood Middle School", null, "SCI7", "01", "Birchwood Middle School", "Middle Regular", "P1", "301", 26);
            seedSectionTeacher(db, "SCI7", "01", "teacher.b@b.test");

            seedStudentSchedule(db, "B-2001", "SCI7", "01", yesterday);
            seedStudentSchedule(db, "B-2002", "SCI7", "01", YEAR_START);
            seedAttendanceRecord(db, "B-2001", "SCI7", "01", yesterday, "P", 50, 50);
            seedPendingExcuse(db, "B-2001", "Birchwood Middle School", tomorrow, "illness", "Rest day", "Priya Patel");
        }
    }

    private static void seedCalendarDay(JdbcClient db, LocalDate date, String dayType, String label) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.calendar_days cd
                            JOIN dbo.school_years sy ON sy.id = cd.school_year_id
                            WHERE sy.is_current = 1 AND cd.school_id IS NULL AND cd.calendar_date = ?
                        )
                            INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type, label)
                            SELECT id, NULL, ?, ?, ? FROM dbo.school_years WHERE is_current = 1
                        """)
                .params(date, date, dayType, label)
                .update();
    }

    private static void seedBellSchedule(JdbcClient db, String schoolName, String scheduleName) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.bell_schedules bs
                            JOIN dbo.schools s ON s.id = bs.school_id
                            JOIN dbo.school_years sy ON sy.id = bs.school_year_id
                            WHERE s.name = ? AND sy.is_current = 1 AND bs.name = ?
                        )
                            INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active)
                            SELECT s.id, sy.id, ?, N'regular', 1, 1
                            FROM dbo.schools s, dbo.school_years sy
                            WHERE s.name = ? AND sy.is_current = 1
                        """)
                .params(schoolName, scheduleName, scheduleName, schoolName)
                .update();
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
                            INSERT INTO dbo.bell_periods
                                (bell_schedule_id, period_number, code, name, starts_at, ends_at,
                                 instructional_minutes, is_attendance_period, sort_order)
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

    private static void seedCourse(JdbcClient db, String districtSlug, String courseCode, String title) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.courses WHERE course_code = ? AND school_id IS NULL)
                            INSERT INTO dbo.courses (district_id, school_id, course_code, title)
                            SELECT id, NULL, ?, ? FROM dbo.districts WHERE slug = ?
                        """)
                .params(courseCode, courseCode, title, districtSlug)
                .update();
    }

    private static void seedSection(
            JdbcClient db, String offeringSchool, String hostSchool, String courseCode, String sectionNumber,
            String periodSchool, String scheduleName, String periodCode, String room, int maxEnrollment) {
        if (hostSchool == null) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sections sec
                                JOIN dbo.courses c ON c.id = sec.course_id
                                JOIN dbo.school_years sy ON sy.id = sec.school_year_id
                                WHERE sy.is_current = 1 AND c.course_code = ? AND sec.section_number = ?
                            )
                                INSERT INTO dbo.sections
                                    (school_year_id, school_id, host_school_id, course_id, section_number,
                                     bell_period_id, room, max_enrollment, takes_attendance, active)
                                SELECT sy.id, s.id, NULL, c.id, ?, bp.id, ?, ?, 1, 1
                                FROM dbo.school_years sy
                                JOIN dbo.schools s ON s.name = ?
                                JOIN dbo.courses c ON c.course_code = ? AND c.school_id IS NULL
                                JOIN dbo.bell_schedules bs ON bs.school_id = s.id AND bs.school_year_id = sy.id AND bs.name = ?
                                JOIN dbo.bell_periods bp ON bp.bell_schedule_id = bs.id AND bp.code = ?
                                WHERE sy.is_current = 1
                            """)
                    .params(courseCode, sectionNumber, sectionNumber, room, maxEnrollment,
                            offeringSchool, courseCode, scheduleName, periodCode)
                    .update();
        } else {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.sections sec
                                JOIN dbo.courses c ON c.id = sec.course_id
                                JOIN dbo.school_years sy ON sy.id = sec.school_year_id
                                WHERE sy.is_current = 1 AND c.course_code = ? AND sec.section_number = ?
                            )
                                INSERT INTO dbo.sections
                                    (school_year_id, school_id, host_school_id, course_id, section_number,
                                     bell_period_id, room, max_enrollment, takes_attendance, active)
                                SELECT sy.id, s.id, hs.id, c.id, ?, bp.id, ?, ?, 1, 1
                                FROM dbo.school_years sy
                                JOIN dbo.schools s ON s.name = ?
                                JOIN dbo.schools hs ON hs.name = ?
                                JOIN dbo.courses c ON c.course_code = ? AND c.school_id IS NULL
                                JOIN dbo.schools ps ON ps.name = ?
                                JOIN dbo.bell_schedules bs ON bs.school_id = ps.id AND bs.school_year_id = sy.id AND bs.name = ?
                                JOIN dbo.bell_periods bp ON bp.bell_schedule_id = bs.id AND bp.code = ?
                                WHERE sy.is_current = 1
                            """)
                    .params(courseCode, sectionNumber, sectionNumber, room, maxEnrollment,
                            offeringSchool, hostSchool, courseCode, periodSchool, scheduleName, periodCode)
                    .update();
        }
    }

    private static void seedSectionTeacher(JdbcClient db, String courseCode, String sectionNumber, String email) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.section_teachers st
                            JOIN dbo.sections sec ON sec.id = st.section_id
                            JOIN dbo.courses c ON c.id = sec.course_id
                            JOIN dbo.users u ON u.id = st.user_id
                            WHERE c.course_code = ? AND sec.section_number = ? AND u.email = ? AND st.active = 1
                        )
                            INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active)
                            SELECT sec.id, u.id, N'primary', ?, 1
                            FROM dbo.sections sec
                            JOIN dbo.courses c ON c.id = sec.course_id
                            JOIN dbo.school_years sy ON sy.id = sec.school_year_id
                            JOIN dbo.users u ON u.email = ?
                            WHERE sy.is_current = 1 AND c.course_code = ? AND sec.section_number = ?
                        """)
                .params(courseCode, sectionNumber, email, YEAR_START, email, courseCode, sectionNumber)
                .update();
    }

    private static void seedStudentSchedule(
            JdbcClient db, String sisId, String courseCode, String sectionNumber, LocalDate startDate) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_schedules ss
                            JOIN dbo.students stu ON stu.id = ss.student_id
                            JOIN dbo.sections sec ON sec.id = ss.section_id
                            JOIN dbo.courses c ON c.id = sec.course_id
                            WHERE stu.sis_id = ? AND c.course_code = ? AND sec.section_number = ? AND ss.status = N'active'
                        )
                            INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                            SELECT stu.id, sec.id, ?, N'active'
                            FROM dbo.students stu
                            JOIN dbo.sections sec ON sec.section_number = ?
                            JOIN dbo.courses c ON c.id = sec.course_id AND c.course_code = ?
                            JOIN dbo.school_years sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                            WHERE stu.sis_id = ?
                        """)
                .params(sisId, courseCode, sectionNumber, startDate, sectionNumber, courseCode, sisId)
                .update();
    }

    private static void seedAttendanceRecord(
            JdbcClient db, String sisId, String courseCode, String sectionNumber,
            LocalDate date, String code, int minutesPresent, int minutesPossible) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.attendance_records ar
                            JOIN dbo.students stu ON stu.id = ar.student_id
                            JOIN dbo.sections sec ON sec.id = ar.section_id
                            JOIN dbo.courses c ON c.id = sec.course_id
                            WHERE stu.sis_id = ? AND c.course_code = ? AND sec.section_number = ? AND ar.attendance_date = ?
                        )
                            INSERT INTO dbo.attendance_records
                                (student_id, section_id, school_id, attendance_date, attendance_code_id,
                                 minutes_present, minutes_possible, source)
                            SELECT stu.id, sec.id, COALESCE(sec.host_school_id, sec.school_id), ?, ac.id, ?, ?, N'teacher'
                            FROM dbo.students stu
                            JOIN dbo.sections sec ON sec.section_number = ?
                            JOIN dbo.courses c ON c.id = sec.course_id AND c.course_code = ?
                            JOIN dbo.school_years sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                            JOIN dbo.attendance_codes ac ON ac.code = ?
                            WHERE stu.sis_id = ?
                        """)
                .params(sisId, courseCode, sectionNumber, date, date, minutesPresent, minutesPossible,
                        sectionNumber, courseCode, code, sisId)
                .update();
    }

    private static void seedPendingExcuse(
            JdbcClient db, String sisId, String schoolName, LocalDate date,
            String reasonCategory, String reasonNote, String submittedByName) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.absence_excuses ae
                            JOIN dbo.students stu ON stu.id = ae.student_id
                            WHERE stu.sis_id = ? AND ae.start_date = ? AND ae.status = N'pending'
                        )
                            INSERT INTO dbo.absence_excuses
                                (student_id, school_id, start_date, end_date, reason_category, reason_note, submitted_by_name, status)
                            SELECT stu.id, sch.id, ?, ?, ?, ?, ?, N'pending'
                            FROM dbo.students stu
                            JOIN dbo.schools sch ON sch.name = ?
                            WHERE stu.sis_id = ?
                        """)
                .params(sisId, date, date, date, reasonCategory, reasonNote, submittedByName, schoolName, sisId)
                .update();
    }

    /**
     * Seeds idempotent M3 to M5 demo data (gradebook, transcript, IEP, Data Workspace, custom field, outreach) so
     * every module has something to show on a fresh conformance database. Every row is guarded by an existence
     * check, so running the seed again adds nothing, and nothing here changes an M1/M2 row.
     *
     * <p>District A gets the full set around Maya Hernandez and Noor Plainwell in Algebra II; District B gets
     * the minimum that proves a second district has its own, separate rows.
     */
    private void seedM3ToM5DistrictData(SeedDistrict district) {
        JdbcClient db = JdbcClient.create(plain(dbName(district.database())));
        LocalDate q1End = LocalDate.of(2026, 11, 6);
        // One district-wide open grading period (school_id NULL) that every section of the current year uses.
        seedGradingPeriod(db, "Q1", "Q1 (Semester 1)", YEAR_START, q1End);

        if ("district-a".equals(district.slug())) {
            seedAssignmentCategory(db, "ALG2", "01", "Homework", "40.000", 10);
            seedAssignmentCategory(db, "ALG2", "01", "Assessments", "60.000", 20);
            seedAssignment(db, "ALG2", "01", "Homework", "HW 1: Linear functions", "10.00",
                    LocalDate.of(2026, 9, 11), 10, "teacher.a@a.test");
            seedAssignment(db, "ALG2", "01", "Homework", "HW 2: Systems of equations", "10.00",
                    LocalDate.of(2026, 9, 25), 20, "teacher.a@a.test");
            seedAssignment(db, "ALG2", "01", "Assessments", "Unit 1 Test: Functions", "50.00",
                    LocalDate.of(2026, 10, 9), 30, "teacher.a@a.test");
            seedScore(db, "A-1001", "ALG2", "01", "HW 1: Linear functions", "9.00", "teacher.a@a.test");
            seedScore(db, "A-1001", "ALG2", "01", "HW 2: Systems of equations", "10.00", "teacher.a@a.test");
            seedScore(db, "A-1001", "ALG2", "01", "Unit 1 Test: Functions", "46.00", "teacher.a@a.test");
            seedScore(db, "A-1002", "ALG2", "01", "HW 1: Linear functions", "8.00", "teacher.a@a.test");
            seedScore(db, "A-1002", "ALG2", "01", "HW 2: Systems of equations", "7.00", "teacher.a@a.test");
            seedScore(db, "A-1002", "ALG2", "01", "Unit 1 Test: Functions", "41.00", "teacher.a@a.test");

            // One posted transfer credit: real GPA, Michigan Merit Curriculum credit progress and a PDF to download.
            seedTranscriptEntry(db, "A-1001", "GEOM", "Geometry", "02072", "math", "10",
                    "2025-26 Semester 2", "A-", "91.500", "3.700", "1.00", "Westbrook Academy",
                    "registrar.a@a.test");

            // An active IEP: one accommodation that follows the student to the host school and one that does not.
            seedIep(db, "A-1001", "sped@a.test");

            seedSavedQuery(db, "admin@a.test", "Active students by grade",
                    "Every active student in reach with grade level and school, sorted by grade.",
                    "SELECT TOP 100 sis_id, last_name, first_name, school_name, grade_level\n"
                            + "FROM reporting.students_v\n"
                            + "WHERE status = 'active'\n"
                            + "ORDER BY grade_level, last_name, first_name");
            seedCustomFieldDefinition(db, "student", "bus_route", "Bus route", "text", 10);
            db.sql("""
                            UPDATE dbo.students SET custom_fields_json = N'{"bus_route":"R-14"}'
                            WHERE sis_id = N'A-1001' AND custom_fields_json IS NULL
                            """)
                    .update();
            seedCompletedBroadcast(db, "Alder Ridge High School", "admin@a.test",
                    "Welcome back: first-semester schedule reminder",
                    "Report cards for the first semester go home next week. Please check your student's schedule "
                            + "in the family portal.");
            seedDemoDisciplineIncident(db, "Alder Ridge High School", "A-1001", "schooladmin.a@a.test");
            seedDemoPreEnrollmentPacket(db, "Alder Ridge High School", "registrar.a@a.test");
            seedDemoScheduleBuilder(db, "Alder Ridge High School", "registrar.a@a.test");
            seedDemoPortalLinks(db);
        } else if ("district-b".equals(district.slug())) {
            seedAssignmentCategory(db, "SCI7", "01", "Labs", "100.000", 10);
            seedAssignment(db, "SCI7", "01", "Labs", "Lab 1: Cell structure", "20.00",
                    LocalDate.of(2026, 9, 18), 10, "teacher.b@b.test");
            seedScore(db, "B-2001", "SCI7", "01", "Lab 1: Cell structure", "18.00", "teacher.b@b.test");
            seedSavedQuery(db, "admin@b.test", "Active students by grade",
                    "Every active student in reach with grade level and school, sorted by grade.",
                    "SELECT TOP 100 sis_id, last_name, first_name, school_name, grade_level\n"
                            + "FROM reporting.students_v\n"
                            + "WHERE status = 'active'\n"
                            + "ORDER BY grade_level, last_name, first_name");
        }
    }

    private static void seedDemoPortalLinks(JdbcClient db) {
        // Parent Portal account (parent.a@a.test) linked to Maya Hernandez (A-1001, Grade 11) and Liam Brooks (A-1003, Grade 05).
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.guardians g
                            JOIN dbo.users u ON u.id = g.user_id
                            WHERE u.email = N'parent.a@a.test'
                        )
                            INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language)
                            SELECT u.id, N'Elena', N'Hernandez', u.email, N'+17345550142', N'en'
                            FROM dbo.users u
                            WHERE u.email = N'parent.a@a.test'
                        """)
                .update();
        for (String sisId : List.of("A-1001", "A-1003")) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.student_guardians sg
                                JOIN dbo.students s ON s.id = sg.student_id
                                JOIN dbo.guardians g ON g.id = sg.guardian_id
                                JOIN dbo.users u ON u.id = g.user_id
                                WHERE s.sis_id = ? AND u.email = N'parent.a@a.test' AND sg.ended_at IS NULL
                            )
                                INSERT INTO dbo.student_guardians
                                    (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                                SELECT s.id, g.id, N'Mother', 1, 1, N'["has_portal_access","pickup_allowed"]'
                                FROM dbo.students s
                                JOIN dbo.guardians g ON g.user_id = (SELECT id FROM dbo.users WHERE email = N'parent.a@a.test')
                                WHERE s.sis_id = ?
                            """)
                    .params(sisId, sisId)
                    .update();
        }
        // Student Portal account (student.a@a.test) linked to Maya Hernandez (A-1001) via custom_fields_json.portalUserId.
        db.sql("""
                        UPDATE s
                        SET custom_fields_json = JSON_MODIFY(
                                COALESCE(NULLIF(s.custom_fields_json, N''), N'{}'),
                                N'$.portalUserId',
                                u.id)
                        FROM dbo.students s
                        CROSS JOIN dbo.users u
                        WHERE s.sis_id = N'A-1001'
                          AND u.email = N'student.a@a.test'
                          AND (s.custom_fields_json IS NULL
                               OR TRY_CAST(JSON_VALUE(s.custom_fields_json, N'$.portalUserId') AS BIGINT) IS NULL)
                        """)
                .update();
    }

    private static void seedDemoDisciplineIncident(
            JdbcClient db, String schoolName, String sisId, String adminEmail) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.discipline_incidents WHERE incident_number = N'INC-2026-DEMO01')
                            INSERT INTO dbo.discipline_incidents
                                (school_id, school_year_id, incident_number, occurred_on, occurred_time,
                                 location_code, behavior_code, severity, seclusion_used, restraint_used,
                                 status, summary, reported_by_user_id, assigned_admin_user_id)
                            SELECT s.id, sy.id, N'INC-2026-DEMO01', ?, N'10:15',
                                   N'hallway', N'disruption', N'minor', 0, 0,
                                   N'resolved', N'Verbal disagreement during passing time; student met with counselor for restorative check-in.',
                                   u.id, u.id
                            FROM dbo.schools s
                            CROSS JOIN dbo.school_years sy
                            JOIN dbo.users u ON u.email = ?
                            WHERE s.name = ? AND sy.is_current = 1
                        """)
                .params(LocalDate.of(2026, 9, 18), adminEmail, schoolName)
                .update();
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.discipline_participants dp
                            JOIN dbo.discipline_incidents di ON di.id = dp.incident_id
                            JOIN dbo.students st ON st.id = dp.student_id
                            WHERE di.incident_number = N'INC-2026-DEMO01' AND st.sis_id = ?
                        )
                            INSERT INTO dbo.discipline_participants
                                (incident_id, student_id, role, parent_notified, parent_notified_at, parent_notification_method)
                            SELECT di.id, st.id, N'offender', 1, SYSUTCDATETIME(), N'phone'
                            FROM dbo.discipline_incidents di
                            JOIN dbo.students st ON st.sis_id = ?
                            WHERE di.incident_number = N'INC-2026-DEMO01'
                        """)
                .params(sisId, sisId)
                .update();
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.discipline_actions da
                            JOIN dbo.discipline_incidents di ON di.id = da.incident_id
                            WHERE di.incident_number = N'INC-2026-DEMO01'
                        )
                            INSERT INTO dbo.discipline_actions
                                (incident_id, student_id, action_type, removal_days, starts_on, restorative_plan,
                                 idea_mdr_required, decided_by_user_id)
                            SELECT di.id, st.id, N'restorative_conference', CAST(0.00 AS DECIMAL(5,2)), ?,
                                   N'Completed restorative reflection circle with counselor; return-to-class check-in scheduled.',
                                   0, u.id
                            FROM dbo.discipline_incidents di
                            JOIN dbo.students st ON st.sis_id = ?
                            JOIN dbo.users u ON u.email = ?
                            WHERE di.incident_number = N'INC-2026-DEMO01'
                        """)
                .params(LocalDate.of(2026, 9, 18), sisId, adminEmail)
                .update();
    }

    private static void seedDemoPreEnrollmentPacket(JdbcClient db, String schoolName, String registrarEmail) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.pre_enrollment_packets WHERE packet_number = N'REG-2026-DEMO01')
                            INSERT INTO dbo.pre_enrollment_packets
                                (packet_number, school_id, school_year_id, status,
                                 student_first_name, student_last_name, birth_date, grade_level,
                                 home_language, prior_school_name, street_line_1, city, state_code, postal_code,
                                 requested_entry_date, entry_code, submitted_at, created_by_user_id)
                            SELECT N'REG-2026-DEMO01', s.id, sy.id, N'submitted',
                                   N'Elena', N'Morales', ?, N'09',
                                   N'Spanish', N'Oakview Middle School', N'412 Maple Street', N'Plymouth', N'MI', N'48170',
                                   ?, N'E1', SYSUTCDATETIME(), u.id
                            FROM dbo.schools s
                            CROSS JOIN dbo.school_years sy
                            JOIN dbo.users u ON u.email = ?
                            WHERE s.name = ? AND sy.is_current = 1
                        """)
                .params(LocalDate.of(2012, 4, 15), LocalDate.of(2026, 9, 25), registrarEmail, schoolName)
                .update();
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.pre_enrollment_guardians g
                            JOIN dbo.pre_enrollment_packets p ON p.id = g.packet_id
                            WHERE p.packet_number = N'REG-2026-DEMO01'
                        )
                            INSERT INTO dbo.pre_enrollment_guardians
                                (packet_id, first_name, last_name, relationship, email, phone_mobile,
                                 preferred_language, interpreter_needed, educational_rights, lives_with, emergency_priority)
                            SELECT p.id, N'Sofia', N'Morales', N'Mother', N'sofia.morales@family.test',
                                   N'734-555-0194', N'Spanish', 1, 1, 1, 1
                            FROM dbo.pre_enrollment_packets p
                            WHERE p.packet_number = N'REG-2026-DEMO01'
                        """)
                .update();
        String[][] demoChecklist = {
            {"residency_proof", "verified"},
            {"birth_certificate", "verified"},
            {"immunization_mcir", "received"},
            {"home_language_survey", "verified"},
            {"emergency_contacts", "verified"},
            {"prior_school_records", "missing"}
        };
        for (String[] row : demoChecklist) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.pre_enrollment_checklist_items ci
                                JOIN dbo.pre_enrollment_packets p ON p.id = ci.packet_id
                                WHERE p.packet_number = N'REG-2026-DEMO01' AND ci.item_key = ?
                            )
                                INSERT INTO dbo.pre_enrollment_checklist_items
                                    (packet_id, item_key, status, verified_by_user_id, verified_at)
                                SELECT p.id, ?, ?,
                                       CASE WHEN ? = N'verified' THEN u.id ELSE NULL END,
                                       CASE WHEN ? = N'verified' THEN SYSUTCDATETIME() ELSE NULL END
                                FROM dbo.pre_enrollment_packets p
                                JOIN dbo.users u ON u.email = ?
                                WHERE p.packet_number = N'REG-2026-DEMO01'
                            """)
                    .params(row[0], row[0], row[1], row[1], row[1], registrarEmail)
                    .update();
        }
    }

    private static void seedDemoScheduleBuilder(JdbcClient db, String schoolName, String registrarEmail) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.schedule_scenarios ss
                            JOIN dbo.schools sc ON sc.id = ss.school_id
                            WHERE sc.name = ? AND ss.name = N'Next-Term Master Draft'
                        )
                            INSERT INTO dbo.schedule_scenarios (school_id, school_year_id, name, status, created_by_user_id)
                            SELECT sc.id, sy.id, N'Next-Term Master Draft', N'draft', u.id
                            FROM dbo.schools sc
                            CROSS JOIN dbo.school_years sy
                            JOIN dbo.users u ON u.email = ?
                            WHERE sc.name = ? AND sy.is_current = 1
                        """)
                .params(schoolName, registrarEmail, schoolName)
                .update();
        // Seed course requests for A-1001 on existing courses (ALG1, ENG10 if present).
        for (String code : List.of("ALG1", "ENG10")) {
            db.sql("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.course_requests cr
                                JOIN dbo.students st ON st.id = cr.student_id
                                JOIN dbo.courses c ON c.id = cr.course_id
                                WHERE st.sis_id = N'A-1001' AND c.course_code = ? AND cr.request_status = N'active'
                            )
                                INSERT INTO dbo.course_requests
                                    (school_id, school_year_id, student_id, course_id, priority, request_status, requested_by_user_id)
                                SELECT sc.id, sy.id, st.id, c.id, N'primary', N'active', u.id
                                FROM dbo.schools sc
                                CROSS JOIN dbo.school_years sy
                                JOIN dbo.students st ON st.sis_id = N'A-1001'
                                JOIN dbo.courses c ON c.course_code = ?
                                JOIN dbo.users u ON u.email = ?
                                WHERE sc.name = ? AND sy.is_current = 1
                            """)
                    .params(code, code, registrarEmail, schoolName)
                    .update();
        }
    }

    private static void seedGradingPeriod(JdbcClient db, String code, String name, LocalDate startsOn, LocalDate endsOn) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.grading_periods gp
                            JOIN dbo.school_years sy ON sy.id = gp.school_year_id
                            WHERE sy.is_current = 1 AND gp.school_id IS NULL AND gp.code = ?
                        )
                            INSERT INTO dbo.grading_periods (school_year_id, school_id, code, name, starts_on, ends_on, status)
                            SELECT id, NULL, ?, ?, ?, ?, N'open' FROM dbo.school_years WHERE is_current = 1
                        """)
                .params(code, code, name, startsOn, endsOn)
                .update();
    }

    private static void seedAssignmentCategory(
            JdbcClient db, String courseCode, String sectionNumber, String name, String weightPercent, int sortOrder) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.assignment_categories ac
                            JOIN dbo.sections sec ON sec.id = ac.section_id
                            JOIN dbo.courses c ON c.id = sec.course_id
                            WHERE c.course_code = ? AND sec.section_number = ? AND ac.name = ? AND ac.active = 1
                        )
                            INSERT INTO dbo.assignment_categories (section_id, name, weight_percent, sort_order)
                            SELECT sec.id, ?, CAST(? AS DECIMAL(6,3)), ?
                            FROM dbo.sections sec
                            JOIN dbo.courses c ON c.id = sec.course_id
                            JOIN dbo.school_years sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                            WHERE c.course_code = ? AND sec.section_number = ?
                        """)
                .params(courseCode, sectionNumber, name, name, weightPercent, sortOrder, courseCode, sectionNumber)
                .update();
    }

    private static void seedAssignment(
            JdbcClient db, String courseCode, String sectionNumber, String categoryName, String title,
            String pointsPossible, LocalDate dueDate, int sortOrder, String creatorEmail) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.assignments a
                            JOIN dbo.sections sec ON sec.id = a.section_id
                            JOIN dbo.courses c ON c.id = sec.course_id
                            WHERE c.course_code = ? AND sec.section_number = ? AND a.title = ?
                        )
                            INSERT INTO dbo.assignments
                                (section_id, grading_period_id, category_id, title, points_possible, due_date,
                                 published, published_at, created_by_user_id, sort_order)
                            SELECT sec.id, gp.id, ac.id, ?, CAST(? AS DECIMAL(8,2)), ?, 1, SYSUTCDATETIME(), u.id, ?
                            FROM dbo.sections sec
                            JOIN dbo.courses c ON c.id = sec.course_id
                            JOIN dbo.school_years sy ON sy.id = sec.school_year_id AND sy.is_current = 1
                            JOIN dbo.grading_periods gp ON gp.school_year_id = sy.id AND gp.school_id IS NULL AND gp.code = N'Q1'
                            JOIN dbo.assignment_categories ac ON ac.section_id = sec.id AND ac.name = ? AND ac.active = 1
                            JOIN dbo.users u ON u.email = ?
                            WHERE c.course_code = ? AND sec.section_number = ?
                        """)
                .params(courseCode, sectionNumber, title, title, pointsPossible, dueDate, sortOrder,
                        categoryName, creatorEmail, courseCode, sectionNumber)
                .update();
    }

    private static void seedScore(
            JdbcClient db, String sisId, String courseCode, String sectionNumber, String assignmentTitle,
            String rawScore, String recorderEmail) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.gradebook_scores gs
                            JOIN dbo.assignments a ON a.id = gs.assignment_id
                            JOIN dbo.students stu ON stu.id = gs.student_id
                            JOIN dbo.sections sec ON sec.id = a.section_id
                            JOIN dbo.courses c ON c.id = sec.course_id
                            WHERE stu.sis_id = ? AND a.title = ? AND c.course_code = ? AND sec.section_number = ?
                        )
                            INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code, recorded_by_user_id)
                            SELECT a.id, stu.id, CAST(? AS DECIMAL(8,2)), N'scored', u.id
                            FROM dbo.assignments a
                            JOIN dbo.sections sec ON sec.id = a.section_id
                            JOIN dbo.courses c ON c.id = sec.course_id
                            JOIN dbo.students stu ON stu.sis_id = ?
                            JOIN dbo.users u ON u.email = ?
                            WHERE a.title = ? AND c.course_code = ? AND sec.section_number = ?
                        """)
                .params(sisId, assignmentTitle, courseCode, sectionNumber,
                        rawScore, sisId, recorderEmail, assignmentTitle, courseCode, sectionNumber)
                .update();
    }

    private static void seedTranscriptEntry(
            JdbcClient db, String sisId, String courseCode, String courseTitle, String scedCode, String subjectArea,
            String gradeLevel, String termLabel, String letterGrade, String percentage, String gpaPoints,
            String credits, String transferSchoolName, String posterEmail) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.transcript_entries te
                            JOIN dbo.students stu ON stu.id = te.student_id
                            WHERE stu.sis_id = ? AND te.course_code = ?
                        )
                            INSERT INTO dbo.transcript_entries
                                (student_id, school_year_id, school_id, course_code, course_title, sced_code, subject_area,
                                 grade_level, term_label, letter_grade, percentage, gpa_points, weighted_gpa_points,
                                 credits_attempted, credits_earned, course_level, is_transfer, transfer_school_name,
                                 status, posted_by_user_id)
                            SELECT stu.id, sy.id, stu.school_id, ?, ?, ?, ?, ?, ?, ?,
                                   CAST(? AS DECIMAL(6,3)), CAST(? AS DECIMAL(5,3)), CAST(? AS DECIMAL(5,3)),
                                   CAST(? AS DECIMAL(5,2)), CAST(? AS DECIMAL(5,2)), N'regular', 1, ?, N'posted', u.id
                            FROM dbo.students stu
                            CROSS JOIN dbo.school_years sy
                            JOIN dbo.users u ON u.email = ?
                            WHERE stu.sis_id = ? AND sy.is_current = 1
                        """)
                .params(sisId, courseCode, courseCode, courseTitle, scedCode, subjectArea, gradeLevel, termLabel,
                        letterGrade, percentage, gpaPoints, gpaPoints, credits, credits, transferSchoolName,
                        posterEmail, sisId)
                .update();
    }

    /**
     * An active IEP with a goal, a service and two accommodations: "Extended time" goes to host schools too
     * ({@code applies_to_host_schools = 1}), "Home-school counseling check-in" stays at the home school ({@code 0}).
     */
    private static void seedIep(JdbcClient db, String sisId, String caseManagerEmail) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.support_plans sp
                            JOIN dbo.students stu ON stu.id = sp.student_id
                            WHERE stu.sis_id = ? AND sp.plan_type = N'iep'
                        )
                            INSERT INTO dbo.support_plans
                                (student_id, school_id, plan_type, status, effective_on, annual_review_due_on,
                                 reeval_due_on, case_manager_user_id, primary_disability_code, lre_code,
                                 summary_json, created_by_user_id)
                            SELECT stu.id, stu.school_id, N'iep', N'active', ?, ?, ?, u.id, N'SLD', N'A', ?, u.id
                            FROM dbo.students stu
                            JOIN dbo.users u ON u.email = ?
                            WHERE stu.sis_id = ?
                        """)
                .params(sisId, YEAR_START, LocalDate.of(2027, 5, 14), LocalDate.of(2029, 5, 14),
                        "{\"presentLevels\":\"Maya reads at grade level and works best with extra time and worked examples "
                                + "in mathematics.\"}",
                        caseManagerEmail, sisId)
                .update();
        seedPlanAccommodation(db, sisId, "testing", "Extended time 1.5x on assessments", true, 10);
        seedPlanAccommodation(db, sisId, "behavioral", "Home-school counseling check-in", false, 20);
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.plan_goals g
                            JOIN dbo.support_plans sp ON sp.id = g.support_plan_id
                            JOIN dbo.students stu ON stu.id = sp.student_id
                            WHERE stu.sis_id = ? AND sp.plan_type = N'iep' AND g.domain = N'Mathematics'
                        )
                            INSERT INTO dbo.plan_goals
                                (support_plan_id, domain, goal_text, baseline, target_criteria, progress_status, target_date)
                            SELECT sp.id, N'Mathematics',
                                   N'By the end of the IEP year, Maya will solve multi-step linear equations with 80% accuracy.',
                                   N'55% accuracy on multi-step equations', N'80% accuracy on 4 of 5 trials', N'on_track', ?
                            FROM dbo.support_plans sp
                            JOIN dbo.students stu ON stu.id = sp.student_id
                            WHERE stu.sis_id = ? AND sp.plan_type = N'iep'
                        """)
                .params(sisId, LocalDate.of(2027, 5, 14), sisId)
                .update();
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.plan_service_minutes m
                            JOIN dbo.support_plans sp ON sp.id = m.support_plan_id
                            JOIN dbo.students stu ON stu.id = sp.student_id
                            WHERE stu.sis_id = ? AND sp.plan_type = N'iep'
                        )
                            INSERT INTO dbo.plan_service_minutes
                                (support_plan_id, service_type, provider_role, minutes_per_period, frequency_unit, setting)
                            SELECT sp.id, N'Specially designed instruction: mathematics', N'Special education teacher',
                                   150.00, N'week', N'Resource room'
                            FROM dbo.support_plans sp
                            JOIN dbo.students stu ON stu.id = sp.student_id
                            WHERE stu.sis_id = ? AND sp.plan_type = N'iep'
                        """)
                .params(sisId, sisId)
                .update();
    }

    private static void seedPlanAccommodation(
            JdbcClient db, String sisId, String category, String description, boolean appliesToHostSchools,
            int sortOrder) {
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.plan_accommodations a
                            JOIN dbo.support_plans sp ON sp.id = a.support_plan_id
                            JOIN dbo.students stu ON stu.id = sp.student_id
                            WHERE stu.sis_id = ? AND sp.plan_type = N'iep' AND a.description = ?
                        )
                            INSERT INTO dbo.plan_accommodations
                                (support_plan_id, category, description, applies_to_host_schools, sort_order)
                            SELECT sp.id, ?, ?, ?, ?
                            FROM dbo.support_plans sp
                            JOIN dbo.students stu ON stu.id = sp.student_id
                            WHERE stu.sis_id = ? AND sp.plan_type = N'iep'
                        """)
                .params(sisId, description, category, description, appliesToHostSchools ? 1 : 0, sortOrder, sisId)
                .update();
    }

    private static void seedSavedQuery(JdbcClient db, String ownerEmail, String title, String description, String sql) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.saved_queries WHERE title = ?)
                            INSERT INTO dbo.saved_queries (user_id, school_id, title, description, sql_text, shared_with_district)
                            SELECT u.id, NULL, ?, ?, ?, 1 FROM dbo.users u WHERE u.email = ?
                        """)
                .params(title, title, description, sql, ownerEmail)
                .update();
    }

    private static void seedCustomFieldDefinition(
            JdbcClient db, String entityType, String fieldKey, String label, String fieldType, int sortOrder) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.custom_field_definitions WHERE entity_type = ? AND field_key = ?)
                            INSERT INTO dbo.custom_field_definitions
                                (entity_type, field_key, label, field_type, searchable, sort_order, active)
                            VALUES (?, ?, ?, ?, 1, ?, 1)
                        """)
                .params(entityType, fieldKey, entityType, fieldKey, label, fieldType, sortOrder)
                .update();
    }

    private static void seedCompletedBroadcast(
            JdbcClient db, String schoolName, String creatorEmail, String title, String bodyText) {
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.outreach_broadcasts WHERE title = ?)
                            INSERT INTO dbo.outreach_broadcasts
                                (school_id, title, body_text, channels_json, priority, status, sent_at, created_by_user_id)
                            SELECT s.id, ?, ?, N'["email"]', N'routine', N'completed', SYSUTCDATETIME(), u.id
                            FROM dbo.schools s, dbo.users u
                            WHERE s.name = ? AND u.email = ?
                        """)
                .params(title, title, bodyText, schoolName, creatorEmail)
                .update();
    }

    /** Seeds idempotent School Health &amp; Clinic Phase 1 demo records on District A. */
    private void seedHealthPhase1DistrictData(SeedDistrict district) {
        if (!"district-a".equals(district.slug())) {
            return;
        }
        JdbcClient db = JdbcClient.create(plain(dbName(district.database())));
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_alerts a
                            JOIN dbo.students st ON st.id = a.student_id
                            WHERE st.sis_id = N'A-1001' AND a.chip_label = N'Severe Allergy · EpiPen'
                        )
                            INSERT INTO dbo.health_alerts (
                                student_id, school_id, alert_category, severity, chip_label, compact_chip_label,
                                action_summary, rescue_med_location, applies_to_host_schools, active, created_by_user_id
                            )
                            SELECT st.id, st.school_id, N'severe_allergy', N'life_threatening',
                                   N'Severe Allergy · EpiPen', N'Allergy · EpiPen',
                                   N'Administer epinephrine auto-injector immediately for hives, throat tightness, or breathing difficulty, then call 911 and notify the school clinic.',
                                   N'School clinic cabinet + student backpack', 1, 1, u.id
                            FROM dbo.students st
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1001' AND u.email = N'nurse.a@a.test'
                        """).update();
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_immunization_doses d
                            JOIN dbo.students st ON st.id = d.student_id
                            WHERE st.sis_id = N'A-1003' AND d.vaccine_group = N'MMR'
                        )
                            INSERT INTO dbo.health_immunization_doses (
                                student_id, cvx_code, vaccine_group, administered_on, dose_number,
                                disease_history_verified, source, provider_name, created_by_user_id
                            )
                            SELECT st.id, N'03', N'MMR', '2020-08-10', 2, 0, N'provider_record',
                                   N'Wayne Pediatrics', u.id
                            FROM dbo.students st
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1003' AND u.email = N'nurse.a@a.test'
                        """).update();
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_screenings hs
                            JOIN dbo.students st ON st.id = hs.student_id
                            WHERE st.sis_id = N'A-1003' AND hs.screening_type = N'vision'
                        )
                            INSERT INTO dbo.health_screenings (
                                student_id, school_id, school_year_id, screening_type, screened_on,
                                result, provider_type, provider_name, recorded_by_user_id
                            )
                            SELECT st.id, st.school_id, sy.id, N'vision', '2026-09-12',
                                   N'pass', N'lhd', N'Wayne County Health Dept', u.id
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1003' AND sy.is_current = 1 AND u.email = N'nurse.a@a.test'
                        """).update();
        // Phase 2 demo: active rescue EpiPen medication order + lot inventory + demo visitor entry.
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_medication_orders mo
                            JOIN dbo.students st ON st.id = mo.student_id
                            WHERE st.sis_id = N'A-1001' AND mo.medication_name = N'Epinephrine Auto-Injector 0.3 mg'
                        )
                            INSERT INTO dbo.health_medication_orders (
                                student_id, school_id, school_year_id, medication_name, dosage_text, route,
                                schedule_type, is_controlled, self_carry_authorized, emergency_override_allowed,
                                status, prescriber_name, starts_on, expires_on, created_by_user_id
                            )
                            SELECT st.id, st.school_id, sy.id, N'Epinephrine Auto-Injector 0.3 mg', N'0.3 mg IM', N'injected_auto',
                                   N'emergency_rescue', 0, 1, 1, N'active', N'Dr. Elena Morales', '2026-08-25', '2027-06-30', u.id
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            CROSS JOIN dbo.users u
                            WHERE st.sis_id = N'A-1001' AND sy.is_current = 1 AND u.email = N'nurse.a@a.test'
                        """).update();
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.health_medication_inventory inv
                            JOIN dbo.students st ON st.id = inv.student_id
                            WHERE st.sis_id = N'A-1001' AND inv.lot_number = N'EPI-2026-A1'
                        )
                            INSERT INTO dbo.health_medication_inventory (
                                school_id, student_id, medication_order_id, medication_name, is_controlled,
                                lot_number, expires_on, storage_location, unit_label, quantity_on_hand, low_stock_threshold
                            )
                            SELECT st.school_id, st.id, mo.id, mo.medication_name, 0,
                                   N'EPI-2026-A1', '2027-05-31', N'Clinic Emergency Cabinet #1', N'auto-injector', 2.00, 1.00
                            FROM dbo.students st
                            JOIN dbo.health_medication_orders mo ON mo.student_id = st.id AND mo.medication_name = N'Epinephrine Auto-Injector 0.3 mg'
                            WHERE st.sis_id = N'A-1001'
                        """).update();
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.visitor_entries WHERE badge_code = N'VIS-DEMO-001')
                            INSERT INTO dbo.visitor_entries (
                                school_id, badge_code, visitor_type, first_name, last_name,
                                organization, destination, host_staff_name, screening_status,
                                checked_in_at, checked_in_by_user_id
                            )
                            SELECT sc.id, N'VIS-DEMO-001', N'volunteer', N'Patricia', N'Ramirez',
                                   N'Parent Volunteer', N'Media Center', N'Morgan Teacher', N'cleared',
                                   SYSUTCDATETIME(), u.id
                            FROM dbo.schools sc
                            CROSS JOIN dbo.users u
                            WHERE sc.name = N'Alder Ridge High School' AND u.email = N'clerk.a@a.test'
                        """).update();
        // Wave 5 demo: Bus Route R-14 + stop + driver + rider assignment + today's substitute coverage.
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.transport_routes WHERE route_code = N'R-14' AND leg_type = N'am')
                            INSERT INTO dbo.transport_routes (
                                school_year_id, school_id, route_code, route_name, bus_number,
                                leg_type, vehicle_category, capacity, driver_user_id, driver_display_name, active
                            )
                            SELECT sy.id, sc.id, N'R-14', N'Cedar Creek North Run', N'14',
                                   N'am', N'regular_vocational', 48, u.id, u.display_name, 1
                            FROM dbo.school_years sy
                            CROSS JOIN dbo.schools sc
                            CROSS JOIN dbo.users u
                            WHERE sy.is_current = 1 AND sc.name = N'Cedar Creek Elementary' AND u.email = N'driver@a.test'
                        """).update();
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.transport_stops s
                            JOIN dbo.transport_routes r ON r.id = s.route_id
                            WHERE r.route_code = N'R-14' AND s.stop_code = N'S-1'
                        )
                            INSERT INTO dbo.transport_stops (route_id, stop_code, stop_sequence, description, street_address, scheduled_time, active)
                            SELECT r.id, N'S-1', 1, N'Oak Ave & 4th St', N'402 Oak Ave', '07:42:00', 1
                            FROM dbo.transport_routes r
                            WHERE r.route_code = N'R-14' AND r.leg_type = N'am'
                        """).update();
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.transport_route_staff rs
                            JOIN dbo.transport_routes r ON r.id = rs.route_id
                            JOIN dbo.users u ON u.id = rs.user_id
                            WHERE r.route_code = N'R-14' AND u.email = N'driver@a.test'
                        )
                            INSERT INTO dbo.transport_route_staff (route_id, user_id, staff_role, starts_on, active)
                            SELECT r.id, u.id, N'driver', ?, 1
                            FROM dbo.transport_routes r
                            CROSS JOIN dbo.users u
                            WHERE r.route_code = N'R-14' AND r.leg_type = N'am' AND u.email = N'driver@a.test'
                        """).param(YEAR_START).update();
        db.sql("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.student_transport_assignments a
                            JOIN dbo.students st ON st.id = a.student_id
                            JOIN dbo.transport_routes r ON r.id = a.route_id
                            WHERE st.sis_id = N'A-1003' AND r.route_code = N'R-14'
                        )
                            INSERT INTO dbo.student_transport_assignments (
                                student_id, school_year_id, leg_type, route_id, stop_id, days_mask, effective_from, source, active
                            )
                            SELECT st.id, sy.id, N'am', r.id, s.id, 31, ?, N'manual', 1
                            FROM dbo.students st
                            CROSS JOIN dbo.school_years sy
                            JOIN dbo.transport_routes r ON r.school_year_id = sy.id AND r.route_code = N'R-14' AND r.leg_type = N'am'
                            LEFT JOIN dbo.transport_stops s ON s.route_id = r.id AND s.stop_code = N'S-1'
                            WHERE st.sis_id = N'A-1003' AND sy.is_current = 1
                        """).param(YEAR_START).update();
        db.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.substitute_assignments WHERE external_job_id = N'DEMO-SUB-001')
                            INSERT INTO dbo.substitute_assignments (
                                school_id, school_year_id, absent_teacher_user_id, coverage_tier, coverage_span,
                                substitute_first_name, substitute_last_name, starts_on, ends_on,
                                external_vendor, external_job_id, status, desk_notes, created_by_user_id
                            )
                            SELECT sc.id, sy.id, t.id, N'day_pass', N'full_day',
                                   N'Jordan', N'Ellis', ?, ?,
                                   N'district_pool', N'DEMO-SUB-001', N'active',
                                   N'Full-day guest teacher coverage; lesson binder on front desk.', c.id
                            FROM dbo.schools sc
                            CROSS JOIN dbo.school_years sy
                            CROSS JOIN dbo.users t
                            CROSS JOIN dbo.users c
                            WHERE sc.name = N'Alder Ridge High School' AND sy.is_current = 1
                              AND t.email = N'teacher.a@a.test' AND c.email = N'clerk.a@a.test'
                        """).params(LocalDate.now(DISTRICT_ZONE), LocalDate.now(DISTRICT_ZONE)).update();
    }

    /**
     * Batch-seeds District A up to {@code targetTotal} realistic students + open enrollments for SQL Server
     * latency proof. Uses multi-row parameterized inserts inside one transaction so 3,000 rows complete in < 5s.
     */
    private void seedBenchmarkStudents(SeedDistrict district, int targetTotal) {
        DriverManagerDataSource ds = plain(dbName(district.database()));
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        Integer existingObj = jdbc.queryForObject("SELECT COUNT(*) FROM dbo.students", Integer.class);
        int existing = existingObj == null ? 0 : existingObj;
        if (existing >= targetTotal) {
            log.info("District {} already has {} students (target {}); skipping benchmark seed",
                    district.slug(), existing, targetTotal);
            return;
        }
        long started = System.nanoTime();
        Long school1Id = jdbc.queryForObject(
                "SELECT id FROM dbo.schools WHERE name = ?", Long.class, district.schools().get(0));
        Long school2Id = jdbc.queryForObject(
                "SELECT id FROM dbo.schools WHERE name = ?", Long.class, district.schools().get(1));
        Long schoolYearId = jdbc.queryForObject(
                "SELECT id FROM dbo.school_years WHERE is_current = 1", Long.class);
        int toCreate = targetTotal - existing;

        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.executeWithoutResult(status -> {
            int created = 0;
            int seq = 1;
            while (created < toCreate) {
                int chunk = Math.min(BATCH_CHUNK_SIZE, toCreate - created);
                StringBuilder sql = new StringBuilder(
                        "INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, "
                                + "birth_date, grade_level, status) VALUES ");
                List<Object> params = new ArrayList<>(chunk * 7);
                for (int i = 0; i < chunk; i++) {
                    int n = seq++;
                    boolean highSchool = (n % 2) == 0;
                    long schoolId = highSchool ? school1Id : school2Id;
                    String sisId = String.format("A-%06d", 200_000 + n);
                    String stateId = String.format("9941%06d", n);
                    String firstName = BENCH_FIRST_NAMES[n % BENCH_FIRST_NAMES.length];
                    String lastName = BENCH_LAST_NAMES[(n / BENCH_FIRST_NAMES.length) % BENCH_LAST_NAMES.length];
                    String grade = highSchool
                            ? HIGH_GRADES[n % HIGH_GRADES.length]
                            : ELEM_GRADES[n % ELEM_GRADES.length];
                    int birthYear = highSchool ? 2009 + (n % 4) : 2015 + (n % 6);
                    LocalDate birthDate = LocalDate.of(birthYear, 1 + (n % 12), 1 + (n % 28));
                    if (i > 0) {
                        sql.append(',');
                    }
                    sql.append("(?,?,?,?,?,?,?,N'active')");
                    params.add(schoolId);
                    params.add(sisId);
                    params.add(stateId);
                    params.add(firstName);
                    params.add(lastName);
                    params.add(birthDate);
                    params.add(grade);
                }
                jdbc.update(sql.toString(), params.toArray());
                created += chunk;
            }
            jdbc.update("""
                            INSERT INTO dbo.enrollments
                                (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                            SELECT s.id, s.school_id, ?, s.grade_level, ?, N'active', 1, N'home', 1.00
                            FROM dbo.students s
                            WHERE NOT EXISTS (SELECT 1 FROM dbo.enrollments e WHERE e.student_id = s.id)
                            """, schoolYearId, YEAR_START);
        });
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        log.info("Benchmark seed ready in {}: added {} students + enrollments (total {}) in {} ms",
                district.slug(), toCreate, targetTotal, elapsedMs);
    }
}
