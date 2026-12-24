package org.hydrogen.web.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.api.OAuthPkceService;
import org.hydrogen.domain.api.OAuthPkceService.VerifiedAccessToken;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.security.PublicOriginFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.session.DisableEncodeUrlFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Stateless {@link SecurityFilterChain} ({@code @Order(1)}) for OAuth2 PKCE token exchange
 * ({@code /oauth/token}, {@code /oauth/revoke}) and Bearer-authenticated {@code /api/v1/**} endpoints.
 *
 * <ul>
 *   <li>Ambient browser session cookies are completely ignored ({@link NullSecurityContextRepository},
 *       {@link SessionCreationPolicy#STATELESS}), eliminating cookie-CSRF on API endpoints.</li>
 *   <li>{@code /oauth/authorize} remains on {@code HydrogenSecurityConfig}'s session-backed chain so only
 *       an interactively signed-in user can authorize a PKCE code grant.</li>
 *   <li>Valid Bearer tokens populate {@link AccessLogInterceptor#USER_ID_ATTRIBUTE} and pass through into
 *       Spring MVC so {@code AccessLogInterceptor} records every served and refused (401/403/404) request
 *       on {@code @AuditsStudentAccess} handlers.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class ApiSecurityConfig {

    public static final String VERIFIED_TOKEN_ATTRIBUTE = ApiSecurityConfig.class.getName() + ".VERIFIED_TOKEN";
    private static final long HSTS_MAX_AGE_SECONDS = 31_536_000L;
    private static final String API_CSP_DIRECTIVES = "default-src 'none'; frame-ancestors 'none'";

    @Bean
    @Order(1)
    public SecurityFilterChain apiAndOAuthTokenSecurityFilterChain(
            HttpSecurity http,
            TenantPoolManager pools,
            OAuthPkceService oauthPkceService,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) throws Exception {
        TrustedProxyMatcher trustedProxies = trustedProxiesProvider.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
        http
                .securityMatcher("/oauth/token", "/oauth/revoke", "/api/v1/**")
                .securityContext(c -> c.securityContextRepository(new NullSecurityContextRepository()))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.requestCache(new NullRequestCache()))
                .csrf(c -> c.disable())
                .formLogin(f -> f.disable())
                .httpBasic(b -> b.disable())
                .logout(l -> l.disable())
                .headers(h -> h
                        .frameOptions(f -> f.deny())
                        .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .httpStrictTransportSecurity(hsts -> hsts
                                .maxAgeInSeconds(HSTS_MAX_AGE_SECONDS)
                                .includeSubDomains(true))
                        .contentSecurityPolicy(csp -> csp.policyDirectives(API_CSP_DIRECTIVES)))
                .exceptionHandling(e -> e.authenticationEntryPoint(bearerEntryPoint()))
                .authorizeHttpRequests(a -> a
                        // The token endpoints authenticate the OAuth client themselves (secret / PKCE verifier).
                        .requestMatchers("/oauth/token", "/oauth/revoke", "/api/v1/mobile/discovery").permitAll()
                        // Every /api/v1 route requires a verified Bearer principal at the filter-chain level;
                        // the controller still enforces per-route scope.
                        .requestMatchers("/api/v1/**").authenticated()
                        .anyRequest().denyAll())
                .addFilterBefore(new PublicOriginFilter(trustedProxies), DisableEncodeUrlFilter.class)
                .addFilterBefore(new BearerTokenAuthenticationFilter(pools, oauthPkceService),
                        AnonymousAuthenticationFilter.class);
        return http.build();
    }

    /** JSON {@code 401} with {@code WWW-Authenticate: Bearer} for any unauthenticated {@code /api/v1} request. */
    static AuthenticationEntryPoint bearerEntryPoint() {
        return (request, response, authException) -> {
            response.setStatus(HttpStatus.UNAUTHORIZED.value());
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE,
                    "Bearer realm=\"hydrogen-api\", error=\"invalid_token\"");
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
            response.setHeader(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(
                    "{\"error\":{\"code\":\"unauthorized\",\"message\":\"Valid Bearer access token required.\"}}");
        };
    }

    static final class BearerTokenAuthenticationFilter extends OncePerRequestFilter {

        private final TenantPoolManager pools;
        private final OAuthPkceService oauthPkceService;

        BearerTokenAuthenticationFilter(TenantPoolManager pools, OAuthPkceService oauthPkceService) {
            this.pools = Objects.requireNonNull(pools, "pools");
            this.oauthPkceService = Objects.requireNonNull(oauthPkceService, "oauthPkceService");
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            // Ensure no ambient user id leaks onto stateless API routes unless a valid Bearer token is presented.
            request.removeAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
            request.removeAttribute(VERIFIED_TOKEN_ATTRIBUTE);

            // Bearer-authenticated responses vary per token and must never be stored by a shared cache.
            String uri = request.getRequestURI();
            if (uri != null && (uri.equals("/api/v1") || uri.startsWith("/api/v1/"))) {
                response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
                response.setHeader(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION);
            }

            Optional<TenantDescriptor> tenantOpt = TenantContext.current();
            String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (tenantOpt.isPresent() && authHeader != null) {
                String trimmed = authHeader.trim();
                if (trimmed.length() > 7 && trimmed.substring(0, 7).toLowerCase(Locale.ROOT).equals("bearer ")) {
                    String rawToken = trimmed.substring(7).trim();
                    TenantDescriptor tenant = tenantOpt.get();
                    Optional<VerifiedAccessToken> verified =
                            oauthPkceService.verifyAccessToken(pools.primaryFor(tenant), tenant.slug(), rawToken);
                    if (verified.isPresent()) {
                        VerifiedAccessToken token = verified.get();
                        request.setAttribute(VERIFIED_TOKEN_ATTRIBUTE, token);
                        request.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, token.userId());
                        List<SimpleGrantedAuthority> authorities = token.scopes().stream()
                                .map(scope -> new SimpleGrantedAuthority("SCOPE_" + scope))
                                .toList();
                        SecurityContext context = SecurityContextHolder.createEmptyContext();
                        context.setAuthentication(new UsernamePasswordAuthenticationToken(token, null, authorities));
                        SecurityContextHolder.setContext(context);
                        try {
                            chain.doFilter(request, response);
                        } finally {
                            SecurityContextHolder.clearContext();
                        }
                        return;
                    }
                }
            }
            chain.doFilter(request, response);
        }
    }

    static Optional<VerifiedAccessToken> verifiedToken(HttpServletRequest request) {
        return request.getAttribute(VERIFIED_TOKEN_ATTRIBUTE) instanceof VerifiedAccessToken tok
                ? Optional.of(tok)
                : Optional.empty();
    }
}
