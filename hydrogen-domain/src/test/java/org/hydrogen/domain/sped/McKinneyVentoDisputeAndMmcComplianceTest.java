package org.hydrogen.domain.sped;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.state.StateCompliancePacks;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.StabilityDisputeDocument;
import org.hydrogen.documents.StabilityDisputeRenderer;
import org.hydrogen.documents.StudentHeader;
import org.hydrogen.documents.TranscriptDocument;
import org.hydrogen.domain.enrollment.EnrollmentService;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.preenrollment.PreEnrollmentAccessService;
import org.hydrogen.domain.preenrollment.PreEnrollmentModels.CreatePacketRequest;
import org.hydrogen.domain.preenrollment.PreEnrollmentModels.PromotionResult;
import org.hydrogen.domain.preenrollment.PreEnrollmentService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.AdvanceFlepMonitoringCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.CreateStabilityCaseCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StabilityCaseSummary;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StudentElProfile;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.state.mi.grading.MichiganMmcAudit;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * End-to-end compliance proof suite for Wave C3 Track C3-B ({@code V069}):
 * <ul>
 *   <li>Class-of-2028 PA 105 Personal Finance (0.50 credits), course-level MMC sub-requirements,
 *       and suppression of {@code (PC)} tags on external official transcripts;</li>
 *   <li>2-question Michigan Home Language Survey auto-intake into {@code dbo.student_el_profiles}
 *       with 30-day start-of-year and 14-day mid-year statutory clocks, longitudinal WIDA history,
 *       Michigan 4.80 ACCESS / 5.00 Alt ACCESS exit gates, and FLEP M1–M4 reviews;</li>
 *   <li>McKinney-Vento immediate-enrollment bypass (missing residency/birth cert/MCIR/DOB),
 *       write-only {@code dbo.stability_intake_referrals} queue, and automatic inbound records transfer;</li>
 *   <li>Tier-3B sealed McKinney-Vento disputes ({@code stability.disputes_manage} strictly liaison-only),
 *       stay-put lock ({@code hasOpenDispute}), Written Explanation &amp; Appeal Rights PDF rendering,
 *       sealed Best Interest Determination ({@code cost_excluded_attested}), and automatic categorical
 *       free meal eligibility bridge ({@code direct_cert_homeless} / {@code direct_cert_foster}).</li>
 * </ul>
 */
class McKinneyVentoDisputeAndMmcComplianceTest {

    private static final String DISTRICT_SLUG = "c3b-compliance";
    private static final String DISTRICT_NAME = "Lakeside Community Schools";
    private static final LocalDate YEAR_START = LocalDate.of(2026, 8, 25);

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;

    private static long schoolA;
    private static long yearId;
    private static long districtAdminId;
    private static long registrarId;
    private static long elDirectorId;
    private static long stabilityLiaisonId;

    private static PreEnrollmentService preEnrollmentService;
    private static SpecialProgramsMultiService multiService;
    private static StabilityLiaisonService stabilityService;

    @BeforeAll
    static void setUp() throws SQLException {
        dbName = SharedSqlServer.createDatabase("c3b_mv_el_mmc");
        String url = SharedSqlServer.jdbcUrl(dbName);
        ds = new DriverManagerDataSource(url, SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                DISTRICT_SLUG, DISTRICT_NAME, Set.of("c3b.test"),
                url, null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);
        jdbc = JdbcClient.create(ds);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'c3b-compliance', N'Lakeside Community Schools')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Lakeside High School', N'06910')");
        yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        districtAdminId = createUserWithRole("admin@c3b.test", "Alex Admin", "district_admin", null);
        registrarId = createUserWithRole("reg@c3b.test", "Jordan Registrar", "registrar", schoolA);
        elDirectorId = createUserWithRole("eldir@c3b.test", "Maya ElDirector", "special_programs_director", null);
        stabilityLiaisonId = createUserWithRole("liaison@c3b.test", "Sam StabilityLiaison", "student_stability_liaison", null);

