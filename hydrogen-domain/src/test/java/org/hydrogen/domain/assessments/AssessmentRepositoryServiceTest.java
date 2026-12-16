package org.hydrogen.domain.assessments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.assessments.AssessmentModels.AssessmentDashboard;
import org.hydrogen.domain.assessments.AssessmentModels.AssessmentImportResult;
import org.hydrogen.domain.assessments.AssessmentModels.AssessmentScoreRow;
import org.hydrogen.domain.assessments.AssessmentModels.FamilyProficiencySummary;
import org.hydrogen.domain.assessments.AssessmentModels.IripSignOffView;
import org.hydrogen.domain.assessments.AssessmentModels.Rbg3AlertRow;
import org.hydrogen.domain.assessments.AssessmentModels.RecordAssessmentCommand;
import org.hydrogen.domain.assessments.AssessmentModels.StudentAssessmentProfile;
import org.hydrogen.domain.assessments.AssessmentModels.UnscreenedK3StudentRow;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

/**
 * Live SQL Server domain tests for {@link AssessmentRepositoryService} ({@code V058}):
 * manual score entry, multi-family CSV dry-run and committed import ({@code M-STEP}, {@code NWEA MAP},
 * {@code DIBELS}, {@code WIDA ACCESS}), automatic Michigan Read by Grade Three (RBG3) flagging,
 * one-click {@code createRbg3IripFromAssessment} inserting a live {@code dbo.mtss_intervention_plans}
 * row, longitudinal student &amp; portal profiles, and strict RBAC/scope enforcement.
 */
class AssessmentRepositoryServiceTest {

    private final AssessmentRepositoryService service =
            new AssessmentRepositoryService(new StudentScopeService());

    @Test
    void manualEntryMultiFamilyCsvImportRbg3AlertIripLaunchProfileAndRbac() {
        String dbName = SharedSqlServer.createDatabase("assessments_svc_test");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "assess-svc", "Assessment Repository Test District");
            JdbcClient db = JdbcClient.create(ds);

            long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts").query(Long.class).single();
            long elemSchoolId = createSchool(db, districtId, "Birchwood Elementary", "04120");
            long middleSchoolId = createSchool(db, districtId, "Cedar Crest Middle", "04125");
            long schoolYearId = createCurrentSchoolYear(db, "2026-27");

            long districtAdminId = createUser(db, "dadmin@assess.test", "Jordan Admin");
            long elemAdminId = createUser(db, "principal@assess.test", "Morgan Principal");
            long teacherId = createUser(db, "teacher@assess.test", "Casey Teacher");
            long clerkId = createUser(db, "clerk@assess.test", "Riley Clerk");

            assignRole(db, districtAdminId, "district_admin", null);
            assignRole(db, elemAdminId, "school_admin", elemSchoolId);
            assignRole(db, teacherId, "teacher", elemSchoolId);
            assignRole(db, clerkId, "attendance_clerk", elemSchoolId);

            // Seed students: two Grade 3 elementary students and one Grade 6 middle school student.
            long grade3AtRiskId = createStudent(
                    db, elemSchoolId, "S-301", "8800112233", "Maya", "Rivera", "03");
            long grade3ProficientId = createStudent(
                    db, elemSchoolId, "S-302", "8800112244", "Liam", "Chen", "03");
            long grade6MiddleId = createStudent(
                    db, middleSchoolId, "S-601", "8800998877", "Sofia", "Alvarez", "06");

            enrollStudent(db, grade3AtRiskId, elemSchoolId, schoolYearId, LocalDate.of(2026, 8, 25));
            enrollStudent(db, grade3ProficientId, elemSchoolId, schoolYearId, LocalDate.of(2026, 8, 25));
            enrollStudent(db, grade6MiddleId, middleSchoolId, schoolYearId, LocalDate.of(2026, 8, 25));

            // 1. RBAC matrix checks
            assertThat(service.canView(ds, districtAdminId)).isTrue();
            assertThat(service.canManage(ds, districtAdminId)).isTrue();
            assertThat(service.canView(ds, elemAdminId)).isTrue();
            assertThat(service.canManage(ds, elemAdminId)).isTrue();
            assertThat(service.canView(ds, teacherId)).isTrue();
            assertThat(service.canManage(ds, teacherId)).isFalse();
            assertThat(service.canView(ds, clerkId)).isFalse();
            assertThat(service.canManage(ds, clerkId)).isFalse();

