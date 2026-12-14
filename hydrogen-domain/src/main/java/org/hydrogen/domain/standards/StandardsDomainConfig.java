package org.hydrogen.domain.standards;

import java.time.Clock;
import org.hydrogen.domain.grading.gradebook.GradebookAccessService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.reportcards.ReportCardAccessService;
import org.hydrogen.domain.reportcards.ReportCardPublishingService;
import org.hydrogen.spi.standards.StandardsCatalogPack;
import org.hydrogen.state.mi.standards.MichiganK5StandardsPack;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the K-5 standards services plus Phase 2 bulk report card printing and family portal standards/report card
 * services. Optional collaborators are resolved via {@link ObjectProvider} so focused test contexts that import
 * only {@code StandardsDomainConfig} still boot cleanly.
 */
@Configuration(proxyBeanMethods = false)
public class StandardsDomainConfig {

    @Bean
    StandardsAccessService standardsAccessService(GradebookAccessService gradebookAccess) {
        return new StandardsAccessService(gradebookAccess);
    }

    @Bean
    StandardsCatalogService standardsCatalogService(
            StandardsAccessService access, ObjectProvider<StandardsCatalogPack> pack) {
        return new StandardsCatalogService(access, pack.getIfAvailable(MichiganK5StandardsPack::new));
    }

    @Bean
    StandardsGradebookService standardsGradebookService(StandardsAccessService access) {
        return new StandardsGradebookService(access);
    }

    @Bean
    ReportCardBulkPrintService reportCardBulkPrintService(
            ObjectProvider<ReportCardAccessService> reportCardAccess,
            ObjectProvider<ReportCardPublishingService> reportCardPublishing) {
        ReportCardAccessService rcAccess = reportCardAccess.getIfAvailable(ReportCardAccessService::new);
        ReportCardPublishingService rcPub = reportCardPublishing.getIfAvailable(
                () -> new ReportCardPublishingService(rcAccess, Clock.systemUTC()));
        return new ReportCardBulkPrintService(rcAccess, rcPub, Clock.systemUTC());
    }

    @Bean
    PortalStandardsAndReportCardService portalStandardsAndReportCardService(
            ObjectProvider<PortalAccessService> portalAccess,
            ObjectProvider<ReportCardAccessService> reportCardAccess,
            ObjectProvider<ReportCardPublishingService> reportCardPublishing) {
        PortalAccessService portal = portalAccess.getIfAvailable(PortalAccessService::new);
        ReportCardAccessService rcAccess = reportCardAccess.getIfAvailable(ReportCardAccessService::new);
        ReportCardPublishingService rcPub = reportCardPublishing.getIfAvailable(
                () -> new ReportCardPublishingService(rcAccess, Clock.systemUTC()));
        return new PortalStandardsAndReportCardService(portal, rcPub, Clock.systemUTC());
    }
}
