package org.hydrogen.web.sped;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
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
import org.hydrogen.domain.sped.SpedDomainConfig;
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
 * integration tests for Wave 13B Track S3-Web Special Programs Suite Phase 3:
 * <ul>
 *   <li>English Learners ({@code /special-programs/el}): Home Language Survey upsert, exact {@code BigDecimal}
 *       WIDA ACCESS scores, 4-year FLEP progression through {@code exited_monitored}, Title III notice delivery,
 *       and byte-0 standalone multilingual Title III print sheets ({@code en}, {@code es}, {@code ar} RTL, {@code bn});</li>
 *   <li>Special Program Enrollments ({@code /special-programs/programs}): Gifted ALP, Title I Targeted,
 *       and Section 31a enroll, update, and exit workflows;</li>
 *   <li>Tier-3B Sealed Liaison Compartment ({@code /special-programs/stability}): metadata-only index with zero
 *       plaintext leakage, click-to-decrypt detail omitting {@code student_pivots}, strict fail-closed HTTP 403
 *       for {@code district_admin}, {@code special_programs_director}, {@code sped_director}, {@code counselor},
 *       and {@code teacher}, time-limited single-case grant unlocking read-only access for {@code counselor},
 *       and immediate HTTP 403 after grant revocation;</li>
 *   <li>FERPA {@code @AuditsStudentAccess} sweep, hard liaison isolation in {@link ShellNavigation}, strict
 *       Teal Lock (zero teal on EL/Programs; teal applied on Stability), zero banned words, zero inline
 *       styles/events/scripts/SVGs, and zero {@code <td>} visible inputs.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = SpecialProgramsPhase3WebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class SpecialProgramsPhase3WebTest {

    private static final String HOST = "sped-p3.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final String CLINICAL_KEK = Base64.getEncoder().encodeToString(
            "11223344556677889900aabbccddeeff".getBytes(StandardCharsets.US_ASCII));
    private static final String STABILITY_KEK = Base64.getEncoder().encodeToString(
            "ffeeddccbbaa00998877665544332211".getBytes(StandardCharsets.US_ASCII));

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
    private static final Pattern GATED_INLINE_EDIT_ROW = Pattern.compile(
            "<tr[^>]*class=\"[^\"]*b3c-inline-(?:subrow|panel)[^\"]*\"[^>]*>.*?</tr>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern GATED_INLINE_FIELD = Pattern.compile(
            "<div[^>]*\\bdata-inline-field\\b[^>]*>.*?</div>"
                    + "|<label[^>]*\\bdata-inline-field\\b[^>]*>.*?</label>"
                    + "|<select\\b[^>]*\\bdata-inline-field\\b[^>]*>.*?</select>"
                    + "|<textarea\\b[^>]*\\bdata-inline-field\\b[^>]*>.*?</textarea>"
                    + "|<input\\b[^>]*\\bdata-inline-field\\b[^>]*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long schoolYearId;

    private static long directorUserId;
    private static long districtAdminUserId;
    private static long spedDirectorUserId;
    private static long counselorUserId;
    private static long teacherUserId;
    private static long liaisonUserId;

    private static long studentAId;
    private static long studentBId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
        registry.add("hydrogen.sped.clinical-notes.kek", () -> CLINICAL_KEK);
        registry.add("hydrogen.sped.stability-liaison.kek", () -> STABILITY_KEK);
    }

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_p3_web");
        dbOpsName = SharedSqlServer.createDatabase("sped_p3_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);

        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'sped-p3', N'Cedar Valley Schools')");
        schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Cedar Valley Middle', N'07001')");
        schoolYearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '" + TODAY.minusDays(90) + "', '" + TODAY.plusDays(180) + "', 1)");

        directorUserId = createUserWithRole(jdbc, "director@sped-p3.test", "Morgan Director", "special_programs_director", null);
        districtAdminUserId = createUserWithRole(jdbc, "admin@sped-p3.test", "Alex DistrictAdmin", "district_admin", null);
        spedDirectorUserId = createUserWithRole(jdbc, "speddir@sped-p3.test", "Jordan SpedDirector", "sped_director", null);
        counselorUserId = createUserWithRole(jdbc, "counselor@sped-p3.test", "Casey Counselor", "counselor", schoolId);
        teacherUserId = createUserWithRole(jdbc, "teacher@sped-p3.test", "Riley Teacher", "teacher", schoolId);
        liaisonUserId = createUserWithRole(jdbc, "liaison@sped-p3.test", "Sam Liaison", "student_stability_liaison", null);

        studentAId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'SP3-WEB-01', N'9200112233', N'9200112233', N'Layla', N'Al-Mansoor', N'07', '%s', N'active')
                """.formatted(schoolId, TODAY.minusYears(12)));
        studentBId = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'SP3-WEB-02', N'9200112244', N'9200112244', N'Mateo', N'Delgado', N'08', '%s', N'active')
                """.formatted(schoolId, TODAY.minusYears(13)));

        for (long sid : new long[] {studentAId, studentBId}) {
            jdbc.sql("""
                    INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                    VALUES (?, ?, ?, N'07', 1, N'home', 1.00, ?, N'active')
                    """).params(sid, schoolId, schoolYearId, Date.valueOf(TODAY.minusDays(80))).update();
        }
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
    void allPhase3RoutesPassFerpaAccessLogSweep() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void shellNavigationIsolatesStabilityLiaisonAndHidesStabilityFromNonLiaisons() {
        ShellNavigation nav = new ShellNavigation(new HomeReachService(new StudentScopeService()));

        // Baseline (unauthenticated fallback) MUST NEVER expose /special-programs/stability.
        ShellNavigation.NavigationView baseline = ShellNavigation.baseline();
        assertThat(allHrefs(baseline)).doesNotContain("/special-programs/stability");
        assertThat(baseline.allModules()).noneMatch(m -> "stability".equals(m.id()));

        // Pure student_stability_liaison sees ONLY Stability Liaison (zero /sped, /students, /gradebook, /data, /el, /programs).
        ShellNavigation.NavigationView liaisonNav = nav.forUser(ds, liaisonUserId);
        assertThat(liaisonNav.allModules()).extracting(ShellNavigation.NavModule::id).containsExactly("stability");
        assertThat(liaisonNav.allModules().getFirst().href()).isEqualTo("/special-programs/stability");
        assertThat(liaisonNav.canViewReports()).isFalse();
        assertThat(liaisonNav.canViewOutreach()).isFalse();
        assertThat(liaisonNav.canManageDistrictSettings()).isFalse();
        assertThat(allHrefs(liaisonNav))
                .containsOnly("/special-programs/stability")
                .doesNotContain("/sped", "/students", "/gradebook", "/data", "/special-programs/el", "/special-programs/programs");

        // special_programs_director sees EL & Programs inside Special Ed, NEVER Stability Liaison.
        ShellNavigation.NavigationView directorNav = nav.forUser(ds, directorUserId);
        assertThat(directorNav.allModules()).noneMatch(m -> "stability".equals(m.id()));
        assertThat(allHrefs(directorNav)).doesNotContain("/special-programs/stability");
        ShellNavigation.NavModule directorSped = directorNav.allModules().stream()
                .filter(m -> "sped".equals(m.id()))
                .findFirst()
                .orElseThrow();
        assertThat(directorSped.href()).isEqualTo("/sped");
        assertThat(directorSped.features()).extracting(ShellNavigation.NavLink::href)
                .contains("/sped", "/special-programs/el", "/special-programs/programs");

        // district_admin, sped_director, counselor, and teacher NEVER see /special-programs/stability.
        for (long uid : new long[] {districtAdminUserId, spedDirectorUserId, counselorUserId, teacherUserId}) {
            ShellNavigation.NavigationView userNav = nav.forUser(ds, uid);
            assertThat(userNav.allModules()).noneMatch(m -> "stability".equals(m.id()));
            assertThat(allHrefs(userNav)).doesNotContain("/special-programs/stability");
        }

        // Teachers NEVER see Special Ed.
        ShellNavigation.NavigationView teacherNav = nav.forUser(ds, teacherUserId);
        assertThat(teacherNav.allModules()).noneMatch(m -> "sped".equals(m.id()));
    }

    @Test
    void endToEndPhase3ElWidaFlepMultilingualPrintProgramsAndTier3bStabilityLiaison() throws Exception {
        Browser director = signedIn("director@sped-p3.test");
        Browser districtAdmin = signedIn("admin@sped-p3.test");
        Browser spedDirector = signedIn("speddir@sped-p3.test");
        Browser counselor = signedIn("counselor@sped-p3.test");
        Browser teacher = signedIn("teacher@sped-p3.test");
        Browser liaison = signedIn("liaison@sped-p3.test");
        JdbcClient jdbc = JdbcClient.create(ds);

        // ---- 1. English Learners + WIDA ACCESS BigDecimal + 4-Year FLEP + Multilingual Title III Print ----
        assertThat(teacher.get("/special-programs/el").statusCode()).isEqualTo(403);
        assertThat(liaison.get("/special-programs/el").statusCode()).isEqualTo(403);

        HttpResponse<String> elInitial = director.get("/special-programs/el");
        assertThat(elInitial.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(elInitial);
        assertRenderedHtmlHygiene(elInitial.body(), false);
        assertThat(extractTitle(elInitial.body())).doesNotContain("Layla").doesNotContain("Al-Mansoor");
        String dirCsrf = extractCsrf(elInitial.body());

        // Missing CSRF is rejected with 403.
        assertThat(director.post("/students/" + studentAId + "/special-programs/el", Map.of(
                "homeLanguageCode", "ar",
                "primaryLanguageCode", "ar",
                "elStatus", "active_el")).statusCode()).isEqualTo(403);

        // Create EL profile for studentA
        assertThat(director.post("/students/" + studentAId + "/special-programs/el", Map.ofEntries(
                Map.entry("_csrf", dirCsrf),
                Map.entry("homeLanguageCode", "ar"),
                Map.entry("primaryLanguageCode", "ar"),
                Map.entry("hlsCompletedOn", TODAY.minusDays(40).toString()),
                Map.entry("elStatus", "active_el"),
                Map.entry("entryDate", TODAY.minusDays(35).toString()),
                Map.entry("titleIiiProgramCode", "ESL_PULLOUT"))).statusCode()).isEqualTo(303);

        // Record exact BigDecimal WIDA ACCESS scores
        assertThat(director.post("/students/" + studentAId + "/special-programs/el/wida", Map.ofEntries(
                Map.entry("_csrf", dirCsrf),
                Map.entry("widaYear", Integer.toString(TODAY.getYear())),
                Map.entry("compositeScore", "4.85"),
                Map.entry("listeningScore", "5.10"),
                Map.entry("speakingScore", "4.60"),
                Map.entry("readingScore", "4.90"),
                Map.entry("writingScore", "4.75"))).statusCode()).isEqualTo(303);

        HttpResponse<String> elSelected = director.get("/special-programs/el?studentId=" + studentAId);
        assertThat(elSelected.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(elSelected);
        assertRenderedHtmlHygiene(elSelected.body(), false);
        assertThat(elSelected.body())
                .contains("Al-Mansoor, Layla")
                .contains("4.85")
                .contains("5.10")
                .contains("4.60")
                .contains("4.90")
                .contains("4.75")
                .contains("ESL_PULLOUT");

        // Advance 4-year FLEP progression: active_el -> Year 1 -> Year 2 -> Year 3 -> Year 4 -> exited_monitored
        for (int expectedYear = 1; expectedYear <= 4; expectedYear++) {
            assertThat(director.post("/students/" + studentAId + "/special-programs/el/flep/advance", Map.of(
                    "_csrf", dirCsrf,
                    "exitDate", TODAY.minusDays(5).toString())).statusCode()).isEqualTo(303);
            Integer dbYear = jdbc.sql("SELECT flep_monitoring_year FROM dbo.student_el_profiles WHERE student_id = ?")
                    .param(studentAId).query(Integer.class).single();
            assertThat(dbYear).isEqualTo(expectedYear);
        }
        assertThat(director.post("/students/" + studentAId + "/special-programs/el/flep/advance", Map.of(
                "_csrf", dirCsrf)).statusCode()).isEqualTo(303);
        String finalElStatus = jdbc.sql("SELECT el_status FROM dbo.student_el_profiles WHERE student_id = ?")
                .param(studentAId).query(String.class).single();
        assertThat(finalElStatus).isEqualTo("exited_monitored");

        // Mark Title III parent notice delivered
        assertThat(director.post("/students/" + studentAId + "/special-programs/el/title-iii-notice/delivered", Map.of(
                "_csrf", dirCsrf,
                "noticeDate", TODAY.toString())).statusCode()).isEqualTo(303);

        // Multilingual Title III print sheets in en, es, ar (dir="rtl" + sped-print-body--rtl), bn
        Map<String, String> expectedHeadingByLang = Map.of(
                "en", "Annual Title III Parent Notification",
                "es", "Notificación Anual para Padres",
                "ar", "إشعار أولياء الأمور السنوي",
                "bn", "বার্ষিক অভিভাবক বিজ্ঞপ্তি");
        for (var entry : expectedHeadingByLang.entrySet()) {
            String lang = entry.getKey();
            HttpResponse<String> printResp = director.get(
                    "/students/" + studentAId + "/special-programs/el/title-iii-notice/print?lang=" + lang);
            assertThat(printResp.statusCode()).as("Title III print lang=%s", lang).isEqualTo(200);
            assertNoStoreHeaders(printResp);
            String html = printResp.body();
            assertThat(html).as("byte-0 DOCTYPE for lang=%s", lang).startsWith("<!DOCTYPE html>");
            assertThat(extractTitle(html)).doesNotContain("Layla").doesNotContain("Al-Mansoor");
            assertRenderedHtmlHygiene(html, false);
            assertThat(html).contains(entry.getValue()).contains("4.85").contains("5.10");
            if ("ar".equals(lang)) {
                assertThat(html).contains("lang=\"ar\" dir=\"rtl\"").contains("sped-print-body--rtl");
            } else {
                assertThat(html).contains("lang=\"" + lang + "\" dir=\"ltr\"").doesNotContain("sped-print-body--rtl");
            }
        }

        // ---- 2. Gifted ALP, Title I Targeted & Section 31a Enroll / Update / Exit ----
        assertThat(teacher.get("/special-programs/programs").statusCode()).isEqualTo(403);
        assertThat(liaison.get("/special-programs/programs").statusCode()).isEqualTo(403);

        HttpResponse<String> programsInitial = director.get("/special-programs/programs");
        assertThat(programsInitial.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(programsInitial);
        assertRenderedHtmlHygiene(programsInitial.body(), false);

        assertThat(director.post("/students/" + studentAId + "/special-programs/enrollments", Map.ofEntries(
                Map.entry("_csrf", dirCsrf),
                Map.entry("schoolYearId", Long.toString(schoolYearId)),
                Map.entry("programCode", "gifted_alp"),
                Map.entry("status", "active"),
                Map.entry("identifiedOn", TODAY.minusDays(20).toString()),
                Map.entry("areaOrFocus", "Accelerated Mathematics"),
                Map.entry("summaryJson", "{\"tier\":\"ALP\"}"))).statusCode()).isEqualTo(303);

        assertThat(director.post("/students/" + studentBId + "/special-programs/enrollments", Map.ofEntries(
                Map.entry("_csrf", dirCsrf),
                Map.entry("schoolYearId", Long.toString(schoolYearId)),
                Map.entry("programCode", "title_i_targeted"),
                Map.entry("status", "active"),
                Map.entry("identifiedOn", TODAY.minusDays(18).toString()),
                Map.entry("areaOrFocus", "Tier 2 Reading Fluency"))).statusCode()).isEqualTo(303);

        assertThat(director.post("/students/" + studentBId + "/special-programs/enrollments", Map.ofEntries(
                Map.entry("_csrf", dirCsrf),
                Map.entry("schoolYearId", Long.toString(schoolYearId)),
                Map.entry("programCode", "section_31a"),
                Map.entry("status", "active"),
                Map.entry("identifiedOn", TODAY.minusDays(15).toString()),
                Map.entry("areaOrFocus", "Math Intervention"))).statusCode()).isEqualTo(303);

        long giftedId = jdbc.sql(
                "SELECT TOP (1) id FROM dbo.student_program_enrollments WHERE student_id = ? AND program_code = N'gifted_alp' ORDER BY id DESC")
                .param(studentAId).query(Long.class).single();
        long sec31aId = jdbc.sql(
                "SELECT TOP (1) id FROM dbo.student_program_enrollments WHERE student_id = ? AND program_code = N'section_31a' ORDER BY id DESC")
                .param(studentBId).query(Long.class).single();

        // Update Gifted ALP to monitoring
        assertThat(director.post("/students/" + studentAId + "/special-programs/enrollments/" + giftedId, Map.of(
                "_csrf", dirCsrf,
                "status", "monitoring",
                "areaOrFocus", "Accelerated STEM Inquiry",
                "summaryJson", "{\"tier\":\"ALP\",\"reviewed\":true}")).statusCode()).isEqualTo(303);

        // Exit Section 31a enrollment
        assertThat(director.post("/students/" + studentBId + "/special-programs/enrollments/" + sec31aId + "/exit", Map.of(
                "_csrf", dirCsrf,
                "exitedOn", TODAY.toString())).statusCode()).isEqualTo(303);

        HttpResponse<String> programsAfter = director.get("/special-programs/programs");
        assertThat(programsAfter.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(programsAfter.body(), false);
        assertThat(programsAfter.body())
                .contains("Accelerated STEM Inquiry")
                .contains("Tier 2 Reading Fluency")
                .contains("Monitoring")
                .contains("Exited");

        // ---- 3. Tier-3B Sealed Stability Liaison Compartment, Hard 403 Isolation, Click-to-Decrypt, Grant & Revoke ----
        for (Browser unauthorized : List.of(districtAdmin, director, spedDirector, counselor, teacher)) {
            HttpResponse<String> blocked = unauthorized.get("/special-programs/stability");
            assertThat(blocked.statusCode()).isEqualTo(403);
            assertNoStoreHeaders(blocked);
        }

        HttpResponse<String> liaisonDesk0 = liaison.get("/special-programs/stability");
        assertThat(liaisonDesk0.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(liaisonDesk0);
        assertRenderedHtmlHygiene(liaisonDesk0.body(), true);
        assertThat(liaisonDesk0.body())
                .contains("sped-banner--teal")
                .contains("Tier-3B Sealed Liaison Compartment")
                .doesNotContain("/special-programs/el")
                .doesNotContain("/special-programs/programs")
                .doesNotContain("/sped/compliance");
        String liaisonCsrf = extractCsrf(liaisonDesk0.body());

        // Missing CSRF rejected with 403
        assertThat(liaison.post("/students/" + studentAId + "/special-programs/stability", Map.of(
                "programType", "mckinney_vento",
                "notesPlaintext", "Should fail without CSRF")).statusCode()).isEqualTo(403);

        // Create sealed McKinney-Vento case #1 and Foster Care case #2
        String secretCase1Narrative = "SEALED_TIER3B_SHELTER_NARRATIVE_9981";
        String secretCase2Narrative = "SEALED_FOSTER_CARE_SECOND_CASE_7742";
        assertThat(liaison.post("/students/" + studentAId + "/special-programs/stability", Map.ofEntries(
                Map.entry("_csrf", liaisonCsrf),
                Map.entry("schoolYearId", Long.toString(schoolYearId)),
                Map.entry("programType", "mckinney_vento"),
                Map.entry("identifiedOn", TODAY.minusDays(10).toString()),
                Map.entry("nighttimeResidenceCode", "shelter_transitional"),
                Map.entry("unaccompaniedYouth", "true"),
                Map.entry("schoolOfOriginId", Long.toString(schoolId)),
                Map.entry("bestInterestDeterminedOn", TODAY.minusDays(8).toString()),
                Map.entry("notesPlaintext", secretCase1Narrative))).statusCode()).isEqualTo(303);

        assertThat(liaison.post("/students/" + studentBId + "/special-programs/stability", Map.ofEntries(
                Map.entry("_csrf", liaisonCsrf),
                Map.entry("schoolYearId", Long.toString(schoolYearId)),
                Map.entry("programType", "foster_care"),
                Map.entry("identifiedOn", TODAY.minusDays(6).toString()),
                Map.entry("nighttimeResidenceCode", "foster_home"),
                Map.entry("schoolOfOriginId", Long.toString(schoolId)),
                Map.entry("notesPlaintext", secretCase2Narrative))).statusCode()).isEqualTo(303);

        long case1Id = jdbc.sql("SELECT TOP (1) id FROM dbo.student_stability_cases WHERE student_id = ? ORDER BY id DESC")
                .param(studentAId).query(Long.class).single();
        long case2Id = jdbc.sql("SELECT TOP (1) id FROM dbo.student_stability_cases WHERE student_id = ? ORDER BY id DESC")
                .param(studentBId).query(Long.class).single();

        // Metadata-only index MUST NEVER leak decrypted plaintext narratives!
        HttpResponse<String> liaisonDesk1 = liaison.get("/special-programs/stability");
        assertThat(liaisonDesk1.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(liaisonDesk1);
        assertRenderedHtmlHygiene(liaisonDesk1.body(), true);
        assertThat(liaisonDesk1.body())
                .contains("Al-Mansoor, Layla")
                .contains("Delgado, Mateo")
                .contains("McKinney-Vento Homeless")
                .contains("Foster Care")
                .contains("Encrypted narrative sealed")
                .doesNotContain(secretCase1Narrative)
                .doesNotContain(secretCase2Narrative)
                .doesNotContain("/students/" + studentAId + "/sped")
                .doesNotContain("/students/" + studentAId + "/record");

        // Click-to-decrypt detail returns decrypted narrative inside .tier.tier--3 and omits student_pivots!
        HttpResponse<String> detailResp = liaison.get(
                "/students/" + studentAId + "/special-programs/stability/" + case1Id);
        assertThat(detailResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(detailResp);
        assertRenderedHtmlHygiene(detailResp.body(), true);
        assertThat(extractTitle(detailResp.body()))
                .doesNotContain("Layla")
                .doesNotContain("Al-Mansoor")
                .doesNotContain("Shelter");
        assertThat(detailResp.body())
                .contains("tier tier--3")
                .contains("Tier-3B Sealed Liaison Compartment")
                .contains(secretCase1Narrative)
                .contains("Categorically eligible")
                .doesNotContain("/students/" + studentAId + "/attendance")
                .doesNotContain("/students/" + studentAId + "/transcript")
                .doesNotContain("/students/" + studentAId + "/discipline");

        // Strict fail-closed 403 on case detail for district_admin, special_programs_director, sped_director, counselor, teacher!
        for (Browser unauthorized : List.of(districtAdmin, director, spedDirector, counselor, teacher)) {
            HttpResponse<String> blockedDetail = unauthorized.get(
                    "/students/" + studentAId + "/special-programs/stability/" + case1Id);
            assertThat(blockedDetail.statusCode()).isEqualTo(403);
            assertNoStoreHeaders(blockedDetail);
        }

        // Grant time-limited access to counselor on case1 ONLY
        String futureExpiry = Instant.now().plus(24, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString();
        assertThat(liaison.post("/students/" + studentAId + "/special-programs/stability/" + case1Id + "/grants", Map.of(
                "_csrf", liaisonCsrf,
                "targetUserId", Long.toString(counselorUserId),
                "expiresAt", futureExpiry)).statusCode()).isEqualTo(303);

        long grantId = jdbc.sql(
                "SELECT TOP (1) id FROM dbo.student_stability_access_grants WHERE stability_case_id = ? AND user_id = ? ORDER BY id DESC")
                .params(case1Id, counselorUserId).query(Long.class).single();

        // Counselor can now view metadata-only desk with ONLY case1 (NOT case2), zero create form, zero plaintext
        HttpResponse<String> counselorDesk = counselor.get("/special-programs/stability");
        assertThat(counselorDesk.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(counselorDesk);
        assertThat(counselorDesk.body())
                .contains("Al-Mansoor, Layla")
                .doesNotContain("Delgado, Mateo")
                .doesNotContain(secretCase1Narrative)
                .doesNotContain("stability-create-form");

        // Counselor can decrypt case1 read-only (zero edit/close/grant forms), STILL 403 on case2!
        HttpResponse<String> counselorCase1 = counselor.get(
                "/students/" + studentAId + "/special-programs/stability/" + case1Id);
        assertThat(counselorCase1.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(counselorCase1);
        assertThat(counselorCase1.body())
                .contains(secretCase1Narrative)
                .contains("read-only explicit time-limited grant")
                .doesNotContain("Re-encrypt &amp; save changes")
                .doesNotContain("End stability case")
                .doesNotContain("Grant temporary read access");
        assertThat(counselor.get("/students/" + studentBId + "/special-programs/stability/" + case2Id).statusCode())
                .isEqualTo(403);

        // Counselor cannot mutate case1 even with valid CSRF
        String counselorCsrf = extractCsrf(counselorCase1.body());
        assertThat(counselor.post("/students/" + studentAId + "/special-programs/stability/" + case1Id + "/close", Map.of(
                "_csrf", counselorCsrf)).statusCode()).isEqualTo(403);

        // Liaison revokes grant -> immediate 403 for counselor on both case1 and stability index!
        assertThat(liaison.post(
                "/students/" + studentAId + "/special-programs/stability/" + case1Id + "/grants/" + grantId + "/revoke",
                Map.of("_csrf", liaisonCsrf)).statusCode()).isEqualTo(303);

        assertThat(counselor.get("/students/" + studentAId + "/special-programs/stability/" + case1Id).statusCode())
                .isEqualTo(403);
        assertThat(counselor.get("/special-programs/stability").statusCode()).isEqualTo(403);

        // Liaison closes case1 cleanly
        assertThat(liaison.post("/students/" + studentAId + "/special-programs/stability/" + case1Id + "/close", Map.of(
                "_csrf", liaisonCsrf,
                "exitedOn", TODAY.toString())).statusCode()).isEqualTo(303);
        String closedStatus = jdbc.sql("SELECT status FROM dbo.student_stability_cases WHERE id = ?")
                .param(case1Id).query(String.class).single();
        assertThat(closedStatus).isEqualTo("ended");
    }

    @Test
    void phase3TemplatesObeyStrictCspTealLockZeroBannedWordsZeroTdInputsAndValidButtons() throws Exception {
        List<Path> nonTealTemplates = List.of(
                Path.of("src/main/jte/sped/el_index.jte"),
                Path.of("src/main/jte/sped/title_iii_print.jte"),
                Path.of("src/main/jte/sped/programs_index.jte"),
                Path.of("src/main/jte/sped/pivots.jte"));

        List<Path> tier3bTemplates = List.of(
                Path.of("src/main/jte/sped/stability_index.jte"),
                Path.of("src/main/jte/sped/stability_detail.jte"));

        for (Path file : nonTealTemplates) {
            String src = Files.readString(file);
            assertCommonTemplateHygiene(file, src);
            String lower = src.toLowerCase(Locale.ROOT);
            assertThat(lower)
                    .as("strict ZERO teal on non-confidential template %s", file)
                    .doesNotContain("tier--3")
                    .doesNotContain("sped-banner--teal")
                    .doesNotContain("--sped-tier3-teal")
                    .doesNotContain("--ui-teal")
                    .doesNotContain("007278")
                    .doesNotContain("teal");
        }

        for (Path file : tier3bTemplates) {
            String src = Files.readString(file);
            assertCommonTemplateHygiene(file, src);
        }

        String stabilityIndexSrc = Files.readString(Path.of("src/main/jte/sped/stability_index.jte"));
        assertThat(stabilityIndexSrc).contains("sped-banner sped-banner--teal");
        String stabilityDetailSrc = Files.readString(Path.of("src/main/jte/sped/stability_detail.jte"));
        assertThat(stabilityDetailSrc)
                .contains("tier tier--3")
                .doesNotContain("student_pivots");
    }

    private static void assertCommonTemplateHygiene(Path file, String src) {
        String lower = src.toLowerCase(Locale.ROOT);
        assertThat(INLINE_STYLE_ATTR.matcher(src).find()).as("zero inline style= in %s", file).isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(src).find()).as("zero on*= in %s", file).isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(src).find()).as("zero inline <script> in %s", file).isFalse();
        assertThat(lower).as("zero <svg in %s", file).doesNotContain("<svg");
        assertThat(RAW_HEX_COLOR.matcher(src).find()).as("zero raw hex colors in %s", file).isFalse();
        assertThat(TD_VISIBLE_INPUT.matcher(withoutGatedInlineEditors(src)).find())
                .as("zero un-gated visible inputs in <td> in %s", file)
                .isFalse();
        assertThat(lower)
                .as("valid buttons and same-origin in %s", file)
                .doesNotContain("app-button--raised")
                .doesNotContain("app-button--outlined")
                .doesNotContain("http://")
                .doesNotContain("https://");
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("%s must not contain banned word '%s'", file, banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static void assertRenderedHtmlHygiene(String html, boolean expectTeal) {
        String lower = html.toLowerCase(Locale.ROOT);
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("zero inline on*=").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("zero inline <script>").isFalse();
        assertThat(TD_VISIBLE_INPUT.matcher(withoutGatedInlineEditors(html)).find())
                .as("zero un-gated visible inputs in <td>")
                .isFalse();
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("rendered HTML must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
        if (expectTeal) {
            assertThat(lower.contains("sped-banner--teal") || lower.contains("tier--3"))
                    .as("Tier-3B screen must apply Teal Lock class")
                    .isTrue();
        } else {
            assertThat(lower)
                    .doesNotContain("sped-banner--teal")
                    .doesNotContain("tier--3")
                    .doesNotContain("007278");
        }
    }

    private static List<String> allHrefs(ShellNavigation.NavigationView nav) {
        List<String> hrefs = new ArrayList<>();
        for (ShellNavigation.NavModule mod : nav.allModules()) {
            hrefs.add(mod.href());
            mod.features().forEach(l -> hrefs.add(l.href()));
            mod.reports().forEach(l -> hrefs.add(l.href()));
            mod.codes().forEach(l -> hrefs.add(l.href()));
            mod.settings().forEach(l -> hrefs.add(l.href()));
            mod.utilities().forEach(l -> hrefs.add(l.href()));
        }
        return hrefs;
    }

    private static String withoutGatedInlineEditors(String markup) {
        String withoutRows = GATED_INLINE_EDIT_ROW.matcher(markup).replaceAll("");
        return GATED_INLINE_FIELD.matcher(withoutRows).replaceAll("");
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

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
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
                "sped-p3",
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
        StudentScopeService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        UiShellFilter.class,
        SpedWeb.class,
        SpecialProgramsElController.class,
        SpecialProgramsMultiController.class,
        StabilityLiaisonController.class,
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
