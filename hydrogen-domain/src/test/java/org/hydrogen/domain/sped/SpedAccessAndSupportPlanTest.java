package org.hydrogen.domain.sped;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.IepPlanDocument;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server integration tests for {@link SpedAccessService}, {@link SupportPlanService}, and
 * {@link SupportPlanPdfService}: three-tier IDEA/FERPA authorization, host-school accommodations boundary,
 * exited-plan case manager revocation, explicit {@code plan_access_grants} history, {@code ActorContextConnection}
 * audit attribution, and IEP/504 PDF packet rendering via {@code hydrogen-documents}.
 */
class SpedAccessAndSupportPlanTest {

    private static final String DISTRICT_SLUG = "lincoln-sped";
    private static final String DISTRICT_NAME = "Lincoln Public Schools";

    private static String dbName;
    private static DriverManagerDataSource ds;

    private static long homeSchoolId;
    private static long hostSchoolId;
    private static long centerSchoolId;

    private static long spedDirectorId;
    private static long caseManagerId;
    private static long formerCaseManagerId;
    private static long schoolAdminId;
    private static long homeTeacherId;
    private static long hostTeacherId;
    private static long centerTeacherId;
    private static long clerkId;
    private static long registrarId;
    private static long granteeUserId;

    private static long studentId;
    private static long activeIepId;
    private static long exitedIepId;