        var pack = StateCompliancePacks.find("MI").orElseThrow();
        var locks = new AppLockService();
        var enrollmentService = new EnrollmentService(pack, locks);
        var studentService = new StudentService(pack, locks, enrollmentService);
        preEnrollmentService = new PreEnrollmentService(
                new PreEnrollmentAccessService(), studentService, new StudentScopeService(), locks);

        var spedAccess = new SpedAccessService();
        var settings = new SpedDistrictSettingsService(spedAccess, MichiganSpecialProgramsPack.INSTANCE);
        multiService = new SpecialProgramsMultiService(settings, locks);

        var stabilityCipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        stabilityService = new StabilityLiaisonService(
                new StabilityAccessService(), settings, stabilityCipher, locks);
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void classOf2028PersonalFinanceSubRequirementsAndOfficialTranscriptPcSuppression() {
        MichiganMmcAudit auditor = new MichiganMmcAudit();
        List<TranscriptEntry> fullLegacyEntries = List.of(
                entry(1L, "ELA-1", "English 9-12", "ela", "4.00"),
                entry(2L, "MTH-1", "Algebra I", "math", "1.00"),
                entry(3L, "MTH-2", "Geometry", "math", "1.00"),
                entry(4L, "MTH-3", "Algebra II", "math", "1.00"),
                entry(5L, "MTH-4", "Pre-Calculus", "math", "1.00"),
                entry(6L, "SCI-1", "Biology", "science", "1.00"),
                entry(7L, "SCI-2", "Chemistry", "science", "2.00"),
                entry(8L, "SOC-1", "US History", "social_studies", "1.00"),
                entry(9L, "SOC-2", "World History", "social_studies", "1.00"),
                entry(10L, "SOC-3", "Civics", "social_studies", "0.50"),
                entry(11L, "SOC-4", "Economics", "social_studies", "0.50"),
                entry(12L, "WL-1", "Spanish I-II", "world_language", "2.00"),
                entry(13L, "ART-1", "Band", "vp_arts", "1.00"),
                entry(14L, "PE-1", "PE & Health", "pe_health", "1.00"),
                entry(15L, "EL-1", "Electives", "elective", "4.00"));

        // Class of 2027 (ninthGradeEntryYear = 2023) passes with 8 legacy areas.
        GraduationAudit class2027 = auditor.audit(new GraduationAuditInput(
                List.of(), fullLegacyEntries, List.of(), "12", 2023));
        assertThat(class2027.status()).isEqualTo(GraduationAudit.Status.MET);
        assertThat(class2027.areas()).hasSize(8);

        // Class of 2028 (ninthGradeEntryYear = 2024) fails without 0.50 Personal Finance!
        GraduationAudit class2028MissingPf = auditor.audit(new GraduationAuditInput(
                List.of(), fullLegacyEntries, List.of(), "12", 2024));
        assertThat(class2028MissingPf.status()).isEqualTo(GraduationAudit.Status.ACTION_NEEDED);
        assertThat(class2028MissingPf.areas()).anySatisfy(a -> {
            assertThat(a.area()).isEqualTo("personal_finance");
            assertThat(a.required()).isEqualByComparingTo("0.50");
            assertThat(a.met()).isFalse();
        });

        // Adding Personal Finance + sub-requirements passes when all sub-requirements are met,
        // and flags missing online_learning_experience when sub-requirements are populated.
        List<TranscriptEntry> withPf = new java.util.ArrayList<>(fullLegacyEntries);
        withPf.add(entry(16L, "FIN-1", "Personal Finance", "personal_finance", "0.50"));
        Map<Long, String> subMapMissingOnline = Map.ofEntries(
                Map.entry(2L, "algebra_1"),
                Map.entry(3L, "geometry"),
                Map.entry(4L, "algebra_2"),
                Map.entry(5L, "grade_12_math"),
                Map.entry(6L, "biology"),
                Map.entry(7L, "chemistry_or_physics"),
                Map.entry(8L, "us_history"),
                Map.entry(9L, "world_history"),
                Map.entry(10L, "civics"),
                Map.entry(11L, "economics"),
                Map.entry(16L, "personal_finance"));
        GraduationAudit missingOnline = auditor.audit(
                new GraduationAuditInput(List.of(), withPf, List.of(), "12", 2024),
                2028,
                new BigDecimal("0.50"),
                "math",
                subMapMissingOnline);
        assertThat(missingOnline.status()).isEqualTo(GraduationAudit.Status.ACTION_NEEDED);
        assertThat(missingOnline.coreShortfalls()).extracting(GraduationAudit.CoreShortfall::area)
                .contains("online_learning_experience");

        // Official external transcript MUST suppress (PC) tag (P1-21 / 34 CFR 104.4); unofficial retains it.
        TranscriptDocument.MmcSummary mmcWithPc = new TranscriptDocument.MmcSummary(
                "Met", new BigDecimal("22.00"), new BigDecimal("22.00"),
                List.of(new TranscriptDocument.MmcAreaRow(
                        "Mathematics", new BigDecimal("3.50"), new BigDecimal("3.50"),
                        new BigDecimal("0.00"), true, true)));
        DistrictHeader districtHeader = new DistrictHeader(DISTRICT_NAME, "82010", "Lakeside High School", "06910");
        StudentHeader studentHeader = new StudentHeader(
                "Maya", "Reyes", LocalDate.of(2010, 4, 12), "LK-2028", "9001234567", "11", 2028, YEAR_START);
        TranscriptDocument.GpaSummary gpa = new TranscriptDocument.GpaSummary(
                new BigDecimal("3.800"), new BigDecimal("3.900"),
                new BigDecimal("22.00"), new BigDecimal("22.00"), 15);

        PdfDocumentRenderer pdfRenderer = new PdfDocumentRenderer();
        String officialXhtml = pdfRenderer.renderXhtml(new TranscriptDocument(
                districtHeader, studentHeader, true, LocalDate.of(2027, 5, 1),
                List.of(), gpa, mmcWithPc, List.of(), null));
        String unofficialXhtml = pdfRenderer.renderXhtml(new TranscriptDocument(
                districtHeader, studentHeader, false, LocalDate.of(2027, 5, 1),
                List.of(), gpa, mmcWithPc, List.of(), null));
        assertThat(officialXhtml).doesNotContain("(PC)");
        assertThat(unofficialXhtml).contains("(PC)");
    }

