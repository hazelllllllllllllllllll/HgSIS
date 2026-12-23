package org.hydrogen.domain.sped.intake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.domain.sped.SupportPlan;
import org.hydrogen.domain.sped.SupportPlanService;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.CommitTransferDraftCommand;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.CommitTransferDraftResult;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ExtractedDocument;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ParseDraftRequest;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.TransferIepDraft;
import org.hydrogen.spi.AiProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server integration tests for {@link TransferIepTextExtractor} and {@link TransferIepParserService}
 * ({@code T2-09}, {@code V093}):
 * <ul>
 *   <li>Pure-JVM PDF validation ({@code %PDF-}, 10 MiB max, polyglot rejection, SHA-256 fingerprint) and extraction;</li>
 *   <li>Hard Never-Auto-Commit Gate: parsing writes ONLY to {@code dbo.transfer_iep_intake_drafts} and never creates
 *       {@code dbo.support_plans} or Tier 3 {@code dbo.plan_clinical_notes} rows;</li>
 *   <li>Deterministic heading/regex fallback when {@link AiProvider} is absent or ZDR-unverified;</li>
 *   <li>ZDR-verified AI extraction with {@code dbo.ai_usage_ledger} ({@code feature = 'iep_intake'}) recording;</li>
 *   <li>Tier 1 classroom teacher and non-SPED roles receive {@link SpedAccessDeniedException};</li>
 *   <li>Explicit attested commit ({@code staffAttested == true}) creates a {@code transferred_in} plan with goals,
 *       accommodations, and services inside {@code ActorContextConnection}.</li>
 * </ul>
 */
class TransferIepParserServiceTest {

    private static final String DISTRICT_SLUG = "cedar-transfer-iep";
    private static final String DISTRICT_NAME = "Cedar Valley Schools";

    private static final String SAMPLE_TRANSFER_IEP_TEXT = """
            INDIVIDUALIZED EDUCATION PROGRAM (TRANSFER IN)
            Primary Disability Category: Specific Learning Disability (SLD)
            Effective Date: 2026-09-01
            Annual Review Due: 2027-08-31
            Reevaluation Due: 2029-08-31
            Least Restrictive Environment (LRE): 85% General Education (GEN_ED_80_PLUS)

            PLAAFP:
            Academic: Student reads informational text at a 6th-grade level with strong oral vocabulary and needs structured decoding scaffolds.
            Functional: Uses a visual planner independently when prompted during transitions.

            Measurable Annual Goals:
            1. Reading: Given grade-level informational passages, student will identify the main idea with 85% accuracy across 4 consecutive probes by 2027-06-01. Baseline: 60% accuracy. Criteria: 85% across 4 probes.
            2. Written Expression: Given a graphic organizer, student will draft a 3-paragraph response with 80% rubric mastery by 2027-06-01.

            Accommodations:
            - Extended time (1.5x) on classroom tests and state assessments
            - Text-to-speech audio support for grade-level informational text
            - Preferential seating near point of instruction

            Related Services:
            - Speech-Language Therapy (SLP): 45 minutes per week in small group
            - Resource Room Instruction: 150 minutes per week in resource room
            """;

    private static String dbName;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long yearId;
    private static long spedDirectorId;
    private static long caseManagerId;
    private static long teacherId;
    private static long clerkId;
    private static long registrarId;

    private static long studentDeterministicId;
    private static long studentAiId;
    private static long studentDiscardId;