    private static SpedAccessService accessService;
    private static SupportPlanService planService;
    private static ClinicalNoteService clinicalNoteService;
    private static SupportPlanPdfService pdfService;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_domain");
        String url = SharedSqlServer.jdbcUrl(dbName);
        ds = new DriverManagerDataSource(url, SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                DISTRICT_SLUG, DISTRICT_NAME, Set.of("lincoln.test"),
                url, null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'lincoln-sped', N'Lincoln Public Schools')");
        homeSchoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (" + districtId + ", N'Lincoln High School', N'01001')");
        hostSchoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, entity_type, state_school_code) VALUES (" + districtId + ", N'Metro Career Tech Host', N'unique_education_provider', N'01901')");
        centerSchoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, entity_type, state_school_code) VALUES (" + districtId + ", N'Regional STEM Center', N'unique_education_provider', N'01902')");

        long yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        spedDirectorId = createUserWithRole(jdbc, "director@lincoln.test", "Dana Director", "sped_director", null);
        caseManagerId = createUserWithRole(jdbc, "cm@lincoln.test", "Casey Manager", "case_manager", homeSchoolId);
        formerCaseManagerId = createUserWithRole(jdbc, "former-cm@lincoln.test", "Fran Former", "case_manager", homeSchoolId);
        schoolAdminId = createUserWithRole(jdbc, "admin@lincoln.test", "Sam Principal", "school_admin", homeSchoolId);
        homeTeacherId = createUserWithRole(jdbc, "home-teacher@lincoln.test", "Hannah HomeTeacher", "teacher", homeSchoolId);
        hostTeacherId = createUserWithRole(jdbc, "host-teacher@lincoln.test", "Henry HostTeacher", "teacher", hostSchoolId);
        centerTeacherId = createUserWithRole(jdbc, "center-teacher@lincoln.test", "Cora CenterTeacher", "teacher", centerSchoolId);
        clerkId = createUserWithRole(jdbc, "clerk@lincoln.test", "Clara Clerk", "attendance_clerk", homeSchoolId);
        registrarId = createUserWithRole(jdbc, "registrar@lincoln.test", "Reggie Registrar", "registrar", homeSchoolId);
        granteeUserId = createUserWithRole(jdbc, "grantee@lincoln.test", "Gabe Specialist", "teacher", homeSchoolId);

        studentId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status)
                VALUES (%d, N'SPED-1001', N'8811223344', N'8811223344', N'Jordan', N'Rivera', '2010-04-12', N'10', N'active')
                """.formatted(homeSchoolId));
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (?, ?, ?, N'10', 1, N'home', 1.00, '2026-08-25', N'active')
                """).params(studentId, homeSchoolId, yearId).update();

        // Courses & sections: home section, host_school_id visiting section, and center-owned section (s.school_id != sp.school_id).
        long cHome = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES (" + districtId + ", " + homeSchoolId + ", N'ALG2', N'Algebra 2')");
        long cHost = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES (" + districtId + ", " + homeSchoolId + ", N'WELD1', N'Welding 1')");
        long cCenter = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES (" + districtId + ", " + centerSchoolId + ", N'ROBO1', N'Robotics 1')");

        long secHome = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, host_school_id, course_id, section_number, active) VALUES (" + yearId + ", " + homeSchoolId + ", NULL, " + cHome + ", N'01', 1)");
        long secHost = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, host_school_id, course_id, section_number, active) VALUES (" + yearId + ", " + homeSchoolId + ", " + hostSchoolId + ", " + cHost + ", N'01', 1)");
        long secCenter = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, host_school_id, course_id, section_number, active) VALUES (" + yearId + ", " + centerSchoolId + ", NULL, " + cCenter + ", N'01', 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, active) VALUES (?, ?, 1)").params(secHome, homeTeacherId).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, active) VALUES (?, ?, 1)").params(secHost, hostTeacherId).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, active) VALUES (?, ?, 1)").params(secCenter, centerTeacherId).update();

        LocalDate today = LocalDate.now();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')").params(studentId, secHome, java.sql.Date.valueOf(today.minusDays(10))).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')").params(studentId, secHost, java.sql.Date.valueOf(today.minusDays(10))).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')").params(studentId, secCenter, java.sql.Date.valueOf(today.minusDays(10))).update();

        accessService = new SpedAccessService();
        planService = new SupportPlanService(accessService);
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        clinicalNoteService = new ClinicalNoteService(accessService, cipher);
        pdfService = new SupportPlanPdfService(accessService, planService, clinicalNoteService, new PdfDocumentRenderer());

        // Seed active IEP assigned to caseManagerId, plus an exited IEP formerly assigned to formerCaseManagerId.
        activeIepId = planService.createPlan(ds, spedDirectorId, new SupportPlanService.CreateSupportPlanCommand(
                studentId, homeSchoolId, "iep", "active",
                LocalDate.of(2026, 9, 1), LocalDate.of(2027, 9, 1), LocalDate.of(2029, 9, 1),
                caseManagerId, "SLD", "LRE-80", "{\"presentLevels\":\"Reads at 8th grade comprehension level.\"}"));

        planService.addAccommodation(ds, caseManagerId, studentId, new SupportPlanService.AddPlanAccommodationCommand(
                activeIepId, "testing", "Extended time 1.5x on assessments", true, 10));
        planService.addAccommodation(ds, caseManagerId, studentId, new SupportPlanService.AddPlanAccommodationCommand(
                activeIepId, "behavioral", "Home-building quiet break room check-in", false, 20));
        planService.addGoal(ds, caseManagerId, studentId, new SupportPlanService.AddPlanGoalCommand(
                activeIepId, "Reading", "Identify main idea with 85% accuracy across 4 probes.", "Currently 60%", "85% over 4 trials", "Making progress", LocalDate.of(2027, 6, 1)));
        planService.addServiceLog(ds, caseManagerId, studentId, new SupportPlanService.AddPlanServiceLogCommand(
                activeIepId, "Speech-Language Therapy", "SLP", new BigDecimal("45.00"), "week", "Resource Room"));

        // Seed a Tier 3 encrypted clinical note on the active IEP.
        clinicalNoteService.createNote(ds, DISTRICT_SLUG, caseManagerId, studentId, activeIepId,
                "psych_eval", "WISC-V Confidential Summary", "SECRET_PSYCH_EVAL_PLAINTEXT_DO_NOT_LEAK_TO_PDF");

        // Seed an exited IEP with formerCaseManagerId.
        exitedIepId = planService.createPlan(ds, spedDirectorId, new SupportPlanService.CreateSupportPlanCommand(
                studentId, homeSchoolId, "iep", "exited",
                LocalDate.of(2024, 9, 1), LocalDate.of(2025, 9, 1), null,
                formerCaseManagerId, "SLI", "LRE-80", null));
    }

    @AfterAll
    static void dropDatabase() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void hostAndCenterTeachersSeeOnlyHostApprovedAccommodationsAndGetDeniedOnFullPlan() {
        // Host teacher (host_school_id section)
        SpedAccessDecision hostDecision = accessService.evaluatePlanAccess(ds, hostTeacherId, studentId, activeIepId);
        assertThat(hostDecision.tier()).isEqualTo(SpedAccessTier.ACCOMMODATIONS_ONLY);
        assertThat(hostDecision.hostOnlyAccommodations()).isTrue();

        StudentSpedWorkspace hostWorkspace = planService.loadStudentWorkspace(ds, hostTeacherId, studentId, null);
        assertThat(hostWorkspace.plans()).isEmpty();
        assertThat(hostWorkspace.selectedPlan()).isNull();
        assertThat(hostWorkspace.goals()).isEmpty();
        assertThat(hostWorkspace.serviceLogs()).isEmpty();
        assertThat(hostWorkspace.accessGrants()).isEmpty();
        assertThat(hostWorkspace.clinicalNoteCount()).isZero();
        assertThat(hostWorkspace.accommodations())
                .extracting(PlanAccommodation::description)
                .containsExactly("Extended time 1.5x on assessments")
                .doesNotContain("Home-building quiet break room check-in");

        // Center-owned section teacher (s.school_id != sp.school_id)
        SpedAccessDecision centerDecision = accessService.evaluatePlanAccess(ds, centerTeacherId, studentId, activeIepId);
        assertThat(centerDecision.tier()).isEqualTo(SpedAccessTier.ACCOMMODATIONS_ONLY);
        assertThat(centerDecision.hostOnlyAccommodations()).isTrue();
        assertThat(planService.loadStudentWorkspace(ds, centerTeacherId, studentId, null).accommodations())
                .extracting(PlanAccommodation::description)
                .containsExactly("Extended time 1.5x on assessments");

        // Home classroom teacher sees BOTH active accommodations, still strictly Tier 1 (no full plan/goals/notes).
        SpedAccessDecision homeDecision = accessService.evaluatePlanAccess(ds, homeTeacherId, studentId, activeIepId);
        assertThat(homeDecision.tier()).isEqualTo(SpedAccessTier.ACCOMMODATIONS_ONLY);
        assertThat(homeDecision.hostOnlyAccommodations()).isFalse();
        assertThat(planService.loadStudentWorkspace(ds, homeTeacherId, studentId, null).accommodations())
                .extracting(PlanAccommodation::description)
                .containsExactly("Extended time 1.5x on assessments", "Home-building quiet break room check-in");

        // Host teacher denied on full plan, goals, clinical notes, and PDF.
        assertThatThrownBy(() -> planService.getPlan(ds, hostTeacherId, studentId, activeIepId))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, hostTeacherId, studentId, activeIepId))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> pdfService.renderStandardPlanPdf(ds, DISTRICT_SLUG, DISTRICT_NAME, hostTeacherId, studentId, activeIepId))
                .isInstanceOf(SpedAccessDeniedException.class);
    }

    @Test
    void attendanceClerkAndRegistrarAreDeniedAllSpedTiers() {
        for (long blockedUser : List.of(clerkId, registrarId)) {
            assertThat(accessService.canViewSpedDesk(ds, blockedUser)).isFalse();
            assertThat(accessService.evaluateStudentAccess(ds, blockedUser, studentId).tier()).isEqualTo(SpedAccessTier.NONE);
            assertThat(accessService.evaluatePlanAccess(ds, blockedUser, studentId, activeIepId).tier()).isEqualTo(SpedAccessTier.NONE);
            assertThatThrownBy(() -> planService.loadStudentWorkspace(ds, blockedUser, studentId, null))
                    .isInstanceOf(SpedAccessDeniedException.class);
            assertThatThrownBy(() -> clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, blockedUser, studentId, activeIepId))
                    .isInstanceOf(SpedAccessDeniedException.class);
        }
    }

    @Test
    void formerCaseManagerOfExitedPlanRetainsZeroAccess() {
        assertThat(accessService.evaluatePlanAccess(ds, formerCaseManagerId, studentId, exitedIepId).tier())
                .isEqualTo(SpedAccessTier.NONE);
        assertThat(accessService.evaluatePlanAccess(ds, formerCaseManagerId, studentId, activeIepId).tier())
                .isEqualTo(SpedAccessTier.NONE);
        assertThatThrownBy(() -> planService.getPlan(ds, formerCaseManagerId, studentId, exitedIepId))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, formerCaseManagerId, studentId, exitedIepId))
                .isInstanceOf(SpedAccessDeniedException.class);
    }

    @Test
    void explicitPlanAccessGrantAndRevokePreservesHistoryAndScopesToSinglePlan() {
        // Before grant: granteeUserId (unassigned teacher) has NONE.
        assertThat(accessService.evaluatePlanAccess(ds, granteeUserId, studentId, activeIepId).tier())
                .isEqualTo(SpedAccessTier.NONE);

        // Grant Tier 2 (full_plan) on activeIepId ONLY.
        long grantId = planService.grantAccess(ds, caseManagerId, studentId, activeIepId, granteeUserId, "full_plan");
        assertThat(accessService.evaluatePlanAccess(ds, granteeUserId, studentId, activeIepId).tier())
                .isEqualTo(SpedAccessTier.FULL_PLAN);
        // Does NOT grant access to exitedIepId or Tier 3 clinical notes!
        assertThat(accessService.evaluatePlanAccess(ds, granteeUserId, studentId, exitedIepId).tier())
                .isEqualTo(SpedAccessTier.NONE);
        assertThatThrownBy(() -> clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, granteeUserId, studentId, activeIepId))
                .isInstanceOf(SpedAccessDeniedException.class);

        // Revoke preserves row with revoked_at set and immediately removes access.
        planService.revokeAccessGrant(ds, caseManagerId, studentId, activeIepId, grantId);
        assertThat(accessService.evaluatePlanAccess(ds, granteeUserId, studentId, activeIepId).tier())
                .isEqualTo(SpedAccessTier.NONE);

        List<PlanAccessGrant> history = planService.listAccessGrantsForPlan(ds, caseManagerId, studentId, activeIepId);
        assertThat(history).anySatisfy(g -> {
            assertThat(g.id()).isEqualTo(grantId);
            assertThat(g.isActive()).isFalse();
            assertThat(g.revokedAt()).isNotNull();
        });

        // ActorContextConnection populated actor_user_id in dbo.record_changes!
        Integer auditedWrites = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'plan_access_grants' AND record_id = ? AND actor_user_id = ?")
                .params(grantId, caseManagerId)
                .query(Integer.class)
                .single();
        assertThat(auditedWrites).isGreaterThanOrEqualTo(2);
    }

    @Test
    void iepPdfPacketRendersValidPdfBytesAndExcludesClinicalNotesByDefault() {
        // School admin (Tier 2 without sped.restricted) can download standard IEP PDF, never clinical addendum.
        assertThat(accessService.evaluatePlanAccess(ds, schoolAdminId, studentId, activeIepId).tier())
                .isEqualTo(SpedAccessTier.FULL_PLAN);

        IepPlanDocument standardDoc = pdfService.buildDocument(
                ds, DISTRICT_SLUG, DISTRICT_NAME, schoolAdminId, studentId, activeIepId, false);
        String standardXhtml = new PdfDocumentRenderer().renderXhtml(standardDoc);
        assertThat(standardXhtml)
                .contains("Jordan Rivera")
                .contains("Extended time 1.5x on assessments")
                .contains("Speech-Language Therapy")
                .doesNotContain("SECRET_PSYCH_EVAL_PLAINTEXT_DO_NOT_LEAK_TO_PDF");

        byte[] standardPdf = pdfService.renderStandardPlanPdf(
                ds, DISTRICT_SLUG, DISTRICT_NAME, schoolAdminId, studentId, activeIepId);
        assertThat(standardPdf.length).isGreaterThan(1000);
        assertThat(new String(standardPdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Tier 2 user explicitly requesting clinical notes in PDF gets denied!
        assertThatThrownBy(() -> pdfService.renderPlanPdf(
                ds, DISTRICT_SLUG, DISTRICT_NAME, schoolAdminId, studentId, activeIepId, true))
                .isInstanceOf(SpedAccessDeniedException.class);

        // Tier 3 user explicitly requesting clinical addendum gets valid PDF with restricted notes!
        IepPlanDocument restrictedDoc = pdfService.buildDocument(
                ds, DISTRICT_SLUG, DISTRICT_NAME, caseManagerId, studentId, activeIepId, true);
        assertThat(new PdfDocumentRenderer().renderXhtml(restrictedDoc))
                .contains("RESTRICTED CLINICAL NOTES ADDENDUM")
                .contains("SECRET_PSYCH_EVAL_PLAINTEXT_DO_NOT_LEAK_TO_PDF");
        byte[] restrictedPdf = pdfService.renderPlanPdf(
                ds, DISTRICT_SLUG, DISTRICT_NAME, caseManagerId, studentId, activeIepId, true);
        assertThat(new String(restrictedPdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
    }

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey)
                .query(Long.class)
                .single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, schoolId)
                .update();
        return userId;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