    @Test
    void hlsAutoIntake14DayMidYearClockOverdueAlertsAndWida480ExitGate() {
        // Mid-year enrollment (>30 days after Aug 25) triggers 14-day screening & parent notice deadline.
        LocalDate midYearEntry = LocalDate.of(2026, 11, 2);
        long packetId = preEnrollmentService.createPacket(
                ds,
                registrarId,
                new CreatePacketRequest(
                        schoolA, "Tariq", null, "Saleh", null,
                        LocalDate.of(2011, 8, 9), "M", "10", null, null, null,
                        "500 Pine Ave", null, "Livonia", "MI", "48150", midYearEntry, "E1", true, null),
                new PreEnrollmentService.ComplianceIntakeOptions("English", "Arabic", false, false));

        preEnrollmentService.updateChecklistItem(ds, registrarId, packetId, "residency_proof", "verified", null);
        preEnrollmentService.updateChecklistItem(ds, registrarId, packetId, "birth_certificate", "verified", null);
        preEnrollmentService.updateChecklistItem(ds, registrarId, packetId, "immunization_mcir", "verified", null);
        PromotionResult promoted = preEnrollmentService.approveAndEnroll(ds, registrarId, packetId, true, "Enrolled");

        long studentId = promoted.studentId();
        StudentElProfile seeded = multiService.getElProfileForStudent(ds, elDirectorId, studentId).orElseThrow();
        assertThat(seeded.elStatus()).isEqualTo("initial_screening");
        assertThat(seeded.homeLanguageCode()).isEqualTo("ar");

        // As of 15 days after mid-year entry (Nov 17), both 14-day screening & parent notice clocks are overdue!
        List<SpecialProgramsMultiService.ElComplianceAlert> overdue = multiService.listOverdueElClocks(
                ds, elDirectorId, schoolA, midYearEntry.plusDays(15));
        assertThat(overdue).anySatisfy(alert -> {
            assertThat(alert.studentId()).isEqualTo(studentId);
            assertThat(alert.screeningOverdue()).isTrue();
            assertThat(alert.parentNoticeOverdue()).isTrue();
            assertThat(alert.screeningDueOn()).isEqualTo(LocalDate.of(2026, 11, 16));
            assertThat(alert.parentNoticeDueOn()).isEqualTo(LocalDate.of(2026, 11, 16));
        });

        // WIDA Screener 3.20 transitions student from initial_screening -> active_el and appends history.
        multiService.recordWidaAssessment(ds, elDirectorId, studentId,
                new SpecialProgramsMultiService.RecordWidaAssessmentCommand(
                        "wida_screener", LocalDate.of(2026, 11, 12),
                        new BigDecimal("3.20"), new BigDecimal("3.50"), new BigDecimal("3.00"),
                        new BigDecimal("3.10"), new BigDecimal("3.20"), LocalDate.of(2026, 11, 13)));
        StudentElProfile afterScreener = multiService.getElProfileForStudent(ds, elDirectorId, studentId).orElseThrow();
        assertThat(afterScreener.elStatus()).isEqualTo("active_el");

        // WIDA ACCESS 4.70 is BELOW Michigan's 4.80 exit gate -> advanceFlepMonitoring MUST reject!
        multiService.recordWidaAssessment(ds, elDirectorId, studentId,
                new SpecialProgramsMultiService.RecordWidaAssessmentCommand(
                        "wida_access", LocalDate.of(2027, 2, 20),
                        new BigDecimal("4.70"), new BigDecimal("4.90"), new BigDecimal("4.50"),
                        new BigDecimal("4.70"), new BigDecimal("4.60"), null));
        assertThatThrownBy(() -> multiService.advanceFlepMonitoring(
                ds, elDirectorId, studentId, new AdvanceFlepMonitoringCommand(LocalDate.of(2027, 5, 1), null, null)))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("4.80");

        // WIDA ACCESS 4.80 meets Michigan exit gate -> succeeds and retains both historical WIDA rows!
        multiService.recordWidaAssessment(ds, elDirectorId, studentId,
                new SpecialProgramsMultiService.RecordWidaAssessmentCommand(
                        "wida_access", LocalDate.of(2027, 3, 1),
                        new BigDecimal("4.80"), new BigDecimal("5.00"), new BigDecimal("4.70"),
                        new BigDecimal("4.80"), new BigDecimal("4.70"), null));
        StudentElProfile flep1 = multiService.advanceFlepMonitoring(
                ds, elDirectorId, studentId, new AdvanceFlepMonitoringCommand(LocalDate.of(2027, 5, 1), null, null));
        assertThat(flep1.elStatus()).isEqualTo("flep_monitoring");
        assertThat(flep1.flepMonitoringYear()).isEqualTo(1);
        assertThat(multiService.listWidaHistory(ds, elDirectorId, studentId)).hasSize(3);

        // Recording a FLEP M1 review with academic_status = 're_identified' transitions student back to active_el.
        SpecialProgramsMultiService.FlepMonitoringReview review = multiService.recordFlepMonitoringReview(
                ds, elDirectorId, studentId,
                new SpecialProgramsMultiService.RecordFlepReviewCommand(1, LocalDate.of(2027, 10, 15), "re_identified", "Needs ELD support"));
        assertThat(review.academicStatus()).isEqualTo("re_identified");
        assertThat(multiService.getElProfileForStudent(ds, elDirectorId, studentId).orElseThrow().elStatus())
                .isEqualTo("active_el");
    }

