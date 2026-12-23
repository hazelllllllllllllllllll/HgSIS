package org.hydrogen.web.olr;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.security.ClientAddress;
import org.hydrogen.web.security.PublicOriginFilter;
import org.hydrogen.web.security.SessionCsrfTokenRepository;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.session.DisableEncodeUrlFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Public {@link SecurityFilterChain} ({@code @Order(4)}) for the unauthenticated Online Registration
 * portal ({@code /register}, {@code /register/**}).
 *
 * <ul>
 *   <li>Does not load or persist any staff/parent authentication context
 *       ({@link NullSecurityContextRepository}), preventing ambient session privilege bleed;</li>
 *   <li>Enforces synchronizer CSRF protection via {@link SessionCsrfTokenRepository} (plain-string
 *       JSON-safe session attribute read by {@code @template.layout.csrf()});</li>
 *   <li>Applies strict security headers ({@code X-Frame-Options: DENY}, {@code nosniff},
 *       {@code Cache-Control: private, no-store}, HSTS, and strict zero-inline CSP);</li>
 *   <li>Enforces an in-memory per-IP POST rate limit (30 POST requests per 15-minute window,
 *       answering {@code 429 Too Many Requests}).</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class OlrSecurityConfig {

    private static final long HSTS_MAX_AGE_SECONDS = 31_536_000L;
    static final String OLR_CSP_DIRECTIVES =
            "default-src 'self'; style-src 'self'; script-src 'self'; form-action 'self'; frame-ancestors 'none'";
    static final int POST_RATE_LIMIT_MAX = 30;
    static final Duration POST_RATE_LIMIT_WINDOW = Duration.ofMinutes(15);

    @Bean
    @Order(4)
    public SecurityFilterChain publicOlrSecurityFilterChain(
            HttpSecurity http,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) throws Exception {
        TrustedProxyMatcher trustedProxies = trustedProxiesProvider.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
        OlrPostRateLimiter rateLimiter = new OlrPostRateLimiter(
                Clock.systemUTC(), POST_RATE_LIMIT_MAX, POST_RATE_LIMIT_WINDOW);

        http
                .securityMatcher("/register", "/register/**")
                .securityContext(c -> c.securityContextRepository(new NullSecurityContextRepository()))
                .requestCache(c -> c.requestCache(new NullRequestCache()))
                .csrf(c -> c.csrfTokenRepository(new SessionCsrfTokenRepository()))
                .formLogin(f -> f.disable())
                .httpBasic(b -> b.disable())
                .logout(l -> l.disable())
                .headers(h -> h
                        .contentTypeOptions(Customizer.withDefaults())
                        .cacheControl(c -> c.disable())
                        .frameOptions(f -> f.deny())
                        .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .httpStrictTransportSecurity(hsts -> hsts
                                .maxAgeInSeconds(HSTS_MAX_AGE_SECONDS)
                                .includeSubDomains(true))
                        .contentSecurityPolicy(csp -> csp.policyDirectives(OLR_CSP_DIRECTIVES)))
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/register", "/register/**").permitAll()
                        .anyRequest().denyAll())
                .addFilterBefore(new PublicOriginFilter(trustedProxies), DisableEncodeUrlFilter.class)
                .addFilterBefore(
                        new OlrHeadersAndRateLimitFilter(trustedProxies, rateLimiter),
                        AnonymousAuthenticationFilter.class);
        return http.build();
    }

    /**
     * Stamps strict no-store/nosniff headers, clears any ambient staff user attribute, and enforces
     * per-IP POST throttling on public OLR routes.
     */
    static final class OlrHeadersAndRateLimitFilter extends OncePerRequestFilter {

        private final TrustedProxyMatcher trustedProxies;
        private final OlrPostRateLimiter rateLimiter;

        OlrHeadersAndRateLimitFilter(TrustedProxyMatcher trustedProxies, OlrPostRateLimiter rateLimiter) {
            this.trustedProxies = Objects.requireNonNull(trustedProxies, "trustedProxies");
            this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
        }

        @Override
        protected void doFilterInternal(
                HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            request.removeAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");

            if (HttpMethod.POST.matches(request.getMethod())) {
                String clientIp = ClientAddress.of(request, trustedProxies);
                if (!rateLimiter.tryAcquire(clientIp)) {
                    response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
                    response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(POST_RATE_LIMIT_WINDOW.toSeconds()));
                    response.setContentType(MediaType.TEXT_PLAIN_VALUE);
                    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    response.getWriter().write(
                            "We received too many registration requests from this connection. Please wait a few minutes and try again.");
                    return;
                }
            }
            chain.doFilter(request, response);
        }
    }

    /** Sliding-window per-IP rate limiter for public OLR POST endpoints. */
    static final class OlrPostRateLimiter {

        private static final int SWEEP_EVERY = 512;

        private final Clock clock;
        private final int maxRequests;
        private final long windowMillis;
        private final Map<String, Deque<Long>> attempts = new ConcurrentHashMap<>();
        private final AtomicInteger calls = new AtomicInteger();

        OlrPostRateLimiter(Clock clock, int maxRequests, Duration window) {
            this.clock = Objects.requireNonNull(clock, "clock");
            if (maxRequests < 1 || window == null || window.isNegative() || window.isZero()) {
                throw new IllegalArgumentException("Rate limit requires positive maxRequests and window");
            }
            this.maxRequests = maxRequests;
            this.windowMillis = window.toMillis();
        }

        boolean tryAcquire(String clientIp) {
            long now = clock.millis();
            long cutoff = now - windowMillis;
            String key = (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp;
            boolean[] allowed = {false};
            attempts.compute(key, (k, existing) -> {
                Deque<Long> deque = existing == null ? new ArrayDeque<>() : existing;
                while (!deque.isEmpty() && deque.peekFirst() <= cutoff) {
                    deque.pollFirst();
                }
                if (deque.size() < maxRequests) {
                    deque.addLast(now);
                    allowed[0] = true;
                }
                return deque;
            });
            if (calls.incrementAndGet() % SWEEP_EVERY == 0) {
                long staleCutoff = now - Math.max(windowMillis, Duration.ofHours(1).toMillis());
                attempts.keySet().forEach(k -> attempts.computeIfPresent(
                        k, (ignored, d) -> d.isEmpty() || d.peekLast() <= staleCutoff ? null : d));
            }
            return allowed[0];
        }
    }
}
