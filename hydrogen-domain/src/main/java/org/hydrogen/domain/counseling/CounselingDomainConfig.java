package org.hydrogen.domain.counseling;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Locale;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyMaterialZeroizer;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.spi.counseling.CounselingCompliancePack;
import org.hydrogen.state.mi.counseling.MichiganCounselingPack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Wires Counseling Caseloads, Michigan 7-12 EDP, Tier-2 Desk, Smart Home To-Dos, and an independent
 * Tier-3 AES-256-GCM envelope cipher (kept private to avoid bean collisions with
 * {@code SpedDomainConfig} and {@code HealthDomainConfig}).
 */
@Configuration(proxyBeanMethods = false)
public class CounselingDomainConfig {

    private static final Logger log = LoggerFactory.getLogger(CounselingDomainConfig.class);

    public static final String PROP_KEK = "hydrogen.counseling.confidential-notes.kek";
    public static final String PROP_KEK_VERSION = "hydrogen.counseling.confidential-notes.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";
    private static final String CONFORMANCE_PROFILE = "conformance";
    private static final String CONFORMANCE_KEK_LABEL = "hydrogen-conformance-only-counseling-confidential-notes-kek";

    @Bean
    CounselingCompliancePack counselingCompliancePack() {
        return new MichiganCounselingPack();
    }

    @Bean
    CounselingAccessService counselingAccessService(StudentScopeService studentScope) {
        return new CounselingAccessService(studentScope);
    }

    @Bean
    CounselingCaseloadService counselingCaseloadService(
            CounselingAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            CounselingCompliancePack counselingPack) {
        AppLockService locks = locksProvider.getIfAvailable(AppLockService::new);
        return new CounselingCaseloadService(access, locks, counselingPack);
    }

    @Bean
    CounselingEdpService counselingEdpService(
            CounselingAccessService access,
            CounselingCaseloadService caseloads,
            CounselingCompliancePack counselingPack,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<PdfDocumentRenderer> rendererProvider) {
        PortalAccessService portalAccess = portalAccessProvider.getIfAvailable(PortalAccessService::new);
        PdfDocumentRenderer renderer = rendererProvider.getIfAvailable(PdfDocumentRenderer::new);
        return new CounselingEdpService(access, caseloads, counselingPack, portalAccess, renderer);
    }

    @Bean
    CounselingNoteService counselingNoteService(
            CounselingAccessService access,
            Environment environment,
            ObjectProvider<KeyRing> customKeyRing,
            ObjectProvider<PdfDocumentRenderer> rendererProvider) {
        PdfDocumentRenderer renderer = rendererProvider.getIfAvailable(PdfDocumentRenderer::new);
        return new CounselingNoteService(access, buildCipher(environment, customKeyRing), renderer);
    }

    @Bean
    CounselingDeskService counselingDeskService(
            CounselingAccessService access,
            CounselingCaseloadService caseloads,
            CounselingEdpService edpService,
            CounselingCompliancePack counselingPack) {
        return new CounselingDeskService(access, caseloads, edpService, counselingPack);
    }

    @Bean
    EwsCalculationService ewsCalculationService(
            CounselingAccessService access,
            CounselingCaseloadService caseloads,
            CounselingCompliancePack counselingPack) {
        return new EwsCalculationService(access, caseloads, counselingPack);
    }

    @Bean
    MtssInterventionService mtssInterventionService(
            CounselingAccessService access,
            CounselingCaseloadService caseloads,
            CounselingCompliancePack counselingPack,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<PdfDocumentRenderer> rendererProvider) {
        PortalAccessService portalAccess = portalAccessProvider.getIfAvailable(PortalAccessService::new);
        PdfDocumentRenderer renderer = rendererProvider.getIfAvailable(PdfDocumentRenderer::new);
        return new MtssInterventionService(access, caseloads, counselingPack, portalAccess, renderer);
    }

    @Bean
    CounselingTodoProvider counselingTodoProvider(
            CounselingAccessService access,
            CounselingCompliancePack counselingPack) {
        return new CounselingTodoProvider(access, counselingPack);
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
            log.warn("Profile '{}' active and {} unset; using conformance-only counseling confidential notes KEK",
                    CONFORMANCE_PROFILE, PROP_KEK);
            byte[] key = sha256(CONFORMANCE_KEK_LABEL + ":" + version);
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, key)));
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        }
        if (isFirstRunSetup(environment)) {
            log.info("First-run setup mode: counseling confidential-notes cipher is locked until {} and tenancy are configured", PROP_KEK);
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
        throw new IllegalStateException("Missing " + PROP_KEK + ": set a base64-encoded 32-byte AES-256 KEK for Tier-3 counseling confidential notes.");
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
