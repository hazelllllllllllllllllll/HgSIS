package org.hydrogen.domain.attendance;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Shared real SQL Server 2022 test fixture for attendance domain tests.
 */
final class AttendanceTestDb implements AutoCloseable {

    /**
     * The same definition as main's {@code SharedSqlServer} fixture (not on this branch yet): with
     * {@code testcontainers.reuse.enable=true} every module and build reuses one warm container. Never stopped here.
     */
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest").acceptLicense().withReuse(true);
    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static final String RUN = String.format("%08x", new java.security.SecureRandom().nextInt());

    static {
        SQL_SERVER.start();
    }

    private String database;
    final HikariDataSource ds;
    final long districtId;
    final long homeSchoolId;
    final long hostSchoolId;
    final long otherSchoolId;
    final long schoolYearId;
    final long termId;
    final long districtAdminUser;
    final long homeClerkUser;
    final long hostClerkUser;
    final long teacherUser;
    final long otherTeacherUser;
    final long bellScheduleHome;
    final long bellScheduleHost;
    final long period1Home;
    final long period2Home;
    final long periodBlockHost;

    private AttendanceTestDb(
            HikariDataSource ds,
            long districtId,
            long homeSchoolId,
            long hostSchoolId,
            long otherSchoolId,
            long schoolYearId,
            long termId,
            long districtAdminUser,
            long homeClerkUser,
            long hostClerkUser,
            long teacherUser,
            long otherTeacherUser,
            long bellScheduleHome,
            long bellScheduleHost,
            long period1Home,
            long period2Home,
            long periodBlockHost) {
        this.ds = ds;
        this.districtId = districtId;
        this.homeSchoolId = homeSchoolId;
        this.hostSchoolId = hostSchoolId;
        this.otherSchoolId = otherSchoolId;
        this.schoolYearId = schoolYearId;
        this.termId = termId;
        this.districtAdminUser = districtAdminUser;
        this.homeClerkUser = homeClerkUser;
        this.hostClerkUser = hostClerkUser;
        this.teacherUser = teacherUser;
        this.otherTeacherUser = otherTeacherUser;
        this.bellScheduleHome = bellScheduleHome;
        this.bellScheduleHost = bellScheduleHost;
        this.period1Home = period1Home;
        this.period2Home = period2Home;
        this.periodBlockHost = periodBlockHost;
    }

    static AttendanceTestDb create() throws SQLException {
        // The container outlives this run, so names are unique per run and dropped in close().
        String database = "att_" + RUN + "_" + DATABASES.incrementAndGet();
        try (Connection connection = DriverManager.getConnection(
                        SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl(database));
        config.setUsername(SQL_SERVER.getUsername());
        config.setPassword(SQL_SERVER.getPassword());
        config.setMaximumPoolSize(8);
        HikariDataSource ds = new HikariDataSource(config);
        new HydrogenMigrator().migrateDistrict(new TenantDescriptor(
                "att", "Attendance District", Set.of("att.test"), jdbcUrl(database),
                null, null, null, null, null, TenantDescriptor.STATUS_ACTIVE), ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'att', N'Attendance District')");
        long homeSchool = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Canton High')");
        long hostSchool = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, entity_type) VALUES ("
                + districtId + ", N'Ford Career Center', N'unique_education_provider')");
        long otherSchool = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Salem High')");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long term = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, school_id, name, code, term_kind, is_current, starts_on, ends_on) "
                + "VALUES (" + year + ", NULL, N'Fall 2026', N'S1', N'semester', 1, '2026-08-25', '2027-01-20')");

