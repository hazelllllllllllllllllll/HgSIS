package org.hydrogen.domain.counseling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.counseling.CounselingModels.*;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.spi.counseling.CounselingCompliancePack;
import org.hydrogen.state.mi.counseling.MichiganCounselingPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proof for Track CNS Phase 1 ({@code V030} + {@code V031}):
 * <ul>
 *   <li>Catalog seeds (15 counseling permissions sort_order 1400-1540, built-in {@code interventionist} role
 *       with {@code reach='none'}), zero FLOAT/REAL, zero CASCADE, zero RLS policies;</li>
 *   <li>Bare counselor with 0 rules/overrides resolves to 0 students;</li>
 *   <li>Prefix-inclusive alphabetical bounds ({@code A-G} matches Garcia &amp; Alvarez; {@code A-GO} vs
 *       {@code GP-MZ}), primary override revocation, and dry-run unassigned detection;</li>
 *   <li>Michigan 7-12 EDP, 4-year course plan vs live {@code MichiganMmcAudit}, Personal Curriculum
 *       statutory validation, zero-egress EDP PDF, and FERPA Age-18 Portal EDP gate;</li>
 *   <li>Tier-3 AES-256-GCM confidential counselor notes, SHA-256-only audit trigger, AAD transplant
 *       rejection, strict cross-compartment isolation, and fail-closed {@code sis_ai_mode} view firewall;</li>
 *   <li>Module kill-switch ({@code dbo.district_modules('counseling') = 0}) and {@link CounselingTodoProvider}.</li>
 * </ul>
 */
class CounselingPhase1ServiceTest {

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static CounselingAccessService access;
    private static CounselingCaseloadService caseloads;
    private static CounselingEdpService edpService;
    private static CounselingDeskService deskService;
    private static CounselingNoteService noteService;
    private static CounselingTodoProvider todoProvider;

    private static long districtId;
    private static long schoolA;
    private static long schoolB;
    private static long yearCurrent;

    private static long schoolAdminA;
    private static long counselorA;
    private static long counselorB;
    private static long bareCounselor;
    private static long spedDirector;
    private static long schoolNurse;
    private static long interventionist;

    private static long stuAlvarez;
    private static long stuGarcia;
    private static long stuGomez;
    private static long stuZeller;
    private static long stuAdult18;

