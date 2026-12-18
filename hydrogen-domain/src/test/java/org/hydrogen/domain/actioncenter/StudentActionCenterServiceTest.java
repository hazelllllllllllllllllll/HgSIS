package org.hydrogen.domain.actioncenter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hydrogen.domain.actioncenter.StudentActionCenterModels.*;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server domain tests for {@link PlainEnglishSisActionPlanner} and
 * {@link StudentActionCenterService} ({@code V079}).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StudentActionCenterServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final LocalDate BASE_DATE = LocalDate.of(2027, 4, 15);

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static PlainEnglishSisActionPlanner planner;
    private static StudentActionCenterService service;

    private static long districtId;
    private static long highSchoolId;
    private static long middleSchoolId;
    private static long currentYearId;

    private static long adminUserId;
    private static long counselorElenaId;
    private static long counselorMarcusId;
    private static long teacherUserId;
    private static long portalUserId;

    private static long studentMayaId; // HS, Grade 10, has guardian email, has portal account
    private static long studentLiamId; // HS, Grade 11, NO guardian email
    private static long studentNoahId; // MS, Grade 07, has guardian email
    private static long studentZoeId;  // HS, Grade 12, withdrawn

    @BeforeAll
    static void setUp() throws Exception {
        dbName = SharedSqlServer.createDatabase("action_center_svc");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        config.setUsername(SharedSqlServer.username());
        config.setPassword(SharedSqlServer.password());
        config.setMaximumPoolSize(8);
        ds = new HikariDataSource(config);

        new HydrogenMigrator().migrateDistrict(new TenantDescriptor(
                "ac-svc", "Oakridge Public Schools", Set.of("ac-svc.test"),
                SharedSqlServer.jdbcUrl(dbName), null, null, null, null, null,
                TenantDescriptor.STATUS_ACTIVE), ds);

        jdbc = JdbcClient.create(ds);
        planner = new PlainEnglishSisActionPlanner();
        Clock fixedClock = Clock.fixed(BASE_DATE.atTime(LocalTime.of(10, 0)).atZone(DETROIT).toInstant(), DETROIT);
        service = new StudentActionCenterService(new StudentScopeService(), planner, fixedClock);

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'oakridge', N'Oakridge Public Schools')");
        highSchoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Oakridge High')");
        middleSchoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Oakridge Middle')");

        currentYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");

        adminUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@oakridge.test', N'Jordan Reyes')");
        counselorElenaId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'elena.morales@oakridge.test', N'Elena Morales')");
        counselorMarcusId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'marcus.chen@oakridge.test', N'Marcus Chen')");
        teacherUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@oakridge.test', N'Sam Teacher')");
        portalUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'maya.alvarez@students.oakridge.test', N'Maya Alvarez')");

        assignRole(adminUserId, "district_admin", null);
        assignRole(counselorElenaId, "counselor", highSchoolId);
        assignRole(counselorMarcusId, "counselor", highSchoolId);
        assignRole(teacherUserId, "teacher", highSchoolId);

        studentMayaId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + highSchoolId + ", N'1001', N'Maya', N'Alvarez', N'10', N'active')");
        studentLiamId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + highSchoolId + ", N'1002', N'Liam', N'Brooks', N'11', N'active')");
        studentNoahId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + middleSchoolId + ", N'1003', N'Noah', N'Patel', N'07', N'active')");
        studentZoeId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + highSchoolId + ", N'1004', N'Zoe', N'Kim', N'12', N'withdrawn')");

        long guardianMayaId = insert("INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Rosa', N'Alvarez', N'rosa.alvarez@family.test')");
        long guardianNoahId = insert("INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Priya', N'Patel', N'priya.patel@family.test')");
        insert("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority) "
                + "VALUES (" + studentMayaId + ", " + guardianMayaId + ", N'Mother', 1)");
        insert("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority) "
                + "VALUES (" + studentNoahId + ", " + guardianNoahId + ", N'Mother', 1)");

        // Provision a student portal account for Maya.
        insert("INSERT INTO dbo.student_portal_accounts (student_id, user_id, email, enabled, provisioned_by_user_id) "
                + "VALUES (" + studentMayaId + ", " + portalUserId + ", N'maya.alvarez@students.oakridge.test', 1, " + adminUserId + ")");
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    @Order(1)
    void plannerParsesCompoundCommandsAndFlagsUnrecognizedFragments() {
        String compound = "Add to group Credit Recovery, assign counselor Elena Morales, "
                + "flag for counselor check-in: review math credit pace, "
                + "email guardians: Please attend Thursday progress conference, and bring laptop; "
                + "then print portal slips";

        ActionPlan plan = planner.plan(compound, 2, List.of("Elena Morales", "Marcus Chen"));

        assertThat(plan.plannerMode()).isEqualTo(PLANNER_MODE_DETERMINISTIC);
        assertThat(plan.targetCount()).isEqualTo(2);
        assertThat(plan.printableSlips()).isTrue();
        assertThat(plan.unrecognizedFragments()).isEmpty();
        assertThat(plan.steps()).hasSize(5);
        assertThat(plan.steps().get(0).actionKind()).isEqualTo(ACTION_ADD_TO_GROUP);
        assertThat(plan.steps().get(0).params()).containsEntry("groupName", "Credit Recovery");
        assertThat(plan.steps().get(1).actionKind()).isEqualTo(ACTION_ASSIGN_COUNSELOR);
        assertThat(plan.steps().get(1).params()).containsEntry("counselorName", "Elena Morales");
        assertThat(plan.steps().get(2).actionKind()).isEqualTo(ACTION_LOG_COUNSELOR_NOTE);
        assertThat(plan.steps().get(2).params()).containsEntry("note", "review math credit pace");
        assertThat(plan.steps().get(2).params()).containsEntry("topicCategory", "academic_progress");
        assertThat(plan.steps().get(3).actionKind()).isEqualTo(ACTION_QUEUE_FAMILY_NOTICE);
        assertThat(plan.steps().get(3).params().get("message"))
                .contains("Please attend Thursday progress conference, and bring laptop");
        assertThat(plan.steps().get(4).actionKind()).isEqualTo(ACTION_GENERATE_PORTAL_SLIPS);

        ActionPlan partial = planner.plan("remove from group Credit Recovery, wave magic wand", 1);
        assertThat(partial.steps()).hasSize(1);
        assertThat(partial.steps().getFirst().actionKind()).isEqualTo(ACTION_REMOVE_FROM_GROUP);
        assertThat(partial.unrecognizedFragments()).containsExactly("wave magic wand");
        assertThat(partial.warnings()).isNotEmpty();
    }

    @Test
    @Order(2)
    void permissionEnforcementAndSmartGroupsRespectSchoolScope() {
        assertThat(service.hasPermission(ds, adminUserId)).isTrue();
        assertThat(service.hasPermission(ds, counselorElenaId)).isTrue();
        assertThat(service.hasPermission(ds, teacherUserId)).isFalse();

        assertThatThrownBy(() -> service.listStudents(ds, teacherUserId, null))
                .isInstanceOf(ActionCenterException.class)
                .hasMessageContaining(PERMISSION_ACTION_CENTER);

        // District-wide smart groups.
        Map<String, Integer> allSmart = service.listSmartGroups(ds, adminUserId, null).stream()
                .collect(Collectors.toMap(SmartGroupView::key, SmartGroupView::count));
        assertThat(allSmart)
                .containsEntry(SMART_ALL_ACTIVE, 3)
                .containsEntry(SMART_NO_COUNSELOR, 3)
                .containsEntry(SMART_MISSING_GUARDIAN_EMAIL, 1) // Liam
                .containsEntry(SMART_GRADE_9_12, 2)             // Maya (10), Liam (11)
                .containsEntry(SMART_WITHDRAWN, 1);             // Zoe

        // High-school scoped smart groups exclude Noah (Middle School).
        Map<String, Integer> hsSmart = service.listSmartGroups(ds, adminUserId, highSchoolId).stream()
                .collect(Collectors.toMap(SmartGroupView::key, SmartGroupView::count));
        assertThat(hsSmart)
                .containsEntry(SMART_ALL_ACTIVE, 2)
                .containsEntry(SMART_GRADE_9_12, 2)
                .containsEntry(SMART_MISSING_GUARDIAN_EMAIL, 1)
                .containsEntry(SMART_WITHDRAWN, 1);

        assertThat(service.resolveSmartGroupStudentIds(ds, adminUserId, null, SMART_MISSING_GUARDIAN_EMAIL))
                .containsExactly(studentLiamId);
        assertThat(service.resolveSmartGroupStudentIds(ds, adminUserId, null, SMART_WITHDRAWN))
                .containsExactly(studentZoeId);
        assertThat(service.listCounselorNames(ds, highSchoolId))
                .containsExactly("Elena Morales", "Marcus Chen");
    }

    @Test
    @Order(3)
    void savedGroupCreateListAndDeleteWorkCleanly() {
        StudentGroupView created = service.createGroup(
                ds, adminUserId, "Honors Advisory", "Spring honors cohort", List.of(studentMayaId, studentLiamId));
        assertThat(created.id()).isPositive();
        assertThat(created.name()).isEqualTo("Honors Advisory");
        assertThat(created.memberCount()).isEqualTo(2);
        assertThat(created.memberStudentIds()).containsExactly(studentMayaId, studentLiamId);

        assertThatThrownBy(() -> service.createGroup(ds, adminUserId, "Honors Advisory", "", List.of()))
                .isInstanceOf(ActionCenterException.class)
                .hasMessageContaining("already exists");

        List<StudentGroupView> listed = service.listGroups(ds, adminUserId, highSchoolId);
        assertThat(listed).extracting(StudentGroupView::name).contains("Honors Advisory");

        service.deleteGroup(ds, adminUserId, created.id());
        assertThat(service.listGroups(ds, adminUserId, null))
                .extracting(StudentGroupView::name)
                .doesNotContain("Honors Advisory");
    }

    @Test
    @Order(4)
    void executePlanPerformsAllSixRealSisActionsAndAppendsRunAudit() {
        String prompt = "Add to group Credit Recovery, assign counselor Elena Morales, "
                + "flag for counselor check-in: review spring attendance, "
                + "send family notice: Please review your student's spring progress report; "
                + "print portal slips";

        ActionPlan preview = service.previewPlan(
                ds, adminUserId, highSchoolId, List.of(studentMayaId, studentLiamId), prompt);
        assertThat(preview.steps()).hasSize(5);
        assertThat(preview.targetCount()).isEqualTo(2);
        assertThat(preview.printableSlips()).isTrue();

        ExecutionResult result = service.executePlan(
                ds, adminUserId, highSchoolId, List.of(studentMayaId, studentLiamId),
                preview, "https://oakridge.hydrogen.edu");

        assertThat(result.runId()).isPositive();
        assertThat(result.status()).isEqualTo(RUN_COMPLETED);
        assertThat(result.targetCount()).isEqualTo(2);
        // 5 steps x 2 students = 10 outcomes: 9 ok + 1 skipped (Liam has no guardian email).
        assertThat(result.succeededCount()).isEqualTo(9);
        assertThat(result.skippedCount()).isEqualTo(1);
        assertThat(result.failedCount()).isZero();
        assertThat(result.slips()).hasSize(2);
        assertThat(result.slips().get(0).codeOrLink()).contains("maya.alvarez@students.oakridge.test");
        assertThat(result.slips().get(1).codeOrLink()).contains("SIS ID 1002");

        // Verify real SIS tables were mutated cleanly.
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.student_groups WHERE name = N'Credit Recovery'")
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM dbo.student_group_members m
                JOIN dbo.student_groups g ON g.id = m.group_id
                WHERE g.name = N'Credit Recovery'
                """).query(Integer.class).single()).isEqualTo(2);

        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM dbo.student_counselor_assignments
                WHERE counselor_user_id = ? AND school_year_id = ? AND active = 1 AND is_primary = 1
                """).params(counselorElenaId, currentYearId).query(Integer.class).single()).isEqualTo(2);

        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM dbo.counseling_conference_logs
                WHERE school_year_id = ? AND topic_category = N'attendance' AND recorded_by_user_id = ?
                """).params(currentYearId, adminUserId).query(Integer.class).single()).isEqualTo(2);

        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.outreach_broadcasts WHERE created_by_user_id = ?")
                .param(adminUserId).query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.outreach_deliveries WHERE status = N'queued'")
                .query(Integer.class).single()).isEqualTo(1); // Maya only; Liam skipped

        // Verify listStudents now reflects assigned counselor and portal account flag.
        List<StudentRow> students = service.listStudents(ds, adminUserId, highSchoolId);
        StudentRow maya = students.stream().filter(s -> s.studentId() == studentMayaId).findFirst().orElseThrow();
        assertThat(maya.counselorName()).isEqualTo("Elena Morales");
        assertThat(maya.hasPortalAccount()).isTrue();

        // Run a second plan that reassigns counselor to Marcus Chen and removes Liam from Credit Recovery.
        String followUpPrompt = "Assign counselor Marcus Chen and remove from group Credit Recovery";
        ActionPlan followUpPlan = service.previewPlan(ds, adminUserId, highSchoolId, List.of(studentLiamId), followUpPrompt);
        ExecutionResult followUpResult = service.executePlan(ds, adminUserId, highSchoolId, List.of(studentLiamId), followUpPlan);
        assertThat(followUpResult.status()).isEqualTo(RUN_COMPLETED);
        assertThat(followUpResult.succeededCount()).isEqualTo(2);
        assertThat(followUpResult.failedCount()).isZero();

        assertThat(jdbc.sql("""
                SELECT counselor_user_id FROM dbo.student_counselor_assignments
                WHERE student_id = ? AND school_year_id = ? AND active = 1 AND is_primary = 1 AND effective_to IS NULL
                """).params(studentLiamId, currentYearId).query(Long.class).single()).isEqualTo(counselorMarcusId);

        assertThat(jdbc.sql("""
                SELECT COUNT(*) FROM dbo.student_group_members m
                JOIN dbo.student_groups g ON g.id = m.group_id
                WHERE g.name = N'Credit Recovery'
                """).query(Integer.class).single()).isEqualTo(1);

        // Verify run history audit ledger has both runs in reverse chronological order.
        List<RunHistoryItem> runs = service.listRecentRuns(ds, adminUserId, 10);
        assertThat(runs).hasSize(2);
        assertThat(runs.getFirst().id()).isEqualTo(followUpResult.runId());
        assertThat(runs.getFirst().actorName()).isEqualTo("Jordan Reyes");
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolId);
            }
            ps.setString(3, roleKey);
            ps.executeUpdate();
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql, Statement.RETURN_GENERATED_KEYS);
            try (ResultSet keys = s.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }
}