            assertThatThrownBy(() -> service.loadDashboard(ds, clerkId, null, null, null, null))
                    .isInstanceOf(AssessmentAccessDeniedException.class);
            assertThatThrownBy(() -> service.loadStudentProfile(ds, clerkId, grade3AtRiskId))
                    .isInstanceOf(AssessmentAccessDeniedException.class);
            assertThatThrownBy(() -> service.recordScore(ds, teacherId, new RecordAssessmentCommand(
                    grade3AtRiskId, "m_step", "ELA", "summative", LocalDate.of(2027, 4, 21),
                    "03", new BigDecimal("1240.00"), 19, "not_proficient", 35, 450, "Manual entry")))
                    .isInstanceOf(AssessmentAccessDeniedException.class);
            // School-scoped elementary admin cannot view or edit Grade 6 middle school student.
            assertThatThrownBy(() -> service.loadStudentProfile(ds, elemAdminId, grade6MiddleId))
                    .isInstanceOf(AssessmentAccessDeniedException.class);
            assertThatThrownBy(() -> service.recordScore(ds, elemAdminId, new RecordAssessmentCommand(
                    grade6MiddleId, "m_step", "ELA", "summative", LocalDate.of(2027, 4, 21),
                    "06", new BigDecimal("1510.00"), 62, "proficient", 55, 920, null)))
                    .isInstanceOf(AssessmentAccessDeniedException.class);

            // 2. Manual score entry: Grade 3 ELA not_proficient automatically sets rbg3Flagged = true.
            AssessmentScoreRow manualAtRisk = service.recordScore(ds, elemAdminId, new RecordAssessmentCommand(
                    grade3AtRiskId,
                    "m_step",
                    "ELA",
                    "summative",
                    LocalDate.of(2027, 4, 21),
                    "03",
                    new BigDecimal("1242.50"),
                    18,
                    "not_proficient",
                    32,
                    440,
                    "Spring M-STEP ELA result"));
            assertThat(manualAtRisk.id()).isPositive();
            assertThat(manualAtRisk.rbg3Flagged()).isTrue();
            assertThat(manualAtRisk.scaleScore()).isEqualByComparingTo("1242.50");
            assertThat(manualAtRisk.familyLabel()).isEqualTo("M-STEP");
            assertThat(manualAtRisk.proficiencyLabel()).isEqualTo("Not Proficient");

            // Grade 3 Mathematics not_proficient must NOT trigger RBG3 reading flag.
            AssessmentScoreRow manualMath = service.recordScore(ds, elemAdminId, new RecordAssessmentCommand(
                    grade3AtRiskId,
                    "m_step",
                    "Mathematics",
                    "summative",
                    LocalDate.of(2027, 4, 22),
                    "03",
                    new BigDecimal("1230.00"),
                    20,
                    "not_proficient",
                    41,
                    null,
                    null));
            assertThat(manualMath.rbg3Flagged()).isFalse();

            // Grade 3 ELA Proficient (72nd percentile) must NOT trigger RBG3 flag.
            AssessmentScoreRow manualProf = service.recordScore(ds, elemAdminId, new RecordAssessmentCommand(
                    grade3ProficientId,
                    "m_step",
                    "ELA",
                    "summative",
                    LocalDate.of(2027, 4, 21),
                    "03",
                    new BigDecimal("1345.00"),
                    72,
                    "proficient",
                    64,
                    690,
                    null));
            assertThat(manualProf.rbg3Flagged()).isFalse();

            // 3. Multi-family CSV dry-run + live import: NWEA MAP (RFC-4180 quoted fields, Lexile "495L", out-of-scope row skipped).
            String nweaCsv = """
                    Student ID,Discipline,Term,Test Date,Grade,RIT,Percentile,Performance Level,SGP,Lexile,Notes
                    S-301,Reading,Fall 2026,2026-09-16,03,181.0,22,Partially Proficient,45,495L,"Reading fluency, small group"
                    S-302,Reading,Fall 2026,09/16/2026,03,204.5,78,Proficient,68,720L,On grade level
                    S-601,Reading,Fall 2026,2026-09-16,06,198.0,15,Not Proficient,29,610L,Middle school out of elem scope
                    UNKNOWN-999,Reading,Fall 2026,2026-09-16,03,170.0,10,Not Proficient,20,350L,Missing student
                    """;

