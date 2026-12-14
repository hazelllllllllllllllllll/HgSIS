package org.hydrogen.domain.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.hydrogen.domain.auth.AuthSecrets;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;

/** The webhook secret-encryption key must be configured in production; only conformance/test may self-generate. */
class WebhookEncryptionKeyFailFastTest {

    private static final String KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

    private static StandardEnvironment env(String... profiles) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.setActiveProfiles(profiles);
        return environment;
    }

    @Test
    void missingKeyFailsFastOutsideConformanceAndTestProfiles() {
        for (String blank : new String[] {null, "", "   "}) {
            assertThatThrownBy(() -> ApiDomainConfig.resolveWebhookSecrets(null, blank, env()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("hydrogen.auth.secret-key");
            assertThatThrownBy(() -> ApiDomainConfig.resolveWebhookSecrets(null, blank, env("prod")))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void configuredBeanOrKeyAlwaysWinsAndConformanceOrTestMayGenerateAnEphemeralKey() {
        AuthSecrets bean = new AuthSecrets("fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.US_ASCII));
        assertThat(ApiDomainConfig.resolveWebhookSecrets(bean, "", env())).isSameAs(bean);
        assertThat(ApiDomainConfig.resolveWebhookSecrets(null, KEY, env())).isNotNull();
        assertThat(ApiDomainConfig.resolveWebhookSecrets(null, "", env("conformance"))).isNotNull();
        assertThat(ApiDomainConfig.resolveWebhookSecrets(null, "", env("test"))).isNotNull();
        assertThatThrownBy(() -> ApiDomainConfig.resolveWebhookSecrets(null, "not-base64!!", env()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
