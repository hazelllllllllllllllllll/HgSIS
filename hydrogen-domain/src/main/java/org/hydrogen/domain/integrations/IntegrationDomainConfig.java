package org.hydrogen.domain.integrations;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.integrations.providers.BuiltInIntegrationProviders;
import org.hydrogen.spi.LoadedPlugins;
import org.hydrogen.spi.integrations.IntegrationHealthProbe;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Spring wiring for the Central Integration Hub &amp; Service Integration Pages ({@code V034}/{@code V035}).
 */
@Configuration(proxyBeanMethods = false)
@Import(BuiltInIntegrationProviders.class)
public class IntegrationDomainConfig {

    @Bean
    IntegrationAccessService integrationAccessService() {
        return new IntegrationAccessService();
    }

    @Bean
    IntegrationRegistryService integrationRegistryService(
            ObjectProvider<IntegrationHealthProbe> probeProvider,
            ObjectProvider<LoadedPlugins> loadedPluginsProvider,
            @Value("${hydrogen.plugins.dir:}") String pluginDir) {
        List<IntegrationHealthProbe> probes = probeProvider.orderedStream().toList();
        Path dir = (pluginDir == null || pluginDir.isBlank()) ? null : Path.of(pluginDir);
        return new IntegrationRegistryService(probes, loadedPluginsProvider.getIfAvailable(), dir);
    }

    @Bean
    IntegrationConnectionService integrationConnectionService(
            IntegrationAccessService access,
            IntegrationRegistryService registry,
            ObjectProvider<AuthSecrets> authSecretsProvider,
            @Value("${hydrogen.auth.secret-key:}") String fallbackSecretKey,
            Environment environment) {
        AuthSecrets secrets = resolveIntegrationSecrets(
                authSecretsProvider.getIfAvailable(), fallbackSecretKey, environment);
        return new IntegrationConnectionService(access, registry, secrets, Clock.systemUTC());
    }

    @Bean
    IntegrationSyncService integrationSyncService(
            IntegrationAccessService access,
            IntegrationRegistryService registry,
            IntegrationConnectionService connections,
            ObjectProvider<NamedIntegrationSyncProvider> providerBeans,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        Map<String, IntegrationSyncService.SyncProvider> providers = new LinkedHashMap<>();
        providerBeans.orderedStream().forEach(p -> {
            if (p != null && p.serviceKey() != null && !p.serviceKey().isBlank()) {
                providers.put(p.serviceKey().trim().toLowerCase(Locale.ROOT), p);
            }
        });
        return new IntegrationSyncService(
                access, registry, connections, Clock.systemUTC(), ZoneId.of(timeZone), providers);
    }

    @Bean
    IntegrationsTodoProvider integrationsTodoProvider() {
        return new IntegrationsTodoProvider();
    }

    static AuthSecrets resolveIntegrationSecrets(
            AuthSecrets configured, String fallbackSecretKey, Environment environment) {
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
        throw new IllegalStateException("hydrogen.auth.secret-key is required to encrypt integration credentials: "
                + "32 random bytes, base64-encoded. Refusing to start with an ephemeral key.");
    }
}