            // Dry run by elementary admin: matches 2 in-scope elementary students, skips S-601 (out of scope) and UNKNOWN-999.
            AssessmentImportResult nweaDryRun = service.importCsv(
                    ds, elemAdminId, "nwea_map", "nwea_fall_2026.csv",
                    nweaCsv.getBytes(StandardCharsets.UTF_8), true);
            assertThat(nweaDryRun.batchId()).isPositive();
            assertThat(nweaDryRun.dryRun()).isTrue();
            assertThat(nweaDryRun.familyLabel()).isEqualTo("NWEA MAP");
            assertThat(nweaDryRun.totalRows()).isEqualTo(4);
            assertThat(nweaDryRun.matchedRows()).isEqualTo(2);
            assertThat(nweaDryRun.importedRows()).isZero();
            assertThat(nweaDryRun.skippedRows()).isEqualTo(2);
            // S-301 is Grade 3 Reading at 22nd percentile (<= 25) -> RBG3 alert triggered even with partially_proficient!
            assertThat(nweaDryRun.rbg3AlertsTriggered()).isEqualTo(1);
            assertThat(nweaDryRun.previewErrors()).hasSize(2);

            // Live commit by elementary admin imports the 2 matched rows.
            AssessmentImportResult nweaCommit = service.importCsv(
                    ds, elemAdminId, "nwea_map", "nwea_fall_2026.csv",
                    nweaCsv.getBytes(StandardCharsets.UTF_8), false);
            assertThat(nweaCommit.dryRun()).isFalse();
            assertThat(nweaCommit.importedRows()).isEqualTo(2);
            assertThat(nweaCommit.skippedRows()).isEqualTo(2);
            assertThat(nweaCommit.rbg3AlertsTriggered()).isEqualTo(1);

            // 4. DIBELS CSV import matched by UIC (State ID), triggering RBG3 on Grade 3 Well Below Benchmark.
            String dibelsCsv = """
                    UIC,Subject,Window,Administered On,Grade,Score,Percentile,Benchmark Status
                    8800112233,Oral Reading Fluency,Winter,2027-01-19,3,272,14,Well Below Benchmark
                    8800112244,Oral Reading Fluency,Winter,2027-01-19,3,395,86,Above Benchmark
                    """;
            AssessmentImportResult dibelsCommit = service.importCsv(
                    ds, elemAdminId, "dibels", "dibels_winter_2027.csv",
                    dibelsCsv.getBytes(StandardCharsets.UTF_8), false);
            assertThat(dibelsCommit.importedRows()).isEqualTo(2);
            assertThat(dibelsCommit.skippedRows()).isZero();
            assertThat(dibelsCommit.rbg3AlertsTriggered()).isEqualTo(1);

            // 5. WIDA ACCESS CSV import by district admin (includes Grade 6 student; ELP does NOT trigger RBG3).
            String widaCsv = """
                    sis_id,Subject,Term,Test Date,Grade,Scale Score,Performance Level
                    S-301,English Language Proficiency,Summative,2027-03-04,03,318.0,Developing
                    S-601,English Language Proficiency,Summative,2027-03-04,06,365.0,Expanding
                    """;
            AssessmentImportResult widaCommit = service.importCsv(
                    ds, districtAdminId, "wida_access", "wida_2027.csv",
                    widaCsv.getBytes(StandardCharsets.UTF_8), false);
            assertThat(widaCommit.importedRows()).isEqualTo(2);
            assertThat(widaCommit.skippedRows()).isZero();
            assertThat(widaCommit.rbg3AlertsTriggered()).isZero();

