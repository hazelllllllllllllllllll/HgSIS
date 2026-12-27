package org.hydrogen.domain.outreach.provider;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Locale;
import javax.net.ssl.SSLSocketFactory;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.messaging.FamilyMessagingService;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyMaterialZeroizer;
import org.hydrogen.dr.crypto.KeyRing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Spring configuration for production communications providers ({@code V042}):
 * dedicated AES-256-GCM envelope cipher ({@code hydrogen.comms.provider-secrets.kek}),
 * provider configuration service, append-only delivery event service, pure-JDK SMTP client/sender,
 * Twilio sender delegating to {@link TwilioTransportPort}, and signed webhook service.
 *
 * <p>KEK isolation invariant: mirrors {@code SpedDomainConfig.stabilityLiaisonCipher} — strictly
 * independent from {@code hydrogen.auth.secret-key} and all clinical-notes KEKs, failing closed in
 * production when unset.
 */
@Configuration(proxyBeanMethods = false)
public class CommsProviderDomainConfig {

    private static final Logger log = LoggerFactory.getLogger(CommsProviderDomainConfig.class);

    public static final String PROP_KEK = "hydrogen.comms.provider-secrets.kek";
    public static final String PROP_KEK_VERSION = "hydrogen.comms.provider-secrets.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";
    public static final String CONFORMANCE_PROFILE = "conformance";
    private static final String CONFORMANCE_KEK_LABEL =
            "hydrogen-conformance-only-comms-provider-secrets-kek";

    @Bean("commsProviderCipher")
    @Lazy
    public DistrictEnvelopeCipher commsProviderCipher(
            Environment environment,
            @Qualifier("commsProviderKeyRing") ObjectProvider<KeyRing> customKeyRing) {
        KeyRing provided = customKeyRing.getIfAvailable();
        if (provided != null) {
            return new DistrictEnvelopeCipher(provided);
        }
        String version = environment.getProperty(PROP_KEK_VERSION, DEFAULT_KEK_VERSION).trim();
        String configuredKek = environment.getProperty(PROP_KEK, "");
        if (configuredKek != null && !configuredKek.isBlank()) {
            byte[] raw = Base64.getDecoder().decode(configuredKek.trim());
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, raw)));
            } finally {
                KeyMaterialZeroizer.wipe(raw);
            }
        }
        if (environment.acceptsProfiles(Profiles.of(CONFORMANCE_PROFILE))) {
            log.warn("Profile '{}' active and {} unset; using the conformance-only comms provider secrets KEK (never for real data)",
                    CONFORMANCE_PROFILE, PROP_KEK);
            byte[] key = sha256(CONFORMANCE_KEK_LABEL + ":" + version);
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, key)));
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        }
        if (isFirstRunSetup(environment)) {
            log.info("First-run setup mode: comms provider secrets cipher is locked until {} and tenancy are configured",
                    PROP_KEK);
            KeyEncryptionKey locked = KeyEncryptionKey.generate(version);
            locked.destroy();
            return new DistrictEnvelopeCipher(KeyRing.of(locked));
        }
        throw new IllegalStateException("Missing " + PROP_KEK
                + ": set a base64-encoded 32-byte AES-256 key encryption key (or provide a 'commsProviderKeyRing' KeyRing bean) "
                + "before encrypting or decrypting district communications credentials. "
                + "Refusing to derive from hydrogen.auth.secret-key or reuse clinical-notes KEKs.");
    }

    @Bean
    public CommsAccessService commsAccessService() {
        return new CommsAccessService();
    }

    @Bean
    public CommsDeliveryEventService commsDeliveryEventService(CommsAccessService accessService) {
        return new CommsDeliveryEventService(accessService);
    }

    @Bean
    public CommsProviderConfigService commsProviderConfigService(
            CommsAccessService accessService,
            @Qualifier("commsProviderCipher") ObjectProvider<DistrictEnvelopeCipher> cipherProvider,
            ObjectProvider<AppLockService> appLockProvider,
            Environment environment) {
        return new CommsProviderConfigService(
                accessService,
                cipherProvider::getObject,
                appLockProvider.getIfAvailable(),
                environment);
    }

    @Bean
    @ConditionalOnMissingBean(SmtpWireClient.class)
    public SmtpWireClient smtpWireClient(Environment environment) {
        boolean allowLoopbackPlaintext = environment.getProperty(
                "hydrogen.comms.smtp.allow-loopback-plaintext", Boolean.class, false);
        return new SmtpWireClient(
                (SSLSocketFactory) SSLSocketFactory.getDefault(),
                SmtpWireClient.DEFAULT_CONNECT_TIMEOUT_MS,
                SmtpWireClient.DEFAULT_READ_TIMEOUT_MS,
                allowLoopbackPlaintext);
    }

    @Bean
    public SmtpCommsSender smtpCommsSender(
            CommsAccessService accessService,
            CommsProviderConfigService configService,
            CommsDeliveryEventService eventService,
            SmtpWireClient wireClient,
            ObjectProvider<TenantPoolManager> poolsProvider,
            ObjectProvider<TenantRegistry> registryProvider) {
        return new SmtpCommsSender(
                accessService, configService, eventService, wireClient, poolsProvider, registryProvider);
    }

    @Bean
    public TwilioCommsSender twilioCommsSender(
            CommsAccessService accessService,
            CommsProviderConfigService configService,
            CommsDeliveryEventService eventService,
            OutreachComplianceGuard complianceGuard,
            ObjectProvider<TwilioTransportPort> transportPortProvider,
            ObjectProvider<TenantPoolManager> poolsProvider) {
        return new TwilioCommsSender(
                accessService, configService, eventService, complianceGuard, transportPortProvider, poolsProvider);
    }

    @Bean
    public TwilioWebhookSignatureVerifier twilioWebhookSignatureVerifier() {
        return new TwilioWebhookSignatureVerifier();
    }

    @Bean
    public CommsWebhookService commsWebhookService(
            CommsProviderConfigService configService,
            CommsDeliveryEventService eventService,
            ContactOptOutService optOutService,
            TwilioWebhookSignatureVerifier signatureVerifier,
            ObjectProvider<FamilyMessagingService> familyMessagingServiceProvider) {
        return new CommsWebhookService(
                configService,
                eventService,
                optOutService,
                signatureVerifier,
                familyMessagingServiceProvider != null ? familyMessagingServiceProvider.getIfAvailable() : null);
    }

    private static boolean isFirstRunSetup(Environment environment) {
        if (!environment.getProperty("hydrogen.setup.enabled", Boolean.class, false)) {
            return false;
        }
        String tenancyMode = environment.getProperty("hydrogen.tenancy.mode", "");
        if (tenancyMode != null && !tenancyMode.isBlank()) {
            return false;
        }
        String configuredTokenFile = environment.getProperty("hydrogen.setup.token-file", "");
        Path tokenFile;
        if (configuredTokenFile != null && !configuredTokenFile.isBlank()) {
            tokenFile = Path.of(configuredTokenFile.trim()).toAbsolutePath();
        } else if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win")) {
            tokenFile = Path.of("C:\\ProgramData\\HydrogenSIS\\setup-token.txt").toAbsolutePath();
        } else {
            tokenFile = Path.of(System.getProperty("java.io.tmpdir"), "hydrogen-setup", "setup-token.txt").toAbsolutePath();
        }
        return !Files.exists(tokenFile.resolveSibling("setup.lock"));
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
