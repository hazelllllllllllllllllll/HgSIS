package org.hydrogen.domain.sped;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.IepPlanDocument;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddExtendedGoalCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddPlanGoalBenchmarkCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.PlanGoalBenchmark;
import org.hydrogen.domain.sped.SpecialProgramsModels.SupportPlanSections;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpdatePlanSectionsCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpsertTransitionPlanCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.AssignServiceProviderCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GoalProgressEntryInput;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.LogServiceSessionCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.SaveGoalProgressReportCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.RecordWidaScoresCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.UpsertElProfileCommand;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for the Split-Screen IEP / 504 Writing Studio domain layer:
 * <ul>
 *   <li>{@link SupportPlanService} in-meeting CRUD: {@code updatePlanMetadata}, {@code updateGoal}/{@code deactivateGoal}
 *       (preserving {@code dbo.sped_goal_progress_entries} FK integrity), {@code updateGoalBenchmark}/{@code deleteGoalBenchmark},
 *       {@code updateAccommodation}/{@code deactivateAccommodation}, {@code updateServiceLog}/{@code deactivateServiceLog}
 *       (preserving {@code dbo.sped_service_delivery_sessions} FK integrity), and {@code addTeamMember}/{@code updateTeamMember}/{@code removeTeamMember};</li>
 *   <li>Structured IDEA Special Factors ({@link SupportPlanService.SpecialFactorsPayload}) round-trip and legacy JSON preservation;</li>
 *   <li>{@code dbo.record_changes} audit trail attribution via {@code ActorContextConnection};</li>
 *   <li>{@link SpecialProgramsMultiService#getReadOnlyElSummaryForSped} ({@code FULL_PLAN} allowed without {@code special_programs.el_manage}, Tier 1 denied);</li>
 *   <li>{@link SupportPlanPdfService} expanded PDF packet parity with ZERO Tier 3 clinical note leakage when {@code includeClinicalNotes = false}.</li>
 * </ul>
 */
class SupportPlanStudioDomainTest {

    private static final String DISTRICT_SLUG = "huron-sped-studio";
    private static final String DISTRICT_NAME = "Huron Valley Public Schools";
    private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

    private static String dbName;
    private static DriverManagerDataSource ds;

    private static long districtId;
    private static long schoolId;
    private static long schoolYearId;
    private static long gradingPeriodId;

    private static long spedDirectorId;
    private static long spDirectorId;
    private static long caseManagerId;
    private static long secondCaseManagerId;
    private static long schoolAdminId;
    private static long slpProviderId;
    private static long teacherId;
    private static long registrarId;

    private static long studentIepId;
    private static long student504Id;
    private static long studentElId;

    private static SpedAccessService accessService;
    private static SpedDistrictSettingsService settingsService;
    private static SupportPlanService planService;
    private static ClinicalNoteService clinicalNoteService;
    private static SupportPlanPdfService pdfService;
    private static SpedGoalProgressService goalProgressService;
    private static SpedServiceDeliveryService serviceDeliveryService;
    private static SpecialProgramsMultiService multiService;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_studio_domain");
        String url = SharedSqlServer.jdbcUrl(dbName);
        ds = new DriverManagerDataSource(url, SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                DISTRICT_SLUG, DISTRICT_NAME, Set.of("huron-studio.test"),
                url, null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        districtId = insert(jdbc,
                "INSERT INTO dbo.districts (slug, name) VALUES (N'huron-sped-studio', N'Huron Valley Public Schools')");
        schoolId = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Lakeland High School', N'02145')");
        schoolYearId = insert(jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                        + TODAY.minusDays(90) + "', '" + TODAY.plusDays(180) + "', 1)");
        gradingPeriodId = insert(jdbc,
                "INSERT INTO dbo.grading_periods (school_year_id, school_id, code, name, starts_on, ends_on, status) "
                        + "VALUES (" + schoolYearId + ", " + schoolId + ", N'Q1', N'Quarter 1', '"
                        + TODAY.minusDays(45) + "', '" + TODAY.plusDays(15) + "', N'open')");

        spedDirectorId = createUserWithRole(jdbc, "speddir@huron.test", "Dana SpedDirector", "sped_director", null);
        spDirectorId = createUserWithRole(jdbc, "spdir@huron.test", "Morgan ProgramsDir", "special_programs_director", null);
        caseManagerId = createUserWithRole(jdbc, "cm1@huron.test", "Casey Manager", "case_manager", schoolId);
        secondCaseManagerId = createUserWithRole(jdbc, "cm2@huron.test", "Jordan SecondCM", "case_manager", schoolId);
        schoolAdminId = createUserWithRole(jdbc, "admin@huron.test", "Sam Principal", "school_admin", schoolId);
        slpProviderId = createUserWithRole(jdbc, "slp@huron.test", "Sasha SLP", "related_service_provider", schoolId);
        teacherId = createUserWithRole(jdbc, "teacher@huron.test", "Riley Teacher", "teacher", schoolId);
        registrarId = createUserWithRole(jdbc, "registrar@huron.test", "Quinn Registrar", "registrar", schoolId);

        studentIepId = createEnrolledStudent(jdbc, "STU-IEP-01", "Maya", "Hernandez", LocalDate.of(2010, 4, 18), "11");
        student504Id = createEnrolledStudent(jdbc, "STU-504-01", "Devon", "Brooks", LocalDate.of(2011, 7, 9), "10");
        studentElId = createEnrolledStudent(jdbc, "STU-EL-01", "Sofia", "Delgado", LocalDate.of(2012, 2, 14), "09");

        // Schedule teacherId for all three students so teacherId has Tier 1 ACCOMMODATIONS_ONLY access.
        long courseId = insert(jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolId + ", N'ENG11', N'English 11')");
        long sectionId = insert(jdbc,
                "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) VALUES ("
                        + schoolYearId + ", " + schoolId + ", " + courseId + ", N'01', 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', ?, 1)")
                .params(sectionId, teacherId, Date.valueOf(TODAY.minusDays(60)))
                .update();
        for (long sid : new long[] {studentIepId, student504Id, studentElId}) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                    .params(sid, sectionId, Date.valueOf(TODAY.minusDays(60)))
                    .update();
        }

        AppLockService appLockService = new AppLockService();
        PdfDocumentRenderer pdfRenderer = new PdfDocumentRenderer();
        accessService = new SpedAccessService();
        settingsService = new SpedDistrictSettingsService(accessService, MichiganSpecialProgramsPack.INSTANCE);
        planService = new SupportPlanService(accessService, appLockService);
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("studio-kek-v1")));
        clinicalNoteService = new ClinicalNoteService(accessService, cipher);
        pdfService = new SupportPlanPdfService(
                accessService, planService, clinicalNoteService, pdfRenderer, MichiganSpecialProgramsPack.INSTANCE);
        goalProgressService = new SpedGoalProgressService(accessService, pdfRenderer, appLockService);
        serviceDeliveryService = new SpedServiceDeliveryService(accessService, appLockService);
        multiService = new SpecialProgramsMultiService(settingsService, appLockService, accessService);
    }

    @AfterAll
    static void dropDatabase() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void studioCrudUpdatesMetadataGoalsBenchmarksAccommodationsServicesTeamAndPreservesFksWithAuditTrail() {
        JdbcClient jdbc = JdbcClient.create(ds);

        long planId = planService.createPlan(ds, spedDirectorId, new SupportPlanService.CreateSupportPlanCommand(
                studentIepId, schoolId, "iep", "draft",
                LocalDate.of(2026, 9, 15), LocalDate.of(2027, 9, 14), LocalDate.of(2029, 9, 14),
                caseManagerId, "SLD", "GEN_ED_80_PLUS", null));

        // 1. updatePlanMetadata — validates statutory bounds and Tier 1 denial, updates dates & case manager
        assertThatThrownBy(() -> planService.updatePlanMetadata(
                ds, teacherId, studentIepId, planId,
                new SupportPlanService.UpdatePlanMetadataCommand(
                        LocalDate.of(2026, 10, 1), LocalDate.of(2027, 10, 1), LocalDate.of(2029, 10, 1),
                        caseManagerId, LocalDate.of(2026, 10, 1), LocalDate.of(2025, 10, 1))))
                .isInstanceOf(SpedAccessDeniedException.class);

        assertThatThrownBy(() -> planService.updatePlanMetadata(
                ds, caseManagerId, studentIepId, planId,
                new SupportPlanService.UpdatePlanMetadataCommand(
                        LocalDate.of(2026, 10, 1), LocalDate.of(2028, 1, 1), LocalDate.of(2029, 10, 1),
                        caseManagerId, LocalDate.of(2026, 10, 1), null)))
                .isInstanceOf(SpedValidationException.class)
                .hasMessageContaining("annual_review_due_on");

        SupportPlan updatedMeta = planService.updatePlanMetadata(
                ds, spedDirectorId, studentIepId, planId,
                new SupportPlanService.UpdatePlanMetadataCommand(
                        LocalDate.of(2026, 10, 10),
                        LocalDate.of(2027, 10, 9),
                        LocalDate.of(2029, 10, 9),
                        secondCaseManagerId,
                        LocalDate.of(2026, 10, 8),
                        LocalDate.of(2024, 10, 8)));
        assertThat(updatedMeta.effectiveOn()).isEqualTo(LocalDate.of(2026, 10, 10));
        assertThat(updatedMeta.annualReviewDueOn()).isEqualTo(LocalDate.of(2027, 10, 9));
        assertThat(updatedMeta.reevalDueOn()).isEqualTo(LocalDate.of(2029, 10, 9));
        assertThat(updatedMeta.caseManagerUserId()).isEqualTo(secondCaseManagerId);
        // Re-assign back to caseManagerId so caseManagerId owns remaining writes
        planService.updatePlanMetadata(
                ds, spedDirectorId, studentIepId, planId,
                new SupportPlanService.UpdatePlanMetadataCommand(
                        LocalDate.of(2026, 10, 10),
                        LocalDate.of(2027, 10, 9),
                        LocalDate.of(2029, 10, 9),
                        caseManagerId,
                        LocalDate.of(2026, 10, 8),
                        LocalDate.of(2024, 10, 8)));
        assertAuditLogged(jdbc, "support_plans", planId, spedDirectorId);

        // 2. updateGoal & deactivateGoal — preserves FK integrity with dbo.sped_goal_progress_entries
        long goalId = planService.addGoalWithDetails(ds, caseManagerId, studentIepId, new AddExtendedGoalCommand(
                planId, (short) 1, "Reading",
                "Initial goal text", "60% baseline", "85% target", "in_progress",
                LocalDate.of(2027, 6, 1), null, "RI.11.1", "Biweekly probes",
                "each_grading_period", "Special Ed Teacher", 10));

        planService.updateGoal(ds, caseManagerId, studentIepId, planId, goalId,
                new SupportPlanService.UpdatePlanGoalCommand(
                        (short) 2, "Reading Comprehension",
                        "Revised annual goal: cite two textual references with 90% accuracy.",
                        "65% on grade-level passages", "90% across 4 probes", "on_track",
                        LocalDate.of(2027, 9, 1), "MI-ELA-RI.11-12.1", "Rubric & biweekly probes",
                        "quarterly", "Case Manager", 5));

        List<SupportPlanService.DetailedPlanGoal> detailedGoals =
                planService.listDetailedGoalsForPlan(ds, caseManagerId, studentIepId, planId);
        assertThat(detailedGoals).filteredOn(g -> g.id() == goalId).singleElement().satisfies(g -> {
            assertThat(g.goalNumber()).isEqualTo(2);
            assertThat(g.domain()).isEqualTo("Reading Comprehension");
            assertThat(g.goalText()).contains("cite two textual references");
            assertThat(g.progressStatus()).isEqualTo("on_track");
            assertThat(g.progressReportingSchedule()).isEqualTo("quarterly");
            assertThat(g.active()).isTrue();
        });

        // 3. updateGoalBenchmark & deleteGoalBenchmark
        PlanGoalBenchmark bench = planService.addGoalBenchmark(
                ds, caseManagerId, studentIepId, planId, goalId,
                new AddPlanGoalBenchmarkCommand(1, "Draft benchmark Q1", "75%", LocalDate.of(2027, 1, 15), "not_started"));
        PlanGoalBenchmark updatedBench = planService.updateGoalBenchmark(
                ds, caseManagerId, studentIepId, planId, goalId, bench.id(),
                new SupportPlanService.UpdatePlanGoalBenchmarkCommand(
                        2, "Updated benchmark Q2: cite one quote with inference", "82% across 3 probes",
                        LocalDate.of(2027, 3, 15), "in_progress"));
        assertThat(updatedBench.sequenceNumber()).isEqualTo(2);
        assertThat(updatedBench.benchmarkText()).contains("Updated benchmark Q2");
        assertThat(updatedBench.status()).isEqualTo("in_progress");

        planService.deleteGoalBenchmark(ds, caseManagerId, studentIepId, planId, goalId, bench.id());
        assertThat(planService.listGoalBenchmarks(ds, caseManagerId, studentIepId, planId, goalId))
                .noneMatch(b -> b.id() == bench.id());
        Boolean benchActiveInDb = jdbc.sql("SELECT active FROM dbo.plan_goal_benchmarks WHERE id = ?")
                .param(bench.id()).query(Boolean.class).single();
        assertThat(benchActiveInDb).isFalse();
        assertAuditLogged(jdbc, "plan_goal_benchmarks", bench.id(), caseManagerId);

        // Attach a real goal_progress_entries row referencing goalId, then soft-deactivate goalId!
        goalProgressService.saveProgressReport(ds, caseManagerId, new SaveGoalProgressReportCommand(
                planId, gradingPeriodId, "draft",
                List.of(new GoalProgressEntryInput(
                        goalId, "sufficient_progress", new BigDecimal("82.00"), "percent",
                        "Steady reading comprehension gains."))));
        planService.deactivateGoal(ds, caseManagerId, studentIepId, planId, goalId);

        Boolean goalActiveInDb = jdbc.sql("SELECT active FROM dbo.plan_goals WHERE id = ?")
                .param(goalId).query(Boolean.class).single();
        assertThat(goalActiveInDb).isFalse();
        Integer progressFkCount = jdbc.sql("SELECT COUNT(*) FROM dbo.sped_goal_progress_entries WHERE plan_goal_id = ?")
                .param(goalId).query(Integer.class).single();
        assertThat(progressFkCount).isEqualTo(1);
        assertAuditLogged(jdbc, "plan_goals", goalId, caseManagerId);

        // 4. updateAccommodation & deactivateAccommodation
        long accommId = planService.addAccommodation(ds, caseManagerId, studentIepId,
                new SupportPlanService.AddPlanAccommodationCommand(
                        planId, "instructional", "Preferential seating", false, 10));
        planService.updateAccommodation(ds, caseManagerId, studentIepId, planId, accommId,
                new SupportPlanService.UpdatePlanAccommodationCommand(
                        "testing", "Extended time (1.5x) on quizzes and state assessments", true, 5,
                        "all", "m_step", "MI-ET-150", false, "All timed assessments"));
        assertThat(planService.listDetailedAccommodationsForPlan(ds, caseManagerId, studentIepId, planId))
                .filteredOn(a -> a.id() == accommId)
                .singleElement()
                .satisfies(a -> {
                    assertThat(a.category()).isEqualTo("testing");
                    assertThat(a.appliesToHostSchools()).isTrue();
                    assertThat(a.accommodationScope()).isEqualTo("all");
                    assertThat(a.stateAssessmentProgram()).isEqualTo("m_step");
                    assertThat(a.stateAccommodationCode()).isEqualTo("MI-ET-150");
                });

        planService.deactivateAccommodation(ds, caseManagerId, studentIepId, planId, accommId);
        Boolean accommActive = jdbc.sql("SELECT active FROM dbo.plan_accommodations WHERE id = ?")
                .param(accommId).query(Boolean.class).single();
        assertThat(accommActive).isFalse();
        assertAuditLogged(jdbc, "plan_accommodations", accommId, caseManagerId);

        // 5. updateServiceLog & deactivateServiceLog — preserves FK integrity with dbo.sped_service_delivery_sessions
        long svcId = planService.addServiceLog(ds, caseManagerId, studentIepId,
                new SupportPlanService.AddPlanServiceLogCommand(
                        planId, "Speech Therapy", "SLP", new BigDecimal("30.00"), "week", "Pull-out"));
        planService.updateServiceLog(ds, caseManagerId, studentIepId, planId, svcId,
                new SupportPlanService.UpdatePlanServiceLogCommand(
                        "Speech-Language Therapy", "SLP", new BigDecimal("45.00"), "week", "Resource Room"));
        assertThat(planService.listServiceLogsForPlan(ds, caseManagerId, studentIepId, planId))
                .filteredOn(s -> s.id() == svcId)
                .singleElement()
                .satisfies(s -> {
                    assertThat(s.serviceType()).isEqualTo("Speech-Language Therapy");
                    assertThat(s.minutesPerPeriod()).isEqualByComparingTo("45.00");
                    assertThat(s.setting()).isEqualTo("Resource Room");
                });

        // Assign provider + log a real service_delivery_session referencing svcId, then soft-deactivate svcId!
        serviceDeliveryService.assignServiceProvider(ds, spedDirectorId, studentIepId,
                new AssignServiceProviderCommand(
                        planId, svcId, slpProviderId, "slp", "1245319599",
                        false, null, TODAY.minusDays(30), null));
        serviceDeliveryService.logServiceSession(ds, slpProviderId, new LogServiceSessionCommand(
                planId, svcId, TODAY.minusDays(2), LocalTime.of(10, 0), LocalTime.of(10, 30),
                "individual", "delivered", null, new BigDecimal("30.00"), false, BigDecimal.ZERO,
                "92507", "F80.9", "Articulation session delivered"));

        planService.deactivateServiceLog(ds, caseManagerId, studentIepId, planId, svcId);
        Boolean svcActive = jdbc.sql("SELECT active FROM dbo.plan_service_minutes WHERE id = ?")
                .param(svcId).query(Boolean.class).single();
        assertThat(svcActive).isFalse();
        Integer sessionFkCount = jdbc.sql(
                "SELECT COUNT(*) FROM dbo.sped_service_delivery_sessions WHERE plan_service_minutes_id = ?")
                .param(svcId).query(Integer.class).single();
        assertThat(sessionFkCount).isEqualTo(1);
        assertAuditLogged(jdbc, "plan_service_minutes", svcId, caseManagerId);

        // 6. addTeamMember, updateTeamMember, removeTeamMember + dbo.record_changes audit
        PlanTeamMember staffMember = planService.addTeamMember(ds, caseManagerId, studentIepId, planId,
                new SupportPlanService.AddPlanTeamMemberCommand(
                        caseManagerId, null, "Special Education Case Manager", LocalDate.of(2026, 10, 8),
                        "special_ed_teacher", "attended"));
        assertThat(staffMember.memberName()).isEqualTo("Casey Manager");

        PlanTeamMember parentMember = planService.addTeamMember(ds, caseManagerId, studentIepId, planId,
                new SupportPlanService.AddPlanTeamMemberCommand(
                        null, "Elena Hernandez", "Parent / Guardian", LocalDate.of(2026, 10, 8),
                        "parent_guardian", "attended"));
        assertThat(parentMember.memberName()).isEqualTo("Elena Hernandez");

        PlanTeamMember updatedParent = planService.updateTeamMember(ds, caseManagerId, studentIepId, planId, parentMember.id(),
                new SupportPlanService.UpdatePlanTeamMemberCommand(
                        null, "Elena M. Hernandez", "Parent / Legal Guardian", LocalDate.of(2026, 10, 9),
                        "parent_guardian", "attended"));
        assertThat(updatedParent.memberName()).isEqualTo("Elena M. Hernandez");
        assertThat(updatedParent.roleLabel()).isEqualTo("Parent / Legal Guardian");
        assertThat(updatedParent.attendedOn()).isEqualTo(LocalDate.of(2026, 10, 9));

        planService.removeTeamMember(ds, caseManagerId, studentIepId, planId, parentMember.id());
        assertThat(planService.listTeamMembersForPlan(ds, caseManagerId, studentIepId, planId))
                .extracting(PlanTeamMember::id)
                .contains(staffMember.id())
                .doesNotContain(parentMember.id());

        List<String> teamOps = jdbc.sql(
                "SELECT operation FROM dbo.record_changes WHERE table_name = N'plan_team_members' AND record_id = ? AND actor_user_id = ?")
                .params(parentMember.id(), caseManagerId)
                .query(String.class)
                .list();
        assertThat(teamOps).contains("INSERT", "UPDATE", "DELETE");
    }

    @Test
    void structuredIdeaSpecialFactorsRoundTripPreservesLegacyKeysAndPersistsThroughUpdatePlanSections() {
        // 1. Unit round-trip with legacy unknown keys & string-encoded legacy factor
        String legacyJson = "{\"behavior\":\"Check-in check-out active\",\"customLegacyFlag\":\"preserve-42\"}";
        SupportPlanService.SpecialFactorsPayload parsedLegacy = SupportPlanService.SpecialFactorsPayload.fromJson(legacyJson);
        assertThat(parsedLegacy.behavior()).isTrue();
        assertThat(parsedLegacy.behaviorNotes()).isEqualTo("Check-in check-out active");
        assertThat(parsedLegacy.extraFields()).containsEntry("customLegacyFlag", "preserve-42");

        SupportPlanService.SpecialFactorsPayload updated = new SupportPlanService.SpecialFactorsPayload(
                true, "FBA/BIP supports reviewed by IEP team",
                true, "Coordinate bilingual vocabulary scaffolds",
                false, "",
                true, "Expressive language visual organizer",
                false, "",
                true, "Chromebook text-to-speech and dictation")
                .mergePreservingLegacyFrom(legacyJson);

        String serialized = updated.toJson();
        assertThat(serialized).contains("customLegacyFlag").contains("preserve-42");

        SupportPlanService.SpecialFactorsPayload reparsed = SupportPlanService.SpecialFactorsPayload.fromJson(serialized);
        assertThat(reparsed.behavior()).isTrue();
        assertThat(reparsed.limitedEnglish()).isTrue();
        assertThat(reparsed.communication()).isTrue();
        assertThat(reparsed.assistiveTech()).isTrue();
        assertThat(reparsed.blindVisual()).isFalse();
        assertThat(reparsed.deafHardOfHearing()).isFalse();
        assertThat(reparsed.extraFields()).containsEntry("customLegacyFlag", "preserve-42");

        // Raw non-JSON text is also preserved gracefully without throwing
        SupportPlanService.SpecialFactorsPayload fromRawText =
                SupportPlanService.SpecialFactorsPayload.fromJson("Legacy free-text special factor note");
        assertThat(fromRawText.legacyRawText()).isEqualTo("Legacy free-text special factor note");
        assertThat(fromRawText.toJson()).contains("Legacy free-text special factor note");

        // 2. Database persistence round-trip via SupportPlanService.updatePlanSections
        long planId = planService.createPlan(ds, spedDirectorId, new SupportPlanService.CreateSupportPlanCommand(
                studentIepId, schoolId, "iep", "draft",
                LocalDate.of(2026, 10, 1), LocalDate.of(2027, 10, 1), LocalDate.of(2029, 10, 1),
                caseManagerId, "SLD", "GEN_ED_80_PLUS", null));

        SupportPlanSections saved = planService.updatePlanSections(ds, caseManagerId, studentIepId, planId,
                new UpdatePlanSectionsCommand(
                        schoolYearId, null, null, null,
                        "SLD", List.of("SLI"), "GEN_ED_80_PLUS", new BigDecimal("85.00"),
                        true, "Summer literacy regression documented", true,
                        "Academic PLAAFP detail", "Functional PLAAFP detail",
                        "Parent supports current plan", "Strong collaborative problem solver",
                        serialized, "[\"Audio textbooks\",\"Visual checklist\"]",
                        "standard_with_accomm", false, null, LocalDate.of(2026, 10, 1), null,
                        "RES-1", null, null, null));

        SupportPlanService.SpecialFactorsPayload reloaded =
                SupportPlanService.SpecialFactorsPayload.fromJson(saved.specialFactorsJson());
        assertThat(reloaded.behavior()).isTrue();
        assertThat(reloaded.assistiveTechNotes()).isEqualTo("Chromebook text-to-speech and dictation");
        assertThat(reloaded.extraFields()).containsEntry("customLegacyFlag", "preserve-42");
    }

    @Test
    void readOnlyElSummaryAllowsFullPlanSpedStaffWithoutElManageAndDeniesTier1Teachers() {
        // Seed active IEP assigned to caseManagerId so caseManagerId has FULL_PLAN access to studentElId
        planService.createPlan(ds, spedDirectorId, new SupportPlanService.CreateSupportPlanCommand(
                studentElId, schoolId, "iep", "active",
                LocalDate.of(2026, 9, 1), LocalDate.of(2027, 9, 1), LocalDate.of(2029, 9, 1),
                caseManagerId, "SLI", "GEN_ED_80_PLUS", null));

        // Seed EL profile + WIDA ACCESS score using special_programs_director (holds special_programs.el_manage)
        multiService.upsertElProfile(ds, spDirectorId, new UpsertElProfileCommand(
                studentElId, schoolId, "es", "es", TODAY.minusDays(40),
                "active_el", TODAY.minusDays(35), null, null, null,
                2026, new BigDecimal("3.70"), new BigDecimal("4.10"),
                new BigDecimal("3.40"), new BigDecimal("3.80"), new BigDecimal("3.50"),
                "ESL_PUSH_IN", false, TODAY.minusDays(20), null));
        multiService.recordWidaScores(ds, spDirectorId, studentElId, new RecordWidaScoresCommand(
                2026, new BigDecimal("3.85"), new BigDecimal("4.20"),
                new BigDecimal("3.50"), new BigDecimal("3.90"), new BigDecimal("3.70"), TODAY));

        // Case manager (FULL_PLAN, NO special_programs.el_manage!) CAN read the minimal EL summary
        Optional<SpecialProgramsMultiService.ReadOnlyElSummary> cmSummary =
                multiService.getReadOnlyElSummaryForSped(ds, caseManagerId, studentElId);
        assertThat(cmSummary).isPresent();
        assertThat(cmSummary.get().identifiedEl()).isTrue();
        assertThat(cmSummary.get().elStatus()).isEqualTo("active_el");
        assertThat(cmSummary.get().homeLanguage()).isEqualTo("es");
        assertThat(cmSummary.get().latestCompositeProficiency()).isEqualTo("3.85");

        // SpEd director (district-wide FULL_PLAN) CAN also read it
        assertThat(multiService.getReadOnlyElSummaryForSped(ds, spedDirectorId, studentElId)).isPresent();

        // Case manager STILL cannot write EL profiles (strictly read-only boundary!)
        assertThatThrownBy(() -> multiService.recordWidaScores(ds, caseManagerId, studentElId,
                new RecordWidaScoresCommand(2026, new BigDecimal("4.00"), null, null, null, null, null)))
                .isInstanceOf(SpedAccessDeniedException.class);

        // Tier 1 teacher (ACCOMMODATIONS_ONLY) and registrar (NONE) are DENIED
        assertThatThrownBy(() -> multiService.getReadOnlyElSummaryForSped(ds, teacherId, studentElId))
                .isInstanceOf(SpedAccessDeniedException.class);
        assertThatThrownBy(() -> multiService.getReadOnlyElSummaryForSped(ds, registrarId, studentElId))
                .isInstanceOf(SpedAccessDeniedException.class);
    }

    @Test
    void supportPlanPdfServiceRendersExpandedParityPacketWithZeroTier3ClinicalNoteLeakage() {
        long iepId = planService.createPlan(ds, spedDirectorId, new SupportPlanService.CreateSupportPlanCommand(
                studentIepId, schoolId, "iep", "draft",
                LocalDate.of(2026, 10, 15), LocalDate.of(2027, 10, 14), LocalDate.of(2029, 10, 14),
                caseManagerId, "SLD", "GEN_ED_80_PLUS", null));

        String factorsJson = new SupportPlanService.SpecialFactorsPayload(
                true, "FBA/BIP behavior strategies active",
                false, "",
                false, "",
                true, "Visual vocabulary supports",
                false, "",
                true, "Text-to-speech reader on Chromebook").toJson();

        planService.updatePlanSections(ds, caseManagerId, studentIepId, iepId,
                new UpdatePlanSectionsCommand(
                        schoolYearId, null, null, null,
                        "SLD", List.of("SLI"), "GEN_ED_80_PLUS", new BigDecimal("85.00"),
                        true, "Documented summer decoding regression", true,
                        "Academic PLAAFP: grade-level math reasoning, decoding scaffolds needed.",
                        "Functional PLAAFP: strong self-advocacy in general ed classes.",
                        "Parent emphasizes reading fluency confidence.",
                        "Analytical thinker and collaborative teammate.",
                        factorsJson, "[\"Audio textbook library\",\"Preferential seating\"]",
                        "standard_with_accomm", true, LocalDate.of(2026, 10, 15), LocalDate.of(2026, 10, 15), null,
                        "RES-1", null, null, null));

        long goalId = planService.addGoalWithDetails(ds, caseManagerId, studentIepId, new AddExtendedGoalCommand(
                iepId, (short) 1, "Reading Comprehension",
                "Cite two pieces of textual evidence with 90% accuracy across 4 probes.",
                "68% baseline", "90% across 4 probes", "on_track",
                LocalDate.of(2027, 10, 1), null, "MI-ELA-RI.11-12.1", "Biweekly rubric probes",
                "quarterly", "Special Education Teacher", 1));
        planService.addGoalBenchmark(ds, caseManagerId, studentIepId, iepId, goalId,
                new AddPlanGoalBenchmarkCommand(
                        1, "Cite one direct quote with inference explanation at 80% accuracy.",
                        "80% across 3 probes", LocalDate.of(2027, 2, 1), "in_progress"));

        planService.addAccommodation(ds, caseManagerId, studentIepId,
                new SupportPlanService.AddPlanAccommodationCommand(
                        iepId, "testing", "Extended time (1.5x) on assessments", true, 10));
        planService.addServiceLog(ds, caseManagerId, studentIepId,
                new SupportPlanService.AddPlanServiceLogCommand(
                        iepId, "Speech-Language Consultation", "SLP", new BigDecimal("30.00"), "week", "Resource Room"));
        planService.upsertTransitionPlan(ds, caseManagerId, studentIepId, iepId, new UpsertTransitionPlanCommand(
                "Complete 2-year culinary arts certificate at community college",
                "Part-time commercial kitchen employment",
                "Independent budgeting and transit navigation",
                "[\"Xello Career Matchmaker\"]",
                "Michigan Merit Curriculum with CTE Culinary Arts pathway",
                null,
                "[\"Michigan Rehabilitation Services (MRS)\"]",
                true, true, LocalDate.of(2026, 10, 15), null, false));
        planService.addTeamMember(ds, caseManagerId, studentIepId, iepId,
                new SupportPlanService.AddPlanTeamMemberCommand(
                        null, "Elena Hernandez", "Parent / Guardian", LocalDate.of(2026, 10, 15),
                        "parent_guardian", "attended"));

        // Seed a Tier 3 encrypted clinical note that MUST NEVER appear in standard PDF packets!
        String secretClinicalText = "SECRET_TIER3_CLINICAL_NOTE_MUST_NEVER_APPEAR_IN_STANDARD_IEP_PDF";
        clinicalNoteService.createNote(ds, DISTRICT_SLUG, caseManagerId, studentIepId, iepId,
                "psych_eval", "Confidential Clinical Session", secretClinicalText);

        // Build and render standard IEP PDF (includeClinicalNotes = false) as Tier 2 school_admin
        IepPlanDocument standardDoc = pdfService.buildDocument(
                ds, DISTRICT_SLUG, DISTRICT_NAME, schoolAdminId, studentIepId, iepId, false);
        String standardXhtml = new PdfDocumentRenderer().renderXhtml(standardDoc);

        assertThat(standardDoc.eligibility()).isNotNull();
        assertThat(standardDoc.eligibility().effectivePrimaryEligibility()).contains("Specific Learning Disability");
        assertThat(standardDoc.eligibility().effectiveInstructionalSetting()).contains("80%");
        assertThat(standardDoc.specialFactors()).isNotEmpty();
        assertThat(standardDoc.stateAssessmentPathway()).contains("Accommodations");
        assertThat(standardDoc.supplementaryAids()).contains("Audio textbook library", "Preferential seating");
        assertThat(standardDoc.annualGoals()).hasSize(1);
        assertThat(standardDoc.annualGoals().getFirst().benchmarks()).hasSize(1);
        assertThat(standardDoc.transitionPlan()).isNotNull();

        assertThat(standardXhtml)
                .contains("Specific Learning Disability")
                .contains("Speech and Language Impairment")
                .contains("Documented summer decoding regression")
                .contains("FBA/BIP behavior strategies active")
                .contains("Text-to-speech reader on Chromebook")
                .contains("Audio textbook library")
                .contains("Cite one direct quote with inference explanation at 80% accuracy.")
                .contains("2-year culinary arts certificate at community college")
                .contains("Michigan Rehabilitation Services (MRS)")
                .contains("Elena Hernandez")
                .doesNotContain(secretClinicalText)
                .doesNotContain("RESTRICTED CLINICAL NOTES ADDENDUM");

        byte[] standardPdf = pdfService.renderStandardPlanPdf(
                ds, DISTRICT_SLUG, DISTRICT_NAME, schoolAdminId, studentIepId, iepId);
        assertThat(standardPdf.length).isGreaterThan(1000);
        assertThat(new String(standardPdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Also verify Section 504 PDF parity includes Major Life Activities
        long plan504Id = planService.createPlan(ds, spedDirectorId, new SupportPlanService.CreateSupportPlanCommand(
                student504Id, schoolId, "plan_504", "active",
                LocalDate.of(2026, 10, 20), LocalDate.of(2027, 10, 19), LocalDate.of(2029, 10, 19),
                caseManagerId, null, null, null));
        planService.updateMajorLifeActivities(ds, spedDirectorId, student504Id, plan504Id,
                List.of("reading", "concentrating", "executive_functioning"));

        IepPlanDocument doc504 = pdfService.buildDocument(
                ds, DISTRICT_SLUG, DISTRICT_NAME, schoolAdminId, student504Id, plan504Id, false);
        assertThat(doc504.planKind()).isEqualTo(IepPlanDocument.PlanKind.SECTION_504);
        assertThat(doc504.majorLifeActivities()).containsExactly("Reading", "Concentrating", "Executive Functioning");
        String xhtml504 = new PdfDocumentRenderer().renderXhtml(doc504);
        assertThat(xhtml504)
                .contains("Section 504 Substantially Limited Major Life Activities")
                .contains("Reading; Concentrating; Executive Functioning");
        byte[] pdf504 = pdfService.renderStandardPlanPdf(
                ds, DISTRICT_SLUG, DISTRICT_NAME, schoolAdminId, student504Id, plan504Id);
        assertThat(new String(pdf504, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
    }

    private static void assertAuditLogged(JdbcClient jdbc, String tableName, long recordId, long actorUserId) {
        Integer count = jdbc.sql(
                "SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = ? AND record_id = ? AND actor_user_id = ?")
                .params(tableName, recordId, actorUserId)
                .query(Integer.class)
                .single();
        assertThat(count)
                .as("dbo.record_changes row for %s#%d by actor %d", tableName, recordId, actorUserId)
                .isGreaterThanOrEqualTo(1);
    }

    private static long createEnrolledStudent(
            JdbcClient jdbc, String sisId, String firstName, String lastName, LocalDate dob, String grade) {
        String uic = "88" + String.format("%08d", Math.abs(sisId.hashCode()) % 100_000_000);
        long sid = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status)
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'%s', '%s', N'%s', N'active')
                """.formatted(schoolId, sisId, uic, uic, firstName, lastName, dob, grade));
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (?, ?, ?, ?, 1, N'home', 1.00, ?, N'active')
                """).params(sid, schoolId, schoolYearId, grade, Date.valueOf(TODAY.minusDays(80))).update();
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
