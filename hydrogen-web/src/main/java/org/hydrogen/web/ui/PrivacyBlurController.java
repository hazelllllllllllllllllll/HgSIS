package org.hydrogen.web.ui;

import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * {@code POST /ui/privacy-blur}: turns Privacy Blur on or off by setting or clearing the
 * {@value PrivacyBlurFilter#COOKIE_NAME} cookie, then sends the browser back to the page it came from.
 *
 * <p>It is an ordinary form post so it works with script off; {@code hydrogen_shell.js} only makes the
 * same change without a page load. The cookie is not {@code HttpOnly}, because that script reads and sets
 * it too, and it is a display preference with no student data in it. It is a session cookie.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint(reason = "UI preference cookie")
public class PrivacyBlurController {

    private static final String HOME = "/";
    private static final int MAX_NEXT_LENGTH = 2000;

    @PostMapping("/ui/privacy-blur")
    public ResponseEntity<Void> toggle(
            @RequestParam(name = "blur", defaultValue = "off") String blur,
            @RequestParam(name = "next", defaultValue = HOME) String next) {
        ResponseCookie.ResponseCookieBuilder cookie = ResponseCookie.from(PrivacyBlurFilter.COOKIE_NAME, "")
                .path("/")
                .sameSite("Lax")
                .httpOnly(false);
        cookie = "on".equals(blur) ? cookie.value(PrivacyBlurFilter.BLURRED_VALUE) : cookie.maxAge(0);
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .header(HttpHeaders.SET_COOKIE, cookie.build().toString())
                .header(HttpHeaders.LOCATION, localPathOrHome(next))
                .build();
    }

    /**
     * {@code next} comes from the client, so only a path on this site is followed: it starts with one
     * slash, and has no backslash (some browsers read {@code /\host} as {@code //host}) or control
     * character. Anything else goes home.
     */
    static String localPathOrHome(String next) {
        if (next == null || next.length() > MAX_NEXT_LENGTH || !next.startsWith("/") || next.startsWith("//")) {
            return HOME;
        }
        for (int i = 0; i < next.length(); i++) {
            char c = next.charAt(i);
            if (c == '\\' || c < 0x20 || c == 0x7f) {
                return HOME;
            }
        }
        return next;
    }
}
