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
                            new SeedUser("host.teacher@a.test", "Alex HostTeacher", "teacher", "Lakeview Career Center")),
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
    private HikariDataSource controlPool;
    private HikariDataSource opsPool;

    DevSeedRunner(String serverUrl, String username, String password) {
        this(serverUrl, username, password, 0, "");
    }

    DevSeedRunner(String serverUrl, String username, String password, int seedCount) {
        this(serverUrl, username, password, seedCount, "");
    }

    /**
     * @param serverUrl a SQL Server JDBC URL that names no database, such as
     *     {@code jdbc:sqlserver://localhost:1433;encrypt=true;trustServerCertificate=true}
     * @param seedCount optional total student target in District A for latency benchmarking (0 disables bulk seed)
     * @param dbPrefix optional database-name prefix ({@code [a-z0-9_]{0,24}}) for isolated test runs
     */
    DevSeedRunner(String serverUrl, String username, String password, int seedCount, String dbPrefix) {
        this.serverUrl = Objects.requireNonNull(serverUrl, "serverUrl");
        this.username = Objects.requireNonNull(username, "username");
        this.password = Objects.requireNonNull(password, "password");
        this.seedCount = Math.max(0, seedCount);
        String prefix = dbPrefix == null ? "" : dbPrefix.trim();
        if (!DB_PREFIX_PATTERN.matcher(prefix).matches()) {
            throw new IllegalArgumentException("dbPrefix must match [a-z0-9_]{0,24}, was: " + prefix);
        }
        this.dbPrefix = prefix;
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
