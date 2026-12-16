package org.hydrogen.domain.discipline;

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
import org.hydrogen.domain.discipline.DisciplineModels.*;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proof for V014 Discipline &amp; Behavior:
 * <ul>
 *   <li>Incident creation, multi-action DECIMAL(5,2) removal-day accumulation (half-day precision);</li>
 *   <li>Automatic IDEA 34 CFR 300.530 Manifestation Determination Review (MDR) flagging at &gt;= 10.00 days for
 *       students with active IEPs, and non-flagging for general-education students;</li>
 *   <li>FERPA role &amp; school isolation (school_admin, sped_director vs teacher/clerk/other-school admin);</li>
 *   <li>Audit trigger writing to {@code dbo.record_changes} and {@code sis_query} isolation on
 *       {@code reporting.discipline_incidents_v} (error 229 on {@code dbo.discipline_incidents}).</li>
 * </ul>
 */
class DisciplineServiceTest {

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static DisciplineAccessService access;
    private static DisciplineService service;

    private static long schoolA;
    private static long schoolB;
    private static long schoolAdminA;
    private static long schoolAdminB;
    private static long spedDirector;
    private static long teacherA;
    private static long clerkA;
    private static long iepStudentA;
    private static long genEdStudentA;
    private static long studentB;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("disc_domain");
        tenant = new TenantDescriptor(
                "disc-a", "Disc A", java.util.Set.of("disc-a.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        jdbc = JdbcClient.create(ds);

        access = new DisciplineAccessService(new StudentScopeService());
        service = new DisciplineService(access);

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'disc-a', N'Disc A')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'Alder High')", "schools");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'Cedar Middle')", "schools");
        long year = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        schoolAdminA = userWithRole("admin.a@test", "school_admin", schoolA);
        schoolAdminB = userWithRole("admin.b@test", "school_admin", schoolB);
        spedDirector = userWithRole("sped@test", "sped_director", null);
        teacherA = userWithRole("teacher.a@test", "teacher", schoolA);
        clerkA = userWithRole("clerk.a@test", "attendance_clerk", schoolA);

        iepStudentA = studentAt(schoolA, year, "D-1001", "Maya", "Solis", "10");
        genEdStudentA = studentAt(schoolA, year, "D-1002", "Noor", "Patel", "10");
        studentB = studentAt(schoolB, year, "D-2001", "Liam", "Brooks", "08");

        jdbc.sql("""
                        INSERT INTO dbo.support_plans
                            (student_id, school_id, plan_type, status, effective_on, case_manager_user_id, created_by_user_id)
                        VALUES (?, ?, N'iep', N'active', '2026-08-25', ?, ?)
                        """)
                .params(iepStudentA, schoolA, spedDirector, spedDirector)
                .update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void ideaTenDayRemovalThresholdAutoFlagsMdrForActiveIepStudentAndNotGeneralEd() {
        long inc1 = service.createIncident(ds, schoolAdminA, new CreateIncidentRequest(
                schoolA, LocalDate.of(2026, 9, 10), "09:30", "hallway", "fighting", "major",
                false, false, "Hallway altercation between periods.", iepStudentA, "offender", null));

        // 4.50 days: below 10.00 -> no MDR yet.
        ActionRow act1 = service.addAction(ds, schoolAdminA, new AddActionRequest(
                inc1, iepStudentA, "out_of_school_suspension", new BigDecimal("4.50"),
                LocalDate.of(2026, 9, 11), LocalDate.of(2026, 9, 16), "Re-entry check-in"));
        assertThat(act1.ideaMdrRequired()).isFalse();
        assertThat(act1.removalDays()).isEqualByComparingTo("4.50");

        // 5.50 more days -> exact cumulative 10.00 -> auto-flags IDEA MDR!
        ActionRow act2 = service.addAction(ds, schoolAdminA, new AddActionRequest(
                inc1, iepStudentA, "out_of_school_suspension", new BigDecimal("5.50"),
                LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 8), "Behavior intervention review"));
        assertThat(act2.ideaMdrRequired()).isTrue();

        StudentDisciplineSummary summary = service.getStudentSummary(ds, spedDirector, iepStudentA);
        assertThat(summary.cumulativeRemovalDaysYtd()).isEqualByComparingTo("10.00");
        assertThat(summary.hasActiveSupportPlan()).isTrue();
        assertThat(summary.ideaMdrThresholdReached()).isTrue();
        assertThat(summary.openMdrCount()).isEqualTo(1);

        // Direct completeMdr bypass without a formal 2-prong SpEd MDR review is prohibited (34 CFR 300.530).
        assertThatThrownBy(() -> service.completeMdr(ds, schoolAdminA, inc1, act2.id(), LocalDate.of(2026, 10, 5)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("34 CFR 300.530");

        // Additional 1.00 removal day (cumulative 11.00 > 10.00) places action into stay-put pending_mdr_hold!
        ActionRow actHold = service.addAction(ds, schoolAdminA, new AddActionRequest(
                inc1, iepStudentA, "out_of_school_suspension", new BigDecimal("1.00"),
                LocalDate.of(2026, 10, 9), LocalDate.of(2026, 10, 9), null));
        assertThat(actHold.ideaMdrRequired()).isTrue();
        assertThat(service.getActionStatus(ds, actHold.id())).isEqualTo("pending_mdr_hold");

        // Weapon incident on IEP student triggers 45-day IAES action_status = 'iaes_45d' immediately!
        long incWeapon = service.createIncident(ds, schoolAdminA, new CreateIncidentRequest(
                schoolA, LocalDate.of(2026, 10, 12), "10:00", "hallway", "weapon_non_firearm", "safety_critical",
                false, false, "Pocket knife discovered in locker.", iepStudentA, "offender", null));
        ActionRow actIaes = service.addAction(ds, schoolAdminA, new AddActionRequest(
                incWeapon, iepStudentA, "out_of_school_suspension", new BigDecimal("3.00"),
                LocalDate.of(2026, 10, 12), LocalDate.of(2026, 10, 15), null));
        assertThat(actIaes.ideaMdrRequired()).isTrue();
        assertThat(service.getActionStatus(ds, actIaes.id())).isEqualTo("iaes_45d");

        // EL-only student (plan_type = 'el_plan') with 11.00 removal days MUST NOT be flagged as IDEA/504!
        long yearId = jdbc.sql("SELECT TOP 1 id FROM dbo.school_years WHERE is_current = 1").query(Long.class).single();
        long elStudent = studentAt(schoolA, yearId, "D-1003", "Rami", "Khoury", "10");
        jdbc.sql("""
                        INSERT INTO dbo.support_plans
                            (student_id, school_id, plan_type, status, effective_on, case_manager_user_id, created_by_user_id)
                        VALUES (?, ?, N'el_plan', N'active', '2026-08-25', ?, ?)
                        """)
                .params(elStudent, schoolA, spedDirector, spedDirector)
                .update();
        long incEl = service.createIncident(ds, schoolAdminA, new CreateIncidentRequest(
                schoolA, LocalDate.of(2026, 9, 14), null, "classroom", "disruption", "major",
                false, false, "Repeated classroom disruption.", elStudent, "offender", null));
        ActionRow actEl = service.addAction(ds, schoolAdminA, new AddActionRequest(
                incEl, elStudent, "out_of_school_suspension", new BigDecimal("11.00"),
                LocalDate.of(2026, 9, 15), LocalDate.of(2026, 9, 30), null));
        assertThat(actEl.ideaMdrRequired()).isFalse();
        assertThat(service.getActionStatus(ds, actEl.id())).isEqualTo("executed");
        assertThat(service.getStudentSummary(ds, spedDirector, elStudent).hasActiveSupportPlan()).isFalse();

        // General-ed student with 10.00 removal days does NOT trigger IDEA MDR.
        long incGen = service.createIncident(ds, schoolAdminA, new CreateIncidentRequest(
                schoolA, LocalDate.of(2026, 9, 12), null, "classroom", "vandalism", "major",
                false, false, "Damaged lab equipment.", genEdStudentA, "offender", null));
        ActionRow actGen = service.addAction(ds, schoolAdminA, new AddActionRequest(
                incGen, genEdStudentA, "out_of_school_suspension", new BigDecimal("10.00"),
                LocalDate.of(2026, 9, 13), LocalDate.of(2026, 9, 25), null));
        assertThat(actGen.ideaMdrRequired()).isFalse();

        // Audit trigger wrote record_changes rows with actor_user_id.
        Integer auditRows = jdbc.sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'discipline_incidents' AND record_id = ? AND actor_user_id = ?")
                .params(inc1, schoolAdminA).query(Integer.class).single();
        assertThat(auditRows).isGreaterThan(0);
    }

    @Test
    void enforcesRoleAndSchoolScopeAndSisQueryIsolationOnReportingView() {
        long incB = service.createIncident(ds, schoolAdminB, new CreateIncidentRequest(
                schoolB, LocalDate.of(2026, 9, 20), null, "bus", "disruption", "minor",
                false, false, "Bus aisle disruption.", studentB, "offender", null));

        // Teacher and clerk are denied.
        assertThatThrownBy(() -> service.listDesk(ds, teacherA, null)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.listDesk(ds, clerkA, null)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.getStudentSummary(ds, teacherA, iepStudentA)).isInstanceOf(SecurityException.class);

        // School A admin cannot see School B's incident.
        assertThatThrownBy(() -> service.getIncident(ds, schoolAdminA, incB)).isInstanceOf(SecurityException.class);

        // SpEd director can view both schools (read-only), but cannot create incidents.
        assertThat(service.getIncident(ds, spedDirector, incB)).isPresent();
        assertThatThrownBy(() -> service.createIncident(ds, spedDirector, new CreateIncidentRequest(
                schoolB, LocalDate.of(2026, 9, 21), null, "classroom", "disruption", "minor",
                false, false, "Unauthorized write", studentB, "offender", null)))
                .isInstanceOf(SecurityException.class);

        // sis_query is DENIED on dbo.discipline_incidents (error 229) and scoped on reporting.discipline_incidents_v.
        SisQueryRunner runner = new SisQueryRunner();
        assertThatThrownBy(() -> runner.queryAsUser(
                tenant, schoolAdminB, "SELECT * FROM dbo.discipline_incidents", Duration.ofSeconds(5)))
                .hasCauseInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(((SQLException) e.getCause()).getErrorCode()).isEqualTo(229));

        var adminBRows = runner.queryAsUser(
                tenant, schoolAdminB, "SELECT incident_id, sis_id FROM reporting.discipline_incidents_v", Duration.ofSeconds(5));
        assertThat(adminBRows.rows()).isNotEmpty();
        assertThat(adminBRows.rows()).allSatisfy(r -> assertThat(r.get("sis_id")).isEqualTo("D-2001"));

        var teacherRows = runner.queryAsUser(
                tenant, teacherA, "SELECT incident_id FROM reporting.discipline_incidents_v", Duration.ofSeconds(5));
        assertThat(teacherRows.rows()).isEmpty();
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
