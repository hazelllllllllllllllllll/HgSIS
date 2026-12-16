package org.hydrogen.domain.sped;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.AdvanceFlepMonitoringCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.CreateProgramEnrollmentCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.CreateStabilityCaseCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.DecryptedStabilityCase;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.ElDashboardSummary;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.GrantStabilityAccessCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.ProgramEnrollmentDashboard;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.RecordWidaScoresCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StabilityAccessGrant;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StabilityCaseSummary;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StabilityLiaisonDashboard;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StudentElProfile;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StudentProgramEnrollment;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.TitleIiiNoticeView;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.UpdateProgramEnrollmentCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.UpdateStabilityCaseCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.UpsertElProfileCommand;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server integration tests for Wave 13 Track S3-Domain (Special Programs Suite Phase 3):
 * <ul>
 *   <li>English Learners ({@code dbo.student_el_profiles}): Home Language Survey, exact {@link BigDecimal}
 *       WIDA ACCESS scores, 4-year FLEP monitoring progression, and multilingual Title III notices
 *       ({@code en}/{@code es}/{@code ar} RTL/{@code bn});</li>
 *   <li>Special Program Enrollments ({@code dbo.student_program_enrollments}): Gifted ALP, Title I,
 *       Section 31a At-Risk, and Migrant Education lifecycle;</li>
 *   <li>Tier-3B Sealed Liaison Compartment ({@code dbo.student_stability_cases},
 *       {@code dbo.student_stability_access_grants}): dedicated AES-256-GCM cipher with
 *       {@code district_slug|stability_case:{id}|student:{studentId}} AAD, strict fail-closed rejection of
 *       {@code district_admin}, {@code school_admin}, {@code special_programs_director}, Tier-3A
 *       {@code sped.restricted}, {@code health.clinical_notes}, {@code counseling.confidential_notes},
 *       {@code teacher}, and {@code registrar}, bidirectional isolation from Tier-3A
 *       {@code plan_clinical_notes}, explicit time-limited grants + immediate revocation, cross-student AAD
 *       tamper failure ({@link EnvelopeCryptoException}), and SHA-256-only {@code dbo.record_changes}.</li>
 * </ul>
 */
class SpecialProgramsPhase3ServiceTest {

    private static final String DISTRICT_SLUG = "cedarbrook-sped-p3";
    private static final String DISTRICT_NAME = "Cedarbrook Public Schools";
    private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

    private static String dbName;
    private static DriverManagerDataSource ds;

    private static long districtId;
    private static long schoolA;
    private static long schoolB;
    private static long yearId;

    private static long districtAdminId;
    private static long schoolAdminId;
    private static long specialProgramsDirectorId;
    private static long spedDirectorId;
    private static long stabilityLiaisonId;
    private static long schoolNurseId;
    private static long counselorId;
    private static long teacherId;
    private static long registrarId;

    private static long studentEl;
    private static long studentPrograms;
    private static long studentMv;
    private static long studentFc;