            // 6. M-STEP CSV import by district admin for Grade 6 student (Grade 6 ELA Not Proficient must NOT trigger RBG3).
            String mstepCsv = """
                    Local ID,Subject,Window,Test Date,Grade,Scale Score,Percentile,Proficiency
                    S-601,ELA,Summative,2027-04-21,06,1440.00,19,Not Proficient
                    """;
            AssessmentImportResult mstepCommit = service.importCsv(
                    ds, districtAdminId, "m_step", "mstep_middle_2027.csv",
                    mstepCsv.getBytes(StandardCharsets.UTF_8), false);
            assertThat(mstepCommit.importedRows()).isEqualTo(1);
            assertThat(mstepCommit.rbg3AlertsTriggered()).isZero();

            // 7. Dashboard verification before IRIP launch
            AssessmentDashboard dashBefore = service.loadDashboard(ds, districtAdminId, null, null, null, null);
            assertThat(dashBefore.canManage()).isTrue();
            assertThat(dashBefore.schools()).hasSize(2);
            assertThat(dashBefore.totalScores()).isEqualTo(10);
            assertThat(dashBefore.familySummaries())
                    .extracting(FamilyProficiencySummary::familyDbValue)
                    .containsExactlyInAnyOrder("m_step", "nwea_map", "dibels", "wida_access");
            // 4 proficient/advanced out of 10 total (M-STEP S-302, NWEA S-302, DIBELS S-302, WIDA S-601) => 40.0%
            assertThat(dashBefore.overallProficientPct()).isEqualByComparingTo("40.0");
            // S-301 has 3 RBG3-flagged assessments (M-STEP ELA, NWEA Reading 22nd pct, DIBELS ORF) and no IRIP yet.
            assertThat(dashBefore.rbg3Alerts()).hasSize(3);
            assertThat(dashBefore.openRbg3AlertsCount()).isEqualTo(3);
            assertThat(dashBefore.rbg3Alerts()).allSatisfy(alert -> {
                assertThat(alert.studentId()).isEqualTo(grade3AtRiskId);
                assertThat(alert.hasActiveIrip()).isFalse();
                assertThat(alert.activeIripPlanId()).isNull();
            });
            assertThat(dashBefore.recentBatches()).hasSize(5);

            // Filter dashboard by family + proficiency
            AssessmentDashboard filteredDash = service.loadDashboard(
                    ds, elemAdminId, elemSchoolId, "nwea_map", "Reading", "proficient");
            assertThat(filteredDash.totalScores()).isEqualTo(1);
            assertThat(filteredDash.scores().getFirst().studentId()).isEqualTo(grade3ProficientId);

            // 8. One-click Read by Grade Three IRIP creation from flagged M-STEP assessment
            long iripPlanId = service.createRbg3IripFromAssessment(ds, elemAdminId, manualAtRisk.id());
            assertThat(iripPlanId).isPositive();

            // Verify live row in dbo.mtss_intervention_plans
            Map<String, Object> iripRow = db.sql("""
                    SELECT id, student_id, school_id, school_year_id, tier, domain, status,
                           baseline_score, irip_identified_on, lead_user_id
                    FROM dbo.mtss_intervention_plans
                    WHERE id = ?
                    """).param(iripPlanId).query().singleRow();
            assertThat(((Number) iripRow.get("student_id")).longValue()).isEqualTo(grade3AtRiskId);
            assertThat(((Number) iripRow.get("school_id")).longValue()).isEqualTo(elemSchoolId);
            assertThat(((Number) iripRow.get("school_year_id")).longValue()).isEqualTo(schoolYearId);
            assertThat(iripRow.get("tier")).isEqualTo("tier_2");
            assertThat(iripRow.get("domain")).isEqualTo("reading_irip");
            assertThat(iripRow.get("status")).isEqualTo("active");
            assertThat(new BigDecimal(iripRow.get("baseline_score").toString())).isEqualByComparingTo("1242.50");
            assertThat(((Date) iripRow.get("irip_identified_on")).toLocalDate()).isEqualTo(LocalDate.of(2027, 4, 21));
            assertThat(((Number) iripRow.get("lead_user_id")).longValue()).isEqualTo(elemAdminId);

            // Verify dbo.student_assessments.linked_irip_plan_id updated
            Long linkedPlanId = db.sql("SELECT linked_irip_plan_id FROM dbo.student_assessments WHERE id = ?")
                    .param(manualAtRisk.id())
                    .query(Long.class)
                    .single();
            assertThat(linkedPlanId).isEqualTo(iripPlanId);

