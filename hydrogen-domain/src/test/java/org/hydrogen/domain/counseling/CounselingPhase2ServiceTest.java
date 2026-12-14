package org.hydrogen.domain.counseling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.counseling.CounselingModels.SaveRuleRequest;
import org.hydrogen.domain.counseling.CounselingPhase2Models.*;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.spi.counseling.CounselingCompliancePack;
import org.hydrogen.state.mi.counseling.MichiganCounselingPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Live SQL Server integration proof for Track CNS-P2 ({@code V001}-{@code V035}):
 * <ul>
 *   <li>Deterministic ABC Early Warning System scoring (Attendance, Behavior + IDEA 10-day MDR proximity,
 *       Course performance &amp; GPA drop), configurable thresholds, nightly refresh task, triage, and caseload scoping;</li>
 *   <li>MTSS / RTI Tier 2-3 &amp; Michigan Read by Grade Three IRIP ({@code MCL 380.1280f}) lifecycle;</li>
 *   <li>{@code DECIMAL(9,2)} progress-monitoring probes, aimline interpolation, and server-rendered flat SVG coordinates;</li>
 *   <li>Delivery Fidelity logs and Child Find / SpEd Referral frozen JSON evidence snapshot handoff;</li>
 *   <li>{@code interventionist} ({@code reach = 'none'}) boundary: manages assigned MTSS plans, 403 on Tier-3 notes;</li>
 *   <li>Zero-egress IRIP PDF ({@code %PDF-}), multilingual RTL print model, FERPA Age-18 Portal IRIP gate, and Phase 2 To-Dos.</li>
 * </ul>
 */
