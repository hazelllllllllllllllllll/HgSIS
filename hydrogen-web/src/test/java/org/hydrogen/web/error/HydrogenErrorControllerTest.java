package org.hydrogen.web.error;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.HydrogenAuthentication;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.stereotype.Controller;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies Orbit flat error pages ({@code 400}, {@code 401}, {@code 403}, {@code 404}, {@code 405},
 * {@code 413}, {@code 429}, {@code 500}, {@code 502}, {@code 503}), zero information disclosure, HTML/JSON
 * content negotiation, tenant/session resilience, strict CSS/JTE hygiene, and {@link AccessLogRouteSweep}.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = HydrogenErrorControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off"
        })
class HydrogenErrorControllerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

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

    private static final Pattern RAW_HEX_COLOR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");
    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern SCRIPT_TAG = Pattern.compile("<script\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SVG_TAG = Pattern.compile("<svg\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DATA_ICON = Pattern.compile("data-icon=\"([a-z0-9_]+)\"");
    private static final Pattern REF_ID_PATTERN = Pattern.compile("ERR-[0-9A-F]{8}");

    private static final Path JTE_ERROR_TEMPLATE = Path.of("src/main/jte/error/error.jte");
    private static final Path CSS_ERROR_PAGE = Path.of("src/main/resources/static/css/error_page.css");
    private static final Path CSS_ICONS = Path.of("src/main/resources/static/css/ui/icons.css");

    @Value("${local.server.port}")
    int port;

    @Autowired
    HydrogenErrorController errorController;

    @Autowired
    ErrorController registeredErrorController;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private record ExpectedStatus(int code, String title, String headline) {}

    @Test
    void htmlErrorPagesPreserveStatusAndRenderOrbitErrorCards() throws Exception {
        Set<String> validIcons = loadValidIcons();
        List<ExpectedStatus> cases = List.of(
                new ExpectedStatus(400, "Couldn't finish request", "We couldn't finish that request."),
                new ExpectedStatus(401, "Sign-in required", "Sign in to continue."),
                new ExpectedStatus(403, "Access restricted", "We can't open this page for your account."),
                new ExpectedStatus(404, "Page not found", "We couldn't find that page."),
                new ExpectedStatus(405, "Action not available", "We can't do that from this link."),
                new ExpectedStatus(413, "File too large", "We couldn't upload that file because it's too large."),
                new ExpectedStatus(429, "Too many requests", "Hold on a moment and try again."),
                new ExpectedStatus(
                        500,
                        "Something went wrong",
                        "We couldn't finish loading that page right now. Your saved work is safe."),
                new ExpectedStatus(
                        502,
                        "Temporarily unavailable",
                        "We couldn't finish loading that page right now. Your saved work is safe."),
                new ExpectedStatus(
                        503,
                        "Temporarily unavailable",
                        "We couldn't finish loading that page right now. Your saved work is safe."));

        for (ExpectedStatus expected : cases) {
            int status = expected.code();
            HttpResponse<String> response =
                    get("/probe/status/" + status, "text/html,application/xhtml+xml,*/*;q=0.8");

            assertThat(response.statusCode()).as("HTTP status for %d", status).isEqualTo(status);
            assertThat(response.headers().firstValue("Content-Type"))
                    .as("Content-Type for %d", status)
                    .hasValueSatisfying(v -> assertThat(v).startsWith("text/html"));
            assertHtmlHeaders(response);

            String html = response.body();
            assertThat(html)
                    .as("HTML body for %d", status)
                    .startsWith("<!DOCTYPE html>")
                    .contains("/css/b3c.css")
                    .contains("/css/skins/orbit.css")
                    .contains("/css/error_page.css")
                    .contains("District Portal")
                    .doesNotContain("Hydrogen")
                    .contains(String.valueOf(status))
                    .contains(expected.title())
                    .contains(expected.headline())
                    .contains("Sign in")
                    .contains("href=\"/sign-in\"")
                    .doesNotContain("Whitelabel Error Page")
                    .doesNotContain("SENSITIVE_INTERNAL_REASON");
            assertThat(REF_ID_PATTERN.matcher(html).find())
                    .as("Reference ID present for status %d", status)
                    .isTrue();
            assertRenderedHtmlHygiene(html, validIcons);
        }
    }

    @Test
    void methodNotAllowed405ViaPostRendersHtmlErrorPage() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/probe/get-only"))
                .header("Accept", "text/html")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> response = HTTP.send(req, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(405);
        assertHtmlHeaders(response);
        assertThat(response.body())
                .contains("Action not available")
                .contains("We can't do that from this link.")
                .doesNotContain("Whitelabel Error Page");
    }

    @Test
    void notFound404DisplaysSanitizedPathWithoutQueryStringAndTruncatesLongPaths() throws Exception {
        HttpResponse<String> withQuery = get("/missing/student/record?token=secret-tok-999&ssn=000-11-2222", "text/html");
        assertThat(withQuery.statusCode()).isEqualTo(404);
        assertHtmlHeaders(withQuery);
        assertThat(withQuery.body())
                .contains("Page not found")
                .contains("/missing/student/record")
                .doesNotContain("secret-tok-999")
                .doesNotContain("000-11-2222")
                .doesNotContain("?token=");

        String longSegment = "/missing/" + "a".repeat(160);
        HttpResponse<String> longResp = get(longSegment, "text/html");
        assertThat(longResp.statusCode()).isEqualTo(404);
        Matcher pathMatch = Pattern.compile("<code class=\"err-path__value\">([^<]+)</code>").matcher(longResp.body());
        assertThat(pathMatch.find()).isTrue();
        assertThat(pathMatch.group(1).length()).isLessThanOrEqualTo(HydrogenErrorController.MAX_DISPLAY_PATH_LENGTH);

        HttpResponse<String> serverError = get("/probe/status/500", "text/html");
        assertThat(serverError.body()).doesNotContain("err-path__value");
    }

    @Test
    void sqlExceptionNeverLeaksClassNameMessageOrStackTraceInHtmlOrJson() throws Exception {
        HttpResponse<String> htmlResp = get("/probe/sql-boom", "text/html");
        assertThat(htmlResp.statusCode()).isEqualTo(500);
        assertHtmlHeaders(htmlResp);
        assertThat(htmlResp.body())
                .contains("Something went wrong")
                .contains("Your saved work is safe.")
                .doesNotContain("SQLException")
                .doesNotContain("SELECT secret_column")
                .doesNotContain("dbo.secret_table")
                .doesNotContain("ProbeController")
                .doesNotContain("at org.hydrogen")
                .doesNotContain("Whitelabel");
        assertThat(REF_ID_PATTERN.matcher(htmlResp.body()).find()).isTrue();

        HttpResponse<String> jsonResp = get("/probe/sql-boom", "application/json");
        assertThat(jsonResp.statusCode()).isEqualTo(500);
        assertJsonHeaders(jsonResp);
        assertThat(jsonResp.body())
                .doesNotContain("SQLException")
                .doesNotContain("SELECT secret_column")
                .doesNotContain("dbo.secret_table")
                .doesNotContain("ProbeController")
                .doesNotContain("at org.hydrogen");

        Map<String, Object> parsed = JSON.readValue(jsonResp.body(), new TypeReference<>() {});
        assertThat(parsed.get("status")).isEqualTo(500);
        assertThat(parsed.get("error")).isEqualTo("Something went wrong");
        assertThat(String.valueOf(parsed.get("message"))).contains("Your saved work is safe.");
        assertThat(String.valueOf(parsed.get("referenceId"))).matches(REF_ID_PATTERN);
    }

    @Test
    void jsonNegotiationCoversApiPathsWebhooksSuggestAndAcceptJson() throws Exception {
        for (String path : List.of("/api/v1/does-not-exist", "/webhooks/unknown-hook", "/search/suggest/missing")) {
            HttpResponse<String> asBrowser = get(path, "text/html,application/xhtml+xml,*/*;q=0.8");
            assertThat(asBrowser.statusCode()).as(path + " as browser").isEqualTo(404);
            assertJsonHeaders(asBrowser);
            Map<String, Object> body = JSON.readValue(asBrowser.body(), new TypeReference<>() {});
            assertThat(body.get("status")).isEqualTo(404);
            assertThat(body.get("error")).isEqualTo("Page not found");
            assertThat(String.valueOf(body.get("referenceId"))).matches(REF_ID_PATTERN);
        }

        HttpResponse<String> apiJson = get("/api/v1/does-not-exist", "application/json");
        assertThat(apiJson.statusCode()).isEqualTo(404);
        assertJsonHeaders(apiJson);
        Map<String, Object> parsed = JSON.readValue(apiJson.body(), new TypeReference<>() {});
        assertThat(parsed.get("status")).isEqualTo(404);
        assertThat(parsed.get("error")).isEqualTo("Page not found");
        assertThat(parsed.get("message")).isEqualTo("We couldn't find that page.");
        assertThat(String.valueOf(parsed.get("referenceId"))).matches(REF_ID_PATTERN);

        HttpResponse<String> nonApiJson = get("/missing-non-api", "application/json");
        assertThat(nonApiJson.statusCode()).isEqualTo(404);
        assertJsonHeaders(nonApiJson);
    }

    @Test
    void readsTenantDistrictAndAuthenticatedActionsSafelyWithoutDatabase() throws Exception {
        TenantDescriptor tenant = new TenantDescriptor(
                "alder-ridge",
                "Alder Ridge Public Schools",
                Set.of("alder.test"),
                "jdbc:sqlserver://localhost:1433;databaseName=unused",
                null,
                "sa",
                "unused",
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        AuthUser user = new AuthUser(
                42L,
                "alder-ridge",
                "clerk@alder.test",
                "Jordan Clerk",
                AuthMethod.EMAIL_OTP,
                true,
                Instant.parse("2026-10-01T12:00:00Z"));
        SecurityContextHolder.getContext().setAuthentication(new HydrogenAuthentication(user));

        HydrogenErrorController.ErrorPage page403 = TenantContext.runAs(tenant, () -> {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/error");
            req.addHeader(HttpHeaders.ACCEPT, "text/html");
            req.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 403);
            req.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/district/roles");
            MockHttpServletResponse res = new MockHttpServletResponse();
            ModelAndView mv = errorController.errorHtml(req, res);
            assertThat(res.getStatus()).isEqualTo(403);
            assertThat(mv.getStatus()).isEqualTo(HttpStatusCode.valueOf(403));
            assertThat(mv.getViewName()).isEqualTo("error/error");
            return (HydrogenErrorController.ErrorPage) mv.getModel().get("page");
        });

        assertThat(page403.districtName()).isEqualTo("Alder Ridge Public Schools");
        assertThat(page403.distinctDistrict()).isTrue();
        assertThat(page403.signedIn()).isTrue();
        assertThat(page403.actions())
                .extracting(HydrogenErrorController.ErrorAction::href)
                .containsExactly("/home", "/account/settings");

        HydrogenErrorController.ErrorPage page404 = TenantContext.runAs(tenant, () -> {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/error");
            req.addHeader(HttpHeaders.ACCEPT, "text/html");
            req.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 404);
            req.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/students/999\r\n?secret=1");
            MockHttpServletResponse res = new MockHttpServletResponse();
            ModelAndView mv = errorController.errorHtml(req, res);
            return (HydrogenErrorController.ErrorPage) mv.getModel().get("page");
        });

        assertThat(page404.requestedPath()).isEqualTo("/students/999");
        assertThat(page404.actions())
                .extracting(HydrogenErrorController.ErrorAction::href)
                .containsExactly("/home", "/students");

        // Anonymous token + unbound TenantContext never throws and falls back cleanly.
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "key", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        MockHttpServletRequest anonReq = new MockHttpServletRequest("GET", "/error");
        anonReq.addHeader(HttpHeaders.ACCEPT, "text/html");
        anonReq.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 403);
        MockHttpServletResponse anonRes = new MockHttpServletResponse();
        ModelAndView anonMv = errorController.errorHtml(anonReq, anonRes);
        HydrogenErrorController.ErrorPage anonPage =
                (HydrogenErrorController.ErrorPage) anonMv.getModel().get("page");
        assertThat(anonPage.districtName()).isEqualTo("District Portal");
        assertThat(anonPage.distinctDistrict()).isFalse();
        assertThat(anonPage.signedIn()).isFalse();
        assertThat(anonPage.actions())
                .extracting(HydrogenErrorController.ErrorAction::href)
                .containsExactly("/sign-in");
        assertThat(anonPage.schoolColorClass()).isEqualTo("school-color--blue");
        assertThat(anonReq.getSession(false)).isNull();
    }

    @Test
    void notFound404FallsBackToSpringSecurityContextSessionAndRespectsSchoolColor() {
        AuthUser user = new AuthUser(
                77L,
                "alder-ridge",
                "admin@alder.test",
                "Morgan Admin",
                AuthMethod.EMAIL_OTP,
                true,
                Instant.parse("2026-10-01T12:00:00Z"));
        SecurityContextHolder.clearContext();

        MockHttpSession session = new MockHttpSession();
        session.setAttribute("SPRING_SECURITY_CONTEXT", new SecurityContextImpl(new HydrogenAuthentication(user)));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/error");
        req.setSession(session);
        req.setCookies(new Cookie("hydrogen_school_color", "green"));
        req.addHeader(HttpHeaders.ACCEPT, "text/html");
        req.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 404);
        req.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/does-not-exist");

        MockHttpServletResponse res = new MockHttpServletResponse();
        ModelAndView mv = errorController.errorHtml(req, res);
        HydrogenErrorController.ErrorPage page = (HydrogenErrorController.ErrorPage) mv.getModel().get("page");

        assertThat(page.signedIn()).isTrue();
        assertThat(page.actions())
                .extracting(HydrogenErrorController.ErrorAction::label)
                .containsExactly("Go to Home", "Search students");
        assertThat(page.actions())
                .extracting(HydrogenErrorController.ErrorAction::href)
                .containsExactly("/home", "/students");
        assertThat(page.schoolColorClass()).isEqualTo("school-color--green");
    }

    @Test
    void staticCssAndJteHygieneAndAccessLogRouteSweepPass() throws IOException {
        assertThat(registeredErrorController).isSameAs(errorController);
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(HydrogenErrorController.class.isAnnotationPresent(NonStudentEndpoint.class)).isTrue();

        String css = Files.readString(CSS_ERROR_PAGE);
        assertThat(RAW_HEX_COLOR.matcher(css).find()).as("error_page.css zero raw hex colors").isFalse();
        assertThat(css.toLowerCase(Locale.ROOT))
                .doesNotContain("box-shadow")
                .doesNotContain("gradient")
                .doesNotContain(DISALLOWED_HEX_A)
                .doesNotContain(DISALLOWED_HEX_B)
                .doesNotContain(DISALLOWED_HUE_TOKEN)
                .doesNotContain(DISALLOWED_HUE_WORD)
                .doesNotContain("http://")
                .doesNotContain("https://")
                .doesNotContain("url(//");
        assertNoBannedWords("error_page.css", css);

        String jte = Files.readString(JTE_ERROR_TEMPLATE);
        assertThat(INLINE_STYLE_ATTR.matcher(jte).find()).as("error.jte zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(jte).find()).as("error.jte zero inline on*=").isFalse();
        assertThat(SCRIPT_TAG.matcher(jte).find()).as("error.jte zero <script>").isFalse();
        assertThat(SVG_TAG.matcher(jte).find()).as("error.jte zero <svg>").isFalse();
        assertNoBannedWords("error.jte", jte);

        Set<String> validIcons = loadValidIcons();
        assertThat(validIcons).isNotEmpty();
        for (int status : List.of(400, 401, 403, 404, 405, 413, 429, 500, 502, 503)) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/error");
            req.addHeader(HttpHeaders.ACCEPT, "text/html");
            req.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
            MockHttpServletResponse res = new MockHttpServletResponse();
            ModelAndView mv = errorController.errorHtml(req, res);
            HydrogenErrorController.ErrorPage page = (HydrogenErrorController.ErrorPage) mv.getModel().get("page");
            assertThat(validIcons).as("status %d icon '%s'", status, page.icon()).contains(page.icon());
            for (HydrogenErrorController.ErrorAction action : page.actions()) {
                assertThat(validIcons).as("action icon '%s'", action.icon()).contains(action.icon());
            }
        }
    }

    private HttpResponse<String> get(String path, String accept) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Accept", accept)
                .GET()
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void assertHtmlHeaders(HttpResponse<?> response) {
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(response.headers().allValues("Vary")).anyMatch(v -> v.contains("Cookie"));
        assertThat(response.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertJsonHeaders(HttpResponse<?> response) {
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("application/json"));
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(response.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertRenderedHtmlHygiene(String html, Set<String> validIcons) {
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("rendered HTML zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("rendered HTML zero inline on*=").isFalse();
        assertThat(SCRIPT_TAG.matcher(html).find()).as("rendered HTML zero <script>").isFalse();
        assertThat(SVG_TAG.matcher(html).find()).as("rendered HTML zero <svg>").isFalse();
        assertNoBannedWords("rendered HTML", html);

        Matcher iconMatcher = DATA_ICON.matcher(html);
        boolean foundAny = false;
        while (iconMatcher.find()) {
            foundAny = true;
            assertThat(validIcons).as("icon '%s' in icons.css", iconMatcher.group(1)).contains(iconMatcher.group(1));
        }
        assertThat(foundAny).as("error page renders at least one verified data-icon").isTrue();
    }

    private static void assertNoBannedWords(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String word : BANNED_WORDS) {
            assertThat(lower)
                    .as("%s must not contain banned copy '%s'", where, word)
                    .doesNotContain(word.toLowerCase(Locale.ROOT));
        }
    }

    private static Set<String> loadValidIcons() throws IOException {
        String iconsCss = Files.readString(CSS_ICONS);
        Matcher m = Pattern.compile("\\[data-icon=\"([a-z0-9_]+)\"\\]").matcher(iconsCss);
        Set<String> icons = new HashSet<>();
        while (m.find()) {
            icons.add(m.group(1));
        }
        return icons;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({HydrogenErrorController.class, ProbeController.class})
    static class TestApp {}

    @Controller
    @NonStudentEndpoint(reason = "Test error-dispatch probe controller")
    static class ProbeController {

        @GetMapping("/probe/status/{code}")
        public void status(@PathVariable("code") int code) {
            throw new ResponseStatusException(HttpStatusCode.valueOf(code), "SENSITIVE_INTERNAL_REASON");
        }

        @GetMapping("/probe/sql-boom")
        public void sqlBoom() throws SQLException {
            throw new SQLException("SELECT secret_column FROM dbo.secret_table");
        }

        @GetMapping("/probe/get-only")
        @ResponseBody
        public String getOnly() {
            return "ok";
        }
    }
}
