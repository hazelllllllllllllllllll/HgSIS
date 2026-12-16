package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.PendingSignIn;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * The two session states sign-in moves through: a {@link PendingSignIn} (first factor proved, second still owed),
 * then a finished {@link AuthUser}. Both changes move to a new session (a new id and no CSRF token), so neither an
 * id nor a token planted before sign-in is any use after it (the OIDC path gets the same from Spring Security's session
 * strategies).
 */
public final class SignInSessions {

    /** Session attribute holding the {@link PendingSignIn}. */
    public static final String PENDING_ATTRIBUTE = "hydrogen.auth.pending";

    /**
     * NIST SP 800-63B Rev 4 AAL3 idle session timeout (15 minutes = 900 seconds) enforced for
     * privileged and Tier-3 role holders.
     */
    public static final int PRIVILEGED_IDLE_TIMEOUT_SECONDS = 900;

    private final SecurityContextRepository contexts;
    private final Clock clock;
    private final SecurityContextHolderStrategy holder = SecurityContextHolder.getContextHolderStrategy();
    private volatile TenantPoolManager pools;
    private volatile AuthIdentityRepository identities;

    public SignInSessions(SecurityContextRepository contexts, Clock clock) {
        this(contexts, clock, null, null);
    }

    public SignInSessions(
            SecurityContextRepository contexts,
            Clock clock,
            TenantPoolManager pools,
            AuthIdentityRepository identities) {
        this.contexts = Objects.requireNonNull(contexts, "contexts");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.pools = pools;
        this.identities = identities;
    }

    @Autowired(required = false)
    void configurePrivilegedRoleLookup(
            ObjectProvider<TenantPoolManager> poolsProvider,
            ObjectProvider<AuthIdentityRepository> identitiesProvider) {
        if (this.pools == null && poolsProvider != null) {
            this.pools = poolsProvider.getIfAvailable();
        }
        if (this.identities == null && identitiesProvider != null) {
            this.identities = identitiesProvider.getIfAvailable();
        }
    }

    public Clock clock() {
        return clock;
    }

    /**
     * Signs the user in on a fresh session, replacing any pending step, and enforces the NIST AAL3
     * 15-minute ({@value #PRIVILEGED_IDLE_TIMEOUT_SECONDS}s) idle timeout when the user holds an
     * active privileged or Tier-3 role.
     */
    public void complete(HttpServletRequest request, HttpServletResponse response, AuthUser user) {
        complete(request, response, user, isPrivilegedUser(user));
    }

    /**
     * Signs the user in on a fresh session with an explicit privileged-role flag controlling whether
     * the 15-minute ({@value #PRIVILEGED_IDLE_TIMEOUT_SECONDS}s) NIST AAL3 idle timeout is applied.
     */
    public void complete(
            HttpServletRequest request, HttpServletResponse response, AuthUser user, boolean privilegedRole) {
        HttpSession session = freshSession(request);
        if (privilegedRole) {
            session.setMaxInactiveInterval(PRIVILEGED_IDLE_TIMEOUT_SECONDS);
        }
        SecurityContext context = holder.createEmptyContext();
        context.setAuthentication(new HydrogenAuthentication(user));
        holder.setContext(context);
        contexts.saveContext(context, request, response);
    }

    private boolean isPrivilegedUser(AuthUser user) {
        TenantPoolManager poolManager = this.pools;
        AuthIdentityRepository identityRepo = this.identities;
        if (user == null || poolManager == null || identityRepo == null) {
            return false;
        }
        Optional<TenantDescriptor> tenant = TenantContext.current();
        if (tenant.isEmpty() || !tenant.get().slug().equals(user.districtSlug())) {
            return false;
        }
        DataSource ds = poolManager.primaryFor(tenant.get());
        return identityRepo.isPrivilegedUser(ds, user.userId());
    }

    /** Records a proved first factor; the session is not signed in. */
    public void startPending(HttpServletRequest request, HttpServletResponse response, PendingSignIn pending) {
        SecurityContext empty = holder.createEmptyContext();
        holder.setContext(empty);
        contexts.saveContext(empty, request, response);
        freshSession(request).setAttribute(PENDING_ATTRIBUTE, pending);
    }

    /**
     * Ends the session the request came in on and starts a new one (new id, no CSRF token, no pending step).
     *
     * <p>The id is not changed in place on purpose. The JDBC session store saves a changed id by rewriting the one
     * row, and any request still in flight under the old id (the sign-in page's last fetches, a double click) saves
     * the id it started with when it finishes, which would put the old id back and leave the browser's new cookie
     * naming nothing. With a new row, a late save under the old id finds no row and changes nothing.
     */
    private static HttpSession freshSession(HttpServletRequest request) {
        HttpSession existing = request.getSession(false);
        if (existing != null) {
            existing.invalidate();
        }
        return request.getSession(true);
    }

    /** Leaves the session signed out with no pending step, after a refused sign-in. */
    public void clear(HttpServletRequest request, HttpServletResponse response) {
        SecurityContext empty = holder.createEmptyContext();
        holder.setContext(empty);
        contexts.saveContext(empty, request, response);
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(PENDING_ATTRIBUTE);
        }
    }

    /** The pending step of this session, if it belongs to this district and has not run out of time. */
    public Optional<PendingSignIn> pending(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(PENDING_ATTRIBUTE) instanceof PendingSignIn pending)) {
            return Optional.empty();
        }
        boolean sameDistrict = TenantContext.current().map(t -> t.slug().equals(pending.districtSlug())).orElse(false);
        if (!sameDistrict || pending.isExpired(clock.instant())) {
            session.removeAttribute(PENDING_ATTRIBUTE);
            return Optional.empty();
        }
        return Optional.of(pending);
    }
}
