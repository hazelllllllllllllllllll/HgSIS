package org.hydrogen.web.athletics;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.athletics.AthleticsDomainConfig;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.rollover.FinancialRolloverConfig;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.fees.FinancialRolloverController;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Live SQL Server Spring Boot HTTP integration tests for {@link AthleticsEligibilityController}
 * ({@code /athletics/**}) and {@link FinancialRolloverController} ({@code /fees/rollover/**})
 * ({@code V092}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep} and {@link AuditsStudentAccess} coverage across all handlers;</li>
 *   <li>Unauthenticated ({@code 401}/{@code 302}), RBAC ({@code 403}), cross-school ({@code 403}),
 *       and missing-CSRF ({@code 403}) enforcement;</li>
 *   <li>End-to-end Athletic Director &amp; Coach Eligibility Console + HTML/CSV Coach Eligibility Sheet
 *       with zero Tier-3 clinical note text, zero dollar balances, and zero waiver grounds;</li>
 *   <li>End-to-end Bulk Financial Rollover dry-run preview &rarr; atomic execution &rarr; idempotent
 *       retry &rarr; graduating closeout queue resolution + CSV export;</li>
 *   <li>{@code Cache-Control: private, no-store}, {@code Vary: Cookie}, strict CSP, zero student names
 *       in {@code <title>}, and zero banned words.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = AthleticsAndFinancialRolloverControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class AthleticsAndFinancialRolloverControllerTest {

    private static final String HOST = "ath-rollover-web.test";
    private static final String SLUG = "ath-rollover-web";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    private static final String CLINICAL_SENTINEL = "SENTINEL_TIER3_CLINICAL_NOTE_WEB_9208";
    private static final String WAIVER_SENTINEL = "SENTINEL_WAIVER_JUSTIFICATION_WEB_9208";

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static TenantPoolManager testPools;

    private static long schoolA;
    private static long schoolB;
    private static long sourceYearId;
    private static long targetYearId;

    private static long adUserA;
    private static long teacherUserA;
    private static long bookkeeperUser;
    private static long itTechUserA;

    private static long athleteMaya;
    private static long athleteNoah;
    private static long graduatingSeniorClara;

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
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("t208_ath_rollover_web");
        dbOps = SharedSqlServer.createDatabase("t208_ath_rollover_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Lakeshore Unified District')");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Lakeshore High', N'09281')");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Westview High', N'09282')");
        sourceYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        targetYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2027-28', '2027-08-25', '2028-06-15', 0)");
        long termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                        + "VALUES (" + sourceYearId + ", N'Semester 1', '2026-08-25', '2027-01-22')");
        long gpId = insert(
                "INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on, status) "
                        + "VALUES (" + sourceYearId + ", " + schoolA + ", " + termId
                        + ", N'MP1', N'Marking Period 1', '2026-08-25', '2026-11-06', N'open')");
        long courseId = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                        + "VALUES (" + districtId + ", " + schoolA + ", N'ENG11', N'English 11', 1.00)");
        long sectionId = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                        + "VALUES (" + sourceYearId + ", " + termId + ", " + schoolA + ", " + courseId + ", N'01', N'114', 1)");

        adUserA = userWithRole("ad@ath-web.test", "Alex Director", "athletic_director", schoolA);
        teacherUserA = userWithRole("coach@ath-web.test", "Coach Taylor", "teacher", schoolA);
        bookkeeperUser = userWithRole("bookkeeper@ath-web.test", "Sam Bookkeeper", "bookkeeper", null);
        itTechUserA = userWithRole("tech@ath-web.test", "Jordan Tech", "it_technician", schoolA);

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacherUserA).update();

        long assignId = insert("""
                INSERT INTO dbo.assignments
                    (section_id, grading_period_id, title, points_possible, due_date, counts_in_grade, extra_credit, published, active)
                VALUES (%d, %d, N'Unit Paper', 100.00, '2026-10-05', 1, 0, 1, 1)
                """.formatted(sectionId, gpId));

        // Athletes (returning grade 11) + Graduating senior (grade 12).
        athleteMaya = enrollStudent(schoolA, "WEB-ATH-01", "Maya", "Alvarez", "11");
        athleteNoah = enrollStudent(schoolA, "WEB-ATH-02", "Noah", "Brooks", "11");
        graduatingSeniorClara = enrollStudent(schoolA, "WEB-FIN-03", "Clara", "Dawson", "12");

        for (long sid : new long[] {athleteMaya, athleteNoah}) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(sid, sectionId).update();
            jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code) VALUES (?, ?, ?, N'scored')")
                    .params(assignId, sid, new BigDecimal("92.00")).update();
        }

        // Seed Tier-3 clinical note for Maya (must NEVER leak to Coach Eligibility Sheet HTML or CSV).
        jdbc.sql("""
                INSERT INTO dbo.health_clinical_notes (student_id, school_id, note_type, title, body_ciphertext, kek_version, author_user_id)
                VALUES (?, ?, N'sensitive_health', ?, ?, N'v1', ?)
                """).params(athleteMaya, schoolA, CLINICAL_SENTINEL, CLINICAL_SENTINEL, adUserA).update();

        // Seed fee catalog & obligations:
        //  - Maya: open athletics fee $175.00 (Fund 11) -> fee_cleared = false (never expose $175.00 on coach sheet!)
        //  - Noah: waived athletics fee with confidential waiver sentinel -> fee_cleared = true (never expose sentinel!)
        //  - Clara (grade 12): unpaid Fund 11 fee $40.00 + Fund 25 negative meal balance -$12.50 -> graduating closeout queue!
        long athFeeCat = insert("""
                INSERT INTO dbo.fee_catalog_items
                    (school_id, item_code, title, fee_category, default_amount, fund_code, gl_revenue_account)
                VALUES (%d, N'ATH-FEE', N'Athletic Participation Fee', N'athletics', 175.00, N'11', N'11-0173-0000-000-0000-00000')
                """.formatted(schoolA));

        long mayaAcct = insert("INSERT INTO dbo.fee_student_accounts (student_id, current_balance) VALUES ("
                + athleteMaya + ", 175.00)");
        insert("""
                INSERT INTO dbo.fee_student_obligations
                    (account_id, student_id, school_id, school_year_id, fee_catalog_id, description,
                     fee_category, fund_code, gl_revenue_account, assessed_amount, remaining_balance, status)
                VALUES (%d, %d, %d, %d, %d, N'Athletic Fee $175.00',
                        N'athletics', N'11', N'11-0173-0000-000-0000-00000', 175.00, 175.00, N'open')
                """.formatted(mayaAcct, athleteMaya, schoolA, sourceYearId, athFeeCat));

        long noahAcct = insert("INSERT INTO dbo.fee_student_accounts (student_id, current_balance) VALUES ("
                + athleteNoah + ", 0.00)");
        insert("""
                INSERT INTO dbo.fee_student_obligations
                    (account_id, student_id, school_id, school_year_id, fee_catalog_id, description,
                     fee_category, fund_code, gl_revenue_account, assessed_amount, waived_amount, remaining_balance, status)
                VALUES (%d, %d, %d, %d, %d, N'%s',
                        N'athletics', N'11', N'11-0173-0000-000-0000-00000', 175.00, 175.00, 0.00, N'waived')
                """.formatted(noahAcct, athleteNoah, schoolA, sourceYearId, athFeeCat, WAIVER_SENTINEL));

        long claraAcct = insert("INSERT INTO dbo.fee_student_accounts (student_id, current_balance) VALUES ("
                + graduatingSeniorClara + ", 40.00)");
        insert("""
                INSERT INTO dbo.fee_student_obligations
                    (account_id, student_id, school_id, school_year_id, fee_catalog_id, description,
                     fee_category, fund_code, gl_revenue_account, assessed_amount, remaining_balance, status)
                VALUES (%d, %d, %d, %d, %d, N'Senior Lab Fee',
                        N'course_lab', N'11', N'11-0173-0000-000-0000-00000', 40.00, 40.00, N'open')
                """.formatted(claraAcct, graduatingSeniorClara, schoolA, sourceYearId, athFeeCat));

        jdbc.sql("""
                INSERT INTO dbo.cafeteria_accounts (account_type, student_id, school_id, balance_cents, balance_dollars, status)
                VALUES (N'student', ?, ?, 2200, 22.00, N'active'),
                       (N'student', ?, ?, -1250, -12.50, N'active')
                """).params(athleteMaya, schoolA, graduatingSeniorClara, schoolA).update();

        jdbc.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0").update();
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    @Order(1)
    void routeSweepAndAuditsStudentAccessCoverAllAthleticsAndFinancialRolloverHandlers() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(15);

        Set<Class<?>> controllers = Set.of(AthleticsEligibilityController.class, FinancialRolloverController.class);
        int audited = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (controllers.contains(hm.getBeanType())) {
                AuditsStudentAccess marker =
                        AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), AuditsStudentAccess.class);
                if (marker == null) {
                    marker = AnnotatedElementUtils.findMergedAnnotation(hm.getBeanType(), AuditsStudentAccess.class);
                }
                assertThat(marker)
                        .as("@AuditsStudentAccess on %s#%s", hm.getBeanType().getSimpleName(), hm.getMethod().getName())
                        .isNotNull();
                assertThat(marker.action()).isNotBlank();
                audited++;
            }
        }
        assertThat(audited).isGreaterThanOrEqualTo(15);
    }

    @Test
    @Order(2)
    void unauthenticatedRbacSchoolScopeAndCsrfAreEnforced() throws Exception {
        // 1. Unauthenticated requests: 401 JSON / 302 sign-in HTML.
        Browser anon = new Browser("198.51.100.80");
        assertThat(anon.getWithAccept("/athletics", "application/json").statusCode()).isEqualTo(401);
        assertThat(anon.getWithAccept("/athletics/coach-sheet", "application/json").statusCode()).isEqualTo(401);
        assertThat(anon.getWithAccept("/fees/rollover", "application/json").statusCode()).isEqualTo(401);

        HttpResponse<String> anonAthHtml = anon.get("/athletics");
        assertThat(anonAthHtml.statusCode()).isEqualTo(302);
        assertThat(location(anonAthHtml)).contains("/sign-in");

        HttpResponse<String> anonRolloverHtml = anon.get("/fees/rollover");
        assertThat(anonRolloverHtml.statusCode()).isEqualTo(302);
        assertThat(location(anonRolloverHtml)).contains("/sign-in");

        // 2. Unauthorized role (it_technician) gets 403 across all athletics & rollover routes.
        Browser tech = new Browser("198.51.100.81");
        tech.signInWithOtp("tech@ath-web.test");
        for (String path : List.of(
                "/athletics?schoolId=" + schoolA,
                "/athletics/clearances?schoolId=" + schoolA,
                "/athletics/audit?schoolId=" + schoolA,
                "/athletics/coach-sheet?schoolId=" + schoolA,
                "/fees/rollover")) {
            assertThat(tech.get(path).statusCode()).as("it_technician 403 on %s", path).isEqualTo(403);
        }

        // 3. Teacher has athletics.coach_sheet on schoolA (200), but NOT schoolB (403), NOT athletics.manage (403),
        //    NOT athletics.clearances_verify (403), and NOT rollover.financial (403).
        Browser coach = new Browser("198.51.100.82");
        coach.signInWithOtp("coach@ath-web.test");
        HttpResponse<String> coachSheet = coach.get("/athletics/coach-sheet?schoolId=" + schoolA);
        assertThat(coachSheet.statusCode()).isEqualTo(200);
        assertThat(coach.get("/athletics/coach-sheet?schoolId=" + schoolB).statusCode()).isEqualTo(403);
        assertThat(coach.get("/fees/rollover").statusCode()).isEqualTo(403);

        String coachCsrf = extractCsrf(coachSheet.body());
        assertThat(coach.post("/athletics/teams", Map.of(
                "_csrf", coachCsrf,
                "schoolId", Long.toString(schoolA),
                "name", "Unauthorized Team")).statusCode()).isEqualTo(403);
        assertThat(coach.post("/athletics/audit/run", Map.of(
                "_csrf", coachCsrf,
                "schoolId", Long.toString(schoolA))).statusCode()).isEqualTo(403);
        assertThat(coach.post("/athletics/clearances", Map.of(
                "_csrf", coachCsrf,
                "schoolId", Long.toString(schoolA),
                "studentId", Long.toString(athleteMaya))).statusCode()).isEqualTo(403);

        // 4. Missing CSRF token returns 403 on POST mutations even for authorized roles.
        Browser ad = new Browser("198.51.100.83");
        ad.signInWithOtp("ad@ath-web.test");
        assertThat(ad.post("/athletics/teams", Map.of(
                "schoolId", Long.toString(schoolA),
                "name", "No CSRF Team")).statusCode()).isEqualTo(403);
        assertThat(ad.post("/athletics/audit/run", Map.of(
                "schoolId", Long.toString(schoolA))).statusCode()).isEqualTo(403);

        Browser bookkeeper = new Browser("198.51.100.84");
        bookkeeper.signInWithOtp("bookkeeper@ath-web.test");
        assertThat(bookkeeper.post("/fees/rollover/preview", Map.of(
                "sourceSchoolYearId", Long.toString(sourceYearId),
                "targetSchoolYearId", Long.toString(targetYearId),
                "scope", "both")).statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void athleticsConsoleAndCoachSheetHtmlAndCsvExposeZeroClinicalTextDollarBalancesOrWaivers() throws Exception {
        Browser ad = new Browser("198.51.100.85");
        ad.signInWithOtp("ad@ath-web.test");

        // 1. AD loads /athletics and creates Varsity Soccer team.
        HttpResponse<String> indexPage = ad.get("/athletics?schoolId=" + schoolA);
        assertThat(indexPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /athletics", indexPage);
        assertPageHygiene("GET /athletics", indexPage.body());

        HttpResponse<String> createTeam = ad.post("/athletics/teams", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(indexPage.body())),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("schoolYearId", Long.toString(sourceYearId)),
                Map.entry("teamType", "athletics"),
                Map.entry("seasonCode", "fall"),
                Map.entry("name", "Varsity Soccer"),
                Map.entry("levelCode", "varsity"),
                Map.entry("coachUserId", Long.toString(teacherUserA)),
                Map.entry("mhsaaCreditPctMin", "66.00"),
                Map.entry("minGpa", "2.000"),
                Map.entry("requiresPhysical", "true"),
                Map.entry("active", "true")));
        assertThat(createTeam.statusCode()).isEqualTo(302);
        assertThat(location(createTeam)).contains("notice=");

        long teamId = jdbc.sql("SELECT id FROM dbo.activity_teams WHERE school_id = ? AND name = N'Varsity Soccer'")
                .param(schoolA).query(Long.class).single();

        // 2. AD adds Maya and Noah to the roster.
        HttpResponse<String> teamPage = ad.get("/athletics/teams/" + teamId);
        assertThat(teamPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /athletics/teams/{id}", teamPage);
        assertPageHygiene("GET /athletics/teams/{id}", teamPage.body());
        String teamCsrf = extractCsrf(teamPage.body());

        for (long sid : new long[] {athleteMaya, athleteNoah}) {
            HttpResponse<String> added = ad.post("/athletics/teams/" + teamId + "/roster", Map.of(
                    "_csrf", teamCsrf,
                    "studentId", Long.toString(sid),
                    "rosterStatus", "active",
                    "joinedOn", "2026-09-01"));
            assertThat(added.statusCode()).isEqualTo(302);
        }

        // 3. AD verifies clearances for Maya and Noah on /athletics/clearances.
        HttpResponse<String> clearancesPage = ad.get("/athletics/clearances?schoolId=" + schoolA);
        assertThat(clearancesPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /athletics/clearances", clearancesPage);
        assertPageHygiene("GET /athletics/clearances", clearancesPage.body());
        String clearCsrf = extractCsrf(clearancesPage.body());

        for (long sid : new long[] {athleteMaya, athleteNoah}) {
            HttpResponse<String> savedClearance = ad.post("/athletics/clearances", Map.of(
                    "_csrf", clearCsrf,
                    "schoolId", Long.toString(schoolA),
                    "schoolYearId", Long.toString(sourceYearId),
                    "studentId", Long.toString(sid),
                    "physicalExamDate", "2026-05-01",
                    "concussionAckOn", "2026-08-20",
                    "parentConsentOn", "2026-08-20"));
            assertThat(savedClearance.statusCode()).isEqualTo(302);
        }

        // 4. AD runs manual MHSAA eligibility audit on /athletics/audit/run.
        HttpResponse<String> auditPage = ad.get("/athletics/audit?schoolId=" + schoolA);
        assertThat(auditPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /athletics/audit", auditPage);
        assertPageHygiene("GET /athletics/audit", auditPage.body());

        HttpResponse<String> ranAudit = ad.post("/athletics/audit/run", Map.of(
                "_csrf", extractCsrf(auditPage.body()),
                "schoolId", Long.toString(schoolA),
                "schoolYearId", Long.toString(sourceYearId),
                "auditWeekOf", "2026-10-12"));
        assertThat(ranAudit.statusCode()).isEqualTo(302);
        assertThat(URLDecoder.decode(location(ranAudit), StandardCharsets.UTF_8))
                .contains("notice=")
                .contains("1 eligible")
                .contains("1 probation");

        // 5. Coach opens Coach Eligibility Sheet HTML + CSV and verifies strict privacy & stigma guards.
        Browser coach = new Browser("198.51.100.86");
        coach.signInWithOtp("coach@ath-web.test");

        HttpResponse<String> sheetHtml = coach.get("/athletics/coach-sheet?schoolId=" + schoolA + "&teamId=" + teamId);
        assertThat(sheetHtml.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /athletics/coach-sheet HTML", sheetHtml);
        assertPageHygiene("GET /athletics/coach-sheet HTML", sheetHtml.body());
        assertThat(sheetHtml.body())
                .contains("Alvarez, Maya")
                .contains("Brooks, Noah")
                .doesNotContain(CLINICAL_SENTINEL)
                .doesNotContain(WAIVER_SENTINEL)
                .doesNotContain("175.00")
                .doesNotContain("$175");

        HttpResponse<String> sheetCsv = coach.get(
                "/athletics/coach-sheet?schoolId=" + schoolA + "&teamId=" + teamId + "&format=csv");
        assertThat(sheetCsv.statusCode()).isEqualTo(200);
        assertThat(sheetCsv.headers().firstValue("Content-Type"))
                .hasValueSatisfying(ct -> assertThat(ct).contains("text/csv"));
        assertThat(sheetCsv.headers().firstValue("Cache-Control"))
                .hasValueSatisfying(v -> assertThat(v).contains("private, no-store"));
        assertThat(sheetCsv.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        assertThat(sheetCsv.body())
                .contains("Team,Type,Season,Level,Student,SIS ID")
                .contains("Alvarez, Maya")
                .contains("Brooks, Noah")
                .contains("cleared")
                .contains("pending")
                .doesNotContain(CLINICAL_SENTINEL)
                .doesNotContain(WAIVER_SENTINEL)
                .doesNotContain("175.00")
                .doesNotContain("$175");
    }

    @Test
    @Order(4)
    void financialRolloverPreviewExecuteGraduatingQueueAndCsvWorkEndToEndWithAccessLogging() throws Exception {
        Browser bookkeeper = new Browser("198.51.100.87");
        bookkeeper.signInWithOtp("bookkeeper@ath-web.test");

        // 1. Open /fees/rollover and launch dry-run preview.
        HttpResponse<String> indexPage = bookkeeper.get("/fees/rollover");
        assertThat(indexPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /fees/rollover", indexPage);
        assertPageHygiene("GET /fees/rollover", indexPage.body());

        HttpResponse<String> previewPost = bookkeeper.post("/fees/rollover/preview", Map.of(
                "_csrf", extractCsrf(indexPage.body()),
                "sourceSchoolYearId", Long.toString(sourceYearId),
                "targetSchoolYearId", Long.toString(targetYearId),
                "scope", "both"));
        assertThat(previewPost.statusCode()).isEqualTo(302);
        String previewLoc = location(previewPost);
        assertThat(previewLoc).contains("/fees/rollover/");

        long runId = jdbc.sql("SELECT TOP (1) id FROM dbo.financial_rollover_runs ORDER BY id DESC")
                .query(Long.class).single();

        // 2. View dry-run preview page and execute atomically.
        HttpResponse<String> previewPage = bookkeeper.get(previewLoc);
        assertThat(previewPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /fees/rollover/{runId}", previewPage);
        assertPageHygiene("GET /fees/rollover/{runId}", previewPage.body());

        String execCsrf = extractCsrf(previewPage.body());
        HttpResponse<String> execPost = bookkeeper.post("/fees/rollover/" + runId + "/execute", Map.of(
                "_csrf", execCsrf,
                "confirmExecute", "true"));
        assertThat(execPost.statusCode()).isEqualTo(302);
        assertThat(URLDecoder.decode(location(execPost), StandardCharsets.UTF_8))
                .contains("Executed rollover run #" + runId);

        // 3. Re-execute idempotently -> reports already executed with zero duplicates.
        HttpResponse<String> executedPage = bookkeeper.get("/fees/rollover/" + runId);
        assertThat(executedPage.statusCode()).isEqualTo(200);
        HttpResponse<String> retryExec = bookkeeper.post("/fees/rollover/" + runId + "/execute", Map.of(
                "_csrf", extractCsrf(executedPage.body()),
                "confirmExecute", "true"));
        assertThat(retryExec.statusCode()).isEqualTo(302);
        assertThat(URLDecoder.decode(location(retryExec), StandardCharsets.UTF_8))
                .contains("already executed");

        // 4. Open graduating queue, resolve Clara's Fund 25 debt via write_off, and export CSV.
        HttpResponse<String> gradPage = bookkeeper.get("/fees/rollover/" + runId + "/graduating");
        assertThat(gradPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /fees/rollover/{runId}/graduating", gradPage);
        assertPageHygiene("GET /fees/rollover/{runId}/graduating", gradPage.body());
        assertThat(gradPage.body()).contains("Dawson, Clara");

        long claraCafItemId = jdbc.sql("""
                        SELECT id
                        FROM dbo.financial_rollover_items
                        WHERE rollover_run_id = ?
                          AND student_id = ?
                          AND ledger_domain = N'cafeteria'
                        """).params(runId, graduatingSeniorClara).query(Long.class).single();

        HttpResponse<String> resolvedPost = bookkeeper.post(
                "/fees/rollover/items/" + claraCafItemId + "/resolve",
                Map.of(
                        "_csrf", extractCsrf(gradPage.body()),
                        "runId", Long.toString(runId),
                        "disposition", "write_off",
                        "resolutionNote", "Board approved senior meal write-off"));
        assertThat(resolvedPost.statusCode()).isEqualTo(302);
        assertThat(location(resolvedPost)).contains("/fees/rollover/" + runId + "/graduating");

        HttpResponse<String> gradCsv = bookkeeper.get("/fees/rollover/" + runId + "/graduating.csv");
        assertThat(gradCsv.statusCode()).isEqualTo(200);
        assertThat(gradCsv.headers().firstValue("Content-Type"))
                .hasValueSatisfying(ct -> assertThat(ct).contains("text/csv"));
        assertThat(gradCsv.headers().firstValue("Cache-Control"))
                .hasValueSatisfying(v -> assertThat(v).contains("private, no-store"));
        assertThat(gradCsv.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        assertThat(gradCsv.body())
                .contains("Run ID,Source Year,Target Year")
                .contains("WEB-FIN-03")
                .contains("write_off");

        // 5. Verify FERPA access log captured BOTH athletics_eligibility and financial_rollover actions.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            int athLogs = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.access_log_entries
                    WHERE action COLLATE DATABASE_DEFAULT = N'athletics_eligibility'
                    """).query(Integer.class).single();
            int finLogs = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.access_log_entries
                    WHERE action COLLATE DATABASE_DEFAULT = N'financial_rollover'
                    """).query(Integer.class).single();
            assertThat(athLogs).isGreaterThanOrEqualTo(5);
            assertThat(finLogs).isGreaterThanOrEqualTo(5);
        });
    }

    // ---- Assertions & Helpers --------------------------------------------------------------------------

    private static void assertSecurityHeaders(String label, HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Cache-Control"))
                .as(label + " Cache-Control")
                .hasValueSatisfying(v -> assertThat(v).contains("private, no-store"));
        assertThat(response.headers().allValues("Vary"))
                .as(label + " Vary: Cookie")
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        String csp = response.headers().firstValue("Content-Security-Policy").orElse("");
        assertThat(csp)
                .as(label + " strict CSP")
                .contains("default-src 'self'")
                .contains("script-src 'self' 'nonce-")
                .contains("object-src 'none'")
                .contains("frame-ancestors 'none'")
                .doesNotContain("unsafe-inline")
                .doesNotContain("unsafe-eval");
        assertThat(response.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
    }

    private static void assertPageHygiene(String label, String html) {
        assertThat(html.stripLeading()).as(label + " DOCTYPE").startsWith("<!DOCTYPE html>");

        Matcher titleMatcher = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(titleMatcher.find()).as(label + " <title>").isTrue();
        String title = titleMatcher.group(1);
        for (String namePart : List.of("Maya", "Alvarez", "Noah", "Brooks", "Clara", "Dawson")) {
            assertThat(title).as(label + " <title> omits student name '%s'", namePart).doesNotContain(namePart);
        }

        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count())
                .as(label + " single <h1>")
                .isEqualTo(1);
        assertThat(html).as(label + " zero inline style=").doesNotContainPattern("(?i)\\sstyle\\s*=");
        assertThat(html).as(label + " zero inline event handlers").doesNotContainPattern("(?i)\\son[a-z]+\\s*=");
        assertThat(html).as(label + " zero inline <svg>").doesNotContainPattern("(?i)<svg[\\s>]");
        assertThat(html).as(label + " zero teal tokens")
                .doesNotContain("#007278")
                .doesNotContain("#077568")
                .doesNotContain("--ui-teal");

        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as(label + " must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String location(HttpResponse<String> response) {
        return response.headers().firstValue("Location").orElseThrow();
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles AS r WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long enrollStudent(long schoolId, String sisId, String first, String last, String grade) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, birth_date, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last
                        + "', '2010-04-10', N'" + grade + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status)
                VALUES (?, ?, ?, ?, '2026-08-25', 1, N'home', 1.00, N'active')
                """).params(sid, schoolId, sourceYearId, grade).update();
        return sid;
    }

    private static long insert(String sql) {
        return jdbc.sql("SET NOCOUNT ON; " + sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG, "Lakeshore Unified District", Set.of(HOST),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private final class Browser {
        private final String clientIp;
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        Browser(String clientIp) {
            this.clientIp = clientIp;
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> page = get("/sign-in");
            assertThat(page.statusCode()).isEqualTo(200);
            HttpResponse<String> requested = post("/sign-in/email",
                    Map.of("_csrf", extractCsrf(page.body()), "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotBlank();
            HttpResponse<String> verified = post("/sign-in/email/verify",
                    Map.of("_csrf", extractCsrf(requested.body()), "email", email, "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            return getWithAccept(path, "text/html");
        }

        HttpResponse<String> getWithAccept(String path, String accept) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(resolveTarget(path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", accept);
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
            HttpRequest.Builder req = HttpRequest.newBuilder(resolveTarget(path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        private URI resolveTarget(String path) {
            if (path.startsWith("http://") || path.startsWith("https://")) {
                URI parsed = URI.create(path);
                String rawPath = parsed.getRawPath() == null ? "/" : parsed.getRawPath();
                String rawQuery = parsed.getRawQuery();
                return URI.create("http://127.0.0.1:" + port + rawPath + (rawQuery != null ? "?" + rawQuery : ""));
            }
            return URI.create("http://127.0.0.1:" + port + path);
        }

        private void addCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                req.header("Cookie", String.join("; ", pairs));
            }
        }

        private void storeCookies(HttpResponse<?> resp) {
            for (String header : resp.headers().allValues("Set-Cookie")) {
                String pair = header.split(";", 2)[0];
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || header.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        EnrollmentDomainConfig.class,
        StudentScopeService.class,
        AthleticsDomainConfig.class,
        FinancialRolloverConfig.class,
        AthleticsEligibilityController.class,
        FinancialRolloverController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(10, 4);
            return testPools;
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
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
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
            return (district, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
