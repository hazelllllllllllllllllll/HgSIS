package org.hydrogen.domain.sped;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.IepPlanDocument;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.discipline.DisciplineAccessService;
import org.hydrogen.domain.discipline.DisciplineModels.ActionRow;
import org.hydrogen.domain.discipline.DisciplineModels.AddActionRequest;
import org.hydrogen.domain.discipline.DisciplineModels.CreateIncidentRequest;
import org.hydrogen.domain.discipline.DisciplineService;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.TodoEngine;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.home.TodoResult;
import org.hydrogen.domain.home.TodoSeverity;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddEvaluationAssessmentCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddExtendedAccommodationCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddExtendedGoalCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddPlanGoalBenchmarkCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.CompleteMdrDeterminationCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.ComplianceDashboardSummary;
import org.hydrogen.domain.sped.SpecialProgramsModels.ConsentSignature;
import org.hydrogen.domain.sped.SpecialProgramsModels.CreateEvaluationCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.DecryptedEvaluationAssessment;
import org.hydrogen.domain.sped.SpecialProgramsModels.DraftPwnCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.EvaluationAssessment;
import org.hydrogen.domain.sped.SpecialProgramsModels.FinalizeEligibilityCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.LogProceduralSafeguardsCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.MeetingAttendanceEntry;
import org.hydrogen.domain.sped.SpecialProgramsModels.PlanGoalBenchmark;
import org.hydrogen.domain.sped.SpecialProgramsModels.PlanTransitionPlan;
import org.hydrogen.domain.sped.SpecialProgramsModels.PortalSpecialProgramsSummary;
import org.hydrogen.domain.sped.SpecialProgramsModels.PriorWrittenNotice;
import org.hydrogen.domain.sped.SpecialProgramsModels.ProceduralSafeguardsLog;
import org.hydrogen.domain.sped.SpecialProgramsModels.PwnPrintView;
import org.hydrogen.domain.sped.SpecialProgramsModels.RecordEvaluationConsentCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.RecordMeetingAttendanceCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.ScheduleMeetingCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedEvaluation;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedMdrReview;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedMeeting;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedReferral;
import org.hydrogen.domain.sped.SpecialProgramsModels.SubmitPortalConsentCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.SupportPlanSections;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpdatePlanSectionsCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpdateSpedDistrictSettingsCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpsertTransitionPlanCommand;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server integration tests for Wave 11B Track C1-Core (Special Programs Suite Phase 1):
 * Counseling MTSS 1-click ingest + 10-school-day clock, MARSE 30-school-day evaluation consent clock,
 * Tier-3A sealed MET assessment AES-256-GCM encryption and cross-student AAD tamper rejection,
 * structured IEP/504 sections + specialized transportation bridge, 7-element PWN immutable finalization
 * and {@code THROW 51022}, Discipline {@code >= 10.00} removal days auto-opening MDR + 2-prong write-back,
 * Portal e-signature Age-18 Transfer of Rights &amp; {@code no_contact} FERPA enforcement, and zero-PII
 * {@link SpecialProgramsTodoProvider} wired through {@link TodoEngine}.
 */
class SpecialProgramsPhase1ServiceTest {

    private static final String DISTRICT_SLUG = "oakridge-sped";
    private static final String DISTRICT_NAME = "Oakridge Public Schools";
    private static final Instant FIXED_NOW = Instant.parse("2026-10-15T14:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static TenantDescriptor tenant;

    private static long districtId;
    private static long schoolA;
    private static long schoolB;
    private static long yearId;

    private static long directorId;
    private static long caseManagerId;
    private static long schoolAdminId;
    private static long slpProviderId;
    private static long unassignedProviderId;
    private static long counselorId;

    private static long minorStudentId;
    private static long peerStudentId;
    private static long adultStudentId;

    private static long minorGuardianUserId;
    private static long minorGuardianId;
    private static long noContactGuardianUserId;
    private static long noContactGuardianId;
    private static long minorStudentUserId;

    private static long adultGuardianUserId;
    private static long adultGuardianId;
    private static long adultStudentUserId;

    private static SpedAccessService accessService;
    private static SpedDistrictSettingsService settingsService;
    private static SupportPlanService planService;
    private static ClinicalNoteService clinicalNoteService;
    private static SupportPlanPdfService pdfService;
    private static SpedReferralEvaluationService referralEvaluationService;
    private static SpedComplianceDocumentService complianceDocumentService;
    private static SpedBehaviorMdrService behaviorMdrService;
    private static PortalAccessService portalAccessService;
    private static SpedPortalService spedPortalService;
    private static DisciplineService disciplineService;
    private static HomeReachService homeReachService;
    private static TodoEngine todoEngine;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_phase1");
        String url = SharedSqlServer.jdbcUrl(dbName);
        ds = new DriverManagerDataSource(url, SharedSqlServer.username(), SharedSqlServer.password());

        tenant = new TenantDescriptor(
                DISTRICT_SLUG, DISTRICT_NAME, Set.of("oakridge.test"),
                url, null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        districtId = insert(jdbc,
                "INSERT INTO dbo.districts (slug, name) VALUES (N'oakridge-sped', N'Oakridge Public Schools')");
        schoolA = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Oakridge High', N'02001')");
        schoolB = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Cedar Middle', N'02002')");
        yearId = insert(jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        // Configure district no_school holidays inside October/November 2026 so school-day clocks skip them.
        jdbc.sql("""
                INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type, label)
                VALUES (?, NULL, '2026-10-12', N'no_school', N'Fall Break Day 1'),
                       (?, NULL, '2026-10-13', N'no_school', N'Fall Break Day 2'),
                       (?, NULL, '2026-11-26', N'no_school', N'Thanksgiving'),
                       (?, NULL, '2026-11-27', N'no_school', N'Day After Thanksgiving')
                """).params(yearId, yearId, yearId, yearId).update();

        directorId = createUserWithRole(jdbc, "sp-dir@oakridge.test", "Devon Director", "special_programs_director", null);
        caseManagerId = createUserWithRole(jdbc, "cm@oakridge.test", "Casey Manager", "case_manager", schoolA);
        schoolAdminId = createUserWithRole(jdbc, "principal@oakridge.test", "Pat Principal", "school_admin", schoolA);
        slpProviderId = createUserWithRole(jdbc, "slp@oakridge.test", "Sasha SLP", "related_service_provider", schoolA);
        unassignedProviderId = createUserWithRole(jdbc, "ot@oakridge.test", "Owen OT", "related_service_provider", schoolA);
        counselorId = createUserWithRole(jdbc, "counselor@oakridge.test", "Cory Counselor", "counselor", schoolA);

        minorStudentId = createEnrolledStudent(jdbc, schoolA, "SP1-101", "Maya", "Vargas", LocalDate.of(2012, 5, 10), "09");
        peerStudentId = createEnrolledStudent(jdbc, schoolA, "SP1-102", "Noah", "Patel", LocalDate.of(2012, 8, 22), "09");
        adultStudentId = createEnrolledStudent(jdbc, schoolA, "SP1-103", "Elena", "Kowalski", LocalDate.of(2007, 9, 1), "12");

        // Portal users & guardian links for minor student (active legal guardian + no_contact guardian + minor self)
        minorGuardianUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'vargas.parent@oakridge.test', N'Rosa Vargas', N'active')");
        minorGuardianId = insert(jdbc,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                        + minorGuardianUserId + ", N'Rosa', N'Vargas', N'vargas.parent@oakridge.test')");
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json)
                VALUES (?, ?, N'Mother', 1, N'[]')
                """).params(minorStudentId, minorGuardianId).update();

        noContactGuardianUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'nocontact@oakridge.test', N'Restricted Guardian', N'active')");
        noContactGuardianId = insert(jdbc,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                        + noContactGuardianUserId + ", N'Restricted', N'Guardian', N'nocontact@oakridge.test')");
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json)
                VALUES (?, ?, N'Other', 1, N'["no_contact"]')
                """).params(minorStudentId, noContactGuardianId).update();

        minorStudentUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'maya.vargas@oakridge.test', N'Maya Vargas', N'active')");

        // Portal users & guardian link for 18+ adult student (with FERPA viewing waiver, NO court guardianship)
        adultGuardianUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'kowalski.parent@oakridge.test', N'Marek Kowalski', N'active')");
        adultGuardianId = insert(jdbc,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                        + adultGuardianUserId + ", N'Marek', N'Kowalski', N'kowalski.parent@oakridge.test')");
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json)
                VALUES (?, ?, N'Father', 1, N'[]')
                """).params(adultStudentId, adultGuardianId).update();

        adultStudentUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'elena.kowalski@oakridge.test', N'Elena Kowalski', N'active')");

        // Wire services
        AppLockService appLockService = new AppLockService();
        accessService = new SpedAccessService();
        settingsService = new SpedDistrictSettingsService(accessService, MichiganSpecialProgramsPack.INSTANCE);
        planService = new SupportPlanService(accessService, appLockService);
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        clinicalNoteService = new ClinicalNoteService(accessService, cipher);
        pdfService = new SupportPlanPdfService(accessService, planService, clinicalNoteService, new PdfDocumentRenderer());
        referralEvaluationService = new SpedReferralEvaluationService(accessService, settingsService, cipher, appLockService);
        portalAccessService = new PortalAccessService(FIXED_CLOCK, PortalAccessService.DISTRICT_ZONE, new WhatIfCalculator());
        complianceDocumentService = new SpedComplianceDocumentService(
                accessService, settingsService, portalAccessService, appLockService);
        behaviorMdrService = new SpedBehaviorMdrService(accessService, settingsService, appLockService);
        spedPortalService = new SpedPortalService(portalAccessService, complianceDocumentService, settingsService);
        disciplineService = new DisciplineService(new DisciplineAccessService(new StudentScopeService()), behaviorMdrService);
        homeReachService = new HomeReachService(new StudentScopeService());
        todoEngine = new TodoEngine(homeReachService, "MI", FIXED_CLOCK, SpecialProgramsPhase1ServiceTest.class.getClassLoader());

        portalAccessService.linkStudentAccount(ds, directorId, minorStudentId, minorStudentUserId);
        portalAccessService.linkStudentAccount(ds, directorId, adultStudentId, adultStudentUserId);
        // Grant a FERPA viewing waiver to adult student's guardian — still must NOT allow signing IDEA consent!
        portalAccessService.grantAdultFerpaConsent(
                ds, adultStudentUserId, adultStudentId, adultGuardianId, "student_consent", null, "View grades only");
    }

    @AfterAll
    static void dropDatabase() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void counselingMtssIngestStarts10SchoolDayClockSkippingHolidaysAndDeduplicates() {
        JdbcClient jdbc = JdbcClient.create(ds);
        long counselingRefId = insert(jdbc, """
                INSERT INTO dbo.counseling_support_referrals (
                    student_id, school_id, school_year_id, referral_type, status,
                    concern_summary, mtss_evidence_json, submitted_by_user_id
                )
                VALUES (%d, %d, %d, N'iep_evaluation', N'submitted',
                        N'Persistent Tier 3 reading fluency gap after 12 weeks of intervention.',
                        N'{"tier":3,"weeks":12,"probes":[42,44,45]}', %d)
                """.formatted(minorStudentId, schoolA, yearId, counselorId));

        // 2026-10-08 (Thu) + 10 school days, skipping Oct 12 & Oct 13 no_school holidays:
        // Fri Oct 9 (1), Wed Oct 14 (2), Thu 15 (3), Fri 16 (4), Mon 19 (5), Tue 20 (6),
        // Wed 21 (7), Thu 22 (8), Fri 23 (9), Mon 26 (10) => 2026-10-26!
        SpedReferral referral = referralEvaluationService.ingestCounselingReferral(
                ds, directorId, counselingRefId, caseManagerId, LocalDate.of(2026, 10, 8));

        assertThat(referral.counselingReferralId()).isEqualTo(counselingRefId);
        assertThat(referral.referralTrack()).isEqualTo("idea_initial");
        assertThat(referral.referralSource()).isEqualTo("counseling_mtss");
        assertThat(referral.responseDueOn()).isEqualTo(LocalDate.of(2026, 10, 26));
        assertThat(referral.mtssEvidenceJson()).contains("\"tier\":3");

        String counselingStatus = jdbc.sql("SELECT status FROM dbo.counseling_support_referrals WHERE id = ?")
                .param(counselingRefId)
                .query(String.class)
                .single();
        assertThat(counselingStatus).isEqualTo("accepted_plan_started");

        // Duplicate ingest attempt is blocked.
        assertThatThrownBy(() -> referralEvaluationService.ingestCounselingReferral(
                        ds, directorId, counselingRefId, caseManagerId, LocalDate.of(2026, 10, 8)))
                .isInstanceOf(SpedValidationException.class);
    }

    @Test
    void evaluationConsentStartsMarse30SchoolDayClockAndSealedMetRejectsCrossStudentAadTamper() {
        JdbcClient jdbc = JdbcClient.create(ds);

        SpedEvaluation eval = referralEvaluationService.createEvaluation(ds, directorId, new CreateEvaluationCommand(
                minorStudentId, schoolA, yearId, null, null, "initial_iep", true,
                "{\"reviewers\":[\"case_manager\",\"psych\"]}", LocalDate.of(2026, 10, 15),
                "mi_30_school_days", caseManagerId));
        assertThat(eval.status()).isEqualTo("awaiting_consent");

        // Consent on 2026-10-16 (Fri): 30 school days skipping Nov 26 & Nov 27 holidays => 2026-12-01 (Tue).
        SpedEvaluation assessing = referralEvaluationService.recordEvaluationConsent(
                ds, caseManagerId, eval.id(),
                new RecordEvaluationConsentCommand(
                        LocalDate.of(2026, 10, 16), "mi_30_school_days",
                        LocalDate.of(2026, 10, 15), null, null));
        assertThat(assessing.status()).isEqualTo("assessing");
        assertThat(assessing.statutoryDueOn()).isEqualTo(LocalDate.of(2026, 12, 1));

        // Add Tier-3A sealed cognitive/psych assessment
        String secretReport = "CONFIDENTIAL_WISC_V_CLINICAL_REPORT_PLAINTEXT_98765";
        EvaluationAssessment sealed = referralEvaluationService.addEvaluationAssessment(
                ds, DISTRICT_SLUG, caseManagerId, eval.id(),
                new AddEvaluationAssessmentCommand(
                        "cognitive_psych", "WISC-V", caseManagerId, "Dr. Psych",
                        LocalDate.of(2026, 10, 22), "completed", true,
                        "Educational summary: processing speed impact noted.", secretReport));
        assertThat(sealed.tier3Sealed()).isTrue();
        assertThat(sealed.hasSealedReport()).isTrue();

        // Raw DB ciphertext and dbo.record_changes must NEVER contain plaintext!
        String rawCiphertext = jdbc.sql("SELECT report_ciphertext FROM dbo.sped_evaluation_assessments WHERE id = ?")
                .param(sealed.id()).query(String.class).single();
        assertThat(rawCiphertext).isNotBlank().doesNotContain(secretReport);
        Integer leakedAuditRows = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.record_changes
                        WHERE table_name = N'sped_evaluation_assessments'
                          AND record_id = ?
                          AND (new_value LIKE N'%CONFIDENTIAL_WISC_V%' OR old_value LIKE N'%CONFIDENTIAL_WISC_V%')
                        """).param(sealed.id()).query(Integer.class).single();
        assertThat(leakedAuditRows).isZero();

        // Tier-3A user decrypts cleanly; Tier-2 school_admin without sped.restricted is DENIED!
        DecryptedEvaluationAssessment decrypted = referralEvaluationService.decryptEvaluationAssessment(
                ds, DISTRICT_SLUG, directorId, eval.id(), sealed.id());
        assertThat(decrypted.sealedReportPlaintext()).isEqualTo(secretReport);

        assertThatThrownBy(() -> referralEvaluationService.decryptEvaluationAssessment(
                        ds, DISTRICT_SLUG, schoolAdminId, eval.id(), sealed.id()))
                .isInstanceOf(SpedAccessDeniedException.class);

        // Cross-student AAD tamper test: transplant ciphertext onto peerStudentId's evaluation assessment!
        SpedEvaluation peerEval = referralEvaluationService.createEvaluation(ds, directorId, new CreateEvaluationCommand(
                peerStudentId, schoolA, yearId, null, null, "initial_iep", true, "{}",
                LocalDate.of(2026, 10, 15), "mi_30_school_days", directorId));
        EvaluationAssessment peerAssess = referralEvaluationService.addEvaluationAssessment(
                ds, DISTRICT_SLUG, directorId, peerEval.id(),
                new AddEvaluationAssessmentCommand(
                        "cognitive_psych", "WISC-V", directorId, "Dr. Psych",
                        LocalDate.of(2026, 10, 22), "completed", true, "Peer summary", "PEER_ORIGINAL"));
        // P0-09: case_manager NOT assigned to peerStudentId is DENIED Tier-3A decryption of peer's sealed MET report!
        assertThatThrownBy(() -> referralEvaluationService.decryptEvaluationAssessment(
                        ds, DISTRICT_SLUG, caseManagerId, peerEval.id(), peerAssess.id()))
                .isInstanceOf(SpedAccessDeniedException.class);
        jdbc.sql("""
                UPDATE dbo.sped_evaluation_assessments
                SET report_ciphertext = ?, kek_version = ?
                WHERE id = ?
                """).params(rawCiphertext, sealed.kekVersion(), peerAssess.id()).update();

        assertThatThrownBy(() -> referralEvaluationService.decryptEvaluationAssessment(
                        ds, DISTRICT_SLUG, directorId, peerEval.id(), peerAssess.id()))
                .isInstanceOf(EnvelopeCryptoException.class);

        // Finalize eligibility -> sets 3-year triennial due date and validates MARSE categories.
        SpedEvaluation finalized = referralEvaluationService.finalizeEligibility(
                ds, directorId, eval.id(),
                new FinalizeEligibilityCommand(
                        LocalDate.of(2026, 11, 10), "eligible_iep", "SLD", List.of("SLI"), null, null));
        assertThat(finalized.status()).isEqualTo("eligibility_finalized");
        assertThat(finalized.determinedPrimaryDisability()).isEqualTo("SLD");
        assertThat(finalized.determinedSecondaryDisabilities()).containsExactly("SLI");
        assertThat(finalized.nextTriennialDueOn()).isEqualTo(LocalDate.of(2029, 11, 10));
    }

    @Test
    void structuredPlanSectionsBridgeToTransportationChangeRequestsAndPopulatePdfSummary() {
        JdbcClient jdbc = JdbcClient.create(ds);
        SpedEvaluation eval = referralEvaluationService.createEvaluation(ds, directorId, new CreateEvaluationCommand(
                peerStudentId, schoolA, yearId, null, null, "initial_iep", true, "{}",
                LocalDate.of(2026, 9, 10), "mi_30_school_days", directorId));
        referralEvaluationService.finalizeEligibility(ds, directorId, eval.id(),
                new FinalizeEligibilityCommand(LocalDate.of(2026, 10, 1), "eligible_iep", "SLD", List.of("OHI"), null, null));

        long planId = planService.createPlan(ds, directorId, new SupportPlanService.CreateSupportPlanCommand(
                peerStudentId, schoolA, "iep", "active",
                LocalDate.of(2026, 10, 5), LocalDate.of(2027, 10, 4), LocalDate.of(2029, 10, 1),
                caseManagerId, "SLD", "GEN_ED_80_PLUS", null));

        SupportPlanSections sections = planService.updatePlanSections(
                ds, caseManagerId, peerStudentId, planId,
                new UpdatePlanSectionsCommand(
                        yearId, null, eval.id(), null, "SLD", List.of("OHI"),
                        "GEN_ED_80_PLUS", new BigDecimal("85.00"), true, "Regression documented after breaks",
                        true,
                        "Reads grade-level informational text with graphic organizers.",
                        "Transitions independently between classes.",
                        "Family requests weekly progress updates.",
                        "Strong visual reasoning and collaborative peer skills.",
                        "{\"behavior\":false,\"assistiveTech\":true}",
                        "[{\"aid\":\"Visual schedule\"}]",
                        "standard_with_accomm",
                        true, LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 5),
                        "110", null, null, "pending"));

        assertThat(sections.specializedTransportationRequired()).isTrue();
        assertThat(sections.esyRequired()).isTrue();
        assertThat(sections.lreGenEdPct()).isEqualByComparingTo("85.00");

        // Verify V022 Transportation bridge created iep_transport_changed request!
        Integer tcrCount = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.transport_change_requests
                        WHERE student_id = ?
                          AND request_type = N'iep_transport_changed'
                          AND source = N'sis_event'
                          AND status = N'pending'
                        """).param(peerStudentId).query(Integer.class).single();
        assertThat(tcrCount).isEqualTo(1);

        // Add detailed goal + benchmark + state-assessment accommodation + transition plan
        long goalId = planService.addGoalWithDetails(ds, caseManagerId, peerStudentId, new AddExtendedGoalCommand(
                planId, (short) 1, "Reading", "Summarize informational passages at 85% accuracy.",
                "Currently 62%", "85% over 4 consecutive probes", "On track", LocalDate.of(2027, 6, 1),
                null, "CCSS.ELA-LITERACY.RI.9-10.2", "Curriculum-based reading probes", "quarterly",
                "Special Ed Teacher", 10));
        PlanGoalBenchmark bench = planService.addGoalBenchmark(
                ds, caseManagerId, peerStudentId, planId, goalId,
                new AddPlanGoalBenchmarkCommand(1, "Identify central idea in 3 of 4 probes.", "75%",
                        LocalDate.of(2027, 1, 15), "in_progress"));
        assertThat(bench.sequenceNumber()).isEqualTo(1);
        assertThat(planService.listGoalBenchmarks(ds, caseManagerId, peerStudentId, planId, goalId)).hasSize(1);

        planService.addAccommodationWithDetails(ds, caseManagerId, peerStudentId, new AddExtendedAccommodationCommand(
                planId, "testing", "Text-to-speech on M-STEP math items", true, 5,
                "state_assessment", "m_step", "MI-TTS-MATH", false, "All statewide math assessments"));

        PlanTransitionPlan transition = planService.upsertTransitionPlan(
                ds, caseManagerId, peerStudentId, planId,
                new UpsertTransitionPlanCommand(
                        "Complete community college technical certificate",
                        "Part-time automotive apprenticeship",
                        "Manage personal transit schedule",
                        "[{\"tool\":\"Interest Inventory\"}]",
                        "CTE Automotive pathway",
                        null, "[]", false, false, null, null, false));
        assertThat(transition.postsecondaryEducationGoal()).contains("technical certificate");

        // Verify SupportPlanPdfService populates all expanded EligibilitySummary & AnnualGoal fields!
        IepPlanDocument doc = pdfService.buildDocument(
                ds, DISTRICT_SLUG, DISTRICT_NAME, caseManagerId, peerStudentId, planId, false);
        assertThat(doc.eligibility()).isNotNull();
        assertThat(doc.eligibility().additionalEligibilities()).containsExactly("OHI");
        assertThat(doc.eligibility().percentGeneralEducation()).isEqualTo(85);
        assertThat(doc.eligibility().extendedSchoolYearRequired()).isTrue();
        assertThat(doc.eligibility().specializedTransportationRequired()).isTrue();
        assertThat(doc.eligibility().reedDate()).isEqualTo(LocalDate.of(2026, 9, 10));
        assertThat(doc.eligibility().metDate()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(doc.annualGoals()).singleElement().satisfies(g -> {
            assertThat(g.evaluationMethod()).isEqualTo("Curriculum-based reading probes");
            assertThat(g.standardCode()).isEqualTo("CCSS.ELA-LITERACY.RI.9-10.2");
            assertThat(g.responsibleRole()).isEqualTo("Special Ed Teacher");
            assertThat(g.progressSchedule()).contains("Quarterly");
        });
        byte[] pdfBytes = pdfService.renderStandardPlanPdf(
                ds, DISTRICT_SLUG, DISTRICT_NAME, caseManagerId, peerStudentId, planId);
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Verify related_service_provider strict scoping (reach = 'none'): denied before assignment, Tier 2 after!
        assertThat(accessService.evaluatePlanAccess(ds, slpProviderId, peerStudentId, planId).tier())
                .isEqualTo(SpedAccessTier.NONE);
        jdbc.sql("""
                INSERT INTO dbo.plan_service_providers (
                    support_plan_id, student_id, provider_user_id, discipline, starts_on, active, assigned_by_user_id
                )
                VALUES (?, ?, ?, N'slp', ?, 1, ?)
                """).params(planId, peerStudentId, slpProviderId, Date.valueOf(LocalDate.now().minusDays(5)), directorId).update();
        assertThat(accessService.evaluatePlanAccess(ds, slpProviderId, peerStudentId, planId).tier())
                .isEqualTo(SpedAccessTier.FULL_PLAN);
        assertThat(accessService.evaluatePlanAccess(ds, unassignedProviderId, peerStudentId, planId).tier())
                .isEqualTo(SpedAccessTier.NONE);
    }

    @Test
    void pwnFinalizationIsImmutableWithThrow51022AndSupportsArabicRtlPrintView() {
        JdbcClient jdbc = JdbcClient.create(ds);
        long planId = planService.createPlan(ds, directorId, new SupportPlanService.CreateSupportPlanCommand(
                minorStudentId, schoolA, "plan_504", "active",
                LocalDate.of(2026, 9, 1), LocalDate.of(2027, 9, 1), LocalDate.of(2029, 9, 1),
                caseManagerId, null, null, null));

        // Meeting + attendance & written excusal guard
        SpedMeeting meeting = complianceDocumentService.scheduleMeeting(ds, caseManagerId, new ScheduleMeetingCommand(
                minorStudentId, schoolA, planId, null, null, "section_504_initial",
                Instant.parse("2026-10-20T15:00:00Z"), Instant.parse("2026-10-20T16:00:00Z"),
                "Conference Room B", "ar", caseManagerId, "Initial 504 team meeting"));
        assertThatThrownBy(() -> complianceDocumentService.recordMeetingAttendance(
                        ds, caseManagerId, meeting.id(),
                        new RecordMeetingAttendanceCommand(
                                planId, null, "General Ed Teacher", "General Ed Teacher",
                                "general_ed_teacher", "excused_written", null, false, false, "Conference conflict")))
                .isInstanceOf(SpedValidationException.class);
        MeetingAttendanceEntry att = complianceDocumentService.recordMeetingAttendance(
                ds, caseManagerId, meeting.id(),
                new RecordMeetingAttendanceCommand(
                        planId, null, "General Ed Teacher", "General Ed Teacher",
                        "general_ed_teacher", "excused_written", null, true, true, "Written consent on file"));
        assertThat(att.excusalWrittenConsent()).isTrue();

        // Draft and finalize 7-element PWN in Arabic (RTL)
        PriorWrittenNotice draft = complianceDocumentService.draftPwn(ds, caseManagerId, new DraftPwnCommand(
                minorStudentId, schoolA, planId, null, null, null, "section_504_notice", "ar",
                "Propose Section 504 classroom and testing accommodations.",
                "Assessment data shows reading accommodations are needed for equal access.",
                "Teacher reports, benchmark scores, and medical documentation.",
                "General classroom supports alone were considered and rejected.",
                "Interpreter provided in Arabic.",
                "Parents have procedural safeguards rights under federal and state rules.",
                "Michigan Alliance for Families (800-552-4821)."));
        assertThat(draft.status()).isEqualTo("draft");

        PriorWrittenNotice finalized = complianceDocumentService.finalizePwn(
                ds, caseManagerId, draft.id(), "portal", true);
        assertThat(finalized.status()).isEqualTo("finalized");
        assertThat(finalized.snapshotSha256Hex()).hasSize(64);
        assertThat(finalized.finalizedSnapshotJson()).contains("section_504_notice");
        assertThat(finalized.deliveredToPortalAt()).isNotNull();

        PwnPrintView printView = complianceDocumentService.buildPwnPrintView(
                ds, DISTRICT_NAME, caseManagerId, finalized.id());
        assertThat(printView.rtl()).isTrue();
        assertThat(printView.textDirection()).isEqualTo("rtl");
        assertThat(printView.snapshotSha256Hex()).isEqualTo(finalized.snapshotSha256Hex());

        // Finalized PWN must enforce THROW 51022 on both UPDATE and DELETE!
        assertThatThrownBy(() -> jdbc.sql("""
                        UPDATE dbo.sped_prior_written_notices
                        SET action_proposed_or_refused = N'Tampered text'
                        WHERE id = ?
                        """).param(finalized.id()).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("cannot be edited");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dbo.sped_prior_written_notices WHERE id = ?")
                        .param(finalized.id()).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("immutable");

        ProceduralSafeguardsLog safeguards = complianceDocumentService.logProceduralSafeguards(
                ds, caseManagerId, new LogProceduralSafeguardsCommand(
                        minorStudentId, schoolA, "initial_referral", "portal", "ar",
                        LocalDate.of(2026, 10, 15), minorGuardianId, finalized.id()));
        assertThat(safeguards.languageCode()).isEqualTo("ar");
    }

    @Test
    void disciplineRemovalCrossing10DaysAutoOpensMdrAndCompletesTwoProngWriteBack() {
        JdbcClient jdbc = JdbcClient.create(ds);
        long mdrStudentId = createEnrolledStudent(jdbc, schoolA, "SP1-MDR", "Liam", "Brooks", LocalDate.of(2011, 3, 15), "10");
        long iepId = planService.createPlan(ds, directorId, new SupportPlanService.CreateSupportPlanCommand(
                mdrStudentId, schoolA, "iep", "active",
                LocalDate.of(2026, 9, 1), LocalDate.of(2027, 9, 1), LocalDate.of(2029, 9, 1),
                caseManagerId, "EI", "GEN_ED_40_TO_79", null));

        // Incident 1: 6.00 removal days -> under 10.00 threshold, no MDR opened yet.
        long inc1 = disciplineService.createIncident(ds, schoolAdminId, new CreateIncidentRequest(
                schoolA, LocalDate.of(2026, 10, 5), "09:15", "hallway", "fighting", "major",
                false, false, "Hallway altercation.", mdrStudentId, "offender", null));
        ActionRow act1 = disciplineService.addAction(ds, schoolAdminId, new AddActionRequest(
                inc1, mdrStudentId, "out_of_school_suspension", new BigDecimal("6.00"),
                LocalDate.of(2026, 10, 6), LocalDate.of(2026, 10, 14), null));
        assertThat(act1.ideaMdrRequired()).isFalse();
        assertThat(behaviorMdrService.listMdrReviews(ds, directorId, "open", schoolA)
                .stream().filter(m -> m.studentId() == mdrStudentId).toList()).isEmpty();

        // Incident 2: 5.00 removal days -> cumulative 11.00 >= 10.00 auto-opens MDR (+10 school days)!
        long inc2 = disciplineService.createIncident(ds, schoolAdminId, new CreateIncidentRequest(
                schoolA, LocalDate.of(2026, 10, 15), "11:00", "classroom", "physical_aggression", "major",
                false, false, "Classroom physical incident.", mdrStudentId, "offender", null));
        ActionRow act2 = disciplineService.addAction(ds, schoolAdminId, new AddActionRequest(
                inc2, mdrStudentId, "out_of_school_suspension", new BigDecimal("5.00"),
                LocalDate.of(2026, 10, 15), LocalDate.of(2026, 10, 21), null));
        assertThat(act2.ideaMdrRequired()).isTrue();

        List<SpedMdrReview> openMdrs = behaviorMdrService.listMdrReviews(ds, directorId, "open", schoolA)
                .stream().filter(m -> m.studentId() == mdrStudentId).toList();
        assertThat(openMdrs).hasSize(1);
        SpedMdrReview openMdr = openMdrs.getFirst();
        assertThat(openMdr.supportPlanId()).isEqualTo(iepId);
        assertThat(openMdr.cumulativeRemovalDays()).isEqualByComparingTo("11.00");
        assertThat(openMdr.mdrDueOn()).isEqualTo(LocalDate.of(2026, 10, 29));

        // 45-day IAES without a qualifying special circumstance is refused!
        assertThatThrownBy(() -> behaviorMdrService.completeMdrDetermination(
                        ds, directorId, openMdr.id(),
                        new CompleteMdrDeterminationCommand(
                                LocalDate.of(2026, 10, 20), true, false,
                                "Manifestation of EI.", "none", 45, "Interim setting", null, LocalDate.of(2026, 10, 15))))
                .isInstanceOf(SpedValidationException.class);

        // Complete 2-prong IDEA determination (prong 1 = true -> manifestation -> conduct_new_fba_bip + write-back!)
        SpedMdrReview completed = behaviorMdrService.completeMdrDetermination(
                ds, directorId, openMdr.id(),
                new CompleteMdrDeterminationCommand(
                        LocalDate.of(2026, 10, 20), true, false,
                        "Conduct had direct and substantial relationship to Emotional Impairment.",
                        null, null, null, null, LocalDate.of(2026, 10, 15)));
        assertThat(completed.status()).isEqualTo("completed");
        assertThat(completed.isManifestation()).isTrue();
        assertThat(completed.fbaBipActionRequired()).isEqualTo("conduct_new_fba_bip");

        LocalDate completedOnAction = jdbc.sql("SELECT idea_mdr_completed_on FROM dbo.discipline_actions WHERE id = ?")
                .param(act2.id())
                .query((rs, n) -> rs.getDate(1) == null ? null : rs.getDate(1).toLocalDate())
                .single();
        assertThat(completedOnAction).isEqualTo(LocalDate.of(2026, 10, 20));
        String reversedStatus = jdbc.sql("SELECT action_status FROM dbo.discipline_actions WHERE id = ?")
                .param(act2.id()).query(String.class).single();
        assertThat(reversedStatus).isEqualTo("reversed_manifestation");

        // P0-19: Weapons/drugs special circumstance auto-opens 45-day IAES MDR even below 10 cumulative days!
        long iaesStudentId = createEnrolledStudent(jdbc, schoolA, "SP1-IAES", "Nora", "Vance", LocalDate.of(2011, 5, 20), "10");
        planService.createPlan(ds, directorId, new SupportPlanService.CreateSupportPlanCommand(
                iaesStudentId, schoolA, "iep", "active",
                LocalDate.of(2026, 9, 1), LocalDate.of(2027, 9, 1), LocalDate.of(2029, 9, 1),
                caseManagerId, "OHI", "GEN_ED_80_PLUS", null));

        long weaponInc = disciplineService.createIncident(ds, schoolAdminId, new CreateIncidentRequest(
                schoolA, LocalDate.of(2026, 10, 18), "10:15", "hallway", "weapon_non_firearm", "safety_critical",
                false, false, "Prohibited blade found in backpack.", iaesStudentId, "offender", null));
        ActionRow weaponAct = disciplineService.addAction(ds, schoolAdminId, new AddActionRequest(
                weaponInc, iaesStudentId, "out_of_school_suspension", new BigDecimal("2.00"),
                LocalDate.of(2026, 10, 19), LocalDate.of(2026, 10, 20), null));
        assertThat(weaponAct.ideaMdrRequired()).isTrue();
        assertThat(disciplineService.getActionStatus(ds, weaponAct.id())).isEqualTo("iaes_45d");

        List<SpedMdrReview> iaesMdrs = behaviorMdrService.listMdrReviews(ds, directorId, "open", schoolA)
                .stream().filter(m -> m.studentId() == iaesStudentId).toList();
        assertThat(iaesMdrs).singleElement().satisfies(m -> {
            assertThat(m.triggerBasis()).isEqualTo("special_circumstance_45d");
            assertThat(m.specialCircumstanceIaes()).isEqualTo("weapons");
            assertThat(m.iaesMaxSchoolDays()).isEqualTo(45);
        });

        // Manual pattern-of-removals MDR opening (34 CFR 300.536(a)(2)).
        long patternStudentId = createEnrolledStudent(jdbc, schoolA, "SP1-PAT", "Owen", "Hayes", LocalDate.of(2012, 1, 10), "09");
        planService.createPlan(ds, directorId, new SupportPlanService.CreateSupportPlanCommand(
                patternStudentId, schoolA, "plan_504", "active",
                LocalDate.of(2026, 9, 1), LocalDate.of(2027, 9, 1), LocalDate.of(2029, 9, 1),
                caseManagerId, null, null, null));
        SpedMdrReview patternMdr = behaviorMdrService.openPatternOfRemovalsMdr(
                ds, directorId, patternStudentId, schoolA, yearId, null, null,
                LocalDate.of(2026, 10, 22), "Series of 3 similar removals totaling 8.5 days establishes a pattern.");
        assertThat(patternMdr.triggerBasis()).isEqualTo("pattern_of_removals");
        assertThat(patternMdr.status()).isEqualTo("open");
    }

    @Test
    void portalConsentEnforcesNoContactAndAge18TransferOfRightsAndAppendOnlyImmutability() {
        JdbcClient jdbc = JdbcClient.create(ds);

        // 1. Minor student: no_contact guardian and minor self are blocked; active legal guardian succeeds.
        assertThatThrownBy(() -> spedPortalService.loadSpecialProgramsSummary(ds, noContactGuardianUserId, minorStudentId))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> spedPortalService.submitConsentSignature(
                        ds, noContactGuardianUserId,
                        new SubmitPortalConsentCommand(
                                minorStudentId, "initial_evaluation", null, null, null, null,
                                "consented", "Restricted Guardian", "en", "Initial Eval Consent Text", "10.0.0.1", "sess1")))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> spedPortalService.submitConsentSignature(
                        ds, minorStudentUserId,
                        new SubmitPortalConsentCommand(
                                minorStudentId, "initial_evaluation", null, null, null, null,
                                "consented", "Maya Vargas", "en", "Initial Eval Consent Text", "10.0.0.1", "sess2")))
                .isInstanceOf(SpedAccessDeniedException.class);

        ConsentSignature minorSig = spedPortalService.submitConsentSignature(
                ds, minorGuardianUserId,
                new SubmitPortalConsentCommand(
                        minorStudentId, "initial_evaluation", null, null, null, null,
                        "consented", "Rosa Vargas", "en", "Initial Eval Consent Text", "10.0.0.2", "sess3"));
        assertThat(minorSig.signerRole()).isEqualTo("guardian");
        assertThat(minorSig.age18RightsTransferred()).isFalse();
        assertThat(minorSig.receiptSha256Hex()).hasSize(64);

        // 2. Adult student (18+, no court guardianship): guardian with FERPA viewing waiver can VIEW summary
        //    with viewerCanSignConsent = false, but is BLOCKED from signing IDEA consent; adult student succeeds!
        PortalSpecialProgramsSummary guardianView = spedPortalService.loadSpecialProgramsSummary(
                ds, adultGuardianUserId, adultStudentId);
        assertThat(guardianView.adultStudent()).isTrue();
        assertThat(guardianView.age18RightsTransferred()).isTrue();
        assertThat(guardianView.viewerCanSignConsent()).isFalse();

        assertThatThrownBy(() -> spedPortalService.submitConsentSignature(
                        ds, adultGuardianUserId,
                        new SubmitPortalConsentCommand(
                                adultStudentId, "annual_iep_ack", null, null, null, null,
                                "consented", "Marek Kowalski", "en", "Annual IEP Consent Text", "10.0.0.3", "sess4")))
                .isInstanceOf(SpedAccessDeniedException.class);

        PortalSpecialProgramsSummary studentView = spedPortalService.loadSpecialProgramsSummary(
                ds, adultStudentUserId, adultStudentId);
        assertThat(studentView.viewerCanSignConsent()).isTrue();

        ConsentSignature adultSig = spedPortalService.submitConsentSignature(
                ds, adultStudentUserId,
                new SubmitPortalConsentCommand(
                        adultStudentId, "annual_iep_ack", null, null, null, null,
                        "consented", "Elena Kowalski", "en", "Annual IEP Consent Text", "10.0.0.4", "sess5"));
        assertThat(adultSig.signerRole()).isEqualTo("adult_student");
        assertThat(adultSig.age18RightsTransferred()).isTrue();

        // 3. Append-only trigger THROW 51022 on dbo.sped_consent_signatures
        assertThatThrownBy(() -> jdbc.sql("UPDATE dbo.sped_consent_signatures SET decision = N'declined' WHERE id = ?")
                        .param(adultSig.id()).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dbo.sped_consent_signatures WHERE id = ?")
                        .param(adultSig.id()).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
    }

    @Test
    void specialProgramsTodoProviderReturnsZeroPiiScopedAlertsForCaseManagerProviderAndDirector() {
        JdbcClient jdbc = JdbcClient.create(ds);

        // Seed a student with overdue annual review, upcoming triennial, and a district settings update.
        SpedDistrictSettings updated = settingsService.updateSettings(ds, directorId, new UpdateSpedDistrictSettingsCommand(
                10, 30, 60, 30, 60, 90, new BigDecimal("7.00"), new BigDecimal("10.00"),
                16, true, false, "1234567893", "82015", true, true, true));
        assertThat(updated.districtMedicaidNpi()).isEqualTo("1234567893");

        long todoStudent = createEnrolledStudent(jdbc, schoolA, "SP1-TODO", "Zoe", "ConfidentialName", LocalDate.of(2013, 2, 1), "08");
        long todoPlan = planService.createPlan(ds, directorId, new SupportPlanService.CreateSupportPlanCommand(
                todoStudent, schoolA, "iep", "active",
                LocalDate.of(2025, 10, 10), LocalDate.of(2026, 10, 10), LocalDate.of(2026, 11, 20),
                caseManagerId, "ASD", "GEN_ED_80_PLUS", null));

        // Assign slpProviderId to todoPlan; unassignedProviderId stays unassigned.
        jdbc.sql("""
                INSERT INTO dbo.plan_service_providers (
                    support_plan_id, student_id, provider_user_id, discipline, starts_on, active, assigned_by_user_id
                )
                VALUES (?, ?, ?, N'slp', ?, 1, ?)
                """).params(todoPlan, todoStudent, slpProviderId, Date.valueOf(LocalDate.now().minusDays(30)), directorId).update();

        // Add an approaching evaluation on todoStudent due 2026-10-20 (within 14d of FIXED_NOW 2026-10-15)
        // so both case_manager and assigned related_service_provider see RULE_EVAL_DEADLINES.
        jdbc.sql("""
                INSERT INTO dbo.sped_evaluations (
                    student_id, school_id, school_year_id, evaluation_type, status,
                    clock_basis, statutory_due_on, lead_evaluator_user_id
                )
                VALUES (?, ?, ?, N'triennial_reeval', N'assessing', N'mi_30_school_days', '2026-10-20', ?)
                """).params(todoStudent, schoolA, yearId, caseManagerId).update();

        // Case manager (iep_caseload) receives zero-PII To-Dos via TodoEngine!
        HomeReach cmReach = homeReachService.reachOf(ds, caseManagerId);
        TodoResult cmResult = todoEngine.compute(ds, tenant, cmReach, false);
        List<TodoItem> cmSpedItems = cmResult.items().stream()
                .filter(i -> SpecialProgramsTodoProvider.hasRule(i.ruleId()))
                .toList();
        assertThat(cmSpedItems)
                .extracting(TodoItem::ruleId)
                .contains(
                        SpecialProgramsTodoProvider.RULE_IEP_REVIEW_DUE,
                        SpecialProgramsTodoProvider.RULE_REEVAL_DUE,
                        SpecialProgramsTodoProvider.RULE_EVAL_DEADLINES);
        assertThat(cmSpedItems)
                .filteredOn(i -> SpecialProgramsTodoProvider.RULE_IEP_REVIEW_DUE.equals(i.ruleId()))
                .singleElement()
                .satisfies(item -> assertThat(item.severity()).isEqualTo(TodoSeverity.CRITICAL));

        // Assigned related_service_provider (reach = 'none') receives strictly scoped eval deadline To-Do!
        TodoResult slpResult = todoEngine.compute(ds, tenant, slpProviderId, false);
        assertThat(slpResult.items().stream()
                .filter(i -> SpecialProgramsTodoProvider.hasRule(i.ruleId()))
                .map(TodoItem::ruleId)
                .toList())
                .contains(SpecialProgramsTodoProvider.RULE_EVAL_DEADLINES);

        // Zero-PII verification across ALL emitted Special Programs To-Dos for director & case manager!
        TodoResult dirResult = todoEngine.compute(ds, tenant, directorId, false);
        for (TodoItem item : dirResult.items()) {
            if (SpecialProgramsTodoProvider.hasRule(item.ruleId())) {
                String combined = item.key() + " " + item.title() + " " + item.description() + " " + item.href();
                assertThat(combined)
                        .doesNotContainIgnoringCase("ConfidentialName")
                        .doesNotContainIgnoringCase("Zoe")
                        .doesNotContainIgnoringCase("Vargas")
                        .doesNotContainIgnoringCase("Kowalski")
                        .doesNotContainIgnoringCase("ASD")
                        .doesNotContainIgnoringCase("SLD");
            }
        }

        // Unassigned related_service_provider gets ZERO Special Programs To-Dos!
        TodoResult unassignedResult = todoEngine.compute(ds, tenant, unassignedProviderId, false);
        assertThat(unassignedResult.items().stream()
                .filter(i -> SpecialProgramsTodoProvider.hasRule(i.ruleId()))
                .toList()).isEmpty();

        // Dashboard returns structured deadline items for director.
        ComplianceDashboardSummary dash = referralEvaluationService.loadComplianceDashboard(
                ds, directorId, schoolA, LocalDate.of(2026, 10, 15));
        assertThat(dash.overdueCount()).isGreaterThanOrEqualTo(1);
    }

    // ---- Seed helpers ----------------------------------------------------------------------------------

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

    private static long createEnrolledStudent(
            JdbcClient jdbc, long schoolId, String sisId, String first, String last, LocalDate birthDate, String grade) {
        long sid = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status)
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'%s', '%s', N'%s', N'active')
                """.formatted(schoolId, sisId, sisId + "U", sisId + "U", first, last, birthDate, grade));
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (?, ?, ?, ?, 1, N'home', 1.00, '2026-08-25', N'active')
                """).params(sid, schoolId, yearId, grade).update();
        return sid;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
