package org.hydrogen.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.substitute.SubstituteAccessService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Confines a Tier-2 account whose only role is {@code substitute} to the Substitute Console.
 *
 * <p>Allowed: {@code /sub/console/**}, sign-out, Privacy Blur, static files, the error page, and the gradebook of a
 * section ({@code /gradebook/sections/**}, where the gradebook access check still requires an active opt-in
 * assignment). {@code GET /} and {@code GET /home} redirect to {@code /sub/console}. Everything else answers
 * {@code 403}, so the {@code section_teachers} rows synced for a substitute can never open a student record, a
 * schedule page, or any other staff route.
 *
 * <p>Whether an account is substitute-only is read from the database and kept for {@value #CACHE_MILLIS} ms per user.
 * A database failure is treated as "substitute-only": fail closed.
 */
public final class SubstituteOnlyAccountFilter extends OncePerRequestFilter {

    static final long CACHE_MILLIS = 30_000;
    private static final int MAX_CACHE = 20_000;
    private static final Logger log = LoggerFactory.getLogger(SubstituteOnlyAccountFilter.class);

    private static final List<String> ALLOWED_PREFIXES = List.of(
            "/sub/console", "/sub/sign-out", "/sign-out", "/ui/privacy-blur", "/css", "/js", "/fonts", "/error",
            "/healthz", "/gradebook/sections");

    private record Cached(boolean substituteOnly, long expiresAtMillis) {}

    private final TenantPoolManager pools;
    private final SubstituteAccessService access;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public SubstituteOnlyAccountFilter(TenantPoolManager pools, SubstituteAccessService access, Clock clock) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (!(authentication instanceof HydrogenAuthentication hydrogen) || !isSubstituteOnly(hydrogen)) {
            chain.doFilter(request, response);
            return;
        }
        String path = pathOf(request);
        if (hydrogen.impersonation().isPresent() && "/district/impersonate/stop".equals(path)) {
            chain.doFilter(request, response);
            return;
        }
        if ("GET".equals(request.getMethod()) && (path.equals("/") || path.equals("/home"))) {
            response.setHeader("Cache-Control", "private, no-store");
            response.sendRedirect(request.getContextPath() + "/sub/console");
            return;
        }
        if (allowed(path)) {
            chain.doFilter(request, response);
            return;
        }
        response.setHeader("Cache-Control", "private, no-store");
        response.sendError(HttpServletResponse.SC_FORBIDDEN);
    }

    static boolean allowed(String path) {
        if (path.contains("..") || path.contains("//")) {
            return false;
        }
        if (path.equals("/favicon.ico")) {
            return true;
        }
        for (String prefix : ALLOWED_PREFIXES) {
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                return true;
            }
        }
        return false;
    }

    private static String pathOf(HttpServletRequest request) {
        String uri = request.getRequestURI().replaceAll(";[^/]*", "");
        String context = request.getContextPath();
        return context != null && !context.isEmpty() && uri.startsWith(context) ? uri.substring(context.length()) : uri;
    }

    private boolean isSubstituteOnly(HydrogenAuthentication authentication) {
        TenantDescriptor tenant = TenantContext.current().orElse(null);
        if (tenant == null) {
            return false;
        }
        String key = tenant.slug() + ":" + authentication.user().userId();
        long now = clock.millis();
        Cached cached = cache.get(key);
        if (cached != null && cached.expiresAtMillis() > now) {
            return cached.substituteOnly();
        }
        boolean result;
        try {
            result = access.isSubstituteOnlyAccount(pools.primaryFor(tenant), authentication.user().userId());
        } catch (RuntimeException e) {
            log.error("Could not decide whether user {} is substitute-only; failing closed", authentication.user().userId(), e);
            return true;
        }
        if (cache.size() >= MAX_CACHE) {
            cache.clear();
        }
        cache.put(key, new Cached(result, now + CACHE_MILLIS));
        return result;
    }
}