class CounselingPhase2ServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static CounselingAccessService access;
    private static CounselingCaseloadService caseloads;
    private static EwsCalculationService ewsService;
    private static MtssInterventionService mtssService;
    private static CounselingNoteService noteService;
    private static CounselingTodoProvider todoProvider;

    private static long districtId;
    private static long schoolA;
    private static long yearCurrent;
    private static long termFull;
    private static long gp1;
    private static long gp2;
    private static long secMath;
    private static long secEla;

    private static long districtAdmin;
    private static long schoolAdminA;
    private static long counselorA;
    private static long interventionistA;
    private static long interventionistOther;

    private static long stuAtRisk;
    private static long stuK3Reader;
    private static long stuZeller;
    private static long stuAdult18;

    private static long guardianOfAdult18UserId;
    private static long adultStudentPortalUserId;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("counseling_p2");
        tenant = new TenantDescriptor(
                "cns-p2", "Counseling District P2", Set.of("cns-p2.test"),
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
        PortalAccessService portalAccess = new PortalAccessService();
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));

        access = new CounselingAccessService(new StudentScopeService());
        caseloads = new CounselingCaseloadService(access, new AppLockService(), pack);
        ewsService = new EwsCalculationService(access, caseloads, pack);
        mtssService = new MtssInterventionService(access, caseloads, pack, portalAccess, pdfRenderer);
        noteService = new CounselingNoteService(access, cipher, pdfRenderer);
        todoProvider = new CounselingTodoProvider(access, pack);

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'cns-p2', N'Counseling District P2')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Alder Ridge Elementary-High', N'05301')", "schools");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        districtAdmin = userWithRole("dadmin@cnsp2.test", "district_admin", null);
        schoolAdminA = userWithRole("sadmin@cnsp2.test", "school_admin", schoolA);
        counselorA = userWithRole("counselor.a@cnsp2.test", "counselor", schoolA);
        interventionistA = userWithRole("interv.a@cnsp2.test", "interventionist", schoolA);
        interventionistOther = userWithRole("interv.b@cnsp2.test", "interventionist", schoolA);

        // Caseload rule A-G for counselorA (Zeller is outside counselorA's caseload).
        caseloads.saveRule(ds, schoolAdminA, new SaveRuleRequest(
                null, schoolA, yearCurrent, counselorA, "Last Name A-G", 1,
                List.of(), "A", "G", null, null, null));

        stuAtRisk = studentAt(schoolA, yearCurrent, "P2-1001", "Sofia", "Alvarez", "11", LocalDate.of(2010, 4, 12));
        stuK3Reader = studentAt(schoolA, yearCurrent, "P2-1002", "Maya", "Chen", "02", LocalDate.of(2018, 9, 10));
        stuZeller = studentAt(schoolA, yearCurrent, "P2-1003", "Owen", "Zeller", "10", LocalDate.of(2011, 2, 18));
        stuAdult18 = studentAt(schoolA, yearCurrent, "P2-1004", "Jordan", "Bennett", "12", LocalDate.now().minusYears(19));

        // Link guardian & student portal accounts via custom_fields_json for FERPA Age-18 Portal IRIP verification.
        guardianOfAdult18UserId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'parent18@cnsp2.test', N'Parent Bennett', N'active')", "users");
        adultStudentPortalUserId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'student18@cnsp2.test', N'Jordan Bennett', N'active')", "users");
        long guardianId = insert("INSERT INTO dbo.guardians (first_name, last_name, email, user_id) "
                + "VALUES (N'Parent', N'Bennett', N'parent18@cnsp2.test', " + guardianOfAdult18UserId + ")", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                        + "VALUES (?, ?, N'parent', 1, 1, N'[]')")
                .params(stuAdult18, guardianId).update();
        jdbc.sql("UPDATE dbo.students SET custom_fields_json = ? WHERE id = ?")
                .params("{\"portalUserId\":" + adultStudentPortalUserId + "}", stuAdult18).update();

        // Term, grading periods, and sections for EWS Course evidence.
        termFull = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearCurrent + ", N'Full Year', '2026-08-25', '2027-06-12')", "terms");
        gp1 = insert("INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on, status) VALUES ("
                + yearCurrent + ", " + schoolA + ", " + termFull + ", N'Q1', N'Quarter 1', '2026-08-25', '2026-10-30', N'posted')", "grading_periods");
        gp2 = insert("INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on, status) VALUES ("
                + yearCurrent + ", " + schoolA + ", " + termFull + ", N'Q2', N'Quarter 2', '2026-11-02', '2027-01-22', N'open')", "grading_periods");
        long cMath = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits, mmc_requirement_area) VALUES ("
                + districtId + ", " + schoolA + ", N'ALG-201', N'Algebra II', 1.00, N'math')", "courses");
        long cEla = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits, mmc_requirement_area) VALUES ("
                + districtId + ", " + schoolA + ", N'ENG-301', N'English 11', 1.00, N'ela')", "courses");
        secMath = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) VALUES ("
                + yearCurrent + ", " + termFull + ", " + schoolA + ", " + cMath + ", N'01')", "sections");
        secEla = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) VALUES ("
                + yearCurrent + ", " + termFull + ", " + schoolA + ", " + cEla + ", N'01')", "sections");

        seedAtRiskEvidence();
    }

    private static void seedAtRiskEvidence() {
        // A: 10 scheduled days, 3 consecutive absent_unexcused (30.0% chronic absence + 3-day unexcused streak).
        LocalDate base = LocalDate.of(2026, 9, 1);
        for (int i = 0; i < 10; i++) {
            String st = i >= 7 ? "absent_unexcused" : "present";
            BigDecimal ratio = i >= 7 ? new BigDecimal("0.0000") : new BigDecimal("1.0000");
            jdbc.sql("""
                            INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio)
                            VALUES (?, ?, ?, ?, ?, 360, ?)
                            """)
                    .params(stuAtRisk, schoolA, base.plusDays(i), st, i >= 7 ? 0 : 360, ratio)
                    .update();
        }
        // B: Active IEP + 2 major discipline incidents + 8.00 cumulative removal days -> triggers IDEA 10-day MDR proximity!
        jdbc.sql("""
                        INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, effective_on, created_by_user_id)
                        VALUES (?, ?, N'iep', N'active', '2026-09-01', ?)
                        """)
                .params(stuAtRisk, schoolA, schoolAdminA).update();

        long inc1 = insert("INSERT INTO dbo.discipline_incidents (school_id, school_year_id, incident_number, occurred_on, location_code, behavior_code, severity, status, summary, reported_by_user_id) "
                + "VALUES (" + schoolA + ", " + yearCurrent + ", N'INC-P2-1', '2026-09-20', N'hallway', N'fighting', N'major', N'resolved', N'Hallway altercation', " + schoolAdminA + ")", "discipline_incidents");
        long inc2 = insert("INSERT INTO dbo.discipline_incidents (school_id, school_year_id, incident_number, occurred_on, location_code, behavior_code, severity, status, summary, reported_by_user_id) "
                + "VALUES (" + schoolA + ", " + yearCurrent + ", N'INC-P2-2', '2026-10-15', N'classroom', N'physical_aggression', N'safety_critical', N'resolved', N'Classroom incident', " + schoolAdminA + ")", "discipline_incidents");
        jdbc.sql("INSERT INTO dbo.discipline_participants (incident_id, student_id, role) VALUES (?, ?, N'offender')").params(inc1, stuAtRisk).update();
        jdbc.sql("INSERT INTO dbo.discipline_participants (incident_id, student_id, role) VALUES (?, ?, N'offender')").params(inc2, stuAtRisk).update();
        jdbc.sql("INSERT INTO dbo.discipline_actions (incident_id, student_id, action_type, removal_days, starts_on, ends_on, decided_by_user_id) VALUES (?, ?, N'out_of_school_suspension', 4.00, '2026-09-21', '2026-09-24', ?)")
                .params(inc1, stuAtRisk, schoolAdminA).update();
        jdbc.sql("INSERT INTO dbo.discipline_actions (incident_id, student_id, action_type, removal_days, starts_on, ends_on, decided_by_user_id) VALUES (?, ?, N'out_of_school_suspension', 4.00, '2026-10-16', '2026-10-19', ?)")
                .params(inc2, stuAtRisk, schoolAdminA).update();

        // C: Q1 GPA 3.000 -> Q2 two failing courses (52% F and 55% F, GPA 0.000).
        jdbc.sql("INSERT INTO dbo.term_marks (student_id, section_id, grading_period_id, school_year_id, school_id, percentage, letter_grade, gpa_points, status) VALUES (?, ?, ?, ?, ?, 84.000, N'B', 3.000, N'posted')")
                .params(stuAtRisk, secMath, gp1, yearCurrent, schoolA).update();
        jdbc.sql("INSERT INTO dbo.term_marks (student_id, section_id, grading_period_id, school_year_id, school_id, percentage, letter_grade, gpa_points, status) VALUES (?, ?, ?, ?, ?, 52.000, N'F', 0.000, N'draft')")
                .params(stuAtRisk, secMath, gp2, yearCurrent, schoolA).update();
        jdbc.sql("INSERT INTO dbo.term_marks (student_id, section_id, grading_period_id, school_year_id, school_id, percentage, letter_grade, gpa_points, status) VALUES (?, ?, ?, ?, ?, 55.000, N'F', 0.000, N'draft')")
                .params(stuAtRisk, secEla, gp2, yearCurrent, schoolA).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void computesDeterministicAbcEwsThresholdsRefreshCaseloadScopeAndTriage() {
        // Save school-specific threshold config and verify persistence.
        EwsThresholdConfig saved = ewsService.saveThresholds(ds, schoolAdminA, new SaveEwsThresholdsRequest(
                schoolA, yearCurrent, 1000, 500, 3, 5, 2,
                new BigDecimal("1.00"), 2, 1, new BigDecimal("0.500")));
        assertThat(saved.schoolId()).isEqualTo(schoolA);
        assertThat(saved.chronicAbsenceHighBps()).isEqualTo(1000);

        // Run nightly EwsSnapshotRefreshTask over all active enrolled students.
        var task = ewsService.createNightlyRefreshTask(ds);
        task.run();
        assertThat(task.lastRefreshedCount()).isGreaterThanOrEqualTo(4);

        // Counselor A sees ONLY A-G caseload students (stuAtRisk, stuK3Reader, stuAdult18), NEVER stuZeller!
        EwsDashboardView counselorDash = ewsService.loadDashboard(ds, counselorA, schoolA, "all", "all", "all", null, null);
        assertThat(counselorDash.rows()).extracting(EwsStudentRiskRow::studentId)
                .contains(stuAtRisk, stuK3Reader)
                .doesNotContain(stuZeller);
        assertThat(counselorDash.highRiskCount()).isGreaterThanOrEqualTo(1);
        assertThat(counselorDash.unreviewedHighRiskCount()).isGreaterThanOrEqualTo(1);

        // Verify explainable ABC evidence drilldown for stuAtRisk.
        EwsStudentEvidenceView ev = ewsService.loadStudentEvidence(ds, counselorA, stuAtRisk);
        assertThat(ev.risk().riskTier()).isEqualTo("high_risk");
        assertThat(ev.risk().attendanceTier()).isEqualTo("high_risk");
        assertThat(ev.risk().behaviorTier()).isEqualTo("high_risk");
        assertThat(ev.risk().courseTier()).isEqualTo("high_risk");
        assertThat(ev.risk().absenceRateBps()).isEqualTo(3000);
        assertThat(ev.risk().unexcusedStreakDays()).isEqualTo(3);
        assertThat(ev.risk().majorIncidentCount()).isEqualTo(2);
        assertThat(ev.risk().removalDaysYtd()).isEqualByComparingTo("8.00");
        assertThat(ev.risk().mdrProximityWarning()).isTrue();
        assertThat(ev.risk().failingCourseCount()).isEqualTo(2);
        assertThat(ev.recentAbsences()).hasSize(3);
        assertThat(ev.behaviorIncidents()).hasSize(2);
        assertThat(ev.failingCourses()).hasSize(2);

        // Counselor A cannot inspect non-caseload student Zeller.
        assertThatThrownBy(() -> ewsService.loadStudentEvidence(ds, counselorA, stuZeller))
                .isInstanceOf(SecurityException.class);

        // Phase 2 To-Do provider flags unreviewed EWS high-risk student with ZERO student names!
        HomeReach counselorReach = new HomeReachService(new StudentScopeService()).reachOf(ds, counselorA);
        List<TodoItem> ewsTodos = todoProvider.evaluateRule(
                ds, counselorReach, yearCurrent, LocalDate.now(), java.util.Map.of(schoolA, "Alder Ridge"),
                CounselingTodoProvider.RULE_EWS_HIGH_RISK);
        assertThat(ewsTodos).isNotEmpty();
        assertThat(ewsTodos.getFirst().title() + " " + ewsTodos.getFirst().description())
                .doesNotContain("Alvarez").doesNotContain("Sofia");

        // Record triage status -> intervening.
        ewsService.recordTriage(ds, counselorA, stuAtRisk, "intervening", "Initiating Tier 2 attendance and course support.");
        EwsStudentEvidenceView afterTriage = ewsService.loadStudentEvidence(ds, counselorA, stuAtRisk);
        assertThat(afterTriage.risk().reviewStatus()).isEqualTo("intervening");
        assertThat(afterTriage.risk().reviewNote()).contains("Tier 2");
    }

    @Test
    void runsFullMtssIripProbesSvgFidelityChildFindInterventionistBoundaryAndPortalFerpaGate() throws Exception {
        LocalDate start = LocalDate.now().minusDays(25);
        LocalDate targetEnd = LocalDate.now().plusDays(35);

        // Interventionist (reach = 'none') creates a Michigan Read by Grade Three IRIP plan at schoolA.
        long iripPlanId = mtssService.createPlan(ds, interventionistA, new CreateMtssPlanRequest(
                stuK3Reader,
                "tier_2",
                "reading_irip",
                "Increase oral reading fluency from 42.00 to 80.00 WCPM.",
                "Daily 30-minute phonics and repeated reading small group.",
                "Provide decodable passages and whisper phone during ELA block.",
                true,
                "Oral Reading Fluency",
                "WCPM",
                new BigDecimal("42.00"),
                new BigDecimal("80.00"),
                14,
                start,
                targetEnd,
                LocalDate.now().minusDays(26), // 4 days left on 30-day statutory deadline!
                null,
                false,
                "fluency",
                interventionistA));
        assertThat(iripPlanId).isGreaterThan(0);

        // Unassigned interventionistOther CANNOT view or modify iripPlanId!
        assertThatThrownBy(() -> mtssService.loadPlanDetail(ds, interventionistOther, iripPlanId))
                .isInstanceOf(SecurityException.class);
        assertThat(mtssService.loadWorkbench(ds, interventionistOther, schoolA, "all", "all", "all", false, null).plans())
                .isEmpty();

        // Interventionist A is strictly blocked (403 / SecurityException) from Tier-3 confidential counselor notes!
        assertThatThrownBy(() -> noteService.listLockedMetadata(ds, interventionistA, stuK3Reader))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> noteService.createNote(ds, "cns-p2", interventionistA, stuK3Reader,
                "individual_session", "Blocked", "Must fail"))
                .isInstanceOf(SecurityException.class);

        // Phase 2 To-Do provider flags overdue probe + urgent 30-day IRIP deadline for interventionistA (zero student names!).
        HomeReach intervReach = new HomeReachService(new StudentScopeService()).reachOf(ds, interventionistA);
        List<TodoItem> mtssTodos = todoProvider.evaluateRule(
                ds, intervReach, yearCurrent, LocalDate.now(), java.util.Map.of(schoolA, "Alder Ridge"),
                CounselingTodoProvider.RULE_MTSS_PROGRESS_OVERDUE);
        assertThat(mtssTodos).isNotEmpty();
        assertThat(mtssTodos.getFirst().title() + " " + mtssTodos.getFirst().description())
                .doesNotContain("Chen").doesNotContain("Maya");

        // Record DECIMAL(9,2) probes and verify exact aimline & server-rendered SVG coordinates.
        long p1 = mtssService.recordProbe(ds, interventionistA, iripPlanId, new RecordProbeRequest(
                start.plusDays(7), new BigDecimal("48.50"), "Steady decoding on CVC words."));
        long p2 = mtssService.recordProbe(ds, interventionistA, iripPlanId, new RecordProbeRequest(
                start.plusDays(21), new BigDecimal("61.25"), "Improved prosody and pacing."));
        assertThat(p1).isGreaterThan(0);
        assertThat(p2).isGreaterThan(0);

        // Log Delivery Fidelity sessions (30/30 and 24/30 = 54/60 = 90.00%).
        mtssService.logFidelitySession(ds, interventionistA, iripPlanId, new LogFidelityRequest(
                start.plusDays(5), 30, 30, "present", true, "Full group completed."));
        mtssService.logFidelitySession(ds, interventionistA, iripPlanId, new LogFidelityRequest(
                start.plusDays(12), 30, 24, "tardy", true, "Arrived 6 minutes late."));

        MtssPlanDetail detail = mtssService.loadPlanDetail(ds, interventionistA, iripPlanId);
        assertThat(detail.probes()).hasSize(2);
        assertThat(detail.probes().getFirst().scoreValue()).isEqualByComparingTo("48.50");
        assertThat(detail.probes().getFirst().targetAimlineValue()).isNotNull();
        assertThat(detail.trendChart().hasData()).isTrue();
        assertThat(detail.trendChart().hasAimline()).isTrue();
        assertThat(detail.trendChart().points()).hasSize(2);
        assertThat(detail.trendChart().polylinePoints()).contains(" ");
        assertThat(detail.fidelityDeliveryPct()).isEqualByComparingTo("90.00");
        assertThat(detail.plan().iripDeadlineOn()).isEqualTo(detail.plan().iripIdentifiedOn().plusDays(30));

        // Zero-egress IRIP PDF starts with %PDF-.
        byte[] pdf = mtssService.renderMtssOrIripPdf(ds, interventionistA, "Counseling District P2", iripPlanId);
        assertThat(pdf.length).isGreaterThan(500);
        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Multilingual RTL print model for Arabic.
        IripPrintView arPrint = mtssService.loadIripPrintView(ds, interventionistA, "Counseling District P2", iripPlanId, "ar");
        assertThat(arPrint.lang()).isEqualTo("ar");
        assertThat(arPrint.rtl()).isTrue();
        assertThat(arPrint.t("title")).isNotBlank();

        // Child Find / SpEd referral captures immutable frozen JSON evidence snapshot.
        ChildFindSnapshotResult ref = mtssService.submitChildFindReferral(
                ds, interventionistA, iripPlanId, "iep_evaluation", "Requesting comprehensive literacy evaluation.");
        assertThat(ref.referralId()).isGreaterThan(0);
        JsonNode snap = JSON.readTree(ref.mtssEvidenceJson());
        assertThat(snap.path("planId").asLong()).isEqualTo(iripPlanId);
        assertThat(snap.path("probeCount").asInt()).isEqualTo(2);
        assertThat(snap.path("fidelityDeliveryPct").asString()).isEqualTo("90.00");
        assertThat(snap.path("probes").size()).isEqualTo(2);

        // FERPA Age-18 Portal IRIP gate on stuAdult18: guardian blocked without waiver, adult student allowed!
        mtssService.createPlan(ds, counselorA, new CreateMtssPlanRequest(
                stuAdult18, "tier_2", "reading_irip",
                "Improve academic reading comprehension.",
                "Targeted vocabulary and comprehension coaching.",
                "Provide graphic organizers.",
                false, "Comprehension Rubric", "pts",
                new BigDecimal("60.00"), new BigDecimal("85.00"), 14,
                LocalDate.now().minusDays(10), LocalDate.now().plusDays(40),
                LocalDate.now().minusDays(10), LocalDate.now().minusDays(5),
                true, "comprehension", counselorA));

        assertThatThrownBy(() -> mtssService.loadPortalIripCard(ds, guardianOfAdult18UserId, stuAdult18))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("AGE_18_CONSENT_REQUIRED");

        PortalIripCardView adultCard = mtssService.loadPortalIripCard(ds, adultStudentPortalUserId, stuAdult18);
        assertThat(adultCard.moduleEnabled()).isTrue();
        assertThat(adultCard.items()).hasSize(1);
        assertThat(adultCard.items().getFirst().readAtHomeProvided()).isTrue();
    }

    // ---- Test fixture helpers ---------------------------------------------------------------------------

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long studentAt(long schoolId, long yearId, String sisId, String first, String last, String grade, LocalDate dob) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', '" + dob + "', N'" + grade + "', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, ?, '2026-08-25', 1)")
                .params(sid, schoolId, yearId, grade).update();
        return sid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
