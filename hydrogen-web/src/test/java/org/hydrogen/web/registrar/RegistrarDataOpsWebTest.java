package org.hydrogen.web.registrar;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.registrar.PspaPhotoImportService;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels;
import org.hydrogen.domain.registrar.ResidencyChangeService;
import org.hydrogen.domain.registrar.StudentMergeService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.domain.search.StudentPhotoService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalController;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.ShellNavigation;
import org.hydrogen.web.ui.shell.UiShellContext;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring Boot + Spring Security (CSRF + SQL Server Spring Session) + JTE + live SQL Server
 * tests for Wave B Track B4 Registrar Data Ops &amp; Parent Portal Address Requests:
 * <ul>
 *   <li>{@link AccessLogRouteSweep} (including {@code /registrar}), Shell Navigation, {@link UiShellContext},
 *       CSP/icon/copy hygiene;</li>
 *   <li>RBAC {@code 403}, CSRF enforcement, and strict {@code Cache-Control: private, no-store} headers;</li>
 *   <li>{@code GET /registrar/merge}, preview, and transactional {@code POST /registrar/merge/execute};</li>
 *   <li>{@code GET /registrar/photos} and multipart {@code POST /registrar/photos/import} (dry-run &amp; commit);</li>
 *   <li>Parent Portal {@code POST /portal/students/{id}/residency-request} and Registrar
 *       {@code GET /registrar/residency-requests} + approve/deny flows.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = RegistrarDataOpsWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class RegistrarDataOpsWebTest {

    private static final String HOST = "registrar-ops-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-registrar-ops-web-key!!".getBytes(StandardCharsets.UTF_8));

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
    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TD_VISIBLE_INPUT = Pattern.compile(
            "<td[^>]*>(?:(?!</td).)*(<select\\b|<textarea\\b|<input\\b(?![^>]*type\\s*=\\s*\"hidden\"))",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ICON_REF = Pattern.compile(
            "@template\\.layout\\.icon\\(\\s*name\\s*=\\s*\"([a-z0-9_]+)\"|data-icon=\"([a-z0-9_]+)\"");

    private static final ConcurrentHashMap<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static TenantDescriptor tenant;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long primaryStudentId;
    private static long siblingStudentId;
    private static long duplicatePrimaryId;
    private static long duplicateRetiredId;
    private static long householdId;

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
        dbName = SharedSqlServer.createDatabase("reg_ops_web");
        dbOpsName = SharedSqlServer.createDatabase("reg_ops_web_ops");
        tenant = new TenantDescriptor(
                "regops-a",
                "Alder Ridge Public Schools",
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
                "INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'regops-a', N'Alder Ridge Public Schools', N'82010')");
        schoolId = insert(db,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (" + districtId + ", N'Alder Ridge High School', N'04512')");
        long schoolYearId = insert(db,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        seedUser(db, "admin@regops.test", "Dana Admin", "district_admin", null);
        seedUser(db, "registrar@regops.test", "Riley Registrar", "registrar", schoolId);
        seedUser(db, "teacher@regops.test", "Morgan Teacher", "teacher", schoolId);
        long parentUserId = seedUserWithoutRole(db, "parent@regops.test", "Elena Hernandez");

        long guardianId = insert(db,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile) "
                        + "VALUES (" + parentUserId + ", N'Elena', N'Hernandez', N'parent@regops.test', N'734-555-0142')");

        primaryStudentId = createStudent(
                db, schoolId, schoolYearId, "REG-101", "9940282101", "Maya", "Hernandez", "11", LocalDate.of(2010, 3, 14));
        siblingStudentId = createStudent(
                db, schoolId, schoolYearId, "REG-102", "9940282102", "Mateo", "Hernandez", "09", LocalDate.of(2012, 7, 4));
        duplicatePrimaryId = createStudent(
                db, schoolId, schoolYearId, "REG-201", "9940282201", "Jordan", "Patel", "10", LocalDate.of(2011, 5, 19));
        duplicateRetiredId = createStudent(
                db, schoolId, schoolYearId, "REG-202", null, "Jordan", "Patel", "10", LocalDate.of(2011, 5, 19));

        householdId = insert(db,
                "INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                        + "VALUES (N'1040 Oak Hollow Rd', N'Ann Arbor', N'MI', N'48104')");
        db.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?), (?, ?)")
                .params(householdId, primaryStudentId, householdId, siblingStudentId)
                .update();
        db.sql("INSERT INTO dbo.household_members (household_id, guardian_id) VALUES (?, ?)")
                .params(householdId, guardianId)
                .update();
        db.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                        + "VALUES (?, ?, N'Mother', 1, 1), (?, ?, N'Mother', 1, 1)")
                .params(primaryStudentId, guardianId, siblingStudentId, guardianId)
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
    void routeSweepShellNavigationAndCspHygieneChecksPass() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(AccessLogRouteSweep.PROTECTED_PREFIXES).contains("/registrar");

        ShellNavigation.NavigationView baseline = ShellNavigation.baseline();
        ShellNavigation.NavArea enrollment = baseline.areas().stream()
                .filter(a -> "enrollment".equals(a.id()))
                .findFirst()
                .orElseThrow();
        assertThat(enrollment.features()).extracting(ShellNavigation.NavLink::href)
                .contains(
                        "/registrar/rollover",
                        "/registrar/records-requests",
                        "/registrar/residency-requests",
                        "/registrar/merge",
                        "/registrar/photos")
                .doesNotHaveDuplicates();

        ShellNavigation nav = new ShellNavigation();
        HomeReach teacherReach = new HomeReach(
                10L, false, Set.of(), false, Set.of(schoolId), ScopeFilter.NONE, Map.of(), Map.of(), Map.of());
        ShellNavigation.NavigationView teacherView = nav.forReach(teacherReach, false);
        assertThat(teacherView.allModules().stream().flatMap(m -> m.features().stream()).map(ShellNavigation.NavLink::href))
                .doesNotContain(
                        "/registrar/rollover",
                        "/registrar/records-requests",
                        "/registrar/residency-requests",
                        "/registrar/merge",
                        "/registrar/photos");

        PermissionScope all = new PermissionScope(true, Set.of());
        HomeReach registrarReach = new HomeReach(
                11L, false, Set.of(), false, Set.of(), ScopeFilter.NONE,
                Map.of(), Map.of(), Map.of(
                        RegistrarDataOpsModels.PERM_MERGE, all,
                        RegistrarDataOpsModels.PERM_RESIDENCY_REVIEW, all));
        ShellNavigation.NavigationView registrarView = nav.forReach(registrarReach, false);
        assertThat(registrarView.allModules().stream().flatMap(m -> m.features().stream()).map(ShellNavigation.NavLink::href))
                .contains("/registrar/merge", "/registrar/photos", "/registrar/residency-requests");
        assertThat(registrarView.activeAreaId("Registrar")).isEqualTo("enrollment");

        assertThat(UiShellContext.moduleHref("Registrar")).isEqualTo("/registrar/rollover");
        assertThat(UiShellContext.moduleHref("Merge Duplicates")).isEqualTo("/registrar/merge");
        assertThat(UiShellContext.moduleHref("Bulk Student Photos")).isEqualTo("/registrar/photos");
        assertThat(UiShellContext.moduleHref("Address Requests")).isEqualTo("/registrar/residency-requests");
        assertThat(UiShellContext.areaForPath("/registrar/merge")).isEqualTo("enrollment");
        assertThat(UiShellContext.areaForPath("/registrar/photos")).isEqualTo("enrollment");
        assertThat(UiShellContext.areaForPath("/registrar/residency-requests")).isEqualTo("enrollment");

        Path controllerPath = Path.of("src/main/java/org/hydrogen/web/registrar/RegistrarDataOpsController.java");
        assertNoBannedWords("RegistrarDataOpsController.java", Files.readString(controllerPath, StandardCharsets.UTF_8));

        String iconsCss = Files.readString(Path.of("src/main/resources/static/css/ui/icons.css"), StandardCharsets.UTF_8);
        for (String rel : List.of(
                "registrar/merge.jte",
                "registrar/photos.jte",
                "registrar/residency.jte",
                "portals/household.jte",
                "students/enrollments.jte")) {
            Path jtePath = Path.of("src/main/jte", rel);
            String jte = Files.readString(jtePath, StandardCharsets.UTF_8);
            assertThat(INLINE_STYLE_ATTR.matcher(jte).find()).as(rel + " zero inline style=").isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(jte).find()).as(rel + " zero inline on*=").isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(jte).find()).as(rel + " zero inline <script>").isFalse();
            assertThat(TD_VISIBLE_INPUT.matcher(jte).find()).as(rel + " zero visible inputs in <td>").isFalse();
            assertThat(jte.toLowerCase(Locale.ROOT)).as(rel + " zero <svg").doesNotContain("<svg");
            assertNoBannedWords(rel, jte);

            Matcher iconMatcher = ICON_REF.matcher(jte);
            while (iconMatcher.find()) {
                String iconName = iconMatcher.group(1) != null ? iconMatcher.group(1) : iconMatcher.group(2);
                assertThat(iconsCss)
                        .as("icon '%s' referenced in %s must exist in icons.css", iconName, rel)
                        .contains("[data-icon=\"" + iconName + "\"]");
            }
        }
    }

    @Test
    @Order(2)
    void rbacCsrfAndNoStoreHeadersAreEnforced() throws Exception {
        Browser anon = new Browser();
        assertThat(anon.get("/registrar/merge").statusCode()).isIn(302, 401);
        assertThat(anon.get("/registrar/photos").statusCode()).isIn(302, 401);
        assertThat(anon.get("/registrar/residency-requests").statusCode()).isIn(302, 401);

        Browser teacher = signedIn("teacher@regops.test");
        for (String route : List.of("/registrar/merge", "/registrar/photos", "/registrar/residency-requests")) {
            HttpResponse<String> denied = teacher.get(route);
            assertThat(denied.statusCode()).as(route).isEqualTo(403);
            assertNoStoreHeaders(denied);
        }

        Browser registrar = signedIn("registrar@regops.test");
        assertThat(registrar.post("/registrar/merge/execute", Map.of(
                "survivorStudentId", Long.toString(duplicatePrimaryId),
                "retiredStudentId", Long.toString(duplicateRetiredId))).statusCode()).isEqualTo(403);
        assertThat(registrar.post("/registrar/residency-requests/1/approve", Map.of()).statusCode()).isEqualTo(403);
        assertThat(registrar.post("/registrar/residency-requests/1/deny", Map.of("reviewNote", "x")).statusCode())
                .isEqualTo(403);

        Browser parent = signedIn("parent@regops.test");
        assertThat(parent.post("/portal/students/" + primaryStudentId + "/residency-request", Map.of(
                "streetLine1", "123 Main St",
                "city", "Ann Arbor",
                "stateCode", "MI",
                "postalCode", "48104")).statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void duplicateMergeDashboardPreviewAndExecuteSucceedsTransactionally() throws Exception {
        Browser registrar = signedIn("registrar@regops.test");

        HttpResponse<String> dashboard = registrar.get("/registrar/merge");
        assertThat(dashboard.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(dashboard);
        assertRenderedHtmlHygiene(dashboard.body());
        assertThat(dashboard.body())
                .contains("Duplicate Student Merge")
                .contains("Suggested Possible Duplicates")
                .contains("Patel, Jordan")
                .contains("data-student-picker")
                .contains("data-pii-blur");

        HttpResponse<String> preview = registrar.get(
                "/registrar/merge?survivorId=" + duplicatePrimaryId + "&retiredId=" + duplicateRetiredId);
        assertThat(preview.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(preview);
        assertRenderedHtmlHygiene(preview.body());
        assertThat(preview.body())
                .contains("Preview &amp; Confirm Transactional Merge")
                .contains("Confirm &amp; Execute Merge")
                .contains("REG-201")
                .contains("REG-202");

        String csrf = extractCsrf(preview.body());
        HttpResponse<String> executed = registrar.post("/registrar/merge/execute", Map.of(
                "_csrf", csrf,
                "survivorStudentId", Long.toString(duplicatePrimaryId),
                "retiredStudentId", Long.toString(duplicateRetiredId),
                "reason", "Verified duplicate pre-enrollment profile"));
        assertThat(executed.statusCode()).isEqualTo(303);
        String location = executed.headers().firstValue("Location").orElse("");
        assertThat(location).startsWith("/registrar/merge?notice=");

        JdbcClient db = JdbcClient.create(ds);
        Long mergedInto = db.sql("SELECT merged_into_student_id FROM dbo.students WHERE id = ?")
                .param(duplicateRetiredId)
                .query(Long.class)
                .single();
        assertThat(mergedInto).isEqualTo(duplicatePrimaryId);

        Integer logCount = db.sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_merge_log
                        WHERE survivor_student_id = ? AND retired_student_id = ?
                        """)
                .params(duplicatePrimaryId, duplicateRetiredId)
                .query(Integer.class)
                .single();
        assertThat(logCount).isEqualTo(1);

        HttpResponse<String> afterMerge = registrar.get(location);
        assertThat(afterMerge.statusCode()).isEqualTo(200);
        assertThat(afterMerge.body()).contains("Merge Audit History").contains("REG-202");
    }

    @Test
    @Order(4)
    void pspaBulkPhotoImportDryRunAndLiveCommit() throws Exception {
        Browser registrar = signedIn("registrar@regops.test");

        HttpResponse<String> photosPage = registrar.get("/registrar/photos");
        assertThat(photosPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(photosPage);
        assertRenderedHtmlHygiene(photosPage.body());
        assertThat(photosPage.body())
                .contains("enctype=\"multipart/form-data\"")
                .contains("data-no-boost")
                .contains("Preview Match (Dry Run)")
                .contains("Import &amp; Update Portraits");

        byte[] pspaZip = buildSamplePspaZip("REG-101", "Hernandez", "Maya");
        String csrf = extractCsrf(photosPage.body());

        // 1. Dry-run preview must match without writing to dbo.student_photos
        HttpResponse<String> dryRunResp = registrar.postMultipart(
                "/registrar/photos/import",
                Map.of("_csrf", csrf, "dryRun", "true"),
                "file",
                "lifetouch-fall-2026.zip",
                "application/zip",
                pspaZip);
        assertThat(dryRunResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(dryRunResp);
        assertRenderedHtmlHygiene(dryRunResp.body());
        assertThat(dryRunResp.body())
                .contains("Live Match Preview (Dry Run)")
                .contains("lifetouch-fall-2026.zip")
                .contains("REG-101.jpg")
                .contains("UNKNOWN-999.jpg");

        JdbcClient db = JdbcClient.create(ds);
        Integer photosAfterDryRun = db.sql("SELECT COUNT(*) FROM dbo.student_photos WHERE student_id = ? AND is_current = 1")
                .param(primaryStudentId)
                .query(Integer.class)
                .single();
        assertThat(photosAfterDryRun).isZero();

        // 2. Live commit imports matched portrait and logs committed batch
        HttpResponse<String> commitResp = registrar.postMultipart(
                "/registrar/photos/import",
                Map.of("_csrf", extractCsrf(dryRunResp.body()), "dryRun", "false"),
                "file",
                "lifetouch-fall-2026.zip",
                "application/zip",
                pspaZip);
        assertThat(commitResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(commitResp);
        assertRenderedHtmlHygiene(commitResp.body());
        assertThat(commitResp.body())
                .contains("Photo Import Results")
                .contains("Imported 1 student portraits");

        Integer photosAfterCommit = db.sql("SELECT COUNT(*) FROM dbo.student_photos WHERE student_id = ? AND is_current = 1")
                .param(primaryStudentId)
                .query(Integer.class)
                .single();
        assertThat(photosAfterCommit).isEqualTo(1);

        Integer committedBatches = db.sql("SELECT COUNT(*) FROM dbo.pspa_photo_import_batches WHERE status = N'committed'")
                .query(Integer.class)
                .single();
        assertThat(committedBatches).isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(5)
    void parentPortalResidencySubmissionAndRegistrarApproveDenyQueue() throws Exception {
        // 1. Parent opens Household tab and submits 2 address change requests (one to approve, one to deny)
        Browser parent = signedIn("parent@regops.test");
        HttpResponse<String> hhPage = parent.get("/portal/students/" + primaryStudentId + "/household");
        assertThat(hhPage.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(hhPage.body());
        assertThat(hhPage.body())
                .contains("Home Address &amp; Residency Update")
                .contains("/portal/students/" + primaryStudentId + "/residency-request");

        HttpResponse<String> submit1 = parent.post(
                "/portal/students/" + primaryStudentId + "/residency-request",
                Map.of(
                        "_csrf", extractCsrf(hhPage.body()),
                        "streetLine1", "950 Birchwood Ave",
                        "streetLine2", "Apt 3A",
                        "city", "Ann Arbor",
                        "stateCode", "MI",
                        "postalCode", "48105",
                        "effectiveDate", "2026-11-01",
                        "note", "Moved into new residence"));
        assertThat(submit1.statusCode()).isEqualTo(303);
        assertThat(submit1.headers().firstValue("Location"))
                .hasValue("/portal/students/" + primaryStudentId
                        + "/household?notice=Address+change+request+submitted+for+registrar+review.");

        HttpResponse<String> hhAfterSubmit = parent.get(submit1.headers().firstValue("Location").orElseThrow());
        assertThat(hhAfterSubmit.statusCode()).isEqualTo(200);
        assertThat(hhAfterSubmit.body()).contains("950 Birchwood Ave").contains("Pending Review");

        HttpResponse<String> sibPage = parent.get("/portal/students/" + siblingStudentId + "/household");
        assertThat(sibPage.statusCode()).isEqualTo(200);
        HttpResponse<String> submit2 = parent.post(
                "/portal/students/" + siblingStudentId + "/residency-request",
                Map.of(
                        "_csrf", extractCsrf(sibPage.body()),
                        "streetLine1", "999 Out Of Boundary Rd",
                        "city", "Ypsilanti",
                        "stateCode", "MI",
                        "postalCode", "48197",
                        "effectiveDate", "2026-11-15"));
        assertThat(submit2.statusCode()).isEqualTo(303);

        JdbcClient db = JdbcClient.create(ds);
        long approveRequestId = db.sql("""
                        SELECT TOP (1) id
                        FROM dbo.residency_change_requests
                        WHERE student_id = ?
                        ORDER BY id DESC
                        """)
                .param(primaryStudentId)
                .query(Long.class)
                .single();
        long denyRequestId = db.sql("""
                        SELECT TOP (1) id
                        FROM dbo.residency_change_requests
                        WHERE student_id = ?
                        ORDER BY id DESC
                        """)
                .param(siblingStudentId)
                .query(Long.class)
                .single();

        // 2. Registrar views queue, approves first request with sibling propagation & transportation flag, denies second
        Browser registrar = signedIn("registrar@regops.test");
        HttpResponse<String> queue = registrar.get("/registrar/residency-requests");
        assertThat(queue.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(queue);
        assertRenderedHtmlHygiene(queue.body());
        assertThat(queue.body())
                .contains("950 Birchwood Ave")
                .contains("999 Out Of Boundary Rd")
                .contains("Apply to all household siblings")
                .contains("Flag Transportation for routing review")
                .contains("Approve &amp; Update Household")
                .contains("Deny Request")
                .contains("data-no-row-select")
                .contains("data-pii-blur");

        HttpResponse<String> approved = registrar.post(
                "/registrar/residency-requests/" + approveRequestId + "/approve",
                Map.of(
                        "_csrf", extractCsrf(queue.body()),
                        "applyToSiblings", "true",
                        "notifyTransportation", "true",
                        "reviewNote", "Utility bill verified at registrar desk"));
        assertThat(approved.statusCode()).isEqualTo(303);
        assertThat(approved.headers().firstValue("Location").orElse("")).startsWith("/registrar/residency-requests?notice=");

        String updatedStreet = db.sql("SELECT street_line_1 FROM dbo.households WHERE id = ?")
                .param(householdId)
                .query(String.class)
                .single();
        assertThat(updatedStreet).isEqualTo("950 Birchwood Ave");

        String req1Status = db.sql("SELECT status FROM dbo.residency_change_requests WHERE id = ?")
                .param(approveRequestId)
                .query(String.class)
                .single();
        assertThat(req1Status).isEqualTo("approved");

        HttpResponse<String> queueAfterApprove = registrar.get("/registrar/residency-requests");
        assertThat(queueAfterApprove.statusCode()).isEqualTo(200);
        HttpResponse<String> denied = registrar.post(
                "/registrar/residency-requests/" + denyRequestId + "/deny",
                Map.of(
                        "_csrf", extractCsrf(queueAfterApprove.body()),
                        "reviewNote", "Address outside district boundary"));
        assertThat(denied.statusCode()).isEqualTo(303);

        String req2Status = db.sql("SELECT status FROM dbo.residency_change_requests WHERE id = ?")
                .param(denyRequestId)
                .query(String.class)
                .single();
        assertThat(req2Status).isEqualTo("denied");

        // 3. Parent sees approved status and registrar verification note on Household tab
        HttpResponse<String> hhFinal = parent.get("/portal/students/" + primaryStudentId + "/household");
        assertThat(hhFinal.statusCode()).isEqualTo(200);
        assertThat(hhFinal.body())
                .contains("Approved")
                .contains("Utility bill verified at registrar desk");
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private static byte[] buildSamplePspaZip(String matchedSisId, String lastName, String firstName) throws IOException {
        byte[] jpeg = createTinyJpeg();
        String manifest = "Folder\tFileName\tGrade\tLastName\tFirstName\tStudentID\n"
                + "IMAGES\t" + matchedSisId + ".jpg\t11\t" + lastName + "\t" + firstName + "\t" + matchedSisId + "\n"
                + "IMAGES\tUNKNOWN-999.jpg\t10\tUnknown\tStudent\tUNKNOWN-999\n";
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry("index.txt"));
            zos.write(manifest.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("IMAGES/" + matchedSisId + ".jpg"));
            zos.write(jpeg);
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("IMAGES/UNKNOWN-999.jpg"));
            zos.write(jpeg);
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static byte[] createTinyJpeg() throws IOException {
        BufferedImage img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(45, 95, 165));
        g.fillRect(0, 0, 8, 8);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", out);
        return out.toByteArray();
    }

    private static void assertNoStoreHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().allValues("Vary")).anyMatch(v -> v.contains("Cookie"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertRenderedHtmlHygiene(String html) {
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("rendered HTML zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("rendered HTML zero inline on*=").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("rendered HTML zero inline <script>").isFalse();
        assertThat(TD_VISIBLE_INPUT.matcher(html).find()).as("rendered HTML zero visible inputs in <td>").isFalse();
        assertNoBannedWords("rendered HTML", html);
    }

    private static void assertNoBannedWords(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("%s must not contain banned word '%s'", where, banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden field present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private static long seedUser(JdbcClient db, String email, String name, String roleKey, Long schoolId) {
        long uid = seedUserWithoutRole(db, email, name);
        long rid = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(uid, rid)
                    .update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(uid, rid, schoolId)
                    .update();
        }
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
            JdbcClient db,
            long schoolId,
            long yearId,
            String sisId,
            String uic,
            String first,
            String last,
            String grade,
            LocalDate dob) {
        String uicExpr = uic == null ? "NULL" : "N'" + uic + "'";
        long sid = insert(db,
                "INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name, grade_level, birth_date, status) "
                        + "VALUES (" + schoolId + ", N'" + sisId + "', " + uicExpr + ", N'" + first + "', N'"
                        + last + "', N'" + grade + "', '" + dob + "', N'active')");
        db.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) "
                        + "VALUES (?, ?, ?, ?, 1, N'home', 1.00, '2026-08-25', N'active')")
                .params(sid, schoolId, yearId, grade)
                .update();
        return sid;
    }

    private static long insert(JdbcClient db, String sql) {
        return db.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signInPage = browser.get("/sign-in");
        assertThat(signInPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(signInPage.body());
        OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> sent = browser.post("/sign-in/email", Map.of("_csrf", csrf, "email", email));
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP code for %s", email).isNotBlank();
        HttpResponse<String> done = browser.post("/sign-in/email/verify", Map.of(
                "_csrf", extractCsrf(sent.body()),
                "email", email,
                "code", code));
        assertThat(done.statusCode()).isIn(302, 303);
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
                String fileField,
                String fileName,
                String contentType,
                byte[] fileBytes)
                throws Exception {
            String boundary = "----HydrogenBoundary" + UUID.randomUUID().toString().replace("-", "");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            for (var entry : fields.entrySet()) {
                body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
                body.write(("Content-Disposition: form-data; name=\"" + entry.getKey() + "\"\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                body.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                body.write("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(("Content-Disposition: form-data; name=\"" + fileField + "\"; filename=\"" + fileName + "\"\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            body.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(fileBytes);
            body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()));
            if (fields.containsKey("_csrf")) {
                req.header("X-CSRF-TOKEN", fields.get("_csrf"));
            }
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
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        PortalsDomainConfig.class,
        PortalChromeLoader.class,
        PortalController.class,
        StudentMergeService.class,
        StudentPhotoService.class,
        PspaPhotoImportService.class,
        ResidencyChangeService.class,
        RegistrarDataOpsController.class,
        AppLockService.class,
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
