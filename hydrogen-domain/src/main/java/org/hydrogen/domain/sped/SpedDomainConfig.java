package org.hydrogen.domain.sped;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Comparator;
import java.util.Locale;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyMaterialZeroizer;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.spi.PackKey;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.StateCompliancePackRegistry;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/** Wires the Special Education (IEP/504) domain services, AES-256-GCM envelope cipher, and PDF packet renderer. */
@Configuration(proxyBeanMethods = false)
public class SpedDomainConfig {

    private static final Logger log = LoggerFactory.getLogger(SpedDomainConfig.class);

    public static final String PROP_KEK = "hydrogen.sped.clinical-notes.kek";
    public static final String PROP_KEK_VERSION = "hydrogen.sped.clinical-notes.kek-version";
    public static final String PROP_STABILITY_KEK = "hydrogen.sped.stability-liaison.kek";
    public static final String PROP_STABILITY_KEK_VERSION = "hydrogen.sped.stability-liaison.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";
    public static final String CONFORMANCE_PROFILE = "conformance";
    private static final String CONFORMANCE_KEK_LABEL = "hydrogen-conformance-only-sped-clinical-notes-kek";
    private static final String CONFORMANCE_STABILITY_KEK_LABEL =
            "hydrogen-conformance-only-sped-stability-liaison-kek";

    @Bean
    SpedAccessService spedAccessService() {
        return new SpedAccessService();
    }

    @Bean
    SupportPlanService supportPlanService(
            SpedAccessService accessService, ObjectProvider<AppLockService> appLockProvider) {
        return new SupportPlanService(accessService, appLockProvider.getIfAvailable());
    }