    private static SpedAccessService spedAccessService;
    private static SpedDistrictSettingsService settingsService;
    private static SupportPlanService supportPlanService;
    private static ClinicalNoteService clinicalNoteService;
    private static StabilityAccessService stabilityAccessService;
    private static StabilityLiaisonService stabilityLiaisonService;
    private static SpecialProgramsMultiService multiService;
    private static DistrictEnvelopeCipher clinicalCipher;
    private static DistrictEnvelopeCipher stabilityCipher;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_phase3");
        String url = SharedSqlServer.jdbcUrl(dbName);
        ds = new DriverManagerDataSource(url, SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                DISTRICT_SLUG, DISTRICT_NAME, Set.of("cedarbrook.test"),
                url, null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        districtId = insert(jdbc,
                "INSERT INTO dbo.districts (slug, name) VALUES (N'cedarbrook-sped-p3', N'Cedarbrook Public Schools')");
        schoolA = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Cedarbrook High', N'05001')");
        schoolB = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Cedarbrook Elementary', N'05002')");
        yearId = insert(jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                        + TODAY.minusDays(90) + "', '" + TODAY.plusDays(180) + "', 1)");

        districtAdminId = createUserWithRole(jdbc, "dadmin@cedarbrook.test", "Alex DistrictAdmin", "district_admin", null);
        schoolAdminId = createUserWithRole(jdbc, "sadmin@cedarbrook.test", "Casey SchoolAdmin", "school_admin", schoolA);
        specialProgramsDirectorId = createUserWithRole(
                jdbc, "spdir@cedarbrook.test", "Jordan SpecialProgramsDir", "special_programs_director", null);
        spedDirectorId = createUserWithRole(jdbc, "speddir@cedarbrook.test", "Morgan SpedDirector", "sped_director", null);
        stabilityLiaisonId = createUserWithRole(
                jdbc, "liaison@cedarbrook.test", "Taylor StabilityLiaison", "student_stability_liaison", null);
        schoolNurseId = createUserWithRole(jdbc, "nurse@cedarbrook.test", "Robin Nurse", "school_nurse", schoolA);
        counselorId = createUserWithRole(jdbc, "counselor@cedarbrook.test", "Jamie Counselor", "counselor", schoolA);
        teacherId = createUserWithRole(jdbc, "teacher@cedarbrook.test", "Riley Teacher", "teacher", schoolA);
        registrarId = createUserWithRole(jdbc, "registrar@cedarbrook.test", "Quinn Registrar", "registrar", schoolA);

        studentEl = createEnrolledStudent(jdbc, schoolA, "SP3-101", "Nadia", "Hassan", TODAY.minusYears(12), "07");
        studentPrograms = createEnrolledStudent(jdbc, schoolA, "SP3-102", "Owen", "Chen", TODAY.minusYears(14), "09");
        studentMv = createEnrolledStudent(jdbc, schoolA, "SP3-103", "Maya", "Rivera", TODAY.minusYears(11), "06");
        studentFc = createEnrolledStudent(jdbc, schoolB, "SP3-104", "Liam", "Brooks", TODAY.minusYears(10), "05");

        AppLockService appLockService = new AppLockService();
        spedAccessService = new SpedAccessService();
        settingsService = new SpedDistrictSettingsService(spedAccessService, MichiganSpecialProgramsPack.INSTANCE);
        supportPlanService = new SupportPlanService(spedAccessService, appLockService);

        // Two strictly independent AES-256-GCM ciphers with distinct KEKs.
        clinicalCipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        stabilityCipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v2")));

        clinicalNoteService = new ClinicalNoteService(spedAccessService, clinicalCipher);
        stabilityAccessService = new StabilityAccessService();
        stabilityLiaisonService = new StabilityLiaisonService(
                stabilityAccessService, settingsService, stabilityCipher, appLockService);
        multiService = new SpecialProgramsMultiService(settingsService, appLockService);
    }

    @AfterAll
    static void dropDatabase() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void elProfileWidaBigDecimalFlepFourYearProgressionAndMultilingualTitleIiiNotices() {
        // Unauthorized roles (teacher, stability liaison) cannot create or read EL profiles.
        UpsertElProfileCommand createCmd = new UpsertElProfileCommand(
                studentEl, schoolA, "ar", "ar", TODAY.minusDays(45),
                "active_el", TODAY.minusDays(40), null, null, null,
                2025, new BigDecimal("3.40"), new BigDecimal("3.80"),
                new BigDecimal("3.20"), new BigDecimal("3.30"), new BigDecimal("3.10"),
                "TITLE_III_ELD", false, TODAY.minusDays(30), null);

        assertThatThrownBy(() -> multiService.upsertElProfile(ds, teacherId, createCmd))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> multiService.upsertElProfile(ds, stabilityLiaisonId, createCmd))
                .isInstanceOf(SpedAccessDeniedException.class);

        // Create EL profile as special_programs_director (holds special_programs.el_manage).
        StudentElProfile created = multiService.upsertElProfile(ds, specialProgramsDirectorId, createCmd);
        assertThat(created.studentId()).isEqualTo(studentEl);
        assertThat(created.homeLanguageCode()).isEqualTo("ar");
        assertThat(created.elStatus()).isEqualTo("active_el");
        assertThat(created.widaCompositeScore()).isEqualByComparingTo("3.40");
        assertThat(created.parentWaivedElServices()).isFalse();

        // Out-of-range WIDA scores are rejected.
        assertThatThrownBy(() -> multiService.recordWidaScores(ds, specialProgramsDirectorId, studentEl,
                new RecordWidaScoresCommand(
                        2026, new BigDecimal("6.50"), new BigDecimal("5.00"),
                        new BigDecimal("5.00"), new BigDecimal("5.00"), new BigDecimal("5.00"), null)))
                .isInstanceOf(SpedValidationException.class);

