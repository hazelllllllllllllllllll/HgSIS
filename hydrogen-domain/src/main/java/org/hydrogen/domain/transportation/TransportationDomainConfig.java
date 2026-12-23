package org.hydrogen.domain.transportation;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.ZoneId;
import java.util.Base64;
import java.util.Locale;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.transportation.TransportSftpSyncService.HostKeyPinnedSftpClient;
import org.hydrogen.domain.transportation.TransportSftpSyncService.SftpTransferClient;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyMaterialZeroizer;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.spi.transportation.TransportationCompliancePack;
import org.hydrogen.state.mi.transportation.MichiganTransportationPack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Wires Transportation &amp; Daily Dismissal Phase 1 services with a PRIVATE {@link DistrictEnvelopeCipher}
 * (never registered as a Spring bean so it NEVER collides with {@code SpedDomainConfig}'s or
 * {@code HealthDomainConfig}'s cipher).
 */
@Configuration(proxyBeanMethods = false)
public class TransportationDomainConfig {

    private static final Logger log = LoggerFactory.getLogger(TransportationDomainConfig.class);

    public static final String PROP_KEK = "hydrogen.transportation.confidential.kek";
    public static final String PROP_KEK_VERSION = "hydrogen.transportation.confidential.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";
    private static final String CONFORMANCE_PROFILE = "conformance";
    private static final String CONFORMANCE_KEK_LABEL = "hydrogen-conformance-only-transport-confidential-kek";

    @Bean
    TransportationAccessService transportationAccessService(StudentScopeService studentScope) {
        return new TransportationAccessService(studentScope);
    }

    @Bean
    TransportationConfidentialService transportationConfidentialService(
            TransportationAccessService access,
            Environment environment,
            ObjectProvider<KeyRing> customKeyRing) {
        return new TransportationConfidentialService(access, buildCipher(environment, customKeyRing));
    }

    @Bean
    TransportationVendorCodec transportationVendorCodec() {
        return new TransportationVendorCodec();
    }

    @Bean
    TransportationService transportationService(
            TransportationAccessService access,
            TransportationConfidentialService confidential,
            TransportationVendorCodec vendorCodec,
            ObjectProvider<TransportationCompliancePack> compliancePackProvider,
            ObjectProvider<PdfDocumentRenderer> rendererProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        TransportationCompliancePack compliancePack =
                compliancePackProvider.getIfAvailable(MichiganTransportationPack::new);
        PdfDocumentRenderer renderer = rendererProvider.getIfAvailable(PdfDocumentRenderer::new);
        ZoneId zone = ZoneId.of(timeZone);
        return new TransportationService(
                access, confidential, vendorCodec, compliancePack, renderer, Clock.system(zone), zone);
    }

    @Bean
    DailyDismissalService dailyDismissalService(
            TransportationAccessService access,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<PdfDocumentRenderer> rendererProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        PortalAccessService portalAccess = portalAccessProvider.getIfAvailable(PortalAccessService::new);
        PdfDocumentRenderer renderer = rendererProvider.getIfAvailable(PdfDocumentRenderer::new);
        ZoneId zone = ZoneId.of(timeZone);
        return new DailyDismissalService(access, portalAccess, renderer, Clock.system(zone), zone);
    }

    @Bean
    TransportationTodoProvider transportationTodoProvider(
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        return new TransportationTodoProvider(timeZone);
    }

    @Bean
    @ConditionalOnMissingBean(SftpTransferClient.class)
    SftpTransferClient sftpTransferClient() {
        return new HostKeyPinnedSftpClient(
                new MinaSshdHostKeyVerifiedTransport(), false, InetAddress::getAllByName);
    }

    private static DistrictEnvelopeCipher buildCipher(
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
            log.warn("Profile '{}' active and {} unset; using conformance-only transportation confidential KEK",
                    CONFORMANCE_PROFILE, PROP_KEK);
            byte[] key = sha256(CONFORMANCE_KEK_LABEL + ":" + version);
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, key)));
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        }
        if (isFirstRunSetup(environment)) {
            log.info("First-run setup mode: transportation confidential cipher is locked until {} and tenancy are configured", PROP_KEK);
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
                "Missing " + PROP_KEK + ": set a base64-encoded 32-byte AES-256 KEK for Tier-3 confidential transportation.");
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
