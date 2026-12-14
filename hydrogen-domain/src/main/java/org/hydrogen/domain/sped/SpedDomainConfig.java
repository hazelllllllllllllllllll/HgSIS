package org.hydrogen.domain.sped;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Locale;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyMaterialZeroizer;
import org.hydrogen.dr.crypto.KeyRing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/** Wires the Special Education (IEP/504) domain services, AES-256-GCM envelope cipher, and PDF packet renderer. */
@Configuration(proxyBeanMethods = false)
public class SpedDomainConfig {

    private static final Logger log = LoggerFactory.getLogger(SpedDomainConfig.class);

    public static final String PROP_KEK = "hydrogen.sped.clinical-notes.kek";
    public static final String PROP_KEK_VERSION = "hydrogen.sped.clinical-notes.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";
    public static final String CONFORMANCE_PROFILE = "conformance";
    private static final String CONFORMANCE_KEK_LABEL = "hydrogen-conformance-only-sped-clinical-notes-kek";

    @Bean
    SpedAccessService spedAccessService() {
        return new SpedAccessService();
    }

    @Bean
    SupportPlanService supportPlanService(SpedAccessService accessService) {
        return new SupportPlanService(accessService);
    }

    @Bean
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

    @Bean
    ClinicalNoteService clinicalNoteService(
            SpedAccessService accessService, DistrictEnvelopeCipher spedClinicalNoteCipher) {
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
}
