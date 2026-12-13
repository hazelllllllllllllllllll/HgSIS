package org.hydrogen.domain.grading.gradebook;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AssignmentInput;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AssignmentRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.BatchSaveResult;
import org.hydrogen.domain.grading.gradebook.GradebookModels.CategoryInput;
import org.hydrogen.domain.grading.gradebook.GradebookModels.CategoryRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.MutationResult;
import org.hydrogen.domain.grading.gradebook.GradebookModels.ScoreCellInput;
import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionGradebookView;
import org.hydrogen.domain.grading.gradebook.GradebookModels.SyncMode;
import org.hydrogen.domain.grading.gradebook.GradebookModels.TermMarkSyncResult;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server ({@link SharedSqlServer}) integration tests for {@link GradebookAccessService},
 * {@link GradebookService}, and {@link TermMarkSyncService}:
 * categories & assignments CRUD, batch score persistence with {@code record_changes} actor attribution,
 * optimistic concurrency, staged {@code term_marks} sync + posted-lock refusal + unlock, cross-school denial,
 * and host-teacher hosted-section grading WITHOUT home-school profile access.
 */
class GradebookServicesTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-10-01T12:00:00Z"), ZoneOffset.UTC);

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;

    private static StudentScopeService studentScope;
    private static GradebookAccessService access;
    private static GradebookService gradebook;
    private static TermMarkSyncService termMarkSync;

    private static long schoolHome;
    private static long schoolOther;
    private static long schoolCenter;
    private static long schoolYear;
    private static long periodQ1;
    private static long periodQ2;

    private static long teacherHome;
    private static long teacherHost;
    private static long teacherOther;
    private static long adminHome;
    private static long adminOther;
    private static long viewerHome;

    private static long secHome;
    private static long secHosted;
    private static long secOther;

    private static long studentMaya;
    private static long studentLeo;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("gb_domain");
        TenantDescriptor tenant = new TenantDescriptor(
                "gb-dom", "Gradebook Domain District", Set.of("gb-dom.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new DriverManagerDataSource(SharedSqlServer.jdbcUrl(dbName),
                SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        studentScope = new StudentScopeService();
        access = new GradebookAccessService(FIXED_CLOCK, ZoneOffset.UTC);
        gradebook = new GradebookService(access, studentScope);
        termMarkSync = new TermMarkSyncService();

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'gb-dom', N'Gradebook District')");
        schoolHome = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Home High')");
        schoolOther = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Other High')");
        schoolCenter = insert("INSERT INTO dbo.schools (district_id, name, entity_type) VALUES ("
                + distId + ", N'Career Center', N'unique_education_provider')");

        schoolYear = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long termS1 = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + schoolYear + ", N'Semester 1', '2026-09-01', '2027-01-20', N'S1', 1)");
        periodQ1 = insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", N'Q1', N'Quarter 1', '2026-09-01', '2026-11-06')");
        periodQ2 = insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", N'Q2', N'Quarter 2', '2026-11-09', '2027-01-20')");

        teacherHome = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'home.t@gb.test', N'Ms. Home Teacher')");
        teacherHost = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'host.t@gb.test', N'Mr. Host Teacher')");
        teacherOther = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'other.t@gb.test', N'Ms. Other Teacher')");
        adminHome = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'home.adm@gb.test', N'Home Admin')");
        adminOther = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'other.adm@gb.test', N'Other Admin')");
        viewerHome = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'view.home@gb.test', N'ReadOnly Viewer')");

        assignRole(teacherHome, "teacher", schoolHome);
        assignRole(teacherHost, "teacher", schoolCenter);
        assignRole(teacherOther, "teacher", schoolOther);
        assignRole(adminHome, "school_admin", schoolHome);
        assignRole(adminOther, "school_admin", schoolOther);

        // Custom read-only role with gradebook.view permission.
        jdbc.sql("INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order) "
                + "VALUES (N'gradebook.view', N'Classes', N'View gradebook', N'Read-only gradebook view', 0, N'', 91)")
                .update();
        long viewerRoleId = insert("INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by) "
                + "VALUES (N'gb_viewer', N'Gradebook Viewer', 0, N'none', N'either', N'school_admins')");
        jdbc.sql("INSERT INTO dbo.role_permissions (role_id, permission_key) VALUES (?, N'gradebook.view')")
                .param(viewerRoleId).update();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) VALUES (?, ?, ?)")
                .params(viewerHome, viewerRoleId, schoolHome).update();

        long courseAlg = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits, gpa_weight_tier) "
                + "VALUES (" + distId + ", " + schoolHome + ", N'ALG2', N'Algebra 2', 1.00, N'honors')");
        long courseAuto = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                + "VALUES (" + distId + ", " + schoolHome + ", N'AUTO1', N'Auto Systems', 1.00)");
        long courseOther = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                + "VALUES (" + distId + ", " + schoolOther + ", N'BIO1', N'Biology', 1.00)");

        secHome = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolHome + ", " + courseAlg + ", N'01', 1)");
        secHosted = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, host_school_id, course_id, section_number, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolHome + ", " + schoolCenter + ", " + courseAuto + ", N'CTE1', 1)");
        secOther = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolOther + ", " + courseOther + ", N'01', 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(secHome, teacherHome).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(secHosted, teacherHost).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(secOther, teacherOther).update();

        studentMaya = createStudent(schoolHome, "G-1001", "Maya", "Rivera", "11");
        studentLeo = createStudent(schoolHome, "G-1002", "Leo", "Chen", "11");

        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentMaya, secHome).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentLeo, secHome).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentMaya, secHosted).update();
    }

    @AfterAll
    static void dropDb() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void enforcesCrossSchoolDenialAndHostTeacherBoundary() {
        // Home teacher owns secHome, denied secOther and secHosted.
        assertThat(access.canEditGradebook(ds, teacherHome, secHome)).isTrue();
        assertThat(access.canViewGradebook(ds, teacherHome, secOther)).isFalse();
        assertThat(access.canEditGradebook(ds, teacherHome, secHosted)).isFalse();

        // Cross-school admin denied secHome; home admin allowed secHome and secHosted.
        assertThat(access.canViewGradebook(ds, adminOther, secHome)).isFalse();
        assertThat(access.canEditGradebook(ds, adminHome, secHome)).isTrue();
        assertThat(access.canEditGradebook(ds, adminHome, secHosted)).isTrue();

        // Read-only viewer can view secHome, cannot edit secHome.
        assertThat(access.canViewGradebook(ds, viewerHome, secHome)).isTrue();
        assertThat(access.canEditGradebook(ds, viewerHome, secHome)).isFalse();

        // Host-school teacher CAN grade their hosted section WITHOUT gaining home-school student profile access!
        assertThat(access.canEditGradebook(ds, teacherHost, secHosted)).isTrue();
        assertThat(access.canViewGradebook(ds, teacherHost, secHome)).isFalse();
        assertThat(studentScope.canView(ds, teacherHost, studentMaya)).isFalse();

        SectionGradebookView hostedView = gradebook.loadSectionGradebook(ds, teacherHost, secHosted, periodQ1).orElseThrow();
        assertThat(hostedView.editable()).isTrue();
        assertThat(hostedView.roster()).hasSize(1);
        assertThat(hostedView.roster().get(0).studentId()).isEqualTo(studentMaya);
        assertThat(hostedView.roster().get(0).canViewProfile()).isFalse();
    }

    @Test
    void categoriesAssignmentsBatchScoresAuditAttributionAndOptimisticLockingWorkEndToEnd() {
        // Category validations
        assertThat(gradebook.createCategory(ds, teacherHome, secHome,
                new CategoryInput("Bad", new BigDecimal("105"), 0, null)).ok()).isFalse();
        assertThat(gradebook.createCategory(ds, teacherHome, secHome,
                new CategoryInput("BadDrop", new BigDecimal("50"), -1, null)).ok()).isFalse();

        MutationResult<CategoryRecord> examsRes = gradebook.createCategory(ds, teacherHome, secHome,
                new CategoryInput("Exams", new BigDecimal("60"), 0, 10));
        assertThat(examsRes.ok()).isTrue();
        MutationResult<CategoryRecord> hwRes = gradebook.createCategory(ds, teacherHome, secHome,
                new CategoryInput("Homework", new BigDecimal("40"), 1, 20));
        assertThat(hwRes.ok()).isTrue();

        // Duplicate name rejected
        assertThat(gradebook.createCategory(ds, teacherHome, secHome,
                new CategoryInput("Exams", new BigDecimal("10"), 0, null)).ok()).isFalse();

        // Assignment validations (points_possible <= 0 rejected)
        assertThat(gradebook.createAssignment(ds, teacherHome, secHome,
                new AssignmentInput(periodQ1, examsRes.value().id(), "Zero", null, BigDecimal.ZERO,
                        LocalDate.of(2026, 9, 20), false, true, false, null)).ok()).isFalse();

        MutationResult<AssignmentRecord> exam1 = gradebook.createAssignment(ds, teacherHome, secHome,
                new AssignmentInput(periodQ1, examsRes.value().id(), "Midterm", "Ch 1-3",
                        new BigDecimal("100.00"), LocalDate.of(2026, 10, 10), true, true, false, 10));
        assertThat(exam1.ok()).isTrue();
        assertThat(exam1.value().publishedToPortal()).isTrue();
        assertThat(exam1.value().publishedAt()).isNotNull();

        MutationResult<AssignmentRecord> hw1 = gradebook.createAssignment(ds, teacherHome, secHome,
                new AssignmentInput(periodQ1, hwRes.value().id(), "HW 1", null,
                        new BigDecimal("10.00"), LocalDate.of(2026, 9, 15), true, true, false, 20));
        MutationResult<AssignmentRecord> hw2 = gradebook.createAssignment(ds, teacherHome, secHome,
                new AssignmentInput(periodQ1, hwRes.value().id(), "HW 2", null,
                        new BigDecimal("10.00"), LocalDate.of(2026, 9, 22), false, true, false, 30));
        assertThat(hw1.ok()).isTrue();
        assertThat(hw2.ok()).isTrue();

        // Batch save with shorthand: Maya gets 90% on Midterm (90/100), M on HW1 (dropped!), 10 on HW2 -> 90*0.6 + 100*0.4 = 94.00% (A)
        // Leo gets 80 on Midterm, L 8 on HW1, I on HW2 -> flagged Incomplete ("I")!
        BatchSaveResult save1 = gradebook.saveScoresBatch(ds, teacherHome, secHome, periodQ1, List.of(
                ScoreCellInput.fromShorthand(studentMaya, exam1.value().id(), "90%"),
                ScoreCellInput.fromShorthand(studentMaya, hw1.value().id(), "M"),
                ScoreCellInput.fromShorthand(studentMaya, hw2.value().id(), "10"),
                ScoreCellInput.fromShorthand(studentLeo, exam1.value().id(), "80"),
                ScoreCellInput.fromShorthand(studentLeo, hw1.value().id(), "L 8"),
                ScoreCellInput.fromShorthand(studentLeo, hw2.value().id(), "I")));
        assertThat(save1.ok()).isTrue();
        assertThat(save1.savedCount()).isEqualTo(6);
        assertThat(save1.updatedGrades().get(studentMaya).percent()).isEqualByComparingTo("94.00");
        assertThat(save1.updatedGrades().get(studentMaya).letterGrade()).isEqualTo("A");
        assertThat(save1.updatedGrades().get(studentLeo).incomplete()).isTrue();
        assertThat(save1.updatedGrades().get(studentLeo).letterGrade()).isEqualTo("I");

        // Verify V009 record_changes trigger recorded actor_user_id = teacherHome via ActorContextConnection!
        Integer actorAuditRows = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'gradebook_scores' AND actor_user_id = ?
                        """)
                .param(teacherHome)
                .query(Integer.class)
                .single();
        assertThat(actorAuditRows).isGreaterThanOrEqualTo(6);

        // Idempotent re-save of identical values writes ZERO updates and ZERO new record_changes rows!
        int auditCountBefore = jdbc.sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'gradebook_scores'")
                .query(Integer.class).single();
        BatchSaveResult idempotent = gradebook.saveScoresBatch(ds, teacherHome, secHome, periodQ1, List.of(
                ScoreCellInput.fromShorthand(studentMaya, exam1.value().id(), "90")));
        assertThat(idempotent.ok()).isTrue();
        assertThat(idempotent.savedCount()).isZero();
        assertThat(idempotent.unchangedCount()).isEqualTo(1);
        int auditCountAfter = jdbc.sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'gradebook_scores'")
                .query(Integer.class).single();
        assertThat(auditCountAfter).isEqualTo(auditCountBefore);

        // Optimistic concurrency conflict detection
        Instant staleTs = Instant.parse("2020-01-01T00:00:00Z");
        BatchSaveResult conflict = gradebook.saveScoresBatch(ds, teacherHome, secHome, periodQ1, List.of(
                ScoreCellInput.fromShorthand(studentMaya, exam1.value().id(), "50", null, false, staleTs)));
        assertThat(conflict.ok()).isFalse();
        assertThat(conflict.conflict()).isTrue();

        // Confirm Maya's score was NOT overwritten on conflict
        SectionGradebookView afterConflict = gradebook.loadSectionGradebook(ds, teacherHome, secHome, periodQ1).orElseThrow();
        assertThat(afterConflict.scoreFor(studentMaya, exam1.value().id()).rawScore()).isEqualByComparingTo("90.00");

        // Stage 1: Sync term marks as DRAFT
        TermMarkSyncResult draftSync = termMarkSync.syncSectionTermMarks(ds, teacherHome, secHome, periodQ1, SyncMode.DRAFT);
        assertThat(draftSync.ok()).isTrue();
        assertThat(draftSync.syncedCount()).isEqualTo(2);
        var mayaDraft = draftSync.syncedMarks().stream().filter(m -> m.studentId() == studentMaya).findFirst().orElseThrow();
        var leoDraft = draftSync.syncedMarks().stream().filter(m -> m.studentId() == studentLeo).findFirst().orElseThrow();
        assertThat(mayaDraft.status()).isEqualTo("draft");
        assertThat(mayaDraft.percentage()).isEqualByComparingTo("94.000");
        assertThat(mayaDraft.letterGrade()).isEqualTo("A");
        assertThat(mayaDraft.gpaPoints()).isEqualByComparingTo("4.000");
        assertThat(mayaDraft.creditsEarned()).isEqualByComparingTo("1.00");
        assertThat(leoDraft.letterGrade()).isEqualTo("I");
        assertThat(leoDraft.gpaPoints()).isEqualByComparingTo("0.000");
        assertThat(leoDraft.creditsEarned()).isEqualByComparingTo("0.00");

        // Stage 2: Submit/post term marks -> transitions draft to posted
        TermMarkSyncResult postSync = termMarkSync.syncSectionTermMarks(ds, teacherHome, secHome, periodQ1, SyncMode.SUBMIT);
        assertThat(postSync.ok()).isTrue();
        var mayaPosted = postSync.syncedMarks().stream().filter(m -> m.studentId() == studentMaya).findFirst().orElseThrow();
        assertThat(mayaPosted.status()).isEqualTo("posted");
        assertThat(mayaPosted.postedByUserId()).isEqualTo(teacherHome);
        assertThat(mayaPosted.postedAt()).isNotNull();

        // Verify record_changes recorded actor_user_id on term_marks too!
        Integer tmAuditRows = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'term_marks' AND actor_user_id = ?
                        """)
                .param(teacherHome)
                .query(Integer.class)
                .single();
        assertThat(tmAuditRows).isGreaterThan(0);

        // Stage 3: Change a score and attempt sync WITHOUT unlocking -> MUST REFUSE overwrite!
        BatchSaveResult scoreChange = gradebook.saveScoresBatch(ds, teacherHome, secHome, periodQ1, List.of(
                ScoreCellInput.fromShorthand(studentMaya, exam1.value().id(), "70")));
        assertThat(scoreChange.ok()).isTrue();

        TermMarkSyncResult refused = termMarkSync.syncSectionTermMarks(ds, teacherHome, secHome, periodQ1, SyncMode.DRAFT);
        assertThat(refused.ok()).isFalse();
        assertThat(refused.refusedPostedCount()).isEqualTo(2);

        // Confirm posted term mark in DB is still 94.000 / A!
        String storedLetter = jdbc.sql("SELECT letter_grade FROM dbo.term_marks WHERE student_id = ? AND section_id = ? AND grading_period_id = ?")
                .params(studentMaya, secHome, periodQ1).query(String.class).single();
        assertThat(storedLetter).isEqualTo("A");

        // Stage 4: Unlock grading period -> overwrite now succeeds!
        assertThat(termMarkSync.unlockGradingPeriod(ds, adminHome, periodQ1, "Approved grade revision")).isTrue();
        TermMarkSyncResult afterUnlock = termMarkSync.syncSectionTermMarks(ds, teacherHome, secHome, periodQ1, SyncMode.SUBMIT);
        assertThat(afterUnlock.ok()).isTrue();
        var mayaUpdated = afterUnlock.syncedMarks().stream().filter(m -> m.studentId() == studentMaya).findFirst().orElseThrow();
        assertThat(mayaUpdated.percentage()).isEqualByComparingTo("82.000");
        assertThat(mayaUpdated.letterGrade()).isEqualTo("B-");
    }

    @Test
    void hostTeacherCanGradeHostedSectionWithoutHomeProfileAccess() {
        MutationResult<AssignmentRecord> lab = gradebook.createAssignment(ds, teacherHost, secHosted,
                new AssignmentInput(periodQ2, null, "Brake Inspection", null,
                        new BigDecimal("50.00"), LocalDate.of(2026, 11, 20), true, true, false, 10));
        assertThat(lab.ok()).isTrue();

        BatchSaveResult saved = gradebook.saveScoresBatch(ds, teacherHost, secHosted, periodQ2, List.of(
                ScoreCellInput.fromShorthand(studentMaya, lab.value().id(), "48")));
        assertThat(saved.ok()).isTrue();
        assertThat(saved.updatedGrades().get(studentMaya).percent()).isEqualByComparingTo("96.00");
        assertThat(saved.updatedGrades().get(studentMaya).letterGrade()).isEqualTo("A");

        // Host teacher still cannot view Maya's home-school profile!
        assertThat(studentScope.canView(ds, teacherHost, studentMaya)).isFalse();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) {
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(userId, GradebookDb.bigint(schoolId), roleKey).update();
    }

    private static long createStudent(long schoolId, String sisId, String first, String last, String grade) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'" + grade + "', N'active')");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) "
                + "VALUES (?, ?, ?, ?, '2026-08-25', N'active', 1, N'home', 1.00)")
                .params(sid, schoolId, schoolYear, grade).update();
        return sid;
    }
}
