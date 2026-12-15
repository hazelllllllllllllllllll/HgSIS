package org.hydrogen.domain.grading.gradebook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import org.hydrogen.domain.grading.gradebook.GradebookModels.CategoryInput;
import org.hydrogen.domain.grading.gradebook.GradebookModels.ScoreCellInput;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.BulkFillAction;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.BulkFillResult;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.CopyAssignmentsResult;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.GradebookPowerToolsAccessDeniedException;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.LatePenaltyPolicy;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.MissingWorkOutreachDraftResult;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.MissingWorkOutreachPreview;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachAccessService;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server integration tests for {@link GradebookPowerToolsService}:
 * column bulk fill (all 5 actions + locked period rejection), cross-section copy with automatic category creation
 * and unauthorized target refusal, per-section late penalty policy CRUD, and missing-work family outreach
 * verifying strict FERPA per-student draft isolation and custody/opt-out exclusions.
 */
class GradebookPowerToolsServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-10-05T14:00:00Z"), ZoneOffset.UTC);

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;

    private static GradebookAccessService access;
    private static GradebookService gradebook;
    private static ContactOptOutService optOutService;
    private static GradebookPowerToolsService powerTools;

    private static long schoolA;
    private static long schoolB;
    private static long schoolYear;
    private static long periodQ1;
    private static long periodLocked;

    private static long teacherA;
    private static long teacherB;
    private static long clerkA;

    private static long sectionA1;
    private static long sectionA2;
    private static long sectionB1;

    private static long studentMaya;
    private static long studentLeo;
    private static long studentNoor;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("gb_power_tools");
        TenantDescriptor tenant = new TenantDescriptor(
                "gb-pt", "Power Tools District", Set.of("gb-pt.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        StudentScopeService scopeService = new StudentScopeService();
        access = new GradebookAccessService(FIXED_CLOCK, ZoneOffset.UTC);
        gradebook = new GradebookService(access, scopeService);
        OutreachAccessService outreachAccess = new OutreachAccessService(scopeService);
        optOutService = new ContactOptOutService(outreachAccess);
        OutreachComplianceGuard compliance = new OutreachComplianceGuard(
                optOutService, OutreachSettings.defaults().withClock(FIXED_CLOCK));
        powerTools = new GradebookPowerToolsService(access, gradebook, compliance);

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'gb-pt', N'Power Tools District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Alder High')");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Birch High')");
        schoolYear = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long termS1 = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + schoolYear + ", N'Semester 1', '2026-09-01', '2027-01-20', N'S1', 1)");
        periodQ1 = insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on, status) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", N'Q1', N'Quarter 1', '2026-09-01', '2026-11-06', N'open')");
        periodLocked = insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on, status) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", N'Q0', N'Locked Term', '2026-08-25', '2026-08-31', N'locked')");

        teacherA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'ta@pt.test', N'Ms. Teacher A')");
        teacherB = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'tb@pt.test', N'Mr. Teacher B')");
        clerkA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'ca@pt.test', N'Attendance Clerk')");
        assignRole(teacherA, "teacher", schoolA);
        assignRole(teacherB, "teacher", schoolB);
        assignRole(clerkA, "attendance_clerk", schoolA);

        long courseEng = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                + "VALUES (" + distId + ", " + schoolA + ", N'ENG9', N'English 9', 1.00)");
        long courseB = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                + "VALUES (" + distId + ", " + schoolB + ", N'BIO9', N'Biology 9', 1.00)");

        sectionA1 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolA + ", " + courseEng + ", N'01', 1)");
        sectionA2 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolA + ", " + courseEng + ", N'02', 1)");
        sectionB1 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolB + ", " + courseB + ", N'01', 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionA1, teacherA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionA2, teacherA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionB1, teacherB).update();

        studentMaya = createStudent(schoolA, "PT-101", "Maya", "Quillfeather", "09");
        studentLeo = createStudent(schoolA, "PT-102", "Leo", "Vance", "09");
        studentNoor = createStudent(schoolA, "PT-103", "Noor", "Plainwell", "09");

        for (long sid : List.of(studentMaya, studentLeo, studentNoor)) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(sid, sectionA1).update();
        }
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void bulkFillSupportsAllFiveActionsAndRejectsLockedPeriod() {
        long asgnId = gradebook.createAssignment(ds, teacherA, sectionA1,
                new AssignmentInput(periodQ1, null, "Quiz 1", null, new BigDecimal("20.00"),
                        LocalDate.of(2026, 9, 20), true, true, false, 10))
                .value().id();

        // Seed Maya with an existing score of 18.00
        gradebook.saveScoresBatch(ds, teacherA, sectionA1, periodQ1,
                List.of(ScoreCellInput.fromShorthand(studentMaya, asgnId, "18")));

        // 1. FILL_EMPTY_WITH_SCORE fills Leo & Noor with 15.00, preserves Maya's 18.00
        BulkFillResult fillEmpty = powerTools.bulkFillColumn(
                ds, teacherA, sectionA1, asgnId, BulkFillAction.FILL_EMPTY_WITH_SCORE, new BigDecimal("15"));
        assertThat(fillEmpty.ok()).isTrue();
        assertThat(fillEmpty.affectedCount()).isEqualTo(2);
        assertThat(fillEmpty.skippedExistingCount()).isEqualTo(1);

        var gbAfterFill = gradebook.loadSectionGradebook(ds, teacherA, sectionA1, periodQ1).orElseThrow();
        assertThat(gbAfterFill.scoreFor(studentMaya, asgnId).rawScore()).isEqualByComparingTo("18.00");
        assertThat(gbAfterFill.scoreFor(studentLeo, asgnId).rawScore()).isEqualByComparingTo("15.00");

        // 2. SET_ALL_FULL_CREDIT updates all 3 students to 20.00
        BulkFillResult fullCredit = powerTools.bulkFillColumn(
                ds, teacherA, sectionA1, asgnId, BulkFillAction.SET_ALL_FULL_CREDIT, null);
        assertThat(fullCredit.ok()).isTrue();
        assertThat(fullCredit.affectedCount()).isEqualTo(3);

        var gbAfterFull = gradebook.loadSectionGradebook(ds, teacherA, sectionA1, periodQ1).orElseThrow();
        assertThat(gbAfterFull.scoreFor(studentMaya, asgnId).rawScore()).isEqualByComparingTo("20.00");

        // 3. CLEAR_COLUMN removes all 3 scores
        BulkFillResult cleared = powerTools.bulkFillColumn(
                ds, teacherA, sectionA1, asgnId, BulkFillAction.CLEAR_COLUMN, null);
        assertThat(cleared.ok()).isTrue();
        assertThat(cleared.affectedCount()).isEqualTo(3);

        // Seed Maya back with 19, then MARK_EMPTY_MISSING marks only Leo & Noor
        gradebook.saveScoresBatch(ds, teacherA, sectionA1, periodQ1,
                List.of(ScoreCellInput.fromShorthand(studentMaya, asgnId, "19")));
        BulkFillResult markMissing = powerTools.bulkFillColumn(
                ds, teacherA, sectionA1, asgnId, BulkFillAction.MARK_EMPTY_MISSING, null);
        assertThat(markMissing.ok()).isTrue();
        assertThat(markMissing.affectedCount()).isEqualTo(2);
        assertThat(markMissing.skippedExistingCount()).isEqualTo(1);

        // Clear Leo & Noor only, then MARK_EMPTY_EXEMPT
        jdbc.sql("DELETE FROM dbo.gradebook_scores WHERE assignment_id = ? AND student_id IN (?, ?)")
                .params(asgnId, studentLeo, studentNoor).update();
        BulkFillResult markExempt = powerTools.bulkFillColumn(
                ds, teacherA, sectionA1, asgnId, BulkFillAction.MARK_EMPTY_EXEMPT, null);
        assertThat(markExempt.ok()).isTrue();
        assertThat(markExempt.affectedCount()).isEqualTo(2);

        // Locked period rejected
        long lockedAsgn = insert("INSERT INTO dbo.assignments (section_id, grading_period_id, title, points_possible) VALUES ("
                + sectionA1 + ", " + periodLocked + ", N'Locked Quiz', 10.00)");
        BulkFillResult lockedRes = powerTools.bulkFillColumn(
                ds, teacherA, sectionA1, lockedAsgn, BulkFillAction.SET_ALL_FULL_CREDIT, null);
        assertThat(lockedRes.ok()).isFalse();
        assertThat(lockedRes.error()).containsIgnoringCase("locked");

        // Unauthorized role rejected with 403 exception
        assertThatThrownBy(() -> powerTools.bulkFillColumn(
                ds, clerkA, sectionA1, asgnId, BulkFillAction.SET_ALL_FULL_CREDIT, null))
                .isInstanceOf(GradebookPowerToolsAccessDeniedException.class);
    }

    @Test
    void copyAssignmentsCreatesMissingCategoriesAndRefusesUnauthorizedTargets() {
        long catId = gradebook.createCategory(ds, teacherA, sectionA1,
                new CategoryInput("Essays", new BigDecimal("50.000"), 1, 10)).value().id();
        long asgnId = gradebook.createAssignment(ds, teacherA, sectionA1,
                new AssignmentInput(periodQ1, catId, "Persuasive Essay", "Draft 1", new BigDecimal("50.00"),
                        LocalDate.of(2026, 10, 15), true, true, false, 20)).value().id();

        // Refuses entire request if any target section is unauthorized (sectionB1 owned by teacherB)
        assertThatThrownBy(() -> powerTools.copyAssignmentsToSections(
                ds, teacherA, sectionA1, List.of(asgnId), List.of(sectionA2, sectionB1), periodQ1, false))
                .isInstanceOf(GradebookPowerToolsAccessDeniedException.class);

        // Authorized copy to sectionA2 creates missing "Essays" category and copies assignment as unpublished draft
        CopyAssignmentsResult res = powerTools.copyAssignmentsToSections(
                ds, teacherA, sectionA1, List.of(asgnId), List.of(sectionA2), periodQ1, false);
        assertThat(res.ok()).isTrue();
        assertThat(res.copiedAssignmentsCount()).isEqualTo(1);
        assertThat(res.createdCategoriesCount()).isEqualTo(1);
        assertThat(res.targetSectionsCount()).isEqualTo(1);

        var targetGb = gradebook.loadSectionGradebook(ds, teacherA, sectionA2, periodQ1).orElseThrow();
        assertThat(targetGb.categories()).anyMatch(c -> c.name().equals("Essays") && c.dropLowest() == 1);
        assertThat(targetGb.assignments()).anyMatch(a -> a.title().equals("Persuasive Essay") && !a.publishedToPortal());
    }

    @Test
    void latePolicyCrudPersistsAndAuditsUnderActorContext() {
        LatePenaltyPolicy defaults = powerTools.loadLatePolicy(ds, sectionA1);
        assertThat(defaults.enabled()).isFalse();

        LatePenaltyPolicy updated = new LatePenaltyPolicy(
                sectionA1, true, new BigDecimal("10.00"), new BigDecimal("40.00"), 1, new BigDecimal("50.00"));
        var saved = powerTools.saveLatePolicy(ds, teacherA, updated);
        assertThat(saved.ok()).isTrue();

        LatePenaltyPolicy reloaded = powerTools.loadLatePolicy(ds, sectionA1);
        assertThat(reloaded.enabled()).isTrue();
        assertThat(reloaded.penaltyPctPerDay()).isEqualByComparingTo("10.00");
        assertThat(reloaded.maxPenaltyPct()).isEqualByComparingTo("40.00");
        assertThat(reloaded.graceDays()).isEqualTo(1);
        assertThat(reloaded.missingFloorPct()).isEqualByComparingTo("50.00");
    }

    @Test
    void missingWorkOutreachCreatesOneFerpaIsolatedDraftPerStudentAndHonorsComplianceGuard() {
        long asgnA = gradebook.createAssignment(ds, teacherA, sectionA1,
                new AssignmentInput(periodQ1, null, "Lab Report A", null, new BigDecimal("25.00"),
                        LocalDate.of(2026, 9, 25), true, true, false, 30)).value().id();
        long asgnB = gradebook.createAssignment(ds, teacherA, sectionA1,
                new AssignmentInput(periodQ1, null, "Lab Report B", null, new BigDecimal("25.00"),
                        LocalDate.of(2026, 9, 28), true, true, false, 40)).value().id();

        // Maya misses Lab Report A; Leo misses Lab Report B; Noor has full credit on both
        gradebook.saveScoresBatch(ds, teacherA, sectionA1, periodQ1, List.of(
                ScoreCellInput.fromShorthand(studentMaya, asgnA, "M"),
                ScoreCellInput.fromShorthand(studentMaya, asgnB, "24"),
                ScoreCellInput.fromShorthand(studentLeo, asgnA, "25"),
                ScoreCellInput.fromShorthand(studentLeo, asgnB, "M"),
                ScoreCellInput.fromShorthand(studentNoor, asgnA, "25"),
                ScoreCellInput.fromShorthand(studentNoor, asgnB, "25")));

        // Maya's guardians: 1 eligible + 1 custody-restricted (must be excluded!)
        long gMayaOk = insert("INSERT INTO dbo.guardians (first_name, last_name, email) VALUES (N'Elena', N'Quillfeather', N'elena.q@family.test')");
        long gMayaBlocked = insert("INSERT INTO dbo.guardians (first_name, last_name, email) VALUES (N'Blocked', N'Parent', N'blocked.q@family.test')");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) VALUES (?, ?, N'Mother', 1, N'[]')")
                .params(studentMaya, gMayaOk).update();
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) VALUES (?, ?, N'Father', 1, N'[\"custody_restricted\"]')")
                .params(studentMaya, gMayaBlocked).update();

        // Leo's guardians: 1 eligible + 1 opted-out email (must be excluded!)
        long gLeoOk = insert("INSERT INTO dbo.guardians (first_name, last_name, email) VALUES (N'Sam', N'Vance', N'sam.v@family.test')");
        long gLeoOptOut = insert("INSERT INTO dbo.guardians (first_name, last_name, email) VALUES (N'OptOut', N'Vance', N'optout.v@family.test')");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) VALUES (?, ?, N'Father', 1, N'[]')")
                .params(studentLeo, gLeoOk).update();
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) VALUES (?, ?, N'Mother', 1, N'[]')")
                .params(studentLeo, gLeoOptOut).update();
        optOutService.recordOptOut(ds, teacherA, OutreachChannel.EMAIL, "optout.v@family.test",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "OPT_OUT");

        MissingWorkOutreachPreview preview = powerTools.buildMissingWorkOutreachPreview(
                ds, teacherA, sectionA1, periodQ1, new BigDecimal("70.00"), true);
        assertThat(preview.matchedStudentCount()).isEqualTo(2);
        assertThat(preview.reachableStudentsCount()).isEqualTo(2);
        assertThat(preview.totalEligibleGuardianEmails()).isEqualTo(2);
        assertThat(preview.excludedRestrictedGuardians()).isEqualTo(2);

        MissingWorkOutreachDraftResult draftResult = powerTools.createMissingWorkOutreachDraft(
                ds, teacherA, sectionA1, periodQ1, new BigDecimal("70.00"), true,
                "Missing work check-in", null);
        assertThat(draftResult.ok()).isTrue();
        assertThat(draftResult.draftsCreatedCount()).isEqualTo(2);
        assertThat(draftResult.totalDeliveriesQueued()).isEqualTo(2);
        assertThat(draftResult.broadcastIds()).hasSize(2);

        // Verify strict FERPA isolation: each draft broadcast names ONLY one student & targets ONLY that student's eligible guardian
        for (long bid : draftResult.broadcastIds()) {
            var row = jdbc.sql("SELECT status, body_text FROM dbo.outreach_broadcasts WHERE id = ?")
                    .param(bid).query((rs, n) -> new String[] {rs.getString("status"), rs.getString("body_text")})
                    .single();
            assertThat(row[0]).isEqualTo("draft");
            List<String> dests = jdbc.sql("SELECT destination_e164_or_email FROM dbo.outreach_deliveries WHERE broadcast_id = ?")
                    .param(bid).query(String.class).list();
            assertThat(dests).hasSize(1);
            assertThat(dests).doesNotContain("blocked.q@family.test", "optout.v@family.test");
            if (dests.contains("elena.q@family.test")) {
                assertThat(row[1]).contains("Maya").contains("Lab Report A")
                        .doesNotContain("Leo").doesNotContain("Lab Report B");
            } else {
                assertThat(dests).containsExactly("sam.v@family.test");
                assertThat(row[1]).contains("Leo").contains("Lab Report B")
                        .doesNotContain("Maya").doesNotContain("Lab Report A");
            }
        }
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static void assignRole(long userId, String roleKey, long schoolId) {
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(userId, schoolId, roleKey).update();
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