    @Bean("spedClinicalNoteCipher")
    @Primary
    DistrictEnvelopeCipher spedClinicalNoteCipher(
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
            // Conformance / local preview only: a fixed, well-known KEK so notes written in one conformance run stay
            // readable in the next. ConformanceConfig refuses to boot the conformance profile alongside production.
            log.warn("Profile '{}' active and {} unset; using the conformance-only clinical notes KEK (never for real data)",
                    CONFORMANCE_PROFILE, PROP_KEK);
            byte[] key = sha256(CONFORMANCE_KEK_LABEL + ":" + version);
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, key)));
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        }
        if (isFirstRunSetup(environment)) {
            // First-run setup mode: no district database exists yet, and only /setup is reachable.
            // Hold a destroyed KEK so zero key material exists and any accidental cipher call fails closed.
            log.info("First-run setup mode: clinical-notes cipher is locked until {} and tenancy are configured", PROP_KEK);
            KeyEncryptionKey locked = KeyEncryptionKey.generate(version);
            locked.destroy();
            return new DistrictEnvelopeCipher(KeyRing.of(locked));
        }
        // Production: the clinical-notes KEK is an independent secret. It is NEVER derived from, or coupled to,
        // hydrogen.auth.secret-key (rotating or leaking one must not touch the other), and there is no ephemeral
        // fallback that would make already-written notes undecryptable after a restart.
        throw new IllegalStateException("Missing " + PROP_KEK + ": set a base64-encoded 32-byte AES-256 key encryption "
                + "key (or provide a KeyRing bean) before starting with Tier 3 clinical notes enabled. "
                + "Refusing to derive it from hydrogen.auth.secret-key or to generate an ephemeral one.");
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

    @Bean("stabilityLiaisonCipher")
    @Lazy
    DistrictEnvelopeCipher stabilityLiaisonCipher(
            Environment environment,
            @Qualifier("stabilityLiaisonKeyRing") ObjectProvider<KeyRing> customKeyRing) {
        KeyRing provided = customKeyRing.getIfAvailable();
        if (provided != null) {
            return new DistrictEnvelopeCipher(provided);
        }
        String version = environment.getProperty(PROP_STABILITY_KEK_VERSION, DEFAULT_KEK_VERSION).trim();
        String configuredKek = environment.getProperty(PROP_STABILITY_KEK, "");
        if (configuredKek != null && !configuredKek.isBlank()) {
            byte[] raw = Base64.getDecoder().decode(configuredKek.trim());
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, raw)));
            } finally {
                KeyMaterialZeroizer.wipe(raw);
            }
        }
        if (environment.acceptsProfiles(Profiles.of(CONFORMANCE_PROFILE))) {
            // Conformance / local preview only: distinct well-known KEK isolated from clinical notes.
            log.warn("Profile '{}' active and {} unset; using the conformance-only stability liaison KEK (never for real data)",
                    CONFORMANCE_PROFILE, PROP_STABILITY_KEK);
            byte[] key = sha256(CONFORMANCE_STABILITY_KEK_LABEL + ":" + version);
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, key)));
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        }
        if (isFirstRunSetup(environment)) {
            log.info("First-run setup mode: stability-liaison cipher is locked until {} and tenancy are configured",
                    PROP_STABILITY_KEK);
            KeyEncryptionKey locked = KeyEncryptionKey.generate(version);
            locked.destroy();
            return new DistrictEnvelopeCipher(KeyRing.of(locked));
        }
        // Production: the Tier-3B stability-liaison KEK is strictly independent from both
        // hydrogen.sped.clinical-notes.kek and hydrogen.auth.secret-key.
        throw new IllegalStateException("Missing " + PROP_STABILITY_KEK + ": set a base64-encoded 32-byte AES-256 "
                + "key encryption key (or provide a 'stabilityLiaisonKeyRing' KeyRing bean) before starting with "
                + "Tier-3B stability liaison enabled. Refusing to reuse " + PROP_KEK
                + " or derive from hydrogen.auth.secret-key.");
    }

    @Bean
    ClinicalNoteService clinicalNoteService(
            SpedAccessService accessService,
            @Qualifier("spedClinicalNoteCipher") DistrictEnvelopeCipher spedClinicalNoteCipher) {
        return new ClinicalNoteService(accessService, spedClinicalNoteCipher);
    }

    @Bean
    SupportPlanPdfService supportPlanPdfService(
            SpedAccessService accessService,
            SupportPlanService supportPlanService,
            ClinicalNoteService clinicalNoteService,
            ObjectProvider<PdfDocumentRenderer> rendererProvider) {
        PdfDocumentRenderer renderer = rendererProvider.getIfAvailable(PdfDocumentRenderer::new);
        return new SupportPlanPdfService(accessService, supportPlanService, clinicalNoteService, renderer);
    }

    @Bean
    SpecialProgramsCompliancePack specialProgramsCompliancePack(
            ObjectProvider<StateCompliancePackRegistry> registryProvider, Environment environment) {
        String stateCode = environment.getProperty("hydrogen.state-code", "MI").trim().toUpperCase(Locale.ROOT);
        try {
            StateCompliancePackRegistry registry = registryProvider.getIfAvailable(
                    StateCompliancePackRegistry::fromServiceLoader);
            if (registry != null) {
                Optional<SpecialProgramsCompliancePack> resolved = registry.keys().stream()
                        .filter(k -> k.stateCode().equalsIgnoreCase(stateCode))
                        .max(Comparator.comparingInt(PackKey::schoolYearStart))
                        .flatMap(k -> registry.find(k.stateCode(), k.schoolYearStart()))
                        .flatMap(StateCompliancePack::specialProgramsPack);
                if (resolved.isPresent()) {
                    return resolved.get();
                }
            }
        } catch (RuntimeException | ServiceConfigurationError | LinkageError e) {
            log.warn("Could not resolve SpecialProgramsCompliancePack via registry; defaulting to Michigan MARSE pack", e);
        }
        return MichiganSpecialProgramsPack.INSTANCE;
    }

    @Bean
    SpedDistrictSettingsService spedDistrictSettingsService(
            SpedAccessService accessService, SpecialProgramsCompliancePack compliancePack) {
        return new SpedDistrictSettingsService(accessService, compliancePack);
    }

    @Bean
    SpedReferralEvaluationService spedReferralEvaluationService(
            SpedAccessService accessService,
            SpedDistrictSettingsService settingsService,
            @Qualifier("spedClinicalNoteCipher") DistrictEnvelopeCipher spedClinicalNoteCipher,
            ObjectProvider<AppLockService> appLockProvider) {
        return new SpedReferralEvaluationService(
                accessService, settingsService, spedClinicalNoteCipher, appLockProvider.getIfAvailable());
    }

    @Bean
    SpedComplianceDocumentService spedComplianceDocumentService(
            SpedAccessService accessService,
            SpedDistrictSettingsService settingsService,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<AppLockService> appLockProvider) {
        return new SpedComplianceDocumentService(
                accessService,
                settingsService,
                portalAccessProvider.getIfAvailable(PortalAccessService::new),
                appLockProvider.getIfAvailable());
    }

    @Bean
    SpedBehaviorMdrService spedBehaviorMdrService(
            SpedAccessService accessService,
            SpedDistrictSettingsService settingsService,
            ObjectProvider<AppLockService> appLockProvider) {
        return new SpedBehaviorMdrService(accessService, settingsService, appLockProvider.getIfAvailable());
    }

    @Bean
    SpedServiceDeliveryService spedServiceDeliveryService(
            SpedAccessService accessService, ObjectProvider<AppLockService> appLockProvider) {
        return new SpedServiceDeliveryService(accessService, appLockProvider.getIfAvailable());
    }

    @Bean
    SpedGoalProgressService spedGoalProgressService(
            SpedAccessService accessService,
            ObjectProvider<PdfDocumentRenderer> rendererProvider,
            ObjectProvider<AppLockService> appLockProvider) {
        return new SpedGoalProgressService(
                accessService,
                rendererProvider.getIfAvailable(PdfDocumentRenderer::new),
                appLockProvider.getIfAvailable());
    }

    @Bean
    SpedAccommodationReceiptService spedAccommodationReceiptService(
            SpedAccessService accessService, SpedDistrictSettingsService settingsService) {
        return new SpedAccommodationReceiptService(accessService, settingsService);
    }

    @Bean
    SpedMedicaidSbsService spedMedicaidSbsService(
            SpedAccessService accessService,
            SpedDistrictSettingsService settingsService,
            SpecialProgramsCompliancePack compliancePack,
            ObjectProvider<AppLockService> appLockProvider) {
        return new SpedMedicaidSbsService(
                accessService, settingsService, compliancePack, appLockProvider.getIfAvailable());
    }

    @Bean
    SpedPortalService spedPortalService(
            ObjectProvider<PortalAccessService> portalAccessProvider,
            SpedComplianceDocumentService complianceDocumentService,
            SpedDistrictSettingsService settingsService,
            SpedGoalProgressService goalProgressService) {
        return new SpedPortalService(
                portalAccessProvider.getIfAvailable(PortalAccessService::new),
                complianceDocumentService,
                settingsService,
                goalProgressService);
    }

    @Bean
    SpedCustomFormService spedCustomFormService(
            SpedAccessService accessService,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            SpedComplianceDocumentService complianceDocumentService,
            SpedDistrictSettingsService settingsService) {
        return new SpedCustomFormService(
                accessService,
                portalAccessProvider.getIfAvailable(PortalAccessService::new),
                complianceDocumentService,
                settingsService);
    }

    @Bean
    SpecialProgramsTodoProvider specialProgramsTodoProvider(
            SpedAccessService accessService, SpedDistrictSettingsService settingsService) {
        return new SpecialProgramsTodoProvider(accessService, settingsService);
    }

    @Bean
    StabilityAccessService stabilityAccessService() {
        return new StabilityAccessService();
    }

    @Bean
    @Lazy
    StabilityLiaisonService stabilityLiaisonService(
            StabilityAccessService stabilityAccessService,
            SpedDistrictSettingsService settingsService,
            @Qualifier("stabilityLiaisonCipher") DistrictEnvelopeCipher stabilityLiaisonCipher,
            ObjectProvider<AppLockService> appLockProvider) {
        return new StabilityLiaisonService(
                stabilityAccessService, settingsService, stabilityLiaisonCipher, appLockProvider.getIfAvailable());
    }

    @Bean
    SpecialProgramsMultiService specialProgramsMultiService(
            SpedDistrictSettingsService settingsService,
            ObjectProvider<AppLockService> appLockProvider) {
        return new SpecialProgramsMultiService(settingsService, appLockProvider.getIfAvailable());
    }
}