    private static SpedAccessService accessService;
    private static SupportPlanService supportPlanService;
    private static TransferIepTextExtractor extractor;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_transfer_iep");
        String url = SharedSqlServer.jdbcUrl(dbName);
        ds = new DriverManagerDataSource(url, SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                DISTRICT_SLUG, DISTRICT_NAME, Set.of("cedar.test"),
                url, null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc,
                "INSERT INTO dbo.districts (slug, name) VALUES (N'cedar-transfer-iep', N'Cedar Valley Schools')");
        schoolId = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Cedar High School', N'03101')");
        yearId = insert(jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        spedDirectorId = createUserWithRole(jdbc, "director@cedar.test", "Dana Director", "sped_director", null);
        caseManagerId = createUserWithRole(jdbc, "cm@cedar.test", "Casey Manager", "case_manager", schoolId);
        teacherId = createUserWithRole(jdbc, "teacher@cedar.test", "Taylor Teacher", "teacher", schoolId);
        clerkId = createUserWithRole(jdbc, "clerk@cedar.test", "Clara Clerk", "attendance_clerk", schoolId);
        registrarId = createUserWithRole(jdbc, "registrar@cedar.test", "Reggie Registrar", "registrar", schoolId);

        studentDeterministicId = createEnrolledStudent(jdbc, "TR-1001", "Jordan", "Ellis");
        studentAiId = createEnrolledStudent(jdbc, "TR-1002", "Avery", "Patel");
        studentDiscardId = createEnrolledStudent(jdbc, "TR-1003", "Morgan", "Chen");

        // Schedule teacherId on an active section of studentDeterministicId so teacher holds Tier 1 only.
        long courseId = insert(jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolId + ", N'ELA10', N'English 10')");
        long sectionId = insert(jdbc,
                "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) VALUES ("
                        + yearId + ", " + schoolId + ", " + courseId + ", N'01', 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, active) VALUES (?, ?, 1)")
                .params(sectionId, teacherId).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(studentDeterministicId, sectionId, java.sql.Date.valueOf(LocalDate.now().minusDays(5))).update();

        accessService = new SpedAccessService();
        supportPlanService = new SupportPlanService(accessService);
        extractor = new TransferIepTextExtractor();
    }

