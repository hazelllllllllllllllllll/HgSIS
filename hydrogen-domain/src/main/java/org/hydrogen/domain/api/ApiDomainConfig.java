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
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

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
            Environment environment,
            @Qualifier(CLOCK_BEAN) ObjectProvider<Clock> apiClock) {
        AuthSecrets secrets = resolveWebhookSecrets(
                authSecretsProvider.getIfAvailable(), fallbackSecretKey, environment);
        return new WebhookService(secrets, apiClock.getIfAvailable(Clock::systemUTC));
    }

    /**
     * Webhook signing secrets are encrypted at rest under the server master key. A missing key outside the
     * {@code conformance} and {@code test} profiles is a startup failure: silently generating a random in-memory
     * key would make every stored secret undecryptable after the next restart (and differ per node).
     */
    static AuthSecrets resolveWebhookSecrets(AuthSecrets configured, String fallbackSecretKey, Environment environment) {
        if (configured != null) {
            return configured;
        }
        if (fallbackSecretKey != null && !fallbackSecretKey.isBlank()) {
            return AuthSecrets.fromBase64(fallbackSecretKey);
        }
        if (environment.acceptsProfiles(Profiles.of("conformance", "test"))) {
            byte[] ephemeral = new byte[AuthSecrets.KEY_BYTES];
            new SecureRandom().nextBytes(ephemeral);
            return new AuthSecrets(ephemeral);
        }
        throw new IllegalStateException("hydrogen.auth.secret-key is required to encrypt webhook signing secrets: "
                + "32 random bytes, base64-encoded. Refusing to start with an ephemeral key.");
    }
}
