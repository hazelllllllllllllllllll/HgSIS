package org.hydrogen.domain.assets;

import java.time.Clock;
import java.time.ZoneId;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.api.WebhookService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring wiring for 1:1 Devices, Chromebooks &amp; Asset Tracking Phase 1 ({@code V032}/{@code V033}).
 * Registers {@link NoOpAssetFeeBridge} by default via {@link ConditionalOnMissingBean} so the Fees
 * module can plug in a live {@link AssetFeeBridge} bean with zero changes to {@code assets}.
 */
@Configuration(proxyBeanMethods = false)
public class AssetDomainConfig {

    @Bean
    AssetAccessService assetAccessService(StudentScopeService studentScope) {
        return new AssetAccessService(studentScope);
    }

    @Bean
    @ConditionalOnMissingBean(AssetFeeBridge.class)
    AssetFeeBridge noOpAssetFeeBridge() {
        return new NoOpAssetFeeBridge();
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
}
