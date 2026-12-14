package org.hydrogen.web.auth;

import static org.assertj.core.api.Assertions.assertThat;

import gg.jte.ContentType;
import gg.jte.TemplateEngine;
import gg.jte.output.StringOutput;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.hydrogen.web.security.SecondFactorPage;
import org.hydrogen.web.security.SignInPage;
import org.hydrogen.web.security.TemplateSecurity;
import org.junit.jupiter.api.Test;

/**
 * Render and hygiene verification for the two-plane flat authentication templates and assets
 * ({@code auth/sign_in.jte}, {@code auth/verify_2fa.jte}, {@code css/auth.css}, and {@code js/auth.js}).
 */
class AuthLoginUiTest {

    private static final TemplateEngine JTE = TemplateEngine.createPrecompiled(ContentType.Html);

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint",
            "Office", "Windows");

    private static final Pattern INLINE_STYLE = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_HANDLER = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);

    private static final TemplateSecurity.Csrf CSRF = new TemplateSecurity.Csrf("_csrf", "test-csrf-token-123");
    private static final String NONCE = "test-csp-nonce-abcdef123456";

    @Test
    void signInStartStepRendersTwoPlaneChevronHeroProvidersEmailBreakGlassAndDevSignIn() {
        SignInPage page = new SignInPage(
                "Alder Ridge District",
                List.of(
                        new SignInPage.Provider("Sign in with Microsoft Entra", "/oauth2/authorization/oidc-1"),
                        new SignInPage.Provider("Sign in with Google", "/oauth2/authorization/oidc-2")),
                "start",
                null,
                "That sign-in could not be finished.",
                CSRF,
                NONCE,
                "/_conformance/dev-sign-in",
                List.of(
                        new SignInPage.DevOption("District Admin", "Dana Admin", "admin@a.test"),
                        new SignInPage.DevOption("Teacher", "Morgan Teacher", "teacher.a@a.test")));

        String html = render("auth/sign_in.jte", page);

        assertThat(html).startsWith("<!DOCTYPE html>");
        assertThat(html)
                .contains("/css/b3c.css")
                .contains("/css/auth.css")
                .contains("src=\"/js/auth.js\"")
                .contains("nonce=\"" + NONCE + "\"")
                .contains("class=\"h-auth-shell\"")
                .contains("class=\"h-auth-hero\"")
                .contains("viewBox=\"0 0 760 900\"")
                .contains("Parent Portal")
                .contains("First-time guardian access")
                .contains("Account help")
                .contains("school front desk")
                .contains("IT helpdesk")
                .contains("<h1 class=\"h-auth-title\">sign in</h1>")
                .contains("role=\"alert\"")
                .contains("That sign-in could not be finished.")
                .contains("href=\"/oauth2/authorization/oidc-1\"")
                .contains("Sign in with Microsoft Entra")
                .contains("href=\"/oauth2/authorization/oidc-2\"")
                .contains("Sign in with Google")
                .contains("h-auth-sso--primary")
                .contains("Or email code")
                .contains("id=\"emailInput\"")
                .contains("action=\"/sign-in/email\"")
                .contains("action=\"/sign-in/break-glass\"")
                .contains("name=\"password\"")
                .contains("Development sign-in")
                .contains("action=\"/_conformance/dev-sign-in\"")
                .contains("value=\"admin@a.test\"")
                .contains("value=\"teacher.a@a.test\"")
                .contains("id=\"dev_sign_in_email\"")
                .containsPattern("name=\"_csrf\"[^>]*value=\"test-csrf-token-123\"");
        assertThat(html).doesNotContain("frame-bar");
        assertNoInlineCspViolations(html);
        assertThat(bannedWordsIn("sign_in(start)", html)).isEmpty();
    }

    @Test
    void signInCodeStepRendersCircularBackLinkAntiEnumerationCopyAndVerifyForm() {
        SignInPage known = new SignInPage(
                "Alder Ridge District",
                List.of(),
                "code",
                "dana@family.test",
                null,
                CSRF,
                NONCE);
        SignInPage unknown = new SignInPage(
                "Alder Ridge District",
                List.of(),
                "code",
                "nobody@a.test",
                null,
                CSRF,
                NONCE);

        String html = render("auth/sign_in.jte", known);
        String unknownHtml = render("auth/sign_in.jte", unknown);

        assertThat(html).startsWith("<!DOCTYPE html>");
        assertThat(html)
                .contains("class=\"h-auth-back\"")
                .contains("href=\"/sign-in\"")
                .contains("<h1 class=\"h-auth-title\">enter code</h1>")
                .contains("If <b>dana@family.test</b> matches an account on file, a six-digit code is on its way. It works once, for 10 minutes.")
                .containsPattern("<form[^>]*method=\"post\"[^>]*action=\"/sign-in/email/verify\"")
                .contains("name=\"email\" value=\"dana@family.test\"")
                .contains("name=\"code\"")
                .contains("inputmode=\"numeric\"")
                .contains("pattern=\"[0-9]{6}\"")
                .contains("name=\"_csrf\" value=\"test-csrf-token-123\"")
                .contains("Use a different email");
        assertThat(unknownHtml).isEqualTo(html.replace("dana@family.test", "nobody@a.test"));
        assertNoInlineCspViolations(html);
        assertThat(bannedWordsIn("sign_in(code)", html)).isEmpty();
    }

    @Test
    void verify2faRendersCodeEnrolAndRecoveryModesOnTwoPlaneShell() {
        SecondFactorPage codePage = new SecondFactorPage(
                "Alder Ridge District", "Carol Cedar", "code", null, null, List.of(),
                "That code did not work.", CSRF, NONCE);
        String codeHtml = render("auth/verify_2fa.jte", codePage);

        assertThat(codeHtml).startsWith("<!DOCTYPE html>");
        assertThat(codeHtml)
                .contains("/css/b3c.css")
                .contains("/css/auth.css")
                .contains("nonce=\"" + NONCE + "\"")
                .contains("viewBox=\"0 0 760 900\"")
                .contains("class=\"h-auth-back\"")
                .contains("href=\"/sign-in\"")
                .contains("<h1 class=\"h-auth-title\">second step</h1>")
                .contains("That code did not work.")
                .containsPattern("<form[^>]*method=\"post\"[^>]*action=\"/sign-in/verify-2fa\"")
                .contains("name=\"code\"")
                .contains("maxlength=\"16\"")
                .contains("name=\"_csrf\" value=\"test-csrf-token-123\"")
                .doesNotContain("data-totp-secret");
        assertNoInlineCspViolations(codeHtml);
        assertThat(bannedWordsIn("verify_2fa(code)", codeHtml)).isEmpty();

        SecondFactorPage enrolPage = new SecondFactorPage(
                "Alder Ridge District", "Carol Cedar", "enrol", "JBSWY3DPEHPK3PXP",
                "otpauth://totp/Hydrogen:carol@a.test?secret=JBSWY3DPEHPK3PXP", List.of(), null, CSRF, NONCE);
        String enrolHtml = render("auth/verify_2fa.jte", enrolPage);

        assertThat(enrolHtml)
                .contains("<h1 class=\"h-auth-title\">set up second step</h1>")
                .contains("data-totp-secret=\"JBSWY3DPEHPK3PXP\"")
                .contains("href=\"otpauth://totp/Hydrogen:carol@a.test?secret=JBSWY3DPEHPK3PXP\"")
                .containsPattern("<form[^>]*method=\"post\"[^>]*action=\"/sign-in/verify-2fa/enrol\"")
                .contains("Turn on and sign in");
        assertNoInlineCspViolations(enrolHtml);
        assertThat(bannedWordsIn("verify_2fa(enrol)", enrolHtml)).isEmpty();

        SecondFactorPage recoveryPage = new SecondFactorPage(
                "Alder Ridge District", "Carol Cedar", "recovery", null, null,
                List.of("abcd-efgh-ijkl", "mnop-qrst-uvwx"), null, CSRF, NONCE);
        String recoveryHtml = render("auth/verify_2fa.jte", recoveryPage);

        assertThat(recoveryHtml)
                .contains("<h1 class=\"h-auth-title\">save recovery codes</h1>")
                .contains("data-recovery-code>abcd-efgh-ijkl<")
                .contains("data-recovery-code>mnop-qrst-uvwx<")
                .contains("href=\"/\"");
        assertNoInlineCspViolations(recoveryHtml);
        assertThat(bannedWordsIn("verify_2fa(recovery)", recoveryHtml)).isEmpty();
    }

    @Test
    void allFourAuthSourceFilesContainZeroBannedWordsZeroShadowsAndZeroExternalUrls() throws IOException {
        List<Path> files = List.of(
                Path.of("src/main/jte/auth/sign_in.jte"),
                Path.of("src/main/jte/auth/verify_2fa.jte"),
                Path.of("src/main/resources/static/css/auth.css"),
                Path.of("src/main/resources/static/js/auth.js"));

        List<String> hits = new ArrayList<>();
        for (Path file : files) {
            assertThat(file).as("auth asset %s", file).isRegularFile();
            String content = Files.readString(file);
            hits.addAll(bannedWordsIn(file.toString(), content));
            assertThat(content).as("no external URLs in %s", file)
                    .doesNotContain("http://")
                    .doesNotContain("https://");
        }
        assertThat(hits).as("banned substrings across auth files").isEmpty();

        String css = Files.readString(Path.of("src/main/resources/static/css/auth.css"));
        assertThat(css)
                .doesNotContain("box-shadow")
                .doesNotContain("drop-shadow")
                .doesNotContain("gradient")
                .contains("border-radius: 50%")
                .contains(".dark-mode")
                .contains(".a11y-contrast")
                .contains("prefers-reduced-motion");
    }

    private static String render(String template, Object page) {
        StringOutput output = new StringOutput();
        JTE.render(template, Map.of("page", page), output);
        return output.toString();
    }

    private static void assertNoInlineCspViolations(String html) {
        assertThat(INLINE_STYLE.matcher(html).find()).as("no inline style attributes").isFalse();
        assertThat(INLINE_HANDLER.matcher(html).find()).as("no inline event handler attributes").isFalse();
    }

    private static List<String> bannedWordsIn(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return BANNED_WORDS.stream()
                .filter(word -> lower.contains(word.toLowerCase(Locale.ROOT)))
                .map(word -> where + " contains \"" + word + "\"")
                .toList();
    }
}
