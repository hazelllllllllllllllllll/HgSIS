package org.hydrogen.web.kiosk;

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
 * Isolated {@link SecurityFilterChain} ({@code @Order(8)}) for dedicated device-paired Kiosk Stations
 * ({@code /kiosk}, {@code /kiosk/**}).
 *
 * <p>Uses {@link NullSecurityContextRepository} so kiosk devices never depend on — and never receive — a personal
 * staff authentication session. Instead, {@link KioskStationController} authenticates each request against the
 * {@code HttpOnly} SHA-256-hashed {@code HYDROGEN_KIOSK_DEVICE} cookie scoped strictly to a single building and a
 * single kiosk mode. CSRF protection ({@link SessionCsrfTokenRepository}) and nonce-based CSP ({@link CspNonceFilter})
 * remain strictly enforced on every kiosk request.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnDataWorkspaceRole
public class KioskSecurityConfig {

    @Bean
    @Order(8)
    SecurityFilterChain kioskStationSecurityFilterChain(
            HttpSecurity http,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) throws Exception {
        TrustedProxyMatcher trustedProxies = trustedProxiesProvider.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
        http
                .securityMatcher("/kiosk", "/kiosk/**")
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
                        .requestMatchers("/kiosk", "/kiosk/**").permitAll()
                        .anyRequest().denyAll())
                .addFilterBefore(new PublicOriginFilter(trustedProxies), DisableEncodeUrlFilter.class)
                .addFilterBefore(new CspNonceFilter(), HeaderWriterFilter.class);
        return http.build();
    }
}
