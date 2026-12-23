package org.hydrogen.domain.cafeteria;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyMaterialZeroizer;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack;
import org.hydrogen.spi.payments.PaymentGatewayProvider;
import org.hydrogen.state.mi.cafeteria.MichiganChildNutritionPack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Spring configuration for Cafeteria POS &amp; Child Nutrition Phase 1 services.
 *
 * <p>Keeps the Tier-3 {@link DistrictEnvelopeCipher} strictly private inside
 * {@link CafeteriaEligibilityCipherService} so there is zero bean collision with
 * {@code SpedDomainConfig}, {@code HealthDomainConfig}, or {@code TransportationDomainConfig}.
 */
@Configuration(proxyBeanMethods = false)
public class CafeteriaDomainConfig {

    private static final Logger log = LoggerFactory.getLogger(CafeteriaDomainConfig.class);

    public static final String PROP_KEK = "hydrogen.cafeteria.eligibility.kek";
    public static final String PROP_KEK_VERSION = "hydrogen.cafeteria.eligibility.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";
    private static final String CONFORMANCE_PROFILE = "conformance";
    private static final String CONFORMANCE_KEK_LABEL = "hydrogen-conformance-only-cafeteria-eligibility-kek";

    @Bean
    CafeteriaAccessService cafeteriaAccessService(StudentScopeService studentScope) {
        return new CafeteriaAccessService(studentScope);
    }

    @Bean
    CafeteriaEligibilityCipherService cafeteriaEligibilityCipherService(
            Environment environment,
            ObjectProvider<KeyRing> customKeyRing) {
        return new CafeteriaEligibilityCipherService(buildCipher(environment, customKeyRing));
    }

    @Bean
    CafeteriaCepService cafeteriaCepService(
            CafeteriaAccessService access,
            ObjectProvider<ChildNutritionCompliancePack> packProvider) {
        ChildNutritionCompliancePack pack = packProvider.getIfAvailable(MichiganChildNutritionPack::new);
        return new CafeteriaCepService(access, pack);
    }

    @Bean
    CafeteriaEligibilityService cafeteriaEligibilityService(
            CafeteriaAccessService access,
            CafeteriaEligibilityCipherService cipherService,
            ObjectProvider<ChildNutritionCompliancePack> packProvider,
            ObjectProvider<PdfDocumentRenderer> rendererProvider,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ChildNutritionCompliancePack pack = packProvider.getIfAvailable(MichiganChildNutritionPack::new);
        PdfDocumentRenderer renderer = rendererProvider.getIfAvailable(PdfDocumentRenderer::new);
        PortalAccessService portalAccess = portalAccessProvider.getIfAvailable(PortalAccessService::new);
        ZoneId zone = ZoneId.of(timeZone);
        return new CafeteriaEligibilityService(
                access, cipherService, pack, renderer, portalAccess, Clock.system(zone), zone);
    }

    @Bean
    CafeteriaPosService cafeteriaPosService(
            CafeteriaAccessService access,
            ObjectProvider<ChildNutritionCompliancePack> packProvider,
            ObjectProvider<AppLockService> locksProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ChildNutritionCompliancePack pack = packProvider.getIfAvailable(MichiganChildNutritionPack::new);
        AppLockService locks = locksProvider.getIfAvailable(AppLockService::new);
        ZoneId zone = ZoneId.of(timeZone);
        return new CafeteriaPosService(access, pack, locks, Clock.system(zone), zone);
    }

    @Bean
    CafeteriaAccountAndShiftService cafeteriaAccountAndShiftService(
            CafeteriaAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<AuthSecrets> authSecretsProvider,
            ObjectProvider<PaymentGatewayProvider> paymentGatewayProviders,
            Environment environment,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        AppLockService locks = locksProvider.getIfAvailable(AppLockService::new);
        PortalAccessService portalAccess = portalAccessProvider.getIfAvailable(PortalAccessService::new);
        AuthSecrets authSecrets = authSecretsProvider.getIfAvailable(() -> resolveFallbackAuthSecrets(environment));
        List<PaymentGatewayProvider> providers = paymentGatewayProviders.orderedStream().toList();
        ZoneId zone = ZoneId.of(timeZone);
        return new CafeteriaAccountAndShiftService(
                access, locks, portalAccess, Clock.system(zone), zone, authSecrets, providers);
    }

    @Bean
    CafeteriaClaimPdfService cafeteriaClaimPdfService(
            CafeteriaAccessService access,
            ObjectProvider<PdfDocumentRenderer> rendererProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        PdfDocumentRenderer renderer = rendererProvider.getIfAvailable(PdfDocumentRenderer::new);
        ZoneId zone = ZoneId.of(timeZone);
        return new CafeteriaClaimPdfService(access, renderer, Clock.system(zone), zone);
    }

    @Bean
    CafeteriaTodoProvider cafeteriaTodoProvider(
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ZoneId zone = ZoneId.of(timeZone);
        return new CafeteriaTodoProvider(Clock.system(zone), zone);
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
            log.warn("Profile '{}' active and {} unset; using conformance-only cafeteria eligibility KEK",
                    CONFORMANCE_PROFILE, PROP_KEK);
            byte[] key = sha256(CONFORMANCE_KEK_LABEL + ":" + version);
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, key)));
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        }
        if (isFirstRunSetup(environment)) {
            log.info("First-run setup mode: cafeteria eligibility cipher is locked until {} and tenancy are configured", PROP_KEK);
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
                "Missing " + PROP_KEK + ": set a base64-encoded 32-byte AES-256 KEK for Tier-3 cafeteria eligibility.");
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
        } else if (File.separatorChar == '\\') {
            tokenFile = Path.of("C:\\ProgramData\\HydrogenSIS\\setup-token.txt").toAbsolutePath();
        } else {
            tokenFile = Path.of(System.getProperty("java.io.tmpdir"), "hydrogen-setup", "setup-token.txt").toAbsolutePath();
        }
        return !Files.exists(tokenFile.resolveSibling("setup.lock"));
    }

    private static AuthSecrets resolveFallbackAuthSecrets(Environment environment) {
        String configuredAuth = environment.getProperty("hydrogen.auth.secret-key", "");
        if (configuredAuth != null && !configuredAuth.isBlank()) {
            return AuthSecrets.fromBase64(configuredAuth);
        }
        String cafeteriaKek = environment.getProperty(PROP_KEK, "");
        if (cafeteriaKek != null && !cafeteriaKek.isBlank()) {
            return new AuthSecrets(sha256("hydrogen-cafeteria-gateway-fallback:" + cafeteriaKek.trim()));
        }
        return new AuthSecrets(sha256("hydrogen-conformance-only-cafeteria-gateway-key"));
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
