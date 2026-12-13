package org.hydrogen.domain.sped;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import javax.crypto.KDF;
import javax.crypto.spec.HKDFParameterSpec;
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

/** Wires the Special Education (IEP/504) domain services, AES-256-GCM envelope cipher, and PDF packet renderer. */
@Configuration(proxyBeanMethods = false)
public class SpedDomainConfig {

    private static final Logger log = LoggerFactory.getLogger(SpedDomainConfig.class);

    public static final String PROP_KEK = "hydrogen.sped.clinical-notes.kek";
    public static final String PROP_KEK_VERSION = "hydrogen.sped.clinical-notes.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";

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
        String authSecret = environment.getProperty("hydrogen.auth.secret-key", "");
        if (authSecret != null && !authSecret.isBlank()) {
            byte[] ikm = Base64.getDecoder().decode(authSecret.trim());
            byte[] derived = null;
            try {
                KDF kdf = KDF.getInstance("HKDF-SHA256");
                derived = kdf.deriveData(HKDFParameterSpec.ofExtract()
                        .addIKM(ikm)
                        .addSalt("hydrogen-sped-clinical-notes-salt-v1".getBytes(StandardCharsets.UTF_8))
                        .thenExpand(("hydrogen-sped-clinical-notes-kek:" + version).getBytes(StandardCharsets.UTF_8),
                                KeyEncryptionKey.KEY_BYTES));
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, derived)));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Failed to derive clinical notes KEK via HKDF-SHA256", e);
            } finally {
                KeyMaterialZeroizer.wipe(ikm);
                if (derived != null) {
                    KeyMaterialZeroizer.wipe(derived);
                }
            }
        }
        log.warn("Neither {} nor hydrogen.auth.secret-key is set; generating an ephemeral {} KEK for clinical notes",
                PROP_KEK, version);
        return new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate(version)));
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
