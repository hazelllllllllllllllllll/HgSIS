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
import java.time.Clock;
import java.time.LocalDate;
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
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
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
import org.hydrogen.web.ui.shell.ShellNavigation;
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
 * integration tests for Wave 13 Track S2-Web Special Programs Suite Phase 2:
 * <ul>
 *   <li>Related-service provider assignment, individual and multi-student group session logging,
 *       soft-voiding, prescribed-vs-delivered compliance variance %, and clinical supervisor co-sign
 *       (with self-cosign blocked);</li>
 *   <li>Grading-period IEP goal progress entry, batch publish to Family Portal, staff {@code %PDF-}
 *       download, and Family Portal {@code %PDF-} download recording {@code guardian_viewed_at}
 *       (while blocking {@code no_contact} guardians);</li>
 *   <li>Teacher Tier-1 "My Students' Accommodations" read-receipt queue (strictly Tier-1, zero Tier-2/3
 *       data), 1-click acknowledge, and Case-Manager / Director compliance audit matrix;</li>
 *   <li>Michigan SBS / Medicaid parent consent ledger, draft claim batch creation, immutable finalization,
 *       and local zero-egress 837P CSV and JSON attachment downloads;</li>
 *   <li>FERPA {@code @AuditsStudentAccess} sweep, permission-gated {@link ShellNavigation}, strict Teal Lock,
 *       zero banned words, zero inline styles/scripts/SVGs, and zero {@code <td>} visible inputs.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = SpecialProgramsPhase2WebTest.TestApp.class,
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
class SpecialProgramsPhase2WebTest {

    private static final String HOST = "sped-p2.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

    // Mathematically valid 10-digit Luhn NPIs (prefix 80840 sum = 24)
    private static final String DISTRICT_NPI = "1234567893";
    private static final String SLP_NPI = "1245319599";
    private static final String SUPERVISED_OT_NPI = "1003000126";
    private static final String SUPERVISOR_TYPE1_NPI = "1003000142";
    private static final String PHYSICIAN_NPI = "1003000134";

    private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern RAW_HEX_COLOR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");
    private static final Pattern TD_VISIBLE_INPUT = Pattern.compile(
            "<td[^>]*>(?:(?!</td).)*(<select\\b|<textarea\\b|<input\\b(?![^>]*type\\s*=\\s*\"hidden\"))",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long schoolYearId;
    private static long gradingPeriodId;
    private static long sectionId;

    private static long directorUserId;
    private static long slpProviderUserId;
    private static long cotaProviderUserId;
    private static long teacherUserId;

    private static long studentAId;
    private static long studentBId;
    private static long planAId;
    private static long planBId;
    private static long slpMinutesAId;
    private static long slpMinutesBId;
    private static long otMinutesAId;
    private static long goalAId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_p2_web");
        dbOpsName = SharedSqlServer.createDatabase("sped_p2_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);
        jdbc.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1").update();

        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'sped-p2', N'Maple Creek Schools')");
        schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Maple Creek High', N'06001')");
        schoolYearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '" + TODAY.minusDays(90) + "', '" + TODAY.plusDays(180) + "', 1)");
        gradingPeriodId = insert(jdbc, "INSERT INTO dbo.grading_periods (school_year_id, school_id, code, name, starts_on, ends_on, status) "
                + "VALUES (" + schoolYearId + ", " + schoolId + ", N'Q1', N'Quarter 1', '"
                + TODAY.minusDays(45) + "', '" + TODAY.plusDays(15) + "', N'open')");

        directorUserId = createUserWithRole(jdbc, "director@sped-p2.test", "Jordan Director", "special_programs_director", null);
        slpProviderUserId = createUserWithRole(jdbc, "slp@sped-p2.test", "Sasha SLP", "related_service_provider", schoolId);
        cotaProviderUserId = createUserWithRole(jdbc, "cota@sped-p2.test", "Taylor COTA", "related_service_provider", schoolId);
        teacherUserId = createUserWithRole(jdbc, "teacher@sped-p2.test", "Riley Teacher", "teacher", schoolId);

