package org.hydrogen.web.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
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
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.Base32;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.auth.TotpCodes;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.ops.BackupDrService;
import org.hydrogen.domain.printing.PrintStudioService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.search.StudentPhotoService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.printing.PrintStudioController;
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
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring Boot + Spring Security (CSRF + SQL Server Spring Session) + JTE + PDF renderer
 * integration tests for Wave D Track D3:
 * <ul>
 *   <li>{@link BackupDrController} ({@code /district/operations/backups/**});</li>
 *   <li>{@link PrintStudioController} ({@code /printing/{badges,labels,letters}/**});</li>
 *   <li>{@link AccessLogRouteSweep}, RBAC 403, CSRF 403, strict no-store headers, and CSP/copy hygiene.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = BackupDrAndPrintStudioWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class BackupDrAndPrintStudioWebTest {

    private static final String SLUG = "ops-ps-d3";
    private static final String HOST = "ops-ps-d3.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-wave-d3-web-test-key!!!".getBytes(StandardCharsets.UTF_8));

    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School",
            "MI" + "STAR",
            "Sky" + "ward",
            "Infinite " + "Campus",
            "Syn" + "ergy",
            "Ae" + "ries",
            "Met" + "ro",
            "Share" + "Point",
            "Off" + "ice",
            "Win" + "dows");
    private static final String DISALLOWED_HEX_A = "0072" + "78";
    private static final String DISALLOWED_HEX_B = "0775" + "68";
    private static final String DISALLOWED_HUE_TOKEN = "--ui-" + "te" + "al";
    private static final String DISALLOWED_HUE_WORD = "te" + "al";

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
    private static final Pattern CSRF_INPUT = Pattern.compile(
            "name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"");
    private static final Pattern TOTP_SECRET = Pattern.compile("data-totp-secret=\"([A-Z2-7]+)\"");
    private static final Pattern RECOVERY_CODE = Pattern.compile("data-recovery-code>([a-z2-7]{4}-[a-z2-7]{4}-[a-z2-7]{4})<");

    private static final ConcurrentHashMap<String, String> OTP_CODES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Deque<String>> RECOVERY_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static TenantDescriptor tenant;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long schoolYearId;
    private static long studentOneId;
    private static long studentTwoId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUpDatabase() {
        dbName = SharedSqlServer.createDatabase("d3_ops_ps");
        dbOpsName = SharedSqlServer.createDatabase("d3_ops_ps_ops");
        tenant = new TenantDescriptor(
                SLUG,
                "Pinecrest Public Schools",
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

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient db = JdbcClient.create(ds);

        long districtId = insert(db,
                "INSERT INTO dbo.districts (slug, name, street_line_1, city, state_code, postal_code, phone) "
                        + "VALUES (N'ops-ps-d3', N'Pinecrest Public Schools', N'100 Maple Ave', N'Lansing', N'MI', N'48912', N'517-555-0100')");
        schoolId = insert(db,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) "
                        + "VALUES (" + districtId + ", N'Pinecrest High School', N'04110')");
        schoolYearId = insert(db,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-24', '2027-06-11', 1)");

        seedUser(db, "admin@d3.test", "Avery Admin", "district_admin", null);
        seedUser(db, "registrar@d3.test", "Riley Registrar", "registrar", schoolId);
        seedUser(db, "driver@d3.test", "Casey Driver", "bus_driver", schoolId);
        seedUserWithoutRole(db, "norole@d3.test", "Jordan Guest");

        studentOneId = createStudent(db, schoolId, schoolYearId, "PS-1001", "Maya", "Alvarez", "11");
        studentTwoId = createStudent(db, schoolId, schoolYearId, "PS-1002", "Noah", "Brooks", "10");

        long householdId = insert(db,
                "INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                        + "VALUES (N'412 Oak Ridge Ln', N'Lansing', N'MI', N'48912')");
        long guardianId = insert(db,
                "INSERT INTO dbo.guardians (first_name, last_name, email) "
                        + "VALUES (N'Elena', N'Alvarez', N'elena.alvarez@example.test')");
        db.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)")
                .params(householdId, studentOneId)
                .update();
        db.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, emergency_priority) "
                        + "VALUES (?, ?, N'Parent', 1, 1, 1)")
                .params(studentOneId, guardianId)
                .update();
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
    void routeSweepAndStaticSourcesPassCspZeroHexIconAndCopyHygieneChecks() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        Path cssPath = Path.of("src/main/resources/static/css/print_studio.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(RAW_HEX_COLOR.matcher(css).find())
                .as("print_studio.css must contain zero raw hex colors")
                .isFalse();
        assertThat(cssLower)
                .doesNotContain(DISALLOWED_HEX_A)
                .doesNotContain(DISALLOWED_HEX_B)
                .doesNotContain(DISALLOWED_HUE_TOKEN)
                .doesNotContain(DISALLOWED_HUE_WORD)
                .doesNotContain("box-shadow")
                .doesNotContain("gradient")
                .doesNotContain("http://")
                .doesNotContain("https://");
        assertNoBannedWords("print_studio.css", css);

        for (String javaRel : List.of(
                "src/main/java/org/hydrogen/web/ops/BackupDrController.java",
                "src/main/java/org/hydrogen/web/printing/PrintStudioController.java")) {
            assertNoBannedWords(javaRel, Files.readString(Path.of(javaRel), StandardCharsets.UTF_8));
        }

        String iconsCss = Files.readString(
                Path.of("src/main/resources/static/css/ui/icons.css"), StandardCharsets.UTF_8);
        for (String jteRel : List.of(
                "src/main/jte/ops/backups.jte",
                "src/main/jte/printing/pivots.jte",
                "src/main/jte/printing/badges.jte",
                "src/main/jte/printing/labels.jte",
                "src/main/jte/printing/letters.jte")) {
            String jte = Files.readString(Path.of(jteRel), StandardCharsets.UTF_8);
            String lower = jte.toLowerCase(Locale.ROOT);
            assertThat(INLINE_STYLE_ATTR.matcher(jte).find()).as(jteRel + " zero inline style=").isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(jte).find()).as(jteRel + " zero inline on*=").isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(jte).find()).as(jteRel + " zero inline <script>").isFalse();
            assertThat(TD_VISIBLE_INPUT.matcher(jte).find()).as(jteRel + " zero visible inputs in <td>").isFalse();
            assertThat(lower)
                    .as(jteRel + " zero <svg or disallowed hues")
                    .doesNotContain("<svg")
                    .doesNotContain(DISALLOWED_HEX_A)
                    .doesNotContain(DISALLOWED_HEX_B)
                    .doesNotContain(DISALLOWED_HUE_TOKEN)
                    .doesNotContain(DISALLOWED_HUE_WORD);
            assertNoBannedWords(jteRel, jte);

            Matcher iconMatcher = ICON_REF.matcher(jte);
            while (iconMatcher.find()) {
                String iconName = iconMatcher.group(1) != null ? iconMatcher.group(1) : iconMatcher.group(2);
                assertThat(iconsCss)
                        .as("icon '%s' referenced in %s must exist in icons.css", iconName, jteRel)
                        .contains("[data-icon=\"" + iconName + "\"]");
            }
        }
    }

    @Test
    @Order(2)
    void rbacCsrfAndNoStoreHeadersAreEnforcedAcrossBackupsAndPrintStudio() throws Exception {
        Browser anon = new Browser();
        assertThat(anon.get("/district/operations/backups").statusCode()).isIn(302, 401);
        assertThat(anon.get("/district/operations/backups/script.ps1").statusCode()).isIn(302, 401);
        assertThat(anon.get("/printing/badges").statusCode()).isIn(302, 401);
        assertThat(anon.get("/printing/labels").statusCode()).isIn(302, 401);
        assertThat(anon.get("/printing/letters").statusCode()).isIn(302, 401);

        // User with no role -> 403 everywhere with no-store headers
        Browser noRole = signedIn("norole@d3.test");
        HttpResponse<String> deniedBackups = noRole.get("/district/operations/backups");
        assertThat(deniedBackups.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(deniedBackups);
        assertThat(noRole.get("/district/operations/backups/script.ps1").statusCode()).isEqualTo(403);

        HttpResponse<String> deniedBadges = noRole.get("/printing/badges");
        assertThat(deniedBadges.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(deniedBadges);
        assertThat(noRole.get("/printing/labels").statusCode()).isEqualTo(403);
        assertThat(noRole.get("/printing/letters").statusCode()).isEqualTo(403);

        // Bus driver lacks both district.backups_manage and printing.mail_merge -> 403
        Browser driver = signedIn("driver@d3.test");
        assertThat(driver.get("/district/operations/backups").statusCode()).isEqualTo(403);
        assertThat(driver.get("/printing/badges").statusCode()).isEqualTo(403);

        // Registrar has printing.mail_merge (200 on Print Studio) but NOT district.backups_manage (403 on Backups)
        Browser registrar = signedIn("registrar@d3.test");
        assertThat(registrar.get("/district/operations/backups").statusCode()).isEqualTo(403);
        assertThat(registrar.get("/district/operations/backups/script.ps1").statusCode()).isEqualTo(403);
        HttpResponse<String> registrarBadges = registrar.get("/printing/badges");
        assertThat(registrarBadges.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(registrarBadges);

        // Missing CSRF token rejected with 403 on all POST mutations & PDF downloads
        Browser admin = signedIn("admin@d3.test");
        assertThat(admin.post("/district/operations/backups/policy", Map.of("retentionDays", "30")).statusCode())
                .isEqualTo(403);
        assertThat(admin.post("/district/operations/backups/run", Map.of("runKind", "dr_rehearsal")).statusCode())
                .isEqualTo(403);
        assertThat(admin.postBytes("/printing/badges/pdf", Map.of("layoutMode", "SHEET_8UP")).statusCode())
                .isEqualTo(403);
        assertThat(admin.postBytes("/printing/labels/pdf", Map.of("labelFormat", "AVERY_5160")).statusCode())
                .isEqualTo(403);
        assertThat(admin.postBytes("/printing/letters/pdf", Map.of("templateId", "1")).statusCode())
                .isEqualTo(403);
        assertThat(admin.post("/printing/letters/templates", Map.of("templateKey", "no-csrf")).statusCode())
                .isEqualTo(403);
    }

    @Test
    @Order(3)
    void backupDrDashboardPolicySaveRehearsalAndScriptDownloadWorkEndToEnd() throws Exception {
        Browser admin = signedIn("admin@d3.test");

        // 1. Initial GET dashboard
        HttpResponse<String> page = admin.get("/district/operations/backups");
        assertThat(page.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(page);
        assertRenderedHtmlHygiene("/district/operations/backups", page.body());
        assertThat(page.body())
                .contains("Overall DR Health")
                .contains("Database Size &amp; Edition")
                .contains("Last Backup")
                .contains("Last DR Rehearsal")
                .contains("Immediate Operations")
                .contains("Run DR Rehearsal")
                .contains("Verify DB Integrity")
                .contains("Run Full Backup")
                .contains("Download PowerShell Script (.ps1)")
                .contains("Backup Policy &amp; Schedule")
                .contains("Backup &amp; DR Rehearsal History")
                .contains("data-no-boost");

        String csrf = extractCsrf(page.body());

        // 2. Update Backup Policy via POST -> 303 redirect with toast
        Map<String, String> policyForm = new LinkedHashMap<>();
        policyForm.put("_csrf", csrf);
        policyForm.put("enabled", "true");
        policyForm.put("backupDirectory", "C:\\ProgramData\\HydrogenSIS\\backups-d3");
        policyForm.put("scheduleCron", "30 3 * * *");
        policyForm.put("retentionDays", "45");
        policyForm.put("rehearsalCadenceDays", "14");
        policyForm.put("verifyChecksum", "true");
        policyForm.put("compressBackup", "true");
        policyForm.put("encryptionCertificate", "HydrogenBackupCert");
        policyForm.put("requireEncryption", "true");
        policyForm.put("offsiteTargetUri", "s3://district-backups/hydrogen-d3");
        policyForm.put("offsiteImmutableLock", "true");
        policyForm.put("rpoTargetMinutes", "720");
        policyForm.put("rtoTargetMinutes", "120");
        HttpResponse<String> policyResp = admin.post("/district/operations/backups/policy", policyForm);
        assertThat(policyResp.statusCode()).isEqualTo(303);
        String policyLoc = policyResp.headers().firstValue("Location").orElse("");
        assertThat(policyLoc).isEqualTo("/district/operations/backups?notice=policy_saved");

        HttpResponse<String> afterPolicy = admin.get(policyLoc);
        assertThat(afterPolicy.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(afterPolicy);
        assertRenderedHtmlHygiene(policyLoc, afterPolicy.body());
        assertThat(afterPolicy.body())
                .contains("role=\"status\"")
                .contains("Backup policy and DR rehearsal schedule saved.")
                .contains("30 3 * * *")
                .contains("45")
                .contains("HydrogenBackupCert")
                .contains("s3://district-backups/hydrogen-d3")
                .contains("720")
                .contains("120");

        // 3. Trigger DR Rehearsal via POST -> 303 redirect with status & duration toast
        HttpResponse<String> rehearsalResp = admin.post("/district/operations/backups/run", Map.of(
                "_csrf", extractCsrf(afterPolicy.body()),
                "runKind", "dr_rehearsal",
                "dryRun", "false"));
        assertThat(rehearsalResp.statusCode()).isEqualTo(303);
        String rehearsalLoc = rehearsalResp.headers().firstValue("Location").orElse("");
        assertThat(rehearsalLoc)
                .startsWith("/district/operations/backups?notice=run_completed")
                .contains("runKind=dr_rehearsal")
                .contains("durationMs=");

        HttpResponse<String> afterRehearsal = admin.get(rehearsalLoc);
        assertThat(afterRehearsal.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(afterRehearsal);
        assertRenderedHtmlHygiene(rehearsalLoc, afterRehearsal.body());
        assertThat(afterRehearsal.body())
                .contains("role=\"status\"")
                .contains("DR Rehearsal finished")
                .contains("data-no-row-select");

        Long runCount = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.district_backup_runs WHERE run_kind = N'dr_rehearsal'")
                .query(Long.class)
                .single();
        assertThat(runCount).isGreaterThanOrEqualTo(1L);

        // 4. Download PowerShell backup script (.ps1)
        HttpResponse<String> scriptResp = admin.get("/district/operations/backups/script.ps1");
        assertThat(scriptResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(scriptResp);
        assertThat(scriptResp.headers().firstValue("Content-Type").orElse(""))
                .startsWith("text/plain");
        assertThat(scriptResp.headers().firstValue("Content-Disposition").orElse(""))
                .contains("attachment")
                .contains("hydrogen-sql-backup.ps1");
        assertThat(scriptResp.body())
                .contains("Encrypt=True")
                .contains("BACKUP DATABASE")
                .contains("ENCRYPTION (ALGORITHM = AES_256")
                .contains("HydrogenBackupCert")
                .contains("s3://district-backups/hydrogen-d3")
                .contains("RESTORE VERIFYONLY")
                .contains("RetentionDays")
                .contains("45");
    }

    @Test
    @Order(4)
    void printStudioBadgesLabelsLettersAndTemplatesWorkEndToEnd() throws Exception {
        Browser admin = signedIn("admin@d3.test");

        // 1. Photo ID Badges GET + PDF POST
        HttpResponse<String> badgesPage = admin.get("/printing/badges");
        assertThat(badgesPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(badgesPage);
        assertRenderedHtmlHygiene("/printing/badges", badgesPage.body());
        assertThat(badgesPage.body())
                .contains("Matched Students")
                .contains("Students With Portraits")
                .contains("Initials Fallback")
                .contains("Photo ID Badges")
                .contains("Mailing Labels")
                .contains("Mail-Merge Letters")
                .contains("data-no-boost")
                .contains("data-no-row-select")
                .contains("data-pii-blur")
                .contains("Maya Alvarez")
                .contains("PS-1001");

        String badgesCsrf = extractCsrf(badgesPage.body());
        HttpResponse<byte[]> badgesPdf = admin.postBytes("/printing/badges/pdf", Map.of(
                "_csrf", badgesCsrf,
                "schoolId", Long.toString(schoolId),
                "layoutMode", "SHEET_8UP",
                "includeBarcode", "true",
                "schoolYearLabel", "2026-27"));
        assertPdfResponse(badgesPdf, "student-photo-id-badges.pdf");

        HttpResponse<byte[]> singleCr80Pdf = admin.postBytes("/printing/badges/pdf", Map.of(
                "_csrf", badgesCsrf,
                "layoutMode", "SINGLE_CR80",
                "includeBarcode", "false",
                "schoolYearLabel", "2026-27"));
        assertPdfResponse(singleCr80Pdf, "student-photo-id-badges.pdf");

        // 2. Avery Mailing Labels GET + PDF POST
        HttpResponse<String> labelsPage = admin.get("/printing/labels");
        assertThat(labelsPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(labelsPage);
        assertRenderedHtmlHygiene("/printing/labels", labelsPage.body());
        assertThat(labelsPage.body())
                .contains("Matched Students")
                .contains("With Household Address")
                .contains("Missing Address")
                .contains("412 Oak Ridge Ln")
                .contains("data-no-boost")
                .contains("data-no-row-select")
                .contains("data-pii-blur");

        String labelsCsrf = extractCsrf(labelsPage.body());
        HttpResponse<byte[]> avery5160Pdf = admin.postBytes("/printing/labels/pdf", Map.of(
                "_csrf", labelsCsrf,
                "labelFormat", "AVERY_5160",
                "labelMode", "HOUSEHOLD_MAILING"));
        assertPdfResponse(avery5160Pdf, "mailing-labels.pdf");

        HttpResponse<byte[]> avery5163Pdf = admin.postBytes("/printing/labels/pdf", Map.of(
                "_csrf", labelsCsrf,
                "labelFormat", "AVERY_5163",
                "labelMode", "STUDENT_FOLDER"));
        assertPdfResponse(avery5163Pdf, "mailing-labels.pdf");

        // 3. Mail-Merge Letters GET + Template Save POST + PDF POST + Template Delete POST
        HttpResponse<String> lettersPage = admin.get("/printing/letters");
        assertThat(lettersPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(lettersPage);
        assertRenderedHtmlHygiene("/printing/letters", lettersPage.body());
        assertThat(lettersPage.body())
                .contains("Matched Recipients")
                .contains("Saved Templates")
                .contains("With Household Address")
                .contains("{{student_name}}")
                .contains("{{guardian_name}}")
                .contains("{{school_name}}")
                .contains("{{grade_level}}")
                .contains("{{local_id}}")
                .contains("{{homeroom}}")
                .contains("{{date}}")
                .contains("Manage Saved Templates")
                .contains("data-no-boost")
                .contains("data-no-row-select")
                .contains("data-pii-blur");

        String lettersCsrf = extractCsrf(lettersPage.body());
        HttpResponse<String> saveTpl = admin.post("/printing/letters/templates", Map.of(
                "_csrf", lettersCsrf,
                "templateKey", "spring-conference-note",
                "name", "Spring Conference Invitation",
                "category", "academic",
                "subjectLine", "Spring Conferences for {{student_name}}",
                "bodyTemplate", "Dear {{guardian_name}},\n\nPlease join us at {{school_name}} for {{student_name}}'s spring conference.",
                "includeReturnAddress", "true"));
        assertThat(saveTpl.statusCode()).isEqualTo(303);
        String saveTplLoc = saveTpl.headers().firstValue("Location").orElse("");
        assertThat(saveTplLoc).startsWith("/printing/letters?templateId=").contains("notice=template_saved");

        HttpResponse<String> afterSaveTpl = admin.get(saveTplLoc);
        assertThat(afterSaveTpl.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(afterSaveTpl);
        assertRenderedHtmlHygiene(saveTplLoc, afterSaveTpl.body());
        assertThat(afterSaveTpl.body())
                .contains("role=\"status\"")
                .contains("Mail-merge letter template saved")
                .contains("Spring Conference Invitation");

        Long savedTemplateId = JdbcClient.create(ds)
                .sql("SELECT id FROM dbo.print_letter_templates WHERE template_key = N'spring-conference-note'")
                .query(Long.class)
                .single();
        assertThat(savedTemplateId).isPositive();

        HttpResponse<byte[]> lettersPdf = admin.postBytes("/printing/letters/pdf", Map.of(
                "_csrf", extractCsrf(afterSaveTpl.body()),
                "schoolId", Long.toString(schoolId),
                "templateId", Long.toString(savedTemplateId),
                "returnAddress", "Pinecrest Public Schools\n100 Maple Ave\nLansing, MI 48912",
                "signatureName", "Jordan Taylor",
                "signatureTitle", "Principal"));
        assertPdfResponse(lettersPdf, "mail-merge-letters.pdf");

        HttpResponse<String> delTpl = admin.post(
                "/printing/letters/templates/" + savedTemplateId + "/delete",
                Map.of("_csrf", extractCsrf(afterSaveTpl.body())));
        assertThat(delTpl.statusCode()).isEqualTo(303);
        assertThat(delTpl.headers().firstValue("Location"))
                .hasValue("/printing/letters?notice=template_deleted");

        Boolean stillActive = JdbcClient.create(ds)
                .sql("SELECT active FROM dbo.print_letter_templates WHERE id = ?")
                .param(savedTemplateId)
                .query(Boolean.class)
                .single();
        assertThat(stillActive).isFalse();
    }

    // ---- Assertions & HTTP Helpers ----------------------------------------------------------------------

    private static void assertPdfResponse(HttpResponse<byte[]> resp, String expectedFilename) {
        assertThat(resp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(resp);
        assertThat(resp.headers().firstValue("Content-Type"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("application/pdf"));
        assertThat(resp.headers().firstValue("Content-Disposition"))
                .hasValueSatisfying(v -> assertThat(v).contains("attachment").contains(expectedFilename));
        byte[] bytes = resp.body();
        assertThat(bytes).isNotNull().hasSizeGreaterThan(100);
        assertThat(new String(bytes, 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
    }

    private static void assertNoStoreHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().allValues("Vary")).anyMatch(v -> v.contains("Cookie"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertRenderedHtmlHygiene(String path, String html) {
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("zero inline style on " + path).isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("zero inline events on " + path).isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("zero inline script on " + path).isFalse();
        assertThat(TD_VISIBLE_INPUT.matcher(html).find()).as("zero visible inputs inside <td> on " + path).isFalse();
        assertThat(html.toLowerCase(Locale.ROOT))
                .doesNotContain("<svg")
                .doesNotContain(DISALLOWED_HEX_A)
                .doesNotContain(DISALLOWED_HEX_B)
                .doesNotContain(DISALLOWED_HUE_TOKEN);
        assertNoBannedWords(path, html);
    }

    private static void assertNoBannedWords(String where, String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("%s must not contain banned word '%s'", where, banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = CSRF_INPUT.matcher(html);
        assertThat(m.find()).as("CSRF hidden field present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signInPage = browser.get("/sign-in");
        assertThat(signInPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(signInPage.body());
        String key = email.toLowerCase(Locale.ROOT);
        OTP_CODES.remove(key);
        HttpResponse<String> sent = browser.post("/sign-in/email", Map.of("_csrf", csrf, "email", email));
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(key);
        assertThat(code).as("OTP code for %s", email).isNotBlank();
        HttpResponse<String> done = browser.post("/sign-in/email/verify", Map.of(
                "_csrf", extractCsrf(sent.body()),
                "email", email,
                "code", code));
        assertThat(done.statusCode()).isIn(302, 303);
        String loc = done.headers().firstValue("Location").orElse("");
        if (loc.endsWith("/sign-in/verify-2fa")) {
            HttpResponse<String> mfaPage = browser.get("/sign-in/verify-2fa");
            assertThat(mfaPage.statusCode()).isEqualTo(200);
            String mfaCsrf = extractCsrf(mfaPage.body());
            Matcher secretMatcher = TOTP_SECRET.matcher(mfaPage.body());
            if (secretMatcher.find()) {
                byte[] secret = Base32.decode(secretMatcher.group(1));
                HttpResponse<String> enrolled = browser.post("/sign-in/verify-2fa/enrol", Map.of(
                        "_csrf", mfaCsrf,
                        "code", TotpCodes.at(secret, Instant.now())));
                assertThat(enrolled.statusCode()).isEqualTo(200);
                Deque<String> codes = new ArrayDeque<>();
                Matcher recMatcher = RECOVERY_CODE.matcher(enrolled.body());
                while (recMatcher.find()) {
                    codes.addLast(recMatcher.group(1));
                }
                assertThat(codes).isNotEmpty();
                RECOVERY_CODES.put(key, codes);
            } else {
                Deque<String> codes = RECOVERY_CODES.get(key);
                assertThat(codes).as("Recovery codes for %s", email).isNotNull().isNotEmpty();
                String recoveryCode = codes.removeFirst();
                HttpResponse<String> verified2fa = browser.post("/sign-in/verify-2fa", Map.of(
                        "_csrf", mfaCsrf,
                        "code", recoveryCode));
                assertThat(verified2fa.statusCode()).isIn(302, 303);
            }
        }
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
                    .header("Accept", "text/html, text/plain, */*")
                    .GET();
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(encodeForm(form)));
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<byte[]> postBytes(String path, Map<String, String> form) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "application/pdf, */*")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(encodeForm(form)));
            applyCookies(req);
            HttpResponse<byte[]> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
            captureCookies(resp);
            return resp;
        }

        private String encodeForm(Map<String, String> form) {
            StringBuilder body = new StringBuilder();
            for (var e : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
            return body.toString();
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

    // ---- Database Seed Helpers --------------------------------------------------------------------------

    private static long seedUser(JdbcClient db, String email, String name, String roleKey, Long schoolId) {
        long uid = seedUserWithoutRole(db, email, name);
        long rid = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(uid, rid, new SqlParameterValue(Types.BIGINT, schoolId))
                .update();
        return uid;
    }

    private static long seedUserWithoutRole(JdbcClient db, String email, String name) {
        long uid = insert(db, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + name + "', N'active')");
        db.sql("INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (?, N'email_otp', ?)")
                .params(uid, email)
                .update();
        return uid;
    }

    private static long createStudent(
            JdbcClient db, long schoolId, long yearId, String sisId, String first, String last, String grade) {
        long sid = insert(db, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'" + grade + "', N'active')");
        db.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) "
                        + "VALUES (?, ?, ?, ?, 1, N'home', 1.00, '2026-08-24', N'active')")
                .params(sid, schoolId, yearId, grade)
                .update();
        return sid;
    }

    private static long insert(JdbcClient db, String sql) {
        return db.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        AppLockService.class,
        BackupDrService.class,
        BackupDrController.class,
        StudentScopeService.class,
        StudentPhotoService.class,
        PrintStudioService.class,
        PrintStudioController.class,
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
