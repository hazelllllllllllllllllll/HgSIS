package org.hydrogen.domain.academics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.Types;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.academics.AcademicsModels.ClassRankDashboard;
import org.hydrogen.domain.academics.AcademicsModels.ClassRankRow;
import org.hydrogen.domain.academics.AcademicsModels.CourseDemandSummaryRow;
import org.hydrogen.domain.academics.AcademicsModels.CourseRequestWindowView;
import org.hydrogen.domain.academics.AcademicsModels.CourseRequestsDashboard;
import org.hydrogen.domain.academics.AcademicsModels.CreateCteDualCommand;
import org.hydrogen.domain.academics.AcademicsModels.CteDualCourseOption;
import org.hydrogen.domain.academics.AcademicsModels.CteVirtualDashboard;
import org.hydrogen.domain.academics.AcademicsModels.GraduationAuditDashboard;
import org.hydrogen.domain.academics.AcademicsModels.GraduationAuditRow;
import org.hydrogen.domain.academics.AcademicsModels.HonorRollDashboard;
import org.hydrogen.domain.academics.AcademicsModels.HonorRollRuleView;
import org.hydrogen.domain.academics.AcademicsModels.HonorRollStudentRow;
import org.hydrogen.domain.academics.AcademicsModels.PortalCourseRequestView;
import org.hydrogen.domain.academics.AcademicsModels.SaveCourseRequestWindowCommand;
import org.hydrogen.domain.academics.AcademicsModels.SaveHonorRollRuleCommand;
import org.hydrogen.domain.academics.AcademicsModels.StudentCourseRequestRow;
import org.hydrogen.domain.academics.AcademicsModels.StudentCteDualRow;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server domain tests for {@link AcademicsService} ({@code V057}):
 * Honor Roll rules &amp; exact {@link BigDecimal} evaluation, Class Rank standard competition ranking
 * with tie counts &amp; cohort median GPA, Batch Michigan Merit Curriculum graduation audit &amp;
 * counselor overrides, CTE CIP/PSN + Dual Enrollment + Section 21f tracking, Online Course Request
 * periods &amp; student portal submission/withdrawal, and RBAC/school-scope denial.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AcademicsServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final LocalDate BASE_DATE = LocalDate.of(2027, 3, 10);

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static AcademicsService service;

    private static long districtId;
    private static long highSchoolAId;
    private static long highSchoolBId;
    private static long currentYearId;
    private static long nextYearId;

    private static long districtAdminUser;
    private static long schoolARegistrarUser;
    private static long teacherUser;
    private static long portalParentUser;

    // 4 seniors at High School A for Honor Roll, Class Rank, and Graduation Audit.
    private static long seniorTieOneId;
    private static long seniorTieTwoId;
    private static long seniorMidId;
    private static long seniorLowId;
    // 1 ninth grader at High School A for portal course requests.
    private static long freshmanId;
    // 1 senior at High School B to verify school scoping.
    private static long schoolBSeniorId;

    private static long courseCteId;
    private static long courseDualId;
    private static long courseVirtualId;

    @BeforeAll
    static void setUp() throws Exception {
        dbName = SharedSqlServer.createDatabase("academics_svc");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        config.setUsername(SharedSqlServer.username());
        config.setPassword(SharedSqlServer.password());
        config.setMaximumPoolSize(8);
        ds = new HikariDataSource(config);

        new HydrogenMigrator().migrateDistrict(new TenantDescriptor(
                "acad-svc", "Oakridge Public Schools", Set.of("acad-svc.test"),
                SharedSqlServer.jdbcUrl(dbName), null, null, null, null, null,
                TenantDescriptor.STATUS_ACTIVE), ds);

        jdbc = JdbcClient.create(ds);
        Clock fixedClock = Clock.fixed(BASE_DATE.atTime(LocalTime.of(10, 0)).atZone(DETROIT).toInstant(), DETROIT);
        service = new AcademicsService(new StudentScopeService(), fixedClock);

        districtId = insert("INSERT INTO dbo.districts (slug, name, state_district_code) "
                + "VALUES (N'oakridge', N'Oakridge Public Schools', N'41010')");
        highSchoolAId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Oakridge High', N'02101')");
        highSchoolBId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Westview High', N'02102')");

        currentYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");
        nextYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2027-28', '2027-08-24', '2028-06-10', 0)");

        districtAdminUser = createUser("admin@acad.test", "Jordan Miles", "district_admin", null);
        schoolARegistrarUser = createUser("reg-a@acad.test", "Elena Ortiz", "registrar", highSchoolAId);
        teacherUser = createUser("teacher@acad.test", "Devon Brooks", "teacher", highSchoolAId);
        portalParentUser = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'parent@acad.test', N'Jamie Patel')");

        seniorTieOneId = createStudent(highSchoolAId, "OR-1201", "Avery", "Chen", "12", 2027);
        seniorTieTwoId = createStudent(highSchoolAId, "OR-1202", "Brooke", "Davis", "12", 2027);
        seniorMidId = createStudent(highSchoolAId, "OR-1203", "Carlos", "Gomez", "12", 2027);
        seniorLowId = createStudent(highSchoolAId, "OR-1204", "Darius", "Moore", "12", 2027);
        freshmanId = createStudent(highSchoolAId, "OR-0901", "Priya", "Patel", "09", 2030);
        schoolBSeniorId = createStudent(highSchoolBId, "WV-1201", "Hanna", "Vogel", "12", 2027);

        courseCteId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, department, credits, mmc_requirement_area) "
                + "VALUES (" + districtId + ", " + highSchoolAId + ", N'CTE210', N'Robotics & Mechatronics', N'CTE', 1.00, N'elective')");
        courseDualId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, department, credits, mmc_requirement_area) "
                + "VALUES (" + districtId + ", " + highSchoolAId + ", N'DE101', N'College Composition I', N'English', 1.00, N'ela')");
        courseVirtualId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, department, credits, mmc_requirement_area) "
                + "VALUES (" + districtId + ", NULL, N'V21F-APCS', N'AP Computer Science A (Virtual)', N'Computer Science', 1.00, N'math')");

        // Seed transcripts:
        // seniorTieOneId: 22.00 full MMC credits, unweighted 4.000, weighted 4.250 (AP + regular mix), all A's.
        seedFullMmcTranscript(seniorTieOneId, highSchoolAId, new BigDecimal("4.000"), new BigDecimal("4.250"), "A");
        // seniorTieTwoId: 22.00 full MMC credits, unweighted 4.000, weighted 4.250 (exact tie with seniorTieOneId!).
        seedFullMmcTranscript(seniorTieTwoId, highSchoolAId, new BigDecimal("4.000"), new BigDecimal("4.250"), "A");
        // seniorMidId: 4.00 credits, unweighted 3.750, weighted 3.750, has one D (disqualified from High Honors, not Honor Roll if only F disallowed).
        addTranscript(seniorMidId, highSchoolAId, "ENG12", "English 12", "ela", "12", "A", new BigDecimal("4.000"), new BigDecimal("4.000"), new BigDecimal("1.00"), new BigDecimal("1.00"));
        addTranscript(seniorMidId, highSchoolAId, "MTH12", "Pre-Calculus", "math", "12", "A", new BigDecimal("4.000"), new BigDecimal("4.000"), new BigDecimal("1.00"), new BigDecimal("1.00"));
        addTranscript(seniorMidId, highSchoolAId, "SCI12", "Physics", "science", "12", "A", new BigDecimal("4.000"), new BigDecimal("4.000"), new BigDecimal("1.00"), new BigDecimal("1.00"));
        addTranscript(seniorMidId, highSchoolAId, "SOC12", "Civics", "social_studies", "12", "D", new BigDecimal("3.000"), new BigDecimal("3.000"), new BigDecimal("1.00"), new BigDecimal("1.00"));
        // seniorLowId: 2.00 credits, unweighted 3.250, weighted 3.250, off track on MMC.
        addTranscript(seniorLowId, highSchoolAId, "ENG11", "English 11", "ela", "11", "B+", new BigDecimal("3.250"), new BigDecimal("3.250"), new BigDecimal("2.00"), new BigDecimal("2.00"));
        // schoolBSeniorId: High School B senior.
        addTranscript(schoolBSeniorId, highSchoolBId, "ENG12B", "English 12", "ela", "12", "A", new BigDecimal("4.000"), new BigDecimal("4.000"), new BigDecimal("4.00"), new BigDecimal("4.00"));
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        if (dbName != null) {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    @Order(1)
    void rbacAndSchoolScopeAreEnforced() {
        assertThat(service.canManageHonorRoll(ds, districtAdminUser)).isTrue();
        assertThat(service.canManageHonorRoll(ds, schoolARegistrarUser)).isTrue();
        assertThat(service.canManageHonorRoll(ds, teacherUser)).isFalse();

        assertThat(service.canManageGraduationAudit(ds, districtAdminUser)).isTrue();
        assertThat(service.canManageGraduationAudit(ds, schoolARegistrarUser)).isTrue();
        assertThat(service.canManageGraduationAudit(ds, teacherUser)).isFalse();

        assertThat(service.canManageCourseRequests(ds, districtAdminUser)).isTrue();
        assertThat(service.canManageCourseRequests(ds, schoolARegistrarUser)).isTrue();
        assertThat(service.canManageCourseRequests(ds, teacherUser)).isFalse();

        assertThatThrownBy(() -> service.loadHonorRollDashboard(ds, teacherUser, null, null))
                .isInstanceOf(AcademicsAccessDeniedException.class);
        assertThatThrownBy(() -> service.loadClassRankDashboard(ds, teacherUser, null, "12", "weighted"))
                .isInstanceOf(AcademicsAccessDeniedException.class);
        assertThatThrownBy(() -> service.loadGraduationAuditDashboard(ds, teacherUser, null, "12", null))
                .isInstanceOf(AcademicsAccessDeniedException.class);
        assertThatThrownBy(() -> service.saveGraduationOverride(ds, teacherUser, seniorMidId, 2027, "at_risk", "Note"))
                .isInstanceOf(AcademicsAccessDeniedException.class);
        assertThatThrownBy(() -> service.loadCteVirtualDashboard(ds, teacherUser, null, null, null))
                .isInstanceOf(AcademicsAccessDeniedException.class);
        assertThatThrownBy(() -> service.loadCourseRequestsDashboard(ds, teacherUser, null, null))
                .isInstanceOf(AcademicsAccessDeniedException.class);

        // School-A registrar denied access to School-B data and district-wide rule creation.
        assertThatThrownBy(() -> service.loadClassRankDashboard(ds, schoolARegistrarUser, highSchoolBId, "12", "weighted"))
                .isInstanceOf(AcademicsAccessDeniedException.class);
        assertThatThrownBy(() -> service.saveHonorRollRule(ds, schoolARegistrarUser, new SaveHonorRollRuleCommand(
                null, null, "District Gold", 1, "weighted", new BigDecimal("3.900"), new BigDecimal("3.00"), "D,F", true)))
                .isInstanceOf(AcademicsAccessDeniedException.class);
    }

    @Test
    @Order(2)
    void honorRollRulesCrudAndExactBigDecimalEvaluation() {
        HonorRollRuleView highHonors = service.saveHonorRollRule(ds, districtAdminUser, new SaveHonorRollRuleCommand(
                null,
                highSchoolAId,
                "High Honors",
                1,
                "weighted",
                new BigDecimal("3.800"),
                new BigDecimal("3.00"),
                "D, D-, F",
                true));
        assertThat(highHonors.id()).isPositive();
        assertThat(highHonors.disqualifyingGrades()).containsExactly("D", "D-", "F");

        HonorRollRuleView honorRoll = service.saveHonorRollRule(ds, districtAdminUser, new SaveHonorRollRuleCommand(
                null,
                highSchoolAId,
                "Honor Roll",
                2,
                "unweighted",
                new BigDecimal("3.500"),
                new BigDecimal("3.00"),
                "F",
                true));
        assertThat(honorRoll.rankPriority()).isEqualTo(2);

        // Create and delete a temporary rule to verify delete path + auditing.
        HonorRollRuleView tempRule = service.saveHonorRollRule(ds, districtAdminUser, new SaveHonorRollRuleCommand(
                null,
                highSchoolAId,
                "Temporary Tier",
                9,
                "unweighted",
                new BigDecimal("3.000"),
                new BigDecimal("1.00"),
                "",
                false));
        service.deleteHonorRollRule(ds, districtAdminUser, tempRule.id());

        HonorRollDashboard dash = service.loadHonorRollDashboard(ds, districtAdminUser, highSchoolAId, "12");
        assertThat(dash.canManage()).isTrue();
        assertThat(dash.rules()).extracting(HonorRollRuleView::tierName)
                .containsExactly("High Honors", "Honor Roll");
        assertThat(dash.countsByTier())
                .containsEntry("High Honors", 2)
                .containsEntry("Honor Roll", 1);

        assertThat(dash.qualifyingStudents()).hasSize(3);
        assertThat(findHonorStudent(dash.qualifyingStudents(), seniorTieOneId).qualifiedTierName()).isEqualTo("High Honors");
        assertThat(findHonorStudent(dash.qualifyingStudents(), seniorTieTwoId).qualifiedTierName()).isEqualTo("High Honors");
        // seniorMidId has 3.750 GPA + a D grade -> does not meet High Honors (min 3.800 & no D), qualifies for Honor Roll.
        assertThat(findHonorStudent(dash.qualifyingStudents(), seniorMidId).qualifiedTierName()).isEqualTo("Honor Roll");
        assertThat(dash.qualifyingStudents()).extracting(HonorRollStudentRow::studentId).doesNotContain(seniorLowId);

        long auditRows = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.record_changes
                WHERE table_name = N'honor_roll_rules'
                  AND record_id = ?
                  AND actor_user_id = ?
                """)
                .params(highHonors.id(), districtAdminUser)
                .query(Long.class)
                .single();
        assertThat(auditRows).isPositive();
    }

    @Test
    @Order(3)
    void classRankComputesExactCompetitionRankingTiesPercentilesAndMedian() {
        ClassRankDashboard dash = service.loadClassRankDashboard(ds, schoolARegistrarUser, highSchoolAId, "12", "weighted");
        assertThat(dash.gpaBasis()).isEqualTo("weighted");
        assertThat(dash.cohortSize()).isEqualTo(4);
        // Sorted weighted GPAs: [4.250, 4.250, 3.750, 3.250] -> median = (4.250 + 3.750) / 2 = 4.000.
        assertThat(dash.medianGpa()).isEqualByComparingTo(new BigDecimal("4.000"));
        assertThat(dash.rankings()).hasSize(4);

        ClassRankRow firstA = dash.rankings().get(0);
        ClassRankRow firstB = dash.rankings().get(1);
        ClassRankRow third = dash.rankings().get(2);
        ClassRankRow fourth = dash.rankings().get(3);

        // Standard competition ranking: 1, 1, 3, 4 (rank 2 skipped because 2 students tied for rank 1).
        assertThat(firstA.rank()).isEqualTo(1);
        assertThat(firstA.tiedCount()).isEqualTo(2);
        assertThat(firstA.percentile()).isEqualByComparingTo(new BigDecimal("100.0"));
        assertThat(firstA.weightedGpa()).isEqualByComparingTo(new BigDecimal("4.250"));

        assertThat(firstB.rank()).isEqualTo(1);
        assertThat(firstB.tiedCount()).isEqualTo(2);
        assertThat(firstB.percentile()).isEqualByComparingTo(new BigDecimal("100.0"));

        assertThat(third.studentId()).isEqualTo(seniorMidId);
        assertThat(third.rank()).isEqualTo(3);
        assertThat(third.tiedCount()).isEqualTo(1);
        assertThat(third.percentile()).isEqualByComparingTo(new BigDecimal("50.0"));

        assertThat(fourth.studentId()).isEqualTo(seniorLowId);
        assertThat(fourth.rank()).isEqualTo(4);
        assertThat(fourth.tiedCount()).isEqualTo(1);
        assertThat(fourth.percentile()).isEqualByComparingTo(new BigDecimal("25.0"));

        // Unweighted basis also works cleanly.
        ClassRankDashboard unwDash = service.loadClassRankDashboard(ds, schoolARegistrarUser, highSchoolAId, "12", "unweighted");
        assertThat(unwDash.gpaBasis()).isEqualTo("unweighted");
        assertThat(unwDash.medianGpa()).isEqualByComparingTo(new BigDecimal("3.875"));
    }

    @Test
    @Order(4)
    void batchMmcGraduationAuditAndCounselorOverridesWorkEndToEnd() {
        GraduationAuditDashboard initial = service.loadGraduationAuditDashboard(
                ds, schoolARegistrarUser, highSchoolAId, "12", null);
        assertThat(initial.canManage()).isTrue();
        assertThat(initial.students()).hasSize(4);
        assertThat(initial.onTrackCount()).isEqualTo(2);
        assertThat(initial.offTrackCount()).isEqualTo(2);
        assertThat(initial.atRiskCount()).isZero();
        assertThat(initial.graduatedCount()).isZero();

        GraduationAuditRow completeSenior = findGradStudent(initial.students(), seniorTieOneId);
        assertThat(completeSenior.totalCreditsEarned()).isEqualByComparingTo(new BigDecimal("22.00"));
        assertThat(completeSenior.totalCreditsRequired()).isEqualByComparingTo(new BigDecimal("22.00"));
        assertThat(completeSenior.computedStatus()).isEqualTo("on_track");
        assertThat(completeSenior.effectiveStatus()).isEqualTo("on_track");
        assertThat(completeSenior.missingAreasCount()).isZero();
        assertThat(completeSenior.areaBreakdown()).hasSize(8);

        GraduationAuditRow offTrackSenior = findGradStudent(initial.students(), seniorMidId);
        assertThat(offTrackSenior.computedStatus()).isEqualTo("off_track");
        assertThat(offTrackSenior.missingAreasCount()).isPositive();
        assertThat(offTrackSenior.missingAreasSummary()).isNotBlank();

        // Save counselor override on seniorMidId -> at_risk, and mark seniorTieOneId -> graduated.
        service.saveGraduationOverride(ds, schoolARegistrarUser, seniorMidId, 2027,
                "at_risk", "Enrolled in evening credit recovery");
        service.saveGraduationOverride(ds, schoolARegistrarUser, seniorTieOneId, 2027,
                "graduated", "Early December graduate verified");

        // Filter to at_risk: list contains only seniorMidId, while KPI counts reflect full cohort.
        GraduationAuditDashboard filtered = service.loadGraduationAuditDashboard(
                ds, schoolARegistrarUser, highSchoolAId, "12", "at_risk");
        assertThat(filtered.graduatedCount()).isEqualTo(1);
        assertThat(filtered.onTrackCount()).isEqualTo(1);
        assertThat(filtered.atRiskCount()).isEqualTo(1);
        assertThat(filtered.offTrackCount()).isEqualTo(1);
        assertThat(filtered.students()).hasSize(1);
        assertThat(filtered.students().getFirst().studentId()).isEqualTo(seniorMidId);
        assertThat(filtered.students().getFirst().counselorStatus()).isEqualTo("at_risk");
        assertThat(filtered.students().getFirst().effectiveStatus()).isEqualTo("at_risk");
        assertThat(filtered.students().getFirst().counselorNote()).isEqualTo("Enrolled in evening credit recovery");

        // Blank gradeLevel defaults to high-school grades 09-12 (includes freshmanId).
        GraduationAuditDashboard hsDefault = service.loadGraduationAuditDashboard(
                ds, schoolARegistrarUser, highSchoolAId, null, null);
        assertThat(hsDefault.students()).extracting(GraduationAuditRow::studentId)
                .contains(seniorTieOneId, freshmanId)
                .doesNotContain(schoolBSeniorId);

        long auditRows = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.record_changes
                WHERE table_name = N'student_graduation_audits'
                  AND actor_user_id = ?
                """)
                .param(schoolARegistrarUser)
                .query(Long.class)
                .single();
        assertThat(auditRows).isPositive();
    }

    @Test
    @Order(5)
    void cteCipPsnDualEnrollmentAndSection21fTracking() {
        CteDualCourseOption cteTagged = service.updateCourseProgramMetadata(
                ds, schoolARegistrarUser, courseCteId, "15.0405", "55102", "in_person", "Kent Career Tech Center");
        assertThat(cteTagged.cteCipCode()).isEqualTo("15.0405");
        assertThat(cteTagged.ctePsn()).isEqualTo("55102");
        assertThat(cteTagged.deliveryMode()).isEqualTo("in_person");

        CteDualCourseOption dualTagged = service.updateCourseProgramMetadata(
                ds, schoolARegistrarUser, courseDualId, null, null, "dual_enrollment", "Grand Rapids Community College");
        assertThat(dualTagged.deliveryMode()).isEqualTo("dual_enrollment");
        assertThat(dualTagged.providerName()).isEqualTo("Grand Rapids Community College");

        CteDualCourseOption virtualTagged = service.updateCourseProgramMetadata(
                ds, districtAdminUser, courseVirtualId, null, null, "section_21f_virtual", "Michigan Virtual");
        assertThat(virtualTagged.deliveryMode()).isEqualTo("section_21f_virtual");

        // Add one enrollment of each program type (CTE inherits CIP/PSN from course when omitted!).
        StudentCteDualRow cteRow = service.addStudentCteDualEnrollment(ds, schoolARegistrarUser, new CreateCteDualCommand(
                seniorTieOneId, highSchoolAId, currentYearId, courseCteId,
                "cte", null, null, "concentrator", null, null, "Mr. Alvarez", "Robotics sequence year 2"));
        assertThat(cteRow.cteCipCode()).isEqualTo("15.0405");
        assertThat(cteRow.ctePsn()).isEqualTo("55102");
        assertThat(cteRow.cteStatus()).isEqualTo("concentrator");
        assertThat(cteRow.courseLabel()).contains("CTE210");

        StudentCteDualRow dualRow = service.addStudentCteDualEnrollment(ds, schoolARegistrarUser, new CreateCteDualCommand(
                seniorTieTwoId, highSchoolAId, currentYearId, courseDualId,
                "dual_enrollment", null, null, null, "Grand Rapids Community College",
                new BigDecimal("3.00"), null, "Fall college comp"));
        assertThat(dualRow.collegeCredits()).isEqualByComparingTo(new BigDecimal("3.00"));

        StudentCteDualRow virtualRow = service.addStudentCteDualEnrollment(ds, schoolARegistrarUser, new CreateCteDualCommand(
                freshmanId, highSchoolAId, currentYearId, courseVirtualId,
                "section_21f_virtual", null, null, null, "Michigan Virtual",
                null, "Ms. Lin", "Section 21f mentor assigned"));
        assertThat(virtualRow.mentorName()).isEqualTo("Ms. Lin");

        CteVirtualDashboard dash = service.loadCteVirtualDashboard(
                ds, schoolARegistrarUser, highSchoolAId, currentYearId, null);
        assertThat(dash.canManage()).isTrue();
        assertThat(dash.cteCount()).isEqualTo(1);
        assertThat(dash.dualEnrollmentCount()).isEqualTo(1);
        assertThat(dash.virtual21fCount()).isEqualTo(1);
        assertThat(dash.enrollments()).hasSize(3);
        assertThat(dash.taggedCourses()).extracting(CteDualCourseOption::courseCode)
                .contains("CTE210", "DE101", "V21F-APCS");

        CteVirtualDashboard cteOnly = service.loadCteVirtualDashboard(
                ds, schoolARegistrarUser, highSchoolAId, currentYearId, "cte");
        assertThat(cteOnly.enrollments()).hasSize(1);
        assertThat(cteOnly.enrollments().getFirst().id()).isEqualTo(cteRow.id());
    }

    @Test
    @Order(6)
    void onlineCourseRequestsWindowPortalSubmissionCapAndWithdrawal() {
        // Before any request period is configured, portal reports closed and rejects submissions.
        PortalCourseRequestView closedView = service.loadPortalCourseRequests(ds, freshmanId);
        assertThat(closedView.windowOpen()).isFalse();
        assertThat(closedView.activeWindow()).isNull();
        assertThat(closedView.availableCourses()).isEmpty();

        assertThatThrownBy(() -> service.submitPortalCourseRequest(
                ds, portalParentUser, freshmanId, courseCteId, "primary", "Interested in robotics"))
                .isInstanceOf(IllegalStateException.class);

        // Open a portal request period for High School A targeting nextYearId with max_requests = 2.
        CourseRequestWindowView savedWindow = service.saveCourseRequestWindow(
                ds, schoolARegistrarUser, new SaveCourseRequestWindowCommand(
                        highSchoolAId,
                        nextYearId,
                        BASE_DATE.minusDays(2),
                        BASE_DATE.plusDays(14),
                        1,
                        2,
                        true,
                        "Select up to 2 courses for next school year."));
        assertThat(savedWindow.currentlyOpen()).isTrue();
        assertThat(savedWindow.portalEnabled()).isTrue();
        assertThat(savedWindow.maxRequests()).isEqualTo(2);

        PortalCourseRequestView openView = service.loadPortalCourseRequests(ds, freshmanId);
        assertThat(openView.windowOpen()).isTrue();
        assertThat(openView.activeWindow().id()).isEqualTo(savedWindow.id());
        assertThat(openView.availableCourses()).hasSize(3);

        // Submit 2 requests (primary + alternate).
        StudentCourseRequestRow req1 = service.submitPortalCourseRequest(
                ds, portalParentUser, freshmanId, courseCteId, "primary", "First choice");
        StudentCourseRequestRow req2 = service.submitPortalCourseRequest(
                ds, portalParentUser, freshmanId, courseDualId, "alternate", "Backup writing course");
        assertThat(req1.priority()).isEqualTo("primary");
        assertThat(req2.priority()).isEqualTo("alternate");

        // Duplicate course request rejected.
        assertThatThrownBy(() -> service.submitPortalCourseRequest(
                ds, portalParentUser, freshmanId, courseCteId, "primary", "Duplicate"))
                .isInstanceOf(IllegalArgumentException.class);

        // Exceeding max_requests (2) rejected.
        assertThatThrownBy(() -> service.submitPortalCourseRequest(
                ds, portalParentUser, freshmanId, courseVirtualId, "primary", "Over cap"))
                .isInstanceOf(IllegalStateException.class);

        // Staff Course Requests Dashboard reflects demand summary and active counts.
        CourseRequestsDashboard staffDash = service.loadCourseRequestsDashboard(
                ds, schoolARegistrarUser, highSchoolAId, nextYearId);
        assertThat(staffDash.canManage()).isTrue();
        assertThat(staffDash.windows()).hasSize(1);
        assertThat(staffDash.totalActiveRequests()).isEqualTo(2);
        assertThat(staffDash.uniqueStudentsRequested()).isEqualTo(1);
        assertThat(staffDash.recentRequests()).hasSize(2);
        assertThat(staffDash.demandSummary()).anySatisfy((CourseDemandSummaryRow row) -> {
            assertThat(row.courseCode()).isEqualTo("CTE210");
            assertThat(row.primaryRequests()).isEqualTo(1);
            assertThat(row.alternateRequests()).isZero();
            assertThat(row.totalRequests()).isEqualTo(1);
        });

        // Portal view marks requested courses accurately.
        PortalCourseRequestView afterSubmit = service.loadPortalCourseRequests(ds, freshmanId);
        assertThat(afterSubmit.studentRequests()).hasSize(2);
        assertThat(afterSubmit.availableCourses())
                .filteredOn(item -> item.courseId() == courseCteId)
                .singleElement()
                .satisfies(item -> {
                    assertThat(item.alreadyRequested()).isTrue();
                    assertThat(item.requestedPriority()).isEqualTo("primary");
                });

        // Withdraw request 2 via ActorContextConnection, freeing a slot for courseVirtualId.
        service.withdrawPortalCourseRequest(ds, portalParentUser, freshmanId, req2.id());

        String withdrawnStatus = jdbc.sql("SELECT request_status FROM dbo.course_requests WHERE id = ?")
                .param(req2.id())
                .query(String.class)
                .single();
        assertThat(withdrawnStatus).isEqualTo("withdrawn");

        StudentCourseRequestRow req3 = service.submitPortalCourseRequest(
                ds, portalParentUser, freshmanId, courseVirtualId, "primary", "Now under cap");
        assertThat(req3.courseCode()).isEqualTo("V21F-APCS");

        long reqAuditCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.record_changes
                WHERE table_name = N'course_requests'
                  AND record_id = ?
                  AND actor_user_id = ?
                """)
                .params(req2.id(), portalParentUser)
                .query(Long.class)
                .single();
        assertThat(reqAuditCount).isPositive();
    }

    @Test
    @Order(7)
    void classOf2028RequiresPersonalFinanceAndUnapprovedPersonalCurriculumDraftIsIgnored() {
        // Create a Class-of-2028 junior with full legacy 22.00 credits (zero Personal Finance).
        long junior2028 = createStudent(highSchoolAId, "OR-1128", "Nadia", "Kouri", "11", 2028);
        seedFullMmcTranscript(junior2028, highSchoolAId, new BigDecimal("4.000"), new BigDecimal("4.000"), "A");

        // Unapproved Personal Curriculum draft (approved_on IS NULL) must NEVER reduce MMC requirements (P1-21).
        jdbc.sql("""
                INSERT INTO dbo.student_personal_curriculum_overrides
                    (student_id, school_id, mmc_requirement_area, required_credits, modification_basis,
                     parent_requested_on, approved_on, rationale, active)
                VALUES (?, ?, N'personal_finance', 0.00, N'iep_modification', '2026-09-10', NULL, N'Unapproved draft', 1)
                """)
                .params(junior2028, highSchoolAId)
                .update();

        GraduationAuditDashboard dash = service.loadGraduationAuditDashboard(
                ds, schoolARegistrarUser, highSchoolAId, "11", null);
        GraduationAuditRow row = findGradStudent(dash.students(), junior2028);
        assertThat(row.cohortYear()).isEqualTo(2028);
        assertThat(row.areaBreakdown()).hasSize(9);
        assertThat(row.areaBreakdown()).anySatisfy(a -> {
            assertThat(a.areaKey()).isEqualTo("personal_finance");
            assertThat(a.requiredCredits()).isEqualByComparingTo("0.50");
            assertThat(a.earnedCredits()).isEqualByComparingTo("0.00");
            assertThat(a.satisfied()).isFalse();
        });
        assertThat(row.computedStatus()).isEqualTo("off_track");
        assertThat(row.missingAreasSummary()).contains("Personal Finance (-0.50)");

        // Adding a 0.50-credit course tagged mmc_sub_requirement = 'personal_finance' satisfies PA 105!
        jdbc.sql("""
                INSERT INTO dbo.transcript_entries
                    (student_id, school_year_id, school_id, course_code, course_title, subject_area,
                     mmc_sub_requirement, grade_level, term_label, letter_grade, gpa_points, weighted_gpa_points,
                     credits_attempted, credits_earned)
                VALUES (?, ?, ?, N'FIN-280', N'Personal Finance', N'personal_finance', N'personal_finance',
                        N'11', N'S1', N'A', 4.000, 4.000, 0.50, 0.50)
                """)
                .params(junior2028, currentYearId, highSchoolAId)
                .update();

        GraduationAuditDashboard afterPf = service.loadGraduationAuditDashboard(
                ds, schoolARegistrarUser, highSchoolAId, "11", null);
        GraduationAuditRow passingRow = findGradStudent(afterPf.students(), junior2028);
        assertThat(passingRow.areaBreakdown()).anySatisfy(a -> {
            assertThat(a.areaKey()).isEqualTo("personal_finance");
            assertThat(a.earnedCredits()).isEqualByComparingTo("0.50");
            assertThat(a.satisfied()).isTrue();
        });
        assertThat(passingRow.missingAreasCount()).isZero();
        assertThat(passingRow.computedStatus()).isEqualTo("on_track");
    }

    @Test
    @Order(8)
    void cteCipPsnValidationDualEnrollment10CourseCapEmcExemptionAnd12SegmentClassification() {
        // 1. Michigan 6-digit CIP (XX.XXXX) and 5-digit PSN (XXXXX) validation.
        assertThatThrownBy(() -> service.updateCourseProgramMetadata(
                ds, schoolARegistrarUser, courseCteId, "150405", "55102", "in_person", "Kent Career Tech Center"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CIP");
        assertThatThrownBy(() -> service.updateCourseProgramMetadata(
                ds, schoolARegistrarUser, courseCteId, "15.0405", "PSN-55102", "in_person", "Kent Career Tech Center"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PSN");

        long capStudentId = createStudent(highSchoolAId, "OR-DE10", "Tariq", "Mansour", "11", 2028);

        // 2. Dual Enrollment credit designation, tuition cap persistence, and 10-course lifetime cap (MCL 388.513).
        for (int i = 1; i <= 10; i++) {
            String designation = switch (i % 3) {
                case 0 -> "college_only";
                case 1 -> "both";
                default -> "high_school_only";
            };
            StudentCteDualRow row = service.addStudentCteDualEnrollment(ds, schoolARegistrarUser, new CreateCteDualCommand(
                    capStudentId, highSchoolAId, currentYearId, courseDualId,
                    "dual_enrollment", null, null, null, "Grand Rapids Community College",
                    new BigDecimal("3.00"), null, "Dual course #" + i,
                    designation, 0, false, 48000, 72500));
            assertThat(row.creditDesignation()).isEqualTo(designation);
            assertThat(row.tuitionBilledCents()).isEqualTo(48000);
            assertThat(row.tuitionCapCents()).isEqualTo(72500);
            assertThat(row.earlyMiddleCollegeExempt()).isFalse();
        }

        // 11th Dual Enrollment course without Early Middle College exemption is blocked!
        assertThatThrownBy(() -> service.addStudentCteDualEnrollment(ds, schoolARegistrarUser, new CreateCteDualCommand(
                capStudentId, highSchoolAId, nextYearId, courseDualId,
                "dual_enrollment", null, null, null, "Grand Rapids Community College",
                new BigDecimal("3.00"), null, "11th course over cap",
                "both", 0, false, 48000, 72500)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("10-course");

        // 11th Dual Enrollment course WITH Early Middle College exemption succeeds!
        StudentCteDualRow emcRow = service.addStudentCteDualEnrollment(ds, schoolARegistrarUser, new CreateCteDualCommand(
                capStudentId, highSchoolAId, nextYearId, courseDualId,
                "dual_enrollment", null, null, null, "Grand Rapids Community College",
                new BigDecimal("3.00"), null, "EMC 13th-year exempt course",
                "college_only", 0, true, 48000, 72500));
        assertThat(emcRow.earlyMiddleCollegeExempt()).isTrue();
        assertThat(emcRow.creditDesignation()).isEqualTo("college_only");

        // 3. CTE 12-segment classification (Perkins V / MDE OCTE): >= 6 concentrator, == 12 completer.
        StudentCteDualRow participantRow = service.addStudentCteDualEnrollment(ds, schoolARegistrarUser, new CreateCteDualCommand(
                capStudentId, highSchoolAId, currentYearId, courseCteId,
                "cte", "15.0405", "55102", null, "Kent Career Tech Center",
                null, null, "3 segments completed",
                "high_school_only", 3, false, null, null));
        assertThat(participantRow.cteSegmentsCompleted()).isEqualTo(3);
        assertThat(participantRow.cteStatus()).isEqualTo("participant");

        StudentCteDualRow concentratorRow = service.addStudentCteDualEnrollment(ds, schoolARegistrarUser, new CreateCteDualCommand(
                capStudentId, highSchoolAId, currentYearId, courseCteId,
                "cte", "15.0405", "55102", null, "Kent Career Tech Center",
                null, null, "6 segments completed",
                "high_school_only", 6, false, null, null));
        assertThat(concentratorRow.cteSegmentsCompleted()).isEqualTo(6);
        assertThat(concentratorRow.cteStatus()).isEqualTo("concentrator");

        StudentCteDualRow completerRow = service.addStudentCteDualEnrollment(ds, schoolARegistrarUser, new CreateCteDualCommand(
                capStudentId, highSchoolAId, nextYearId, courseCteId,
                "cte", "15.0405", "55102", null, "Kent Career Tech Center",
                null, null, "All 12 segments completed",
                "high_school_only", 12, false, null, null));
        assertThat(completerRow.cteSegmentsCompleted()).isEqualTo(12);
        assertThat(completerRow.cteStatus()).isEqualTo("completer");

        assertThatThrownBy(() -> service.addStudentCteDualEnrollment(ds, schoolARegistrarUser, new CreateCteDualCommand(
                capStudentId, highSchoolAId, nextYearId, courseCteId,
                "cte", "15.0405", "55102", null, "Kent Career Tech Center",
                null, null, "Invalid 13 segments",
                "high_school_only", 13, false, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("12");
    }

    // ---- Test Seeding & Helpers -------------------------------------------------------------------------

    private static void seedFullMmcTranscript(
            long studentId, long schoolId, BigDecimal unwPts, BigDecimal wPts, String letterGrade) {
        addTranscript(studentId, schoolId, "ELA-FULL", "English 9-12", "ela", "12", letterGrade, unwPts, wPts, new BigDecimal("4.00"), new BigDecimal("4.00"));
        addTranscript(studentId, schoolId, "MTH-FULL", "Math 9-12", "math", "12", letterGrade, unwPts, wPts, new BigDecimal("4.00"), new BigDecimal("4.00"));
        addTranscript(studentId, schoolId, "SCI-FULL", "Science 9-11", "science", "11", letterGrade, unwPts, wPts, new BigDecimal("3.00"), new BigDecimal("3.00"));
        addTranscript(studentId, schoolId, "SOC-FULL", "Social Studies", "social_studies", "11", letterGrade, unwPts, wPts, new BigDecimal("3.00"), new BigDecimal("3.00"));
        addTranscript(studentId, schoolId, "WL-FULL", "Spanish I-II", "world_language", "10", letterGrade, unwPts, wPts, new BigDecimal("2.00"), new BigDecimal("2.00"));
        addTranscript(studentId, schoolId, "ART-FULL", "Visual Arts", "vp_arts", "10", letterGrade, unwPts, wPts, new BigDecimal("1.00"), new BigDecimal("1.00"));
        addTranscript(studentId, schoolId, "PE-FULL", "PE & Health", "pe_health", "09", letterGrade, unwPts, wPts, new BigDecimal("1.00"), new BigDecimal("1.00"));
        addTranscript(studentId, schoolId, "EL-FULL", "Electives", "elective", "12", letterGrade, unwPts, wPts, new BigDecimal("4.00"), new BigDecimal("4.00"));
    }

    private static void addTranscript(
            long studentId,
            long schoolId,
            String courseCode,
            String courseTitle,
            String subjectArea,
            String gradeLevel,
            String letterGrade,
            BigDecimal gpaPoints,
            BigDecimal weightedGpaPoints,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned) {
        jdbc.sql("""
                INSERT INTO dbo.transcript_entries
                    (student_id, school_year_id, school_id, course_code, course_title, subject_area,
                     grade_level, term_label, letter_grade, gpa_points, weighted_gpa_points,
                     credits_attempted, credits_earned)
                VALUES (?, ?, ?, ?, ?, ?, ?, N'S1', ?, ?, ?, ?, ?)
                """)
                .params(
                        studentId, currentYearId, schoolId, courseCode, courseTitle, subjectArea,
                        gradeLevel, letterGrade, gpaPoints, weightedGpaPoints,
                        creditsAttempted, creditsEarned)
                .update();
    }

    private static long createUser(String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + displayName + "')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                """)
                .params(userId, schoolId == null ? new SqlParameterValue(Types.BIGINT, null) : schoolId, roleKey)
                .update();
        return userId;
    }

    private static long createStudent(
            long schoolId, String sisId, String first, String last, String grade, int cohortYear) {
        long studentId = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, first_name, last_name, grade_level, status, graduation_cohort_year, birth_date)
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'active', %d, '2009-05-14')
                """.formatted(schoolId, sisId, first, last, grade, cohortYear));
        insert("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte, entry_code)
                VALUES (%d, %d, %d, N'%s', '2026-08-25', N'active', 1, N'home', 1.00, N'01')
                """.formatted(studentId, schoolId, currentYearId, grade));
        return studentId;
    }

    private static HonorRollStudentRow findHonorStudent(List<HonorRollStudentRow> rows, long studentId) {
        return rows.stream()
                .filter(r -> r.studentId() == studentId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing honor roll row for student " + studentId));
    }

    private static GraduationAuditRow findGradStudent(List<GraduationAuditRow> rows, long studentId) {
        return rows.stream()
                .filter(r -> r.studentId() == studentId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing graduation audit row for student " + studentId));
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .query(Long.class)
                .single();
    }
}
