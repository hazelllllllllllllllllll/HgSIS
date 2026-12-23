package org.hydrogen.web.sped;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.sped.ClinicalNoteService;
import org.hydrogen.domain.sped.SpecialProgramsModels.SaveBehaviorPlanCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.AssignServiceProviderCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.LogServiceSessionCommand;
import org.hydrogen.domain.sped.SpedBehaviorMdrService;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.hydrogen.domain.sped.SpedDomainConfig;
import org.hydrogen.domain.sped.SpedServiceDeliveryService;
import org.hydrogen.domain.sped.SupportPlanService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.ShellNavigation;
import org.hydrogen.web.ui.shell.UiShellFilter;
import org.hydrogen.web.ui.shell.UiShellRegistry;
import org.hydrogen.web.ui.shell.UiShellRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring Boot + Spring Security (CSRF + SQL Server Spring Session) + JTE + real SQL Server
 * integration tests for {@code T2-10} Special Programs UI/UX &amp; Split-Screen IEP / Section 504 Writing Studio:
 * <ul>
 *   <li>{@link SpedLabels} unit checks verifying clean English display labels with zero leaked {@code snake_case};</li>
 *   <li>Split-Screen Studio ({@code GET /students/{id}/sped/plans/{planId}/write}) rendering 8-section IEP and
 *       4-section Section 504 agendas, Live Document preview, Student Context tab, and CSRF-guarded in-meeting POSTs;</li>
 *   <li>{@code ?mode=meeting} server-side DOM omission of Staff-Only Compliance Context cards ({@code Teacher Read Receipts},
 *       {@code Service Delivery Shortfall}, {@code Statutory Clocks}) and Tier 3 clinical note plaintext while keeping
 *       Parent-Safe Context available;</li>
 *   <li>Tier 1 classroom teacher ({@code ACCOMMODATIONS_ONLY}) receives {@code 403} on Studio routes and sees zero
 *       Tier 2/3 DOM on {@code /students/{id}/sped};</li>
 *   <li>{@code school_admin} and {@code counselor} workflow continuity for compliance notice and FBA/BIP drawers on
 *       {@code student_sped.jte} without full {@code canManagePlanType} IEP Studio access;</li>
 *   <li>{@code referrals.jte} searchable {@code [data-student-picker]} {@code <select name="studentId">} and
 *       {@code pivots.jte} grouped primary tabs + {@code More Programs} disclosure menu;</li>
 *   <li>CSRF enforcement, {@code Cache-Control: private, no-store}, {@code Vary: Cookie},
 *       {@code X-Content-Type-Options: nosniff}, {@link AccessLogRouteSweep}, strict CSP zero-inline hygiene,
 *       Teal Lock, single {@code <h1>}, zero student names in {@code <title>}, and zero banned words.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = SpedIepStudioWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class SpedIepStudioWebTest {

    private static final String HOST = "sped-studio.test";
    private static final String DISTRICT_SLUG = "sped-studio";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final String CLINICAL_KEK = Base64.getEncoder().encodeToString(
            "11223344556677889900aabbccddeeff".getBytes(StandardCharsets.US_ASCII));
    private static final String STABILITY_KEK = Base64.getEncoder().encodeToString(
            "ffeeddccbbaa00998877665544332211".getBytes(StandardCharsets.US_ASCII));

    private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);
    private static final String SECRET_CLINICAL_NOTE = "TIER3_STUDIO_CLINICAL_SECRET_DO_NOT_LEAK_774411";

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern H1_TAG = Pattern.compile("<h1\\b", Pattern.CASE_INSENSITIVE);

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long schoolYearId;

    private static long directorUserId;
    private static long caseManagerUserId;
    private static long schoolAdminUserId;
    private static long counselorUserId;
    private static long slpProviderUserId;
    private static long teacherUserId;

    private static long iepStudentId;
    private static long iepPlanId;
    private static long iepGoalId;
    private static long iepServiceLogId;

    private static long student504Id;
    private static long plan504Id;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    ClinicalNoteService clinicalNoteService;

    @Autowired
    SupportPlanService supportPlanService;

    @Autowired
    SpedServiceDeliveryService serviceDeliveryService;

    @Autowired
    SpedBehaviorMdrService behaviorMdrService;

    @Autowired
    SpedDistrictSettingsService settingsService;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
        registry.add("hydrogen.sped.clinical-notes.kek", () -> CLINICAL_KEK);
        registry.add("hydrogen.sped.stability-liaison.kek", () -> STABILITY_KEK);
    }

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_studio_web");
        dbOpsName = SharedSqlServer.createDatabase("sped_studio_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);
        jdbc.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1").update();

        long districtId = insert(jdbc,
                "INSERT INTO dbo.districts (slug, name) VALUES (N'sped-studio', N'Huron Valley Schools')");
        schoolId = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Lakeland High School', N'02145')");
        schoolYearId = insert(jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                        + TODAY.minusDays(90) + "', '" + TODAY.plusDays(180) + "', 1)");

        directorUserId = createUserWithRole(jdbc, "director@sped-studio.test", "Dana Director", "sped_director", null);
        caseManagerUserId = createUserWithRole(jdbc, "cm@sped-studio.test", "Casey Manager", "case_manager", schoolId);
        schoolAdminUserId = createUserWithRole(jdbc, "admin@sped-studio.test", "Sam Principal", "school_admin", schoolId);
        counselorUserId = createUserWithRole(jdbc, "counselor@sped-studio.test", "Corey Counselor", "counselor", schoolId);
        slpProviderUserId = createUserWithRole(jdbc, "slp@sped-studio.test", "Sasha SLP", "related_service_provider", schoolId);
        teacherUserId = createUserWithRole(jdbc, "teacher@sped-studio.test", "Riley Teacher", "teacher", schoolId);

        iepStudentId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'ST-IEP-101', N'9400112233', N'9400112233', N'Maya', N'Hernandez', N'11', '%s', N'active')
                """.formatted(schoolId, TODAY.minusYears(16)));
        student504Id = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'ST-504-202', N'9400112244', N'9400112244', N'Devon', N'Brooks', N'10', '%s', N'active')
                """.formatted(schoolId, TODAY.minusYears(15)));

        for (long sid : new long[] {iepStudentId, student504Id}) {
            jdbc.sql("""
                    INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                    VALUES (?, ?, ?, N'11', 1, N'home', 1.00, ?, N'active')
                    """).params(sid, schoolId, schoolYearId, Date.valueOf(TODAY.minusDays(80))).update();
        }

        // Schedule Tier 1 classroom teacher for iepStudentId so teacher has Tier 1 ACCOMMODATIONS_ONLY + pending read receipt
        long courseId = insert(jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolId + ", N'ENG11', N'English 11')");
        long sectionId = insert(jdbc,
                "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) VALUES ("
                        + schoolYearId + ", " + schoolId + ", " + courseId + ", N'01', 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', ?, 1)")
                .params(sectionId, teacherUserId, Date.valueOf(TODAY.minusDays(60)))
                .update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(iepStudentId, sectionId, Date.valueOf(TODAY.minusDays(60)))
                .update();

        // Active IEP with overdue annual review date so Staff-Only Statutory Clocks card is populated
        iepPlanId = insert(jdbc, """
                INSERT INTO dbo.support_plans (
                    student_id, school_id, school_year_id, plan_type, status,
                    effective_on, annual_review_due_on, reeval_due_on, case_manager_user_id,
                    primary_disability_code, lre_code, lre_gen_ed_pct,
                    plaafp_academic, state_assessment_pathway
                )
                VALUES (%d, %d, %d, N'iep', N'active', '%s', '%s', '%s', %d, N'SLD', N'GEN_ED_80_PLUS', 85.00,
                        N'Strong verbal reasoning; requires structured literacy decoding scaffolds.', N'standard_with_accomm')
                """.formatted(
                        iepStudentId, schoolId, schoolYearId,
                        TODAY.minusDays(375), TODAY.minusDays(10), TODAY.plusYears(2),
                        caseManagerUserId));

        jdbc.sql("""
                INSERT INTO dbo.plan_accommodations (support_plan_id, category, description, applies_to_host_schools, active, sort_order, accommodation_scope)
                VALUES (?, N'testing', N'TIER1_VISIBLE_STUDIO_EXTENDED_TIME', 1, 1, 10, N'all')
                """).param(iepPlanId).update();
        iepGoalId = insert(jdbc, """
                INSERT INTO dbo.plan_goals (support_plan_id, domain, goal_text, baseline, target_criteria, progress_status, active)
                VALUES (%d, N'Reading Comprehension', N'TIER2_PRIVATE_STUDIO_GOAL_TEXT', N'65%% baseline', N'90%% target', N'on_track', 1)
                """.formatted(iepPlanId));
        iepServiceLogId = insert(jdbc, """
                INSERT INTO dbo.plan_service_minutes (support_plan_id, service_type, provider_role, minutes_per_period, frequency_unit, setting, active)
                VALUES (%d, N'Speech-Language Therapy', N'SLP', 60.00, N'week', N'small_group', 1)
                """.formatted(iepPlanId));

        // Grant counselor explicit Tier 2 full_plan read access on the IEP (without sped.manage_iep) for continuity check
        jdbc.sql("""
                INSERT INTO dbo.plan_access_grants (support_plan_id, user_id, grant_level, granted_by_user_id)
                VALUES (?, ?, N'full_plan', ?)
                """).params(iepPlanId, counselorUserId, directorUserId).update();

        // Seed EL profile so Parent-Safe Student Context displays EL/WIDA summary
        jdbc.sql("""
                INSERT INTO dbo.student_el_profiles (student_id, school_id, home_language_code, primary_language_code, el_status, wida_composite_score, latest_wida_year)
                VALUES (?, ?, N'es', N'es', N'active_el', 3.90, 2026)
                """).params(iepStudentId, schoolId).update();

        // Active Section 504 plan for student504Id
        plan504Id = insert(jdbc, """
                INSERT INTO dbo.support_plans (
                    student_id, school_id, school_year_id, plan_type, status,
                    effective_on, annual_review_due_on, reeval_due_on, case_manager_user_id,
                    plaafp_academic, major_life_activities_json
                )
                VALUES (%d, %d, %d, N'plan_504', N'active', '%s', '%s', '%s', %d,
                        N'Manages ADHD with distraction-reduced testing.', N'["Reading","Concentrating"]')
                """.formatted(
                        student504Id, schoolId, schoolYearId,
                        TODAY.minusDays(30), TODAY.plusDays(330), TODAY.plusYears(3),
                        caseManagerUserId));
        jdbc.sql("""
                INSERT INTO dbo.plan_accommodations (support_plan_id, category, description, applies_to_host_schools, active, sort_order, accommodation_scope)
                VALUES (?, N'testing', N'Small-group testing setting for Section 504', 1, 1, 10, N'all')
                """).param(plan504Id).update();
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(dbOpsName);
    }

    @Test
    void spedLabelsFormatsCodesToCleanEnglishWithZeroSnakeCaseLeakage() {
        Map<String, String> disMap = SpedLabels.disabilityLabelMap(settingsService.compliancePack().disabilityCategories());
        Map<String, String> lreMap = SpedLabels.lreLabelMap(settingsService.compliancePack().lreSettings());

        List<String> formatted = List.of(
                SpedLabels.planType("iep"),
                SpedLabels.planType("plan_504"),
                SpedLabels.planStatus("transferred_in"),
                SpedLabels.goalProgressStatus("on_track"),
                SpedLabels.goalProgressStatus("sufficient_progress"),
                SpedLabels.goalProgressStatus("not_started"),
                SpedLabels.benchmarkStatus("in_progress"),
                SpedLabels.progressSchedule("each_grading_period"),
                SpedLabels.deadlineType("annual_review"),
                SpedLabels.deadlineType("triennial_reeval"),
                SpedLabels.deadlineStatus("reed_in_progress"),
                SpedLabels.deadlineStatus("due_30"),
                SpedLabels.referralTrack("idea_initial"),
                SpedLabels.referralSource("counseling_mtss"),
                SpedLabels.referralStatus("declined_pwn_issued"),
                SpedLabels.evaluationType("initial_iep"),
                SpedLabels.evaluationStatus("awaiting_consent"),
                SpedLabels.evaluationOutcome("eligible_iep"),
                SpedLabels.serviceSetting("small_group"),
                SpedLabels.serviceSetting("push_in"),
                SpedLabels.serviceFrequency("grading_period"),
                SpedLabels.deliveryStatus("student_absent"),
                SpedLabels.deliveryStatus("pending_cosign"),
                SpedLabels.accommodationCategory("assistive_tech"),
                SpedLabels.accommodationScope("state_assessment"),
                SpedLabels.pwnCategory("annual_iep_revision"),
                SpedLabels.meetingType("section_504_review"),
                SpedLabels.safeguardTrigger("transfer_of_rights"),
                SpedLabels.deliveryMethod("in_person_wet_ink_logged"),
                SpedLabels.consentPurpose("initial_iep_services"),
                SpedLabels.consentDecision("partial_consent"),
                SpedLabels.elStatus("active_el"),
                SpedLabels.elStatus("flep_monitoring"),
                SpedLabels.programType("gifted_alp"),
                SpedLabels.programType("section_31a"),
                SpedLabels.stateAssessmentPathway("standard_with_accomm"),
                SpedLabels.behaviorPlanKind("fba_bip"),
                SpedLabels.languageLabel("ar"),
                SpedLabels.disabilityLabel("SLD", disMap),
                SpedLabels.lreLabel("GEN_ED_80_PLUS", lreMap),
                SpedLabels.humanizeFallback("some_unknown_code"));

        assertThat(formatted).allSatisfy(label -> {
            assertThat(label).isNotBlank();
            assertThat(label).doesNotContain("_");
        });
        assertThat(SpedLabels.goalProgressStatus("on_track")).isEqualTo("On track");
        assertThat(SpedLabels.deadlineType("annual_review")).isEqualTo("Annual IEP / 504 review");
        assertThat(SpedLabels.referralTrack("idea_initial")).isEqualTo("IDEA initial evaluation");
        assertThat(SpedLabels.serviceSetting("small_group")).isEqualTo("Small group");
        assertThat(SpedLabels.deliveryStatus("student_absent")).isEqualTo("Student absent");
        assertThat(SpedLabels.disabilityLabel("SLD", disMap)).contains("SLD").contains("Specific Learning Disability");
        assertThat(SpedLabels.lreLabel("GEN_ED_80_PLUS", lreMap)).contains("80%");
        assertThat(SpedLabels.accommodationPresets()).isNotEmpty();
        assertThat(SpedLabels.majorLifeActivityOptions()).contains("Reading", "Concentrating");
    }

    @Test
    void allStudioAndSpedRoutesPassFerpaAccessLogSweep() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void studioRendersIep8Sections5044SectionsMeetingModeOmissionCsrfAndRoleBoundaries() throws Exception {
        // Seed Tier 3 clinical note (must NEVER leak into Studio in any mode), a service shortfall session,
        // and an FBA/BIP behavior plan so both Parent-Safe and Staff-Only Context cards have live data.
        clinicalNoteService.createNote(ds, DISTRICT_SLUG, caseManagerUserId, iepStudentId, iepPlanId,
                "psych_eval", "Confidential WISC-V", SECRET_CLINICAL_NOTE);
        serviceDeliveryService.assignServiceProvider(ds, directorUserId, iepStudentId,
                new AssignServiceProviderCommand(
                        iepPlanId, iepServiceLogId, slpProviderUserId, "slp", "1245319599",
                        false, null, TODAY.minusDays(30), null));
        serviceDeliveryService.logServiceSession(ds, slpProviderUserId, new LogServiceSessionCommand(
                iepPlanId, iepServiceLogId, TODAY.minusDays(2), LocalTime.of(9, 0), LocalTime.of(9, 20),
                "individual", "provider_absent", "provider_illness", BigDecimal.ZERO, false, new BigDecimal("20.00"),
                null, null, "Provider absent; makeup owed"));
        behaviorMdrService.saveBehaviorPlan(ds, directorUserId, new SaveBehaviorPlanCommand(
                null, iepPlanId, iepStudentId, "fba_bip", "active",
                TODAY.minusDays(15), TODAY.plusDays(90), "[]",
                "Task avoidance on long passages",
                "Chunk reading assignments and offer quiet break pass",
                "Ask for break card", "Positive reinforcement", null, false));

        Browser caseManager = signedIn("cm@sped-studio.test");
        Browser director = signedIn("director@sped-studio.test");
        Browser schoolAdmin = signedIn("admin@sped-studio.test");
        Browser counselor = signedIn("counselor@sped-studio.test");
        Browser teacher = signedIn("teacher@sped-studio.test");

        // 1. IEP Studio (Normal mode): 8 sections, Live IEP Document, Parent-Safe + Staff-Only Context, ZERO Tier 3 note
        String iepStudioPath = "/students/" + iepStudentId + "/sped/plans/" + iepPlanId + "/write";
        HttpResponse<String> iepStudioResp = caseManager.get(iepStudioPath);
        assertThat(iepStudioResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(iepStudioResp);
        String iepHtml = iepStudioResp.body();
        assertThat(iepHtml.stripLeading()).startsWith("<!DOCTYPE html>");
        assertSingleH1(iepHtml);
        assertThat(extractTitle(iepHtml)).doesNotContain("Maya").doesNotContain("Hernandez");
        assertStrictCspAndCopyHygiene(iepHtml, false);

        assertThat(iepHtml)
                .contains("Live IEP Document")
                .contains("Student Context (")
                .contains("1. Profile, Dates &amp; Eligibility")
                .contains("2. Present Levels (PLAAFP)")
                .contains("3. Special Factors &amp; Assessment")
                .contains("4. Annual Goals &amp; Benchmarks")
                .contains("5. Accommodations &amp; Testing")
                .contains("6. Related Services")
                .contains("7. Transition &amp; ESY")
                .contains("8. Meeting, PWN &amp; Consent")
                .contains("data-doc-section=\"eligibility\"")
                .contains("data-doc-section=\"plaafp\"")
                .contains("data-doc-section=\"factors\"")
                .contains("data-doc-section=\"goals\"")
                .contains("data-doc-section=\"accommodations\"")
                .contains("data-doc-section=\"services\"")
                .contains("data-doc-section=\"transition\"")
                .contains("data-doc-section=\"wrapup\"")
                // Normal mode renders BOTH Parent-Safe AND Staff-Only Compliance Context
                .contains("Parent-Safe Student Context")
                .contains("English Learner / WIDA")
                .contains("Staff-Only Compliance Context")
                .contains("Teacher Read Receipts")
                .contains("Service Delivery Shortfall")
                .contains("Statutory Clocks &amp; Overdue Alerts")
                .contains("data-staff-compliance-card=\"deadlines\"")
                .contains("data-staff-compliance-card=\"services\"")
                .contains("data-staff-compliance-card=\"receipts\"")
                // Tier 3 clinical note text is NEVER present on the Studio route
                .doesNotContain(SECRET_CLINICAL_NOTE)
                .doesNotContain("clinical-notes");

        // 2. Meeting / Screen-Share Mode (?mode=meeting): Server-side DOM omission of Staff-Only Compliance Context!
        HttpResponse<String> meetingResp = caseManager.get(iepStudioPath + "?mode=meeting");
        assertThat(meetingResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(meetingResp);
        String meetingHtml = meetingResp.body();
        assertThat(meetingHtml.stripLeading()).startsWith("<!DOCTYPE html>");
        assertSingleH1(meetingHtml);
        assertThat(extractTitle(meetingHtml)).doesNotContain("Maya").doesNotContain("Hernandez");
        assertStrictCspAndCopyHygiene(meetingHtml, false);

        assertThat(meetingHtml)
                .contains("sped-studio--meeting")
                .contains("Exit Meeting Mode")
                .contains("Live IEP Document")
                .contains("Parent-Safe Student Context")
                .contains("Evaluations (REED / MET)")
                .contains("English Learner / WIDA")
                // Internal staff-compliance cards and Tier 3 clinical notes are COMPLETELY ABSENT from HTML DOM!
                .doesNotContain("Staff-Only Compliance Context")
                .doesNotContain("data-staff-compliance-card")
                .doesNotContain("Teacher Read Receipts")
                .doesNotContain("Service Delivery Shortfall")
                .doesNotContain("Statutory Clocks &amp; Overdue Alerts")
                .doesNotContain("Overdue Statutory Clocks")
                .doesNotContain("ctx-clocks-title")
                .doesNotContain("ctx-svc-comp-title")
                .doesNotContain("ctx-receipts-title")
                .doesNotContain("Makeup minutes owed")
                .doesNotContain(SECRET_CLINICAL_NOTE);

        // 3. Section 504 Studio: adapts to 4 sections cleanly
        String studio504Path = "/students/" + student504Id + "/sped/plans/" + plan504Id + "/write";
        HttpResponse<String> resp504 = caseManager.get(studio504Path);
        assertThat(resp504.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(resp504);
        String html504 = resp504.body();
        assertThat(html504.stripLeading()).startsWith("<!DOCTYPE html>");
        assertSingleH1(html504);
        assertThat(extractTitle(html504)).doesNotContain("Devon").doesNotContain("Brooks");
        assertStrictCspAndCopyHygiene(html504, false);
        assertThat(html504)
                .contains("Live Section 504 Document")
                .contains("1. Dates &amp; Major Life Activities")
                .contains("2. Present Levels &amp; Input")
                .contains("3. Accommodations &amp; Testing")
                .contains("4. Meeting, Notice &amp; Consent")
                .contains("data-doc-section=\"eligibility\"")
                .contains("data-doc-section=\"plaafp\"")
                .contains("data-doc-section=\"accommodations\"")
                .contains("data-doc-section=\"wrapup\"")
                .doesNotContain("data-doc-section=\"factors\"")
                .doesNotContain("data-doc-section=\"goals\"")
                .doesNotContain("data-doc-section=\"services\"")
                .doesNotContain("data-doc-section=\"transition\"");

        // 4. CSRF enforcement on Studio POSTs (403 without _csrf; 303 + JSON 200 with valid _csrf)
        String cmCsrf = extractCsrf(iepHtml);
        assertThat(caseManager.post(iepStudioPath + "/sections", Map.of(
                "section", "plaafp",
                "plaafpFormPresent", "true",
                "plaafpAcademic", "Blocked without CSRF")).statusCode()).isEqualTo(403);

        HttpResponse<String> savedPlaafp = caseManager.post(iepStudioPath + "/sections", Map.ofEntries(
                Map.entry("_csrf", cmCsrf),
                Map.entry("section", "plaafp"),
                Map.entry("plaafpFormPresent", "true"),
                Map.entry("plaafpAcademic", "Updated Academic PLAAFP from live IEP Studio meeting"),
                Map.entry("plaafpFunctional", "Updated Functional PLAAFP from live IEP Studio meeting")));
        assertThat(savedPlaafp.statusCode()).isEqualTo(303);
        String location = savedPlaafp.headers().firstValue("Location").orElseThrow();
        HttpResponse<String> followed = caseManager.get(resolveLocationPath(location));
        assertThat(followed.statusCode()).isEqualTo(200);
        assertThat(followed.body()).contains("Updated Academic PLAAFP from live IEP Studio meeting");

        // Progressive JSON AJAX save returns 200 JSON with no-store headers
        HttpResponse<String> ajaxSave = caseManager.postJson(iepStudioPath + "/team/add", Map.ofEntries(
                Map.entry("_csrf", cmCsrf),
                Map.entry("externalName", "Elena Hernandez"),
                Map.entry("roleLabel", "Parent / Legal Guardian"),
                Map.entry("attendedOn", TODAY.toString()),
                Map.entry("ideaRequiredRole", "parent_guardian"),
                Map.entry("attendanceStatus", "attended")));
        assertThat(ajaxSave.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(ajaxSave);
        assertThat(ajaxSave.body()).contains("\"ok\":true");

        // 5. Tier 1 Teacher (ACCOMMODATIONS_ONLY) receives 403 on Studio routes and sees ZERO Tier 2/3 DOM on /sped
        assertThat(teacher.get(iepStudioPath).statusCode()).isEqualTo(403);
        assertThat(teacher.get(iepStudioPath + "?mode=meeting").statusCode()).isEqualTo(403);
        assertThat(teacher.get(studio504Path).statusCode()).isEqualTo(403);

        HttpResponse<String> teacherOverview = teacher.get("/students/" + iepStudentId + "/sped");
        assertThat(teacherOverview.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(teacherOverview);
        String teacherHtml = teacherOverview.body();
        assertThat(teacherHtml.stripLeading()).startsWith("<!DOCTYPE html>");
        assertStrictCspAndCopyHygiene(teacherHtml, false);
        assertThat(teacherHtml)
                .contains("TIER1_VISIBLE_STUDIO_EXTENDED_TIME")
                .doesNotContain("TIER2_PRIVATE_STUDIO_GOAL_TEXT")
                .doesNotContain("tier--2")
                .doesNotContain("tier--3")
                .doesNotContain("Open IEP Writer")
                .doesNotContain("Open 504 Writer")
                .doesNotContain(SECRET_CLINICAL_NOTE);

        // 6. school_admin & counselor continuity:
        //    - school_admin cannot enter IEP Studio (403), CAN enter 504 Studio (200), and STILL sees
        //      compliance notice drawers + FBA/BIP drawer on student_sped.jte for the IEP!
        assertThat(schoolAdmin.get(iepStudioPath).statusCode()).isEqualTo(403);
        assertThat(schoolAdmin.get(studio504Path).statusCode()).isEqualTo(200);

        HttpResponse<String> adminIepOverview = schoolAdmin.get("/students/" + iepStudentId + "/sped?planId=" + iepPlanId);
        assertThat(adminIepOverview.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(adminIepOverview);
        assertThat(adminIepOverview.body())
                .contains("Draft 7-element Prior Written Notice")
                .contains("Schedule compliance meeting")
                .contains("Log Procedural Safeguards delivery")
                .contains("Record wet-ink consent signature")
                .contains("Save FBA / BIP behavior plan")
                .doesNotContain("Open IEP Writer")
                .doesNotContain(SECRET_CLINICAL_NOTE);

        //    - counselor (holding sped.compliance_notices + explicit full_plan grant on the IEP, without sped.manage_iep)
        //      receives 403 on IEP Studio and STILL sees compliance notice drawers on student_sped.jte!
        assertThat(counselor.get(iepStudioPath).statusCode()).isEqualTo(403);
        HttpResponse<String> counselorIepOverview = counselor.get("/students/" + iepStudentId + "/sped?planId=" + iepPlanId);
        assertThat(counselorIepOverview.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(counselorIepOverview);
        assertThat(counselorIepOverview.body())
                .contains("Draft 7-element Prior Written Notice")
                .contains("Schedule compliance meeting")
                .contains("Log Procedural Safeguards delivery")
                .contains("Record wet-ink consent signature")
                .doesNotContain("Open IEP Writer");

        // 7. referrals.jte renders searchable [data-student-picker] <select name="studentId"> (NOT raw numeric input)
        HttpResponse<String> referralsResp = director.get("/sped/referrals");
        assertThat(referralsResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(referralsResp);
        String referralsHtml = referralsResp.body();
        assertThat(referralsHtml.stripLeading()).startsWith("<!DOCTYPE html>");
        assertStrictCspAndCopyHygiene(referralsHtml, false);
        assertThat(referralsHtml)
                .contains("data-student-picker")
                .contains("<select id=\"nr-student-id\" class=\"app-field__select\" name=\"studentId\"")
                .contains("/js/student_picker.js")
                .doesNotContain("type=\"number\" name=\"studentId\"")
                .doesNotContain("name=\"studentId\" type=\"number\"");

        // 8. pivots.jte renders grouped primary tabs + More Programs disclosure, and /sped shows Write IEP / Write 504
        HttpResponse<String> deskResp = director.get("/sped");
        assertThat(deskResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(deskResp);
        String deskHtml = deskResp.body();
        assertThat(deskHtml.stripLeading()).startsWith("<!DOCTYPE html>");
        assertStrictCspAndCopyHygiene(deskHtml, false);
        assertThat(deskHtml)
                .contains("Caseload &amp; Plans")
                .contains("Compliance &amp; Clocks")
                .contains("Referrals &amp; Evaluations")
                .contains("Service Logs")
                .contains("Progress Reports")
                .contains("MDR &amp; Behavior")
                .contains("sped-pivots-more")
                .contains("More Programs")
                .contains("Write IEP")
                .contains("Write 504");
    }

    @Test
    void studioAndPolishedDeskTemplatesObeyStrictCspTealLockAndZeroBannedWords() throws Exception {
        List<Path> nonTealTemplates = List.of(
                Path.of("src/main/jte/sped/iep_studio.jte"),
                Path.of("src/main/jte/sped/studio/sec_eligibility.jte"),
                Path.of("src/main/jte/sped/studio/sec_plaafp.jte"),
                Path.of("src/main/jte/sped/studio/sec_factors.jte"),
                Path.of("src/main/jte/sped/studio/sec_goals.jte"),
                Path.of("src/main/jte/sped/studio/sec_accommodations.jte"),
                Path.of("src/main/jte/sped/studio/sec_services.jte"),
                Path.of("src/main/jte/sped/studio/sec_transition.jte"),
                Path.of("src/main/jte/sped/studio/sec_wrapup.jte"),
                Path.of("src/main/jte/sped/studio/right_pane.jte"),
                Path.of("src/main/jte/sped/pivots.jte"),
                Path.of("src/main/jte/sped/referrals.jte"),
                Path.of("src/main/jte/sped/index.jte"));

        for (Path file : nonTealTemplates) {
            String src = Files.readString(file);
            assertStrictCspAndCopyHygiene(src, false);
        }

        // student_sped.jte is permitted Tier 3 teal ONLY for the sealed clinical notes card
        String studentSpedSrc = Files.readString(Path.of("src/main/jte/sped/student_sped.jte"));
        assertStrictCspAndCopyHygiene(studentSpedSrc, true);
    }

    private static void assertSingleH1(String html) {
        int count = 0;
        Matcher m = H1_TAG.matcher(html);
        while (m.find()) {
            count++;
        }
        assertThat(count).as("exactly one <h1> on page").isEqualTo(1);
    }

    private static void assertStrictCspAndCopyHygiene(String markup, boolean tealAllowed) {
        String lower = markup.toLowerCase(Locale.ROOT);
        assertThat(INLINE_STYLE_ATTR.matcher(markup).find()).as("zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(markup).find()).as("zero inline on*=").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(markup).find()).as("zero inline <script>").isFalse();
        assertThat(lower).as("zero <svg").doesNotContain("<svg");
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("zero banned word '%s'", banned).doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
        if (!tealAllowed) {
            assertThat(lower)
                    .as("strict Teal Lock on non-Tier-3 view")
                    .doesNotContain("tier--3")
                    .doesNotContain("sped-banner--teal")
                    .doesNotContain("007278");
        }
    }

    private static void assertNoStoreHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static String extractTitle(String html) {
        Matcher m = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(m.find()).as("<title> present").isTrue();
        return m.group(1);
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"|value=\"([^\"]+)\"[^>]*name=\"_csrf\"")
                .matcher(html);
        assertThat(m.find()).as("CSRF hidden field present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private static String resolveLocationPath(String location) {
        if (location.startsWith("http://") || location.startsWith("https://")) {
            URI uri = URI.create(location);
            String query = uri.getRawQuery();
            return query == null || query.isEmpty() ? uri.getRawPath() : uri.getRawPath() + "?" + query;
        }
        return location;
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signIn = browser.get("/sign-in");
        assertThat(signIn.statusCode()).isEqualTo(200);
        OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> sent = browser.post("/sign-in/email",
                Map.of("_csrf", extractCsrf(signIn.body()), "email", email));
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP for %s", email).isNotBlank();
        HttpResponse<String> verified = browser.post("/sign-in/email/verify",
                Map.of("_csrf", extractCsrf(sent.body()), "email", email, "code", code));
        assertThat(verified.statusCode()).isIn(302, 303);
        return browser;
    }

    private final class Browser {
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String clientIp = "198.51.100." + (int) (Math.random() * 200 + 10);

        HttpResponse<String> get(String pathOrUrl) throws Exception {
            String path = resolveLocationPath(pathOrUrl);
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            return postWithAccept(path, form, "text/html");
        }

        HttpResponse<String> postJson(String path, Map<String, String> form) throws Exception {
            return postWithAccept(path, form, "application/json");
        }

        private HttpResponse<String> postWithAccept(String path, Map<String, String> form, String accept)
                throws Exception {
            StringBuilder body = new StringBuilder();
            for (Map.Entry<String, String> entry : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", accept)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        private void applyCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                req.header("Cookie", String.join("; ", pairs));
            }
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0].trim();
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || setCookie.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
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

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                DISTRICT_SLUG,
                "Huron Valley Schools",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        SpedDomainConfig.class,
        EnrollmentDomainConfig.class,
        StudentScopeService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        UiShellFilter.class,
        SpedWeb.class,
        SpedController.class,
        SpedStudioController.class,
        SpedComplianceController.class,
        SpedBehaviorMdrController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            TenantDescriptor tenant = district();
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenant.hostnames().contains(normalizedHost) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenant.slug().equals(slug) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(tenant);
                }
            };
        }

        @Bean
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128"));
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry, TrustedProxyMatcher proxies) {
            return new DistrictRoutingFilter(registry, proxies);
        }

        @Bean
        OtpDelivery otpDelivery() {
            return (districtSlug, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