        // Record WIDA ACCESS BigDecimal composite & domain scores.
        StudentElProfile scored = multiService.recordWidaScores(ds, specialProgramsDirectorId, studentEl,
                new RecordWidaScoresCommand(
                        2026,
                        new BigDecimal("4.85"),
                        new BigDecimal("5.10"),
                        new BigDecimal("4.60"),
                        new BigDecimal("4.90"),
                        new BigDecimal("4.75"),
                        TODAY));
        assertThat(scored.latestWidaYear()).isEqualTo(2026);
        assertThat(scored.widaCompositeScore()).isEqualByComparingTo("4.85");
        assertThat(scored.widaListeningScore()).isEqualByComparingTo("5.10");
        assertThat(scored.widaSpeakingScore()).isEqualByComparingTo("4.60");
        assertThat(scored.widaReadingScore()).isEqualByComparingTo("4.90");
        assertThat(scored.widaWritingScore()).isEqualByComparingTo("4.75");
        assertThat(scored.lastTitleIiiNoticeOn()).isEqualTo(TODAY);

        // Multilingual Title III Notice Views: en, es, ar (RTL = true), bn.
        TitleIiiNoticeView enNotice = multiService.buildTitleIiiNoticeView(
                ds, DISTRICT_NAME, specialProgramsDirectorId, studentEl, "en");
        TitleIiiNoticeView esNotice = multiService.buildTitleIiiNoticeView(
                ds, DISTRICT_NAME, specialProgramsDirectorId, studentEl, "es");
        TitleIiiNoticeView arNotice = multiService.buildTitleIiiNoticeView(
                ds, DISTRICT_NAME, specialProgramsDirectorId, studentEl, "ar");
        TitleIiiNoticeView bnNotice = multiService.buildTitleIiiNoticeView(
                ds, DISTRICT_NAME, specialProgramsDirectorId, studentEl, "bn");

        assertThat(enNotice.languageCode()).isEqualTo("en");
        assertThat(enNotice.rtl()).isFalse();
        assertThat(enNotice.noticeHeading()).contains("Title III");
        assertThat(enNotice.assessmentSummary()).contains("4.85");

        assertThat(esNotice.languageCode()).isEqualTo("es");
        assertThat(esNotice.rtl()).isFalse();
        assertThat(esNotice.noticeHeading()).contains("Título III");
        assertThat(esNotice.assessmentSummary()).contains("4.85");

        assertThat(arNotice.languageCode()).isEqualTo("ar");
        assertThat(arNotice.rtl()).isTrue();
        assertThat(arNotice.noticeHeading()).contains("إشعار");
        assertThat(arNotice.assessmentSummary()).contains("4.85");

        assertThat(bnNotice.languageCode()).isEqualTo("bn");
        assertThat(bnNotice.rtl()).isFalse();
        assertThat(bnNotice.noticeHeading()).contains("অভিভাবক");
        assertThat(bnNotice.assessmentSummary()).contains("4.85");

        // 4-Year FLEP Monitoring progression: active_el -> Year 1 -> Year 2 -> Year 3 -> Year 4 -> exited_monitored.
        LocalDate exitDate = TODAY;
        StudentElProfile flep1 = multiService.advanceFlepMonitoring(
                ds, specialProgramsDirectorId, studentEl, new AdvanceFlepMonitoringCommand(exitDate, null, null));
        assertThat(flep1.elStatus()).isEqualTo("flep_monitoring");
        assertThat(flep1.flepMonitoringYear()).isEqualTo(1);
        assertThat(flep1.exitDate()).isEqualTo(exitDate);
        assertThat(flep1.flepMonitoringEndsOn()).isEqualTo(exitDate.plusYears(4));

        StudentElProfile flep2 = multiService.advanceFlepMonitoring(ds, specialProgramsDirectorId, studentEl, null);
        assertThat(flep2.elStatus()).isEqualTo("flep_monitoring");
        assertThat(flep2.flepMonitoringYear()).isEqualTo(2);

        StudentElProfile flep3 = multiService.advanceFlepMonitoring(ds, specialProgramsDirectorId, studentEl, null);
        assertThat(flep3.elStatus()).isEqualTo("flep_monitoring");
        assertThat(flep3.flepMonitoringYear()).isEqualTo(3);

        StudentElProfile flep4 = multiService.advanceFlepMonitoring(ds, specialProgramsDirectorId, studentEl, null);
        assertThat(flep4.elStatus()).isEqualTo("flep_monitoring");
        assertThat(flep4.flepMonitoringYear()).isEqualTo(4);

        StudentElProfile completed = multiService.advanceFlepMonitoring(ds, specialProgramsDirectorId, studentEl, null);
        assertThat(completed.elStatus()).isEqualTo("exited_monitored");
        assertThat(completed.flepMonitoringYear()).isNull();

