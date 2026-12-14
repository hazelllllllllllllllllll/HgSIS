package org.hydrogen.domain.standards;

import org.hydrogen.domain.grading.gradebook.GradebookAccessService;
import org.hydrogen.spi.standards.StandardsCatalogPack;
import org.hydrogen.state.mi.standards.MichiganK5StandardsPack;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the K-5 standards services. The state catalog pack is looked up as an optional bean; when none is
 * registered (the coordinator later routes this through {@code StateCompliancePack.standardsPack()}), the Michigan
 * starter pack is used. {@link GradebookAccessService} comes from {@code GradebookDomainConfig}.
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
}