    @Test
    void mckinneyVentoImmediateBypassDisputeLockPdfBidAndCategoricalFreeMealBridge() {
        // 1. Immediate-enrollment bypass with missing DOB and missing residency/birth cert/MCIR.
        long mvPacketId = preEnrollmentService.createPacket(
                ds,
                registrarId,
                new CreatePacketRequest(
                        schoolA, "Jordan", null, "Ellis", null,
                        null, "M", "11", null, "English", "Northside High School",
                        null, null, null, null, null, LocalDate.of(2026, 9, 10), "E1", true, null),
                new PreEnrollmentService.ComplianceIntakeOptions("English", "English", true, true));

        PromotionResult enrolled = preEnrollmentService.approveAndEnroll(ds, registrarId, mvPacketId, true, "Immediate entry");
        long mvStudentId = enrolled.studentId();

        // Liaison sees pending silent referral; district_admin & registrar are denied!
        assertThatThrownBy(() -> stabilityService.listPendingIntakeReferrals(ds, districtAdminId))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> stabilityService.listPendingIntakeReferrals(ds, registrarId))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThat(stabilityService.listPendingIntakeReferrals(ds, stabilityLiaisonId))
                .anySatisfy(ref -> {
                    assertThat(ref.studentId()).isEqualTo(mvStudentId);
                    assertThat(ref.unaccompaniedYouth()).isTrue();
                });

