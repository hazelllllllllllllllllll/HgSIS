package org.hydrogen.domain.fees;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyMaterialZeroizer;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.spi.payments.PaymentGatewayProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Spring configuration for Fees, Fines, Athletics &amp; Student Accounts Phase 1 ({@code V028}/{@code V029}).
 *
 * <p>Constructs an independent Tier-3 AES-256-GCM {@link DistrictEnvelopeCipher} PRIVATELY inside this
 * configuration (never registered as a Spring bean) so there is zero {@code NoUniqueBeanDefinitionException}
 * collision with {@code SpedDomainConfig}, {@code HealthDomainConfig}, or {@code TransportationDomainConfig}.
 */
@Configuration(proxyBeanMethods = false)
public class FeeDomainConfig {

    private static final Logger log = LoggerFactory.getLogger(FeeDomainConfig.class);

    public static final String PROP_KEK = "hydrogen.fees.waiver.kek";
    public static final String PROP_KEK_VERSION = "hydrogen.fees.waiver.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";
    private static final String CONFORMANCE_PROFILE = "conformance";
    private static final String CONFORMANCE_KEK_LABEL = "hydrogen-conformance-only-fees-waiver-kek";

    @Bean
    FeeAccessService feeAccessService(StudentScopeService studentScope) {
        return new FeeAccessService(studentScope);
    }

    @Bean
    FeeWaiverCipherService feeWaiverCipherService(
            FeeAccessService access,
            Environment environment,
            ObjectProvider<KeyRing> customKeyRing) {
        return new FeeWaiverCipherService(access, buildPrivateCipher(environment, customKeyRing));
    }

    @Bean
    FeeLedgerService feeLedgerService(
            FeeAccessService access,
            FeeWaiverCipherService waiverCipher,
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<PortalAccessService> portalAccessProvider) {
        return new FeeLedgerService(
                access,
                waiverCipher,
                locksProvider.getIfAvailable(AppLockService::new),
                portalAccessProvider.getIfAvailable(PortalAccessService::new));
    }

    @Bean
    FeeCashierService feeCashierService(
            FeeAccessService access,
            FeeLedgerService ledger,
            ObjectProvider<AppLockService> locksProvider) {
        return new FeeCashierService(access, ledger, locksProvider.getIfAvailable(AppLockService::new));
    }

    @Bean
    FeeGlExportService feeGlExportService(
            FeeAccessService access,
            FeeLedgerService ledger,
            ObjectProvider<AppLockService> locksProvider) {
        return new FeeGlExportService(access, ledger, locksProvider.getIfAvailable(AppLockService::new));
    }

    @Bean
    FeePdfService feePdfService(
            FeeAccessService access,
            FeeLedgerService ledger,
            FeeCashierService cashier,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<PdfDocumentRenderer> rendererProvider) {
        return new FeePdfService(
                access,
                ledger,
                cashier,
                portalAccessProvider.getIfAvailable(PortalAccessService::new),
                rendererProvider.getIfAvailable(PdfDocumentRenderer::new));
    }

    @Bean
    FeeGatewayConfigService feeGatewayConfigService(
            FeeAccessService access,
            FeeLedgerService ledger,
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<AuthSecrets> authSecretsProvider,
            ObjectProvider<PaymentGatewayProvider> spiProviders,
            ObjectProvider<Clock> clockProvider,
            Environment environment) {
        AuthSecrets secrets = authSecretsProvider.getIfAvailable(() -> resolveFallbackAuthSecrets(environment));
        List<PaymentGatewayProvider> providers = spiProviders.orderedStream().toList();
        return new FeeGatewayConfigService(
                access,
                ledger,
                locksProvider.getIfAvailable(AppLockService::new),
                secrets,
                providers,
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    FeeOnlineCheckoutService feeOnlineCheckoutService(
            FeeAccessService access,
            FeeLedgerService ledger,
            FeeWaiverCipherService waiverCipher,
            FeeGatewayConfigService gatewayConfig,
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<Clock> clockProvider) {
        return new FeeOnlineCheckoutService(
                access,
                ledger,
                waiverCipher,
                gatewayConfig,
                locksProvider.getIfAvailable(AppLockService::new),
                portalAccessProvider.getIfAvailable(PortalAccessService::new),
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    FeeNoticeService feeNoticeService(
            FeeAccessService access,
            ObjectProvider<OutreachSettings> outreachSettingsProvider) {
        return new FeeNoticeService(access, outreachSettingsProvider.getIfAvailable(OutreachSettings::defaults));
    }

    private static AuthSecrets resolveFallbackAuthSecrets(Environment environment) {
        String configuredAuth = environment.getProperty("hydrogen.auth.secret-key", "");
        if (configuredAuth != null && !configuredAuth.isBlank()) {
            return AuthSecrets.fromBase64(configuredAuth);
        }
        String feeKek = environment.getProperty(PROP_KEK, "");
        if (feeKek != null && !feeKek.isBlank()) {
            return new AuthSecrets(sha256("hydrogen-fees-gateway-fallback:" + feeKek.trim()));
        }
        return new AuthSecrets(sha256("hydrogen-conformance-only-fees-gateway-key"));
    }

    private static DistrictEnvelopeCipher buildPrivateCipher(
            Environment environment, ObjectProvider<KeyRing> customKeyRing) {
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
            log.warn("Profile '{}' active and {} unset; using conformance-only fees waiver KEK",
                    CONFORMANCE_PROFILE, PROP_KEK);
            byte[] key = sha256(CONFORMANCE_KEK_LABEL + ":" + version);
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, key)));
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        }
        if (isFirstRunSetup(environment)) {
            log.info("First-run setup mode: fees waiver cipher is locked until {} and tenancy are configured", PROP_KEK);
            KeyEncryptionKey locked = KeyEncryptionKey.generate(version);
            locked.destroy();
            return new DistrictEnvelopeCipher(KeyRing.of(locked));
        }
        String fallbackSpedKek = environment.getProperty("hydrogen.sped.clinical-notes.kek", "");
        if (fallbackSpedKek != null && !fallbackSpedKek.isBlank()) {
            byte[] raw = Base64.getDecoder().decode(fallbackSpedKek.trim());
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, raw)));
            } finally {
                KeyMaterialZeroizer.wipe(raw);
            }
        }
        throw new IllegalStateException(
                "Missing " + PROP_KEK + ": set a base64-encoded 32-byte AES-256 KEK for Tier-3 confidential fee waivers.");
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

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
