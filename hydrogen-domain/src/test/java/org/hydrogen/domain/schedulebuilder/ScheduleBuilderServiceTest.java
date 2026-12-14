package org.hydrogen.domain.schedulebuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.*;
import org.hydrogen.domain.scheduling.SchedulingScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proofs for V016 Master Schedule Builder:
 * <ul>
 *   <li>Course request collection, draft scenario sections, teacher/room collision blocking publish;</li>
 *   <li>Automated seat loader persisting {@code dbo.scenario_placements} and exact {@code placement_rate_pct};</li>
 *   <li>Atomic {@link ScheduleBuilderService#publishScenario} promoting into live {@code dbo.sections},
 *       {@code dbo.section_teachers}, and {@code dbo.student_schedules} while preventing double-publish;</li>
 *   <li>Audit trigger writes and {@code sis_query} isolation (error 229 on base tables, scoped reporting views).</li>
 * </ul>
 */
class ScheduleBuilderServiceTest {

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static ScheduleBuilderService service;

    private static long schoolA;
    private static long registrarA;
    private static long counselorA;
    private static long teacherA;
    private static long teacherB;
    private static long courseAlg;
    private static long courseEng;
    private static long period1;
    private static long period2;
    private static long student1;
    private static long student2;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("schedbld_domain");
        tenant = new TenantDescriptor(
                "sb-a", "Schedule Builder A", java.util.Set.of("sb-a.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(tenant.jdbcUrl());
        ds.setUsername(tenant.username());
        ds.setPassword(tenant.password());
        ds.setMaximumPoolSize(6);
        jdbc = JdbcClient.create(ds);

        service = new ScheduleBuilderService(new SchedulingScopeService(new StudentScopeService()));

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'sb-a', N'Schedule Builder A')", "districts");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-2027', '2026-08-25', '2027-06-15', 1)", "school_years");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Alder High')", "schools");

        registrarA = userWithRole("reg@sb.test", "registrar", schoolA);
        counselorA = userWithRole("counselor@sb.test", "counselor", schoolA);
        teacherA = userWithRole("teacher1@sb.test", "teacher", schoolA);
        teacherB = userWithRole("teacher2@sb.test", "teacher", schoolA);

        long bellId = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES (" + schoolA + ", " + yearId + ", N'Regular', 1)", "bell_schedules");
        period1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) VALUES (" + bellId + ", 1, N'P1', N'Period 1', '08:00', '08:55', 55, 1)", "bell_periods");
        period2 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) VALUES (" + bellId + ", 2, N'P2', N'Period 2', '09:00', '09:55', 55, 2)", "bell_periods");

        courseAlg = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES (" + districtId + ", " + schoolA + ", N'ALG1', N'Algebra I')", "courses");
        courseEng = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES (" + districtId + ", " + schoolA + ", N'ENG10', N'English 10')", "courses");

        student1 = studentAt(schoolA, yearId, "SB-1001", "Maya", "Solis", "10");
        student2 = studentAt(schoolA, yearId, "SB-1002", "Liam", "Chen", "10");
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void fullWorkflowCollisionGuardAutoLoadAtomicPublishAndSisQueryIsolation() {
        // Teacher denied; counselor can view but cannot create scenarios.
        assertThatThrownBy(() -> service.listScenarios(ds, teacherA, null)).isInstanceOf(SecurityException.class);
        assertThat(service.listScenarios(ds, counselorA, null)).isEmpty();
        assertThatThrownBy(() -> service.createScenario(ds, counselorA, new CreateScenarioRequest(schoolA, null, "No")))
                .isInstanceOf(SecurityException.class);

        // Registrar adds course requests for both students.
        service.addCourseRequest(ds, registrarA, new AddCourseRequestInput(schoolA, student1, courseAlg, "primary", null));
        service.addCourseRequest(ds, registrarA, new AddCourseRequestInput(schoolA, student1, courseEng, "primary", null));
        service.addCourseRequest(ds, registrarA, new AddCourseRequestInput(schoolA, student2, courseAlg, "primary", null));
        service.addCourseRequest(ds, registrarA, new AddCourseRequestInput(schoolA, student2, courseEng, "primary", null));

        // Create scenario and intentionally double-book Teacher A in Period 1 -> publish must refuse!
        long scenId = service.createScenario(ds, registrarA, new CreateScenarioRequest(schoolA, null, "Fall 2026 Master"));
        service.addScenarioSection(ds, registrarA, scenId,
                new AddScenarioSectionRequest(courseAlg, "01", period1, null, teacherA, "201", 25));
        long collidingSec = service.addScenarioSection(ds, registrarA, scenId,
                new AddScenarioSectionRequest(courseEng, "01", period1, null, teacherA, "202", 25));

        assertThatThrownBy(() -> service.publishScenario(ds, registrarA, scenId, LocalDate.of(2026, 9, 1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("collision");

        // Resolve collision: move ENG10 to Period 2 with Teacher B.
        service.deleteScenarioSection(ds, registrarA, scenId, collidingSec);
        service.addScenarioSection(ds, registrarA, scenId,
                new AddScenarioSectionRequest(courseEng, "01", period2, null, teacherB, "202", 25));

        // Run automated seat loader -> 4/4 (100.00%) placed!
        SeatLoadResult loaded = service.runSeatLoader(ds, registrarA, scenId);
        assertThat(loaded.placedPrimaryRequests()).isEqualTo(4);
        assertThat(loaded.placementRatePct()).isEqualByComparingTo(new BigDecimal("100.00"));

        // Publish atomically into live dbo.sections + dbo.section_teachers + dbo.student_schedules.
        PublishResult published = service.publishScenario(ds, registrarA, scenId, LocalDate.of(2026, 9, 1));
        assertThat(published.sectionsCreated()).isEqualTo(2);
        assertThat(published.teacherAssignmentsCreated()).isEqualTo(2);
        assertThat(published.studentSchedulesCreated()).isEqualTo(4);

        int liveSchedules = jdbc.sql("SELECT COUNT(*) FROM dbo.student_schedules WHERE status = N'active'")
                .query(Integer.class).single();
        assertThat(liveSchedules).isEqualTo(4);

        // Cannot double-publish!
        assertThatThrownBy(() -> service.publishScenario(ds, registrarA, scenId, LocalDate.of(2026, 9, 1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("published");

        // Audit trigger logged scenario changes.
        int audited = jdbc.sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'schedule_scenarios' AND record_id = ? AND actor_user_id = ?")
                .params(scenId, registrarA).query(Integer.class).single();
        assertThat(audited).isGreaterThan(0);

        // sis_query isolation: error 229 on base table, scoped rows on reporting views.
        SisQueryRunner runner = new SisQueryRunner();
        assertThatThrownBy(() -> runner.queryAsUser(
                tenant, registrarA, "SELECT * FROM dbo.schedule_scenarios", Duration.ofSeconds(5)))
                .hasCauseInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(((SQLException) e.getCause()).getErrorCode()).isEqualTo(229));

        var regScenarios = runner.queryAsUser(
                tenant, registrarA, "SELECT scenario_name, status FROM reporting.schedule_scenarios_v", Duration.ofSeconds(5));
        assertThat(regScenarios.rows()).hasSize(1);

        var teacherScenarios = runner.queryAsUser(
                tenant, teacherA, "SELECT scenario_name FROM reporting.schedule_scenarios_v", Duration.ofSeconds(5));
        assertThat(teacherScenarios.rows()).isEmpty();
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + email + "')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long studentAt(long schoolId, long yearId, String sisId, String first, String last, String grade) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'" + grade + "')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary) VALUES (?, ?, ?, '2026-08-25', 1)")
                .params(sid, schoolId, yearId).update();
        return sid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT CAST(IDENT_CURRENT(?) AS BIGINT)").param("dbo." + table).query(Long.class).single();
    }
}