        // 2. Create McKinney-Vento case -> automatically bridges categorical FREE meals (direct_cert_homeless, P1-19)!
        StabilityCaseSummary mvCase = stabilityService.createCase(
                ds, DISTRICT_SLUG, stabilityLiaisonId,
                new CreateStabilityCaseCommand(
                        mvStudentId, yearId, "mckinney_vento", LocalDate.of(2026, 9, 11),
                        "doubled_up", true, schoolA, null, null, stabilityLiaisonId,
                        "Unaccompanied youth staying temporarily with family friend."));

        var mealElig = jdbc.sql("""
                        SELECT eligibility_status, basis_code, is_cep_identified, active
                        FROM dbo.cafeteria_student_eligibility
                        WHERE student_id = ? AND school_year_id = ? AND active = 1
                        """)
                .params(mvStudentId, yearId)
                .query((rs, n) -> List.of(
                        rs.getString("eligibility_status"),
                        rs.getString("basis_code"),
                        String.valueOf(rs.getBoolean("is_cep_identified")),
                        String.valueOf(rs.getBoolean("active"))))
                .single();
        assertThat(mealElig).containsExactly("free", "direct_cert_homeless", "true", "true");

        // 3. Sealed Best Interest Determination (BID) requires cost_excluded_attested = true (P1-18).
        assertThatThrownBy(() -> stabilityService.recordBestInterestDetermination(
                ds, DISTRICT_SLUG, stabilityLiaisonId,
                new StabilityLiaisonService.RecordBidCommand(
                        mvCase.id(), LocalDate.of(2026, 9, 12), false, null, null, "Invalid cost-included BID")))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("cost");

        StabilityLiaisonService.StabilityBidRecord bid = stabilityService.recordBestInterestDetermination(
                ds, DISTRICT_SLUG, stabilityLiaisonId,
                new StabilityLiaisonService.RecordBidCommand(
                        mvCase.id(), LocalDate.of(2026, 9, 12), true, "MDHHS Specialist R. Patel",
                        LocalDate.of(2026, 9, 12), "Continuity with AP coursework and senior counselor supports school of origin."));
        assertThat(bid.costExcludedAttested()).isTrue();
        assertThat(bid.factorsPlaintext()).contains("school of origin");

