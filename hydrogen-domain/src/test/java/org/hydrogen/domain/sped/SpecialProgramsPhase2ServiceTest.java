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
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.TodoEngine;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.home.TodoResult;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddExtendedGoalCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddPlanGoalBenchmarkCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpdateSpedDistrictSettingsCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.AccommodationReceiptAuditMatrix;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.AccommodationReceiptRecord;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.AssignServiceProviderCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.BatchPublishProgressResult;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.CosignDecisionCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.CreateMedicaidBatchCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GoalProgressEntryInput;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GoalProgressReport;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GroupStudentSessionItem;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.LogGroupServiceSessionCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.LogServiceSessionCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidClaimBatch;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidConsentRecord;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidEligibleSession;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidExportPayload;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.PublishedProgressReportSummary;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.SaveGoalProgressReportCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceComplianceDashboard;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceDeliverySession;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceProviderAssignment;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.TeacherAccommodationQueueItem;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.UpsertMedicaidConsentCommand;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server integration tests for Wave 12 Track S2-Domain (Special Programs Suite Phase 2):
 * <ul>
 *   <li>Individual &amp; multi-student group related-service capture, soft-voiding, and prescribed-vs-delivered
 *       compliance variance % dashboard;</li>
 *   <li>Clinical supervisor co-sign queue ({@code AppLockService}), self-cosign prevention, and supervised
 *       session Medicaid gate until co-signed;</li>
 *   <li>Periodic grading-period IEP goal progress reports, batch publishing with {@code pdf_sha256_hex},
 *       zero-egress {@code %PDF-} rendering, and Portal {@code guardian_viewed_at} tracking;</li>
 *   <li>Teacher Tier-1 accommodation read-receipts, idempotent upsert, audit matrix %, and deterministic
 *       {@code plan_revision_sha256} invalidation when a new accommodation is added;</li>
 *   <li>Michigan SBS / Medicaid double gate, parent consent + physician referral validation, 8-minute timed
 *       unit arithmetic, immutable finalization ({@code THROW 51022}), duplicate-claim rejection, and local
 *       zero-egress 837P CSV/JSON export with SHA-256 verification;</li>
 *   <li>Zero-PII Phase 2 Smart Home To-Dos ({@code sped_service_variance} &amp; {@code sped_progress_and_receipts}).</li>
 * </ul>
 */
class SpecialProgramsPhase2ServiceTest {

    private static final String DISTRICT_SLUG = "pinecrest-sped-p2";
    private static final String DISTRICT_NAME = "Pinecrest Public Schools";

    // Mathematically verified 10-digit Luhn NPIs (prefix 80840 sum = 24)
    private static final String DISTRICT_NPI = "1234567893";
    private static final String SLP_NPI = "1245319599";
    private static final String SUPERVISED_OT_NPI = "1003000126";
    private static final String SUPERVISOR_TYPE1_NPI = "1003000142";
    private static final String PHYSICIAN_NPI = "1003000134";

