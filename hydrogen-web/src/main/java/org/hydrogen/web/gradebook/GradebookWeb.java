package org.hydrogen.web.gradebook;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.grading.gradebook.GradebookCalculator;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.View;

/**
 * Shared request, tenant, cache-header, flash-notice, and parsing helpers for gradebook web controllers.
 */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class GradebookWeb {

    static final String NOTICE_ATTRIBUTE = "hydrogen.gradebook.notice";

    private final TenantPoolManager pools;

    public GradebookWeb(TenantPoolManager pools) {
        this.pools = pools;
    }

    TenantDescriptor tenant() {
        return TenantContext.requireCurrent();
    }

    DataSource ds() {
        return pools.primaryFor(tenant());
    }

    void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        // Add, never overwrite: another filter may already vary on Accept-Encoding or Origin.
        boolean variesOnCookie = response.getHeaders(HttpHeaders.VARY).stream()
                .anyMatch(v -> v != null && v.toLowerCase(Locale.ROOT).contains("cookie"));
        if (!variesOnCookie) {
            response.addHeader(HttpHeaders.VARY, "Cookie");
        }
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

    static void flashNotice(HttpServletRequest request, String notice) {
        if (notice != null && !notice.isBlank()) {
            request.getSession(true).setAttribute(NOTICE_ATTRIBUTE, notice);
        }
    }

    static String takeNotice(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object notice = session.getAttribute(NOTICE_ATTRIBUTE);
        if (notice != null) {
            session.removeAttribute(NOTICE_ATTRIBUTE);
        }
        return notice instanceof String s ? s : null;
    }

    ModelAndView page(String view, Map<String, Object> model) {
        return new ModelAndView(view, model);
    }

    ModelAndView page(String view, Map<String, Object> model, HttpStatus status) {
        return new ModelAndView(view, model, status);
    }

    ModelAndView redirect(String path) {
        String target = URI.create(path).toString();
        if (!target.startsWith("/") || target.startsWith("//")) {
            throw new IllegalArgumentException("Gradebook redirects stay on this site: " + path);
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

    static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    static Long parsePositiveLongOrNull(String raw) {
        String c = clean(raw);
        if (c == null) {
            return null;
        }
        try {
            long parsed = Long.parseLong(c);
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static Integer parseIntOrNull(String raw) {
        String c = clean(raw);
        if (c == null) {
            return null;
        }
        try {
            return Integer.valueOf(c);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Parses a form decimal with the domain's bounds: at most 32 characters (checked before parsing), plain
     * digits/sign/point only (no scientific notation), and bounded scale and integer digits. Returns {@code null}
     * for anything else, so {@code 1e20000000} can never reach {@code setScale}.
     */
    static BigDecimal parseDecimalOrNull(String raw) {
        if (raw == null || raw.length() > GradebookCalculator.MAX_INPUT_CHARS) {
            return null;
        }
        String c = clean(raw);
        if (c == null) {
            return null;
        }
        try {
            return GradebookCalculator.parseBoundedDecimal(c);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static LocalDate parseDateOrNull(String raw) {
        String c = clean(raw);
        if (c == null) {
            return null;
        }
        try {
            return LocalDate.parse(c);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static Instant parseInstantOrNull(String raw) {
        String c = clean(raw);
        if (c == null) {
            return null;
        }
        try {
            return Instant.parse(c);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static boolean ticked(String raw) {
        if (raw == null) {
            return false;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        return v.equals("on") || v.equals("true") || v.equals("yes") || v.equals("1");
    }

    static boolean wantsJson(HttpServletRequest request) {
        String contentType = request.getContentType();
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("application/json")) {
            return true;
        }
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        return accept != null && accept.toLowerCase(Locale.ROOT).contains("application/json");
    }

    static String normalizeTab(String raw) {
        String c = clean(raw);
        if (c == null) {
            return "scores";
        }
        return switch (c.toLowerCase(Locale.ROOT)) {
            case "categories" -> "categories";
            case "marks" -> "marks";
            default -> "scores";
        };
    }

    static String sectionUrl(long sectionId, Long gradingPeriodId, String tab) {
        StringBuilder sb = new StringBuilder("/gradebook/sections/").append(sectionId);
        boolean first = true;
        if (gradingPeriodId != null && gradingPeriodId > 0) {
            sb.append(first ? "?" : "&").append("gradingPeriodId=").append(gradingPeriodId);
            first = false;
        }
        if (tab != null && !tab.equals("scores")) {
            sb.append(first ? "?" : "&").append("tab=").append(tab);
        }
        return sb.toString();
    }
}
