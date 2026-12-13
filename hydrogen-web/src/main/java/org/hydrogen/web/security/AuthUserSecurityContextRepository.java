package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.util.Optional;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.domain.auth.AuthUser;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.security.core.context.DeferredSecurityContext;
import java.util.function.Supplier;

/**
 * Keeps the signed-in {@link AuthUser} in the HTTP session as one JSON attribute, instead of Spring Security's
 * Java-serialized {@code SecurityContextImpl}.
 *
 * <p>On load the user is honoured only on its own district's hosts: a session that somehow reaches another
 * district (a shared parent cookie domain, a copied cookie) is anonymous there. Saving a
 * {@link HydrogenAuthentication} stores its user and the principal index Spring Session uses to find a user's
 * sessions; saving an empty context removes it. Any other authentication (such as the OIDC token Spring Security
 * builds before Hydrogen has mapped it to a user) is never stored.
 */
public final class AuthUserSecurityContextRepository implements SecurityContextRepository {

    public static final String AUTH_USER_ATTRIBUTE = "hydrogen.auth.user";

    private final SecurityContextHolderStrategy holder = SecurityContextHolder.getContextHolderStrategy();

    /** Still abstract in {@link SecurityContextRepository}; Spring Security itself calls the deferred form. */
    @Override
    @SuppressWarnings("deprecation")
    public SecurityContext loadContext(org.springframework.security.web.context.HttpRequestResponseHolder requestResponseHolder) {
        return loadDeferredContext(requestResponseHolder.getRequest()).get();
    }

    @Override
    public DeferredSecurityContext loadDeferredContext(HttpServletRequest request) {
        Supplier<SecurityContext> supplier = () -> {
            SecurityContext context = holder.createEmptyContext();
            currentUser(request).ifPresent(user -> context.setAuthentication(new HydrogenAuthentication(user)));
            return context;
        };
        return new DeferredSecurityContext() {
            private SecurityContext loaded;

            @Override
            public SecurityContext get() {
                if (loaded == null) {
                    loaded = supplier.get();
                }
                return loaded;
            }

            @Override
            public boolean isGenerated() {
                return get().getAuthentication() == null;
            }
        };
    }

    @Override
    public void saveContext(SecurityContext context, HttpServletRequest request, HttpServletResponse response) {
        if (context.getAuthentication() instanceof HydrogenAuthentication authentication) {
            HttpSession session = request.getSession(true);
            session.setAttribute(AUTH_USER_ATTRIBUTE, authentication.user());
            session.setAttribute(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME, authentication.getName());
        } else if (context.getAuthentication() == null) {
            HttpSession session = request.getSession(false);
            if (session != null) {
                session.removeAttribute(AUTH_USER_ATTRIBUTE);
                session.removeAttribute(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME);
            }
        }
    }

    @Override
    public boolean containsContext(HttpServletRequest request) {
        return currentUser(request).isPresent();
    }

    static Optional<AuthUser> currentUser(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        Optional<TenantDescriptor> tenant = TenantContext.current();
        if (session == null || tenant.isEmpty()) {
            return Optional.empty();
        }
        return session.getAttribute(AUTH_USER_ATTRIBUTE) instanceof AuthUser user
                        && user.districtSlug().equals(tenant.get().slug())
                ? Optional.of(user)
                : Optional.empty();
    }
}
