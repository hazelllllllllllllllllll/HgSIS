package org.hydrogen.web.audit;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Objects;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.audit.AccessLogEntry;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Writes one {@code access_log_entries} row for every request to an {@link AuditsStudentAccess} handler,
 * into the database of the district the request belongs to.
 *
 * <p>The row is written in {@code afterCompletion}, once the status is final, so a refused (4xx) or failed
 * (5xx) attempt on student data is on record as well as a served one. The query string is not recorded: it
 * can carry student data.
 *
 * <p>The district is read in {@code preHandle}, on the request thread, and kept on the request; a request
 * with no district bound is refused before the handler runs. Who asked is the {@link Long}
 * (or other {@link Number}) in the request attribute {@link #USER_ID_ATTRIBUTE}, which sign-in sets; it is
 * null until then.
 *
 * <p>If the row cannot be written the failure is logged at error level and the response, which may already
 * be on its way, is left as it is.
 */
public class AccessLogInterceptor implements HandlerInterceptor {

    /** Request attribute the sign-in layer sets to the signed-in user's id. */
    public static final String USER_ID_ATTRIBUTE = AccessLogInterceptor.class.getName() + ".USER_ID";

    /** Request attribute set to the real administrator's user id when a request runs under impersonation. */
    public static final String IMPERSONATED_BY_USER_ID_ATTRIBUTE =
            AccessLogInterceptor.class.getName() + ".IMPERSONATED_BY_USER_ID";

    private static final String PENDING_ATTRIBUTE = AccessLogInterceptor.class.getName() + ".PENDING";
    private static final Logger log = LoggerFactory.getLogger(AccessLogInterceptor.class);

    private record Pending(TenantDescriptor tenant, String action) {}

    private final AccessLogRepository repository;
    private final TenantPoolManager pools;

    public AccessLogInterceptor(AccessLogRepository repository, TenantPoolManager pools) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (request.getDispatcherType() == DispatcherType.ERROR
                || !(handler instanceof HandlerMethod method)
                || request.getAttribute(PENDING_ATTRIBUTE) != null) {
            return true; // error dispatch, not a controller, or the second pass of an async request
        }
        AuditsStudentAccess audits = AuditMarkers.of(method).audits();
        if (audits == null) {
            return true;
        }
        if (audits.action().isBlank() || audits.action().length() > AccessLogEntry.MAX_ACTION_LENGTH) {
            throw new IllegalStateException("@AuditsStudentAccess on " + method.getShortLogMessage()
                    + " needs an action of 1-" + AccessLogEntry.MAX_ACTION_LENGTH + " characters");
        }
        request.setAttribute(PENDING_ATTRIBUTE, new Pending(TenantContext.requireCurrent(), audits.action()));
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        if (request.getDispatcherType() == DispatcherType.ERROR) {
            return;
        }
        Object attr = request.getAttribute(PENDING_ATTRIBUTE);
        request.removeAttribute(PENDING_ATTRIBUTE);
        if (!(attr instanceof Pending pending)) {
            return;
        }
        // An exception nobody handled has not yet turned into a 500 on the response.
        int status = ex != null && response.getStatus() < 400 ? HttpServletResponse.SC_INTERNAL_SERVER_ERROR : response.getStatus();
        String path = pathOf(request);
        try {
            repository.record(
                    pools.primaryFor(pending.tenant()),
                    new AccessLogEntry(
                            userIdOf(request),
                            pending.tenant().slug(),
                            pending.action(),
                            path,
                            status,
                            impersonatedByUserIdOf(request)));
        } catch (RuntimeException e) {
            log.error("FERPA access log row NOT written: district={} action={} path={} status={}",
                    pending.tenant().slug(), pending.action(), path, status, e);
        }
    }

    private static Long userIdOf(HttpServletRequest request) {
        return request.getAttribute(USER_ID_ATTRIBUTE) instanceof Number id ? id.longValue() : null;
    }

    private static Long impersonatedByUserIdOf(HttpServletRequest request) {
        return request.getAttribute(IMPERSONATED_BY_USER_ID_ATTRIBUTE) instanceof Number id ? id.longValue() : null;
    }

    /** The request URI without path parameters such as {@code ;jsessionid=...}, and without the query. */
    private static String pathOf(HttpServletRequest request) {
        return request.getRequestURI().replaceAll(";[^/]*", "");
    }
}
