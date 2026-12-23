package org.hydrogen.domain.schedulebuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.schedulebuilder.ConflictMatrixEngine.RequestFact;
import org.hydrogen.domain.schedulebuilder.MasterGridService.GridSectionCard;
import org.hydrogen.domain.schedulebuilder.MasterGridService.GridSnapshot;
import org.hydrogen.domain.schedulebuilder.MasterGridService.SolverRunRecord;
import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SlotCandidate;
import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SolvableSection;
import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SolverMode;
import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SolverResult;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.AddCourseRequestInput;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.AddScenarioSectionRequest;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.CreateScenarioRequest;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.PlacementAssignment;
import org.hydrogen.domain.scheduling.SchedulingScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Pure-JVM algorithmic proofs for {@link MasterScheduleSolver} plus live SQL Server integration proofs for
 * {@link MasterGridService} and the {@code V093} schema, permissions, audit triggers, and {@code sis_query}
 * isolation across all 7 new base tables.
 */
class MasterScheduleSolverTest {

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static ScheduleBuilderService builderService;
    private static MasterGridService gridService;

    private static long schoolA;
    private static long registrarA;
    private static long counselorA;
    private static long teacherA;
    private static long teacherB;
    private static long courseCalc;
    private static long courseBand;
    private static long courseEng;
    private static long period1;
    private static long period2;
    private static long period3;
    private static final List<Long> students = new ArrayList<>();

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("master_grid_v093");
        tenant = new TenantDescriptor(
                "mg-a",
                "Master Grid A",
                Set.of("mg-a.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(tenant.jdbcUrl());
        ds.setUsername(tenant.username());
        ds.setPassword(tenant.password());
        ds.setMaximumPoolSize(6);
        jdbc = JdbcClient.create(ds);

        SchedulingScopeService scopeService = new SchedulingScopeService(new StudentScopeService());
        builderService = new ScheduleBuilderService(scopeService);
        gridService = new MasterGridService(scopeService);

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'mg-a', N'Master Grid A')", "districts");
        long yearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-2027', '2026-08-25', '2027-06-15', 1)",
                "school_years");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Cedar Ridge High')",
                "schools");

        registrarA = userWithRole("reg@mg.test", "registrar", schoolA);
        counselorA = userWithRole("coun@mg.test", "counselor", schoolA);
        teacherA = userWithRole("t1@mg.test", "teacher", schoolA);
        teacherB = userWithRole("t2@mg.test", "teacher", schoolA);

        long bellId = insert(
                "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES ("
                        + schoolA + ", " + yearId + ", N'Standard', 1)",
                "bell_schedules");
        period1 = insert(
                "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) "
                        + "VALUES (" + bellId + ", 1, N'P1', N'Period 1', '08:00', '08:55', 55, 1)",
                "bell_periods");
        period2 = insert(
                "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) "
                        + "VALUES (" + bellId + ", 2, N'P2', N'Period 2', '09:00', '09:55', 55, 2)",
                "bell_periods");
        period3 = insert(
                "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) "
                        + "VALUES (" + bellId + ", 3, N'P3', N'Period 3', '10:00', '10:55', 55, 3)",
                "bell_periods");
        insert(
                "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) "
                        + "VALUES (" + bellId + ", 4, N'P4', N'Period 4', '11:00', '11:55', 55, 4)",
                "bell_periods");

        courseCalc = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolA + ", N'APCALC', N'AP Calculus')",
                "courses");
        courseBand = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolA + ", N'BAND', N'Symphonic Band')",
                "courses");
        courseEng = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolA + ", N'ENG11', N'English 11')",
                "courses");

        for (int i = 1; i <= 6; i++) {
            students.add(studentAt(schoolA, yearId, "MG-100" + i, "Student" + i, "Rivera", "11"));
        }
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    // ---- Pure-JVM Algorithmic Proofs --------------------------------------------------------------------

    @Test
    void solverEliminatesTeacherRoomAndSingletonCollisionsWhileHonoringLocks() {
        List<SlotCandidate> slots = List.of(
                new SlotCandidate(1, "P1", null),
                new SlotCandidate(2, "P2", null),
                new SlotCandidate(3, "P3", null));

        // All 3 sections initially stacked in P1 with colliding teacher, room, and singleton requests!
        // Section 101 (APCALC) is LOCKED in P1 -> solver must leave it in P1 and move 102 & 103.
        List<SolvableSection> sections = List.of(
                new SolvableSection(101, 10, "APCALC", "AP Calculus", "01", 1, "P1", null, 50L, "Ms. Lin", "201", 25, true),
                new SolvableSection(102, 20, "BAND", "Concert Band", "01", 1, "P1", null, 50L, "Ms. Lin", "201", 25, false),
                new SolvableSection(103, 30, "CHEM", "Chemistry", "01", 1, "P1", null, 50L, "Ms. Lin", "201", 25, false));

        List<RequestFact> requests = new ArrayList<>();
        long reqId = 1;
        for (long stu = 1; stu <= 5; stu++) {
            requests.add(new RequestFact(reqId++, stu, 10, "APCALC", "AP Calculus", "primary"));
            requests.add(new RequestFact(reqId++, stu, 20, "BAND", "Concert Band", "primary"));
            requests.add(new RequestFact(reqId++, stu, 30, "CHEM", "Chemistry", "primary"));
        }

        SolverResult result = MasterScheduleSolver.solve(requests, sections, slots, SolverMode.PLACE_AND_LOAD);

        Map<Long, SolvableSection> solvedById = result.solvedSections().stream()
                .collect(Collectors.toMap(SolvableSection::sectionId, s -> s));
        assertThat(solvedById.get(101L).bellPeriodId()).isEqualTo(1L); // locked section untouched!
        assertThat(solvedById.get(102L).bellPeriodId()).isNotEqualTo(1L);
        assertThat(solvedById.get(103L).bellPeriodId()).isNotEqualTo(1L);
        assertThat(solvedById.get(102L).bellPeriodId()).isNotEqualTo(solvedById.get(103L).bellPeriodId());

        assertThat(result.diagnostics().finalResourceCollisions()).isZero();
        assertThat(result.diagnostics().finalSingletonCollisions()).isZero();
        assertThat(result.seatLoadResult().placedPrimaryRequests()).isEqualTo(15);
        assertThat(result.seatLoadResult().placementRatePct()).isEqualByComparingTo(new BigDecimal("100.00"));
        assertThat(result.sectionMoves()).hasSize(2);
    }

    @Test
    void exactBigDecimalLoadVarianceAndRebalanceOnlyMode() {
        List<SolvableSection> sections = List.of(
                new SolvableSection(1, 10, "ENG10", "English 10", "01", 1, "P1", null, 1L, "T1", "101", 25, false),
                new SolvableSection(2, 10, "ENG10", "English 10", "02", 2, "P2", null, 2L, "T2", "102", 25, false));

        // 14 seats in section 1, 6 seats in section 2 -> mean = 10, variance = ((4^2) + (-4^2)) / 2 = 16.00
        List<PlacementAssignment> skewed = new ArrayList<>();
        for (long s = 1; s <= 14; s++) {
            skewed.add(new PlacementAssignment(s, 1L, s));
        }
        for (long s = 15; s <= 20; s++) {
            skewed.add(new PlacementAssignment(s, 2L, s));
        }
        assertThat(MasterScheduleSolver.computeLoadVariance(sections, skewed))
                .isEqualByComparingTo(new BigDecimal("16.00"));

        // Rebalance-only keeps section periods fixed and achieves balanced 10/10 loads (0.00 variance).
        List<RequestFact> requests = new ArrayList<>();
        for (long s = 1; s <= 20; s++) {
            requests.add(new RequestFact(s, s, 10, "ENG10", "English 10", "primary"));
        }
        SolverResult rebalanced = MasterScheduleSolver.solve(
                requests, sections, List.of(new SlotCandidate(1, "P1", null), new SlotCandidate(2, "P2", null)),
                SolverMode.REBALANCE_ONLY);

        assertThat(rebalanced.sectionMoves()).isEmpty();
        assertThat(rebalanced.loadVariance()).isEqualByComparingTo(new BigDecimal("0.00"));
        assertThat(rebalanced.seatLoadResult().placementRatePct()).isEqualByComparingTo(new BigDecimal("100.00"));
    }

    // ---- Live SQL Server Integration Proofs -------------------------------------------------------------

    @Test
    void gridWorkflowLockMoveSolveAuditAndV093SchemaSecurityInvariants() {
        // Verify V093 dual-seeded permissions & sort_order 3190 / 3200.
        List<Map<String, Object>> perms = jdbc.sql("""
                        SELECT permission_key, area, sensitive, sort_order
                        FROM dbo.permissions
                        WHERE permission_key COLLATE DATABASE_DEFAULT IN (N'scheduling.flex_win', N'sped.transfer_intake')
                        ORDER BY sort_order ASC
                        """)
                .query().listOfRows();
        assertThat(perms).hasSize(2);
        assertThat(perms.get(0).get("permission_key")).isEqualTo("scheduling.flex_win");
        assertThat(perms.get(0).get("sort_order")).isEqualTo(3190);
        assertThat(perms.get(1).get("permission_key")).isEqualTo("sped.transfer_intake");
        assertThat(perms.get(1).get("sort_order")).isEqualTo(3200);
        assertThat(perms.get(1).get("sensitive")).isEqualTo(true);

        // Verify ai_usage_ledger allows new feature codes block_report and iep_intake.
        jdbc.sql("""
                        INSERT INTO dbo.ai_usage_ledger (user_id, feature, model_id, input_tokens, output_tokens, estimated_cost_micros, status)
                        VALUES (?, N'block_report', N'anthropic.claude', 100, 50, 1200, N'succeeded'),
                               (?, N'iep_intake', N'anthropic.claude', 200, 80, 2400, N'succeeded')
                        """)
                .params(registrarA, registrarA)
                .update();

        // Add primary course requests for all 6 students across APCALC, BAND, ENG11.
        for (long sid : students) {
            builderService.addCourseRequest(ds, registrarA, new AddCourseRequestInput(schoolA, sid, courseCalc, "primary", null));
            builderService.addCourseRequest(ds, registrarA, new AddCourseRequestInput(schoolA, sid, courseBand, "primary", null));
            builderService.addCourseRequest(ds, registrarA, new AddCourseRequestInput(schoolA, sid, courseEng, "primary", null));
        }

        // Create scenario with colliding sections all in Period 1.
        long scenId = builderService.createScenario(ds, registrarA, new CreateScenarioRequest(schoolA, null, "Grid Solver 2026"));
        long calcSecId = builderService.addScenarioSection(ds, registrarA, scenId,
                new AddScenarioSectionRequest(courseCalc, "01", period1, null, teacherA, "301", 20));
        long bandSecId = builderService.addScenarioSection(ds, registrarA, scenId,
                new AddScenarioSectionRequest(courseBand, "01", period1, null, teacherA, "301", 20));
        long eng1SecId = builderService.addScenarioSection(ds, registrarA, scenId,
                new AddScenarioSectionRequest(courseEng, "01", period1, null, teacherB, "302", 20));
        long eng2SecId = builderService.addScenarioSection(ds, registrarA, scenId,
                new AddScenarioSectionRequest(courseEng, "02", period1, null, teacherB, "302", 20));

        // Counselor can view snapshot (canEdit = false) but cannot mutate.
        GridSnapshot counselorSnap = gridService.getGridSnapshot(ds, counselorA, scenId).orElseThrow();
        assertThat(counselorSnap.canEdit()).isFalse();
        assertThat(counselorSnap.periods()).hasSize(4);
        assertThat(counselorSnap.teacherLanes()).hasSize(2);
        assertThat(counselorSnap.roomLanes()).hasSize(2);
        assertThat(counselorSnap.sections()).allMatch(GridSectionCard::hasCollision);

        assertThatThrownBy(() -> gridService.toggleSectionLock(ds, counselorA, scenId, calcSecId, true))
                .isInstanceOf(SecurityException.class);

        // Lock APCALC in P1 -> moving locked section must fail!
        GridSectionCard lockedCard = gridService.toggleSectionLock(ds, registrarA, scenId, calcSecId, true);
        assertThat(lockedCard.locked()).isTrue();
        assertThatThrownBy(() -> gridService.moveSection(ds, registrarA, scenId, calcSecId, period2, null, teacherA, "301"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("locked");

        // Move unlocked ENG11-02 manually to P3 -> succeeds.
        GridSectionCard movedManual = gridService.moveSection(ds, registrarA, scenId, eng2SecId, period3, null, teacherB, "302");
        assertThat(movedManual.bellPeriodId()).isEqualTo(period3);

        // Run algorithmic solver -> keeps APCALC locked in P1, resolves all collisions, loads 18/18 primary requests!
        SolverRunRecord run = gridService.runSolverAndPersist(ds, registrarA, scenId, SolverMode.PLACE_AND_LOAD);
        assertThat(run.runId()).isGreaterThan(0);
        assertThat(run.primaryTotal()).isEqualTo(18);
        assertThat(run.primaryPlaced()).isEqualTo(18);
        assertThat(run.placementRatePct()).isEqualByComparingTo(new BigDecimal("100.00"));
        assertThat(run.diagnostics().finalResourceCollisions()).isZero();
        assertThat(run.diagnostics().finalSingletonCollisions()).isZero();
        assertThat(run.loadVariance()).isEqualByComparingTo(new BigDecimal("0.00"));

        // Verify persisted grid snapshot & solver run audit history.
        GridSnapshot after = gridService.getGridSnapshot(ds, registrarA, scenId).orElseThrow();
        assertThat(after.latestSolverRun()).isNotNull();
        assertThat(after.latestSolverRun().id()).isEqualTo(run.runId());
        GridSectionCard calcAfter = after.sections().stream().filter(s -> s.id() == calcSecId).findFirst().orElseThrow();
        GridSectionCard bandAfter = after.sections().stream().filter(s -> s.id() == bandSecId).findFirst().orElseThrow();
        GridSectionCard eng1After = after.sections().stream().filter(s -> s.id() == eng1SecId).findFirst().orElseThrow();
        assertThat(calcAfter.bellPeriodId()).isEqualTo(period1);
        assertThat(bandAfter.bellPeriodId()).isNotEqualTo(period1);
        assertThat(eng1After.hasCollision()).isFalse();

        int solverAuditRows = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'scenario_solver_runs' AND record_id = ? AND actor_user_id = ?
                        """)
                .params(run.runId(), registrarA)
                .query(Integer.class)
                .single();
        assertThat(solverAuditRows).isGreaterThan(0);

        // Verify sis_query DENY (SQL Server error 229) on ALL 7 new V093 base tables.
        SisQueryRunner runner = new SisQueryRunner();
        List<String> deniedTables = List.of(
                "dbo.scenario_solver_runs",
                "dbo.flex_win_blocks",
                "dbo.flex_win_offerings",
                "dbo.flex_win_signups",
                "dbo.visual_report_specs",
                "dbo.ai_numeric_verifications",
                "dbo.transfer_iep_intake_drafts");
        for (String table : deniedTables) {
            assertThatThrownBy(() -> runner.queryAsUser(
                            tenant, registrarA, "SELECT TOP (1) * FROM " + table, Duration.ofSeconds(5)))
                    .as("sis_query must be denied on %s", table)
                    .hasCauseInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e.getCause()).getErrorCode()).isEqualTo(229));
        }
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + email + "')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(uid, schoolId, roleKey)
                .update();
        return uid;
    }

    private static long studentAt(long schoolId, long yearId, String sisId, String first, String last, String grade) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level) VALUES ("
                        + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'" + grade + "')",
                "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary) VALUES (?, ?, ?, '2026-08-25', 1)")
                .params(sid, schoolId, yearId)
                .update();
        return sid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT CAST(IDENT_CURRENT(?) AS BIGINT)")
                .param("dbo." + table)
                .query(Long.class)
                .single();
    }
}
