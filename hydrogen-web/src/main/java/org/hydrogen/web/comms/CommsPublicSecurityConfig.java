package org.hydrogen.web.comms;

import jakarta.servlet.DispatcherType;
import java.util.List;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.CspNonceFilter;
import org.hydrogen.web.security.PublicOriginFilter;
import org.hydrogen.web.security.SessionCsrfTokenRepository;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.session.DisableEncodeUrlFilter;

/**
 * Isolated public {@link SecurityFilterChain} ({@code @Order(10)}) for the zero-login guardian
 * magic-link responder ({@code /comms/respond}, {@code /comms/respond/**}).
 *
 * <p>Authorization for these routes is the cryptographically unguessable 256-bit opaque token in the
 * URL path (only its SHA-256 hash is stored), resolved by {@code CommsResponseService}. The chain
 * therefore ignores any ambient staff or guardian session via {@link NullSecurityContextRepository},
 * never saves requests, keeps synchronizer CSRF protection on every POST form
 * ({@link SessionCsrfTokenRepository}), stamps a fresh nonce-based CSP on every response
 * ({@link CspNonceFilter}), and sends {@code X-Frame-Options: DENY} plus
 * {@code Referrer-Policy: no-referrer} so the token never leaks through a {@code Referer} header.
 * Per-IP throttling and {@code Cache-Control: private, no-store} are applied by
 * {@link CommsPublicRespondController}. Every other path on this chain is denied.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnDataWorkspaceRole
public class CommsPublicSecurityConfig {

    @Bean
    @Order(10)
    SecurityFilterChain commsPublicRespondSecurityFilterChain(
            HttpSecurity http,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) throws Exception {
        TrustedProxyMatcher trustedProxies = trustedProxiesProvider.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
        http
                .securityMatcher("/comms/respond", "/comms/respond/**")
                .securityContext(c -> c.securityContextRepository(new NullSecurityContextRepository()))
                .requestCache(c -> c.requestCache(new NullRequestCache()))
                .csrf(c -> c.csrfTokenRepository(new SessionCsrfTokenRepository()))
                .formLogin(f -> f.disable())
                .httpBasic(b -> b.disable())
                .logout(l -> l.disable())
                .headers(h -> h
                        .frameOptions(f -> f.deny())
                        .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER)))
                .authorizeHttpRequests(a -> a
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        .requestMatchers("/comms/respond", "/comms/respond/**").permitAll()
                        .anyRequest().denyAll())
                .addFilterBefore(new PublicOriginFilter(trustedProxies), DisableEncodeUrlFilter.class)
                .addFilterBefore(new CspNonceFilter(), HeaderWriterFilter.class);
        return http.build();
    }
}