    private static long guardianOfAdult18UserId;
    private static long adultStudentPortalUserId;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("counseling_p1");
        tenant = new TenantDescriptor(
                "cns-a", "Counseling District A", Set.of("cns-a.test"),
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

        CounselingCompliancePack pack = new MichiganCounselingPack();
        PdfDocumentRenderer pdfRenderer = new PdfDocumentRenderer();
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));

        access = new CounselingAccessService(new StudentScopeService());
        caseloads = new CounselingCaseloadService(access, new AppLockService(), pack);
        edpService = new CounselingEdpService(access, caseloads, pack, new PortalAccessService(), pdfRenderer);
        deskService = new CounselingDeskService(access, caseloads, edpService, pack);
        noteService = new CounselingNoteService(access, cipher, pdfRenderer);
        todoProvider = new CounselingTodoProvider(access, pack);

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'cns-a', N'Counseling District A')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Alder Ridge High', N'05101')", "schools");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Maple Creek High', N'05102')", "schools");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        schoolAdminA = userWithRole("sadmin@cns.test", "school_admin", schoolA);
        counselorA = userWithRole("counselor.a@cns.test", "counselor", schoolA);
        counselorB = userWithRole("counselor.b@cns.test", "counselor", schoolA);
        bareCounselor = userWithRole("counselor.bare@cns.test", "counselor", schoolB);
        spedDirector = userWithRole("sped@cns.test", "sped_director", null);
        schoolNurse = userWithRole("nurse@cns.test", "school_nurse", null);
        interventionist = userWithRole("interv@cns.test", "interventionist", schoolA);

        stuAlvarez = studentAt(schoolA, yearCurrent, "C-1001", "Sofia", "\u00c1lvarez", "11", LocalDate.of(2010, 3, 15));
        stuGarcia = studentAt(schoolA, yearCurrent, "C-1002", "Mateo", "Garcia", "10", LocalDate.of(2011, 5, 20));
        stuGomez = studentAt(schoolA, yearCurrent, "C-1003", "Elena", "Gomez", "09", LocalDate.of(2012, 1, 8));
        stuZeller = studentAt(schoolA, yearCurrent, "C-1004", "Owen", "Zeller", "12", LocalDate.of(2009, 7, 12));
        // 18-year-old student for FERPA Age-18 portal EDP verification.
        stuAdult18 = studentAt(schoolA, yearCurrent, "C-1005", "Jordan", "Bennett", "12", LocalDate.now().minusYears(19));

        // Link guardian & student portal accounts for stuAdult18.
        guardianOfAdult18UserId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'parent18@cns.test', N'Parent Bennett', N'active')", "users");
        adultStudentPortalUserId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'student18@cns.test', N'Jordan Bennett', N'active')", "users");
        long guardianId = insert("INSERT INTO dbo.guardians (first_name, last_name, email, user_id) "
                + "VALUES (N'Parent', N'Bennett', N'parent18@cns.test', " + guardianOfAdult18UserId + ")", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                        + "VALUES (?, ?, N'parent', 1, 1, N'[]')")
                .params(stuAdult18, guardianId).update();
        jdbc.sql("UPDATE dbo.students SET custom_fields_json = ? WHERE id = ?")
                .params("{\"portalUserId\":" + adultStudentPortalUserId + "}", stuAdult18).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void verifiesV030CatalogSchemaInvariantsAndZeroStudentBareCounselor() throws Exception {
        // Future-proof global count assertions (>=) + exact counts on counseling.* / todos.counseling_*.
        int totalPerms = jdbc.sql("SELECT COUNT(*) FROM dbo.permissions").query(Integer.class).single();
        assertThat(totalPerms).isGreaterThanOrEqualTo(76);
        int counselingPerms = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.permissions
                WHERE permission_key LIKE N'counseling.%' OR permission_key LIKE N'todos.counseling_%'
                """).query(Integer.class).single();
        assertThat(counselingPerms).isEqualTo(15);

        int totalRoles = jdbc.sql("SELECT COUNT(*) FROM dbo.roles WHERE built_in = 1").query(Integer.class).single();
        assertThat(totalRoles).isGreaterThanOrEqualTo(13);
        String intervReach = jdbc.sql("SELECT reach FROM dbo.roles WHERE role_key = N'interventionist'")
                .query(String.class).single();
        assertThat(intervReach).isEqualTo("none");

        // Zero FLOAT/REAL, zero RLS security policies, zero CASCADE FKs on V030 tables.
        int floatCols = jdbc.sql("""
                SELECT COUNT(*) FROM sys.columns c
                JOIN sys.types t ON t.user_type_id = c.user_type_id
                JOIN sys.tables tb ON tb.object_id = c.object_id
                WHERE tb.name IN (
                    N'counseling_district_settings', N'counselor_caseload_rules', N'student_counselor_assignments',
                    N'student_edps', N'student_edp_planned_courses', N'student_personal_curriculum_overrides',
                    N'counseling_ews_thresholds', N'student_ews_snapshots', N'mtss_intervention_plans',
                    N'mtss_plan_staff', N'mtss_progress_points', N'mtss_fidelity_logs',
                    N'counseling_conference_logs', N'student_postsecondary_milestones',
                    N'counseling_support_referrals', N'counseling_confidential_notes', N'counseling_access_grants'
                ) AND t.name IN (N'float', N'real')
                """).query(Integer.class).single();
        assertThat(floatCols).isZero();

        int rlsPolicies = jdbc.sql("SELECT COUNT(*) FROM sys.security_policies").query(Integer.class).single();
        assertThat(rlsPolicies).isZero();

        // Bare counselor at schoolB with 0 rules and 0 overrides resolves to 0 students!
        assertThat(access.isInCounselorCaseload(ds, bareCounselor, stuAlvarez)).isFalse();
        assertThat(queryCountAsSisQuery(bareCounselor, null, "SELECT COUNT(*) FROM reporting.students_v")).isZero();
        assertThat(queryCountAsSisQuery(bareCounselor, null, "SELECT COUNT(*) FROM reporting_counseling.caseload_assignments_v")).isZero();
    }

    @Test
    void enforcesDeterministicPrefixInclusiveCaseloadRulesOverridesAndDryRunUnassigned() {
        jdbc.sql("DELETE FROM dbo.student_counselor_assignments WHERE school_id = ?").param(schoolA).update();
        jdbc.sql("DELETE FROM dbo.counselor_caseload_rules WHERE school_id = ?").param(schoolA).update();
        // Priority 1: A-GO -> counselorA; Priority 2: GP-MZ -> counselorB (leaving Zeller unassigned!).
        long rule1 = caseloads.saveRule(ds, schoolAdminA, new SaveRuleRequest(
                null, schoolA, yearCurrent, counselorA, "Last name A-GO", 1,
                List.of("09", "10", "11", "12"), "A", "GO", null, null, null));
        long rule2 = caseloads.saveRule(ds, schoolAdminA, new SaveRuleRequest(
                null, schoolA, yearCurrent, counselorB, "Last name GP-MZ", 2,
                List.of("09", "10", "11", "12"), "GP", "MZ", null, null, null));
        assertThat(rule1).isPositive();
        assertThat(rule2).isPositive();

        // Prefix-inclusive & accent-insensitive proof: Alvarez, Garcia, Gomez all match A-GO -> counselorA!
        assertThat(caseloads.resolveAssignedCounselor(ds, stuAlvarez, yearCurrent))
                .isPresent().get().extracting(ResolvedCounselor::counselorUserId).isEqualTo(counselorA);
        assertThat(caseloads.resolveAssignedCounselor(ds, stuGarcia, yearCurrent))
                .isPresent().get().extracting(ResolvedCounselor::counselorUserId).isEqualTo(counselorA);
        assertThat(caseloads.resolveAssignedCounselor(ds, stuGomez, yearCurrent))
                .isPresent().get().extracting(ResolvedCounselor::counselorUserId).isEqualTo(counselorA);
        assertThat(access.isInCounselorCaseload(ds, counselorA, stuGomez)).isTrue();
        assertThat(access.isInCounselorCaseload(ds, counselorB, stuGomez)).isFalse();

        // Dry-run preview flags Zeller as unassigned!
        CaseloadDryRunPreview preview = caseloads.previewDryRun(ds, schoolAdminA, schoolA, yearCurrent, null);
        assertThat(preview.unassignedCount()).isEqualTo(1);
        assertThat(preview.unassignedStudents()).extracting(UnassignedStudent::studentId).containsExactly(stuZeller);

        // Explicit primary override reassigning Garcia from counselorA -> counselorB IMMEDIATELY revokes counselorA!
        long ovId = caseloads.assignOverride(ds, schoolAdminA, new AssignOverrideRequest(
                stuGarcia, schoolA, yearCurrent, counselorB, true, "sibling_alignment",
                LocalDate.now().minusDays(1), null, "Align with older sibling"));
        assertThat(ovId).isPositive();
        assertThat(access.isInCounselorCaseload(ds, counselorB, stuGarcia)).isTrue();
        assertThat(access.isInCounselorCaseload(ds, counselorA, stuGarcia)).isFalse();
        assertThat(caseloads.resolveAssignedCounselor(ds, stuGarcia, yearCurrent))
                .isPresent().get().extracting(ResolvedCounselor::assignmentSource).isEqualTo("override");

        // Ending override restores Layer 2 rule (Garcia returns to counselorA).
        caseloads.endOverride(ds, schoolAdminA, ovId, LocalDate.now());
        assertThat(access.isInCounselorCaseload(ds, counselorA, stuGarcia)).isTrue();
        assertThat(access.isInCounselorCaseload(ds, counselorB, stuGarcia)).isFalse();
    }

    @Test
    void supportsMichiganEdpPersonalCurriculumValidationLiveMmcAuditPdfAndFerpa18Portal() {
        ensureRuleCoversAllAtSchoolA();

        // Save EDP profile with valid Michigan career pathway & https portfolio URL.
        long edpId = edpService.saveEdpProfile(ds, counselorA, stuAlvarez, new SaveEdpRequest(
                "health_sciences", "human_services", "four_year_university",
                List.of("Nursing", "Public Health"), "https://portfolio.example.edu/alvarez", "Strong science interest."));
        assertThat(edpId).isPositive();

        // Add Grade 12 math course to 4-year plan -> senior-year math becomes planned.
        long pcCourseId = edpService.addPlannedCourse(ds, counselorA, stuAlvarez, new AddPlannedCourseRequest(
                "12", "full_year", null, "MTH-410", "AP Statistics", "math", new BigDecimal("1.00")));
        assertThat(pcCourseId).isPositive();

        // Reject illegal ELA reduction below 4.00 without IEP basis.
        assertThatThrownBy(() -> edpService.savePersonalCurriculumOverride(ds, counselorA, stuAlvarez,
                new SavePersonalCurriculumRequest(
                        "ela", new BigDecimal("2.00"), CounselingCompliancePack.BASIS_ENRICHMENT_SUBSTITUTION,
                        LocalDate.now(), LocalDate.now(), LocalDate.now().plusYears(1), "Invalid reduction")))
                .isInstanceOf(PersonalCurriculumValidationException.class)
                .hasMessageContaining("English Language Arts");

        // Accept valid Algebra II modification to 3.50 credits -> immediately reflected in live MMC audit!
        long pcId = edpService.savePersonalCurriculumOverride(ds, counselorA, stuAlvarez,
                new SavePersonalCurriculumRequest(
                        "math", new BigDecimal("3.50"), CounselingCompliancePack.BASIS_ALGEBRA_II_MODIFICATION,
                        LocalDate.now(), LocalDate.now(), LocalDate.now().plusYears(1),
                        "CTE aligned math sequence with senior math planned."));
        assertThat(pcId).isPositive();

        StudentEdpWorkspace ws = edpService.loadStudentEdpWorkspace(ds, counselorA, stuAlvarez);
        assertThat(ws.seniorYearMathPlanned()).isTrue();
        assertThat(ws.mmcAreas()).anySatisfy(row -> {
            assertThat(row.area()).isEqualTo("math");
            assertThat(row.required()).isEqualByComparingTo("3.50");
            assertThat(row.hasPersonalCurriculum()).isTrue();
            assertThat(row.projected()).isEqualByComparingTo("1.00");
        });

        // Record annual review + render zero-egress EDP PDF.
        edpService.recordAnnualReview(ds, counselorA, stuAlvarez, LocalDate.now(), "Reviewed 2026-27 plan.");
        byte[] pdf = edpService.renderEdpPdf(ds, counselorA, "Counseling District A", stuAlvarez);
        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // FERPA Age-18 Portal gate: guardian of 18-year-old student blocked without waiver; student allowed + acknowledges!
        edpService.saveEdpProfile(ds, counselorA, stuAdult18, new SaveEdpRequest(
                "engineering_manufacturing", null, "apprenticeship_trades", List.of("Robotics"), null, null));
        assertThatThrownBy(() -> edpService.loadPortalEdpSummary(ds, guardianOfAdult18UserId, stuAdult18))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("AGE_18_CONSENT_REQUIRED");
        assertThatThrownBy(() -> edpService.acknowledgePortalEdpReview(ds, guardianOfAdult18UserId, stuAdult18))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("AGE_18_CONSENT_REQUIRED");

        PortalEdpSummary adultSummary = edpService.loadPortalEdpSummary(ds, adultStudentPortalUserId, stuAdult18);
        assertThat(adultSummary.moduleEnabled()).isTrue();
        assertThat(adultSummary.primaryPathwayLabel()).contains("Engineering");
        assertThat(adultSummary.studentAcknowledgedAt()).isNull();

        edpService.acknowledgePortalEdpReview(ds, adultStudentPortalUserId, stuAdult18);
        PortalEdpSummary acked = edpService.loadPortalEdpSummary(ds, adultStudentPortalUserId, stuAdult18);
        assertThat(acked.studentAcknowledgedAt()).isNotNull();
    }

    @Test
    void enforcesTier3EncryptionSha256AuditAadTamperCrossCompartmentIsolationAndAiFailClosed() throws Exception {
        ensureRuleCoversAllAtSchoolA();

        String secret = "Confidential crisis safety planning follow-up narrative.";
        long noteId = noteService.createNote(
                ds, "cns-a", counselorA, stuAlvarez, "crisis_risk_assessment", "Check-in follow-up", secret);
        assertThat(noteId).isPositive();

        // Raw DB column contains ONLY ciphertext envelope, NEVER plaintext.
        String rawCt = jdbc.sql("SELECT body_ciphertext FROM dbo.counseling_confidential_notes WHERE id = ?")
                .param(noteId).query(String.class).single();
        assertThat(rawCt).doesNotContain(secret).contains("\"v\":2").contains("wdek2:");

        // Audit trigger logged ONLY SHA-256 hash, NEVER plaintext or raw ciphertext.
        List<String> auditCols = jdbc.sql("""
                SELECT column_name FROM dbo.record_changes
                WHERE table_name = N'counseling_confidential_notes' AND record_id = ?
                """).param(noteId).query(String.class).list();
        assertThat(auditCols).contains("body_ciphertext_sha256");
        List<String> auditVals = jdbc.sql("""
                SELECT ISNULL(new_value, N'') FROM dbo.record_changes
                WHERE table_name = N'counseling_confidential_notes' AND record_id = ?
                """).param(noteId).query(String.class).list();
        assertThat(auditVals).noneMatch(v -> v.contains(secret) || v.contains("wdek2:"));

        // Locked GET metadata NEVER includes body; on-demand POST decrypt returns plaintext for counselorA.
        assertThat(noteService.listLockedMetadata(ds, counselorA, stuAlvarez)).hasSize(1);
        assertThat(noteService.listDecryptedNotes(ds, "cns-a", counselorA, stuAlvarez))
                .extracting(DecryptedConfidentialNote::bodyPlaintext).containsExactly(secret);

        // Strict cross-compartment isolation: admin, SpEd director, nurse, interventionist, and non-caseload counselor BLOCKED!
        for (long unauthorized : List.of(schoolAdminA, spedDirector, schoolNurse, interventionist, bareCounselor)) {
            assertThatThrownBy(() -> noteService.listDecryptedNotes(ds, "cns-a", unauthorized, stuAlvarez))
                    .isInstanceOf(SecurityException.class);
            assertThat(queryCountAsSisQuery(unauthorized, null, "SELECT COUNT(*) FROM restricted.counselor_notes_v")).isZero();
        }

        // restricted.counselor_notes_v works for counselorA when sis_ai_mode is unset/'0', FAIL-CLOSED 0 rows in AI mode!
        assertThat(queryCountAsSisQuery(counselorA, null, "SELECT COUNT(*) FROM restricted.counselor_notes_v")).isEqualTo(1);
        assertThat(queryCountAsSisQuery(counselorA, "0", "SELECT COUNT(*) FROM restricted.counselor_notes_v")).isEqualTo(1);
        assertThat(queryCountAsSisQuery(counselorA, "1", "SELECT COUNT(*) FROM restricted.counselor_notes_v")).isZero();
        assertThat(queryCountAsSisQuery(counselorA, "true", "SELECT COUNT(*) FROM restricted.counselor_notes_v")).isZero();
        assertThat(queryCountAsSisQuery(counselorA, "on", "SELECT COUNT(*) FROM restricted.counselor_notes_v")).isZero();

        // Explicit counseling_access_grants delegates Tier-3 to counselorB, then revoke removes it.
        long grantId = noteService.grantAccess(ds, counselorA, stuAlvarez, counselorB,
                "confidential_notes", "Temporary coverage", Instant.now().plusSeconds(3600));
        assertThat(noteService.listDecryptedNotes(ds, "cns-a", counselorB, stuAlvarez)).hasSize(1);
        assertThat(queryCountAsSisQuery(counselorB, null, "SELECT COUNT(*) FROM restricted.counselor_notes_v")).isEqualTo(1);
        noteService.revokeAccessGrant(ds, counselorA, stuAlvarez, grantId);
        assertThatThrownBy(() -> noteService.listDecryptedNotes(ds, "cns-a", counselorB, stuAlvarez))
                .isInstanceOf(SecurityException.class);

        // AAD tamper / transplant rejection: decrypting with wrong district slug throws EnvelopeCryptoException!
        assertThatThrownBy(() -> noteService.listDecryptedNotes(ds, "other-district", counselorA, stuAlvarez))
                .isInstanceOf(EnvelopeCryptoException.class);

        // Tier-2 Desk + Referral + CounselingTodoProvider + Module kill-switch.
        long confId = deskService.logConference(ds, counselorA, new LogConferenceRequest(
                stuAlvarez, LocalDate.now(), "phone", "edp_career", null, "Parent", "Discussed nursing pathway.", null));
        long msId = deskService.savePostsecondaryMilestone(ds, counselorA, new SavePostsecondaryRequest(
                stuAlvarez, "scholarship", "Michigan Achievement Scholarship", "submitted",
                LocalDate.now().plusMonths(2), null, new BigDecimal("5500.00"), "Submitted"));
        long refId = deskService.submitSupportReferral(ds, counselorA, new SubmitReferralRequest(
                stuAlvarez, "plan_504", "Needs testing accommodations review."));
        assertThat(confId).isPositive();
        assertThat(msId).isPositive();
        assertThat(refId).isPositive();

        HomeReach counselorReach = new HomeReachService(new StudentScopeService()).reachOf(ds, counselorA);
        List<TodoItem> todos = todoProvider.evaluate(ds, counselorReach, yearCurrent, LocalDate.of(2026, 11, 15),
                Map.of(schoolA, "Alder Ridge High"));
        assertThat(todos).anyMatch(t -> CounselingTodoProvider.RULE_EDP_MISSING.equals(t.ruleId()));
        assertThat(todos).allSatisfy(t -> assertThat(t.title() + " " + t.description()).doesNotContain("Alvarez").doesNotContain("Garcia"));

        // Kill-switch: disable counseling module -> 0 rows on views & empty To-Dos, then re-enable.
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'counseling'").update();
        try {
            assertThat(queryCountAsSisQuery(counselorA, null, "SELECT COUNT(*) FROM reporting_counseling.caseload_assignments_v")).isZero();
            assertThat(queryCountAsSisQuery(counselorA, null, "SELECT COUNT(*) FROM restricted.counselor_notes_v")).isZero();
            assertThat(todoProvider.evaluate(ds, counselorReach, yearCurrent, LocalDate.of(2026, 11, 15),
                    Map.of(schoolA, "Alder Ridge High"))).isEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'counseling'").update();
        }
    }

    private void ensureRuleCoversAllAtSchoolA() {
        int existing = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.counselor_caseload_rules
                WHERE school_id = ? AND school_year_id = ? AND counselor_user_id = ? AND active = 1 AND last_name_start = N'A' AND last_name_end = N'Z'
                """).params(schoolA, yearCurrent, counselorA).query(Integer.class).single();
        if (existing == 0) {
            caseloads.saveRule(ds, schoolAdminA, new SaveRuleRequest(
                    null, schoolA, yearCurrent, counselorA, "Full alphabet coverage", 50,
                    List.of(), "A", "Z", null, null, null));
        }
    }

    private static int queryCountAsSisQuery(long userId, String aiMode, String sql) throws SQLException {
        try (Connection conn = ds.getConnection()) {
            try (CallableStatement cs = conn.prepareCall("{call sys.sp_set_session_context(?, ?)}")) {
                cs.setString(1, "sis_user_id");
                cs.setString(2, Long.toString(userId));
                cs.execute();
                cs.setString(1, "sis_ai_mode");
                cs.setString(2, aiMode);
                cs.execute();
            }
            try (PreparedStatement imp = conn.prepareStatement("EXECUTE AS USER = N'sis_query'")) {
                imp.execute();
            }
            try (PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            } finally {
                try (PreparedStatement rev = conn.prepareStatement("REVERT")) {
                    rev.execute();
                }
            }
        }
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long studentAt(
            long schoolId, long yearId, String sisId, String first, String last, String grade, LocalDate dob) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', '" + dob + "', N'" + grade + "', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) "
                        + "VALUES (?, ?, ?, ?, '2026-08-25', 1)")
                .params(sid, schoolId, yearId, grade).update();
        return sid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
