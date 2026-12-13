package org.hydrogen.web.attendance;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.View;

/**
 * Shared request, tenant, response-header, and form helpers for attendance controllers.
 */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class AttendanceWeb {

    /**
     * Session attributes holding the one-shot notice shown after a redirect, one per page, so a desk notice that names
     * a student can never come up on a class sheet that happens to load first. Plain Strings: sessions are JSON.
     */
    static final String NOTICE_ATTRIBUTE = "hydrogen.attendance.notice.";

    /** The pages a notice can be kept for. */
    enum NoticePage { SHEET, DESK, EXCUSES }

    /** Cookie remembering, per signed-in user, that they turned on SIS IDs on the class sheet. */
    static final String SHOW_IDS_COOKIE = "HY_ATT_SHOW_IDS";

    private final TenantPoolManager pools;

    public AttendanceWeb(TenantPoolManager pools) {
        this.pools = pools;
    }

    /**
     * Keeps {@code notice} for the next page this browser loads, instead of putting it in the redirect's query
     * string, where a student's name or ID would land in browser history, proxy logs and the access log.
     */
    static void flashNotice(HttpServletRequest request, NoticePage page, String notice) {
        if (notice != null && !notice.isBlank()) {
            request.getSession(true).setAttribute(NOTICE_ATTRIBUTE + page.name().toLowerCase(java.util.Locale.ROOT), notice);
        }
    }

    /** The notice kept by {@link #flashNotice} for {@code page}, removed so it shows once. */
    static String takeNotice(HttpServletRequest request, NoticePage page) {
        jakarta.servlet.http.HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        String key = NOTICE_ATTRIBUTE + page.name().toLowerCase(java.util.Locale.ROOT);
        Object notice = session.getAttribute(key);
        if (notice != null) {
            session.removeAttribute(key);
        }
        return notice instanceof String s ? s : null;
    }

    /** Whether this user turned on SIS IDs on the class sheet (the cookie names the user it was set for). */
    static boolean showIdsOn(HttpServletRequest request, long actor) {
        jakarta.servlet.http.Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return false;
        }
        for (jakarta.servlet.http.Cookie c : cookies) {
            if (SHOW_IDS_COOKIE.equals(c.getName()) && Long.toString(actor).equals(c.getValue())) {
                return true;
            }
        }
        return false;
    }

    static void setShowIds(HttpServletRequest request, HttpServletResponse response, long actor, boolean on) {
        jakarta.servlet.http.Cookie cookie = new jakarta.servlet.http.Cookie(SHOW_IDS_COOKIE, on ? Long.toString(actor) : "");
        cookie.setPath("/attendance");
        cookie.setHttpOnly(true);
        cookie.setSecure(request.isSecure());
        cookie.setMaxAge(on ? 60 * 60 * 24 * 365 : 0);
        cookie.setAttribute("SameSite", "Lax");
        response.addCookie(cookie);
    }

    TenantDescriptor tenant() {
        return TenantContext.requireCurrent();
    }

    DataSource ds() {
        return pools.primaryFor(tenant());
    }

    void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    static Long actorOrNull(HttpServletRequest request) {
        return request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0
                ? id.longValue()
                : null;
    }

    static long actor(HttpServletRequest request) {
        Long actor = actorOrNull(request);
        if (actor == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
        }
        return actor;
    }

    ModelAndView page(String view, Map<String, Object> model) {
        return new ModelAndView(view, model);
    }

    ModelAndView refused(String view, Map<String, Object> model) {
        return new ModelAndView(view, model, HttpStatus.UNPROCESSABLE_ENTITY);
    }

    /**
     * A 303 to {@code path} on this site. The Location header is written as given, never through
     * {@code encodeRedirectURL}, so the servlet container cannot add {@code ;jsessionid=...} to it when the browser
     * has not sent a session cookie yet (a notice kept in the session creates one).
     */
    ModelAndView redirect(String path) {
        String target = URI.create(path).toString();
        if (!target.startsWith("/") || target.startsWith("//")) {
            throw new IllegalArgumentException("Attendance redirects stay on this site: " + path);
        }
        View view = (model, request, response) -> {
            response.setStatus(HttpStatus.SEE_OTHER.value());
            response.setHeader(HttpHeaders.LOCATION, request.getContextPath() + target);
        };
        return new ModelAndView(view);
    }

    static Map<String, Object> model() {
        return new LinkedHashMap<>();
    }

    static LocalDate parseDateOrDefault(String raw, LocalDate fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            return fallback;
        }
    }

    static LocalDate parseDateOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static LocalTime parseTimeOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalTime.parse(raw.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static Long parseLongOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static Integer parseIntOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static boolean ticked(String raw) {
        if (raw == null) {
            return false;
        }
        String v = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return v.equals("on") || v.equals("true") || v.equals("yes") || v.equals("1");
    }

    static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }

    static boolean wantsJson(HttpServletRequest request) {
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        return accept != null && accept.contains("application/json");
    }
}
