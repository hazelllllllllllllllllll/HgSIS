package org.hydrogen.web.federation;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.security.PublicOriginFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.security.config.Customizer;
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
 * Stateless {@link SecurityFilterChain} ({@code @Order(2)}) for Hydrogen SIS &harr; Hydrogen LMS
 * server-to-server federation endpoints ({@code /api/federation/**}).
 *
 * <ul>
 *   <li>Ambient browser sessions and CSRF cookies are completely ignored ({@link NullSecurityContextRepository},
 *       {@link SessionCreationPolicy#STATELESS});</li>
 *   <li>Every response carries {@code Cache-Control: no-store}, {@code X-Content-Type-Options: nosniff},
 *       {@code X-Frame-Options: DENY}, {@code Referrer-Policy: no-referrer}, and a strict API CSP;</li>
 *   <li>Routes are {@code permitAll()} at the filter-chain layer because {@link LmsFederationController}
 *       enforces constant-time HMAC-SHA256 verification on every single request.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class FederationSecurityConfig {

    private static final long HSTS_MAX_AGE_SECONDS = 31_536_000L;
    private static final String API_CSP_DIRECTIVES = "default-src 'none'; frame-ancestors 'none'";

    @Bean
    @Order(2)
    public SecurityFilterChain federationSecurityFilterChain(
            HttpSecurity http,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) throws Exception {
        TrustedProxyMatcher trustedProxies = trustedProxiesProvider.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
        http
                .securityMatcher("/api/federation/**")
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
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/api/federation/**").permitAll()
                        .anyRequest().denyAll())
                .addFilterBefore(new PublicOriginFilter(trustedProxies), DisableEncodeUrlFilter.class)
                .addFilterBefore(new FederationHeadersFilter(), AnonymousAuthenticationFilter.class);
        return http.build();
    }

    /** Ensures stateless federation responses carry {@code no-store} + {@code nosniff} and never inherit ambient user IDs. */
    static final class FederationHeadersFilter extends OncePerRequestFilter {

        @Override
        protected void doFilterInternal(
                HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            request.removeAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
            chain.doFilter(request, response);
        }
    }
}
