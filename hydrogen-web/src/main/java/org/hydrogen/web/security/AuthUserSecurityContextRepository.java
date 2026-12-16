package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.ImpersonationState;
import org.springframework.security.core.context.DeferredSecurityContext;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.session.FindByIndexNameSessionRepository;

/**
 * Keeps the signed-in {@link AuthUser} in the HTTP session as one JSON attribute, instead of Spring Security's
 * Java-serialized {@code SecurityContextImpl}.
 *
 * <p>On load the user is honoured only on its own district's hosts and within the absolute maximum session
 * lifetime ({@code maxLifetime}), so background SSE keepalives cannot extend a session forever and a cookie
 * carried to another district's host is anonymous there.
 */
public final class AuthUserSecurityContextRepository implements SecurityContextRepository {

    public static final String AUTH_USER_ATTRIBUTE = "hydrogen.auth.user";
    /** Active admin impersonation ({@link ImpersonationState}); overlaid on the real admin's session. */
    public static final String IMPERSONATION_ATTRIBUTE = "hydrogen.auth.impersonation";
    /** The redeemed substitute Day Pass ({@link SubPassSession}); never present together with a signed-in user. */
    public static final String SUB_PASS_ATTRIBUTE = "hydrogen.sub.pass";
    public static final Duration DEFAULT_MAX_LIFETIME = Duration.ofHours(12);

    private final SecurityContextHolderStrategy holder = SecurityContextHolder.getContextHolderStrategy();
    private final Clock clock;
    private final Duration maxLifetime;

    public AuthUserSecurityContextRepository() {
        this(Clock.systemUTC(), DEFAULT_MAX_LIFETIME);
    }

