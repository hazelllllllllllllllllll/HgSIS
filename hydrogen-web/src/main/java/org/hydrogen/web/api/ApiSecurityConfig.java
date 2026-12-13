package org.hydrogen.web.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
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
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.NullRequestCache;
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

    @Bean
    @Order(1)
    public SecurityFilterChain apiAndOAuthTokenSecurityFilterChain(
            HttpSecurity http,
            TenantPoolManager pools,
            OAuthPkceService oauthPkceService) throws Exception {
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
                        .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER)))
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .addFilterBefore(new BearerTokenAuthenticationFilter(pools, oauthPkceService),
                        AnonymousAuthenticationFilter.class);
        return http.build();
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

            Optional<TenantDescriptor> tenantOpt = TenantContext.current();
            String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (tenantOpt.isPresent() && authHeader != null) {
                String trimmed = authHeader.trim();
                if (trimmed.length() > 7 && trimmed.substring(0, 7).toLowerCase(Locale.ROOT).equals("bearer ")) {
                    String rawToken = trimmed.substring(7).trim();
                    TenantDescriptor tenant = tenantOpt.get();
                    oauthPkceService.verifyAccessToken(pools.primaryFor(tenant), tenant.slug(), rawToken)
                            .ifPresent(verified -> {
                                request.setAttribute(VERIFIED_TOKEN_ATTRIBUTE, verified);
                                request.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, verified.userId());
                            });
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
