package org.hydrogen.domain.assets;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.ZoneId;
import java.util.List;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.api.WebhookService;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.dataworkspace.DataWorkspaceCsvExporter;
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.spi.assets.AssetDirectorySyncProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Spring wiring for 1:1 Devices, Chromebooks &amp; Asset Tracking Phase 1 &amp; Phase 2 ({@code V032}/{@code V033}).
 *
 * <p>Registers live {@link FeesAssetFeeBridge} whenever {@link FeeLedgerService} is present in the
 * application context (checking {@code dbo.district_modules('fees') = 1} at runtime), falling back
 * cleanly to {@link NoOpAssetFeeBridge} when Fees is absent.
 */
@Configuration(proxyBeanMethods = false)
public class AssetDomainConfig {

    @Bean
    AssetAccessService assetAccessService(StudentScopeService studentScope) {
        return new AssetAccessService(studentScope);
    }

    @Bean
    @ConditionalOnMissingBean(AssetFeeBridge.class)
    AssetFeeBridge assetFeeBridge(
            ObjectProvider<FeeLedgerService> feeLedgerProvider,
            ObjectProvider<FeeAccessService> feeAccessProvider,
            ObjectProvider<AppLockService> locksProvider) {
        FeeLedgerService feeLedger = feeLedgerProvider.getIfAvailable();
        if (feeLedger == null) {
            return new NoOpAssetFeeBridge();
        }
        return new FeesAssetFeeBridge(
                feeLedger,
                feeAccessProvider.getIfAvailable(),
                locksProvider.getIfAvailable(AppLockService::new));
    }

    @Bean
    AssetInventoryService assetInventoryService(
            AssetAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<WebhookService> webhookProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ZoneId zone = ZoneId.of(timeZone);
        AppLockService locks = locksProvider.getIfAvailable(AppLockService::new);
        PortalAccessService portalAccess = portalAccessProvider.getIfAvailable(PortalAccessService::new);
        return new AssetInventoryService(
                access, locks, portalAccess, webhookProvider.getIfAvailable(), Clock.system(zone), zone);
    }

    @Bean
    AssetKioskService assetKioskService(
            AssetAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            AssetFeeBridge feeBridge,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ZoneId zone = ZoneId.of(timeZone);
        AppLockService locks = locksProvider.getIfAvailable(AppLockService::new);
        return new AssetKioskService(access, locks, feeBridge, Clock.system(zone), zone);
    }

    @Bean
    AssetRepairService assetRepairService(
            AssetAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            AssetFeeBridge feeBridge,
            ObjectProvider<WebhookService> webhookProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ZoneId zone = ZoneId.of(timeZone);
        AppLockService locks = locksProvider.getIfAvailable(AppLockService::new);
        return new AssetRepairService(
                access, locks, feeBridge, webhookProvider.getIfAvailable(), Clock.system(zone), zone);
    }

    @Bean
    AssetMdmSyncService assetMdmSyncService(
            AssetAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<AuthSecrets> authSecretsProvider,
            ObjectProvider<DataWorkspaceCsvExporter> csvExporterProvider,
            ObjectProvider<AssetDirectorySyncProvider> spiProviders,
            Environment environment,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ZoneId zone = ZoneId.of(timeZone);
        AppLockService locks = locksProvider.getIfAvailable(AppLockService::new);
        AuthSecrets secrets = authSecretsProvider.getIfAvailable(() -> resolveFallbackAuthSecrets(environment));
        DataWorkspaceCsvExporter exporter = csvExporterProvider.getIfAvailable(DataWorkspaceCsvExporter::new);
        List<AssetDirectorySyncProvider> providers = spiProviders.orderedStream().toList();
        return new AssetMdmSyncService(access, locks, secrets, exporter, providers, Clock.system(zone), zone);
    }

    @Bean
    AssetWithdrawalGuardService assetWithdrawalGuardService(
            AssetAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            AssetFeeBridge feeBridge,
            ObjectProvider<WebhookService> webhookProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ZoneId zone = ZoneId.of(timeZone);
        AppLockService locks = locksProvider.getIfAvailable(AppLockService::new);
        return new AssetWithdrawalGuardService(
                access, locks, feeBridge, webhookProvider.getIfAvailable(), Clock.system(zone), zone);
    }

    @Bean
    AssetPdfService assetPdfService(
            AssetAccessService access,
            ObjectProvider<PdfDocumentRenderer> rendererProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ZoneId zone = ZoneId.of(timeZone);
        PdfDocumentRenderer renderer = rendererProvider.getIfAvailable(PdfDocumentRenderer::new);
        return new AssetPdfService(access, renderer, Clock.system(zone), zone);
    }

    @Bean
    AssetsTodoProvider assetsTodoProvider(
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        return new AssetsTodoProvider(ZoneId.of(timeZone));
    }

    private static AuthSecrets resolveFallbackAuthSecrets(Environment environment) {
        String configured = environment.getProperty("hydrogen.auth.secret-key", "");
        if (configured != null && !configured.isBlank()) {
            return AuthSecrets.fromBase64(configured);
        }
        try {
            byte[] key = MessageDigest.getInstance("SHA-256")
                    .digest("hydrogen-conformance-only-assets-mdm-key".getBytes(StandardCharsets.UTF_8));
            return new AuthSecrets(key);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