    public AuthUserSecurityContextRepository(Clock clock, Duration maxLifetime) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.maxLifetime = Objects.requireNonNull(maxLifetime, "maxLifetime");
        if (maxLifetime.isNegative() || maxLifetime.isZero()) {
            throw new IllegalArgumentException("Session maxLifetime must be positive");
        }
    }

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
            Optional<AuthUser> user = currentUser(request, clock, maxLifetime);
            if (user.isPresent()) {
                Optional<ImpersonationState> impersonation = currentImpersonation(request, user.get(), clock);
                if (impersonation.isPresent()) {
                    context.setAuthentication(
                            new HydrogenAuthentication(impersonation.get().effectiveUser(), impersonation.get()));
                } else {
                    context.setAuthentication(new HydrogenAuthentication(user.get()));
                }
            } else {
                currentSubPass(request, clock).ifPresent(pass -> context.setAuthentication(new SubPassAuthentication(pass)));
            }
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
            if (authentication.impersonation().isPresent()) {
                // Keep the real administrator in AUTH_USER_ATTRIBUTE; only preserve the overlay state.
                session.setAttribute(IMPERSONATION_ATTRIBUTE, authentication.impersonation().get());
            } else {
                session.setAttribute(AUTH_USER_ATTRIBUTE, authentication.user());
                session.setAttribute(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME, authentication.getName());
            }
        } else if (context.getAuthentication() instanceof SubPassAuthentication pass) {
            HttpSession session = request.getSession(true);
            session.setAttribute(SUB_PASS_ATTRIBUTE, pass.session());
            session.setAttribute(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME, pass.getName());
        } else if (context.getAuthentication() == null) {
            HttpSession session = request.getSession(false);
            if (session != null) {
                session.removeAttribute(AUTH_USER_ATTRIBUTE);
                session.removeAttribute(IMPERSONATION_ATTRIBUTE);
                session.removeAttribute(SUB_PASS_ATTRIBUTE);
                session.removeAttribute(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME);
            }
        }
    }

    @Override
    public boolean containsContext(HttpServletRequest request) {
        return currentUser(request, clock, maxLifetime).isPresent() || currentSubPass(request, clock).isPresent();
    }

    public static void startImpersonation(HttpSession session, ImpersonationState state) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(state, "state");
        session.setAttribute(IMPERSONATION_ATTRIBUTE, state);
    }

    public static Optional<ImpersonationState> clearImpersonation(HttpSession session) {
        if (session == null) {
            return Optional.empty();
        }
        Object raw = session.getAttribute(IMPERSONATION_ATTRIBUTE);
        session.removeAttribute(IMPERSONATION_ATTRIBUTE);
        return raw instanceof ImpersonationState state ? Optional.of(state) : Optional.empty();
    }

    public static Optional<ImpersonationState> peekImpersonation(HttpServletRequest request) {
        HttpSession session = request == null ? null : request.getSession(false);
        Optional<TenantDescriptor> tenant = TenantContext.current();
        if (session == null || tenant.isEmpty()) {
            return Optional.empty();
        }
        if (session.getAttribute(IMPERSONATION_ATTRIBUTE) instanceof ImpersonationState state
                && state.districtSlug().equals(tenant.get().slug())) {
            return Optional.of(state);
        }
        return Optional.empty();
    }

    /** Returns the real signed-in {@link AuthUser} from the HTTP session (never replaced by impersonation). */
    public static Optional<AuthUser> realUser(HttpServletRequest request) {
        return currentUser(request);
    }

    static Optional<ImpersonationState> currentImpersonation(
            HttpServletRequest request, AuthUser realUser, Clock clock) {
        HttpSession session = request.getSession(false);
        Optional<TenantDescriptor> tenant = TenantContext.current();
        if (session == null || tenant.isEmpty() || realUser == null) {
            return Optional.empty();
        }
        Object raw = session.getAttribute(IMPERSONATION_ATTRIBUTE);
        if (raw == null) {
            return Optional.empty();
        }
        if (!(raw instanceof ImpersonationState state)
                || !state.districtSlug().equals(tenant.get().slug())
                || state.realUserId() != realUser.userId()) {
            session.removeAttribute(IMPERSONATION_ATTRIBUTE);
            return Optional.empty();
        }
        if (clock.instant().isAfter(state.expiresAt())) {
            session.removeAttribute(IMPERSONATION_ATTRIBUTE);
            return Optional.empty();
        }
        return Optional.of(state);
    }

    static Optional<AuthUser> currentUser(HttpServletRequest request) {
        return currentUser(request, Clock.systemUTC(), DEFAULT_MAX_LIFETIME);
    }

    static Optional<AuthUser> currentUser(HttpServletRequest request, Clock clock, Duration maxLifetime) {
        HttpSession session = request.getSession(false);
        Optional<TenantDescriptor> tenant = TenantContext.current();
        if (session == null || tenant.isEmpty()) {
            return Optional.empty();
        }
        if (!(session.getAttribute(AUTH_USER_ATTRIBUTE) instanceof AuthUser user)
                || !user.districtSlug().equals(tenant.get().slug())) {
            return Optional.empty();
        }
        if (user.signedInAt() != null && clock.instant().isAfter(user.signedInAt().plus(maxLifetime))) {
            session.invalidate();
            return Optional.empty();
        }
        return Optional.of(user);
    }

    /**
     * The redeemed Day Pass of this session, honoured only on its own district's hosts and until the pass's own
     * {@code expiresAt}. An expired one ends the session. (Live revocation is {@link SubPassValidationFilter}'s job.)
     */
    static Optional<SubPassSession> currentSubPass(HttpServletRequest request, Clock clock) {
        HttpSession session = request.getSession(false);
        Optional<TenantDescriptor> tenant = TenantContext.current();
        if (session == null || tenant.isEmpty()) {
            return Optional.empty();
        }
        if (!(session.getAttribute(SUB_PASS_ATTRIBUTE) instanceof SubPassSession pass)
                || !pass.districtSlug().equals(tenant.get().slug())) {
            return Optional.empty();
        }
        if (!clock.instant().isBefore(pass.expiresAt())) {
            session.invalidate();
            return Optional.empty();
        }
        return Optional.of(pass);
    }
}