            // Calling createRbg3IripFromAssessment on another flagged score for the same student reuses existing active IRIP.
            long secondAlertAssessmentId = dashBefore.rbg3Alerts().stream()
                    .map(Rbg3AlertRow::assessmentId)
                    .filter(id -> id != manualAtRisk.id())
                    .findFirst()
                    .orElseThrow();
            long reusedPlanId = service.createRbg3IripFromAssessment(ds, elemAdminId, secondAlertAssessmentId);
            assertThat(reusedPlanId).isEqualTo(iripPlanId);

            // Teacher cannot launch IRIP (lacks assessments.manage).
            assertThatThrownBy(() -> service.createRbg3IripFromAssessment(ds, teacherId, manualAtRisk.id()))
                    .isInstanceOf(AssessmentAccessDeniedException.class);

            // Dashboard now shows 0 open RBG3 alerts because student has an active reading_irip plan.
            AssessmentDashboard dashAfter = service.loadDashboard(ds, elemAdminId, elemSchoolId, null, null, null);
            assertThat(dashAfter.openRbg3AlertsCount()).isZero();
            assertThat(dashAfter.rbg3Alerts()).allSatisfy(alert -> {
                assertThat(alert.hasActiveIrip()).isTrue();
                assertThat(alert.activeIripPlanId()).isEqualTo(iripPlanId);
            });

            // 9. Longitudinal student profile (staff view + Parent Portal view)
            StudentAssessmentProfile staffProfile = service.loadStudentProfile(ds, elemAdminId, grade3AtRiskId);
            assertThat(staffProfile.studentId()).isEqualTo(grade3AtRiskId);
            assertThat(staffProfile.studentName()).isEqualTo("Maya Rivera");
            assertThat(staffProfile.localId()).isEqualTo("S-301");
            assertThat(staffProfile.scores()).hasSize(5);
            assertThat(staffProfile.scoresByFamily().keySet())
                    .containsExactlyInAnyOrder("M-STEP", "NWEA MAP", "DIBELS", "WIDA ACCESS");
            assertThat(staffProfile.hasActiveIrip()).isTrue();
            assertThat(staffProfile.hasOpenRbg3Alert()).isFalse();
            assertThat(staffProfile.canManage()).isTrue();

            StudentAssessmentProfile portalProfile = service.loadPortalAssessmentProfile(ds, grade3AtRiskId);
            assertThat(portalProfile.studentId()).isEqualTo(grade3AtRiskId);
            assertThat(portalProfile.scores()).hasSize(5);
            assertThat(portalProfile.canManage()).isFalse();
            assertThat(portalProfile.hasActiveIrip()).isTrue();
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void mstepCutScore1271DyslexiaRisk30DayFallScreeningAndIripCollaborativeSignOff() {
        String dbName = SharedSqlServer.createDatabase("assessments_v073_test");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "assess-v073", "Dyslexia & RBG3 Compliance District");
            JdbcClient db = JdbcClient.create(ds);

            long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts").query(Long.class).single();
            long elemSchoolId = createSchool(db, districtId, "Oakridge Elementary", "07310");
            long schoolYearId = createCurrentSchoolYear(db, "2026-27");

            long adminId = createUser(db, "admin@v073.test", "Jordan Admin");
            assignRole(db, adminId, "district_admin", null);

            long grade3CutId = createStudent(db, elemSchoolId, "D-301", "8810112201", "Zoe", "Bates", "03");
            long grade3AboveCutId = createStudent(db, elemSchoolId, "D-302", "8810112202", "Owen", "Park", "03");
            long grade2UnscreenedId = createStudent(db, elemSchoolId, "D-201", "8810112203", "Nora", "Diaz", "02");
            long grade6ExcludedId = createStudent(db, elemSchoolId, "D-601", "8810112204", "Eli", "Ross", "06");

