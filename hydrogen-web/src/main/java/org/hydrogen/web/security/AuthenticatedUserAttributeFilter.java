package org.hydrogen.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.ImpersonationService;
import org.hydrogen.domain.auth.ImpersonationState;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts the signed-in user's id in {@link AccessLogInterceptor#USER_ID_ATTRIBUTE}, and when admin
 * impersonation is active also sets {@link AccessLogInterceptor#IMPERSONATED_BY_USER_ID_ATTRIBUTE}
 * and {@link #IMPERSONATION_STATE_ATTRIBUTE}, so every FERPA access-log row records both actors.
 */
public final class AuthenticatedUserAttributeFilter extends OncePerRequestFilter {

    /** Request attribute holding the active {@link ImpersonationState} when impersonating. */
    public static final String IMPERSONATION_STATE_ATTRIBUTE = "hydrogenImpersonationState";

    /** Request attribute indicating whether the current signed-in user may open the View As screen. */
    public static final String CAN_IMPERSONATE_ATTRIBUTE = "canImpersonate";

    private final TenantPoolManager pools;
    private final ImpersonationService impersonationService;

    public AuthenticatedUserAttributeFilter() {
        this(null, null);
    }

    public AuthenticatedUserAttributeFilter(TenantPoolManager pools, ImpersonationService impersonationService) {
        this.pools = pools;
        this.impersonationService = impersonationService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (authentication instanceof HydrogenAuthentication hydrogen) {
            request.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, hydrogen.user().userId());
            Optional<ImpersonationState> impersonation = hydrogen.impersonation();
            if (impersonation.isPresent()) {
                ImpersonationState state = impersonation.get();
                request.setAttribute(AccessLogInterceptor.IMPERSONATED_BY_USER_ID_ATTRIBUTE, state.realUserId());
                request.setAttribute(IMPERSONATION_STATE_ATTRIBUTE, state);
                request.setAttribute(CAN_IMPERSONATE_ATTRIBUTE, Boolean.FALSE);
            } else {
                request.setAttribute(CAN_IMPERSONATE_ATTRIBUTE, canUserImpersonate(hydrogen.user().userId()));
            }
        }
        chain.doFilter(request, response);
    }

    private boolean canUserImpersonate(long userId) {
        if (pools == null || impersonationService == null || userId <= 0) {
            return false;
        }
        Optional<TenantDescriptor> tenant = TenantContext.current();
        if (tenant.isEmpty()) {
            return false;
        }
        try {
            return impersonationService.canImpersonate(pools.primaryFor(tenant.get()), userId);
        } catch (RuntimeException ignored) {
            return false;
        }
    }
}
