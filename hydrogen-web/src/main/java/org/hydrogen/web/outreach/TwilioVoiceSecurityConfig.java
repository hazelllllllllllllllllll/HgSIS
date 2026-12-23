package org.hydrogen.web.outreach;

import java.util.List;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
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
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.session.DisableEncodeUrlFilter;

/**
 * Stateless {@link SecurityFilterChain} ({@code @Order(5)}) for Twilio Voice and ConversationRelay
 * webhook/WebSocket routes ({@code /webhooks/twilio/voice}, {@code /webhooks/twilio/conversation-relay/**}).
 *
 * <p>Authentication is enforced fail-closed inside the endpoints themselves via constant-time
 * {@code X-Twilio-Signature} HMAC-SHA1 verification (HTTP webhooks) or short-lived HMAC-SHA256
 * relay tokens (ConversationRelay WebSocket upgrade), so ambient browser sessions and CSRF tokens
 * are not required.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnDataWorkspaceRole
public class TwilioVoiceSecurityConfig {

    @Bean
    @Order(5)
    public SecurityFilterChain twilioVoiceWebhookSecurityFilterChain(
            HttpSecurity http,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) throws Exception {
        TrustedProxyMatcher trustedProxies = trustedProxiesProvider.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));

        http
                .securityMatcher(
                        "/webhooks/twilio/voice",
                        "/webhooks/twilio/conversation-relay",
                        "/webhooks/twilio/conversation-relay/**")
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
                        .requestMatchers(
                                "/webhooks/twilio/voice",
                                "/webhooks/twilio/conversation-relay",
                                "/webhooks/twilio/conversation-relay/**")
                        .permitAll()
                        .anyRequest().denyAll())
                .addFilterBefore(new PublicOriginFilter(trustedProxies), DisableEncodeUrlFilter.class);
        return http.build();
    }
}
