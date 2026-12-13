package org.hydrogen.hub.config;

import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.hub.repository.CountyMetricsRepository;
import org.hydrogen.hub.repository.JdbcCountyMetricsRepository;
import org.hydrogen.hub.service.CountySummaryService;
import org.hydrogen.hub.suppression.SmallCellSuppressor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration for the PII-free {@link HydrogenRole#HUB} module. Active only when {@code
 * hydrogen.roles} includes {@code hub} (or {@code all}).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.HUB)
public class CountyHubConfiguration {

    @Bean
    @ConditionalOnMissingBean(SmallCellSuppressor.class)
    SmallCellSuppressor smallCellSuppressor(
            @Value("${hydrogen.hub.suppression-threshold:10}") int suppressionThreshold) {
        return new SmallCellSuppressor(suppressionThreshold);
    }

    @Bean
    @ConditionalOnMissingBean(CountyMetricsRepository.class)
    @ConditionalOnBean(name = "countyDataSource")
    CountyMetricsRepository jdbcCountyMetricsRepository(@Qualifier("countyDataSource") DataSource countyDataSource) {
        return new JdbcCountyMetricsRepository(countyDataSource);
    }

    @Bean
    CountySummaryService countySummaryService(
            CountyMetricsRepository repository, SmallCellSuppressor suppressor) {
        return new CountySummaryService(repository, suppressor);
    }
}
