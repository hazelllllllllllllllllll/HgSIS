package org.hydrogen.web.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.migration.MigrationStagingService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.migrate.historical.HistoricalDomain;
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
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end live SQL Server + Spring Boot + Spring Security (CSRF &amp; SQL Server Session) + JTE HTTP
 * verification for {@code T3-01} Historical Migration Cutover Workbench ({@code /district/migration/**})
 * and SPED Historical ETLs ({@code SPED_PLAN} &amp; {@code SPED_SERVICE_MINUTES}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep} compliance, RBAC ({@code 401}/{@code 403}/{@code 200}), CSRF enforcement,
 *       and {@code Cache-Control: private, no-store} + {@code Vary: Cookie};</li>
 *   <li>Orbit Flat CSS, strict CSP, WCAG 2.1 AA, and zero banned product words;</li>
 *   <li>Tier-3 clinical-note refusal guaranteeing zero rows in {@code dbo.plan_clinical_notes};</li>
 *   <li>Staging -&gt; dry-run -&gt; atomic commit -&gt; SHA-256 idempotent re-run -&gt; PII-free reconciliation JSON
 *       -&gt; deterministic reverse-order rollback across {@code dbo.support_plans},
 *       {@code dbo.plan_accommodations}, and {@code dbo.plan_service_minutes}.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = HistoricalMigrationLiveSqlTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class HistoricalMigrationLiveSqlTest {

    private static final String HOST = "mig-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-migration-web-test-key!".getBytes(StandardCharsets.UTF_8));
    private static final JsonMapper JSON = JsonMapper.builder().build();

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
    private static final Pattern ICON_REF = Pattern.compile(
            "@template\\.layout\\.icon\\(\\s*name\\s*=\\s*\"([a-z0-9_]+)\"|data-icon=\"([a-z0-9_]+)\"");
    private static final Pattern BATCH_LOCATION_ID = Pattern.compile("/district/migration/batches/(\\d+)");

    private static final ConcurrentHashMap<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static TenantDescriptor tenant;
    private static DataSource districtDs;
    private static JdbcClient districtDb;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    MigrationStagingService stagingService;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUpDatabase() {
        dbName = SharedSqlServer.createDatabase("mig_web");
        dbOpsName = SharedSqlServer.createDatabase("mig_web_ops");
        tenant = new TenantDescriptor(
                "oakridge-mig",
                "Oakridge Public Schools",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(tenant), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        districtDs = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        districtDb = JdbcClient.create(districtDs);

        districtDb.sql("""
                INSERT INTO dbo.districts (slug, name, state_district_code)
                VALUES (N'oakridge-mig', N'Oakridge Public Schools', N'82020')
                """).update();
        long distId = districtDb.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();
        districtDb.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, N'Oakridge High', N'05101')")
                .param(distId).update();
        long schoolId = districtDb.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id ASC").query(Long.class).single();
        districtDb.sql("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)")
                .update();

        districtDb.sql("""
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (?, N'S-SPED-101', N'Maya', N'Vance', N'10', N'active'),
                       (?, N'S-SPED-102', N'Liam', N'Carter', N'08', N'active')
                """).params(schoolId, schoolId).update();

        districtDb.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0").update();
        seedUser(districtDb, "admin@mig.test", "Dana Admin", "district_admin", null);
        seedUser(districtDb, "teacher@mig.test", "Morgan Teacher", "teacher", schoolId);
    }

    private static void seedUser(JdbcClient db, String email, String name, String roleKey, Long schoolId) {
        db.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active')")
                .params(email, name).update();
        long uid = db.sql("SELECT id FROM dbo.users WHERE email = ?").param(email).query(Long.class).single();
        long rid = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(uid, rid).update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(uid, rid, schoolId).update();
        }
        db.sql("INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (?, N'email_otp', ?)")
                .params(uid, email).update();
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(dbOpsName);
    }

    @Test
    @Order(1)
    void routeSweepAndStaticAssetsPassOrbitFlatCspWcagAndCopyHygiene() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        assertThat(stagingService.supportedDomains())
                .contains(HistoricalDomain.SPED_PLAN, HistoricalDomain.SPED_SERVICE_MINUTES);

        Path cssPath = Path.of("src/main/resources/static/css/historical_migration.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(RAW_HEX_COLOR.matcher(css).find())
                .as("historical_migration.css must contain ZERO raw hex colors")
                .isFalse();
        assertThat(cssLower)
                .doesNotContain("007278")
                .doesNotContain("077568")
                .doesNotContain("--ui-teal")
                .doesNotContain("teal")
                .doesNotContain("box-shadow")
                .doesNotContain("gradient")
                .doesNotContain("http://")
                .doesNotContain("https://");
        assertNoBannedWords("historical_migration.css", css);

        String iconsCss = Files.readString(Path.of("src/main/resources/static/css/ui/icons.css"), StandardCharsets.UTF_8);
        for (String name : List.of("cutover_hub.jte", "cutover_batch.jte")) {
            Path jtePath = Path.of("src/main/jte/migration", name);
            String jte = Files.readString(jtePath, StandardCharsets.UTF_8);
            String lower = jte.toLowerCase(Locale.ROOT);
            assertThat(INLINE_STYLE_ATTR.matcher(jte).find()).as(name + " zero inline style=").isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(jte).find()).as(name + " zero inline on*=").isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(jte).find()).as(name + " zero inline <script>").isFalse();
            assertThat(TD_VISIBLE_INPUT.matcher(jte).find()).as(name + " zero visible inputs in <td>").isFalse();
            assertThat(lower).as(name + " zero <svg or forbidden color")
                    .doesNotContain("<svg")
                    .doesNotContain("007278")
                    .doesNotContain("--ui-teal")
                    .doesNotContain("teal");
            assertNoBannedWords(name, jte);

            // Every <table> must carry <caption class="b3c-sr-only"> and scope="col" on <th>.
            long tableCount = Pattern.compile("<table[\\s>]").matcher(jte).results().count();
            long captionCount = Pattern.compile("<caption\\s+class=\"b3c-sr-only\">").matcher(jte).results().count();
            assertThat(captionCount).as(name + " sr-only caption per table").isEqualTo(tableCount);
            assertThat(Pattern.compile("<th(?=[\\s>])(?![^>]*scope=\"col\")").matcher(jte).find())
                    .as(name + " every <th> has scope=\"col\"")
                    .isFalse();

            Matcher iconMatcher = ICON_REF.matcher(jte);
            while (iconMatcher.find()) {
                String iconName = iconMatcher.group(1) != null ? iconMatcher.group(1) : iconMatcher.group(2);
                assertThat(iconsCss)
                        .as("icon '%s' referenced in %s exists in icons.css", iconName, name)
                        .contains("[data-icon=\"" + iconName + "\"]");
            }
        }
    }

    @Test
    @Order(2)
    void enforcesAuthRbac401And403CsrfAndNoStoreHeaders() throws Exception {
        // 1. Unauthenticated API request -> 401; browser request -> 302 to /sign-in.
        Browser anon = new Browser();
        HttpResponse<String> anonJson = anon.get("/district/migration", "application/json");
        assertThat(anonJson.statusCode()).isEqualTo(401);

        HttpResponse<String> anonHtml = anon.get("/district/migration", "text/html");
        assertThat(anonHtml.statusCode()).isEqualTo(302);
        assertThat(anonHtml.headers().firstValue("Location")).hasValueSatisfying(loc -> assertThat(loc).contains("/sign-in"));

        // 2. Authenticated teacher (lacks district.migration_cutover_manage) -> 403 + no-store + Vary: Cookie.
        Browser teacher = signedIn("teacher@mig.test");
        HttpResponse<String> teacherHub = teacher.get("/district/migration");
        assertThat(teacherHub.statusCode()).isEqualTo(403);
        assertNoStoreAndVary(teacherHub);

        // 3. Authenticated district admin -> 200 + strict headers + single <h1> + CSP hygiene.
        Browser admin = signedIn("admin@mig.test");
        HttpResponse<String> hub = admin.get("/district/migration");
        assertThat(hub.statusCode()).isEqualTo(200);
        assertNoStoreAndVary(hub);
        String html = hub.body();
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(html)
                .contains("Historical Migration Cutover Workbench")
                .contains("sped_plan")
                .contains("sped_service_minutes")
                .doesNotContain("<svg");
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).isFalse();
        assertNoBannedWords("GET /district/migration", html);

        // 4. CSRF enforcement on POST routes (missing _csrf -> 403).
        byte[] dummyCsv = "student_sis_id,plan_type,effective_on\nS-SPED-101,iep,2025-09-10\n"
                .getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> noCsrfStage = admin.postMultipart(
                "/district/migration/stage", Map.of("domain", "sped_plan"),
                "file", "no_csrf.csv", "text/csv", dummyCsv);
        assertThat(noCsrfStage.statusCode()).isEqualTo(403);

        HttpResponse<String> noCsrfCommit = admin.post("/district/migration/batches/1/commit", Map.of());
        assertThat(noCsrfCommit.statusCode()).isEqualTo(403);

        HttpResponse<String> noCsrfRollback = admin.post("/district/migration/batches/1/rollback", Map.of());
        assertThat(noCsrfRollback.statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void clinicalNoteCsvIsHardBlockedAndNeverWritesPlanClinicalNotes() throws Exception {
        Browser admin = signedIn("admin@mig.test");
        String csrf = extractCsrf(admin.get("/district/migration").body());

        byte[] clinicalCsv = """
                student_sis_id,plan_type,effective_on,clinical_notes
                S-SPED-101,iep,2025-09-10,Sensitive psychologist clinical note that must be rejected
                """.getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> staged = admin.postMultipart(
                "/district/migration/stage",
                Map.of("_csrf", csrf, "domain", "sped_plan"),
                "file",
                "clinical_blocked.csv",
                "text/csv",
                clinicalCsv);
        assertThat(staged.statusCode()).isEqualTo(303);
        long batchId = extractBatchIdFromLocation(staged);

        HttpResponse<String> detail = admin.get("/district/migration/batches/" + batchId);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertNoStoreAndVary(detail);
        assertThat(detail.body())
                .contains("BANNED_CLINICAL_COLUMN")
                .contains("Staged (Blocked)")
                .doesNotContain("Commit Batch Atomically")
                .doesNotContain("Sensitive psychologist clinical note");

        // Attempting commit directly must be rejected with 422.
        String detailCsrf = extractCsrf(detail.body());
        HttpResponse<String> commitBlocked = admin.post(
                "/district/migration/batches/" + batchId + "/commit",
                Map.of("_csrf", detailCsrf));
        assertThat(commitBlocked.statusCode()).isEqualTo(422);

        assertThat(countRows("dbo.plan_clinical_notes")).isZero();
        assertThat(countRows("dbo.support_plans")).isZero();
    }

    @Test
    @Order(4)
    void spedPlanAndServiceMinutesEndToEndStageCommitIdempotentRerunAndRollback() throws Exception {
        Browser admin = signedIn("admin@mig.test");

        // ---- A. Stage & Commit SPED_PLAN (IEP with MARSE dates + 504 + inline accommodations) ----
        String hubCsrf = extractCsrf(admin.get("/district/migration").body());
        byte[] planCsv = """
                student_sis_id,plan_type,status,effective_on,annual_review_due_on,reeval_due_on,primary_disability_code,lre_code,lre_gen_ed_pct,fape_notice_due_on,parent_consent_due_on,implementation_due_on,accommodation_category,accommodation_description,accommodation_scope
                S-SPED-101,iep,active,2025-09-10,2026-09-09,2028-09-09,SLD,LRE-80,82.50,2025-09-19,2025-09-24,2025-10-01,testing,Extended time 1.5x on assessments,state_assessment
                S-SPED-102,504,active,2025-09-12,2026-09-11,,OHI,,100.00,,,,instructional,Preferential front-row seating,classroom
                """.getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> planStaged = admin.postMultipart(
                "/district/migration/stage",
                Map.of("_csrf", hubCsrf, "domain", "sped_plan"),
                "file",
                "historical_sped_plans.csv",
                "text/csv",
                planCsv);
        assertThat(planStaged.statusCode()).isEqualTo(303);
        long planBatchId = extractBatchIdFromLocation(planStaged);

        HttpResponse<String> planDetail = admin.get("/district/migration/batches/" + planBatchId);
        assertThat(planDetail.statusCode()).isEqualTo(200);
        assertNoStoreAndVary(planDetail);
        String planHtml = planDetail.body();
        assertThat(Pattern.compile("<h1[\\s>]").matcher(planHtml).results().count()).isEqualTo(1);
        assertThat(extractTitle(planHtml))
                .doesNotContain("Maya")
                .doesNotContain("Vance")
                .doesNotContain("Liam")
                .doesNotContain("Carter");
        assertThat(planHtml)
                .contains("Validated (Ready)")
                .contains("Commit Batch Atomically")
                .contains("data-pii-blur=\"true\">S-SPED-101")
                .contains("data-pii-blur=\"true\">S-SPED-102");

        HttpResponse<String> planCommitted = admin.post(
                "/district/migration/batches/" + planBatchId + "/commit",
                Map.of("_csrf", extractCsrf(planHtml)));
        assertThat(planCommitted.statusCode()).isEqualTo(303);
        assertThat(planCommitted.headers().firstValue("Location"))
                .hasValue("/district/migration/batches/" + planBatchId + "?notice=committed");

        // Verify SQL Server target rows + MARSE dates + zero clinical notes.
        assertThat(countRows("dbo.support_plans")).isEqualTo(2);
        assertThat(countRows("dbo.plan_accommodations")).isEqualTo(2);
        assertThat(countRows("dbo.plan_clinical_notes")).isZero();

        LocalDate fapeDue = districtDb.sql("""
                        SELECT sp.fape_notice_due_on
                        FROM dbo.support_plans AS sp
                        JOIN dbo.students AS st ON st.id = sp.student_id
                        WHERE st.sis_id = N'S-SPED-101' AND sp.plan_type = N'iep'
                        """).query(LocalDate.class).single();
        assertThat(fapeDue).isEqualTo(LocalDate.of(2025, 9, 19));

        // ---- B. SHA-256 Idempotent Re-run (zero duplicates) ----
        String rerunCsrf = extractCsrf(admin.get("/district/migration").body());
        HttpResponse<String> duplicateUpload = admin.postMultipart(
                "/district/migration/stage",
                Map.of("_csrf", rerunCsrf, "domain", "sped_plan"),
                "file",
                "historical_sped_plans_copy.csv",
                "text/csv",
                planCsv);
        assertThat(duplicateUpload.statusCode()).isEqualTo(303);
        assertThat(duplicateUpload.headers().firstValue("Location"))
                .hasValue("/district/migration/batches/" + planBatchId + "?notice=duplicate_committed");
        assertThat(countRows("dbo.support_plans")).isEqualTo(2);
        assertThat(countRows("dbo.plan_accommodations")).isEqualTo(2);

        // ---- C. PII-Free Reconciliation JSON Download ----
        HttpResponse<String> reconResp = admin.get(
                "/district/migration/batches/" + planBatchId + "/reconciliation.json", "application/json");
        assertThat(reconResp.statusCode()).isEqualTo(200);
        assertNoStoreAndVary(reconResp);
        assertThat(reconResp.body())
                .doesNotContain("Maya")
                .doesNotContain("Vance")
                .doesNotContain("Liam")
                .doesNotContain("Carter");
        JsonNode reconJson = JSON.readTree(reconResp.body());
        assertThat(reconJson.path("domain").asString()).isEqualTo("sped_plan");
        assertThat(reconJson.path("status").asString()).isEqualTo("committed");
        assertThat(reconJson.path("appliedCounts").path("inserts").asInt()).isEqualTo(2);
        assertThat(reconJson.path("sourceSha256").asString()).hasSize(64);
        assertThat(reconJson.path("canonicalDigestSha256").asString()).hasSize(64);

        // ---- D. Stage & Commit SPED_SERVICE_MINUTES + Idempotent Update + Reverse Rollback ----
        byte[] svcInitialCsv = """
                student_sis_id,plan_type,plan_effective_on,service_type,minutes_per_period,frequency_unit,provider_role,setting,service_category,provider_discipline
                S-SPED-101,iep,2025-09-10,Speech-Language Therapy,45.50,week,Speech-Language Pathologist,Therapy Room,related_service,slp
                """.getBytes(StandardCharsets.UTF_8);

        long svcInitialBatchId = stageAndCommit(admin, "sped_service_minutes", "svc_initial.csv", svcInitialCsv);
        assertThat(countRows("dbo.plan_service_minutes")).isEqualTo(1);
        BigDecimal initialMins = districtDb.sql("SELECT minutes_per_period FROM dbo.plan_service_minutes")
                .query(BigDecimal.class).single();
        assertThat(initialMins).isEqualByComparingTo("45.50");

        byte[] svcUpdateCsv = """
                student_sis_id,plan_type,plan_effective_on,service_type,minutes_per_period,frequency_unit,provider_role,setting,service_category,provider_discipline
                S-SPED-101,iep,2025-09-10,Speech-Language Therapy,60.00,week,Speech-Language Pathologist,Therapy Room,related_service,slp
                """.getBytes(StandardCharsets.UTF_8);

        long svcUpdateBatchId = stageAndCommit(admin, "sped_service_minutes", "svc_update.csv", svcUpdateCsv);
        assertThat(countRows("dbo.plan_service_minutes")).isEqualTo(1);
        BigDecimal updatedMins = districtDb.sql("SELECT minutes_per_period FROM dbo.plan_service_minutes")
                .query(BigDecimal.class).single();
        assertThat(updatedMins).isEqualByComparingTo("60.00");

        // Roll back update batch -> restores prior 45.50 value.
        rollbackBatch(admin, svcUpdateBatchId);
        BigDecimal restoredMins = districtDb.sql("SELECT minutes_per_period FROM dbo.plan_service_minutes")
                .query(BigDecimal.class).single();
        assertThat(restoredMins).isEqualByComparingTo("45.50");

        // Roll back initial service minutes batch -> deletes row cleanly.
        rollbackBatch(admin, svcInitialBatchId);
        assertThat(countRows("dbo.plan_service_minutes")).isZero();

        // Roll back SPED_PLAN batch -> deletes plan_accommodations BEFORE support_plans (reverse applied_order).
        rollbackBatch(admin, planBatchId);
        assertThat(countRows("dbo.plan_accommodations")).isZero();
        assertThat(countRows("dbo.support_plans")).isZero();
        assertThat(countRows("dbo.plan_clinical_notes")).isZero();
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private long stageAndCommit(Browser admin, String domain, String fileName, byte[] csv) throws Exception {
        String csrf = extractCsrf(admin.get("/district/migration").body());
        HttpResponse<String> staged = admin.postMultipart(
                "/district/migration/stage",
                Map.of("_csrf", csrf, "domain", domain),
                "file",
                fileName,
                "text/csv",
                csv);
        assertThat(staged.statusCode()).isEqualTo(303);
        long batchId = extractBatchIdFromLocation(staged);

        HttpResponse<String> detail = admin.get("/district/migration/batches/" + batchId);
        assertThat(detail.statusCode()).isEqualTo(200);
        HttpResponse<String> committed = admin.post(
                "/district/migration/batches/" + batchId + "/commit",
                Map.of("_csrf", extractCsrf(detail.body())));
        assertThat(committed.statusCode()).isEqualTo(303);
        assertThat(committed.headers().firstValue("Location"))
                .hasValue("/district/migration/batches/" + batchId + "?notice=committed");
        return batchId;
    }

    private void rollbackBatch(Browser admin, long batchId) throws Exception {
        HttpResponse<String> detail = admin.get("/district/migration/batches/" + batchId);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.body()).contains("Roll Back Batch");
        HttpResponse<String> rolledBack = admin.post(
                "/district/migration/batches/" + batchId + "/rollback",
                Map.of("_csrf", extractCsrf(detail.body())));
        assertThat(rolledBack.statusCode()).isEqualTo(303);
        assertThat(rolledBack.headers().firstValue("Location"))
                .hasValue("/district/migration/batches/" + batchId + "?notice=rolled_back");
    }

    private static int countRows(String table) {
        return districtDb.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }

    private static void assertNoStoreAndVary(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control"))
                .hasValueSatisfying(cc -> assertThat(cc).contains("private").contains("no-store"));
        assertThat(resp.headers().allValues("Vary"))
                .anySatisfy(v -> assertThat(v).contains("Cookie"));
    }

    private static void assertNoBannedWords(String where, String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        for (String word : BANNED_WORDS) {
            assertThat(lower).as("%s must not contain banned word '%s'", where, word)
                    .doesNotContain(word.toLowerCase(Locale.ROOT));
        }
    }

    private static long extractBatchIdFromLocation(HttpResponse<?> response) {
        String loc = response.headers().firstValue("Location").orElseThrow();
        Matcher m = BATCH_LOCATION_ID.matcher(loc);
        assertThat(m.find()).as("batch redirect location: %s", loc).isTrue();
        return Long.parseLong(m.group(1));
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
            return get(path, "text/html");
        }

        HttpResponse<String> get(String path, String accept) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", accept);
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (var entry : form.entrySet()) {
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

        HttpResponse<String> postMultipart(
                String path,
                Map<String, String> fields,
                String fileFieldName,
                String fileName,
                String contentType,
                byte[] fileBytes) throws Exception {
            String boundary = "----HydrogenMigBoundary" + System.nanoTime();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (var entry : fields.entrySet()) {
                out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(("Content-Disposition: form-data; name=\"" + entry.getKey() + "\"\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.write("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Disposition: form-data; name=\"" + fileFieldName + "\"; filename=\"" + fileName + "\"\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(fileBytes);
            out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()));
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

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @ComponentScan(basePackages = "org.hydrogen.domain.migration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        HistoricalMigrationController.class,
        StudentScopeService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        UiShellFilter.class,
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
