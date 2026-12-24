package org.hydrogen.web.ui.shell;

import static org.assertj.core.api.Assertions.assertThat;

import gg.jte.Content;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.StaticResourceCachingConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Controller;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * End-to-end verification of the Wave 10 Pluggable UI Shell Engine &amp; Administrative Suite ({@code orbit}) default
 * shell against a real SQL Server 2022 database migrated through {@code V037__ui_shell_preferences.sql}, with Spring
 * Security, CSRF, and real compiled JTE templates.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = UiShellArchitectureTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class UiShellArchitectureTest {

    private static final String HOST = "shell-a.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint",
            "Office", "Windows");
    private static final Pattern HEX_COLOR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");
    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG = Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final int SQL_PERMISSION_DENIED = 229;

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static TenantPoolManager testPools;

    @Value("${local.server.port}")
    int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("ui_shell_a");
        dbOps = SharedSqlServer.createDatabase("ui_shell_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        execute(db, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'shell-a', N'Shell Test District');
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Alder Ridge High');
                INSERT INTO dbo.users (email, display_name) VALUES
                    (N'admin@shell.test', N'Dana Admin'),
                    (N'teacher@shell.test', N'Terry Teacher');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, NULL FROM dbo.users u, dbo.roles r
                    WHERE u.email = N'admin@shell.test' AND r.role_key = N'district_admin';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, s.id FROM dbo.users u, dbo.roles r, dbo.schools s
                    WHERE u.email = N'teacher@shell.test' AND r.role_key = N'teacher' AND s.name = N'Alder Ridge High';
                UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1;
                """);
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void orbitRendersByDefaultOnByteOneAndHydrogenCookieSwitchesShell() throws Exception {
        Browser admin = signedIn("admin@shell.test");

        HttpResponse<String> defaultPage = admin.get("/test-shell/normal");
        assertThat(defaultPage.statusCode()).isEqualTo(200);
        assertThat(defaultPage.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        String html = defaultPage.body();
        assertThat(html).startsWith("<!DOCTYPE html>");
        assertThat(bodyOpeningTag(html)).contains("skin--orbit").contains("data-ui-shell=\"orbit\"");
        assertThat(html.indexOf("skin--orbit")).isLessThan(html.indexOf("<script"));
        assertThat(html)
                .containsPattern("href=\"(/assets/[0-9a-f]{12})?/css/b3c\\.css\"")
                .containsPattern("href=\"(/assets/[0-9a-f]{12})?/css/skins/orbit\\.css\"")
                .containsPattern("src=\"(/assets/[0-9a-f]{12})?/js/hydrogen_shell\\.js\"")
                .containsPattern("src=\"(/assets/[0-9a-f]{12})?/js/skins/orbit\\.js\"")
                .contains("id=\"orbit-megamenu\"")
                .contains("id=\"orbit-favorites-popover\"")
                .contains("orbit-sq--menu")
                .contains("data-tooltip=\"Menu (Alt+M)\"")
                .contains("data-tooltip=\"Favorites\"")
                .contains("Administrative Portal")
                .doesNotContain("id=\"orbit-workspaces-popover\"")
                .doesNotContain("orbit-sq--workspaces")
                .doesNotContain("data-tooltip=\"Switch Portal\"")
                .doesNotContain("orbit-home-link")
                .doesNotContain("Administrative Access")
                .doesNotContain("orbit-deck3")
                .doesNotContain("data-orbit-tabstrip");
        assertThat(Pattern.compile("<header[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);

        // Static skin assets are served cleanly from same origin.
        assertThat(admin.get("/css/skins/orbit.css").statusCode()).isEqualTo(200);
        assertThat(admin.get("/css/skins/hydrogen.css").statusCode()).isEqualTo(200);
        assertThat(admin.get("/css/skins/appearance.css").statusCode()).isEqualTo(200);
        assertThat(admin.get("/js/skins/orbit.js").statusCode()).isEqualTo(200);

        // POST /ui/skin requires CSRF.
        assertThat(admin.post("/ui/skin", Map.of("shell", "hydrogen", "next", "/test-shell/normal")).statusCode())
                .isEqualTo(403);

        // POST /ui/skin with CSRF switches shell via cookie and redirects 303 to local next.
        String csrf = extractCsrf(html);
        HttpResponse<String> switched = admin.post("/ui/skin", Map.of(
                "_csrf", csrf,
                "shell", "hydrogen",
                "next", "/test-shell/normal"));
        assertThat(switched.statusCode()).isEqualTo(303);
        assertThat(switched.headers().firstValue("Location")).hasValue("/test-shell/normal");
        assertThat(switched.headers().allValues("Set-Cookie")).anyMatch(c -> c.startsWith("hydrogen_ui_shell=hydrogen;"));

        HttpResponse<String> classicPage = admin.get("/test-shell/normal");
        assertThat(classicPage.statusCode()).isEqualTo(200);
        String classicHtml = classicPage.body();
        assertThat(bodyOpeningTag(classicHtml)).contains("skin--hydrogen").contains("data-ui-shell=\"hydrogen\"");
        assertThat(classicHtml)
                .containsPattern("href=\"(/assets/[0-9a-f]{12})?/css/skins/hydrogen\\.css\"")
                .doesNotContain("id=\"orbit-megamenu\"")
                .doesNotContain("/js/skins/orbit.js");

        // Safe redirect validation rejects external/protocol-relative/backslash targets.
        for (String badNext : List.of("https://evil.example/x", "//evil.example/x", "/\\evil.example", "javascript:alert(1)")) {
            HttpResponse<String> safe = admin.post("/ui/skin", Map.of("_csrf", csrf, "shell", "orbit", "next", badNext));
            assertThat(safe.statusCode()).as(badNext).isEqualTo(303);
            assertThat(safe.headers().firstValue("Location")).as(badNext).hasValue("/home");
        }
    }

    @Test
    void districtPolicyLockEnforcesDistrictShellOverUserCookieAndRestrictsNonAdmins() throws Exception {
        Browser teacher = signedIn("teacher@shell.test");
        String teacherCsrf = extractCsrf(teacher.get("/ui/appearance").body());
        HttpResponse<String> forbidden = teacher.post("/ui/appearance/district", Map.of(
                "_csrf", teacherCsrf,
                "shellId", "hydrogen",
                "allowUserOverride", "false"));
        assertThat(forbidden.statusCode()).isEqualTo(403);

        Browser admin = signedIn("admin@shell.test");
        HttpResponse<String> appearance = admin.get("/ui/appearance");
        assertThat(appearance.statusCode()).isEqualTo(200);
        assertThat(appearance.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(appearance.headers().allValues("Vary")).anyMatch(v -> v.contains("Cookie"));
        assertThat(appearance.body())
                .contains("Administrative Suite")
                .contains("Classic")
                .doesNotContain("Hydrogen Classic")
                .contains("District default layout");

        String adminCsrf = extractCsrf(appearance.body());
        try {
            // Lock district to Hydrogen Classic with user overrides disabled.
            HttpResponse<String> locked = admin.post("/ui/appearance/district", Map.of(
                    "_csrf", adminCsrf,
                    "shellId", "hydrogen",
                    "allowUserOverride", "false"));
            assertThat(locked.statusCode()).isEqualTo(303);
            assertThat(locked.headers().firstValue("Location")).hasValue("/ui/appearance?notice=district_saved");

            // Even if a user sends hydrogen_ui_shell=orbit cookie, the locked district shell wins!
            teacher.setCookie("hydrogen_ui_shell", "orbit");
            String forcedHtml = teacher.get("/test-shell/normal").body();
            assertThat(bodyOpeningTag(forcedHtml)).contains("skin--hydrogen").contains("data-ui-shell=\"hydrogen\"");
            assertThat(forcedHtml).doesNotContain("id=\"orbit-megamenu\"");

            // Audit trigger recorded the district_ui_settings change with actor_user_id.
            long auditRows = count(db, "SELECT COUNT(*) FROM dbo.record_changes "
                    + "WHERE table_name = N'district_ui_settings' AND column_name = N'allow_user_override' AND actor_user_id IS NOT NULL");
            assertThat(auditRows).isGreaterThan(0);
        } finally {
            admin.post("/ui/appearance/district", Map.of(
                    "_csrf", adminCsrf,
                    "shellId", "orbit",
                    "allowUserOverride", "true"));
        }
    }

    @Test
    void favoritesTogglePinsAndUnpinsWithCsrfAndSafeHrefValidation() throws Exception {
        Browser admin = signedIn("admin@shell.test");
        String html = admin.get("/test-shell/normal").body();
        String csrf = extractCsrf(html);

        // Missing CSRF is rejected.
        assertThat(admin.post("/ui/favorites/toggle", Map.of(
                "href", "/students", "label", "Students", "area", "Enrollment", "next", "/test-shell/normal")).statusCode())
                .isEqualTo(403);

        // Pin favorite.
        HttpResponse<String> pinned = admin.post("/ui/favorites/toggle", Map.of(
                "_csrf", csrf,
                "href", "/students",
                "label", "Students Directory",
                "area", "Enrollment",
                "next", "/test-shell/normal"));
        assertThat(pinned.statusCode()).isEqualTo(303);
        assertThat(pinned.headers().firstValue("Location")).hasValue("/test-shell/normal");

        String afterPin = admin.get("/test-shell/normal").body();
        String favPopover = sliceBetween(afterPin, "id=\"orbit-favorites-popover\"", "</header>");
        assertThat(favPopover).contains("Students Directory").contains("href=\"/students\"");
        assertThat(count(db, "SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'user_favorites' AND operation = 'INSERT'"))
                .isGreaterThan(0);

        // Unpin favorite.
        HttpResponse<String> unpinned = admin.post("/ui/favorites/toggle", Map.of(
                "_csrf", csrf,
                "href", "/students",
                "label", "Students Directory",
                "area", "Enrollment",
                "next", "/test-shell/normal"));
        assertThat(unpinned.statusCode()).isEqualTo(303);
        String afterUnpin = admin.get("/test-shell/normal").body();
        String favPopoverEmpty = sliceBetween(afterUnpin, "id=\"orbit-favorites-popover\"", "</header>");
        assertThat(favPopoverEmpty).contains("Click the star beside any screen title to pin it here.");

        // Non-local href is never stored in dbo.user_favorites.
        long beforeBad = count(db, "SELECT COUNT(*) FROM dbo.user_favorites");
        HttpResponse<String> rejectedHref = admin.post("/ui/favorites/toggle", Map.of(
                "_csrf", csrf,
                "href", "https://evil.example/steal",
                "label", "Evil",
                "next", "//evil.example/redirect"));
        assertThat(rejectedHref.statusCode()).isEqualTo(303);
        assertThat(rejectedHref.headers().firstValue("Location")).hasValue("/home");
        assertThat(count(db, "SELECT COUNT(*) FROM dbo.user_favorites")).isEqualTo(beforeBad);
    }

    @Test
    void focusModeOmitsDecksMegaMenuQuickJumpAndDockWhileKeepingPrivacyBlurAndSignOut() throws Exception {
        Browser admin = signedIn("admin@shell.test");
        HttpResponse<String> response = admin.get("/test-shell/focus");
        assertThat(response.statusCode()).isEqualTo(200);
        String html = response.body();

        assertThat(bodyOpeningTag(html)).contains("frame--focus").contains("skin--orbit");
        assertThat(html).contains("orbit-header--focus")
                .contains("data-privacy-blur-toggle")
                .contains("/account/settings")
                .contains("action=\"/sign-out\"");
        assertThat(html)
                .doesNotContain("orbit-deck2")
                .doesNotContain("orbit-deck3")
                .doesNotContain("id=\"orbit-megamenu\"")
                .doesNotContain("id=\"orbit-favorites-popover\"")
                .doesNotContain("id=\"orbit-workspaces-popover\"")
                .doesNotContain("b3c-quick-jump")
                .doesNotContain("data-quick-jump")
                .doesNotContain("data-orbit-dock")
                .doesNotContain("class=\"frame-quick-launch");
        assertThat(Pattern.compile("<header[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);
    }

    @Test
    void permissionFilteringHidesUnauthorizedModulesFromMegaMenuDockedRailAndMobileDrawer() throws Exception {
        Browser teacher = signedIn("teacher@shell.test");
        String teacherHtml = teacher.get("/test-shell/normal").body();

        String megaMenu = sliceBetween(teacherHtml, "id=\"orbit-megamenu\"", "id=\"orbit-favorites-popover\"");
        String dockedRail = sliceBetween(teacherHtml, "class=\"frame-quick-launch", "</nav>");
        String mobileDrawer = sliceBetween(teacherHtml, "id=\"frame-phone-menu\"", "</nav>");

        for (String surface : List.of(megaMenu, dockedRail, mobileDrawer)) {
            assertThat(surface).contains("/home").contains("/gradebook");
            assertThat(surface)
                    .doesNotContain("/district/roles")
                    .doesNotContain("/sped")
                    .doesNotContain("/integrations")
                    .doesNotContain("/cafeteria")
                    .doesNotContain("/scheduling");
        }

        Browser admin = signedIn("admin@shell.test");
        String adminHtml = admin.get("/test-shell/normal").body();
        String adminMega = sliceBetween(adminHtml, "id=\"orbit-megamenu\"", "id=\"orbit-favorites-popover\"");
        String adminRail = sliceBetween(adminHtml, "class=\"frame-quick-launch", "</nav>");
        String adminMobile = sliceBetween(adminHtml, "id=\"frame-phone-menu\"", "</nav>");
        assertThat(adminMega).contains("/students");
        assertThat(adminRail).contains("aria-current=\"page\">Students<");
        assertThat(adminMobile).contains("aria-current=\"page\">Students<");
        for (String surface : List.of(adminMega, adminRail, adminMobile)) {
            assertThat(surface)
                    .contains("/home")
                    .contains("/attendance/clerk")
                    .contains("/scheduling")
                    .contains("/sped")
                    .contains("/data")
                    .contains("/integrations")
                    .contains("/district/roles");
        }
    }

    @Test
    void registryAcceptsContributedThirdShellBean() {
        UiShell custom = new UiShell(
                "aurora",
                "Aurora Shell",
                "Contributed third shell descriptor.",
                "/css/skins/aurora.css",
                "/js/skins/aurora.js",
                "skin--aurora");
        UiShellRegistry registry = new UiShellRegistry(List.of(custom));

        assertThat(registry.defaultShell().id()).isEqualTo("orbit");
        assertThat(registry.all()).extracting(UiShell::id)
                .containsExactly("orbit", "hydrogen", "aurora");
        assertThat(registry.find("aurora")).contains(custom);
        assertThat(registry.resolveOrDefault("nonexistent").id()).isEqualTo("orbit");
    }

    @Test
    void staticAssetsAndTemplatesObeyTokenTealLockCspAndCopyHygieneRules() throws IOException {
        Path skinCssDir = Path.of("src/main/resources/static/css/skins");
        Path skinJsDir = Path.of("src/main/resources/static/js/skins");
        Path layoutDir = Path.of("src/main/jte/layout");
        Path appearanceJte = Path.of("src/main/jte/ui/appearance.jte");

        List<Path> skinCssFiles = filesUnder(skinCssDir, ".css");
        assertThat(skinCssFiles).extracting(p -> p.getFileName().toString())
                .containsExactlyInAnyOrder("orbit.css", "hydrogen.css", "appearance.css");

        // Rule 3 (0 hardcoded hex colors) + Rule 5 (0 teal) + Rule 6 (0 external URLs / banned words) in /css/skins/*.css
        for (Path cssFile : skinCssFiles) {
            String css = Files.readString(cssFile);
            assertThat(HEX_COLOR.matcher(css).find())
                    .as("Rule 3: %s must contain ZERO hardcoded hex colors", cssFile)
                    .isFalse();
            assertNoTeal(cssFile, css);
            assertNoExternalUrls(cssFile, css);
            assertNoBannedWords(cssFile, css);
        }

        // Rule 5 (0 teal) + Rule 6 (0 inline style=, 0 on*=, 0 inline <script>, 0 <svg, 0 external URLs, 0 banned words) in layout/** and appearance.jte
        List<Path> templates = new ArrayList<>(filesUnder(layoutDir, ".jte"));
        templates.add(appearanceJte);
        assertThat(templates).extracting(p -> p.getFileName().toString())
                .contains("orbit_chrome.jte", "hydrogen_chrome.jte", "skin_account_panel.jte");
        for (Path jteFile : templates) {
            String jte = Files.readString(jteFile);
            assertNoTeal(jteFile, jte);
            assertThat(INLINE_STYLE_ATTR.matcher(jte).find())
                    .as("Rule 6: %s must contain ZERO inline style= attributes", jteFile)
                    .isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(jte).find())
                    .as("Rule 6: %s must contain ZERO inline on*= event attributes", jteFile)
                    .isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(jte).find())
                    .as("Rule 6: %s must contain ZERO inline <script> tags", jteFile)
                    .isFalse();
            assertThat(jte.toLowerCase(Locale.ROOT))
                    .as("Rule 6: %s must contain ZERO inline <svg> tags", jteFile)
                    .doesNotContain("<svg");
            assertNoExternalUrls(jteFile, jte);
            assertNoBannedWords(jteFile, jte);
        }

        // Rule 6 (0 .style. property mutations, 0 external URLs, 0 banned words) in /js/skins/*.js
        List<Path> skinJsFiles = filesUnder(skinJsDir, ".js");
        assertThat(skinJsFiles).extracting(p -> p.getFileName().toString())
                .containsExactly("orbit.js");
        for (Path jsFile : skinJsFiles) {
            String js = Files.readString(jsFile);
            assertThat(js).as("Rule 6: %s must contain ZERO .style. mutations", jsFile).doesNotContain(".style.");
            assertNoExternalUrls(jsFile, js);
            assertNoBannedWords(jsFile, js);
        }
    }

    @Test
    void orbitChromaticMaintainsFlatMatteHeadersStructuredSignalKpisAndExplicitZeroRadii() throws IOException {
        String orbitCss = Files.readString(Path.of("src/main/resources/static/css/skins/orbit.css"));
        String appearanceCss = Files.readString(Path.of("src/main/resources/static/css/skins/appearance.css"));

        // Explicit unitful 0px radii & Orbit Chromatic matte surface tokens defined for light and dark modes
        assertThat(orbitCss)
                .contains("--orbit-radius-card: 0px;")
                .contains("--orbit-radius-control: 0px;")
                .contains("--orbit-radius-pill: 0px;")
                .contains("--orbit-ctrl-h: 32px;")
                .contains("--orbit-card-head-bg:")
                .contains("--orbit-thead-bg:")
                .contains("--orbit-zebra-bg:")
                .contains("body.skin--orbit.dark-mode");

        // Flat edge-to-edge color-keyed card headers & flat table column headers (zero 3-stop glossy gradients)
        assertThat(orbitCss)
                .contains("border-inline-start: 4px solid var(--b3c-box-key, var(--accent));")
                .contains("margin: -12px -12px 12px;")
                .contains("border-radius: var(--orbit-radius-card)")
                .contains("border-radius: var(--orbit-radius-control)")
                .doesNotContain("--orbit-metal-top");

        // KPI tile block preserves full-color semantic fills (flat square, never resets background or background-color)
        String kpiBlock = sliceBetween(
                orbitCss,
                "/* Preserve full-color flat semantic KPI tile fills",
                "/* ---- Unified Flat Filter Toolbars");
        assertThat(kpiBlock)
                .contains("border-radius: var(--orbit-radius-card)")
                .contains("background-image: none")
                .contains("box-shadow: none")
                .contains("font-variant-numeric: tabular-nums")
                .doesNotContain("background:")
                .doesNotContain("background-color:");

        // Sticky thead th uses flat opaque --orbit-thead-bg with sticky offset above scroll containers
        String theadBlock = sliceBetween(orbitCss, "thead th {", "tbody tr {");
        assertThat(theadBlock)
                .contains("background-color: var(--orbit-thead-bg)")
                .contains("background-image: none")
                .contains("top: var(--frame-bar-height, 74px)")
                .doesNotContain("transparent");

        // Print mode & high-contrast guard exist
        assertThat(orbitCss)
                .contains("body.skin--orbit.a11y-contrast")
                .contains("box-shadow: none");

        // Appearance preview card reflects Orbit Chromatic
        assertThat(appearanceCss)
                .contains(".ui-shell-card__preview--orbit");
    }

    @Test
    void orbitChromaticFixesContrastPrintHighContrastAndCardCascadeEdgeCases() throws IOException {
        String orbitCss = Files.readString(Path.of("src/main/resources/static/css/skins/orbit.css"));

        // Explicit 0px square cards & controls, unified 32px control height, dark-mode readable error text
        assertThat(orbitCss)
                .contains("--orbit-radius-card: 0px;")
                .contains("--orbit-radius-control: 0px;")
                .contains("--orbit-card-shadow: none;")
                .contains("color: var(--ui-red-text);")
                .doesNotContain(".sx-button:not(.b3c-primary)");

        // .sis-todo-panel__head keeps its semantic deep-orange fill (not overwritten by matte card header)
        String cardHeadBlock = sliceBetween(
                orbitCss,
                "body.skin--orbit #page-content .b3c-box:not(.ai-unavailable):not(.outreach-emergency) > .b3c-box__head {",
                "/* ---- Structured Signal KPI Tiles");
        assertThat(cardHeadBlock).doesNotContain(".sis-todo-panel__head");

        // .outreach-emergency is excluded from white card & matte header overrides
        String cardBoxBlock = sliceBetween(orbitCss, "/* Flat square cards & containers", "/* Universal full-bleed matte color-keyed card headers");
        assertThat(cardBoxBlock).contains(":not(.outreach-emergency)");
        assertThat(cardHeadBlock).contains(":not(.outreach-emergency)");

        // High-contrast reading theme overrides Orbit Chromatic matte tokens + thead th background-color
        String contrastBlock = orbitCss.substring(orbitCss.indexOf("/* ---- High-Contrast Reading Theme Guard"));
        assertThat(contrastBlock)
                .contains("--orbit-card-head-bg: var(--a11y-contrast-bg)")
                .contains("--orbit-thead-bg: var(--a11y-contrast-bg)")
                .contains("--orbit-card-border: var(--a11y-contrast-fg)")
                .contains("background-color: var(--a11y-contrast-bg)");

        // @media print overrides tokens and resets print surfaces
        String printBlock = sliceBetween(orbitCss, "@media print {", "/* ---- High-Contrast Reading Theme Guard");
        assertThat(printBlock)
                .contains("--orbit-card-shadow: none")
                .contains(".b3c-toolbar")
                .contains(".b3c-figures > div");

        // .int-card border-top vendor stripe is NOT overwritten by a border: shorthand
        String borderedCardRule = sliceBetween(orbitCss, "/* Flat square cards & containers", "}");
        assertThat(borderedCardRule).contains("border: 1px solid").doesNotContain(".int-card,");

        // Dark-mode menus never use light-only --accent-tint
        assertThat(orbitCss).doesNotContain("background: var(--accent-tint)");

        // Table hover/selection styles child cells (> *), puts left bar on :first-child only, and handles .b3c-box__scroll
        assertThat(orbitCss)
                .contains("tbody tr:hover > *")
                .contains("tbody tr.is-row-selected > *")
                .contains("tbody tr.is-row-selected > :first-child")
                .contains(".b3c-box__scroll");
    }

    @Test
    void wcag21AaContrastShortcutsModalTrapRouteAnnouncerAndTableSemanticsAreEnforced() throws IOException {
        // P1-34: WCAG 2.1 AA 1.4.3 text & 1.4.11 non-text contrast in Orbit & tokens.css
        String orbitCss = Files.readString(Path.of("src/main/resources/static/css/skins/orbit.css"));
        String tokensCss = Files.readString(Path.of("src/main/resources/static/css/ui/tokens.css"));

        String brandSchoolRule = sliceBetween(orbitCss, "body.skin--orbit .orbit-brand__school {", "}");
        assertThat(brandSchoolRule)
                .contains("color: var(--ui-on-color);")
                .doesNotContain("88%");

        String deck1Block = sliceBetween(orbitCss, "/* ---- Deck 1:", "/* ---- Deck 2:");
        assertThat(deck1Block)
                .doesNotContain("34%, transparent")
                .doesNotContain("88%, transparent")
                .doesNotContain("84%, transparent")
                .contains("82%, transparent");

        assertThat(tokensCss)
                .contains("--orbit-pivot-off: #595959;")
                .contains("--orbit-control-border: #6E6E6E;");
        assertThat(orbitCss)
                .contains("body.skin--orbit:not(.dark-mode):not(.a11y-contrast)")
                .contains("--ui-pivot-off: var(--orbit-pivot-off);")
                .contains("--ui-control-border: var(--orbit-control-border);");

        // P1-35a: WCAG 2.1.4 — hydrogen_shell.js must not hijack bare '/' single-character shortcut (Ctrl/Cmd+K only)
        String shellJs = Files.readString(Path.of("src/main/resources/static/js/hydrogen_shell.js"));
        assertThat(shellJs)
                .doesNotContain("event.key === '/'")
                .doesNotContain("isSlash")
                .contains("event.ctrlKey || event.metaKey");

        // P1-35b: WCAG 4.1.3 — hydrogen_nav.js must register #hn-route-announcer aria-live region & move focus to main
        String navJs = Files.readString(Path.of("src/main/resources/static/js/hydrogen_nav.js"));
        assertThat(navJs)
                .contains("hn-route-announcer")
                .contains("aria-live")
                .contains("aria-atomic")
                .contains("announceRouteChange")
                .contains("main#main-content")
                .contains("preventScroll: true");

        // P1-35c: WCAG 2.1.2 / 2.4.3 — Gradebook New Assignment drawer must trap focus & mark background inert
        String gradebookJs = Files.readString(Path.of("frontend/src/islands/gradebook-grid/GradebookGridIsland.tsx"));
        String gradebookJte = Files.readString(Path.of("src/main/jte/gradebook/section.jte"));
        assertThat(gradebookJte)
                .contains("role=\"dialog\"")
                .contains("aria-modal=\"true\"")
                .contains("aria-labelledby=\"gb-drawer-title\"")
                .contains("data-gb-new-drawer");
        assertThat(gradebookJs)
                .contains("[data-gb-new-drawer]")
                .contains("drawerPreviouslyFocused")
                .contains("setBackgroundInertForDrawer")
                .contains(".inert = true")
                .contains(".inert = false")
                .contains("event.key === 'Tab'")
                .contains("event.shiftKey");

        // P2-10: WCAG 1.3.1 — zero uncaptioned <table> (excluding role="presentation") and zero bare <th> without scope=
        List<Path> jteFiles = filesUnder(Path.of("src/main/jte"), ".jte");
        assertThat(jteFiles).isNotEmpty();
        Pattern tableOpen = Pattern.compile("<table\\b([^>]*)>", Pattern.CASE_INSENSITIVE);
        Pattern rolePresentation = Pattern.compile("\\brole\\s*=\\s*\"presentation\"", Pattern.CASE_INSENSITIVE);
        Pattern captionTag = Pattern.compile("<caption\\b", Pattern.CASE_INSENSITIVE);
        Pattern thOpen = Pattern.compile("<th(?=\\s|>)([^>]*)>", Pattern.CASE_INSENSITIVE);
        Pattern scopeAttr = Pattern.compile("\\bscope\\s*=", Pattern.CASE_INSENSITIVE);

        List<String> uncaptionedTables = new ArrayList<>();
        List<String> bareThElements = new ArrayList<>();
        for (Path jteFile : jteFiles) {
            String jte = Files.readString(jteFile);
            String lower = jte.toLowerCase(Locale.ROOT);
            Matcher tm = tableOpen.matcher(jte);
            while (tm.find()) {
                String attrs = tm.group(1);
                if (rolePresentation.matcher(attrs).find()) {
                    continue;
                }
                int afterOpen = tm.end();
                int closeIdx = lower.indexOf("</table>", afterOpen);
                String inner = closeIdx >= 0 ? jte.substring(afterOpen, closeIdx) : jte.substring(afterOpen);
                if (!captionTag.matcher(inner).find()) {
                    uncaptionedTables.add(jteFile + " (offset " + tm.start() + ")");
                }
            }
            Matcher thm = thOpen.matcher(jte);
            while (thm.find()) {
                if (!scopeAttr.matcher(thm.group(1)).find()) {
                    bareThElements.add(jteFile + " (offset " + thm.start() + ")");
                }
            }
        }
        assertThat(uncaptionedTables).as("WCAG 1.3.1: every data <table> must include a <caption>").isEmpty();
        assertThat(bareThElements).as("WCAG 1.3.1: every <th> must include a scope= attribute").isEmpty();
    }

    @Test
    void v037MigrationDeniesSisQueryAccessToNewTables() throws SQLException {
        try (Connection conn = DriverManager.getConnection(jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement stmt = conn.createStatement()) {
            stmt.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
            for (String table : List.of("dbo.district_ui_settings", "dbo.user_favorites")) {
                int code = -1;
                try {
                    stmt.execute("SELECT * FROM " + table);
                } catch (SQLException refused) {
                    code = refused.getErrorCode();
                }
                assertThat(code).as("sis_query must be denied SELECT on %s", table).isEqualTo(SQL_PERMISSION_DENIED);
            }
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private static void assertNoTeal(Path file, String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        assertThat(lower).as("Rule 5 teal lock: %s", file)
                .doesNotContain("--ui-teal")
                .doesNotContain("007278")
                .doesNotContain("teal");
    }

    private static void assertNoExternalUrls(Path file, String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        assertThat(lower).as("Rule 6 same-origin: %s", file)
                .doesNotContain("http://")
                .doesNotContain("https://")
                .doesNotContain("url(//")
                .doesNotContain("url(\"//");
    }

    private static void assertNoBannedWords(Path file, String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("%s must not contain banned word '%s'", file, banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static List<Path> filesUnder(Path root, String suffix) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(suffix)).sorted().toList();
        }
    }

    private static String bodyOpeningTag(String html) {
        Matcher m = Pattern.compile("<body[^>]*>").matcher(html);
        assertThat(m.find()).as("a <body> tag").isTrue();
        return m.group();
    }

    private static String sliceBetween(String html, String startMarker, String endMarker) {
        int start = html.indexOf(startMarker);
        assertThat(start).as("marker %s present", startMarker).isGreaterThanOrEqualTo(0);
        int end = html.indexOf(endMarker, start + startMarker.length());
        assertThat(end).as("end marker %s present after %s", endMarker, startMarker).isGreaterThan(start);
        return html.substring(start, end);
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden field present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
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
        private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String clientIp = "198.51.100." + (int) (Math.random() * 200 + 10);

        void setCookie(String name, String value) {
            cookies.put(name, value);
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            applyCookies(b);
            HttpResponse<String> resp = client.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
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
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded");
            applyCookies(b);
            HttpResponse<String> resp = client.send(b.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        private void applyCookies(HttpRequest.Builder b) {
            if (cookies.isEmpty()) {
                return;
            }
            String header = cookies.entrySet().stream()
                    .map(e -> e.getKey() + "=" + e.getValue())
                    .reduce((a, c) -> a + "; " + c)
                    .orElse("");
            b.header("Cookie", header);
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0].trim();
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (setCookie.contains("Max-Age=0") || val.isEmpty()) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long count(String database, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor("shell-a", "Shell Test District", Set.of(HOST), jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Controller
    @NonStudentEndpoint(reason = "Test shell harness controller")
    static class TestShellController {

        @GetMapping("/test-shell/normal")
        String normal(HttpServletRequest request, HttpServletResponse response, Model model) {
            return renderShell(request, response, model, false, "/test-shell/normal", "Students", "Students");
        }

        @GetMapping("/test-shell/focus")
        String focus(HttpServletRequest request, HttpServletResponse response, Model model) {
            return renderShell(request, response, model, true, "/test-shell/focus", "Cafeteria", "Cafeteria POS");
        }

        private String renderShell(
                HttpServletRequest request,
                HttpServletResponse response,
                Model model,
                boolean focusMode,
                String currentPath,
                String activeModule,
                String heading) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
            response.setHeader(HttpHeaders.VARY, "Cookie");
            TenantDescriptor tenant = TenantContext.requireCurrent();
            model.addAttribute("pageTitle", heading);
            model.addAttribute("districtName", tenant.displayName());
            model.addAttribute("schoolName", "Alder Ridge High");
            model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.addAttribute("currentPath", currentPath);
            model.addAttribute("activeModule", activeModule);
            model.addAttribute("heading", heading);
            model.addAttribute("focusMode", focusMode);
            model.addAttribute("stepper", (Content) out -> {});
            model.addAttribute("main", (Content) out -> out.writeContent("<section class=\"b3c-box\"><p>Shell body</p></section>"));
            return "layout/b3c_shell";
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        StaticResourceCachingConfig.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        ShellNavigation.class,
        UiShellFilter.class,
        UiShellController.class,
        HomeReachService.class,
        StudentScopeService.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class,
        TestShellController.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            TenantDescriptor d = district();
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return d.hostnames().contains(normalizedHost) ? Optional.of(d) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return d.slug().equals(slug) ? Optional.of(d) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(d);
                }
            };
        }

        @Bean
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32"));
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
