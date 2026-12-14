package org.hydrogen.domain.health;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.ZoneId;
import java.util.Base64;
import java.util.Comparator;
import java.util.Locale;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyMaterialZeroizer;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.spi.PackKey;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.StateCompliancePackRegistry;
import org.hydrogen.state.mi.Michigan2026StatePack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Wires School Health &amp; Clinic Phase 1 services, an independent Tier-3 AES-256-GCM envelope cipher
 * (kept private to avoid bean collisions with {@code SpedDomainConfig}), and state-neutral
 * {@link StateCompliancePack} lookup.
 */
@Configuration(proxyBeanMethods = false)
public class HealthDomainConfig {

    private static final Logger log = LoggerFactory.getLogger(HealthDomainConfig.class);

    public static final String PROP_KEK = "hydrogen.health.clinical-notes.kek";
    public static final String PROP_KEK_VERSION = "hydrogen.health.clinical-notes.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";
    private static final String CONFORMANCE_PROFILE = "conformance";
    private static final String CONFORMANCE_KEK_LABEL = "hydrogen-conformance-only-health-clinical-notes-kek";

    @Bean
    HealthAccessService healthAccessService(StudentScopeService studentScope) {
        return new HealthAccessService(studentScope);
    }

    @Bean
    HealthClinicalNoteService healthClinicalNoteService(
            HealthAccessService access,
            Environment environment,
            ObjectProvider<KeyRing> customKeyRing) {
        return new HealthClinicalNoteService(access, buildCipher(environment, customKeyRing));
    }

    @Bean
    HealthPhase1Service healthPhase1Service(
            HealthAccessService access,
            HealthClinicalNoteService clinicalNotes,
            @Value("${hydrogen.state-code:MI}") String stateCode) {
        return new HealthPhase1Service(access, clinicalNotes, resolveStatePack(stateCode));
    }

    @Bean
    HealthPhase2Service healthPhase2Service(HealthAccessService access) {
        return new HealthPhase2Service(access);
    }

    @Bean
    HealthNoticeService healthNoticeService(
            HealthAccessService access,
            HealthPhase1Service healthPhase1,
            ObjectProvider<PdfDocumentRenderer> rendererProvider,
            @Value("${hydrogen.state-code:MI}") String stateCode,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        PdfDocumentRenderer renderer = rendererProvider.getIfAvailable(PdfDocumentRenderer::new);
        ZoneId zone = ZoneId.of(timeZone);
        return new HealthNoticeService(access, healthPhase1, resolveStatePack(stateCode), renderer, Clock.system(zone), zone);
    }

    private static StateCompliancePack resolveStatePack(String stateCode) {
        StateCompliancePackRegistry registry = StateCompliancePackRegistry.fromServiceLoader();
        String wanted = stateCode == null ? "MI" : stateCode.trim().toUpperCase(Locale.ROOT);
        return registry.keys().stream()
                .filter(k -> k.stateCode().equalsIgnoreCase(wanted))
                .max(Comparator.comparingInt(PackKey::schoolYearStart))
                .flatMap(k -> registry.find(k.stateCode(), k.schoolYearStart()))
                .orElseGet(Michigan2026StatePack::new);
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
            log.warn("Profile '{}' active and {} unset; using conformance-only health clinical notes KEK",
                    CONFORMANCE_PROFILE, PROP_KEK);
            byte[] key = sha256(CONFORMANCE_KEK_LABEL + ":" + version);
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, key)));
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        }
        if (isFirstRunSetup(environment)) {
            log.info("First-run setup mode: health clinical-notes cipher is locked until {} and tenancy are configured", PROP_KEK);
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
        throw new IllegalStateException("Missing " + PROP_KEK + ": set a base64-encoded 32-byte AES-256 KEK for Tier-3 health clinical notes.");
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
