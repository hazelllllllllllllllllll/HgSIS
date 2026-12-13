package org.hydrogen.domain.api;

import java.security.SecureRandom;
import java.time.Clock;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires OAuth2 PKCE, {@code /api/v1} read queries, and outbound webhook domain services. */
@Configuration(proxyBeanMethods = false)
public class ApiDomainConfig {

    public static final String CLOCK_BEAN = "apiClock";

    @Bean
    public OAuthPkceService oauthPkceService(@Qualifier(CLOCK_BEAN) ObjectProvider<Clock> apiClock) {
        return new OAuthPkceService(apiClock.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    public ApiV1QueryService apiV1QueryService(
            StudentScopeService studentScopeService,
            PortalAccessService portalAccessService) {
        return new ApiV1QueryService(studentScopeService, portalAccessService);
    }

    @Bean
    public WebhookService webhookService(
            ObjectProvider<AuthSecrets> authSecretsProvider,
            @Value("${hydrogen.auth.secret-key:}") String fallbackSecretKey,
            @Qualifier(CLOCK_BEAN) ObjectProvider<Clock> apiClock) {
        AuthSecrets secrets = authSecretsProvider.getIfAvailable(() -> {
            if (fallbackSecretKey != null && !fallbackSecretKey.isBlank()) {
                return AuthSecrets.fromBase64(fallbackSecretKey);
            }
            byte[] ephemeral = new byte[AuthSecrets.KEY_BYTES];
            new SecureRandom().nextBytes(ephemeral);
            return new AuthSecrets(ephemeral);
        });
        return new WebhookService(secrets, apiClock.getIfAvailable(Clock::systemUTC));
    }
}