    private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);
    private static final Instant FIXED_NOW = TODAY.atTime(15, 0).toInstant(ZoneOffset.UTC);
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static TenantDescriptor tenant;

    private static long districtId;
    private static long schoolA;
    private static long yearId;
    private static long gradingPeriodId;

    private static long directorId;
    private static long caseManagerId;
    private static long slpProviderId;
    private static long supervisedOtId;
    private static long teacherId;
    private static long guardianUserId;
    private static long guardianId;
    private static long noContactGuardianUserId;
    private static long noContactGuardianId;

    private static long studentA;
    private static long studentB;
    private static long sectionA;

    private static SpedAccessService accessService;
    private static SpedDistrictSettingsService settingsService;
    private static SupportPlanService planService;
    private static SpedComplianceDocumentService complianceDocumentService;
    private static SpedServiceDeliveryService serviceDeliveryService;
    private static SpedGoalProgressService goalProgressService;
    private static SpedAccommodationReceiptService receiptService;
    private static SpedMedicaidSbsService medicaidService;
    private static PortalAccessService portalAccessService;
    private static SpedPortalService spedPortalService;
    private static HomeReachService homeReachService;
    private static TodoEngine todoEngine;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_phase2");
        String url = SharedSqlServer.jdbcUrl(dbName);
        ds = new DriverManagerDataSource(url, SharedSqlServer.username(), SharedSqlServer.password());

        tenant = new TenantDescriptor(
                DISTRICT_SLUG, DISTRICT_NAME, Set.of("pinecrest.test"),
                url, null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        districtId = insert(jdbc,
                "INSERT INTO dbo.districts (slug, name) VALUES (N'pinecrest-sped-p2', N'Pinecrest Public Schools')");
        schoolA = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Pinecrest High', N'04001')");
        LocalDate yearStart = TODAY.minusDays(90);
        LocalDate yearEnd = TODAY.plusDays(180);
        yearId = insert(jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                        + yearStart + "', '" + yearEnd + "', 1)");
        gradingPeriodId = insert(jdbc,
                "INSERT INTO dbo.grading_periods (school_year_id, school_id, code, name, starts_on, ends_on, status) "
                        + "VALUES (" + yearId + ", " + schoolA + ", N'Q1', N'Quarter 1', '"
                        + TODAY.minusDays(45) + "', '" + TODAY.plusDays(5) + "', N'open')");

        directorId = createUserWithRole(jdbc, "director@pinecrest.test", "Jordan Director", "special_programs_director", null);
        caseManagerId = createUserWithRole(jdbc, "cm@pinecrest.test", "Morgan CaseMgr", "case_manager", schoolA);
        slpProviderId = createUserWithRole(jdbc, "slp@pinecrest.test", "Sasha SLP", "related_service_provider", schoolA);
        supervisedOtId = createUserWithRole(jdbc, "cota@pinecrest.test", "Taylor COTA", "related_service_provider", schoolA);
        teacherId = createUserWithRole(jdbc, "teacher@pinecrest.test", "Riley Teacher", "teacher", schoolA);

        // Grant sped.service_cosign to supervisedOtId via a custom role ONLY to prove self-cosign is still blocked!
        long selfTestRoleId = insert(jdbc, """
                INSERT INTO dbo.roles (role_key, name, description, built_in, reach, scope_rule, assignable_by)
                VALUES (N'test_cosign_check', N'Test Co-Sign Check', N'Verifies self-cosign guard', 0, N'none', N'either', N'district_admins')
                """);
        jdbc.sql("INSERT INTO dbo.role_permissions (role_id, permission_key) VALUES (?, N'sped.service_cosign')")
                .param(selfTestRoleId)
                .update();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(supervisedOtId, selfTestRoleId, schoolA)
                .update();

        studentA = createEnrolledStudent(jdbc, schoolA, "SP2-201", "Avery", "SecretLastAlpha", TODAY.minusYears(13), "08");
        studentB = createEnrolledStudent(jdbc, schoolA, "SP2-202", "Devon", "SecretLastBeta", TODAY.minusYears(14), "09");

        // Course + section linking teacherId ONLY to studentA (NOT studentB)
        long courseId = insert(jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolA + ", N'ENG8', N'English 8')");
        sectionA = insert(jdbc,
                "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) VALUES ("
                        + yearId + ", " + schoolA + ", " + courseId + ", N'01', 1)");
        jdbc.sql("""
                INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active)
                VALUES (?, ?, N'primary', ?, 1)
                """).params(sectionA, teacherId, Date.valueOf(TODAY.minusDays(60))).update();
        jdbc.sql("""
                INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                VALUES (?, ?, ?, N'active')
                """).params(studentA, sectionA, Date.valueOf(TODAY.minusDays(60))).update();

        // Portal guardians for studentA: active legal guardian + no_contact guardian
        guardianUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'alpha.parent@pinecrest.test', N'Jamie Alpha', N'active')");
        guardianId = insert(jdbc,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                        + guardianUserId + ", N'Jamie', N'Alpha', N'alpha.parent@pinecrest.test')");
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json)
                VALUES (?, ?, N'Mother', 1, N'[]')
                """).params(studentA, guardianId).update();

        noContactGuardianUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'nocontact.alpha@pinecrest.test', N'Blocked Parent', N'active')");
        noContactGuardianId = insert(jdbc,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                        + noContactGuardianUserId + ", N'Blocked', N'Parent', N'nocontact.alpha@pinecrest.test')");
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json)
                VALUES (?, ?, N'Other', 1, N'["no_contact"]')
                """).params(studentA, noContactGuardianId).update();

        // Wire Phase 1 & Phase 2 services
        AppLockService appLockService = new AppLockService();
        PdfDocumentRenderer pdfRenderer = new PdfDocumentRenderer();
        accessService = new SpedAccessService();
        settingsService = new SpedDistrictSettingsService(accessService, MichiganSpecialProgramsPack.INSTANCE);
        planService = new SupportPlanService(accessService, appLockService);
        portalAccessService = new PortalAccessService(FIXED_CLOCK, PortalAccessService.DISTRICT_ZONE, new WhatIfCalculator());
        complianceDocumentService = new SpedComplianceDocumentService(
                accessService, settingsService, portalAccessService, appLockService);
        serviceDeliveryService = new SpedServiceDeliveryService(accessService, appLockService);
        goalProgressService = new SpedGoalProgressService(accessService, pdfRenderer, appLockService);
        receiptService = new SpedAccommodationReceiptService(accessService, settingsService);
        medicaidService = new SpedMedicaidSbsService(
                accessService, settingsService, MichiganSpecialProgramsPack.INSTANCE, appLockService);
        spedPortalService = new SpedPortalService(
                portalAccessService, complianceDocumentService, settingsService, goalProgressService);
        homeReachService = new HomeReachService(new StudentScopeService());
        todoEngine = new TodoEngine(homeReachService, "MI", FIXED_CLOCK, SpecialProgramsPhase2ServiceTest.class.getClassLoader());
    }

    @AfterAll
    static void dropDatabase() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void serviceDeliveryGroupCaptureVarianceCosignAndMedicaidSbsLifecycle() {
        JdbcClient jdbc = JdbcClient.create(ds);

        // Resolve or create active IEPs for studentA and studentB (order-independent)
        long planA = findOrCreateActiveIep(studentA, "SLI");
        long planB = findOrCreateActiveIep(studentB, "OHI");
        jdbc.sql("UPDATE dbo.support_plans SET parent_consent_status = N'consented' WHERE id IN (?, ?)")
                .params(planA, planB).update();

        // Prescribed service minutes: 60 min/week SLP for A & B; 60 min/week OT for A
        long slpMinutesA = planService.addServiceLog(ds, directorId, studentA,
                new SupportPlanService.AddPlanServiceLogCommand(
                        planA, "Speech-Language Therapy", "SLP", new BigDecimal("60.00"), "week", "Pull-out"));
        long slpMinutesB = planService.addServiceLog(ds, directorId, studentB,
                new SupportPlanService.AddPlanServiceLogCommand(
                        planB, "Speech-Language Therapy", "SLP", new BigDecimal("60.00"), "week", "Pull-out"));
        long otMinutesA = planService.addServiceLog(ds, directorId, studentA,
                new SupportPlanService.AddPlanServiceLogCommand(
                        planA, "Occupational Therapy", "COTA", new BigDecimal("60.00"), "week", "Therapy room"));

        // Assign independent SLP to planA and planB, plus supervised COTA to planA (supervisor = directorId)
        ServiceProviderAssignment slpAssignA = serviceDeliveryService.assignServiceProvider(
                ds, directorId, studentA,
                new AssignServiceProviderCommand(
                        planA, slpMinutesA, slpProviderId, "slp", SLP_NPI,
                        false, null, TODAY.minusDays(30), null));
        serviceDeliveryService.assignServiceProvider(
                ds, directorId, studentB,
                new AssignServiceProviderCommand(
                        planB, slpMinutesB, slpProviderId, "slp", SLP_NPI,
                        false, null, TODAY.minusDays(30), null));
        ServiceProviderAssignment cotaAssignA = serviceDeliveryService.assignServiceProvider(
                ds, directorId, studentA,
                new AssignServiceProviderCommand(
                        planA, otMinutesA, supervisedOtId, "ot", SUPERVISED_OT_NPI,
                        true, directorId, TODAY.minusDays(30), null));
        assertThat(slpAssignA.requiresCosign()).isFalse();
        assertThat(cotaAssignA.requiresCosign()).isTrue();
        assertThat(cotaAssignA.supervisorUserId()).isEqualTo(directorId);

        // 1. Log individual SLP session (30 min, untimed 92507 -> 1.00 unit) + missed session with 15 min makeup owed
        ServiceDeliverySession slpIndiv = serviceDeliveryService.logServiceSession(ds, slpProviderId,
                new LogServiceSessionCommand(
                        planA, slpMinutesA, TODAY.minusDays(4), LocalTime.of(9, 0), LocalTime.of(9, 30),
                        "individual", "delivered", null, new BigDecimal("30.00"), false, BigDecimal.ZERO,
                        "92507", "F80.9", "Articulation drills completed"));
        assertThat(slpIndiv.cosignStatus()).isEqualTo("not_required");
        assertThat(slpIndiv.groupSize()).isEqualTo(1);

        ServiceDeliverySession slpMissed = serviceDeliveryService.logServiceSession(ds, slpProviderId,
                new LogServiceSessionCommand(
                        planA, slpMinutesA, TODAY.minusDays(3), LocalTime.of(9, 0), LocalTime.of(9, 15),
                        "individual", "provider_absent", "provider_illness", BigDecimal.ZERO, false, new BigDecimal("15.00"),
                        null, null, "Provider out ill; makeup owed"));
        assertThat(slpMissed.makeupOwedMinutes()).isEqualByComparingTo("15.00");

        // Log a throwaway session and verify clean soft-voiding
        ServiceDeliverySession toVoid = serviceDeliveryService.logServiceSession(ds, slpProviderId,
                new LogServiceSessionCommand(
                        planA, slpMinutesA, TODAY.minusDays(2), LocalTime.of(10, 0), LocalTime.of(10, 15),
                        "individual", "delivered", null, new BigDecimal("15.00"), false, BigDecimal.ZERO,
                        "92507", "F80.9", "Duplicate entry"));
        ServiceDeliverySession voided = serviceDeliveryService.voidServiceSession(
                ds, slpProviderId, toVoid.id(), "Entered in error");
        assertThat(voided.isVoided()).isTrue();

        // 2. Log multi-student group SLP session (A + B, 15 min each, group CPT 92508)
        List<ServiceDeliverySession> groupSessions = serviceDeliveryService.logGroupServiceSession(ds, slpProviderId,
                new LogGroupServiceSessionCommand(
                        TODAY.minusDays(2), LocalTime.of(11, 0), LocalTime.of(11, 15), "small_group",
                        List.of(
                                new GroupStudentSessionItem(
                                        planA, slpMinutesA, "delivered", null, new BigDecimal("15.00"),
                                        false, BigDecimal.ZERO, "92508", "F80.9", "Small group pragmatics"),
                                new GroupStudentSessionItem(
                                        planB, slpMinutesB, "delivered", null, new BigDecimal("15.00"),
                                        false, BigDecimal.ZERO, "92508", "F80.9", "Small group pragmatics"))));
        assertThat(groupSessions).hasSize(2);
        assertThat(groupSessions.get(0).groupSessionKey()).isNotBlank()
                .isEqualTo(groupSessions.get(1).groupSessionKey());
        assertThat(groupSessions.get(0).groupSize()).isEqualTo(2);
        assertThat(groupSessions.get(1).groupSize()).isEqualTo(2);

        // 3. Supervised COTA logs 23.00 min timed OT session (CPT 97530 -> 2.00 units under 8-minute rule!)
        ServiceDeliverySession otSession = serviceDeliveryService.logServiceSession(ds, supervisedOtId,
                new LogServiceSessionCommand(
                        planA, otMinutesA, TODAY.minusDays(1), LocalTime.of(13, 0), LocalTime.of(13, 23),
                        "individual", "delivered", null, new BigDecimal("23.00"), false, BigDecimal.ZERO,
                        "97530", "F82", "Fine motor therapeutic activities"));
        assertThat(otSession.cosignStatus()).isEqualTo("pending_cosign");

        // Verify prescribed-vs-delivered compliance variance dashboard:
        // planA SLP: prescribed 60.00, delivered 30.00 + 15.00 = 45.00 (voided excluded!) => 75.00%, variance -15.00, makeup 15.00
        ServiceComplianceDashboard dash = serviceDeliveryService.loadComplianceDashboard(
                ds, slpProviderId, schoolA, slpProviderId, TODAY.minusDays(10), TODAY);
        assertThat(dash.rows()).anySatisfy(row -> {
            if (row.planServiceMinutesId() == slpMinutesA) {
                assertThat(row.deliveredMinutes()).isEqualByComparingTo("45.00");
                assertThat(row.prescribedMinutesPerPeriod()).isEqualByComparingTo("60.00");
                assertThat(row.varianceMinutes()).isEqualByComparingTo("-15.00");
                assertThat(row.compliancePct()).isEqualByComparingTo("75.00");
                assertThat(row.makeupOwedMinutes()).isEqualByComparingTo("15.00");
            }
        });

        // 4. Self-cosign MUST be blocked even when supervisedOtId holds sped.service_cosign!
        assertThatThrownBy(() -> serviceDeliveryService.cosignSession(ds, supervisedOtId, otSession.id(), true))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("own");

        // Supervisor sees otSession in co-sign queue
        List<ServiceDeliverySession> cosignQueue = serviceDeliveryService.listPendingCosignQueue(ds, directorId, schoolA);
        assertThat(cosignQueue).extracting(ServiceDeliverySession::id).contains(otSession.id());

        // 5. Medicaid SBS feature gate: when disabled -> blocked!
        settingsService.updateSettings(ds, directorId, new UpdateSpedDistrictSettingsCommand(
                10, 30, 60, 30, 60, 90, new BigDecimal("7.00"), new BigDecimal("10.00"),
                16, true, false, DISTRICT_NPI, "82015", true, true, true));
        assertThatThrownBy(() -> medicaidService.listEligibleSessions(ds, directorId, TODAY.minusDays(10), TODAY, true))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("disabled");

        // Enable Michigan SBS/Medicaid + set district billing NPI
        settingsService.updateSettings(ds, directorId, new UpdateSpedDistrictSettingsCommand(
                10, 30, 60, 30, 60, 90, new BigDecimal("7.00"), new BigDecimal("10.00"),
                16, true, true, DISTRICT_NPI, "82015", true, true, true));

        // Without parent Medicaid consent, studentA's sessions are excluded from discovery & batching!
        assertThat(medicaidService.listEligibleSessions(ds, directorId, TODAY.minusDays(10), TODAY, false)).isEmpty();
        assertThatThrownBy(() -> medicaidService.createDraftBatch(ds, directorId, new CreateMedicaidBatchCommand(
                yearId, "MI-SBS-NOCONSENT", "csv_837p", TODAY.minusDays(10), TODAY, List.of(slpIndiv.id()))))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("consent");

        // Record active parent Medicaid consent + physician referral for studentA (NOT studentB)
        MedicaidConsentRecord consentA = medicaidService.upsertMedicaidConsent(ds, directorId,
                new UpsertMedicaidConsentCommand(
                        studentA, "MI-BEN-900100", "consented", null,
                        TODAY.minusDays(20), null, TODAY.minusDays(20),
                        TODAY.minusDays(25), PHYSICIAN_NPI));
        assertThat(consentA.isActiveConsent()).isTrue();

        // Supervised otSession STILL blocked from Medicaid until supervisor co-signs!
        List<MedicaidEligibleSession> beforeCosign = medicaidService.listEligibleSessions(
                ds, directorId, TODAY.minusDays(10), TODAY, false);
        assertThat(beforeCosign).extracting(MedicaidEligibleSession::sessionId)
                .contains(slpIndiv.id(), groupSessions.get(0).id())
                .doesNotContain(otSession.id(), slpMissed.id(), voided.id(), groupSessions.get(1).id());

        assertThatThrownBy(() -> medicaidService.createDraftBatch(ds, directorId, new CreateMedicaidBatchCommand(
                yearId, "MI-SBS-UNCOSIGNED", "csv_837p", TODAY.minusDays(10), TODAY, List.of(otSession.id()))))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("co-sign");

        // Clinical supervisor co-signs otSession -> WITHOUT an individual Type-1 supervisor NPI,
        // district Type-2 NPI MUST NOT be silently substituted (P0-21)!
        ServiceDeliverySession cosignedOt = serviceDeliveryService.cosignSession(
                ds, directorId, otSession.id(), new CosignDecisionCommand(true, "Clinical note reviewed and approved."));
        assertThat(cosignedOt.cosignStatus()).isEqualTo("cosigned");
        assertThat(cosignedOt.cosignedByUserId()).isEqualTo(directorId);
        assertThat(cosignedOt.cosignedAt()).isNotNull();

        List<MedicaidEligibleSession> beforeSupervisorType1 = medicaidService.listEligibleSessions(
                ds, directorId, TODAY.minusDays(10), TODAY, false);
        assertThat(beforeSupervisorType1).filteredOn(s -> s.sessionId() == otSession.id()).singleElement()
                .satisfies(s -> {
                    assertThat(s.supervisingProviderNpi()).isNull();
                    assertThat(s.billable()).isFalse();
                    assertThat(s.blockingErrors()).anyMatch(err -> err.contains("supervising provider NPI"));
                });

        // P0-21: Expired (>12m) or null annual written notice, blank beneficiary ID, and unconsented IEP MUST exclude sessions!
        medicaidService.upsertMedicaidConsent(ds, directorId, new UpsertMedicaidConsentCommand(
                studentA, "MI-BEN-900100", "consented", null,
                TODAY.minusDays(20), null, TODAY.minusYears(2), TODAY.minusDays(25), PHYSICIAN_NPI));
        assertThat(medicaidService.listEligibleSessions(ds, directorId, TODAY.minusDays(10), TODAY, false)).isEmpty();

        medicaidService.upsertMedicaidConsent(ds, directorId, new UpsertMedicaidConsentCommand(
                studentA, "   ", "consented", null,
                TODAY.minusDays(20), null, TODAY.minusDays(20), TODAY.minusDays(25), PHYSICIAN_NPI));
        assertThat(medicaidService.listEligibleSessions(ds, directorId, TODAY.minusDays(10), TODAY, false)).isEmpty();

        medicaidService.upsertMedicaidConsent(ds, directorId, new UpsertMedicaidConsentCommand(
                studentA, "MI-BEN-900100", "consented", null,
                TODAY.minusDays(20), null, TODAY.minusDays(20), TODAY.minusDays(25), PHYSICIAN_NPI));
        jdbc.sql("UPDATE dbo.support_plans SET parent_consent_status = N'not_requested' WHERE id = ?")
                .param(planA).update();
        assertThat(medicaidService.listEligibleSessions(ds, directorId, TODAY.minusDays(10), TODAY, false)).isEmpty();
        jdbc.sql("UPDATE dbo.support_plans SET parent_consent_status = N'consented' WHERE id = ?")
                .param(planA).update();

        // Assign individual Type-1 NPI to clinical supervisor (directorId) -> otSession is now billable with Type-1 NPI!
        serviceDeliveryService.assignServiceProvider(
                ds, directorId, studentA,
                new AssignServiceProviderCommand(
                        planA, otMinutesA, directorId, "ot", SUPERVISOR_TYPE1_NPI,
                        false, null, TODAY.minusDays(30), null));

        List<MedicaidEligibleSession> afterCosign = medicaidService.listEligibleSessions(
                ds, directorId, TODAY.minusDays(10), TODAY, true);
        assertThat(afterCosign).extracting(MedicaidEligibleSession::sessionId)
                .containsExactlyInAnyOrder(slpIndiv.id(), groupSessions.get(0).id(), otSession.id());
        assertThat(afterCosign).filteredOn(s -> s.sessionId() == otSession.id()).singleElement()
                .satisfies(s -> {
                    assertThat(s.billable()).isTrue();
                    assertThat(s.computedUnits()).isEqualByComparingTo("2.00");
                    assertThat(s.supervisingProviderNpi()).isEqualTo(SUPERVISOR_TYPE1_NPI);
                    assertThat(s.supervisingProviderNpi()).isNotEqualTo(DISTRICT_NPI);
                });
        assertThat(afterCosign).filteredOn(s -> s.sessionId() == slpIndiv.id()).singleElement()
                .satisfies(s -> assertThat(s.computedUnits()).isEqualByComparingTo("1.00"));

        // 6. Create draft batch (1.00 + 1.00 + 2.00 = 4.00 total units)
        MedicaidClaimBatch draft = medicaidService.createDraftBatch(ds, directorId, new CreateMedicaidBatchCommand(
                yearId, "MI-SBS-2026-001", "csv_837p", TODAY.minusDays(10), TODAY,
                List.of(slpIndiv.id(), groupSessions.get(0).id(), otSession.id())));
        assertThat(draft.status()).isEqualTo("draft");
        assertThat(draft.lineCount()).isEqualTo(3);
        assertThat(draft.totalUnits()).isEqualByComparingTo("4.00");

        // Voiding a claimed session is blocked!
        assertThatThrownBy(() -> serviceDeliveryService.voidServiceSession(ds, slpProviderId, slpIndiv.id(), "Oops"))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("Medicaid");

        // P0-21: Finalizing a draft batch MUST fail if annual written notice expired after drafting!
        medicaidService.upsertMedicaidConsent(ds, directorId, new UpsertMedicaidConsentCommand(
                studentA, "MI-BEN-900100", "consented", null,
                TODAY.minusDays(20), null, TODAY.minusYears(2), TODAY.minusDays(25), PHYSICIAN_NPI));
        assertThatThrownBy(() -> medicaidService.finalizeBatch(ds, directorId, draft.id()))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("annual notice");
        medicaidService.upsertMedicaidConsent(ds, directorId, new UpsertMedicaidConsentCommand(
                studentA, "MI-BEN-900100", "consented", null,
                TODAY.minusDays(20), null, TODAY.minusDays(20), TODAY.minusDays(25), PHYSICIAN_NPI));

        // 7. Finalize batch immutably
        MedicaidClaimBatch finalized = medicaidService.finalizeBatch(ds, directorId, draft.id());
        assertThat(finalized.isFinalized()).isTrue();
        assertThat(finalized.payloadSha256Hex()).hasSize(64);
        assertThat(finalized.lines()).allMatch(l -> l.finalized());

        // SQL Server THROW 51022 immutability triggers block UPDATE/DELETE on finalized batch and lines!
        assertThatThrownBy(() -> jdbc.sql("UPDATE dbo.sped_medicaid_claim_batches SET status = N'draft' WHERE id = ?")
                        .param(finalized.id()).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("immutable");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dbo.sped_medicaid_claim_batches WHERE id = ?")
                        .param(finalized.id()).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("fk_smcl_batch");
        assertThatThrownBy(() -> jdbc.sql("UPDATE dbo.sped_medicaid_claim_lines SET service_units = 9.00 WHERE batch_id = ?")
                        .param(finalized.id()).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("immutable");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dbo.sped_medicaid_claim_lines WHERE batch_id = ?")
                        .param(finalized.id()).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("immutable");

        // Duplicate-claim rejection for already-claimed session!
        assertThatThrownBy(() -> medicaidService.createDraftBatch(ds, directorId, new CreateMedicaidBatchCommand(
                yearId, "MI-SBS-2026-DUP", "csv_837p", TODAY.minusDays(10), TODAY, List.of(otSession.id()))))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("already been claimed");

        // 8. Local zero-egress 837P CSV and JSON export with exact SHA-256 verification!
        MedicaidExportPayload csvExport = medicaidService.exportBatchPayload(ds, directorId, finalized.id(), "csv_837p");
        assertThat(csvExport.sha256Hex()).isEqualTo(finalized.payloadSha256Hex());
        String csvText = new String(csvExport.bytes(), StandardCharsets.UTF_8);
        assertThat(csvText)
                .contains("batch_code,district_isd_code,billing_provider_npi")
                .contains("MI-SBS-2026-001")
                .contains("MI-BEN-900100")
                .contains("97530")
                .contains("2.00")
                .contains(SUPERVISED_OT_NPI)
                .contains(",03\n");

        MedicaidExportPayload jsonExport = medicaidService.exportBatchPayload(ds, directorId, finalized.id(), "json_837p");
        assertThat(jsonExport.sha256Hex()).hasSize(64);
        String jsonText = new String(jsonExport.bytes(), StandardCharsets.UTF_8);
        assertThat(jsonText)
                .contains("\"schemaVersion\":\"mi-sbs-837p-v1\"")
                .contains("\"placeOfService\":\"03\"")
                .contains("\"totalUnits\":\"4.00\"")
                .contains("\"cptHcpcsCode\":\"97530\"");
    }

    @Test
    void goalProgressBatchPublishPdfAndPortalGuardianViewedAt() {
        long planA = findOrCreateActiveIep(studentA, "SLD");
        long goalId = planService.addGoalWithDetails(ds, caseManagerId, studentA, new AddExtendedGoalCommand(
                planA, (short) 1, "Reading Comprehension",
                "Student will identify main idea and two supporting details in 4 of 5 trials.",
                "Currently 2 of 5 trials", "80% accuracy across 5 probes", "In progress",
                TODAY.plusMonths(8), null, "RI.8.2", "Biweekly comprehension probes",
                "quarterly", "Case Manager", 1));
        planService.addGoalBenchmark(ds, caseManagerId, studentA, planA, goalId,
                new AddPlanGoalBenchmarkCommand(1, "Identify main idea in 3 of 5 trials", "60%",
                        TODAY.plusMonths(3), "met"));

        GoalProgressReport saved = goalProgressService.saveProgressReport(ds, caseManagerId,
                new SaveGoalProgressReportCommand(
                        planA, gradingPeriodId, "ready",
                        List.of(new GoalProgressEntryInput(
                                goalId, "sufficient_progress", new BigDecimal("78.50"), "percent accuracy",
                                "Demonstrated steady growth across four biweekly comprehension probes."))));
        assertThat(saved.status()).isEqualTo("ready");
        assertThat(saved.publishedToPortal()).isFalse();
        assertThat(saved.entries()).hasSize(1);
        assertThat(saved.entries().get(0).probeScoreValue()).isEqualByComparingTo("78.50");

        // Before publishing, guardian sees zero published progress reports in portal
        assertThat(spedPortalService.listPublishedProgressReports(ds, guardianUserId, studentA))
                .noneMatch(r -> r.reportId() == saved.id());

        // Batch publish to portal -> renders flat PDF & computes 64-char pdf_sha256_hex
        BatchPublishProgressResult publishResult = goalProgressService.batchPublishToPortal(
                ds, DISTRICT_NAME, caseManagerId, schoolA, gradingPeriodId);
        assertThat(publishResult.publishedCount()).isGreaterThanOrEqualTo(1);
        assertThat(publishResult.publishedReportIds()).contains(saved.id());

        GoalProgressReport published = goalProgressService.getProgressReport(ds, caseManagerId, saved.id());
        assertThat(published.isPublished()).isTrue();
        assertThat(published.publishedToPortal()).isTrue();
        assertThat(published.pdfSha256Hex()).hasSize(64);
        assertThat(published.guardianViewedAt()).isNull();

        // Published report cannot be overwritten
        assertThatThrownBy(() -> goalProgressService.saveProgressReport(ds, caseManagerId,
                new SaveGoalProgressReportCommand(
                        planA, gradingPeriodId, "draft",
                        List.of(new GoalProgressEntryInput(goalId, "mastered", null, null, "Attempted edit")))))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("published");

        // Guardian sees published progress report in portal; no_contact guardian is DENIED!
        List<PublishedProgressReportSummary> portalReports =
                spedPortalService.listPublishedProgressReports(ds, guardianUserId, studentA);
        assertThat(portalReports).anySatisfy(r -> {
            assertThat(r.reportId()).isEqualTo(saved.id());
            assertThat(r.gradingPeriodCode()).isEqualTo("Q1");
            assertThat(r.pdfSha256Hex()).isEqualTo(published.pdfSha256Hex());
        });
        assertThatThrownBy(() -> spedPortalService.listPublishedProgressReports(ds, noContactGuardianUserId, studentA))
                .isInstanceOf(SpedAccessDeniedException.class);

        // Guardian downloads PDF -> real %PDF- bytes AND guardian_viewed_at recorded!
        byte[] pdfBytes = spedPortalService.downloadPublishedProgressReportPdf(
                ds, DISTRICT_NAME, guardianUserId, studentA, saved.id());
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(pdfBytes.length).isGreaterThan(1000);

        GoalProgressReport afterView = goalProgressService.getProgressReport(ds, caseManagerId, saved.id());
        assertThat(afterView.guardianViewedAt()).isNotNull();
    }

    @Test
    void teacherAccommodationReceiptsAuditMatrixRevisionInvalidationAndPhase2ZeroPiiTodos() {
        long planA = findOrCreateActiveIep(studentA, "SLD");
        long planB = findOrCreateActiveIep(studentB, "OHI");

        // Add initial accommodations to planA and planB
        planService.addAccommodation(ds, caseManagerId, studentA,
                new SupportPlanService.AddPlanAccommodationCommand(
                        planA, "testing", "Extended time (1.5x) on unit exams", true, 1));
        planService.addAccommodation(ds, caseManagerId, studentB,
                new SupportPlanService.AddPlanAccommodationCommand(
                        planB, "instructional", "Preferential seating near front", true, 1));

        String initialSha = receiptService.computePlanRevisionSha256(ds, planA);
        assertThat(initialSha).hasSize(64);

        // 1. Teacher queue shows ONLY studentA (on teacher's active roster), NEVER studentB!
        List<TeacherAccommodationQueueItem> queueBefore =
                receiptService.listMyStudentsAccommodationsQueue(ds, teacherId, yearId);
        assertThat(queueBefore).extracting(TeacherAccommodationQueueItem::studentId)
                .containsExactly(studentA)
                .doesNotContain(studentB);
        assertThat(queueBefore.get(0).acknowledged()).isFalse();
        assertThat(queueBefore.get(0).currentRevisionSha256()).isEqualTo(initialSha);

        // Zero-PII Phase 2 To-Do fires for teacherId (unacknowledged accommodations) BEFORE acknowledgment!
        TodoResult teacherTodosBefore = todoEngine.compute(ds, tenant, teacherId, false);
        assertThat(teacherTodosBefore.items())
                .anySatisfy(item -> {
                    assertThat(item.ruleId()).isEqualTo(SpecialProgramsTodoProvider.RULE_PROGRESS_AND_RECEIPTS);
                    assertThat(item.href()).isEqualTo("/sped/accommodations/my-receipts");
                    String combined = item.key() + " " + item.title() + " " + item.description() + " " + item.href();
                    assertThat(combined)
                            .doesNotContainIgnoringCase("SecretLastAlpha")
                            .doesNotContainIgnoringCase("Avery")
                            .doesNotContainIgnoringCase("SLD");
                });

        // 2. Teacher clicks 1-click acknowledge (idempotent on repeated click!)
        AccommodationReceiptRecord firstAck = receiptService.acknowledgePlanAccommodations(ds, teacherId, planA, sectionA);
        AccommodationReceiptRecord secondAck = receiptService.acknowledgePlanAccommodations(ds, teacherId, planA, sectionA);
        assertThat(secondAck.id()).isEqualTo(firstAck.id());
        assertThat(firstAck.planRevisionSha256()).isEqualTo(initialSha);

        // Teacher cannot acknowledge studentB (not on teacher's roster)
        assertThatThrownBy(() -> receiptService.acknowledgePlanAccommodations(ds, teacherId, planB, null))
                .isInstanceOf(SpedAccessDeniedException.class);

        // Queue now shows acknowledged = true and audit matrix shows 100.00% for planA!
        List<TeacherAccommodationQueueItem> queueAfterAck =
                receiptService.listMyStudentsAccommodationsQueue(ds, teacherId, yearId);
        assertThat(queueAfterAck).singleElement().satisfies(item -> {
            assertThat(item.acknowledged()).isTrue();
            assertThat(item.acknowledgedAt()).isNotNull();
        });

        AccommodationReceiptAuditMatrix matrixAfterAck =
                receiptService.loadComplianceAuditMatrix(ds, caseManagerId, schoolA, yearId);
        assertThat(matrixAfterAck.plans()).filteredOn(p -> p.supportPlanId() == planA).singleElement()
                .satisfies(row -> {
                    assertThat(row.assignedTeacherCount()).isEqualTo(1);
                    assertThat(row.acknowledgedTeacherCount()).isEqualTo(1);
                    assertThat(row.compliancePct()).isEqualByComparingTo("100.00");
                });

        // 3. Adding a NEW accommodation invalidates the previous revision SHA-256!
        planService.addAccommodation(ds, caseManagerId, studentA,
                new SupportPlanService.AddPlanAccommodationCommand(
                        planA, "assistive_tech", "Audio read-aloud for informational texts", true, 2));
        String updatedSha = receiptService.computePlanRevisionSha256(ds, planA);
        assertThat(updatedSha).isNotEqualTo(initialSha);

        List<TeacherAccommodationQueueItem> queueAfterChange =
                receiptService.listMyStudentsAccommodationsQueue(ds, teacherId, yearId);
        assertThat(queueAfterChange).singleElement().satisfies(item -> {
            assertThat(item.currentRevisionSha256()).isEqualTo(updatedSha);
            assertThat(item.acknowledged()).isFalse();
        });

        AccommodationReceiptAuditMatrix matrixAfterChange =
                receiptService.loadComplianceAuditMatrix(ds, caseManagerId, schoolA, yearId);
        assertThat(matrixAfterChange.plans()).filteredOn(p -> p.supportPlanId() == planA).singleElement()
                .satisfies(row -> {
                    assertThat(row.acknowledgedTeacherCount()).isZero();
                    assertThat(row.compliancePct()).isEqualByComparingTo("0.00");
                });

        // 4. Seed a missed service session on planB + draft progress report on planB -> verify BOTH Phase 2
        // Smart Home To-Do rules fire for directorId with ZERO PII (no student names, SIS IDs, or disability codes)!
        long svcB = planService.addServiceLog(ds, directorId, studentB,
                new SupportPlanService.AddPlanServiceLogCommand(
                        planB, "Social Work", "SSW", new BigDecimal("45.00"), "week", "Counseling room"));
        serviceDeliveryService.logServiceSession(ds, directorId, new LogServiceSessionCommand(
                planB, svcB, TODAY.minusDays(1), LocalTime.of(10, 0), LocalTime.of(10, 20),
                "individual", "partial", "assembly", new BigDecimal("20.00"), false, new BigDecimal("25.00"),
                null, null, "Shortened session; makeup owed"));

        long goalB = planService.addGoalWithDetails(ds, caseManagerId, studentB, new AddExtendedGoalCommand(
                planB, (short) 1, "Self-Regulation", "Use coping strategy in 4 of 5 class sessions.",
                "Baseline 1 of 5", "80% across 5 sessions", "In progress", TODAY.plusMonths(6),
                null, null, "Daily log", "quarterly", "Case Manager", 1));
        goalProgressService.saveProgressReport(ds, caseManagerId, new SaveGoalProgressReportCommand(
                planB, gradingPeriodId, "draft",
                List.of(new GoalProgressEntryInput(goalB, "emerging_progress", null, null, "Draft narrative"))));

        TodoResult dirTodos = todoEngine.compute(ds, tenant, directorId, false);
        List<TodoItem> phase2Items = dirTodos.items().stream()
                .filter(i -> SpecialProgramsTodoProvider.RULE_SERVICE_VARIANCE.equals(i.ruleId())
                        || SpecialProgramsTodoProvider.RULE_PROGRESS_AND_RECEIPTS.equals(i.ruleId()))
                .toList();
        assertThat(phase2Items).extracting(TodoItem::ruleId)
                .contains(
                        SpecialProgramsTodoProvider.RULE_SERVICE_VARIANCE,
                        SpecialProgramsTodoProvider.RULE_PROGRESS_AND_RECEIPTS);
        for (TodoItem item : phase2Items) {
            String combined = item.key() + " " + item.title() + " " + item.description() + " " + item.href();
            assertThat(combined)
                    .doesNotContainIgnoringCase("SecretLastAlpha")
                    .doesNotContainIgnoringCase("SecretLastBeta")
                    .doesNotContainIgnoringCase("Avery")
                    .doesNotContainIgnoringCase("Devon")
                    .doesNotContainIgnoringCase("SP2-201")
                    .doesNotContainIgnoringCase("SP2-202")
                    .doesNotContainIgnoringCase("SLD")
                    .doesNotContainIgnoringCase("OHI");
        }
    }

    // ---- Seed helpers ----------------------------------------------------------------------------------

    private static long findOrCreateActiveIep(long studentId, String disabilityCode) {
        JdbcClient jdbc = JdbcClient.create(ds);
        return jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.support_plans
                        WHERE student_id = ? AND plan_type = N'iep' AND status = N'active'
                        ORDER BY id DESC
                        """)
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseGet(() -> planService.createPlan(ds, directorId,
                        new SupportPlanService.CreateSupportPlanCommand(
                                studentId, schoolA, "iep", "active",
                                TODAY.minusDays(30), TODAY.plusDays(300), TODAY.plusYears(2),
                                caseManagerId, disabilityCode, "GEN_ED_80_PLUS", null)));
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

    private static long createEnrolledStudent(
            JdbcClient jdbc, long schoolId, String sisId, String first, String last, LocalDate birthDate, String grade) {
        long sid = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status)
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'%s', '%s', N'%s', N'active')
                """.formatted(schoolId, sisId, sisId + "U", sisId + "U", first, last, birthDate, grade));
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (?, ?, ?, ?, 1, N'home', 1.00, ?, N'active')
                """).params(sid, schoolId, yearId, grade, Date.valueOf(TODAY.minusDays(80))).update();
        return sid;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