        // 4. Sealed Dispute: district_admin & registrar DENIED; stability_liaison opens, locks stay-put, renders PDF!
        String secretRationale = "Student has attended Lakeside High for 3 years; school-of-origin placement disputed by neighboring LEA.";
        StabilityLiaisonService.OpenDisputeCommand openCmd = new StabilityLiaisonService.OpenDisputeCommand(
                mvCase.id(), LocalDate.of(2026, 9, 14), "district_review", true, true, null, secretRationale);
        assertThatThrownBy(() -> stabilityService.openDispute(ds, DISTRICT_SLUG, districtAdminId, openCmd))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> stabilityService.openDispute(ds, DISTRICT_SLUG, registrarId, openCmd))
                .isInstanceOf(SpedAccessDeniedException.class);

        StabilityLiaisonService.StabilityDisputeSummary dispute =
                stabilityService.openDispute(ds, DISTRICT_SLUG, stabilityLiaisonId, openCmd);
        assertThat(dispute.disputeStage()).isEqualTo("district_review");
        assertThat(dispute.pendingEnrollmentEnforced()).isTrue();
        assertThat(dispute.pendingTransportEnforced()).isTrue();
        assertThat(stabilityService.hasOpenDispute(ds, mvStudentId)).isTrue();
        assertThat(stabilityService.hasPendingEnrollmentLock(ds, mvStudentId)).isTrue();
        assertThat(stabilityService.hasPendingTransportLock(ds, mvStudentId)).isTrue();

        // Decryption returns exact plaintext; dbo.record_changes contains ONLY SHA-256 hex digest!
        assertThat(stabilityService.decryptDispute(ds, DISTRICT_SLUG, stabilityLiaisonId, dispute.id()).rationalePlaintext())
                .isEqualTo(secretRationale);
        List<String> auditVals = jdbc.sql("""
                        SELECT new_value FROM dbo.record_changes
                        WHERE table_name = N'student_stability_disputes' AND record_id = ? AND new_value IS NOT NULL
                        """)
                .param(dispute.id())
                .query(String.class)
                .list();
        assertThat(auditVals).noneMatch(v -> v.contains("neighboring LEA"));
        assertThat(auditVals).anyMatch(v -> v.matches("^[0-9A-F]{64}$"));

        // Render statutory McKinney-Vento Written Explanation & Notice of Appeal Rights PDF.
        DistrictHeader districtHeader = new DistrictHeader(DISTRICT_NAME, "82010", "Lakeside High School", "06910");
        byte[] pdfBytes = stabilityService.renderDisputeNoticePdf(
                ds, DISTRICT_SLUG, stabilityLiaisonId, dispute.id(),
                districtHeader, "Sam StabilityLiaison", "liaison@c3b.test",
                "Wayne RESA Homeless Coordinator", "resa@wayne.test", null);
        assertThat(pdfBytes.length).isGreaterThan(1000);
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        String noticeXhtml = new StabilityDisputeRenderer().renderXhtml(new StabilityDisputeDocument(
                districtHeader, dispute.id(), mvCase.id(), "Jordan Ellis", "3000000", "11",
                "Lakeside High School", "district_review", LocalDate.of(2026, 9, 14), LocalDate.of(2026, 9, 14),
                true, true, secretRationale, "Sam StabilityLiaison", "liaison@c3b.test",
                "Wayne RESA Homeless Coordinator", "resa@wayne.test", null, Instant.now()));
        assertThat(noticeXhtml)
                .contains("42 U.S.C. 11432(g)(3)(E)")
                .contains("ENFORCED")
                .contains("Michigan Department of Education")
                .contains(secretRationale);

        // Advance stage district_review -> mde_appeal (stay-put stays locked) -> resolved_overturned (releases lock).
        stabilityService.advanceDisputeStage(
                ds, DISTRICT_SLUG, stabilityLiaisonId, dispute.id(),
                "mde_appeal", true, true, LocalDate.of(2026, 9, 18), null);
        assertThat(stabilityService.hasOpenDispute(ds, mvStudentId)).isTrue();

        stabilityService.advanceDisputeStage(
                ds, DISTRICT_SLUG, stabilityLiaisonId, dispute.id(),
                "resolved_overturned", false, false, LocalDate.of(2026, 9, 25), null);
        assertThat(stabilityService.hasOpenDispute(ds, mvStudentId)).isFalse();
    }

    private static TranscriptEntry entry(long id, String code, String title, String area, String credits) {
        BigDecimal c = new BigDecimal(credits);
        return new TranscriptEntry(
                id, code, title, "A", "standard", true, area, c, c, true, c,
                new BigDecimal("4.000"), new BigDecimal("4.000"), false, false, Instant.EPOCH);
    }

    private static long createUserWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?")
                .param(roleKey).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, schoolId).update();
        return userId;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
