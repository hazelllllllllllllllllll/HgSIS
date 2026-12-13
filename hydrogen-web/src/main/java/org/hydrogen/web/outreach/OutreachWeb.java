package org.hydrogen.web.outreach;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Shared web helpers for family outreach routes: district datasource lookup, FERPA {@code no-store} headers,
 * signed-in actor extraction, timestamp formatting, and form parsing.
 */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class OutreachWeb {

    private static final DateTimeFormatter LOCAL_TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z", Locale.US);

    private static final Map<String, String> NOTICES = Map.of(
            "broadcast_launched", "Broadcast queued for compliance-checked delivery.",
            "callout_launched", "Unexcused attendance callout run recorded and queued.",
            "opt_out_saved", "Contact opt-out saved to the compliance ledger.",
            "opt_out_revoked", "Contact opt-out revoked; destination may receive standard outreach again.");

    private final TenantPoolManager pools;
    private final OutreachSettings settings;

    public OutreachWeb(TenantPoolManager pools, OutreachSettings settings) {
        this.pools = pools;
        this.settings = settings;
    }

    public TenantDescriptor tenant() {
        return TenantContext.requireCurrent();
    }

    public DataSource ds() {
        return pools.primaryFor(tenant());
    }

    public OutreachSettings settings() {
        return settings;
    }

    public void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    public static long actor(HttpServletRequest request) {
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    public static String noticeText(String code) {
        return code == null ? null : NOTICES.get(code);
    }

    public String formatInstant(Instant instant) {
        if (instant == null) {
            return "Not on file";
        }
        ZoneId zone = settings.zone();
        return LOCAL_TS_FMT.format(instant.atZone(zone));
    }

    public ModelAndView page(String view, Map<String, Object> model) {
        return new ModelAndView(view, model);
    }

    public ModelAndView refused(String view, Map<String, Object> model) {
        return new ModelAndView(view, model, HttpStatus.UNPROCESSABLE_CONTENT);
    }

    public ModelAndView redirect(String path) {
        RedirectView view = new RedirectView(URI.create(path).toString(), true, false, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(view);
    }

    public static Map<String, Object> model() {
        return new LinkedHashMap<>();
    }

    public static String field(Map<String, String> form, String name) {
        String val = form.get(name);
        return val == null ? "" : val.trim();
    }

    public static String fieldOrNull(Map<String, String> form, String name) {
        String val = field(form, name);
        return val.isEmpty() ? null : val;
    }

    public static Long longOrNull(Map<String, String> form, String name, List<Problem> problems, String label) {
        String val = field(form, name);
        if (val.isEmpty()) {
            return null;
        }
        try {
            return Long.valueOf(val);
        } catch (NumberFormatException e) {
            problems.add(Problem.of(name, "Choose a valid " + label + "."));
            return null;
        }
    }

    public static List<OutreachChannel> parseChannels(
            HttpServletRequest request,
            Map<String, String> form,
            List<OutreachChannel> defaultWhenAbsent,
            List<Problem> problems) {
        Set<OutreachChannel> parsed = new LinkedHashSet<>();
        String[] rawValues = request.getParameterValues("channels");
        if (rawValues != null && rawValues.length > 0) {
            for (String raw : rawValues) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                for (String token : raw.split(",")) {
                    if (token.isBlank()) {
                        continue;
                    }
                    try {
                        parsed.add(OutreachChannel.fromString(token));
                    } catch (IllegalArgumentException ex) {
                        problems.add(Problem.of("channels", "Unsupported channel: " + token.trim()));
                    }
                }
            }
        } else {
            for (OutreachChannel candidate : OutreachChannel.values()) {
                String checkbox = field(form, "channel_" + candidate.dbValue());
                if ("1".equals(checkbox) || "on".equalsIgnoreCase(checkbox) || "true".equalsIgnoreCase(checkbox)) {
                    parsed.add(candidate);
                }
            }
        }
        if (parsed.isEmpty() && defaultWhenAbsent != null) {
            return defaultWhenAbsent;
        }
        return new ArrayList<>(parsed);
    }
}
