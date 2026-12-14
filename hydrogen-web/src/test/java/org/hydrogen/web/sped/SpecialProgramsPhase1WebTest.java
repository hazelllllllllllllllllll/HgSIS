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
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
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
import java.util.stream.Stream;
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
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.sped.SpedBehaviorMdrService;
import org.hydrogen.domain.sped.SpedDomainConfig;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.portals.PortalController;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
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
 * integration tests for Wave 11C Track D1-Web Special Programs Suite Phase 1:
 * <ul>
 *   <li>{@code /sped/deadlines} and {@code /sped/compliance} Compliance Deadlines Dashboard;</li>
 *   <li>{@code /sped/referrals}, direct referral creation, and Counseling MTSS referral 1-click ingest;</li>
 *   <li>REED/MET evaluation consent + MARSE 30-school-day clock + Tier-3A sealed psychological assessment
 *       ({@code 403} for non-Tier-3A, {@code 200} decrypted for Tier-3A);</li>
 *   <li>Structured IEP/504 plan sections + goal benchmarks + strict Tier-1 teacher isolation;</li>
 *   <li>7-element PWN draft + finalize + {@code en} PDF ({@code %PDF-}) + {@code ar} RTL print view
 *       ({@code dir="rtl"});</li>
 *   <li>MDR queue, 2-prong determination, and FBA/BIP behavior plan save;</li>
 *   <li>{@code /sped/settings} admin configuration;</li>
 *   <li>{@code /portal/students/{id}/special-programs} + Age-18 IDEA consent transfer-of-rights gate;</li>
 *   <li>CSRF enforcement, {@code Cache-Control: private, no-store}, FERPA {@code @AuditsStudentAccess}
 *       sweep, strict Teal Lock, zero inline styles/scripts/SVGs, and zero banned words.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = SpecialProgramsPhase1WebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "hydrogen.sped.clinical-notes.kek=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class SpecialProgramsPhase1WebTest {

    private static final String HOST = "sped-p1.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long schoolYearId;
    private static long directorUserId;
    private static long providerUserId;
    private static long teacherUserId;
    private static long parentGuardianId;

    private static long minorStudentId;
    private static long minorPlanId;
    private static long minorGoalId;
    private static long adultStudentId;
    private static long adultPlanId;
    private static long counselingReferralId;
    private static long disciplineIncidentId;
    private static long disciplineActionId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    SpedBehaviorMdrService behaviorMdrService;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_p1_web");
        dbOpsName = SharedSqlServer.createDatabase("sped_p1_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);

        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'sped-p1', N'Cedar Valley Schools')");
        schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Cedar High', N'05001')");
        schoolYearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        directorUserId = createUserWithRole(jdbc, "director@sped-p1.test", "Dana Director", "sped_director", null);
        providerUserId = createUserWithRole(jdbc, "slp@sped-p1.test", "Sam Provider", "related_service_provider", schoolId);
        teacherUserId = createUserWithRole(jdbc, "teacher@sped-p1.test", "Taylor Teacher", "teacher", schoolId);
        long parentUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent@sped-p1.test', N'Pat Parent', N'active')");
        long adultStudentUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'jordan18@sped-p1.test', N'Jordan Adult', N'active')");

        parentGuardianId = insert(jdbc,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) "
                        + "VALUES (" + parentUserId + ", N'Pat', N'Parent', N'parent@sped-p1.test')");

        minorStudentId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'SP1-MINOR-1', N'8800112233', N'8800112233', N'Avery', N'Bennett', N'09', '2012-03-14', N'active')
                """.formatted(schoolId));
        adultStudentId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'SP1-ADULT-1', N'8800112244', N'8800112244', N'Jordan', N'Adult', N'12', '2008-06-01', N'active')
                """.formatted(schoolId));

        for (long sid : new long[] {minorStudentId, adultStudentId}) {
            jdbc.sql("""
                    INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                    VALUES (?, ?, ?, N'09', 1, N'home', 1.00, '2026-08-25', N'active')
                    """).params(sid, schoolId, schoolYearId).update();
            jdbc.sql("""
                    INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with)
                    VALUES (?, ?, N'Mother', 1, 1)
                    """).params(sid, parentGuardianId).update();
        }

        PortalAccessService portalAccess = new PortalAccessService();
        portalAccess.linkStudentAccount(ds, directorUserId, adultStudentId, adultStudentUserId);
        // Grant FERPA viewing waiver so parent can view adult student's portal, while IDEA consent stays adult-student-only!
        portalAccess.grantAdultFerpaConsent(
                ds, adultStudentUserId, adultStudentId, parentGuardianId, "student_consent", null, "Viewing waiver");

        // Schedule teacher for minorStudentId so Tier-1 teacher isolation is verified.
        long courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                + districtId + ", " + schoolId + ", N'ENG1', N'English 9')");
        long sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) VALUES ("
                + schoolYearId + ", " + schoolId + ", " + courseId + ", N'01', 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, active) VALUES (?, ?, 1)")
                .params(sectionId, teacherUserId).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(minorStudentId, sectionId).update();

        minorPlanId = insert(jdbc, """
                INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, effective_on, annual_review_due_on, reeval_due_on, case_manager_user_id, primary_disability_code, lre_code)
                VALUES (%d, %d, N'iep', N'active', '2026-09-01', '2027-01-10', '2028-09-01', %d, N'SLD', N'LRE-80')
                """.formatted(minorStudentId, schoolId, directorUserId));
        jdbc.sql("""
                INSERT INTO dbo.plan_service_providers (support_plan_id, student_id, provider_user_id, discipline, starts_on, active)
                VALUES (?, ?, ?, N'slp', '2026-08-25', 1)
                """).params(minorPlanId, minorStudentId, providerUserId).update();
        jdbc.sql("INSERT INTO dbo.plan_accommodations (support_plan_id, category, description, applies_to_host_schools, active, sort_order) VALUES (?, N'testing', N'TIER1_VISIBLE_EXTENDED_TIME', 1, 1, 10)")
                .param(minorPlanId).update();
        minorGoalId = insert(jdbc, """
                INSERT INTO dbo.plan_goals (support_plan_id, domain, goal_text, baseline, target_criteria, active)
                VALUES (%d, N'Reading', N'TIER2_PRIVATE_READING_GOAL', N'60 wpm', N'95 wpm', 1)
                """.formatted(minorPlanId));

        adultPlanId = insert(jdbc, """
                INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, effective_on, annual_review_due_on, case_manager_user_id, primary_disability_code, lre_code)
                VALUES (%d, %d, N'iep', N'active', '2026-09-01', '2027-08-30', %d, N'OHI', N'LRE-80')
                """.formatted(adultStudentId, schoolId, directorUserId));

        // Seed a V030 Counseling MTSS referral ready for 1-click ingest into Special Education.
        counselingReferralId = insert(jdbc, """
                INSERT INTO dbo.counseling_support_referrals (student_id, school_id, school_year_id, referral_type, status, concern_summary, mtss_evidence_json, submitted_by_user_id)
                VALUES (%d, %d, %d, N'iep_evaluation', N'submitted', N'Persistent reading fluency gap after 12 weeks Tier 3 IRIP', N'{"tier":"3","weeks":12}', %d)
                """.formatted(minorStudentId, schoolId, schoolYearId, directorUserId));

        // Seed a V014 discipline incident + 10-day OSS removal to trigger an IDEA MDR.
        disciplineIncidentId = insert(jdbc, """
                INSERT INTO dbo.discipline_incidents (school_id, school_year_id, incident_number, occurred_on, location_code, behavior_code, severity, summary, reported_by_user_id)
                VALUES (%d, %d, N'INC-MDR-001', '2026-12-01', N'hallway', N'disruption', N'major', N'Repeated hallway disruption', %d)
                """.formatted(schoolId, schoolYearId, directorUserId));
        disciplineActionId = insert(jdbc, """
                INSERT INTO dbo.discipline_actions (incident_id, student_id, action_type, removal_days, starts_on, ends_on, decided_by_user_id)
                VALUES (%d, %d, N'out_of_school_suspension', 10.00, '2026-12-02', '2026-12-15', %d)
                """.formatted(disciplineIncidentId, minorStudentId, directorUserId));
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
    void allPhase1RoutesPassFerpaAccessLogSweep() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void endToEndPhase1ComplianceLifecycleAndSecurityBoundaries() throws Exception {
        Browser director = signedIn("director@sped-p1.test");
        Browser provider = signedIn("slp@sped-p1.test");
        Browser teacher = signedIn("teacher@sped-p1.test");
        JdbcClient jdbc = JdbcClient.create(ds);

        // 1. /sped/deadlines & /sped/compliance + headers
        HttpResponse<String> deadlines = director.get("/sped/deadlines");
        assertThat(deadlines.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(deadlines);
        assertThat(deadlines.body()).contains("Compliance and clocks").contains("Bennett, Avery");
        assertThat(director.get("/sped/compliance").statusCode()).isEqualTo(200);

        // 2. /sped/referrals + CSRF enforcement + Counseling MTSS 1-click ingest
        HttpResponse<String> refPage = director.get("/sped/referrals");
        assertThat(refPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(refPage);
        String dirCsrf = extractCsrf(refPage.body());

        // Missing CSRF is rejected with 403.
        assertThat(director.post("/sped/referrals", Map.of(
                "studentId", Long.toString(minorStudentId),
                "referralTrack", "idea_initial",
                "referralSource", "parent_request",
                "reasonSummary", "No CSRF attempt")).statusCode()).isEqualTo(403);

        // Ingest V030 Counseling MTSS referral via POST.
        HttpResponse<String> ingested = director.post(
                "/sped/referrals/ingest-counseling/" + counselingReferralId,
                Map.of("_csrf", dirCsrf, "receivedOn", "2026-11-10"));
        assertThat(ingested.statusCode()).isEqualTo(303);
        String counselingStatus = jdbc.sql("SELECT status FROM dbo.counseling_support_referrals WHERE id = ?")
                .param(counselingReferralId).query(String.class).single();
        assertThat(counselingStatus).isEqualTo("accepted_plan_started");

        // 3. Evaluation creation, consent + MARSE 30-day clock, Tier-3A sealed assessment (403 non-Tier-3A / 200 Tier-3A), Eligibility
        HttpResponse<String> createEval = director.post(
                "/students/" + minorStudentId + "/sped/evaluations",
                Map.of("_csrf", dirCsrf, "evaluationType", "initial_iep", "clockBasis", "mi_30_school_days"));
        assertThat(createEval.statusCode()).isEqualTo(303);
        long evalId = jdbc.sql("SELECT TOP (1) id FROM dbo.sped_evaluations WHERE student_id = ? ORDER BY id DESC")
                .param(minorStudentId).query(Long.class).single();

        HttpResponse<String> consentResp = director.post(
                "/students/" + minorStudentId + "/sped/evaluations/" + evalId + "/consent",
                Map.of("_csrf", dirCsrf, "parentConsentReceivedOn", "2026-11-12", "clockBasis", "mi_30_school_days"));
        assertThat(consentResp.statusCode()).isEqualTo(303);

        HttpResponse<String> evalPage = director.get("/students/" + minorStudentId + "/sped/evaluations/" + evalId);
        assertThat(evalPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(evalPage);
        assertThat(evalPage.body())
                .contains("MARSE 30-school-day evaluation clock")
                .contains("<progress");
        assertThat(extractTitle(evalPage.body())).doesNotContain("Avery").doesNotContain("Bennett");

        String sealedSecret = "SEALED_PSYCH_PROTOCOL_SECRET_884422";
        HttpResponse<String> addSealed = director.post(
                "/students/" + minorStudentId + "/sped/evaluations/" + evalId + "/assessments",
                Map.of(
                        "_csrf", dirCsrf,
                        "domain", "cognitive_psych",
                        "instrumentName", "WISC-V Clinical Protocol",
                        "administeredOn", "2026-11-20",
                        "status", "completed",
                        "tier3Sealed", "true",
                        "educationalSummary", "Cognitive profile reviewed by MET team.",
                        "sealedReportPlaintext", sealedSecret));
        assertThat(addSealed.statusCode()).isEqualTo(303);

        long assessmentId = jdbc.sql("SELECT TOP (1) id FROM dbo.sped_evaluation_assessments WHERE evaluation_id = ? ORDER BY id DESC")
                .param(evalId).query(Long.class).single();
        String storedCiphertext = jdbc.sql("SELECT report_ciphertext FROM dbo.sped_evaluation_assessments WHERE id = ?")
                .param(assessmentId).query(String.class).single();
        assertThat(storedCiphertext).isNotBlank().doesNotContain(sealedSecret);

        // Non-Tier-3A related_service_provider gets 200 on evaluation (ZERO tier--3 DOM) and 403 on sealed decryption!
        HttpResponse<String> providerEvalPage = provider.get("/students/" + minorStudentId + "/sped/evaluations/" + evalId);
        assertThat(providerEvalPage.statusCode()).isEqualTo(200);
        assertThat(providerEvalPage.body()).doesNotContain("tier--3").doesNotContain(sealedSecret);
        assertThat(provider.get(
                "/students/" + minorStudentId + "/sped/evaluations/" + evalId + "/assessments/" + assessmentId + "/sealed")
                .statusCode()).isEqualTo(403);

        // Tier-3A director gets 200 and sees decrypted sealed report!
        HttpResponse<String> dirSealed = director.get(
                "/students/" + minorStudentId + "/sped/evaluations/" + evalId + "/assessments/" + assessmentId + "/sealed");
        assertThat(dirSealed.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(dirSealed);
        assertThat(dirSealed.body()).contains(sealedSecret).contains("tier--3");

        HttpResponse<String> eligResp = director.post(
                "/students/" + minorStudentId + "/sped/evaluations/" + evalId + "/eligibility",
                Map.of(
                        "_csrf", dirCsrf,
                        "metCompletedOn", "2026-12-01",
                        "eligibilityOutcome", "eligible_iep",
                        "determinedPrimaryDisability", "SLD"));
        assertThat(eligResp.statusCode()).isEqualTo(303);

        // 4. Structured plan sections + goal benchmarks + strict Tier-1 teacher isolation
        String plaafpMarker = "STRUCTURED_PLAAFP_ACADEMIC_TIER2_ONLY";
        HttpResponse<String> secResp = director.post(
                "/students/" + minorStudentId + "/sped/plans/" + minorPlanId + "/sections",
                Map.of(
                        "_csrf", dirCsrf,
                        "lreGenEdPct", "82.50",
                        "esyRequired", "true",
                        "esyRationale", "Regression observed over summer break",
                        "specializedTransportationRequired", "true",
                        "plaafpAcademic", plaafpMarker,
                        "stateAssessmentPathway", "standard_with_accomm"));
        assertThat(secResp.statusCode()).isEqualTo(303);

        HttpResponse<String> benchResp = director.post(
                "/students/" + minorStudentId + "/sped/goals/" + minorGoalId + "/benchmarks",
                Map.of(
                        "_csrf", dirCsrf,
                        "supportPlanId", Long.toString(minorPlanId),
                        "sequenceNumber", "1",
                        "benchmarkText", "TIER2_BENCHMARK_OBJECTIVE_Q2",
                        "targetCriteria", "80 wpm with 95% accuracy",
                        "targetDate", "2027-01-20"));
        assertThat(benchResp.statusCode()).isEqualTo(303);

        HttpResponse<String> dirStudentSped = director.get("/students/" + minorStudentId + "/sped?planId=" + minorPlanId);
        assertThat(dirStudentSped.statusCode()).isEqualTo(200);
        assertThat(dirStudentSped.body())
                .contains(plaafpMarker)
                .contains("TIER2_BENCHMARK_OBJECTIVE_Q2");

        // Tier-1 classroom teacher sees ONLY Accommodations and ZERO Tier-2/3 Phase 1 sections or PWNs!
        HttpResponse<String> teacherSped = teacher.get("/students/" + minorStudentId + "/sped");
        assertThat(teacherSped.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(teacherSped);
        assertThat(teacherSped.body())
                .contains("TIER1_VISIBLE_EXTENDED_TIME")
                .doesNotContain(plaafpMarker)
                .doesNotContain("TIER2_BENCHMARK_OBJECTIVE_Q2")
                .doesNotContain("TIER2_PRIVATE_READING_GOAL")
                .doesNotContain("Prior Written Notices")
                .doesNotContain("tier--3");

        // 5. 7-element PWN draft + finalize + en PDF (%PDF-) + ar RTL print view (dir="rtl")
        Map<String, String> enPwnForm = new LinkedHashMap<>();
        enPwnForm.put("_csrf", dirCsrf);
        enPwnForm.put("supportPlanId", Long.toString(minorPlanId));
        enPwnForm.put("noticeActionCategory", "annual_iep_revision");
        enPwnForm.put("languageCode", "en");
        enPwnForm.put("actionProposedOrRefused", "Continue specialized reading instruction and testing accommodations.");
        enPwnForm.put("explanationWhy", "Student benefits from structured literacy support.");
        enPwnForm.put("evaluationBasis", "MET evaluation and reading fluency probes.");
        enPwnForm.put("otherOptionsConsidered", "General education only was rejected due to fluency gap.");
        enPwnForm.put("otherRelevantFactors", "Parent supports current accommodation set.");
        enPwnForm.put("safeguardsStatement", "Procedural safeguards under IDEA 34 CFR 300.504 are enclosed.");
        enPwnForm.put("parentAssistanceContacts", "Cedar Valley Special Education Desk and Michigan Alliance for Families.");
        assertThat(director.post("/students/" + minorStudentId + "/sped/pwn", enPwnForm).statusCode()).isEqualTo(303);
        long enPwnId = jdbc.sql("SELECT TOP (1) id FROM dbo.sped_prior_written_notices WHERE student_id = ? AND language_code = N'en' ORDER BY id DESC")
                .param(minorStudentId).query(Long.class).single();

        assertThat(director.post("/students/" + minorStudentId + "/sped/pwn/" + enPwnId + "/finalize",
                Map.of("_csrf", dirCsrf, "deliveryMethod", "portal", "deliverToPortal", "true"))
                .statusCode()).isEqualTo(303);

        HttpResponse<byte[]> enPdf = director.getBytes("/students/" + minorStudentId + "/sped/pwn/" + enPwnId + "/pdf");
        assertThat(enPdf.statusCode()).isEqualTo(200);
        assertThat(enPdf.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("application/pdf"));
        assertThat(enPdf.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(new String(enPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        Map<String, String> arPwnForm = new LinkedHashMap<>(enPwnForm);
        arPwnForm.put("languageCode", "ar");
        arPwnForm.put("actionProposedOrRefused", "استمرار خدمات التعليم الخاص وتعديلات الاختبارات.");
        assertThat(director.post("/students/" + minorStudentId + "/sped/pwn", arPwnForm).statusCode()).isEqualTo(303);
        long arPwnId = jdbc.sql("SELECT TOP (1) id FROM dbo.sped_prior_written_notices WHERE student_id = ? AND language_code = N'ar' ORDER BY id DESC")
                .param(minorStudentId).query(Long.class).single();
        assertThat(director.post("/students/" + minorStudentId + "/sped/pwn/" + arPwnId + "/finalize",
                Map.of("_csrf", dirCsrf, "deliveryMethod", "portal", "deliverToPortal", "true"))
                .statusCode()).isEqualTo(303);

        // Arabic PWN /pdf redirects 303 to UTF-8 RTL /print view!
        HttpResponse<String> arPdfRedirect = director.get("/students/" + minorStudentId + "/sped/pwn/" + arPwnId + "/pdf");
        assertThat(arPdfRedirect.statusCode()).isEqualTo(303);
        assertThat(arPdfRedirect.headers().firstValue("Location"))
                .hasValue("/students/" + minorStudentId + "/sped/pwn/" + arPwnId + "/print");

        HttpResponse<String> arPrint = director.get("/students/" + minorStudentId + "/sped/pwn/" + arPwnId + "/print");
        assertThat(arPrint.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(arPrint);
        assertThat(arPrint.body())
                .contains("dir=\"rtl\"")
                .contains("sped-print-body--rtl")
                .contains("استمرار خدمات التعليم الخاص");

        // 6. MDR queue & 2-prong determination + FBA/BIP
        var mdrStatus = behaviorMdrService.onDisciplineRemovalRecorded(
                ds, directorUserId, minorStudentId, schoolId, schoolYearId,
                disciplineIncidentId, disciplineActionId, new BigDecimal("10.00"), LocalDate.of(2026, 12, 2));
        assertThat(mdrStatus).isPresent();
        long mdrId = mdrStatus.get().openMdrId();

        HttpResponse<String> mdrQueue = director.get("/sped/mdr");
        assertThat(mdrQueue.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(mdrQueue);
        assertThat(mdrQueue.body()).contains("10.00 days").contains("Bennett, Avery");

        HttpResponse<String> mdrDetail = director.get("/students/" + minorStudentId + "/sped/mdr/" + mdrId);
        assertThat(mdrDetail.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(mdrDetail);
        assertThat(mdrDetail.body()).contains("Prong 1").contains("Prong 2");

        HttpResponse<String> mdrDet = director.post(
                "/students/" + minorStudentId + "/sped/mdr/" + mdrId + "/determine",
                Map.of(
                        "_csrf", dirCsrf,
                        "mdrHeldOn", "2026-12-08",
                        "prong1CausedByDisability", "true",
                        "prong2FailureToImplement", "false",
                        "determinationRationale", "Conduct had a direct relationship to documented disability.",
                        "specialCircumstanceIaes", "none"));
        assertThat(mdrDet.statusCode()).isEqualTo(303);

        HttpResponse<String> bipSave = director.post(
                "/students/" + minorStudentId + "/sped/plans/" + minorPlanId + "/behavior-plans",
                Map.of(
                        "_csrf", dirCsrf,
                        "planKind", "fba_bip",
                        "status", "active",
                        "hypothesizedFunction", "Escape from demanding written tasks",
                        "preventionStrategies", "Chunk instructions and provide quiet break pass",
                        "returnToMdrId", Long.toString(mdrId)));
        assertThat(bipSave.statusCode()).isEqualTo(303);

        // 7. /sped/settings (200 for director, 403 for teacher, POST updates settings)
        assertThat(teacher.get("/sped/settings").statusCode()).isEqualTo(403);
        HttpResponse<String> settingsPage = director.get("/sped/settings");
        assertThat(settingsPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(settingsPage);
        assertThat(director.post("/sped/settings", Map.ofEntries(
                Map.entry("_csrf", dirCsrf),
                Map.entry("referralResponseSchoolDays", "10"),
                Map.entry("evalConsentSchoolDays", "30"),
                Map.entry("evalFederalCalendarDays", "60"),
                Map.entry("annualReviewWarnDays", "30"),
                Map.entry("annualReviewEarlyWarnDays", "60"),
                Map.entry("triennialWarnDays", "90"),
                Map.entry("mdrApproachingRemovalDays", "7.00"),
                Map.entry("mdrTriggerRemovalDays", "10.00"),
                Map.entry("transitionMinAge", "14"),
                Map.entry("allowPortalEsignature", "true"),
                Map.entry("elProgramEnabled", "true"),
                Map.entry("stabilityLiaisonEnabled", "true"),
                Map.entry("giftedTitleIEnabled", "true"))).statusCode()).isEqualTo(303);

        // 8. Parent/Student Portal Special Programs + Age-18 Transfer of Rights consent gate
        Browser parent = signedIn("parent@sped-p1.test");
        Browser adultStudent = signedIn("jordan18@sped-p1.test");

        HttpResponse<String> portalOverview = parent.get("/portal/students/" + minorStudentId);
        assertThat(portalOverview.statusCode()).isEqualTo(200);
        assertThat(portalOverview.body()).contains("/portal/students/" + minorStudentId + "/special-programs");

        HttpResponse<String> portalSped = parent.get("/portal/students/" + minorStudentId + "/special-programs");
        assertThat(portalSped.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(portalSped);
        assertThat(extractTitle(portalSped.body())).doesNotContain("Avery").doesNotContain("Bennett");
        assertThat(portalSped.body())
                .contains("PWN-" + enPwnId)
                .doesNotContain(sealedSecret)
                .doesNotContain("tier--3");

        HttpResponse<String> portalPwnPrint = parent.get(
                "/portal/students/" + minorStudentId + "/special-programs/pwn/" + enPwnId + "/print");
        assertThat(portalPwnPrint.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(portalPwnPrint);

        String parentCsrf = extractCsrf(portalSped.body());
        // Missing CSRF rejected with 403.
        assertThat(parent.post("/portal/students/" + minorStudentId + "/special-programs/consents/sign", Map.of(
                "consentPurpose", "annual_iep_ack",
                "decision", "consented",
                "typedSignatureName", "Pat Parent",
                "documentText", "I consent.")).statusCode()).isEqualTo(403);

        // Parent signs minor student consent (303).
        assertThat(parent.post("/portal/students/" + minorStudentId + "/special-programs/consents/sign", Map.of(
                "_csrf", parentCsrf,
                "consentPurpose", "annual_iep_ack",
                "supportPlanId", Long.toString(minorPlanId),
                "decision", "consented",
                "typedSignatureName", "Pat Parent",
                "documentText", "I give consent to the annual IEP review.")).statusCode()).isEqualTo(303);

        // Age-18 gate: parent CANNOT sign IDEA consent for 18+ student even with FERPA viewing waiver (403)!
        assertThat(parent.post("/portal/students/" + adultStudentId + "/special-programs/consents/sign", Map.of(
                "_csrf", parentCsrf,
                "consentPurpose", "annual_iep_ack",
                "supportPlanId", Long.toString(adultPlanId),
                "decision", "consented",
                "typedSignatureName", "Pat Parent",
                "documentText", "Unauthorized parent signature for adult student.")).statusCode()).isEqualTo(403);

        // Adult student (18+) CAN view and sign their own IDEA consent (303)!
        HttpResponse<String> adultPortalSped = adultStudent.get("/portal/students/" + adultStudentId + "/special-programs");
        assertThat(adultPortalSped.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(adultPortalSped);
        assertThat(adultPortalSped.body()).contains("Adult student rights active");
        String adultCsrf = extractCsrf(adultPortalSped.body());
        assertThat(adultStudent.post("/portal/students/" + adultStudentId + "/special-programs/consents/sign", Map.of(
                "_csrf", adultCsrf,
                "consentPurpose", "annual_iep_ack",
                "supportPlanId", Long.toString(adultPlanId),
                "decision", "consented",
                "typedSignatureName", "Jordan Adult",
                "documentText", "I consent as an adult student under 34 CFR 300.520.")).statusCode()).isEqualTo(303);
    }

    @Test
    void phase1TemplatesObeyZeroBannedWordsZeroInlineStylesZeroSvgsAndTealLock() throws Exception {
        List<Path> spedFiles;
        try (Stream<Path> walk = Files.walk(Path.of("src/main/jte/sped"))) {
            spedFiles = walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".jte")).toList();
        }
        List<Path> allTargets = new ArrayList<>(spedFiles);
        allTargets.add(Path.of("src/main/jte/portals/special_programs.jte"));
        allTargets.add(Path.of("src/main/jte/portals/student.jte"));

        Set<String> tealAllowed = Set.of(
                "student_sped.jte", "clinical_notes.jte", "evaluation.jte",
                "stability_index.jte", "stability_detail.jte");
        for (Path file : allTargets) {
            String src = Files.readString(file);
            String lower = src.toLowerCase(Locale.ROOT);
            assertThat(INLINE_STYLE_ATTR.matcher(src).find()).as("zero style= in %s", file).isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(src).find()).as("zero on*= in %s", file).isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(src).find()).as("zero inline <script> in %s", file).isFalse();
            assertThat(lower).as("zero <svg in %s", file).doesNotContain("<svg");
            for (String banned : BANNED_WORDS) {
                assertThat(lower).as("%s must not contain '%s'", file, banned)
                        .doesNotContain(banned.toLowerCase(Locale.ROOT));
            }
            if (!tealAllowed.contains(file.getFileName().toString())) {
                assertThat(lower).as("strict teal lock in %s", file)
                        .doesNotContain("tier--3")
                        .doesNotContain("sped-banner--teal")
                        .doesNotContain("007278")
                        .doesNotContain("teal");
            }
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

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<byte[]> getBytes(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "application/pdf");
            applyCookies(req);
            HttpResponse<byte[]> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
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
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, schoolId).update();
        return userId;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "sped-p1",
                "Cedar Valley Schools",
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
        PortalsDomainConfig.class,
        StudentScopeService.class,
        SpedWeb.class,
        SpedController.class,
        SpedComplianceController.class,
        SpedBehaviorMdrController.class,
        SpedSettingsController.class,
        SpedPortalController.class,
        PortalController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        PortalsDomainConfig.PortalClockOverride portalClockOverride() {
            return new PortalsDomainConfig.PortalClockOverride(
                    Clock.fixed(Instant.parse("2026-12-14T04:30:00Z"), PortalAccessService.DISTRICT_ZONE));
        }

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