    @AfterAll
    static void dropDatabase() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void textExtractorEnforcesMagicSizePolyglotAndExtractsUncompressedAndFlatePdfs() {
        // Non-PDF bytes rejected
        assertThatThrownBy(() -> extractor.extractFromPdf("notes.pdf", "not a pdf".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("%PDF-");

        // Polyglot HTML/script in PDF header rejected
        byte[] polyglot = "%PDF-1.4\n<html><script>alert(1)</script></html>".getBytes(StandardCharsets.ISO_8859_1);
        assertThatThrownBy(() -> extractor.extractFromPdf("poly.pdf", polyglot))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("polyglot");

        // Disallowed extension rejected
        assertThatThrownBy(() -> extractor.extractFromPdf("evil.svg", buildMinimalPdf("Disability: SLD", false)))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("extension");

        // Oversized > 10 MiB rejected
        byte[] oversized = new byte[TransferIepDraftModels.MAX_PDF_BYTES + 1];
        System.arraycopy("%PDF-1.4".getBytes(StandardCharsets.US_ASCII), 0, oversized, 0, 8);
        assertThatThrownBy(() -> extractor.extractFromPdf("huge.pdf", oversized))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("10 MB");

        // Uncompressed PDF extraction
        byte[] plainPdf = buildMinimalPdf(
                "Primary Disability Category: Specific Learning Disability (SLD)", false);
        ExtractedDocument plainDoc = extractor.extractFromPdf("..\\incoming\\Transfer_IEP.pdf", plainPdf);
        assertThat(plainDoc.sourceFilename()).isEqualTo("Transfer_IEP.pdf");
        assertThat(plainDoc.sourceSha256()).hasSize(64);
        assertThat(plainDoc.fullText()).contains("Specific Learning Disability");

        // FlateDecode compressed PDF extraction
        byte[] flatePdf = buildMinimalPdf(
                "Annual Review Due: 2027-08-31\nExtended time 1.5x on assessments", true);
        ExtractedDocument flateDoc = extractor.extractFromPdf("Compressed_IEP.pdf", flatePdf);
        assertThat(flateDoc.sourceSha256()).hasSize(64);
        assertThat(flateDoc.fullText()).contains("2027-08-31").contains("Extended time");
    }

    @Test
    void parseNeverAutoCommitsAndRequiresStaffAttestationBeforeCreatingTransferredInPlan() {
        TransferIepParserService service = new TransferIepParserService(accessService, supportPlanService);
        JdbcClient jdbc = JdbcClient.create(ds);

        assertThat(countSupportPlans(jdbc, studentDeterministicId)).isZero();
        assertThat(countClinicalNotes(jdbc, studentDeterministicId)).isZero();

        // Parse with NO AI provider -> deterministic fallback
        TransferIepDraft draft = service.parseAndSaveDraft(
                ds,
                caseManagerId,
                new ParseDraftRequest(
                        studentDeterministicId,
                        schoolId,
                        "Prior_District_IEP.txt",
                        null,
                        SAMPLE_TRANSFER_IEP_TEXT));

        // HARD NEVER-AUTO-COMMIT INVARIANT: zero support_plans and zero clinical notes created!
        assertThat(countSupportPlans(jdbc, studentDeterministicId)).isZero();
        assertThat(countClinicalNotes(jdbc, studentDeterministicId)).isZero();

        assertThat(draft.reviewStatus()).isEqualTo(TransferIepDraftModels.STATUS_PENDING_REVIEW);
        assertThat(draft.committedSupportPlanId()).isNull();
        assertThat(draft.sourceSha256()).hasSize(64);
        assertThat(draft.confidence().aiUsed()).isFalse();
        assertThat(draft.payload().extractionMode()).isEqualTo(TransferIepDraftModels.MODE_DETERMINISTIC);
        assertThat(draft.payload().primaryDisabilityCode()).isEqualTo("SLD");
        assertThat(draft.payload().effectiveOn()).isEqualTo(LocalDate.of(2026, 9, 1));
        assertThat(draft.payload().annualReviewDueOn()).isEqualTo(LocalDate.of(2027, 8, 31));
        assertThat(draft.payload().reevalDueOn()).isEqualTo(LocalDate.of(2029, 8, 31));
        assertThat(draft.payload().lreCode()).isEqualTo("GEN_ED_80_PLUS");
        assertThat(draft.payload().lreGenEdPct()).isEqualByComparingTo(new BigDecimal("85.00"));
        assertThat(draft.payload().plaafpAcademic()).contains("6th-grade level");
        assertThat(draft.payload().goals()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(draft.payload().accommodations()).hasSizeGreaterThanOrEqualTo(3);
        assertThat(draft.payload().services()).hasSizeGreaterThanOrEqualTo(2);

        // Verify ActorContextConnection audit trail recorded the case manager on transfer_iep_intake_drafts
        Integer auditRows = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'transfer_iep_intake_drafts'
                          AND record_id = ?
                          AND actor_user_id = ?
                        """)
                .params(draft.id(), caseManagerId)
                .query(Integer.class)
                .single();
        assertThat(auditRows).isGreaterThan(0);

        // Commit WITHOUT staffAttested=true MUST be rejected and still create ZERO support_plans!
        CommitTransferDraftCommand unattested = new CommitTransferDraftCommand(
                draft.id(),
                false,
                "iep",
                "SLD",
                LocalDate.of(2026, 9, 1),
                LocalDate.of(2027, 8, 31),
                LocalDate.of(2029, 8, 31),
                "GEN_ED_80_PLUS",
                new BigDecimal("85.00"),
                draft.payload().plaafpAcademic(),
                draft.payload().plaafpFunctional(),
                caseManagerId,
                draft.payload().goals(),
                draft.payload().accommodations(),
                draft.payload().services());
        assertThatThrownBy(() -> service.commitDraft(ds, caseManagerId, unattested))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("attestation");
        assertThat(countSupportPlans(jdbc, studentDeterministicId)).isZero();

        // Explicit commit WITH staffAttested=true creates transferred_in plan + child rows
        CommitTransferDraftCommand attested = new CommitTransferDraftCommand(
                draft.id(),
                true,
                "iep",
                "SLD",
                LocalDate.of(2026, 9, 1),
                LocalDate.of(2027, 8, 31),
                LocalDate.of(2029, 8, 31),
                "GEN_ED_80_PLUS",
                new BigDecimal("85.00"),
                draft.payload().plaafpAcademic(),
                draft.payload().plaafpFunctional(),
                caseManagerId,
                draft.payload().goals(),
                draft.payload().accommodations(),
                draft.payload().services());
        CommitTransferDraftResult result = service.commitDraft(ds, caseManagerId, attested);

        assertThat(result.planStatus()).isEqualTo("transferred_in");
        assertThat(result.supportPlanId()).isPositive();
        assertThat(result.goalsCreated()).isGreaterThanOrEqualTo(2);
        assertThat(result.accommodationsCreated()).isGreaterThanOrEqualTo(3);
        assertThat(result.servicesCreated()).isGreaterThanOrEqualTo(2);

        SupportPlan createdPlan = supportPlanService.getPlan(ds, caseManagerId, studentDeterministicId, result.supportPlanId());
        assertThat(createdPlan.status()).isEqualTo("transferred_in");
        assertThat(createdPlan.primaryDisabilityCode()).isEqualTo("SLD");
        assertThat(createdPlan.lreCode()).isEqualTo("GEN_ED_80_PLUS");

        // Staging draft transitioned to committed_draft with link and reviewer audit
        TransferIepDraft committedDraft = service.getDraft(ds, caseManagerId, draft.id());
        assertThat(committedDraft.isCommitted()).isTrue();
        assertThat(committedDraft.committedSupportPlanId()).isEqualTo(result.supportPlanId());
        assertThat(committedDraft.reviewedByUserId()).isEqualTo(caseManagerId);
        assertThat(committedDraft.reviewedAt()).isNotNull();

        // NEVER touches Tier 3 clinical notes!
        assertThat(countClinicalNotes(jdbc, studentDeterministicId)).isZero();

        // Second commit on same draft rejected
        assertThatThrownBy(() -> service.commitDraft(ds, caseManagerId, attested))
                .isInstanceOf(SpedValidationException.class);
    }

    @Test
    void tier1TeacherAndNonSpedRolesAreDeniedAllTransferIntakeOperations() {
        TransferIepParserService service = new TransferIepParserService(accessService, supportPlanService);
        TransferIepDraft existing = service.parseAndSaveDraft(
                ds,
                spedDirectorId,
                new ParseDraftRequest(studentDiscardId, schoolId, "Incoming.txt", null, SAMPLE_TRANSFER_IEP_TEXT));

        for (long blockedUser : List.of(teacherId, clerkId, registrarId)) {
            assertThat(service.canAccessIntakeDesk(ds, blockedUser)).isFalse();
            assertThatThrownBy(() -> service.listDrafts(ds, blockedUser, "all"))
                    .isInstanceOf(SpedAccessDeniedException.class);
            assertThatThrownBy(() -> service.parseAndSaveDraft(
                    ds, blockedUser, new ParseDraftRequest(studentDeterministicId, schoolId, "T.txt", null, SAMPLE_TRANSFER_IEP_TEXT)))
                    .isInstanceOf(SpedAccessDeniedException.class);
            assertThatThrownBy(() -> service.getDraft(ds, blockedUser, existing.id()))
                    .isInstanceOf(SpedAccessDeniedException.class);
            assertThatThrownBy(() -> service.discardDraft(ds, blockedUser, existing.id()))
                    .isInstanceOf(SpedAccessDeniedException.class);
        }

        // Director discards draft cleanly; zero support plans created for studentDiscardId
        TransferIepDraft discarded = service.discardDraft(ds, spedDirectorId, existing.id());
        assertThat(discarded.isDiscarded()).isTrue();
        assertThat(discarded.committedSupportPlanId()).isNull();
        assertThat(discarded.reviewedByUserId()).isEqualTo(spedDirectorId);
        assertThat(countSupportPlans(JdbcClient.create(ds), studentDiscardId)).isZero();
    }

    @Test
    void aiExtractionEnforcesZdrGateAndLogsUsageLedgerWithoutAutoCommitting() {
        JdbcClient jdbc = JdbcClient.create(ds);

        // 1. Unverified ZDR provider MUST NEVER be called; falls back cleanly and logs blocked_zdr
        AtomicInteger unverifiedCalls = new AtomicInteger();
        AiProvider unverifiedProvider = new StubAiProvider(
                "stub-unverified", AiProvider.ZdrStatus.NOT_VERIFIED, req -> {
                    unverifiedCalls.incrementAndGet();
                    return new AiProvider.AiResponse("{}", 10, 10);
                });
        TransferIepParserService blockedService = new TransferIepParserService(
                accessService, supportPlanService, extractor, null, () -> List.of(unverifiedProvider), null);
        TransferIepDraft fallbackDraft = blockedService.parseAndSaveDraft(
                ds, spedDirectorId, new ParseDraftRequest(studentAiId, schoolId, "Unverified.txt", null, SAMPLE_TRANSFER_IEP_TEXT));
        assertThat(unverifiedCalls.get()).isZero();
        assertThat(fallbackDraft.confidence().aiUsed()).isFalse();
        assertThat(fallbackDraft.payload().extractionMode()).isEqualTo(TransferIepDraftModels.MODE_DETERMINISTIC);
        Integer blockedLedger = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.ai_usage_ledger
                        WHERE feature = N'iep_intake'
                          AND status = N'blocked_zdr'
                          AND model_id = N'stub-unverified'
                        """)
                .query(Integer.class)
                .single();
        assertThat(blockedLedger).isGreaterThan(0);

        // 2. Verified ZDR provider + enabled district settings -> uses AI structured JSON, STILL never auto-commits!
        jdbc.sql("""
                        IF EXISTS (SELECT 1 FROM dbo.ai_district_settings WHERE id = 1)
                            UPDATE dbo.ai_district_settings
                            SET enabled = 1, provider_id = N'stub-zdr-bedrock', zdr_status = N'verified_none',
                                zdr_verified_at = SYSUTCDATETIME()
                            WHERE id = 1
                        ELSE
                            INSERT INTO dbo.ai_district_settings (id, enabled, provider_id, zdr_status, zdr_verified_at)
                            VALUES (1, 1, N'stub-zdr-bedrock', N'verified_none', SYSUTCDATETIME())
                        """).update();

        AtomicInteger verifiedCalls = new AtomicInteger();
        String aiJson = """
                {
                  "planType": "iep",
                  "primaryDisabilityCode": "ASD",
                  "effectiveOn": "2026-09-10",
                  "annualReviewDueOn": "2027-09-09",
                  "reevalDueOn": "2029-09-09",
                  "lreCode": "GEN_ED_80_PLUS",
                  "lreGenEdPct": 90.00,
                  "plaafpSummary": "Strong visual problem solving; benefits from structured social cues.",
                  "plaafpAcademic": "Excels in math computation; needs graphic organizers for multi-step essays.",
                  "plaafpFunctional": "Uses visual schedule for transitions.",
                  "goals": [
                    {
                      "domain": "Social-Emotional",
                      "goalText": "Initiate peer conversation during structured group work in 4 of 5 trials.",
                      "baseline": "1 of 5 trials",
                      "targetCriteria": "4 of 5 trials",
                      "targetDate": "2027-06-01",
                      "sourceQuote": "Initiate peer conversation during structured group work",
                      "confidence": 0.94
                    }
                  ],
                  "accommodations": [
                    {
                      "category": "environmental",
                      "description": "Noise-reducing headphones during independent assessments",
                      "appliesToHostSchools": true,
                      "accommodationScope": "all",
                      "sourceQuote": "Noise-reducing headphones",
                      "confidence": 0.92
                    }
                  ],
                  "services": [
                    {
                      "serviceType": "Speech-Language Therapy",
                      "providerRole": "SLP",
                      "minutesPerPeriod": 30.00,
                      "frequencyUnit": "week",
                      "setting": "small_group",
                      "sourceQuote": "SLP 30 minutes per week",
                      "confidence": 0.91
                    }
                  ],
                  "sourceQuotes": [
                    {"field": "primaryDisabilityCode", "quote": "Autism Spectrum Disorder (ASD)", "confidence": 0.96}
                  ],
                  "confidenceByField": {
                    "primaryDisabilityCode": 0.96,
                    "dates": 0.94,
                    "lre": 0.92,
                    "plaafp": 0.90,
                    "goals": 0.94,
                    "accommodations": 0.92,
                    "services": 0.91
                  }
                }
                """;
        AiProvider verifiedProvider = new StubAiProvider(
                "stub-zdr-bedrock", AiProvider.ZdrStatus.VERIFIED, req -> {
                    assertThat(req.containsStudentData()).isTrue();
                    verifiedCalls.incrementAndGet();
                    return new AiProvider.AiResponse(aiJson, 420, 210);
                });

        TransferIepParserService aiService = new TransferIepParserService(
                accessService, supportPlanService, extractor, null, () -> List.of(verifiedProvider), null);
        TransferIepDraft aiDraft = aiService.parseAndSaveDraft(
                ds, spedDirectorId, new ParseDraftRequest(studentAiId, schoolId, "Transfer_ASD.pdf",
                        buildMinimalPdf("Autism Spectrum Disorder (ASD) Transfer IEP", true), null));

        assertThat(verifiedCalls.get()).isEqualTo(1);
        assertThat(aiDraft.confidence().aiUsed()).isTrue();
        assertThat(aiDraft.payload().extractionMode()).isEqualTo(TransferIepDraftModels.MODE_AI_ZDR);
        assertThat(aiDraft.payload().primaryDisabilityCode()).isEqualTo("ASD");
        assertThat(aiDraft.payload().goals()).hasSize(1);
        assertThat(aiDraft.payload().accommodations()).hasSize(1);
        assertThat(aiDraft.payload().services()).hasSize(1);
        // STILL zero support_plans created!
        assertThat(countSupportPlans(jdbc, studentAiId)).isZero();

        Integer succeededLedger = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.ai_usage_ledger
                        WHERE feature = N'iep_intake'
                          AND status = N'succeeded'
                          AND model_id = N'stub-zdr-bedrock'
                        """)
                .query(Integer.class)
                .single();
        assertThat(succeededLedger).isEqualTo(1);
    }

    // ---- Test Fixtures & Helpers -----------------------------------------------------------------------

    private record StubAiProvider(
            String providerId,
            ZdrStatus zdrStatus,
            java.util.function.Function<AiRequest, AiResponse> handler) implements AiProvider {
        @Override
        public AiResponse complete(AiRequest request) {
            return handler.apply(request);
        }
    }

    private static byte[] buildMinimalPdf(String text, boolean flateCompress) {
        StringBuilder streamText = new StringBuilder("BT\n/F1 12 Tf\n14 TL\n72 720 Td\n");
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String escaped = lines[i].replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)");
            if (i > 0) {
                streamText.append("T*\n");
            }
            streamText.append("(").append(escaped).append(") Tj\n");
        }
        streamText.append("ET\n");
        byte[] contentBytes = streamText.toString().getBytes(StandardCharsets.ISO_8859_1);
        byte[] streamPayload = flateCompress ? deflate(contentBytes) : contentBytes;

        ByteArrayOutputStream pdf = new ByteArrayOutputStream();
        try {
            pdf.write("%PDF-1.4\n".getBytes(StandardCharsets.US_ASCII));
            pdf.write("1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n".getBytes(StandardCharsets.US_ASCII));
            pdf.write("2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n".getBytes(StandardCharsets.US_ASCII));
            pdf.write("3 0 obj << /Type /Page /Parent 2 0 R /Contents 4 0 R >> endobj\n".getBytes(StandardCharsets.US_ASCII));
            String header = flateCompress
                    ? "4 0 obj << /Length " + streamPayload.length + " /Filter /FlateDecode >>\nstream\n"
                    : "4 0 obj << /Length " + streamPayload.length + " >>\nstream\n";
            pdf.write(header.getBytes(StandardCharsets.US_ASCII));
            pdf.write(streamPayload);
            pdf.write("\nendstream\nendobj\n%%EOF\n".getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return pdf.toByteArray();
    }

    private static byte[] deflate(byte[] input) {
        Deflater deflater = new Deflater();
        deflater.setInput(input);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        while (!deflater.finished()) {
            int n = deflater.deflate(buf);
            out.write(buf, 0, n);
        }
        deflater.end();
        return out.toByteArray();
    }

    private static int countSupportPlans(JdbcClient jdbc, long studentId) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.support_plans WHERE student_id = ?")
                .param(studentId).query(Integer.class).single();
    }

    private static int countClinicalNotes(JdbcClient jdbc, long studentId) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.plan_clinical_notes WHERE student_id = ?")
                .param(studentId).query(Integer.class).single();
    }

    private static long createEnrolledStudent(JdbcClient jdbc, String sisId, String first, String last) {
        long sid = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status)
                VALUES (%d, N'%s', N'77%s', N'77%s', N'%s', N'%s', '2011-03-15', N'10', N'active')
                """.formatted(schoolId, sisId, sisId.replaceAll("\\D", "0"), sisId.replaceAll("\\D", "0"), first, last));
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (?, ?, ?, N'10', 1, N'home', 1.00, '2026-08-25', N'active')
                """).params(sid, schoolId, yearId).update();
        return sid;
    }

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long assignedSchoolId) {
        long userId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, assignedSchoolId).update();
        return userId;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
