package org.hydrogen.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.student.SmokeStudentRepository;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.smoke.SmokeStudentController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * The B3-C workstation shell: structure, the server-rendered Privacy Blur cookie, accessibility and
 * contrast rules, and the copy hygiene scan.
 *
 * <p>Runs the real web stack (Spring MVC, the compiled JTE templates, the district routing filter and the
 * FERPA access log) against a real SQL Server 2022 container holding two districts.
 */
@Testcontainers
@ActiveProfiles("conformance") // SmokeStudentController is registered only under this profile
@SpringBootTest(
        classes = B3cShellAndCopyHygieneTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=false", "spring.main.banner-mode=off"})
class B3cShellAndCopyHygieneTest {

    private static final String DB_A = "district_a";
    private static final String DB_B = "district_b";
    private static final String BLUR_COOKIE = "hydrogen_privacy_blur=1";

    /** Words the product must never print, in a template, a stylesheet, a script or a page. */
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint",
            "Office", "Windows");

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest");

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void migrateAndSeedBothDistricts() throws SQLException {
        for (String db : List.of(DB_A, DB_B)) {
            try (Connection connection = DriverManager.getConnection(
                            SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                    Statement statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE " + db);
            }
        }
        new HydrogenMigrator().migrateAllDistricts(List.of(district("district-a", DB_A), district("district-b", DB_B)), 2);

        // District A: student 1 has every field, student 2 has no UIC, preferred name or grade, student 3 has
        // markup in the name. District B: its own student 1, so the same id means a different person there.
        execute(DB_A, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'district-a', N'District A');
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Alder Ridge High School');
                INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name, preferred_first_name, grade_level, status)
                VALUES (1, N'A-1001', N'9940281741', N'Maya', N'Quillfeather', N'Mia', N'11', N'active');
                INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name, preferred_first_name, grade_level, status)
                VALUES (1, N'A-1002', NULL, N'Noor', N'Plainwell', NULL, NULL, N'active');
                INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name, preferred_first_name, grade_level, status)
                VALUES (1, N'A-1003', NULL, N'<script>alert(1)</script>', N'O''Brien & Sons', NULL, N'09', N'active');
                """);
        execute(DB_B, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'district-b', N'District B');
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Birchwood Middle School');
                INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name, preferred_first_name, grade_level, status)
                VALUES (1, N'B-2001', N'1234567890', N'Tobias', N'Marrowby', NULL, N'07', N'active');
                """);
    }

    // ---- the shell ----------------------------------------------------------------------------------

    @Test
    void aStudentPageIsTheB3cShellWithRealRowData() throws Exception {
        HttpResponse<String> response = get("district-a.test", "/students/1", null);
        String html = response.body();

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("text/html"));
        assertThat(html).startsWith("<!DOCTYPE html>");
        assertThat(html).contains("data-b3c-shell").contains("data-quick-jump");
        // Landmarks and the three-column workstation: command bar, folder-tab ribbon, tree, sheet, action rail.
        assertThat(html).contains("<header").contains("<main").contains("<aside").contains("<h1");
        assertThat(html).containsPattern("<nav[^>]*aria-label=\"[^\"]+\"");
        assertThat(html).contains("data-b3c-tabstrip").contains("data-b3c-tree").contains("data-b3c-actions");
        assertThat(html).contains("Prev").contains("Next");
        assertThat(html).contains("<link rel=\"stylesheet\" href=\"/css/b3c.css\"");
        assertThat(html).contains("/js/hydrogen_shell.js");
        // Quick Jump has a real label tied to its input, not a placeholder alone.
        assertThat(html).containsPattern("<label[^>]*for=\"b3c-quick-jump\"");
        assertThat(html).containsPattern("<input[^>]*id=\"b3c-quick-jump\"[^>]*data-quick-jump|<input[^>]*data-quick-jump[^>]*id=\"b3c-quick-jump\"");
        // The page is about the row in the active district's database, shown with real values.
        assertThat(html).contains("Quillfeather").contains("Maya").contains("A-1001").contains("9940281741");
        assertThat(html).contains("Alder Ridge High School").contains("Mia");
        assertThat(html).doesNotContain("Marrowby");
        // No colour-dot-only indicators: every status carries its words.
        assertThat(html).containsPattern(">\\s*Active\\s*<");
    }

    @Test
    void sensitiveValuesAreMarkedForBlurOnTheServer() throws Exception {
        String html = get("district-a.test", "/students/1", null).body();

        for (String sensitive : List.of("Quillfeather", "A-1001", "9940281741")) {
            assertThat(html)
                    .as("%s sits inside a data-pii-blur element", sensitive)
                    .containsPattern("<[a-z]+[^>]*data-pii-blur[^>]*>[^<]*" + Pattern.quote(sensitive));
        }
        // The contact slot has no data in the walking skeleton, but its element is there and says so.
        assertThat(html).containsPattern("<[a-z]+[^>]*data-pii-blur[^>]*>\\s*Not on file");
    }

    @Test
    void optionalFieldsThatAreMissingSayNotOnFileInsteadOfNull() throws Exception {
        HttpResponse<String> response = get("district-a.test", "/students/2", null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("Plainwell").contains("Not on file").doesNotContain("null");
    }

    @Test
    void valuesFromTheDatabaseAreHtmlEscaped() throws Exception {
        String html = get("district-a.test", "/students/3", null).body();

        assertThat(html).doesNotContain("<script>alert(1)</script>");
        assertThat(html).contains("&lt;script&gt;alert(1)&lt;/script&gt;").contains("O'Brien &amp; Sons");
    }

    // ---- Privacy Blur ---------------------------------------------------------------------------------

    @Test
    void withoutTheCookieThePageIsNotBlurred() throws Exception {
        String html = get("district-a.test", "/students/1", null).body();

        assertThat(bodyOpeningTag(html)).doesNotContain("is-privacy-blurred");
        assertThat(shellOpeningTag(html)).doesNotContain("is-privacy-blurred");
        assertThat(html).containsPattern("aria-pressed=\"false\"");
    }

    @Test
    void theCookieMakesTheServerRenderTheBlurredClassBeforeAnyScriptRuns() throws Exception {
        String html = get("district-a.test", "/students/1", BLUR_COOKIE).body();

        assertThat(bodyOpeningTag(html)).containsPattern("class=\"[^\"]*\\bis-privacy-blurred\\b[^\"]*\"");
        assertThat(shellOpeningTag(html)).containsPattern("class=\"[^\"]*\\bis-privacy-blurred\\b[^\"]*\"");
        assertThat(html).containsPattern("aria-pressed=\"true\"");
        // The values are still in the markup (the blur is presentation), already marked.
        assertThat(html).containsPattern("data-pii-blur[^>]*>[^<]*Quillfeather");
        // The class is in the first bytes: before the shell, before every script tag.
        assertThat(html.indexOf("is-privacy-blurred")).isLessThan(html.indexOf("<script"));
    }

    @Test
    void aCookieWithAnyOtherValueDoesNotBlur() throws Exception {
        for (String value : List.of("hydrogen_privacy_blur=0", "hydrogen_privacy_blur=", "hydrogen_privacy_blur=yes")) {
            assertThat(get("district-a.test", "/students/1", value).body())
                    .as(value)
                    .doesNotContain("is-privacy-blurred\"");
        }
    }

    @Test
    void turningBlurOnSetsTheExactCookieAndGoesBackToALocalPage() throws Exception {
        HttpResponse<String> response = post("district-a.test", "/ui/privacy-blur", "blur=on&next=/students/1");

        assertThat(response.statusCode()).isEqualTo(303);
        assertThat(response.headers().firstValue("Location")).hasValue("/students/1");
        assertThat(response.headers().allValues("Set-Cookie")).containsExactly("hydrogen_privacy_blur=1; Path=/; SameSite=Lax");
    }

    @Test
    void turningBlurOffClearsTheCookie() throws Exception {
        HttpResponse<String> response = post("district-a.test", "/ui/privacy-blur", "blur=off&next=/students/1");

        assertThat(response.statusCode()).isEqualTo(303);
        String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(cookie).startsWith("hydrogen_privacy_blur=;").contains("Max-Age=0").contains("Path=/").contains("SameSite=Lax");
        assertThat(cookie).doesNotContain("HttpOnly");
    }

    @Test
    void theCookieIsReadableByScriptSoTheToggleStaysInStep() throws Exception {
        HttpResponse<String> response = post("district-a.test", "/ui/privacy-blur", "blur=on");

        assertThat(response.headers().firstValue("Set-Cookie").orElseThrow()).doesNotContain("HttpOnly");
    }

    @Test
    void theToggleNeverRedirectsOffSite() throws Exception {
        for (String next : List.of("https://evil.example/x", "//evil.example/x", "/\\evil.example", "javascript:alert(1)", "")) {
            HttpResponse<String> response = post("district-a.test", "/ui/privacy-blur", "blur=on&next=" + encode(next));

            assertThat(response.statusCode()).as(next).isEqualTo(303);
            assertThat(response.headers().firstValue("Location")).as(next).hasValue("/");
        }
        assertThat(post("district-a.test", "/ui/privacy-blur", "blur=on").headers().firstValue("Location")).hasValue("/");
    }

    @Test
    void theToggleIsARealFormSoItWorksWithoutScript() throws Exception {
        String html = get("district-a.test", "/students/1", null).body();

        assertThat(html).containsPattern("<form[^>]*method=\"post\"[^>]*action=\"/ui/privacy-blur\"|<form[^>]*action=\"/ui/privacy-blur\"[^>]*method=\"post\"");
        assertThat(html).contains("data-privacy-blur-toggle");
        assertThat(html).containsPattern("name=\"next\"[^>]*value=\"/students/1\"|value=\"/students/1\"[^>]*name=\"next\"");
    }

    // ---- the data and the access log -----------------------------------------------------------------

    @Test
    void anotherDistrictCannotSeeThisDistrictsStudent() throws Exception {
        HttpResponse<String> b = get("district-b.test", "/students/1", null);

        assertThat(b.statusCode()).isEqualTo(200);
        assertThat(b.body()).contains("Marrowby").contains("B-2001").doesNotContain("Quillfeather");
        assertThat(get("district-b.test", "/students/2", null).statusCode()).isEqualTo(404);
    }

    @Test
    void aMissingStudentIs404ForBrowsersAndForTools() throws Exception {
        HttpResponse<String> asBrowser = get("district-a.test", "/students/999999", null, "text/html,application/xhtml+xml");
        HttpResponse<String> asTool = get("district-a.test", "/students/999999", null, "*/*");

        assertThat(asBrowser.statusCode()).isEqualTo(404);
        assertThat(asTool.statusCode()).isEqualTo(404);
        assertThat(asBrowser.body()).doesNotContain("Exception").doesNotContain("at org.");
    }

    @Test
    void aStudentIdThatIsNotANumberIsABadRequest() throws Exception {
        assertThat(get("district-a.test", "/students/abc", null).statusCode()).isEqualTo(400);
    }

    @Test
    void servingAStudentWritesAViewedStudentRowInThatDistrictOnly() throws Exception {
        get("district-a.test", "/students/1?ssn=never-logged", null);
        get("district-a.test", "/students/987654", null); // not found: still a request for student data

        Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> !accessRows(DB_A, "/students/987654").isEmpty());
        assertThat(accessRows(DB_A, "/students/1")).anyMatch(r -> r.equals("viewed_student|200"));
        assertThat(accessRows(DB_A, "/students/987654")).containsExactly("viewed_student|404");
        assertThat(accessRows(DB_B, "/students/987654")).isEmpty();
    }

    // ---- the stylesheet and the script ---------------------------------------------------------------

    @Test
    void theStylesheetAndScriptAreServed() throws Exception {
        HttpResponse<String> css = get("district-a.test", "/css/b3c.css", null);
        HttpResponse<String> js = get("district-a.test", "/js/hydrogen_shell.js", null);

        assertThat(css.statusCode()).isEqualTo(200);
        assertThat(js.statusCode()).isEqualTo(200);
        assertThat(css.body()).isEqualTo(read(Path.of("src/main/resources/static/css/b3c.css")));
    }

    @Test
    void theStylesheetCarriesTheLockedTypefaceBlurRuleAndMobileCollapse() throws IOException {
        String css = read(Path.of("src/main/resources/static/css/b3c.css"));

        assertThat(css).contains("font-family: Tahoma, Geneva, Verdana, sans-serif;");
        assertThat(css).contains("font-variant-numeric: tabular-nums");
        assertThat(css).containsPattern("\\.is-privacy-blurred\\s+\\[data-pii-blur\\]\\s*\\{[^}]*filter:\\s*blur\\(6px\\);[^}]*user-select:\\s*none;");
        assertThat(css).contains(":focus-visible");
        assertThat(css).contains("@media (max-width: 767px)");
        assertThat(css).contains("min-height: 44px");
        // Grid and flex children may shrink below their content, so nothing pushes the page wider than a phone.
        assertThat(css).contains("min-width: 0").contains("minmax(0, 1fr)");
        // No image fonts or remote assets: the page stays one origin.
        assertThat(css).doesNotContain("http://").doesNotContain("https://").doesNotContain("@import");
    }

    @Test
    void theScriptHandlesTheQuickJumpShortcutsAndEnhancesTheToggle() throws IOException {
        String js = read(Path.of("src/main/resources/static/js/hydrogen_shell.js"));

        assertThat(js).contains("data-quick-jump").contains("preventDefault()");
        assertThat(js).contains("ctrlKey").contains("metaKey").contains("'/'");
        assertThat(js).contains("hydrogen_privacy_blur").contains("is-privacy-blurred");
        assertThat(js).doesNotContain("http://").doesNotContain("https://");
    }

    @Test
    void everyTextColourPairInTheStylesheetMeetsWcagAa() throws IOException {
        Map<String, String> palette = new HashMap<>();
        Matcher token = Pattern.compile("--(b3c-[a-z0-9-]+):\\s*(#[0-9a-fA-F]{6})\\s*;").matcher(read(Path.of("src/main/resources/static/css/b3c.css")));
        while (token.find()) {
            palette.put(token.group(1), token.group(2));
        }
        // text token, background token. The header and primary button gradient run between the two blues.
        List<String[]> pairs = List.of(
                new String[] {"b3c-on-brand", "b3c-brand-top"}, // header, active-less tabs, step buttons
                new String[] {"b3c-on-brand", "b3c-brand-bottom"},
                new String[] {"b3c-on-brand", "b3c-brand-deep"}, // Quick Jump field
                new String[] {"b3c-on-brand-soft", "b3c-brand-deep"}, // Quick Jump hint text
                new String[] {"b3c-ink", "b3c-surface"},
                new String[] {"b3c-ink", "b3c-surface-strip"},
                new String[] {"b3c-ink", "b3c-surface-cool"},
                new String[] {"b3c-ink", "b3c-surface-head"},
                new String[] {"b3c-ink-muted", "b3c-surface"},
                new String[] {"b3c-ink-muted", "b3c-surface-strip"},
                new String[] {"b3c-ink-muted", "b3c-surface-cool"},
                new String[] {"b3c-ink-muted", "b3c-surface-head"},
                new String[] {"b3c-ink-muted", "b3c-surface-table-head"},
                new String[] {"b3c-brand-ink", "b3c-brand-tint"}, // active tree row
                new String[] {"b3c-brand-ink", "b3c-surface"}, // active folder tab
                new String[] {"b3c-link", "b3c-surface-cool"}, // action links
                new String[] {"b3c-link", "b3c-surface"},
                new String[] {"b3c-flag-ink", "b3c-flag-bg"},
                new String[] {"b3c-alert-ink", "b3c-alert-bg"},
                new String[] {"b3c-warn-ink", "b3c-warn-bg"});
        for (String[] pair : pairs) {
            assertThat(palette).as("palette defines %s and %s", pair[0], pair[1]).containsKeys(pair[0], pair[1]);
            assertThat(contrast(palette.get(pair[0]), palette.get(pair[1])))
                    .as("%s %s on %s %s", pair[0], palette.get(pair[0]), pair[1], palette.get(pair[1]))
                    .isGreaterThanOrEqualTo(4.5);
        }
        // The locked values from the approved flat cobalt visual reference.
        assertThat(palette).containsEntry("b3c-brand-top", "#0067b8").containsEntry("b3c-brand-bottom", "#005091")
                .containsEntry("b3c-ink", "#111827").containsEntry("b3c-brand-ink", "#004c8c")
                .containsEntry("b3c-brand-tint", "#e8f3fc");
    }

    // ---- copy hygiene ---------------------------------------------------------------------------------

    @Test
    void noTemplateStylesheetScriptOrRenderedPageNamesAnotherProduct() throws Exception {
        List<Path> templates = filesUnder(Path.of("src/main/jte"), ".jte");
        // A scan of the wrong folder must not pass on zero files.
        assertThat(templates).extracting(p -> Path.of("src/main/jte").relativize(p).toString())
                .contains("layout/b3c_shell.jte", "students/smoke_show.jte");

        List<Path> assets = new ArrayList<>(templates);
        assets.addAll(filesUnder(Path.of("src/main/resources/static"), ".css"));
        assets.addAll(filesUnder(Path.of("src/main/resources/static"), ".js"));
        assertThat(assets.size()).isGreaterThanOrEqualTo(4);

        List<String> hits = new ArrayList<>();
        for (Path file : assets) {
            hits.addAll(bannedWordsIn(file.toString(), read(file)));
        }
        for (String path : List.of("/students/1", "/students/2", "/students/3", "/students/999999")) {
            hits.addAll(bannedWordsIn("GET " + path, get("district-a.test", path, BLUR_COOKIE, "text/html").body()));
        }
        assertThat(hits).as("banned product names").isEmpty();
    }

    @Test
    void theScannerCatchesABannedWordInAnyCase() {
        assertThat(bannedWordsIn("sample", "Welcome to powerSCHOOL, in the Front office")).hasSize(2);
        assertThat(bannedWordsIn("sample", "Hydrogen SIS student record")).isEmpty();
    }

    // ---- helpers --------------------------------------------------------------------------------------

    private static List<String> bannedWordsIn(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return BANNED_WORDS.stream()
                .filter(word -> lower.contains(word.toLowerCase(Locale.ROOT)))
                .map(word -> where + " contains \"" + word + "\"")
                .toList();
    }

    private static List<Path> filesUnder(Path root, String suffix) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(suffix)).sorted().toList();
        }
    }

    private static String read(Path path) throws IOException {
        return Files.readString(path);
    }

    private static String bodyOpeningTag(String html) {
        Matcher m = Pattern.compile("<body[^>]*>").matcher(html);
        assertThat(m.find()).as("a <body> tag").isTrue();
        return m.group();
    }

    private static String shellOpeningTag(String html) {
        Matcher m = Pattern.compile("<[a-z]+[^>]*data-b3c-shell[^>]*>").matcher(html);
        assertThat(m.find()).as("an element with data-b3c-shell").isTrue();
        return m.group();
    }

    /** WCAG 2.1 contrast ratio of two sRGB hex colours. */
    private static double contrast(String foreground, String background) {
        double a = luminance(foreground);
        double b = luminance(background);
        return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
    }

    private static double luminance(String hex) {
        double[] c = new double[3];
        for (int i = 0; i < 3; i++) {
            double v = Integer.parseInt(hex.substring(1 + 2 * i, 3 + 2 * i), 16) / 255.0;
            c[i] = v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
        }
        return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    private HttpResponse<String> get(String host, String pathAndQuery, String cookie) throws Exception {
        return get(host, pathAndQuery, cookie, "text/html");
    }

    private HttpResponse<String> get(String host, String pathAndQuery, String cookie, String accept) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery))
                .header("X-Forwarded-Host", host)
                .header("Accept", accept);
        if (cookie != null) {
            request.header("Cookie", cookie);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String host, String path, String form) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", host)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        // Do not follow the redirect: the response under test is the 303 itself.
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static List<String> accessRows(String database, String path) throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl(database), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                var statement = connection.prepareStatement("SELECT action, http_status FROM dbo.access_log_entries WHERE path = ?")) {
            statement.setString(1, path);
            List<String> rows = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(result.getString(1) + "|" + result.getInt(2));
                }
            }
            return rows;
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl(database), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(slug, "District " + slug, Set.of(slug + ".test"), jdbcUrl(database), null,
                SQL_SERVER.getUsername(), SQL_SERVER.getPassword(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    // ---- the application under test --------------------------------------------------------------------

    /** No default DataSource: each district's database comes from the TenantPoolManager. */
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({SmokeStudentController.class, PrivacyBlurController.class, PrivacyBlurFilter.class,
            SmokeStudentRepository.class, AccessLogWebConfig.class, AccessLogRepository.class})
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(16, 4);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(district("district-a", DB_A), district("district-b", DB_B));
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenants.stream().filter(t -> t.hostnames().contains(normalizedHost)).findFirst();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenants.stream().filter(t -> t.slug().equals(slug)).findFirst();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return tenants;
                }
            };
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry) {
            return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        }
    }
}