            LocalDate yearStart = LocalDate.of(2026, 8, 25);
            enrollStudent(db, grade3CutId, elemSchoolId, schoolYearId, yearStart);
            enrollStudent(db, grade3AboveCutId, elemSchoolId, schoolYearId, yearStart);
            enrollStudent(db, grade2UnscreenedId, elemSchoolId, schoolYearId, yearStart);
            enrollStudent(db, grade6ExcludedId, elemSchoolId, schoolYearId, yearStart);

            // 1. M-STEP Grade 3 ELA scale score <= 1271 automatically sets rbg3Flagged = true
            //    even when proficiency is partially_proficient and percentile > 25 (MCL 380.1280f).
            AssessmentScoreRow atCut = service.recordScore(ds, adminId, new RecordAssessmentCommand(
                    grade3CutId,
                    "m_step",
                    "ELA",
                    "summative",
                    LocalDate.of(2027, 4, 20),
                    "03",
                    new BigDecimal("1271.00"),
                    42,
                    "partially_proficient",
                    50,
                    520,
                    "At statutory 1271 cut score"));
            assertThat(atCut.rbg3Flagged()).isTrue();

            AssessmentScoreRow aboveCut = service.recordScore(ds, adminId, new RecordAssessmentCommand(
                    grade3AboveCutId,
                    "m_step",
                    "ELA",
                    "summative",
                    LocalDate.of(2027, 4, 20),
                    "03",
                    new BigDecimal("1272.00"),
                    44,
                    "partially_proficient",
                    52,
                    540,
                    "Above statutory 1271 cut score"));
            assertThat(aboveCut.rbg3Flagged()).isFalse();

            // 2. PA 146/147 dyslexia screener + risk flag + subskill scores JSON.
            String subskills = "{\"phonemic_awareness\":12,\"phonics\":28,\"fluency\":44}";
            AssessmentScoreRow dyslexiaRow = service.recordScore(ds, adminId, new RecordAssessmentCommand(
                    grade3CutId,
                    "dibels",
                    "Reading",
                    "fall",
                    LocalDate.of(2026, 9, 10),
                    "03",
                    new BigDecimal("210.00"),
                    35,
                    "partially_proficient",
                    null,
                    null,
                    "Fall MDE-approved dyslexia screener",
                    true,
                    true,
                    subskills));
            assertThat(dyslexiaRow.isMdeApprovedDyslexiaScreener()).isTrue();
            assertThat(dyslexiaRow.dyslexiaRiskFlagged()).isTrue();
            assertThat(dyslexiaRow.subskillScoresJson()).isEqualTo(subskills);
            assertThat(dyslexiaRow.rbg3Flagged()).isTrue();

            // 3. IRIP created from dyslexia-risk assessment derives focus area from lowest subskill
            //    and records collaborative teacher/principal/parent sign-offs.
            long iripId = service.createRbg3IripFromAssessment(ds, adminId, dyslexiaRow.id());
            Map<String, Object> iripMeta = db.sql("""
                    SELECT irip_focus_area, structured_literacy_focus
                    FROM dbo.mtss_intervention_plans
                    WHERE id = ?
                    """).param(iripId).query().singleRow();
            assertThat(iripMeta.get("irip_focus_area")).isEqualTo("phonemic_awareness");
            assertThat(String.valueOf(iripMeta.get("structured_literacy_focus"))).contains("PA 146/147");

            IripSignOffView partialSignOff = service.recordIripSignOff(
                    ds, adminId, iripId, LocalDate.of(2026, 9, 18), null, null);
            assertThat(partialSignOff.teacherSignedOn()).isEqualTo(LocalDate.of(2026, 9, 18));
            assertThat(partialSignOff.fullySigned()).isFalse();

            IripSignOffView fullSignOff = service.recordIripSignOff(
                    ds, adminId, iripId, null,
                    LocalDate.of(2026, 9, 19), LocalDate.of(2026, 9, 20),
                    "Systematic phonemic awareness and explicit decoding");
            assertThat(fullSignOff.teacherSignedOn()).isEqualTo(LocalDate.of(2026, 9, 18));
            assertThat(fullSignOff.principalSignedOn()).isEqualTo(LocalDate.of(2026, 9, 19));
            assertThat(fullSignOff.parentSignedOn()).isEqualTo(LocalDate.of(2026, 9, 20));
            assertThat(fullSignOff.structuredLiteracyFocus())
                    .isEqualTo("Systematic phonemic awareness and explicit decoding");
            assertThat(fullSignOff.fullySigned()).isTrue();

