package org.hydrogen.web.rostering;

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
import org.hydrogen.domain.rostering.OneRosterOAuthService;
import org.hydrogen.domain.rostering.RosteringModels.VerifiedRosteringToken;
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
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.session.DisableEncodeUrlFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Stateless {@link SecurityFilterChain} ({@code @Order(3)}) for outbound IMS OneRoster 1.1 &amp; 1.2
 * OAuth 2.0 token exchange ({@code /ims/oneroster/oauth/token}) and Bearer-authenticated REST +
 * writable gradebook endpoints ({@code /ims/oneroster/v1p1/**}, {@code /ims/oneroster/v1p2/**}).
 *
 * <ul>
 *   <li>Completely ignores browser session cookies ({@link NullSecurityContextRepository},
 *       {@link SessionCreationPolicy#STATELESS}, CSRF disabled);</li>
 *   <li>Emits strict API security and FERPA headers ({@code Content-Security-Policy: default-src 'none';
 *       frame-ancestors 'none'}, {@code Cache-Control: private, no-store},
 *       {@code X-FERPA-Redisclosure-Prohibited: true}, {@code X-Content-Type-Options: nosniff});</li>
 *   <li>Authenticates Bearer tokens via {@link OneRosterOAuthService#verifyBearerToken} and forwards
 *       to Spring MVC so {@link AccessLogInterceptor} records every student-data access.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class OneRosterSecurityConfig {

    public static final String VERIFIED_TOKEN_ATTRIBUTE =
            OneRosterSecurityConfig.class.getName() + ".VERIFIED_TOKEN";
    public static final String HEADER_FERPA_REDISCLOSURE_PROHIBITED = "X-FERPA-Redisclosure-Prohibited";

    private static final long HSTS_MAX_AGE_SECONDS = 31_536_000L;
    private static final String API_CSP_DIRECTIVES = "default-src 'none'; frame-ancestors 'none'";

    @Bean
    @Order(3)
    public SecurityFilterChain oneRosterSecurityFilterChain(
            HttpSecurity http,
            TenantPoolManager pools,
            OneRosterOAuthService oauthService,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) throws Exception {
        TrustedProxyMatcher trustedProxies = trustedProxiesProvider.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
        http
                .securityMatcher("/ims/oneroster/**")
                .securityContext(c -> c.securityContextRepository(new NullSecurityContextRepository()))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.requestCache(new NullRequestCache()))
                .csrf(c -> c.disable())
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
                        .contentSecurityPolicy(csp -> csp.policyDirectives(API_CSP_DIRECTIVES)))
                .exceptionHandling(e -> e.authenticationEntryPoint(bearerEntryPoint()))
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/ims/oneroster/oauth/token").permitAll()
                        .requestMatchers("/ims/oneroster/v1p1/**", "/ims/oneroster/v1p2/**").authenticated()
                        .anyRequest().denyAll())
                .addFilterBefore(new PublicOriginFilter(trustedProxies), DisableEncodeUrlFilter.class)
                .addFilterBefore(new OneRosterBearerFilter(pools, oauthService),
                        AnonymousAuthenticationFilter.class);
        return http.build();
    }

    static AuthenticationEntryPoint bearerEntryPoint() {
        return (request, response, authException) -> {
            response.setStatus(HttpStatus.UNAUTHORIZED.value());
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE,
                    "Bearer realm=\"hydrogen-oneroster\", error=\"invalid_token\"");
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
            response.setHeader(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION);
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader(HEADER_FERPA_REDISCLOSURE_PROHIBITED, "true");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(
                    "{\"imsx_statusInfoSet\":[{\"imsx_codeMajor\":\"failure\",\"imsx_severity\":\"error\","
                            + "\"imsx_codeMinor\":\"unauthorized\",\"imsx_description\":\"Valid Bearer access token required.\"}]}");
        };
    }

    static final class OneRosterBearerFilter extends OncePerRequestFilter {

        private final TenantPoolManager pools;
        private final OneRosterOAuthService oauthService;

        OneRosterBearerFilter(TenantPoolManager pools, OneRosterOAuthService oauthService) {
            this.pools = Objects.requireNonNull(pools, "pools");
            this.oauthService = Objects.requireNonNull(oauthService, "oauthService");
        }

        @Override
        protected void doFilterInternal(
                HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            request.removeAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
            request.removeAttribute(VERIFIED_TOKEN_ATTRIBUTE);

            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
            response.setHeader(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION);
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader(HEADER_FERPA_REDISCLOSURE_PROHIBITED, "true");

            Optional<TenantDescriptor> tenantOpt = TenantContext.current();
            String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (tenantOpt.isPresent() && authHeader != null) {
                String trimmed = authHeader.trim();
                if (trimmed.length() > 7 && trimmed.substring(0, 7).toLowerCase(Locale.ROOT).equals("bearer ")) {
                    String rawToken = trimmed.substring(7).trim();
                    Optional<VerifiedRosteringToken> verified =
                            oauthService.verifyBearerToken(pools.primaryFor(tenantOpt.get()), rawToken);
                    if (verified.isPresent()) {
                        VerifiedRosteringToken token = verified.get();
                        request.setAttribute(VERIFIED_TOKEN_ATTRIBUTE, token);
                        if (token.createdByUserId() != null) {
                            request.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, token.createdByUserId());
                        }
                        List<SimpleGrantedAuthority> authorities = token.scopes().stream()
                                .map(scope -> new SimpleGrantedAuthority("SCOPE_" + scope))
                                .toList();
                        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
                        ctx.setAuthentication(new UsernamePasswordAuthenticationToken(token, null, authorities));
                        SecurityContextHolder.setContext(ctx);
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

    static Optional<VerifiedRosteringToken> verifiedToken(HttpServletRequest request) {
        return request.getAttribute(VERIFIED_TOKEN_ATTRIBUTE) instanceof VerifiedRosteringToken tok
                ? Optional.of(tok)
                : Optional.empty();
    }
}
