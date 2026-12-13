package org.hydrogen.web.transcripts;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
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
 * Shared request, tenant, response-header, session flash-notice, and parsing helpers for transcript controllers.
 */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class TranscriptWeb {

    static final String NOTICE_ATTRIBUTE = "hydrogen.transcripts.notice.";

    enum NoticePage { STUDENT, POSTING }

    private final TenantPoolManager pools;

    public TranscriptWeb(TenantPoolManager pools) {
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

    static void flashNotice(HttpServletRequest request, NoticePage page, String notice) {
        if (notice != null && !notice.isBlank()) {
            request.getSession(true)
                    .setAttribute(NOTICE_ATTRIBUTE + page.name().toLowerCase(Locale.ROOT), notice);
        }
    }

    static String takeNotice(HttpServletRequest request, NoticePage page) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        String key = NOTICE_ATTRIBUTE + page.name().toLowerCase(Locale.ROOT);
        Object notice = session.getAttribute(key);
        if (notice != null) {
            session.removeAttribute(key);
        }
        return notice instanceof String s ? s : null;
    }

    ModelAndView page(String view, Map<String, Object> model) {
        return new ModelAndView(view, model);
    }

    ModelAndView refused(String view, Map<String, Object> model) {
        return new ModelAndView(view, model, HttpStatus.UNPROCESSABLE_ENTITY);
    }

    ModelAndView redirect(String path) {
        String target = URI.create(path).toString();
        if (!target.startsWith("/") || target.startsWith("//")) {
            throw new IllegalArgumentException("Transcript redirects stay on this site: " + path);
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
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }

    static Long parseLongOrNull(String raw) {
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

    static BigDecimal parseDecimalOrNull(String raw) {
        String c = clean(raw);
        if (c == null) {
            return null;
        }
        try {
            return new BigDecimal(c);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Enter a valid decimal number: " + raw);
        }
    }

    static String safeFilenamePart(String raw, long fallbackId) {
        String cleaned = raw == null || raw.isBlank() ? Long.toString(fallbackId) : raw.trim();
        String safe = cleaned.replaceAll("[^a-zA-Z0-9._-]", "_");
        return safe.isEmpty() ? Long.toString(fallbackId) : safe;
    }
}
