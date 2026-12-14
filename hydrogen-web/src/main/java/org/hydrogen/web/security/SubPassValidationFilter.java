package org.hydrogen.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.substitute.SubstituteDayPassService;
import org.hydrogen.domain.substitute.SubstituteModels.PassState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The live check of a Day Pass session, on every request that carries a {@link SubPassAuthentication}: a primary-key
 * lookup of the pass and its assignment plus the {@code substitutes} module switch.
 *
 * <p>Revocation, expiry, an assignment that is no longer active, a session that is no longer the pass's active one
 * (the pass was redeemed on another device) and a disabled module all end the session on the very next request: the
 * HTTP session is invalidated, the security context cleared, and a browser is sent to {@code /sub?expired=1} (a script
 * or XHR gets {@code 401}). A database failure fails closed the same way. Requests that carry no Day Pass are not
 * touched.
 */
public final class SubPassValidationFilter extends OncePerRequestFilter {

    /** Request attribute holding the Day Pass id, for FERPA access-log attribution ({@code user_id} stays null). */
    public static final String PASS_ID_ATTRIBUTE = "org.hydrogen.web.audit.AccessLogInterceptor.SUB_PASS_ID";

    private static final Logger log = LoggerFactory.getLogger(SubPassValidationFilter.class);

    private final TenantPoolManager pools;
    private final SubstituteDayPassService passes;

    public SubPassValidationFilter(TenantPoolManager pools, SubstituteDayPassService passes) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.passes = Objects.requireNonNull(passes, "passes");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (!(authentication instanceof SubPassAuthentication pass)) {
            chain.doFilter(request, response);
            return;
        }
        PassState state;
        try {
            TenantDescriptor tenant = TenantContext.current().orElse(null);
            HttpSession session = request.getSession(false);
            if (tenant == null || session == null) {
                state = PassState.invalid("no_session");
            } else {
                DataSource ds = pools.primaryFor(tenant);
                state = passes.validate(ds, pass.session().passId(), session.getId());
            }
        } catch (RuntimeException e) {
            log.error("Day Pass validation failed; failing closed for pass {}", pass.session().passId(), e);
            state = PassState.invalid("error");
        }
        if (!state.valid()) {
            terminate(request, response);
            return;
        }
        request.setAttribute(PASS_ID_ATTRIBUTE, pass.session().passId());
        chain.doFilter(request, response);
    }

    private static void terminate(HttpServletRequest request, HttpServletResponse response) throws IOException {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        response.setHeader("Cache-Control", "private, no-store");
        if (isScript(request)) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
        } else {
            response.sendRedirect(request.getContextPath() + "/sub?expired=1");
        }
    }

    private static boolean isScript(HttpServletRequest request) {
        if ("XMLHttpRequest".equalsIgnoreCase(request.getHeader("X-Requested-With"))) {
            return true;
        }
        String accept = request.getHeader("Accept");
        return accept != null && !accept.contains("text/html") && !accept.contains("*/*");
    }
}
