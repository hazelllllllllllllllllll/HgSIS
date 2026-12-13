package org.hydrogen;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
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
                    List.of("Alder Ridge High School", "Cedar Creek Elementary"),
                    List.of(
                            new SeedUser("admin@a.test", "Dana Admin", "district_admin", null),
                            new SeedUser("registrar.a@a.test", "Riley Registrar", "registrar", "Alder Ridge High School"),
                            new SeedUser("schooladmin.a@a.test", "Sam SchoolAdmin", "school_admin", "Alder Ridge High School"),
                            new SeedUser("staff.a@a.test", "Taylor Staff", null, null)),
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
                    List.of(new SeedUser("admin@b.test", "Devon Admin", "district_admin", null)),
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
    private HikariDataSource controlPool;
    private HikariDataSource opsPool;

    DevSeedRunner(String serverUrl, String username, String password) {
        this(serverUrl, username, password, 0);
    }

    /**
     * @param serverUrl a SQL Server JDBC URL that names no database, such as
     *     {@code jdbc:sqlserver://localhost:1433;encrypt=true;trustServerCertificate=true}
     * @param seedCount optional total student target in District A for latency benchmarking (0 disables bulk seed)
     */
    DevSeedRunner(String serverUrl, String username, String password, int seedCount) {
        this.serverUrl = Objects.requireNonNull(serverUrl, "serverUrl");
        this.username = Objects.requireNonNull(username, "username");
        this.password = Objects.requireNonNull(password, "password");
        this.seedCount = Math.max(0, seedCount);
    }

    void seed() {
        awaitServer();
        for (String database : databaseNames()) {
            createDatabaseIfMissing(database);
        }

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateControl(plain(CONTROL_DB));
        migrator.migrateOps(plain(OPS_DB));
        migrator.migrateAllDistricts(districtDescriptors(), DISTRICTS.size());

        for (SeedDistrict district : DISTRICTS) {
            registerInControlDatabase(district);
            seedDistrict(district);
            if ("district-a".equals(district.slug()) && seedCount > district.students().size()) {
                seedBenchmarkStudents(district, seedCount);
            }
        }
        log.info("Conformance seed ready: {} districts, control and ops databases migrated", DISTRICTS.size());
    }

    /** A pool on {@code hydrogen_control}; owned by this runner and closed with it. */
    synchronized HikariDataSource controlPool() {
        if (controlPool == null) {
            controlPool = pool("hydrogen-control", CONTROL_DB, 2);
        }
        return controlPool;
    }

    /** A pool on {@code hydrogen_ops}; owned by this runner and closed with it. */
    synchronized HikariDataSource opsPool() {
        if (opsPool == null) {
            opsPool = pool("hydrogen-ops", OPS_DB, 10);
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

    private static List<String> databaseNames() {
        return java.util.stream.Stream.concat(
                        java.util.stream.Stream.of(CONTROL_DB, OPS_DB),
                        DISTRICTS.stream().map(SeedDistrict::database))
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
                urlFor(district.database()), null, username, password, null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    // ---- rows ---------------------------------------------------------------------------------------

    private void registerInControlDatabase(SeedDistrict district) {
        JdbcClient control = JdbcClient.create(plain(CONTROL_DB));
        String jdbcUrl = urlFor(district.database());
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
        JdbcClient db = JdbcClient.create(plain(district.database()));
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
            throw new IllegalStateException("Expected " + district.database() + " to hold " + first.lastName()
                    + " as student 1 but found " + lastNameOfId1
                    + "; drop the database so the conformance seed can start from empty");
        }
    }

    /**
     * Batch-seeds District A up to {@code targetTotal} realistic students + open enrollments for SQL Server
     * latency proof. Uses multi-row parameterized inserts inside one transaction so 3,000 rows complete in < 5s.
     */
    private void seedBenchmarkStudents(SeedDistrict district, int targetTotal) {
        DriverManagerDataSource ds = plain(district.database());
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