            // 4. MCL 380.1280f(2) 30-school-day fall screening compliance check:
            //    grade3CutId was screened on 2026-09-10; grade3AboveCutId and grade2UnscreenedId were not;
            //    grade6ExcludedId is Grade 6 and must never be flagged.
            var withinPeriod = service.findUnscreenedK3StudentsForFallWindow(
                    ds, yearStart, LocalDate.of(2026, 9, 11));
            assertThat(withinPeriod).extracting(UnscreenedK3StudentRow::studentId)
                    .containsExactlyInAnyOrder(grade3AboveCutId, grade2UnscreenedId)
                    .doesNotContain(grade3CutId, grade6ExcludedId);
            assertThat(withinPeriod).allSatisfy(row -> assertThat(row.overdue()).isFalse());

            var after30SchoolDays = service.findUnscreenedK3StudentsForFallWindow(
                    ds, yearStart, LocalDate.of(2026, 10, 20));
            assertThat(after30SchoolDays).extracting(UnscreenedK3StudentRow::studentId)
                    .containsExactlyInAnyOrder(grade3AboveCutId, grade2UnscreenedId)
                    .doesNotContain(grade3CutId, grade6ExcludedId);
            assertThat(after30SchoolDays).allSatisfy(row -> {
                assertThat(row.overdue()).isTrue();
                assertThat(row.schoolDaysElapsed()).isGreaterThan(30);
            });
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    private static DataSource migrateFreshDistrict(String dbName, String slug, String name) {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        TenantDescriptor tenant = new TenantDescriptor(
                slug, name, Set.of(slug + ".test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);
        JdbcClient.create(ds)
                .sql("INSERT INTO dbo.districts (slug, name) VALUES (?, ?)")
                .params(slug, name)
                .update();
        return ds;
    }

    private static long createSchool(JdbcClient db, long districtId, String name, String stateCode) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, ?, ?)")
                .params(districtId, name, stateCode)
                .update(keyHolder);
        return keyHolder.getKey().longValue();
    }

    private static long createCurrentSchoolYear(JdbcClient db, String name) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        db.sql("""
                        INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                        VALUES (?, '2026-08-25', '2027-06-15', 1)
                        """)
                .param(name)
                .update(keyHolder);
        return keyHolder.getKey().longValue();
    }

    private static long createUser(JdbcClient db, String email, String displayName) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        db.sql("""
                        INSERT INTO dbo.users (email, display_name, status)
                        VALUES (?, ?, N'active')
                        """)
                .params(email, displayName)
                .update(keyHolder);
        return keyHolder.getKey().longValue();
    }

    private static void assignRole(JdbcClient db, long userId, String roleKey, Long schoolId) {
        long roleId = db.sql("SELECT id FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?")
                .param(roleKey)
                .query(Long.class)
                .single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(userId, roleId)
                    .update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(userId, roleId, schoolId)
                    .update();
        }
    }

    private static long createStudent(
            JdbcClient db,
            long schoolId,
            String sisId,
            String uic,
            String firstName,
            String lastName,
            String gradeLevel) {
        db.sql("""
                        INSERT INTO dbo.students
                            (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, status)
                        VALUES (?, ?, NULLIF(?, N''), NULLIF(?, N''), ?, ?, ?, N'active')
                        """)
                .params(schoolId, sisId, uic == null ? "" : uic, uic == null ? "" : uic,
                        firstName, lastName, gradeLevel)
                .update();
        return db.sql("SELECT id FROM dbo.students WHERE sis_id COLLATE DATABASE_DEFAULT = ?")
                .param(sisId)
                .query(Long.class)
                .single();
    }

    private static void enrollStudent(
            JdbcClient db, long studentId, long schoolId, long schoolYearId, LocalDate startDate) {
        db.sql("""
                        INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary, fte, status)
                        VALUES (?, ?, ?, ?, 1, 1.00, N'active')
                        """)
                .params(studentId, schoolId, schoolYearId, Date.valueOf(startDate))
                .update();
    }
}