        // Grant sped.service_cosign to COTA on a custom role solely to prove self-cosign is still rejected (422)!
        long selfCosignRoleId = insert(jdbc, """
                INSERT INTO dbo.roles (role_key, name, description, built_in, reach, scope_rule, assignable_by)
                VALUES (N'p2_self_cosign_check', N'Self Cosign Test', N'Verifies self-cosign guard', 0, N'none', N'either', N'district_admins')
                """);
        jdbc.sql("INSERT INTO dbo.role_permissions (role_id, permission_key) VALUES (?, N'sped.service_cosign')")
                .param(selfCosignRoleId).update();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(cotaProviderUserId, selfCosignRoleId, schoolId).update();

        long guardianUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent@sped-p2.test', N'Jamie Parent', N'active')");
        long noContactUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'blocked@sped-p2.test', N'Blocked Guardian', N'active')");

        long guardianId = insert(jdbc,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                        + guardianUserId + ", N'Jamie', N'Parent', N'parent@sped-p2.test')");
        long noContactGuardianId = insert(jdbc,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                        + noContactUserId + ", N'Blocked', N'Guardian', N'blocked@sped-p2.test')");

        studentAId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'SP2-WEB-01', N'9100112233', N'9100112233', N'Avery', N'Mercer', N'08', '%s', N'active')
                """.formatted(schoolId, TODAY.minusYears(13)));
        studentBId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'SP2-WEB-02', N'9100112244', N'9100112244', N'Devon', N'Hollis', N'09', '%s', N'active')
                """.formatted(schoolId, TODAY.minusYears(14)));

        for (long sid : new long[] {studentAId, studentBId}) {
            jdbc.sql("""
                    INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                    VALUES (?, ?, ?, N'08', 1, N'home', 1.00, ?, N'active')
                    """).params(sid, schoolId, schoolYearId, Date.valueOf(TODAY.minusDays(80))).update();
        }
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                VALUES (?, ?, N'Mother', 1, 1, N'[]')
                """).params(studentAId, guardianId).update();
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                VALUES (?, ?, N'Other', 1, 0, N'["no_contact"]')
                """).params(studentAId, noContactGuardianId).update();

        // Schedule classroom teacher ONLY for studentA (not studentB)
        long courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                + districtId + ", " + schoolId + ", N'ENG8', N'English 8')");
        sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) VALUES ("
                + schoolYearId + ", " + schoolId + ", " + courseId + ", N'01', 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, starts_on, active) VALUES (?, ?, ?, 1)")
                .params(sectionId, teacherUserId, Date.valueOf(TODAY.minusDays(60))).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(studentAId, sectionId, Date.valueOf(TODAY.minusDays(60))).update();

        // Active IEPs with Tier-1 accommodations, Tier-2 goals, and prescribed service minutes
        planAId = insert(jdbc, """
                INSERT INTO dbo.support_plans (student_id, school_id, school_year_id, plan_type, status, effective_on, annual_review_due_on, case_manager_user_id, primary_disability_code, lre_code, parent_consent_status)
                VALUES (%d, %d, %d, N'iep', N'active', '%s', '%s', %d, N'SLD_T2_SECRET', N'LRE-80', N'consented')
                """.formatted(studentAId, schoolId, schoolYearId, TODAY.minusDays(60), TODAY.plusDays(240), directorUserId));
        planBId = insert(jdbc, """
                INSERT INTO dbo.support_plans (student_id, school_id, school_year_id, plan_type, status, effective_on, annual_review_due_on, case_manager_user_id, primary_disability_code, lre_code, parent_consent_status)
                VALUES (%d, %d, %d, N'iep', N'active', '%s', '%s', %d, N'OHI', N'LRE-80', N'consented')
                """.formatted(studentBId, schoolId, schoolYearId, TODAY.minusDays(60), TODAY.plusDays(240), directorUserId));

        jdbc.sql("""
                INSERT INTO dbo.plan_accommodations (support_plan_id, category, description, applies_to_host_schools, active, sort_order)
                VALUES (?, N'testing', N'TIER1_READ_ALOUD_EXTENDED_TIME', 1, 1, 10)
                """).param(planAId).update();
        goalAId = insert(jdbc, """
                INSERT INTO dbo.plan_goals (support_plan_id, goal_number, domain, goal_text, baseline, target_criteria, active, sort_order)
                VALUES (%d, 1, N'Reading Fluency', N'TIER2_GOAL_SECRET_TEXT_95_WPM', N'62 wpm', N'95 wpm across 4 probes', 1, 10)
                """.formatted(planAId));

        slpMinutesAId = insert(jdbc, """
                INSERT INTO dbo.plan_service_minutes (support_plan_id, service_type, provider_role, minutes_per_period, frequency_unit, setting, active, provider_discipline, default_cpt_code)
                VALUES (%d, N'Speech-Language Therapy', N'SLP', 60.00, N'week', N'Therapy room', 1, N'slp', N'92507')
                """.formatted(planAId));
        slpMinutesBId = insert(jdbc, """
                INSERT INTO dbo.plan_service_minutes (support_plan_id, service_type, provider_role, minutes_per_period, frequency_unit, setting, active, provider_discipline, default_cpt_code)
                VALUES (%d, N'Speech-Language Therapy', N'SLP', 60.00, N'week', N'Therapy room', 1, N'slp', N'92507')
                """.formatted(planBId));
        otMinutesAId = insert(jdbc, """
                INSERT INTO dbo.plan_service_minutes (support_plan_id, service_type, provider_role, minutes_per_period, frequency_unit, setting, active, provider_discipline, default_cpt_code)
                VALUES (%d, N'Occupational Therapy', N'COTA', 60.00, N'week', N'Therapy room', 1, N'ot', N'97530')
                """.formatted(planAId));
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
    void allPhase2RoutesPassFerpaAccessLogSweep() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void shellNavigationGatesPhase2LinksAndHidesSpedFromTeachers() {
        ShellNavigation nav = new ShellNavigation(new HomeReachService(new StudentScopeService()));

        ShellNavigation.NavigationView teacherNav = nav.forUser(ds, teacherUserId);
        assertThat(teacherNav.allModules()).noneMatch(m -> "sped".equals(m.id()));

        ShellNavigation.NavigationView directorNav = nav.forUser(ds, directorUserId);
        ShellNavigation.NavModule spedMod = directorNav.allModules().stream()
                .filter(m -> "sped".equals(m.id()))
                .findFirst()
                .orElseThrow();
        assertThat(spedMod.href()).isEqualTo("/sped");
        assertThat(spedMod.features()).extracting(ShellNavigation.NavLink::href)
                .contains("/sped", "/sped/services", "/sped/services/cosign", "/sped/progress", "/sped/medicaid");
        assertThat(spedMod.reports()).extracting(ShellNavigation.NavLink::href)
                .contains("/sped/accommodations/audit");
    }

    @Test
    void endToEndPhase2ServiceDeliveryCosignProgressPortalReceiptsAndMedicaid() throws Exception {
        Browser director = signedIn("director@sped-p2.test");
        Browser slp = signedIn("slp@sped-p2.test");
        Browser cota = signedIn("cota@sped-p2.test");
        Browser teacher = signedIn("teacher@sped-p2.test");
        Browser parent = signedIn("parent@sped-p2.test");
        Browser blockedParent = signedIn("blocked@sped-p2.test");
        JdbcClient jdbc = JdbcClient.create(ds);

        // ---- 1. Provider assignments + Service Delivery single/group capture + void + variance + co-sign ----
        HttpResponse<String> dirServices0 = director.get("/sped/services");
        assertThat(dirServices0.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(dirServices0);
        assertThat(extractTitle(dirServices0.body())).doesNotContain("Avery").doesNotContain("Mercer");
        String dirCsrf = extractCsrf(dirServices0.body());

        // Teacher gets 403 on service delivery desk, co-sign queue, progress desk, audit, and Medicaid desk.
        assertThat(teacher.get("/sped/services").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/sped/services/cosign").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/sped/progress").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/sped/accommodations/audit").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/sped/medicaid").statusCode()).isEqualTo(403);

        // Assign independent SLP (planA + planB) and supervised COTA (planA, supervisor = directorUserId)
        assertThat(director.post("/students/" + studentAId + "/sped/plans/" + planAId + "/providers", Map.of(
                "_csrf", dirCsrf,
                "planServiceMinutesId", Long.toString(slpMinutesAId),
                "providerUserId", Long.toString(slpProviderUserId),
                "discipline", "slp",
                "providerNpi", SLP_NPI,
                "startsOn", TODAY.minusDays(20).toString())).statusCode()).isEqualTo(303);
        assertThat(director.post("/students/" + studentBId + "/sped/plans/" + planBId + "/providers", Map.of(
                "_csrf", dirCsrf,
                "planServiceMinutesId", Long.toString(slpMinutesBId),
                "providerUserId", Long.toString(slpProviderUserId),
                "discipline", "slp",
                "providerNpi", SLP_NPI,
                "startsOn", TODAY.minusDays(20).toString())).statusCode()).isEqualTo(303);
        assertThat(director.post("/students/" + studentAId + "/sped/plans/" + planAId + "/providers", Map.of(
                "_csrf", dirCsrf,
                "planServiceMinutesId", Long.toString(otMinutesAId),
                "providerUserId", Long.toString(cotaProviderUserId),
                "discipline", "ot",
                "providerNpi", SUPERVISED_OT_NPI,
                "requiresCosign", "true",
                "supervisorUserId", Long.toString(directorUserId),
                "startsOn", TODAY.minusDays(20).toString())).statusCode()).isEqualTo(303);
        assertThat(director.post("/students/" + studentAId + "/sped/plans/" + planAId + "/providers", Map.of(
                "_csrf", dirCsrf,
                "planServiceMinutesId", Long.toString(otMinutesAId),
                "providerUserId", Long.toString(directorUserId),
                "discipline", "ot",
                "providerNpi", SUPERVISOR_TYPE1_NPI,
                "startsOn", TODAY.minusDays(20).toString())).statusCode()).isEqualTo(303);

        HttpResponse<String> slpServicesPage = slp.get("/sped/services");
        assertThat(slpServicesPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(slpServicesPage);
        String slpCsrf = extractCsrf(slpServicesPage.body());

        // Missing CSRF on session POST is rejected with 403.
        assertThat(slp.post("/sped/services/sessions", Map.of(
                "supportPlanId", Long.toString(planAId),
                "planServiceMinutesId", Long.toString(slpMinutesAId),
                "sessionDate", TODAY.minusDays(3).toString(),
                "deliveredMinutes", "30.00")).statusCode()).isEqualTo(403);

        // Individual SLP session (30 min, 92507)
        assertThat(slp.post("/sped/services/sessions", Map.ofEntries(
                Map.entry("_csrf", slpCsrf),
                Map.entry("supportPlanId", Long.toString(planAId)),
                Map.entry("planServiceMinutesId", Long.toString(slpMinutesAId)),
                Map.entry("sessionDate", TODAY.minusDays(3).toString()),
                Map.entry("startTimeLocal", "09:00"),
                Map.entry("endTimeLocal", "09:30"),
                Map.entry("deliveryMode", "individual"),
                Map.entry("sessionStatus", "delivered"),
                Map.entry("deliveredMinutes", "30.00"),
                Map.entry("cptHcpcsCode", "92507"),
                Map.entry("icd10Code", "F80.9"),
                Map.entry("sessionNote", "Individual articulation drills"))).statusCode()).isEqualTo(303);

        // Multi-student group SLP session (studentA + studentB, 15 min each, group CPT 92508)
        List<Map.Entry<String, String>> groupForm = List.of(
                Map.entry("_csrf", slpCsrf),
                Map.entry("sessionDate", TODAY.minusDays(2).toString()),
                Map.entry("startTimeLocal", "11:00"),
                Map.entry("endTimeLocal", "11:15"),
                Map.entry("deliveryMode", "small_group"),
                Map.entry("selectedServiceKeys", planAId + ":" + slpMinutesAId),
                Map.entry("selectedServiceKeys", planBId + ":" + slpMinutesBId),
                Map.entry("status_" + slpMinutesAId, "delivered"),
                Map.entry("minutes_" + slpMinutesAId, "15.00"),
                Map.entry("cpt_" + slpMinutesAId, "92508"),
                Map.entry("icd10_" + slpMinutesAId, "F80.9"),
                Map.entry("note_" + slpMinutesAId, "Pragmatics group A"),
                Map.entry("status_" + slpMinutesBId, "delivered"),
                Map.entry("minutes_" + slpMinutesBId, "15.00"),
                Map.entry("cpt_" + slpMinutesBId, "92508"),
                Map.entry("icd10_" + slpMinutesBId, "F80.9"),
                Map.entry("note_" + slpMinutesBId, "Pragmatics group B"));
        assertThat(slp.postMulti("/sped/services/sessions", groupForm).statusCode()).isEqualTo(303);

        // Log a duplicate session and soft-void it
        assertThat(slp.post("/sped/services/sessions", Map.of(
                "_csrf", slpCsrf,
                "supportPlanId", Long.toString(planAId),
                "planServiceMinutesId", Long.toString(slpMinutesAId),
                "sessionDate", TODAY.minusDays(1).toString(),
                "deliveryMode", "individual",
                "sessionStatus", "delivered",
                "deliveredMinutes", "15.00",
                "sessionNote", "Duplicate to void")).statusCode()).isEqualTo(303);
        long voidTargetId = jdbc.sql(
                "SELECT TOP (1) id FROM dbo.sped_service_delivery_sessions WHERE session_note = N'Duplicate to void' ORDER BY id DESC")
                .query(Long.class).single();
        assertThat(slp.post("/sped/services/sessions/" + voidTargetId + "/void", Map.of(
                "_csrf", slpCsrf,
                "voidReason", "Duplicate entry")).statusCode()).isEqualTo(303);

        // Compliance variance: 30 + 15 = 45 / 60 = 75.00% (voided excluded!)
        HttpResponse<String> slpAfter = slp.get("/sped/services");
        assertThat(slpAfter.statusCode()).isEqualTo(200);
        assertThat(slpAfter.body())
                .contains("75.00%")
                .contains("45.00 min")
                .contains("<progress");

        // Supervised COTA logs 23 min OT session (97530 -> 2.00 timed units, pending_cosign)
        String cotaCsrf = extractCsrf(cota.get("/sped/services").body());
        assertThat(cota.post("/sped/services/sessions", Map.ofEntries(
                Map.entry("_csrf", cotaCsrf),
                Map.entry("supportPlanId", Long.toString(planAId)),
                Map.entry("planServiceMinutesId", Long.toString(otMinutesAId)),
                Map.entry("sessionDate", TODAY.minusDays(1).toString()),
                Map.entry("startTimeLocal", "13:00"),
                Map.entry("endTimeLocal", "13:23"),
                Map.entry("deliveryMode", "individual"),
                Map.entry("sessionStatus", "delivered"),
                Map.entry("deliveredMinutes", "23.00"),
                Map.entry("cptHcpcsCode", "97530"),
                Map.entry("icd10Code", "F82"),
                Map.entry("sessionNote", "Fine motor therapy"))).statusCode()).isEqualTo(303);
        long otSessionId = jdbc.sql(
                "SELECT TOP (1) id FROM dbo.sped_service_delivery_sessions WHERE plan_service_minutes_id = ? ORDER BY id DESC")
                .param(otMinutesAId).query(Long.class).single();

        // Self-cosign MUST be blocked (422) even when COTA holds sped.service_cosign!
        assertThat(cota.post("/sped/services/sessions/" + otSessionId + "/cosign", Map.of(
                "_csrf", cotaCsrf,
                "decision", "approve",
                "supervisorNote", "Self approval attempt")).statusCode()).isEqualTo(422);

        // Supervisor views co-sign queue and approves OT session
        HttpResponse<String> cosignPage = director.get("/sped/services/cosign");
        assertThat(cosignPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(cosignPage);
        assertThat(cosignPage.body()).contains("Mercer, Avery").contains("97530");

        assertThat(director.post("/sped/services/sessions/" + otSessionId + "/cosign", Map.of(
                "_csrf", dirCsrf,
                "decision", "approve",
                "supervisorNote", "Clinical note reviewed and co-signed")).statusCode()).isEqualTo(303);
        String cosignStatus = jdbc.sql("SELECT cosign_status FROM dbo.sped_service_delivery_sessions WHERE id = ?")
                .param(otSessionId).query(String.class).single();
        assertThat(cosignStatus).isEqualTo("cosigned");

        // ---- 2. Grading-period Goal Progress + Batch Publish + Staff & Portal %PDF- + guardian_viewed_at ----
        HttpResponse<String> progressPage = director.get("/sped/progress?gradingPeriodId=" + gradingPeriodId);
        assertThat(progressPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(progressPage);
        assertThat(progressPage.body()).contains("Goal progress reports").contains("Q1");

        assertThat(director.post("/students/" + studentAId + "/sped/plans/" + planAId + "/progress", Map.of(
                "_csrf", dirCsrf,
                "gradingPeriodId", Long.toString(gradingPeriodId),
                "status", "ready",
                "planGoalId", Long.toString(goalAId),
                "progressCode", "sufficient_progress",
                "probeScoreValue", "82.50",
                "probeScoreUnit", "wpm",
                "narrative", "Steady fluency gains across biweekly reading probes.")).statusCode()).isEqualTo(303);

        long reportId = jdbc.sql("SELECT TOP (1) id FROM dbo.sped_goal_progress_reports WHERE support_plan_id = ? ORDER BY id DESC")
                .param(planAId).query(Long.class).single();

        // Batch publish to Family Portal
        assertThat(director.post("/sped/progress/publish-batch", Map.of(
                "_csrf", dirCsrf,
                "schoolId", Long.toString(schoolId),
                "gradingPeriodId", Long.toString(gradingPeriodId),
                "languageCode", "en")).statusCode()).isEqualTo(303);

        // Staff PDF download returns valid %PDF- bytes
        HttpResponse<byte[]> staffPdf = director.getBytes(
                "/students/" + studentAId + "/sped/progress/" + reportId + "/pdf?lang=en");
        assertThat(staffPdf.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(staffPdf);
        assertThat(staffPdf.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("application/pdf"));
        assertThat(new String(staffPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Family Portal shows published report AND downloads %PDF- recording guardian_viewed_at!
        HttpResponse<String> portalPage = parent.get("/portal/students/" + studentAId + "/special-programs");
        assertThat(portalPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(portalPage);
        assertThat(portalPage.body())
                .contains("Goal progress reports")
                .contains("Quarter 1")
                .contains("/portal/students/" + studentAId + "/special-programs/progress/" + reportId + "/pdf");

        HttpResponse<byte[]> portalPdf = parent.getBytes(
                "/portal/students/" + studentAId + "/special-programs/progress/" + reportId + "/pdf?lang=en");
        assertThat(portalPdf.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(portalPdf);
        assertThat(new String(portalPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        Object viewedAt = jdbc.sql("SELECT guardian_viewed_at FROM dbo.sped_goal_progress_reports WHERE id = ?")
                .param(reportId).query(Object.class).single();
        assertThat(viewedAt).isNotNull();

        // no_contact guardian MUST be blocked (403) on Portal PDF download!
        assertThat(blockedParent.getBytes(
                "/portal/students/" + studentAId + "/special-programs/progress/" + reportId + "/pdf").statusCode())
                .isEqualTo(403);

        // ---- 3. Teacher Tier-1 Read-Receipts + 1-Click Acknowledge + Director Compliance Audit ----
        HttpResponse<String> teacherReceipts = teacher.get("/sped/accommodations/my-receipts");
        assertThat(teacherReceipts.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(teacherReceipts);
        assertThat(teacherReceipts.body())
                .contains("Mercer, Avery")
                .contains("TIER1_READ_ALOUD_EXTENDED_TIME")
                .doesNotContain("SLD_T2_SECRET")
                .doesNotContain("TIER2_GOAL_SECRET_TEXT_95_WPM")
                .doesNotContain("Hollis, Devon")
                .doesNotContain("tier--3");

        String teacherCsrf = extractCsrf(teacherReceipts.body());
        assertThat(teacher.post("/sped/accommodations/" + planAId + "/acknowledge", Map.of(
                "_csrf", teacherCsrf,
                "sectionId", Long.toString(sectionId))).statusCode()).isEqualTo(303);

        HttpResponse<String> teacherAfterAck = teacher.get("/sped/accommodations/my-receipts");
        assertThat(teacherAfterAck.statusCode()).isEqualTo(200);
        assertThat(teacherAfterAck.body()).contains("Reviewed");

        HttpResponse<String> auditPage = director.get("/sped/accommodations/audit");
        assertThat(auditPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(auditPage);
        assertThat(auditPage.body())
                .contains("Mercer, Avery")
                .contains("Riley Teacher")
                .contains("100.00%");

        // ---- 4. Michigan SBS / Medicaid Consent + Draft Batch + Immutable Finalize + Local 837P Export ----
        // Enable Medicaid SBS and set valid district billing NPI via /sped/settings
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
                Map.entry("transitionMinAge", "16"),
                Map.entry("allowPortalEsignature", "true"),
                Map.entry("medicaidSbsEnabled", "true"),
                Map.entry("districtMedicaidNpi", DISTRICT_NPI),
                Map.entry("districtIsdCode", "82015"),
                Map.entry("elProgramEnabled", "true"),
                Map.entry("stabilityLiaisonEnabled", "true"),
                Map.entry("giftedTitleIEnabled", "true"))).statusCode()).isEqualTo(303);

        // Record active parent Medicaid billing consent + physician referral for studentA
        assertThat(director.post("/students/" + studentAId + "/sped/medicaid/consent", Map.of(
                "_csrf", dirCsrf,
                "medicaidBeneficiaryId", "MI-BEN-774411",
                "consentStatus", "consented",
                "consentedOn", TODAY.minusDays(15).toString(),
                "lastAnnualNoticeOn", TODAY.minusDays(15).toString(),
                "physicianReferralOn", TODAY.minusDays(20).toString(),
                "physicianNpi", PHYSICIAN_NPI)).statusCode()).isEqualTo(303);

        HttpResponse<String> medicaidPage = director.get(
                "/sped/medicaid?fromDate=" + TODAY.minusDays(10) + "&toDate=" + TODAY);
        assertThat(medicaidPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(medicaidPage);
        assertThat(medicaidPage.body())
                .contains("MI-BEN-774411")
                .contains("97530")
                .contains("92507");

        // Create draft batch over all billable sessions in range
        assertThat(director.post("/sped/medicaid/batches", Map.of(
                "_csrf", dirCsrf,
                "batchCode", "MI-SBS-WEB-001",
                "exportFormat", "csv_837p",
                "serviceFromDate", TODAY.minusDays(10).toString(),
                "serviceToDate", TODAY.toString())).statusCode()).isEqualTo(303);

        long batchId = jdbc.sql("SELECT TOP (1) id FROM dbo.sped_medicaid_claim_batches WHERE batch_code = N'MI-SBS-WEB-001' ORDER BY id DESC")
                .query(Long.class).single();

        // Finalize batch immutably
        assertThat(director.post("/sped/medicaid/batches/" + batchId + "/finalize", Map.of("_csrf", dirCsrf))
                .statusCode()).isEqualTo(303);

        // Local zero-egress 837P CSV export
        HttpResponse<byte[]> csvExport = director.getBytes(
                "/sped/medicaid/batches/" + batchId + "/export?format=csv_837p");
        assertThat(csvExport.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(csvExport);
        assertThat(csvExport.headers().firstValue("Content-Disposition"))
                .hasValueSatisfying(v -> assertThat(v).contains("attachment").contains("_837p.csv"));
        assertThat(csvExport.headers().firstValue("X-Content-SHA256"))
                .hasValueSatisfying(v -> assertThat(v).hasSize(64));
        String csvText = new String(csvExport.body(), StandardCharsets.UTF_8);
        assertThat(csvText)
                .contains("batch_code,district_isd_code,billing_provider_npi")
                .contains("MI-SBS-WEB-001")
                .contains("MI-BEN-774411")
                .contains("97530")
                .contains("2.00")
                .contains(",03\n");

        // Local zero-egress 837P JSON export
        HttpResponse<byte[]> jsonExport = director.getBytes(
                "/sped/medicaid/batches/" + batchId + "/export?format=json_837p");
        assertThat(jsonExport.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(jsonExport);
        assertThat(jsonExport.headers().firstValue("Content-Disposition"))
                .hasValueSatisfying(v -> assertThat(v).contains("attachment").contains("_837p.json"));
        String jsonText = new String(jsonExport.body(), StandardCharsets.UTF_8);
        assertThat(jsonText)
                .contains("\"schemaVersion\":\"mi-sbs-837p-v1\"")
                .contains("\"placeOfService\":\"03\"")
                .contains("\"batchCode\":\"MI-SBS-WEB-001\"")
                .contains("\"cptHcpcsCode\":\"97530\"");
    }

    @Test
    void phase2TemplatesObeyStrictCspTealLockZeroBannedWordsZeroTdInputsAndValidButtons() throws Exception {
        List<Path> phase2Templates = List.of(
                Path.of("src/main/jte/sped/services.jte"),
                Path.of("src/main/jte/sped/cosign.jte"),
                Path.of("src/main/jte/sped/progress.jte"),
                Path.of("src/main/jte/sped/receipts_my.jte"),
                Path.of("src/main/jte/sped/receipts_audit.jte"),
                Path.of("src/main/jte/sped/medicaid.jte"),
                Path.of("src/main/jte/portals/special_programs.jte"));

        for (Path file : phase2Templates) {
            String src = Files.readString(file);
            String lower = src.toLowerCase(Locale.ROOT);
            assertThat(INLINE_STYLE_ATTR.matcher(src).find()).as("zero inline style= in %s", file).isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(src).find()).as("zero on*= in %s", file).isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(src).find()).as("zero inline <script> in %s", file).isFalse();
            assertThat(lower).as("zero <svg in %s", file).doesNotContain("<svg");
            assertThat(RAW_HEX_COLOR.matcher(src).find()).as("zero raw hex colors in %s", file).isFalse();
            assertThat(TD_VISIBLE_INPUT.matcher(src).find()).as("zero visible inputs in <td> in %s", file).isFalse();
            assertThat(lower)
                    .as("strict teal lock, valid buttons, and same-origin in %s", file)
                    .doesNotContain("tier--3")
                    .doesNotContain("sped-banner--teal")
                    .doesNotContain("007278")
                    .doesNotContain("teal")
                    .doesNotContain("app-button--raised")
                    .doesNotContain("app-button--outlined")
                    .doesNotContain("http://")
                    .doesNotContain("https://");
            for (String banned : BANNED_WORDS) {
                assertThat(lower).as("%s must not contain banned word '%s'", file, banned)
                        .doesNotContain(banned.toLowerCase(Locale.ROOT));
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
                    .header("Accept", "*/*");
            applyCookies(req);
            HttpResponse<byte[]> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            List<Map.Entry<String, String>> entries = new ArrayList<>(form.entrySet());
            return postMulti(path, entries);
        }

        HttpResponse<String> postMulti(String path, List<Map.Entry<String, String>> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (Map.Entry<String, String> entry : form) {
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
                "sped-p2",
                "Maple Creek Schools",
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
        SpedSettingsController.class,
        SpedServiceDeliveryController.class,
        SpedProgressController.class,
        SpedReceiptsController.class,
        SpedMedicaidController.class,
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
                    Clock.fixed(TODAY.atTime(15, 0).toInstant(ZoneOffset.UTC), PortalAccessService.DISTRICT_ZONE));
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
