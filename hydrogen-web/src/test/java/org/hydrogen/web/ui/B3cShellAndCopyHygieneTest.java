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
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.student.SmokeStudentRepository;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.smoke.SmokeStudentController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

/**
 * The workstation shell on the design system ported from the Rails SIS (the l24-ui tokens, frame and SIS rules):
 * structure, the server-rendered Privacy Blur cookie, accessibility and contrast rules, and the copy hygiene scan.
 *
 * <p>Runs the real web stack (Spring MVC, the compiled JTE templates, the district routing filter and the
 * FERPA access log) against a real SQL Server 2022 container holding two districts.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ActiveProfiles("conformance") // SmokeStudentController is registered only under this profile
@SpringBootTest(
        classes = B3cShellAndCopyHygieneTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=false", "spring.main.banner-mode=off"})
class B3cShellAndCopyHygieneTest {

    private static String DB_A;
    private static String DB_B;
    private static TenantPoolManager testPools;
    private static final String BLUR_COOKIE = "hydrogen_privacy_blur=1";

    /** Words the product must never print, in a template, a stylesheet, a script or a page. */
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint",
            "Office", "Windows");

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void migrateAndSeedBothDistricts() throws SQLException {
        DB_A = SharedSqlServer.createDatabase("b3c_a");
        DB_B = SharedSqlServer.createDatabase("b3c_b");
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

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(DB_A);
        SharedSqlServer.dropDatabaseQuietly(DB_B);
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
        // Landmarks of the one-column workstation: command bar, quick launch, page, and the tree and action hooks pages still use.
        assertThat(html).contains("<header").contains("<main").contains("<aside").contains("<h1");
        assertThat(html).containsPattern("<nav[^>]*aria-label=\"[^\"]+\"");
        assertThat(html).contains("data-b3c-tabstrip").contains("data-b3c-tree").contains("data-b3c-actions");
        assertThat(html).contains("Prev").contains("Next");
        assertThat(html).containsPattern("<link rel=\"stylesheet\" href=\"(/assets/[0-9a-f]{12})?/css/b3c\\.css\"");
        // The design system's side frame, as the Rails SIS draws it: the bar, quick launch, the page header.
        assertThat(bodyOpeningTag(html)).containsPattern("class=\"[^\"]*\\bframe\\b[^\"]*\\bschool-color--blue\\b");
        assertThat(html).contains("class=\"frame-bar").contains("class=\"frame-quick-launch").contains("class=\"frame-page-header\"")
                .contains("class=\"frame-breadcrumb\"").contains("id=\"main-content\"").contains("href=\"#main-content\"");
        // Exactly one <header> and one <h1>, so "header" and "main h1" each name one element.
        assertThat(Pattern.compile("<header[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);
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
    void quickLaunchIsWordsOnlyAndTheBarKeepsItsWordsWhole() throws Exception {
        String html = get("district-a.test", "/students/1", null).body();
        int navStart = html.indexOf("class=\"frame-quick-launch");
        String nav = html.substring(navStart, html.indexOf("</nav>", navStart));

        // The Rails SIS quick launch has no module icons: calm words, with the l24-ui glyphs kept for where they help.
        assertThat(nav).doesNotContain("data-icon");
        for (String module : List.of("Home", "Students", "Attendance", "Gradebook", "Scheduling", "Special Ed", "Outreach", "Data", "Roles")) {
            assertThat(nav).as(module).contains(module);
        }
        // The bar: Search placeholder, Privacy Mode with its state in words and as the button's name, the person's menu.
        assertThat(html).contains("placeholder=\"Search students, classes, or pages\"");
        assertThat(html).contains("aria-label=\"Privacy Mode: Off\"").contains("data-privacy-blur-state");
        assertThat(html).contains("Not signed in");
        assertThat(html).contains("data-quick-jump-open");
        // The student header: the portrait frame, the person glyph, and the status chip with its mark and its word.
        assertThat(html).contains("class=\"b3c-photo\"").contains("b3c-photo-icon").containsPattern("b3c-chip b3c-chip--ok\">[^>]*></span>\\s*Active\\s*<");
        // The one-column page: no history buttons, and the 23px breadcrumb with its repeated module name is gone.
        assertThat(html).doesNotContain("frame-history");
    }

    @Test
    void theReviewsContrastAndFlatRuleFixesAreInTheStylesheets() throws IOException {
        String sis = read(STATIC.resolve("css/ui/sis.css"));
        assertThat(sis).doesNotContain("conic-gradient");
        Matcher drawer = Pattern.compile("\\.frame \\.sis-ai-drawer \\{[^}]*\\}").matcher(sis);
        assertThat(drawer.find()).isTrue();
        assertThat(drawer.group()).doesNotContain("box-shadow").contains("border-radius: 0");
        // White words on the accent with a 16% white fill were 3.8:1; the dark shade is 7:1.
        assertThat(sis).containsPattern("\\.frame \\.sis-today-stat \\{[^}]*background: var\\(--accent-dark\\)");
        assertThat(sis).containsPattern("\\.frame \\.sis-hero__status \\{[^}]*background: var\\(--accent-dark\\)");

        String b3c = read(STATIC.resolve("css/b3c.css"));
        // --ui-pivot-off is 4.1:1 on the gray page; --ui-quiet is 5.2:1.
        assertThat(b3c).containsPattern("\\.app-pivot \\{\\s*color: var\\(--ui-quiet\\);");
        assertThat(b3c).doesNotContain("gradient").doesNotContain("border-radius: 4px");
        // Phone: Quick Jump is a sheet behind a bar button, the bar is one 44px row.
        assertThat(b3c).contains("body.is-quick-open").containsPattern("\\.frame-bar\\.b3c-header \\{[^}]*height: 44px");
        // A table cell never breaks a word by letter.
        assertThat(b3c).containsPattern("\\.b3c-sheet :is\\(td, th\\) \\{[^}]*overflow-wrap: normal");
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
    void theStylesheetsFontsAndScriptAreServed() throws Exception {
        HttpResponse<String> css = get("district-a.test", "/css/b3c.css", null);
        HttpResponse<String> js = get("district-a.test", "/js/hydrogen_shell.js", null);

        assertThat(css.statusCode()).isEqualTo(200);
        assertThat(js.statusCode()).isEqualTo(200);
        assertThat(css.body()).isEqualTo(read(STATIC.resolve("css/b3c.css")));
        // Every stylesheet b3c.css imports, and every font file fonts.css names, is served from this origin.
        for (String imported : importsOf(read(STATIC.resolve("css/b3c.css")))) {
            HttpResponse<String> part = get("district-a.test", "/css/" + imported, null);
            assertThat(part.statusCode()).as(imported).isEqualTo(200);
            assertThat(part.body()).as(imported).isEqualTo(read(STATIC.resolve("css/" + imported)));
        }
        for (String weight : List.of("300", "350", "400", "600", "700")) {
            HttpResponse<byte[]> font = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/css/fonts/selawik-" + weight + ".woff2"))
                            .header("X-Forwarded-Host", "district-a.test").build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(font.statusCode()).as(weight).isEqualTo(200);
            assertThat(font.body()).as(weight).isEqualTo(Files.readAllBytes(STATIC.resolve("css/fonts/selawik-" + weight + ".woff2")));
        }
        for (String iconFont : List.of("l24-icons.woff2", "segoe-ui-symbol-icons.woff2")) {
            HttpResponse<byte[]> font = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/css/fonts/" + iconFont))
                            .header("X-Forwarded-Host", "district-a.test").build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(font.statusCode()).as(iconFont).isEqualTo(200);
            assertThat(font.body()).as(iconFont).isEqualTo(Files.readAllBytes(STATIC.resolve("css/fonts/" + iconFont)));
        }
    }

    @Test
    void theStylesheetsCarryTheTypefaceBlurRuleAndPhoneLayout() throws IOException {
        String b3c = read(STATIC.resolve("css/b3c.css"));
        String tokens = read(STATIC.resolve("css/ui/tokens.css"));
        String fonts = read(STATIC.resolve("css/ui/fonts.css"));

        // The Rails SIS's type: Selawik, served here with its licence, named in the type family the pages use.
        assertThat(read(STATIC.resolve("css/ui/sis.css"))).contains("--type-family: \"Selawik\", \"Segoe UI\", sans-serif;");
        assertThat(tokens).contains("--type-family:").contains("\"Selawik\"");
        for (String weight : List.of("300", "350", "400", "600", "700")) {
            assertThat(fonts).containsPattern("font-family: \"Selawik\";\\s+font-style: normal;\\s+font-weight: " + weight + ";");
            assertThat(fonts).contains("url(\"../fonts/selawik-" + weight + ".woff2\")");
        }
        assertThat(fonts)
                .contains("font-family: \"L24 Icons\";")
                .contains("url(\"../fonts/l24-icons.woff2\")")
                .contains("font-family: \"Segoe UI Symbol L24\";")
                .contains("url(\"../fonts/segoe-ui-symbol-icons.woff2\")");
        assertThat(read(STATIC.resolve("css/fonts/Selawik-LICENSE.txt"))).contains("SIL Open Font License, Version 1.1");

        assertThat(b3c).contains("font-variant-numeric: tabular-nums");
        assertThat(b3c).containsPattern("\\.is-privacy-blurred\\s+\\[data-pii-blur\\]\\s*\\{[^}]*filter:\\s*blur\\(6px\\);[^}]*user-select:\\s*none;");
        assertThat(read(STATIC.resolve("css/ui/base.css"))).contains(":focus-visible");
        assertThat(b3c).contains("@media (max-width: 599px)");
        assertThat(b3c).contains("min-height: 44px");
        // Grid and flex children may shrink below their content, so nothing pushes the page wider than a phone.
        assertThat(b3c).contains("min-width: 0").contains("minmax(0, 1fr)");
        // The earlier custom properties still resolve, so pages written for them keep their colors.
        assertThat(b3c).contains("--b3c-ink: var(--ui-strong);").contains("--b3c-link: var(--accent-link);");

        // Everything stays on this origin: no scheme or protocol-relative address in any stylesheet, and every
        // @import and url() is a relative path to a file that exists.
        List<Path> stylesheets = filesUnder(STATIC, ".css");
        assertThat(stylesheets).hasSizeGreaterThanOrEqualTo(15);
        for (Path file : stylesheets) {
            String css = read(file);
            assertThat(css).as(file.toString()).doesNotContain("http://").doesNotContain("https://").doesNotContain("url(//")
                    .doesNotContain("url(\"//");
            Matcher url = Pattern.compile("url\\(\"([^\")]+)\"\\)").matcher(css);
            while (url.find()) {
                assertThat(file.getParent().resolve(url.group(1)).normalize()).as(file + " -> " + url.group(1)).isRegularFile();
            }
        }
        assertThat(importsOf(b3c)).contains("ui/fonts.css", "ui/tokens.css", "ui/icons.css", "ui/frame.css", "ui/sis.css");
        assertThat(read(Path.of("src/main/jte/layout/b3c_shell.jte"))).doesNotContain("<svg");
        assertThat(read(Path.of("src/main/jte/layout/student_header.jte"))).doesNotContain("<svg");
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
    void everyTextColourPairInTheTokensMeetsWcagAa() throws IOException {
        Map<String, String> palette = new HashMap<>();
        // The light values: dark mode sets the same names again further down, and the first one wins here.
        Matcher token = Pattern.compile("--(ui-[a-z0-9-]+):\\s*(#[0-9a-fA-F]{6})\\s*;").matcher(read(STATIC.resolve("css/ui/tokens.css")));
        while (token.find()) {
            palette.putIfAbsent(token.group(1), token.group(2).toLowerCase(Locale.ROOT));
        }
        // A rename that leaves the regex matching nothing must fail here, not pass with nothing checked.
        assertThat(palette).as("design tokens read from ui/tokens.css").hasSizeGreaterThanOrEqualTo(60);
        // text token, background token
        List<String[]> pairs = List.of(
                new String[] {"ui-text", "ui-page"}, // body text
                new String[] {"ui-strong", "ui-page"}, // titles, names, values
                new String[] {"ui-quiet", "ui-page"}, // labels, hints, column heads
                new String[] {"ui-text", "ui-page-alt"}, // quick launch, the gray page behind flat boxes
                new String[] {"ui-strong", "ui-page-alt"},
                new String[] {"ui-quiet", "ui-page-alt"}, // modules this build doesn't have yet
                new String[] {"ui-quiet", "ui-box"},
                new String[] {"ui-quiet", "ui-control-face"}, // a Prev or Next with nowhere to go
                new String[] {"ui-on-color", "ui-blue"}, // the bar, the main button
                new String[] {"ui-on-color", "ui-blue-dark"}, // the main button's hover, the Quick Jump field
                new String[] {"ui-blue-tint", "ui-blue-dark"}, // Quick Jump's placeholder and shortcut
                new String[] {"ui-blue", "ui-page"}, // links
                new String[] {"ui-blue", "ui-page-alt"},
                new String[] {"ui-blue-dark", "ui-blue-tint"}, // accent text on the accent surface
                new String[] {"ui-red-dark", "ui-red-tint"}, // alerts
                new String[] {"ui-red-dark", "ui-page"}, // field errors
                new String[] {"ui-orange-dark", "ui-orange-tint"}, // warning flags
                new String[] {"ui-orange-dark", "ui-page"},
                new String[] {"ui-green-dark", "ui-green-tint"},
                new String[] {"ui-ink", "ui-warning"}, // warning notice strip
                new String[] {"ui-on-color", "ui-red"}, // error notice strip
                new String[] {"ui-on-color", "ui-green"}, // success notice strip
                new String[] {"ui-on-color", "ui-deep-orange"}, // the To do panel's head and count squares
                new String[] {"ui-on-color", "ui-deep-purple"}, // the plan chip
                new String[] {"ui-deep-orange-dark", "ui-deep-orange-tint"});
        for (String[] pair : pairs) {
            assertThat(palette).as("palette defines %s and %s", pair[0], pair[1]).containsKeys(pair[0], pair[1]);
            assertThat(contrast(palette.get(pair[0]), palette.get(pair[1])))
                    .as("%s %s on %s %s", pair[0], palette.get(pair[0]), pair[1], palette.get(pair[1]))
                    .isGreaterThanOrEqualTo(4.5);
        }
        // Control edges are not text, but need 3:1 against what they sit on (WCAG 1.4.11).
        for (String background : List.of("ui-page", "ui-page-alt", "ui-control-face")) {
            assertThat(contrast(palette.get("ui-control-border"), palette.get(background))).as("control edge on " + background)
                    .isGreaterThanOrEqualTo(3.0);
        }
        // The values the Rails SIS uses, so the two apps look the same.
        assertThat(palette).containsEntry("ui-blue", "#0072c6").containsEntry("ui-blue-dark", "#005b9e")
                .containsEntry("ui-text", "#444444").containsEntry("ui-strong", "#262626").containsEntry("ui-quiet", "#666666")
                .containsEntry("ui-page-alt", "#f4f4f4").containsEntry("ui-line", "#e1e1e1");
    }

    // ---- copy hygiene ---------------------------------------------------------------------------------

    @Test
    void noTemplateStylesheetScriptOrRenderedPageNamesAnotherProduct() throws Exception {
        List<Path> templates = filesUnder(Path.of("src/main/jte"), ".jte");
        // A scan of the wrong folder must not pass on zero files.
        assertThat(templates).extracting(p -> Path.of("src/main/jte").relativize(p).toString().replace(java.io.File.separatorChar, '/'))
                .contains("layout/b3c_shell.jte", "students/smoke_show.jte");

        List<Path> assets = new ArrayList<>(templates);
        assets.addAll(filesUnder(Path.of("src/main/resources/static"), ".css"));
        assets.addAll(filesUnder(Path.of("src/main/resources/static"), ".js"));
        assertThat(assets.size()).isGreaterThanOrEqualTo(4);
        // The ported design files are in the scan, not just the shell's own.
        assertThat(assets).extracting(p -> STATIC.relativize(p.toAbsolutePath()).toString().replace('\\', '/'))
                .contains("css/ui/tokens.css", "css/ui/frame.css", "css/ui/sis.css", "css/b3c.css", "css/students.css");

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

    private static final Path STATIC = Path.of("src/main/resources/static").toAbsolutePath();

    /** The files a stylesheet @imports, as written. */
    private static List<String> importsOf(String css) {
        Matcher m = Pattern.compile("@import url\\(\"([^\"]+)\"\\);").matcher(css);
        List<String> found = new ArrayList<>();
        while (m.find()) {
            found.add(m.group(1));
        }
        return found;
    }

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
        try (Connection connection = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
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
        try (Connection connection = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(slug, "District " + slug, Set.of(slug + ".test"), jdbcUrl(database), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);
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
            testPools = new TenantPoolManager(16, 4);
            return testPools;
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
