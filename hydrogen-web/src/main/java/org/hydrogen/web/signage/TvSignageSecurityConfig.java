package org.hydrogen.web.signage;

import jakarta.servlet.DispatcherType;
import java.util.List;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.CspNonceFilter;
import org.hydrogen.web.security.PublicOriginFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.session.DisableEncodeUrlFilter;

/**
 * Stateless {@link SecurityFilterChain} ({@code @Order(0)}) for hallway TV signage devices.
 *
 * <p>It must outrank {@code ApiSecurityConfig} ({@code @Order(1)}, {@code /api/v1/**} Bearer-only) and
 * {@code KioskSecurityConfig} ({@code @Order(8)}, {@code /kiosk/**} with session CSRF), because:
 * <ul>
 *   <li>{@code /tv/pair}, {@code /api/v1/tv/pair/start} and {@code /api/v1/tv/pair/poll} run with no district
 *       {@code Host} header at all (see {@code DistrictRoutingFilter#CENTRAL_TV_PAIR_PATHS}) and no Bearer token;</li>
 *   <li>{@code /api/v1/tv/mdm/enroll} authenticates with a revocable building MDM enrollment token;</li>
 *   <li>{@code /api/v1/tv/signage/deck} authenticates with the device token ({@code X-Kiosk-Device-Token} header
 *       or the {@code HttpOnly} kiosk device cookie);</li>
 *   <li>{@code /kiosk/signage/accept-handoff} receives a cross-origin top-level form post from the central pairing
 *       screen, which can never carry this district's session CSRF token. The one-time device token in the body is
 *       the credential.</li>
 * </ul>
 *
 * <p>Ambient staff sessions are ignored ({@link NullSecurityContextRepository}), no request is saved, CSRF is off
 * for exactly these routes (none of them act on an ambient cookie identity), and the nonce CSP, frame denial and
 * {@code no-referrer} policy stay on. Every other path reaching this chain is denied.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnDataWorkspaceRole
public class TvSignageSecurityConfig {

    static final String[] TV_PATHS = {
        "/tv/pair",
        "/api/v1/tv/pair/start",
        "/api/v1/tv/pair/poll",
        "/api/v1/tv/mdm/enroll",
        "/api/v1/tv/signage/deck",
        "/kiosk/signage/accept-handoff"
    };

    @Bean
    @Order(0)
    SecurityFilterChain tvSignageSecurityFilterChain(
            HttpSecurity http,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) throws Exception {
        TrustedProxyMatcher trustedProxies = trustedProxiesProvider.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
        http
                .securityMatcher(TV_PATHS)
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
                .authorizeHttpRequests(a -> a
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        .requestMatchers(TV_PATHS).permitAll()
                        .anyRequest().denyAll())
                .addFilterBefore(new PublicOriginFilter(trustedProxies), DisableEncodeUrlFilter.class)
                .addFilterBefore(new CspNonceFilter(), HeaderWriterFilter.class);
        return http.build();
    }
}
