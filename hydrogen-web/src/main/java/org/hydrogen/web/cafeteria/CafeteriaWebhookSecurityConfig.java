package org.hydrogen.web.cafeteria;

import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.NullRequestCache;

/**
 * Stateless {@link SecurityFilterChain} ({@code @Order(6)}) for cryptographically signed inbound
 * cafeteria online payment webhooks ({@code POST /api/webhooks/cafeteria/**}).
 *
 * <ul>
 *   <li>Ignores ambient browser cookies ({@link NullSecurityContextRepository},
 *       {@link SessionCreationPolicy#STATELESS}) and disables CSRF because callers authenticate
 *       per request via HMAC webhook signature verification;</li>
 *   <li>Permits only {@code POST /api/webhooks/cafeteria/**} and denies all other methods;</li>
 *   <li>Applies strict security headers without touching {@code HydrogenSecurityConfig}.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnDataWorkspaceRole
public class CafeteriaWebhookSecurityConfig {

    @Bean
    @Order(6)
    public SecurityFilterChain cafeteriaWebhookSecurityFilterChain(HttpSecurity http) throws Exception {
        http
                .securityMatcher("/api/webhooks/cafeteria/**")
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
                        .addHeaderWriter((request, response) -> {
                            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
                            response.setHeader("X-Content-Type-Options", "nosniff");
                        }))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.POST, "/api/webhooks/cafeteria/**").permitAll()
                        .anyRequest().denyAll());
        return http.build();
    }
}
