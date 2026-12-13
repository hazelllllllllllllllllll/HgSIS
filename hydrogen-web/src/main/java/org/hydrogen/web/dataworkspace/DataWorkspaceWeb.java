package org.hydrogen.web.dataworkspace;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/** Shared web helpers for the Data Workspace controller (works on both {@code web} and {@code reporting} roles). */
@Component
@ConditionalOnDataWorkspaceRole
public class DataWorkspaceWeb {

    private static final Map<String, String> NOTICES = Map.of(
            "saved", "Query saved.",
            "deleted", "Saved query deleted.");

    private final TenantPoolManager pools;

    public DataWorkspaceWeb(TenantPoolManager pools) {
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    public TenantDescriptor tenant() {
        return TenantContext.requireCurrent();
    }

    public DataSource ds() {
        return pools.primaryFor(tenant());
    }

    public void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.addHeader(HttpHeaders.VARY, "Cookie");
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

    public ModelAndView page(String view, Map<String, Object> model) {
        return new ModelAndView(view, model);
    }

    public ModelAndView withStatus(String view, Map<String, Object> model, HttpStatus status) {
        return new ModelAndView(view, model, status);
    }

    public ModelAndView redirect(String path) {
        RedirectView view = new RedirectView(URI.create(path).toString(), true, false, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(view);
    }
}