        long admin = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'admin@att.test', N'District Admin')");
        long homeClerk = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'home.clerk@att.test', N'Home Clerk')");
        long hostClerk = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'host.clerk@att.test', N'Host Clerk')");
        long teacher = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@att.test', N'Ms. Rivera')");
        long otherTeacher = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'other.teacher@att.test', N'Mr. Park')");

        assignRole(jdbc, admin, "district_admin", null);
        assignRole(jdbc, homeClerk, "attendance_clerk", homeSchool);
        assignRole(jdbc, hostClerk, "attendance_clerk", hostSchool);
        assignRole(jdbc, teacher, "teacher", homeSchool);
        assignRole(jdbc, otherTeacher, "teacher", otherSchool);

        long bellHome = insert(jdbc, "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) "
                + "VALUES (" + homeSchool + ", " + year + ", N'Regular Home', 1)");
        long bellHost = insert(jdbc, "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) "
                + "VALUES (" + hostSchool + ", " + year + ", N'CTE Blocks', 1)");

        long p1 = createPeriod(jdbc, bellHome, 1, "P1", "Period 1", LocalTime.of(8, 0), LocalTime.of(8, 50), 50, 10);
        long p2 = createPeriod(jdbc, bellHome, 2, "P2", "Period 2", LocalTime.of(9, 0), LocalTime.of(9, 50), 50, 20);
        long pBlock = createPeriod(jdbc, bellHost, 3, "CTE-PM", "Afternoon CTE Block", LocalTime.of(12, 0), LocalTime.of(14, 30), 150, 30);

        AttendanceTestDb created = new AttendanceTestDb(
                ds, districtId, homeSchool, hostSchool, otherSchool, year, term,
                admin, homeClerk, hostClerk, teacher, otherTeacher,
                bellHome, bellHost, p1, p2, pBlock);
        created.database = database;
        return created;
    }

    JdbcClient jdbc() {
        return JdbcClient.create(ds);
    }

    long createCourse(Long schoolId, String code, String title) {
        return jdbc().sql("""
                        INSERT INTO dbo.courses (district_id, school_id, course_code, title)
                        VALUES (?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(districtId, AttendanceDb.bigint(schoolId), code, title)
                .query(Long.class)
                .single();
    }

    long createSection(long schoolId, Long hostSchoolId, long courseId, String sectionNum, Long bellPeriodId, String rotationCode) {
        return jdbc().sql("""
                        INSERT INTO dbo.sections
                            (school_year_id, term_id, school_id, host_school_id, course_id, section_number,
                             bell_period_id, rotation_day_code, takes_attendance, active)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, 1);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(schoolYearId, termId, schoolId, AttendanceDb.bigint(hostSchoolId), courseId, sectionNum,
                        AttendanceDb.bigint(bellPeriodId), AttendanceDb.text(rotationCode))
                .query(Long.class)
                .single();
    }

    void assignTeacher(long sectionId, long userId, LocalDate startsOn, LocalDate endsOn, boolean active) {
        jdbc().sql("""
                        INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, ends_on, active)
                        VALUES (?, ?, N'primary', ?, ?, ?)
                        """)
                .params(sectionId, userId, AttendanceDb.date(startsOn), AttendanceDb.date(endsOn), active)
                .update();
    }

    long createStudentWithEnrollment(long schoolId, String sisId, String first, String last, String grade) {
        long studentId = jdbc().sql("""
                        INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                        VALUES (?, ?, ?, ?, ?, N'active');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(schoolId, sisId, first, last, grade)
                .query(Long.class)
                .single();
        jdbc().sql("""
                        INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary,
                                                     enrollment_role, fte, start_date, status)
                        VALUES (?, ?, ?, ?, 1, N'home', 1.00, '2026-08-25', N'active')
                        """)
                .params(studentId, schoolId, schoolYearId, grade)
                .update();
        return studentId;
    }

    void enrollInSection(long studentId, long sectionId, LocalDate startDate) {
        jdbc().sql("""
                        INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                        VALUES (?, ?, ?, N'active')
                        """)
                .params(studentId, sectionId, AttendanceDb.date(startDate))
                .update();
    }

    long createHousehold(long... studentIds) {
        long hhId = insert(jdbc(), "INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'100 Maple St', N'Canton', N'MI', N'48187')");
        for (long sid : studentIds) {
            jdbc().sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)")
                    .params(hhId, sid)
                    .update();
        }
        return hhId;
    }

    void upsertRotationDay(long schoolId, LocalDate date, boolean inSession, String dayCode, Long bellScheduleId) {
        jdbc().sql("""
                        MERGE dbo.rotation_days AS t
                        USING (SELECT ? AS school_id, ? AS calendar_date) AS s
                           ON t.school_id = s.school_id AND t.calendar_date = s.calendar_date
                        WHEN MATCHED THEN
                            UPDATE SET in_session = ?, day_code = ?, bell_schedule_id = ?
                        WHEN NOT MATCHED THEN
                            INSERT (school_id, school_year_id, calendar_date, in_session, day_code, bell_schedule_id)
                            VALUES (?, ?, ?, ?, ?, ?);
                        """)
                .params(schoolId, AttendanceDb.date(date),
                        inSession, AttendanceDb.text(dayCode), AttendanceDb.bigint(bellScheduleId),
                        schoolId, schoolYearId, AttendanceDb.date(date), inSession, AttendanceDb.text(dayCode),
                        AttendanceDb.bigint(bellScheduleId))
                .update();
    }

    /** Another period on the home school's regular bell schedule. */
    long createHomePeriod(int num, String code, LocalTime start, LocalTime end, int minutes, int sortOrder) {
        return createPeriod(jdbc(), bellScheduleHome, num, code, "Period " + code, start, end, minutes, sortOrder);
    }

    /** Ends the student's open primary enrollment on {@code lastDay} and opens one at {@code newSchool} the next day. */
    void transferStudent(long studentId, long newSchool, LocalDate lastDay) {
        jdbc().sql("UPDATE dbo.enrollments SET end_date = ?, status = N'withdrawn' WHERE student_id = ? AND end_date IS NULL")
                .params(AttendanceDb.date(lastDay), studentId)
                .update();
        jdbc().sql("""
                        INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary,
                                                     enrollment_role, fte, start_date, status)
                        VALUES (?, ?, ?, N'10', 1, N'home', 1.00, ?, N'active')
                        """)
                .params(studentId, newSchool, schoolYearId, AttendanceDb.date(lastDay.plusDays(1)))
                .update();
        jdbc().sql("UPDATE dbo.students SET school_id = ? WHERE id = ?").params(newSchool, studentId).update();
    }

    /** A user with the given built-in role at {@code schoolId} (null: district-wide). */
    long createUser(String email, String name, String roleKey, Long schoolId) {
        long id = insert(jdbc(), "INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + name + "')");
        assignRole(jdbc(), id, roleKey, schoolId);
        return id;
    }

    void endSchedule(long studentId, long sectionId, LocalDate endDate) {
        jdbc().sql("UPDATE dbo.student_schedules SET end_date = ? WHERE student_id = ? AND section_id = ?")
                .params(AttendanceDb.date(endDate), studentId, sectionId)
                .update();
    }

    String markOf(long studentId, long sectionId, LocalDate date) {
        return jdbc().sql("""
                        SELECT CONCAT(ac.code COLLATE DATABASE_DEFAULT, N'|', ar.source COLLATE DATABASE_DEFAULT, N'|',
                                      CAST(ar.clerk_locked AS NVARCHAR(1)))
                        FROM dbo.attendance_records ar
                        JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                        WHERE ar.student_id = ? AND ar.section_id = ? AND ar.attendance_date = ?
                        """)
                .params(studentId, sectionId, AttendanceDb.date(date))
                .query(String.class)
                .optional()
                .orElse(null);
    }

    /** Settings on a clock frozen at {@code date} {@code time} in America/Detroit. */
    static AttendanceSettings settingsAt(LocalDate date, LocalTime time) {
        java.time.ZoneId zone = AttendanceSettings.DEFAULT_ZONE;
        return AttendanceSettings.defaults().withClock(
                java.time.Clock.fixed(date.atTime(time).atZone(zone).toInstant(), zone));
    }

    private static long createPeriod(
            JdbcClient jdbc, long scheduleId, int num, String code, String name,
            LocalTime start, LocalTime end, int minutes, int sortOrder) {
        return jdbc.sql("""
                        INSERT INTO dbo.bell_periods
                            (bell_schedule_id, period_number, code, name, starts_at, ends_at,
                             instructional_minutes, is_attendance_period, sort_order)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(scheduleId, num, code, name, java.sql.Time.valueOf(start), java.sql.Time.valueOf(end),
                        minutes, sortOrder)
                .query(Long.class)
                .single();
    }

    private static void assignRole(JdbcClient jdbc, long userId, String roleKey, Long schoolId) {
        jdbc.sql("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                        SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?
                        """)
                .params(userId, AttendanceDb.bigint(schoolId), roleKey)
                .update();
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }

    @Override
    public void close() {
        ds.close();
        try (Connection connection = DriverManager.getConnection(
                        SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("ALTER DATABASE [" + database + "] SET SINGLE_USER WITH ROLLBACK IMMEDIATE");
            statement.execute("DROP DATABASE IF EXISTS [" + database + "]");
        } catch (SQLException e) {
            System.err.println("Could not drop test database " + database + ": " + e.getMessage());
        }
    }
}
