package org.hydrogen.domain.migration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration registering historical Special Education ETL loaders
 * ({@code SPED_PLAN} and {@code SPED_SERVICE_MINUTES}) into {@link MigrationStagingService}.
 */
@Configuration(proxyBeanMethods = false)
public class HistoricalSpedEtlConfig {

    @Bean
    HistoricalDomainLoader historicalSpedPlanEtlLoader() {
        return HistoricalSpedEtlLoader.forSpedPlans();
    }

    @Bean
    HistoricalDomainLoader historicalSpedServiceMinutesEtlLoader() {
        return HistoricalSpedEtlLoader.forSpedServiceMinutes();
    }
}
