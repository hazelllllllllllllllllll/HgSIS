package org.hydrogen.web.tenancy;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Picks the district for each request from its host name and binds it for the rest of the request.
 *
 * <p>The host is the {@code Host} header, or the first {@code X-Forwarded-Host} value when the TCP peer
 * is inside the trusted-proxy list. From anyone else {@code X-Forwarded-Host} is ignored, so a client
 * cannot choose its district by sending the header. An unknown host gets a bare {@code 404} before any
 * district database is touched; a suspended district is unknown, because the registry only returns
 * active ones. {@code /healthz} skips all of this so a load balancer can probe without a district host.
 *
 * <p>While first-run setup is enabled, exactly {@link #SETUP_PATHS} skip it too, because a fresh install
 * has no district to route to. Those routes are protected by the setup token, not by this filter.
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class DistrictRoutingFilter extends OncePerRequestFilter {

    static final String HEALTH_PATH = "/healthz";
    static final String MDC_DISTRICT = "district";
    private static final String FORWARDED_HOST = "X-Forwarded-Host";

    /**
     * The first-run wizard's routes. They are exact paths, not a prefix: a prefix match on the raw request
     * URI would let {@code /setup/../students/1} or {@code /setupx} skip district routing.
     */
    static final Set<String> SETUP_PATHS = Set.of("/setup", "/setup/test-db", "/setup/initialize");

    /**
     * Central TV pairing routes and the exact static assets required by {@code /tv/pair} that run
     * without a district Host header so fleet TV apps and hallway TV browsers never require typing
     * a district URL on a TV remote.
     */
    static final Set<String> CENTRAL_TV_PAIR_PATHS = Set.of(
            "/tv/pair",
            "/api/v1/tv/pair/start",
            "/api/v1/tv/pair/poll",
            "/css/ui/fonts.css",
            "/css/tv-signage-player.css",
            "/js/tv-signage-player.js");

    private static boolean isCentralTvFontAsset(String path) {
        return path != null
                && path.startsWith("/css/fonts/")
                && !path.contains("..")
                && path.endsWith(".woff2");
    }

    private final TenantRegistry registry;
    private final TrustedProxyMatcher trustedProxies;
    private final boolean setupEnabled;

    public DistrictRoutingFilter(TenantRegistry registry, TrustedProxyMatcher trustedProxies) {
        this(registry, trustedProxies, false);
    }

    /**
     * @param setupEnabled let the three first-run wizard routes through with no district bound, because on
     *     a fresh install no district exists yet. The wizard itself is gated by its own token, not by this.
     */
    public DistrictRoutingFilter(TenantRegistry registry, TrustedProxyMatcher trustedProxies, boolean setupEnabled) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.trustedProxies = Objects.requireNonNull(trustedProxies, "trustedProxies");
        this.setupEnabled = setupEnabled;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (path != null && contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        return HEALTH_PATH.equals(path)
                || (path != null && (CENTRAL_TV_PAIR_PATHS.contains(path) || isCentralTvFontAsset(path)))
                || (setupEnabled && path != null && SETUP_PATHS.contains(path));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String host = normalizeHost(effectiveHostHeader(request));
        Optional<TenantDescriptor> tenant = host.isEmpty() ? Optional.empty() : registry.findByHost(host);
        if (tenant.isEmpty()) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }

        MDC.put(MDC_DISTRICT, tenant.get().slug());
        try {
            TenantContext.runAs(tenant.get(), () -> {
                chain.doFilter(request, response);
                return null;
            });
        } catch (ServletException | IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ServletException(e);
        } finally {
            MDC.remove(MDC_DISTRICT);
        }
    }

    private String effectiveHostHeader(HttpServletRequest request) {
        if (trustedProxies.isTrusted(request.getRemoteAddr())) {
            String forwarded = request.getHeader(FORWARDED_HOST);
            if (forwarded != null && !forwarded.isBlank()) {
                int comma = forwarded.indexOf(',');
                return comma < 0 ? forwarded : forwarded.substring(0, comma);
            }
        }
        return request.getHeader("Host");
    }

    /** Lowercase host without port, brackets or a trailing dot; empty when there is nothing usable. */
    static String normalizeHost(String raw) {
        if (raw == null) {
            return "";
        }
        String host = raw.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[")) {
            int close = host.indexOf(']');
            host = close < 0 ? host.substring(1) : host.substring(1, close);
        } else if (host.indexOf(':') == host.lastIndexOf(':') && host.indexOf(':') >= 0) {
            host = host.substring(0, host.indexOf(':')); // host:port; a bare IPv6 has several colons
        }
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        return host;
    }
}
