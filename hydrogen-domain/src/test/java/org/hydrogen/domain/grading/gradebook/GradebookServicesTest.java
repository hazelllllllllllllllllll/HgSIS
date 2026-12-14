package org.hydrogen.domain.grading.gradebook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeout;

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
    private static long distId;
    private static long termS1;
    private static long courseAlgId;
    private static int seq;

    private static long teacherHome;
    private static long teacherHost;
    private static long teacherOther;
    private static long adminHome;
    private static long adminOther;
    private static long aideHome;
    private static long clerkHome;
    private static long staffHome;
    private static long adminDistrict;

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
        termMarkSync = new TermMarkSyncService(access);

        distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'gb-dom', N'Gradebook District')");
        schoolHome = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Home High')");
        schoolOther = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Other High')");
        schoolCenter = insert("INSERT INTO dbo.schools (district_id, name, entity_type) VALUES ("
                + distId + ", N'Career Center', N'unique_education_provider')");

        schoolYear = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        termS1 = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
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
        aideHome = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'aide.home@gb.test', N'Aide Home')");
        clerkHome = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'clerk.home@gb.test', N'Clerk Home')");
        staffHome = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'staff.home@gb.test', N'Staff Home')");
        adminDistrict = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'district.adm@gb.test', N'District Admin')");

        assignRole(teacherHome, "teacher", schoolHome);
        assignRole(teacherHost, "teacher", schoolCenter);
        assignRole(teacherOther, "teacher", schoolOther);
        assignRole(adminHome, "school_admin", schoolHome);
        assignRole(adminOther, "school_admin", schoolOther);
        assignRole(aideHome, "teacher", schoolHome);
        // V004 roles only: an attendance clerk (holds sections.view_any) and a counselor stand in for other staff.
        assignRole(clerkHome, "attendance_clerk", schoolHome);
        assignRole(staffHome, "counselor", schoolHome);
        assignRole(adminDistrict, "district_admin", null);

        long courseAlg = courseAlgId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits, gpa_weight_tier) "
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
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'aide', '2026-08-25', 1)")
                .params(secHome, aideHome).update();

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

        // An assigned aide can view secHome read-only, but cannot edit it.
        assertThat(access.canViewGradebook(ds, aideHome, secHome)).isTrue();
        assertThat(access.canEditGradebook(ds, aideHome, secHome)).isFalse();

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
        assertThat(termMarkSync.unlockGradingPeriod(ds, adminDistrict, periodQ1, "Approved grade revision")).isTrue();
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

    // ---- M3-2 audit hardening ---------------------------------------------------------------------------

    @Test
    void permissionsUseOnlySeededV004KeysAndAideIsReadOnly() throws Exception {
        for (String phantom : List.of("gradebook.view", "gradebook.edit")) {
            Integer seeded = jdbc.sql("SELECT COUNT(*) FROM dbo.permissions WHERE permission_key = ?")
                    .param(phantom).query(Integer.class).single();
            assertThat(seeded).as(phantom + " is not a V004 permission").isZero();
        }
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.permissions WHERE permission_key = N'gradebook.cover'")
                .query(Integer.class).single()).isEqualTo(1);
        String source = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/org/hydrogen/domain/grading/gradebook/GradebookAccessService.java"));
        assertThat(source).doesNotContain("gradebook.view").doesNotContain("gradebook.edit");

        // Aide: view yes, edit no (scores, categories, assignments, term marks all gate on canEditGradebook).
        assertThat(access.canViewGradebook(ds, aideHome, secHome)).isTrue();
        assertThat(access.canEditGradebook(ds, aideHome, secHome)).isFalse();
        assertThat(gradebook.loadSectionGradebook(ds, aideHome, secHome, periodQ1).orElseThrow().editable()).isFalse();

        // Staff (counselor) and attendance clerk (sections.view_any) get nothing from the gradebook.
        for (long outsider : new long[] {staffHome, clerkHome}) {
            assertThat(access.canViewGradebook(ds, outsider, secHome)).isFalse();
            assertThat(access.canEditGradebook(ds, outsider, secHome)).isFalse();
        }
        // Registrar and district admin hold gradebook.cover.
        assertThat(access.canEditGradebook(ds, adminDistrict, secHome)).isTrue();
        assertThat(access.canEditGradebook(ds, adminDistrict, secOther)).isTrue();
    }

    @Test
    void accessibleSectionsListsEditableAndReadOnlyEntriesOnly() {
        var teacherList = gradebook.listAccessibleSections(ds, teacherHome);
        assertThat(teacherList).extracting(s -> s.section().sectionId()).contains(secHome).doesNotContain(secOther);
        assertThat(teacherList.stream().filter(s -> s.section().sectionId() == secHome).findFirst().orElseThrow().editable())
                .isTrue();

        var aideList = gradebook.listAccessibleSections(ds, aideHome);
        assertThat(aideList).extracting(s -> s.section().sectionId()).containsExactly(secHome);
        assertThat(aideList.get(0).editable()).isFalse();

        assertThat(gradebook.listAccessibleSections(ds, clerkHome)).isEmpty();
        assertThat(gradebook.listAccessibleSections(ds, staffHome)).isEmpty();
        assertThat(gradebook.listAccessibleSections(ds, 0)).isEmpty();

        var adminList = gradebook.listAccessibleSections(ds, adminHome);
        assertThat(adminList).extracting(s -> s.section().sectionId()).contains(secHome, secHosted).doesNotContain(secOther);
    }

    @Test
    void hostileNumbersNeverPersistOrThrowFromServices() {
        long section = newSection("H1", teacherHome, studentMaya);
        long period = newPeriod("HN", "open", null);

        // 0.001 rounds to 0.00 in DECIMAL(8,2): it must be refused, not persisted as a zero-point assignment.
        for (BigDecimal bad : List.of(new BigDecimal("0.001"), new BigDecimal("0.004"), BigDecimal.ZERO,
                new BigDecimal("-1"), new BigDecimal("1E+20000000"), new BigDecimal("1E-20000000"),
                new BigDecimal("1000000"))) {
            MutationResult<AssignmentRecord> r = assertTimeout(java.time.Duration.ofSeconds(5), () ->
                    gradebook.createAssignment(ds, teacherHome, section, new AssignmentInput(
                            period, null, "Bad", null, bad, null, false, true, false, null)));
            assertThat(r.ok()).as("points " + bad).isFalse();
        }
        assertThat(gradebook.createAssignment(ds, teacherHome, section, new AssignmentInput(
                period, null, "Tiny ok", null, new BigDecimal("0.005"), null, false, true, false, null)).ok())
                .as("0.005 rounds to 0.01").isTrue();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.assignments WHERE section_id = ? AND points_possible <= 0")
                .param(section).query(Integer.class).single()).isZero();

        // Category weights get the same bounded rounding.
        for (BigDecimal bad : List.of(new BigDecimal("1E+20000000"), new BigDecimal("1E-20000000"),
                new BigDecimal("100.0004").add(new BigDecimal("0.001")))) {
            assertThat(assertTimeout(java.time.Duration.ofSeconds(5), () ->
                    gradebook.createCategory(ds, teacherHome, section, new CategoryInput("W" + bad.scale(), bad, 0, null))).ok())
                    .as("weight " + bad).isFalse();
        }

        MutationResult<AssignmentRecord> quiz = gradebook.createAssignment(ds, teacherHome, section, new AssignmentInput(
                period, null, "Quiz", null, new BigDecimal("10.00"), null, false, true, false, null));
        // An explicit BigDecimal score with a hostile exponent fails the batch cleanly.
        BatchSaveResult hostile = assertTimeout(java.time.Duration.ofSeconds(5), () ->
                gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(ScoreCellInput.fromExplicit(
                        studentMaya, quiz.value().id(), new BigDecimal("1E+20000000"), ScoreStatus.SCORED, null, false, null))));
        assertThat(hostile.ok()).isFalse();
        assertThat(hostile.conflict()).isFalse();
        // Shorthand carrying a 40k-character late string or scientific notation fails cleanly too.
        for (String text : List.of("1".repeat(40_000) + "L", "L " + "9".repeat(40_000), "1e20000000", "1e-20000000")) {
            BatchSaveResult r = assertTimeout(java.time.Duration.ofSeconds(5), () ->
                    gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                            ScoreCellInput.fromShorthand(studentMaya, quiz.value().id(), text))));
            assertThat(r.ok()).as("shorthand of " + text.length() + " chars").isFalse();
        }
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.gradebook_scores WHERE assignment_id = ?")
                .param(quiz.value().id()).query(Integer.class).single()).isZero();
    }

    @Test
    void batchSaveIsAtomicRoundTripsEveryCellAndRejectsDuplicatesAndFloods() throws Exception {
        long section = newSection("A1", teacherHome, studentMaya, studentLeo);
        long period = newPeriod("AT", "open", null);
        long quiz = gradebook.createAssignment(ds, teacherHome, section, new AssignmentInput(
                period, null, "Quiz", null, new BigDecimal("100.00"), null, false, true, false, null)).value().id();

        BatchSaveResult first = gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                ScoreCellInput.fromShorthand(studentMaya, quiz, "85")));
        assertThat(first.ok()).isTrue();
        Instant ts1 = first.cells().get(0).score().updatedAt();
        assertThat(ts1).isNotNull();

        // Unchanged cell round trip: typing 85.0 over a stored 85 changes nothing, yet the server still returns the
        // cell with its value and version stamp, so the grid can never blank it.
        BatchSaveResult unchanged = gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                ScoreCellInput.fromShorthand(studentMaya, quiz, "85.0", null, false, ts1),
                ScoreCellInput.fromShorthand(studentLeo, quiz, "")));
        assertThat(unchanged.ok()).isTrue();
        assertThat(unchanged.savedCount()).isZero();
        assertThat(unchanged.unchangedCount()).isEqualTo(2);
        assertThat(unchanged.cells()).hasSize(2);
        var mayaCell = unchanged.cells().get(0);
        assertThat(mayaCell.studentId()).isEqualTo(studentMaya);
        assertThat(mayaCell.score().displayValue()).isEqualTo("85");
        assertThat(mayaCell.score().updatedAt()).isEqualTo(ts1);
        assertThat(unchanged.cells().get(1).score()).as("Leo's cell is genuinely empty").isNull();

        // Real optimistic concurrency: a second writer moves the row; the first writer's stamp is now stale.
        BatchSaveResult second = gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                ScoreCellInput.fromShorthand(studentMaya, quiz, "90", null, false, ts1)));
        assertThat(second.ok()).isTrue();
        Instant ts2 = second.cells().get(0).score().updatedAt();
        assertThat(ts2).isAfter(ts1);
        BatchSaveResult stale = gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                ScoreCellInput.fromShorthand(studentMaya, quiz, "70", null, false, ts1)));
        assertThat(stale.ok()).isFalse();
        assertThat(stale.conflict()).isTrue();
        // A stale clear is refused too; the stored score survives.
        BatchSaveResult staleClear = gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                ScoreCellInput.fromShorthand(studentMaya, quiz, "", null, false, ts1)));
        assertThat(staleClear.conflict()).isTrue();
        // expectNoRow on a cell that now has a row is a conflict as well (a blank form cell must not wipe a new score).
        BatchSaveResult wipe = gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                ScoreCellInput.fromShorthand(studentMaya, quiz, "").expectingNoRow()));
        assertThat(wipe.conflict()).isTrue();
        assertThat(jdbc.sql("SELECT raw_score FROM dbo.gradebook_scores WHERE assignment_id = ? AND student_id = ?")
                .params(quiz, studentMaya).query(BigDecimal.class).single()).isEqualByComparingTo("90.00");

        // The guard is the UPDATE itself: two writers holding the same stamp race, exactly one wins, no 500.
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            var f1 = pool.submit(() -> {
                barrier.await();
                return gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                        ScoreCellInput.fromShorthand(studentMaya, quiz, "11", null, false, ts2)));
            });
            var f2 = pool.submit(() -> {
                barrier.await();
                return gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                        ScoreCellInput.fromShorthand(studentMaya, quiz, "22", null, false, ts2)));
            });
            BatchSaveResult r1 = f1.get(30, java.util.concurrent.TimeUnit.SECONDS);
            BatchSaveResult r2 = f2.get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(java.util.stream.Stream.of(r1, r2).filter(BatchSaveResult::ok).count()).isEqualTo(1);
            assertThat(java.util.stream.Stream.of(r1, r2).filter(BatchSaveResult::conflict).count()).isEqualTo(1);

            // Two concurrent FIRST inserts of the same cell: one wins, the other is a conflict (unique key), not a 500.
            var barrier2 = new java.util.concurrent.CyclicBarrier(2);
            var g1 = pool.submit(() -> {
                barrier2.await();
                return gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                        ScoreCellInput.fromShorthand(studentLeo, quiz, "10").expectingNoRow()));
            });
            var g2 = pool.submit(() -> {
                barrier2.await();
                return gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                        ScoreCellInput.fromShorthand(studentLeo, quiz, "20").expectingNoRow()));
            });
            BatchSaveResult q1 = g1.get(30, java.util.concurrent.TimeUnit.SECONDS);
            BatchSaveResult q2 = g2.get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(java.util.stream.Stream.of(q1, q2).filter(BatchSaveResult::ok).count()).isEqualTo(1);
            assertThat(java.util.stream.Stream.of(q1, q2).filter(BatchSaveResult::conflict).count()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        // A cleared cell comes back as an explicit empty entry.
        Instant leoTs = jdbc.sql("SELECT updated_at FROM dbo.gradebook_scores WHERE assignment_id = ? AND student_id = ?")
                .params(quiz, studentLeo).query((rs, n) -> rs.getObject(1, java.time.LocalDateTime.class)
                        .toInstant(ZoneOffset.UTC)).single();
        BatchSaveResult cleared = gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                ScoreCellInput.fromShorthand(studentLeo, quiz, "", null, false, leoTs)));
        assertThat(cleared.ok()).isTrue();
        assertThat(cleared.deletedCount()).isEqualTo(1);
        assertThat(cleared.cells()).hasSize(1);
        assertThat(cleared.cells().get(0).score()).isNull();

        // Duplicate keys and oversized batches are refused up front (a duplicate would self-conflict).
        BatchSaveResult dup = gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                ScoreCellInput.fromShorthand(studentMaya, quiz, "1"), ScoreCellInput.fromShorthand(studentMaya, quiz, "2")));
        assertThat(dup.ok()).isFalse();
        assertThat(dup.conflict()).isFalse();
        List<ScoreCellInput> flood = new java.util.ArrayList<>();
        for (int i = 0; i <= GradebookService.MAX_BATCH_CELLS; i++) {
            flood.add(ScoreCellInput.fromShorthand(studentMaya, quiz + i + 1, "1"));
        }
        BatchSaveResult tooMany = gradebook.saveScoresBatch(ds, teacherHome, section, period, flood);
        assertThat(tooMany.ok()).isFalse();
        assertThat(tooMany.error()).contains("Too many");
    }

    @Test
    void draftSyncNeverDemotesPostedOrApprovedRowsAndExtraCreditPercentagesClamp() {
        long section = newSection("T1", teacherHome, studentMaya, studentLeo);
        long period = newPeriod("TM", "open", null);
        long test = gradebook.createAssignment(ds, teacherHome, section, new AssignmentInput(
                period, null, "Test", null, new BigDecimal("100.00"), null, false, true, false, null)).value().id();
        assertThat(gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                ScoreCellInput.fromShorthand(studentMaya, test, "90"),
                ScoreCellInput.fromShorthand(studentLeo, test, "80"))).ok()).isTrue();

        assertThat(termMarkSync.syncSectionTermMarks(ds, teacherHome, section, period, SyncMode.SUBMIT).ok()).isTrue();
        assertThat(termMarkStatuses(section, period)).containsOnly("posted");

        // Unlocked period + DRAFT sync: posted rows are preserved, never demoted to draft.
        assertThat(termMarkSync.unlockGradingPeriod(ds, adminDistrict, period, "Revision window")).isTrue();
        assertThat(gradebook.saveScoresBatch(ds, teacherHome, section, period, List.of(
                ScoreCellInput.fromShorthand(studentMaya, test, "70"))).ok()).isTrue();
        TermMarkSyncResult draft = termMarkSync.syncSectionTermMarks(ds, teacherHome, section, period, SyncMode.DRAFT);
        assertThat(draft.ok()).isTrue();
        assertThat(draft.syncedCount()).isZero();
        assertThat(draft.preservedCount()).isEqualTo(2);
        assertThat(termMarkStatuses(section, period)).containsOnly("posted");
        assertThat(termMarkPercentage(section, period, studentMaya)).isEqualByComparingTo("90.000");

        // An approved row is never changed by a teacher sync, even a re-post; posted siblings are re-posted.
        jdbc.sql("UPDATE dbo.term_marks SET status = N'approved', approved_by_user_id = ?, approved_at = SYSUTCDATETIME() "
                + "WHERE section_id = ? AND grading_period_id = ? AND student_id = ?")
                .params(adminDistrict, section, period, studentLeo).update();
        TermMarkSyncResult repost = termMarkSync.syncSectionTermMarks(ds, teacherHome, section, period, SyncMode.SUBMIT);
        assertThat(repost.ok()).isTrue();
        assertThat(repost.syncedCount()).isEqualTo(1);
        assertThat(repost.preservedCount()).isEqualTo(1);
        assertThat(termMarkPercentage(section, period, studentMaya)).isEqualByComparingTo("70.000");
        assertThat(termMarkPercentage(section, period, studentLeo)).isEqualByComparingTo("80.000");
        assertThat(jdbc.sql("SELECT status FROM dbo.term_marks WHERE section_id = ? AND grading_period_id = ? AND student_id = ?")
                .params(section, period, studentLeo).query(String.class).single()).isEqualTo("approved");

        // High extra credit: (100 + 999999.99) / 100 = ~1,000,099% overflows DECIMAL(6,3); it clamps instead of 500ing.
        long ecSection = newSection("T2", teacherHome, studentMaya);
        long ecPeriod = newPeriod("EC", "open", null);
        long base = gradebook.createAssignment(ds, teacherHome, ecSection, new AssignmentInput(
                ecPeriod, null, "Base", null, new BigDecimal("100.00"), null, false, true, false, null)).value().id();
        long bonus = gradebook.createAssignment(ds, teacherHome, ecSection, new AssignmentInput(
                ecPeriod, null, "Bonus", null, new BigDecimal("10.00"), null, false, true, true, null)).value().id();
        assertThat(gradebook.saveScoresBatch(ds, teacherHome, ecSection, ecPeriod, List.of(
                ScoreCellInput.fromShorthand(studentMaya, base, "100"),
                ScoreCellInput.fromShorthand(studentMaya, bonus, "999999.99"))).ok()).isTrue();
        TermMarkSyncResult clamped = termMarkSync.syncSectionTermMarks(ds, teacherHome, ecSection, ecPeriod, SyncMode.DRAFT);
        assertThat(clamped.ok()).isTrue();
        assertThat(termMarkPercentage(ecSection, ecPeriod, studentMaya)).isEqualByComparingTo("999.999");
    }

    @Test
    void unlockNeedsGradebookCoverAtLeastAsBroadAsThePeriodAndCategoriesFollowTheLock() {
        long districtWide = newPeriod("UD", "locked", null);
        long homePeriod = newPeriod("UH", "locked", schoolHome);

        // School admins cannot reopen a district-wide period; teachers and clerks cannot reopen anything.
        for (long actor : new long[] {adminHome, adminOther, teacherHome, clerkHome, staffHome, aideHome}) {
            assertThat(access.canUnlockGradingPeriod(ds, actor, districtWide)).as("actor " + actor).isFalse();
            assertThatThrownBy(() -> termMarkSync.unlockGradingPeriod(ds, actor, districtWide, "nope"))
                    .isInstanceOf(SecurityException.class);
        }
        assertThatThrownBy(() -> termMarkSync.unlockGradingPeriod(ds, adminOther, homePeriod, "wrong school"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> termMarkSync.unlockGradingPeriod(ds, adminHome, homePeriod, "  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(termMarkSync.unlockGradingPeriod(ds, adminHome, homePeriod, "Counselor-approved fix")).isTrue();
        assertThat(termMarkSync.unlockGradingPeriod(ds, adminDistrict, districtWide, "Board-approved fix")).isTrue();

        // Category create/update/delete are refused while a period holding this section's assignments is locked,
        // whatever grading period the client claims.
        long section = newSection("L1", teacherHome, studentMaya);
        long period = newPeriod("LC", "open", null);
        long cat = gradebook.createCategory(ds, teacherHome, section, new CategoryInput("Tests", new BigDecimal("100"), 0, null))
                .value().id();
        gradebook.createAssignment(ds, teacherHome, section, new AssignmentInput(
                period, cat, "Unit test", null, new BigDecimal("50.00"), null, false, true, false, null));
        jdbc.sql("UPDATE dbo.grading_periods SET status = N'locked' WHERE id = ?").param(period).update();

        assertThat(gradebook.createCategory(ds, teacherHome, section,
                new CategoryInput("Quizzes", new BigDecimal("0"), 0, null)).ok()).isFalse();
        assertThat(gradebook.updateCategory(ds, teacherHome, section, cat,
                new CategoryInput("Tests", new BigDecimal("50"), 0, null)).ok()).isFalse();
        assertThat(gradebook.deleteCategory(ds, teacherHome, section, cat).ok()).isFalse();

        jdbc.sql("UPDATE dbo.grading_periods SET status = N'open' WHERE id = ?").param(period).update();
        assertThat(gradebook.updateCategory(ds, teacherHome, section, cat,
                new CategoryInput("Tests", new BigDecimal("50"), 0, null)).ok()).isTrue();
    }

    private static long newSection(String number, long teacher, long... students) {
        seq++;
        long section = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolHome + ", " + courseAlgId + ", N'" + number + "-" + seq + "', 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(section, teacher).update();
        for (long student : students) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(student, section).update();
        }
        return section;
    }

    private static long newPeriod(String code, String status, Long schoolId) {
        return insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, school_id, code, name, starts_on, ends_on, status) VALUES ("
                + schoolYear + ", " + termS1 + ", " + (schoolId == null ? "NULL" : schoolId) + ", N'" + code + "', N'Period " + code
                + "', '2026-09-01', '2026-11-06', N'" + status + "')");
    }

    private static List<String> termMarkStatuses(long section, long period) {
        return jdbc.sql("SELECT status FROM dbo.term_marks WHERE section_id = ? AND grading_period_id = ?")
                .params(section, period).query(String.class).list();
    }

    private static BigDecimal termMarkPercentage(long section, long period, long student) {
        return jdbc.sql("SELECT percentage FROM dbo.term_marks WHERE section_id = ? AND grading_period_id = ? AND student_id = ?")
                .params(section, period, student).query(BigDecimal.class).single();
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