        ElDashboardSummary dashboard = multiService.getElDashboard(ds, specialProgramsDirectorId, schoolA, null);
        assertThat(dashboard.totalProfiles()).isGreaterThanOrEqualTo(1);
        assertThat(dashboard.exitedMonitoredCount()).isGreaterThanOrEqualTo(1);

        // Longitudinal WIDA history retained and FLEP M1-M4 review recorded.
        List<SpecialProgramsMultiService.WidaHistoryEntry> history =
                multiService.listWidaHistory(ds, specialProgramsDirectorId, studentEl);
        assertThat(history).hasSize(1);
        assertThat(history.getFirst().assessmentKind()).isEqualTo("wida_access");
        assertThat(history.getFirst().compositeScore()).isEqualByComparingTo("4.85");

        SpecialProgramsMultiService.FlepMonitoringReview review = multiService.recordFlepMonitoringReview(
                ds, specialProgramsDirectorId, studentEl,
                new SpecialProgramsMultiService.RecordFlepReviewCommand(1, TODAY, "on_track", "Meeting grade-level benchmarks"));
        assertThat(review.monitoringYear()).isEqualTo(1);
        assertThat(review.academicStatus()).isEqualTo("on_track");
    }

    @Test
    void giftedAlpTitleIAndSection31aProgramEnrollmentLifecycle() {
        // Unauthorized users cannot enroll students in Gifted ALP / Title I.
        CreateProgramEnrollmentCommand giftedCmd = new CreateProgramEnrollmentCommand(
                studentPrograms, schoolA, yearId, "gifted_alp", "active",
                TODAY.minusDays(20), "Mathematics Acceleration", null, specialProgramsDirectorId,
                "{\"tier\":\"grade_acceleration\",\"plan\":\"ALP-Math\"}");
        assertThatThrownBy(() -> multiService.enrollStudentInProgram(ds, teacherId, giftedCmd))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> multiService.enrollStudentInProgram(ds, stabilityLiaisonId, giftedCmd))
                .isInstanceOf(SpedAccessDeniedException.class);

        // Enroll in Gifted ALP, Title I Targeted, and Section 31a At-Risk.
        StudentProgramEnrollment gifted = multiService.enrollStudentInProgram(ds, specialProgramsDirectorId, giftedCmd);
        assertThat(gifted.programCode()).isEqualTo("gifted_alp");
        assertThat(gifted.status()).isEqualTo("active");
        assertThat(gifted.areaOrFocus()).isEqualTo("Mathematics Acceleration");

        StudentProgramEnrollment titleI = multiService.enrollStudentInProgram(ds, schoolAdminId,
                new CreateProgramEnrollmentCommand(
                        studentPrograms, schoolA, yearId, "title_i_targeted", "active",
                        TODAY.minusDays(15), "Reading Intervention", null, counselorId,
                        "{\"minutesPerWeek\":120}"));
        assertThat(titleI.programCode()).isEqualTo("title_i_targeted");

        StudentProgramEnrollment sec31a = multiService.enrollStudentInProgram(ds, specialProgramsDirectorId,
                new CreateProgramEnrollmentCommand(
                        studentPrograms, schoolA, yearId, "section_31a", "active",
                        TODAY.minusDays(10), "Algebra Readiness Lab", null, null, "{}"));
        assertThat(sec31a.programCode()).isEqualTo("section_31a");

        // Update status to monitoring.
        StudentProgramEnrollment monitoring = multiService.updateProgramEnrollment(
                ds, specialProgramsDirectorId, gifted.id(),
                new UpdateProgramEnrollmentCommand(
                        "monitoring", null, "Mathematics & STEM Seminar", null, null,
                        "{\"tier\":\"stem_seminar\"}"));
        assertThat(monitoring.status()).isEqualTo("monitoring");
        assertThat(monitoring.areaOrFocus()).isEqualTo("Mathematics & STEM Seminar");

        // Exit date preceding identified_on is rejected.
        assertThatThrownBy(() -> multiService.exitProgramEnrollment(
                ds, specialProgramsDirectorId, titleI.id(), TODAY.minusDays(60), null))
                .isInstanceOf(SpedValidationException.class);

        // Clean exit.
        StudentProgramEnrollment exitedTitleI = multiService.exitProgramEnrollment(
                ds, schoolAdminId, titleI.id(), TODAY, "{\"exitReason\":\"met_grade_level_benchmark\"}");
        assertThat(exitedTitleI.status()).isEqualTo("exited");
        assertThat(exitedTitleI.exitedOn()).isEqualTo(TODAY);

        ProgramEnrollmentDashboard dashboard = multiService.getProgramDashboard(
                ds, specialProgramsDirectorId, yearId, schoolA, null, null);
        assertThat(dashboard.totalEnrollments()).isEqualTo(3);
        assertThat(dashboard.giftedAlpCount()).isEqualTo(1);
        assertThat(dashboard.titleICount()).isEqualTo(1);
        assertThat(dashboard.section31aCount()).isEqualTo(1);
        assertThat(dashboard.activeCount()).isEqualTo(1);
        assertThat(dashboard.monitoringCount()).isEqualTo(1);
        assertThat(dashboard.exitedCount()).isEqualTo(1);
    }

    @Test
    void tier3bSealedLiaisonIsolationEncryptionGrantsAadTamperAndAuditHygiene() {
        String mvSecretNarrative = "SEALED_MV_SHELTER_LOCATION_ALPHA_8821_CONFIDENTIAL_CONTACT";
        String fcSecretNarrative = "SEALED_FOSTER_BEST_INTEREST_CASEWORKER_BETA_7743";
        String clinicalSecret = "TIER_3A_PSYCH_EVAL_NOTE_NEVER_FOR_STABILITY_LIAISON_5590";

        // 1. Create McKinney-Vento & Foster Care cases strictly as student_stability_liaison.
        StabilityCaseSummary mvCase = stabilityLiaisonService.createCase(
                ds, DISTRICT_SLUG, stabilityLiaisonId,
                new CreateStabilityCaseCommand(
                        studentMv, yearId, "mckinney_vento", TODAY.minusDays(14),
                        "shelter_transitional", true, schoolA, TODAY.minusDays(12),
                        null, stabilityLiaisonId, mvSecretNarrative));
        assertThat(mvCase.programType()).isEqualTo("mckinney_vento");
        assertThat(mvCase.status()).isEqualTo("active");
        assertThat(mvCase.unaccompaniedYouth()).isTrue();
        assertThat(mvCase.hasEncryptedNotes()).isTrue();
        assertThat(mvCase.kekVersion()).isEqualTo("kek-v2");

        StabilityCaseSummary fcCase = stabilityLiaisonService.createCase(
                ds, DISTRICT_SLUG, stabilityLiaisonId,
                new CreateStabilityCaseCommand(
                        studentFc, yearId, "foster_care", TODAY.minusDays(10),
                        "foster_home", false, schoolB, TODAY.minusDays(9),
                        null, stabilityLiaisonId, fcSecretNarrative));
        assertThat(fcCase.programType()).isEqualTo("foster_care");
        assertThat(fcCase.hasEncryptedNotes()).isTrue();

        // Liaison decrypts both cases accurately.
        DecryptedStabilityCase mvDecrypted = stabilityLiaisonService.decryptCase(
                ds, DISTRICT_SLUG, stabilityLiaisonId, mvCase.id());
        assertThat(mvDecrypted.decryptedNotes()).isEqualTo(mvSecretNarrative);

        DecryptedStabilityCase fcDecrypted = stabilityLiaisonService.decryptCase(
                ds, DISTRICT_SLUG, stabilityLiaisonId, fcCase.id());
        assertThat(fcDecrypted.decryptedNotes()).isEqualTo(fcSecretNarrative);

        StabilityLiaisonDashboard liaisonDash = stabilityLiaisonService.getDashboard(ds, stabilityLiaisonId, yearId);
        assertThat(liaisonDash.activeCases()).isEqualTo(2);
        assertThat(liaisonDash.mckinneyVentoActiveCount()).isEqualTo(1);
        assertThat(liaisonDash.fosterCareActiveCount()).isEqualTo(1);
        assertThat(liaisonDash.unaccompaniedYouthCount()).isEqualTo(1);

        // 2. Strict Tier-3B fail-closed rejection of ALL non-liaison roles!
        List<Long> unauthorizedRoles = List.of(
                districtAdminId,
                schoolAdminId,
                specialProgramsDirectorId, // holds sped.restricted!
                spedDirectorId,            // holds sped.restricted!
                schoolNurseId,             // holds health.clinical_notes!
                counselorId,               // holds counseling.confidential_notes!
                teacherId,
                registrarId);

        for (long blockedUserId : unauthorizedRoles) {
            assertThat(stabilityAccessService.canViewStabilityDesk(ds, blockedUserId)).isFalse();
            assertThat(stabilityAccessService.evaluateCaseAccess(ds, blockedUserId, mvCase.id()).allowed()).isFalse();
            assertThatThrownBy(() -> stabilityLiaisonService.listCases(ds, blockedUserId, yearId, null, null))
                    .isInstanceOf(SpedAccessDeniedException.class);
            assertThatThrownBy(() -> stabilityLiaisonService.getDashboard(ds, blockedUserId, yearId))
                    .isInstanceOf(SpedAccessDeniedException.class);
            assertThatThrownBy(() -> stabilityLiaisonService.decryptCase(ds, DISTRICT_SLUG, blockedUserId, mvCase.id()))
                    .isInstanceOf(SpedAccessDeniedException.class);
            assertThatThrownBy(() -> stabilityLiaisonService.decryptCase(ds, DISTRICT_SLUG, blockedUserId, fcCase.id()))
                    .isInstanceOf(SpedAccessDeniedException.class);
        }

        // 3. Bidirectional isolation: student_stability_liaison CANNOT decrypt Tier-3A plan_clinical_notes!
        long iepPlanId = supportPlanService.createPlan(ds, spedDirectorId,
                new SupportPlanService.CreateSupportPlanCommand(
                        studentMv, schoolA, "iep", "active",
                        TODAY.minusDays(30), TODAY.plusDays(300), null,
                        spedDirectorId, "SLD", "LRE-80", null));
        clinicalNoteService.createNote(
                ds, DISTRICT_SLUG, spedDirectorId, studentMv, iepPlanId,
                "psych_eval", "Confidential Tier-3A Evaluation", clinicalSecret);

        assertThat(clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, spedDirectorId, studentMv, iepPlanId))
                .extracting(ClinicalNote::bodyPlaintext)
                .contains(clinicalSecret);
        assertThatThrownBy(() -> clinicalNoteService.listDecryptedNotes(
                ds, DISTRICT_SLUG, stabilityLiaisonId, studentMv, iepPlanId))
                .isInstanceOf(SpedAccessDeniedException.class);

        // 4. Explicit time-limited student_stability_access_grants unlocks ONE case only, and revocation blocks immediately.
        StabilityAccessGrant grant = stabilityLiaisonService.grantAccess(
                ds, stabilityLiaisonId, mvCase.id(),
                new GrantStabilityAccessCommand(counselorId, Instant.now().plusSeconds(3600)));
        assertThat(grant.active()).isTrue();
        assertThat(grant.userId()).isEqualTo(counselorId);

        // Counselor can now decrypt mvCase ONLY (never fcCase, never manage/grant).
        DecryptedStabilityCase grantedRead = stabilityLiaisonService.decryptCase(
                ds, DISTRICT_SLUG, counselorId, mvCase.id());
        assertThat(grantedRead.decryptedNotes()).isEqualTo(mvSecretNarrative);
        assertThat(stabilityLiaisonService.listCases(ds, counselorId, yearId, null, null))
                .extracting(StabilityCaseSummary::id)
                .containsExactly(mvCase.id());

        assertThatThrownBy(() -> stabilityLiaisonService.decryptCase(ds, DISTRICT_SLUG, counselorId, fcCase.id()))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> stabilityLiaisonService.grantAccess(
                ds, counselorId, mvCase.id(), new GrantStabilityAccessCommand(teacherId, null)))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> stabilityLiaisonService.closeCase(ds, counselorId, mvCase.id(), TODAY))
                .isInstanceOf(SpedAccessDeniedException.class);

        // Revocation immediately blocks counselor access.
        stabilityLiaisonService.revokeAccess(ds, stabilityLiaisonId, mvCase.id(), grant.id());
        assertThatThrownBy(() -> stabilityLiaisonService.decryptCase(ds, DISTRICT_SLUG, counselorId, mvCase.id()))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> stabilityLiaisonService.listCases(ds, counselorId, yearId, null, null))
                .isInstanceOf(SpedAccessDeniedException.class);

        // Expired grant also fails closed immediately.
        JdbcClient jdbc = JdbcClient.create(ds);
        jdbc.sql("""
                INSERT INTO dbo.student_stability_access_grants
                    (stability_case_id, user_id, granted_by_user_id, expires_at)
                VALUES (?, ?, ?, ?)
                """)
                .params(fcCase.id(), schoolAdminId, stabilityLiaisonId,
                        LocalDateTime.ofInstant(Instant.now().minusSeconds(60), ZoneOffset.UTC))
                .update();
        assertThatThrownBy(() -> stabilityLiaisonService.decryptCase(ds, DISTRICT_SLUG, schoolAdminId, fcCase.id()))
                .isInstanceOf(SpedAccessDeniedException.class);

        // 5. Raw SQL inspection: ZERO plaintext in student_stability_cases and ZERO raw plaintext/ciphertext in record_changes!
        String storedMvCiphertext = jdbc.sql("SELECT notes_ciphertext FROM dbo.student_stability_cases WHERE id = ?")
                .param(mvCase.id())
                .query(String.class)
                .single();
        assertThat(storedMvCiphertext)
                .doesNotContain(mvSecretNarrative)
                .doesNotContain("SEALED_MV_SHELTER")
                .contains("\"v\":2")
                .contains("wdek2:");

        List<String> auditRows = jdbc.sql("""
                SELECT CONCAT(column_name, '=', ISNULL(old_value, ''), '|', ISNULL(new_value, ''),
                              '|actor=', ISNULL(CAST(actor_user_id AS NVARCHAR(20)), ''))
                FROM dbo.record_changes
                WHERE table_name = N'student_stability_cases' AND record_id = ?
                """)
                .param(mvCase.id())
                .query(String.class)
                .list();
        assertThat(auditRows).isNotEmpty();
        for (String row : auditRows) {
            assertThat(row)
                    .doesNotContain(mvSecretNarrative)
                    .doesNotContain("SEALED_MV_SHELTER")
                    .doesNotContain("wdek2:")
                    .doesNotContain(storedMvCiphertext);
        }
        assertThat(auditRows).anySatisfy(row -> assertThat(row)
                .startsWith("notes_ciphertext_sha256=")
                .contains("|actor=" + stabilityLiaisonId));

        // 6. Cross-student / cross-case AAD tamper & wrong-KEK decryption MUST fail with EnvelopeCryptoException!
        String originalFcCiphertext = jdbc.sql("SELECT notes_ciphertext FROM dbo.student_stability_cases WHERE id = ?")
                .param(fcCase.id())
                .query(String.class)
                .single();
        try {
            // Transplant mvCase's ciphertext into fcCase (different case ID and different student ID).
            jdbc.sql("UPDATE dbo.student_stability_cases SET notes_ciphertext = ? WHERE id = ?")
                    .params(storedMvCiphertext, fcCase.id())
                    .update();
            assertThatThrownBy(() -> stabilityLiaisonService.decryptCase(
                    ds, DISTRICT_SLUG, stabilityLiaisonId, fcCase.id()))
                    .isInstanceOf(EnvelopeCryptoException.class);
        } finally {
            jdbc.sql("UPDATE dbo.student_stability_cases SET notes_ciphertext = ? WHERE id = ?")
                    .params(originalFcCiphertext, fcCase.id())
                    .update();
        }

        // Cross-district AAD tamper fails.
        assertThatThrownBy(() -> stabilityLiaisonService.decryptEnvelope(
                storedMvCiphertext, "other-district", "kek-v2",
                StabilityLiaisonService.caseAadContext("other-district", mvCase.id(), studentMv)))
                .isInstanceOf(EnvelopeCryptoException.class);

        // Wrong KEK (clinicalNoteService's cipher) cannot decrypt stability liaison ciphertext.
        assertThatThrownBy(() -> clinicalNoteService.decryptEnvelope(
                storedMvCiphertext, DISTRICT_SLUG, "kek-v2",
                StabilityLiaisonService.caseAadContext(DISTRICT_SLUG, mvCase.id(), studentMv)))
                .isInstanceOf(EnvelopeCryptoException.class);

        // 7. Update & close stability case cleanly.
        StabilityCaseSummary updated = stabilityLiaisonService.updateCase(
                ds, DISTRICT_SLUG, stabilityLiaisonId, mvCase.id(),
                new UpdateStabilityCaseCommand(
                        "active", null, "doubled_up", true, schoolA, TODAY, null, null,
                        "UPDATED_SEALED_STABILITY_FOLLOWUP_NOTE"));
        assertThat(updated.nighttimeResidenceCode()).isEqualTo("doubled_up");
        assertThat(stabilityLiaisonService.decryptCase(ds, DISTRICT_SLUG, stabilityLiaisonId, mvCase.id())
                .decryptedNotes()).isEqualTo("UPDATED_SEALED_STABILITY_FOLLOWUP_NOTE");

        StabilityCaseSummary closed = stabilityLiaisonService.closeCase(ds, stabilityLiaisonId, mvCase.id(), TODAY);
        assertThat(closed.status()).isEqualTo("ended");
        assertThat(closed.exitedOn()).isEqualTo(TODAY);
    }

    @Test
    void stabilityLiaisonCipherConfigIsStrictlyIndependentFromClinicalNotesAndAuthSecret(@TempDir Path dir)
            throws Exception {
        SpedDomainConfig config = new SpedDomainConfig();
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();

        String authSecret = Base64.getEncoder()
                .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
        String clinicalKek = Base64.getEncoder()
                .encodeToString("clinical-only-kek-material-32byt".getBytes(StandardCharsets.UTF_8));
        String stabilityKek = Base64.getEncoder()
                .encodeToString("stability-only-kek-material-32by".getBytes(StandardCharsets.UTF_8));

        // Fails fast when hydrogen.sped.stability-liaison.kek is missing, EVEN when clinical-notes.kek & auth secret are set!
        assertThatThrownBy(() -> config.stabilityLiaisonCipher(
                env(Map.of(
                        SpedDomainConfig.PROP_KEK, clinicalKek,
                        "hydrogen.auth.secret-key", authSecret)),
                beans.getBeanProvider(KeyRing.class)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(SpedDomainConfig.PROP_STABILITY_KEK);

        // Explicit stability KEK boots cleanly.
        DistrictEnvelopeCipher explicitCipher = config.stabilityLiaisonCipher(
                env(Map.of(SpedDomainConfig.PROP_STABILITY_KEK, stabilityKek)),
                beans.getBeanProvider(KeyRing.class));
        assertThat(explicitCipher).isNotNull();

        // Conformance profile uses an independent KEK distinct from clinical notes.
        DistrictEnvelopeCipher confClinical = config.spedClinicalNoteCipher(
                env(Map.of(), SpedDomainConfig.CONFORMANCE_PROFILE),
                beans.getBeanProvider(KeyRing.class));
        DistrictEnvelopeCipher confStability = config.stabilityLiaisonCipher(
                env(Map.of(), SpedDomainConfig.CONFORMANCE_PROFILE),
                beans.getBeanProvider(KeyRing.class));
        var stabilityDek = confStability.generateDek(DISTRICT_SLUG, StabilityLiaisonService.CRYPTO_PURPOSE);
        byte[] ct = confStability.encrypt(stabilityDek, "isolated-payload".getBytes(StandardCharsets.UTF_8), "aad-1");
        assertThatThrownBy(() -> confClinical.decrypt(stabilityDek, ct, "aad-1"))
                .isInstanceOf(EnvelopeCryptoException.class);

        // First-run setup mode boots with a locked/destroyed KEK.
        Path tokenFile = dir.resolve("setup-token.txt");
        DistrictEnvelopeCipher setupCipher = config.stabilityLiaisonCipher(
                env(Map.of(
                        "hydrogen.setup.enabled", "true",
                        "hydrogen.setup.token-file", tokenFile.toString())),
                beans.getBeanProvider(KeyRing.class));
        assertThatThrownBy(() -> setupCipher.generateDek(DISTRICT_SLUG, StabilityLiaisonService.CRYPTO_PURPOSE))
                .isInstanceOf(EnvelopeCryptoException.class)
                .hasMessageContaining("destroyed");

        // Once setup.lock exists, missing KEK fails fast.
        Files.createFile(dir.resolve("setup.lock"));
        assertThatThrownBy(() -> config.stabilityLiaisonCipher(
                env(Map.of(
                        "hydrogen.setup.enabled", "true",
                        "hydrogen.setup.token-file", tokenFile.toString())),
                beans.getBeanProvider(KeyRing.class)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(SpedDomainConfig.PROP_STABILITY_KEK);
    }

    private static StandardEnvironment env(Map<String, Object> props, String... profiles) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", props));
        if (profiles.length > 0) {
            environment.setActiveProfiles(profiles);
        }
        return environment;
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
            JdbcClient jdbc,
            long schoolId,
            String sisId,
            String firstName,
            String lastName,
            LocalDate birthDate,
            String gradeLevel) {
        long studentId = insert(jdbc,
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                        + schoolId + ", N'" + sisId + "', N'" + firstName + "', N'" + lastName
                        + "', '" + birthDate + "', N'" + gradeLevel + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (?, ?, ?, ?, 1, N'home', 1.00, ?, N'active')
                """)
                .params(studentId, schoolId, yearId, gradeLevel, java.sql.Date.valueOf(TODAY.minusDays(80)))
                .update();
        return studentId;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
