package org.hydrogen.domain.sped;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * The clinical-notes KEK is an independent secret: production must configure it explicitly (or supply a
 * {@link KeyRing} bean) and never silently derives it from {@code hydrogen.auth.secret-key}.
 */
class SpedDomainConfigTest {

    private static final String AUTH_SECRET = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
    private static final String EXPLICIT_KEK = Base64.getEncoder()
            .encodeToString("sped-config-test-only-kek-32byte".getBytes(StandardCharsets.UTF_8));

    private final SpedDomainConfig config = new SpedDomainConfig();

    private static StandardEnvironment env(Map<String, Object> props, String... profiles) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", props));
        if (profiles.length > 0) {
            environment.setActiveProfiles(profiles);
        }
        return environment;
    }

    private DistrictEnvelopeCipher cipher(StandardEnvironment environment, DefaultListableBeanFactory beans) {
        return config.spedClinicalNoteCipher(environment, beans.getBeanProvider(KeyRing.class));
    }

    @Test
    void failsFastWithoutAnExplicitKekOutsideConformanceEvenWhenTheAuthSecretIsSet() {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();

        assertThatThrownBy(() -> cipher(env(Map.of()), beans))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(SpedDomainConfig.PROP_KEK);

        // The auth secret is never a fallback, and a blank KEK counts as missing.
        assertThatThrownBy(() -> cipher(env(Map.of("hydrogen.auth.secret-key", AUTH_SECRET)), beans))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(SpedDomainConfig.PROP_KEK);
        assertThatThrownBy(() -> cipher(env(Map.of(SpedDomainConfig.PROP_KEK, "  ")), beans))
                .isInstanceOf(IllegalStateException.class);
        // An unrelated profile does not unlock the conformance-only key.
        assertThatThrownBy(() -> cipher(env(Map.of(), "prod"), beans))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void bootsWithAnExplicitKekAnExplicitKeyRingOrTheConformanceProfile() {
        DefaultListableBeanFactory none = new DefaultListableBeanFactory();
        assertThat(cipher(env(Map.of(SpedDomainConfig.PROP_KEK, EXPLICIT_KEK)), none)).isNotNull();
        assertThat(cipher(env(Map.of(), SpedDomainConfig.CONFORMANCE_PROFILE), none)).isNotNull();

        DefaultListableBeanFactory withRing = new DefaultListableBeanFactory();
        withRing.registerSingleton("keyRing", KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        assertThat(cipher(env(Map.of()), withRing)).isNotNull();
    }

    @Test
    void firstRunSetupModeBootsWithALockedCipherAndStillFailsFastOnceLockedOrConfigured(@TempDir Path dir)
            throws Exception {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        Path tokenFile = dir.resolve("setup-token.txt");

        DistrictEnvelopeCipher setupCipher = cipher(env(Map.of(
                "hydrogen.setup.enabled", "true",
                "hydrogen.setup.token-file", tokenFile.toString())), beans);
        assertThat(setupCipher).isNotNull();
        // Locked cipher holds zero live key bytes and refuses any cryptographic operation.
        assertThatThrownBy(() -> setupCipher.generateDek("district-a", "clinical-notes"))
                .isInstanceOf(EnvelopeCryptoException.class)
                .hasMessageContaining("destroyed");

        // Once tenancy is configured, KEK is strictly required even if setup.enabled is still true.
        assertThatThrownBy(() -> cipher(env(Map.of(
                "hydrogen.setup.enabled", "true",
                "hydrogen.setup.token-file", tokenFile.toString(),
                "hydrogen.tenancy.mode", "single")), beans))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(SpedDomainConfig.PROP_KEK);

        // Once setup.lock is written, KEK is strictly required even with blank tenancy mode.
        Files.createFile(dir.resolve("setup.lock"));
        assertThatThrownBy(() -> cipher(env(Map.of(
                "hydrogen.setup.enabled", "true",
                "hydrogen.setup.token-file", tokenFile.toString())), beans))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(SpedDomainConfig.PROP_KEK);
    }
}
