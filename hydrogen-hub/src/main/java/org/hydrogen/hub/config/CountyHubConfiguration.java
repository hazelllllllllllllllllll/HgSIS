package org.hydrogen.hub.config;

import java.time.Clock;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.hub.ingest.CountyIngestProperties;
import org.hydrogen.hub.ingest.CountyIngestSignatureVerifier;
import org.hydrogen.hub.repository.CountyIngestRepository;
import org.hydrogen.hub.repository.CountyMetricsRepository;
import org.hydrogen.hub.repository.JdbcCountyIngestRepository;
import org.hydrogen.hub.repository.JdbcCountyMetricsRepository;
import org.hydrogen.hub.service.CountySummaryService;
import org.hydrogen.hub.suppression.SmallCellSuppressor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration for the PII-free {@link HydrogenRole#HUB} module. Active only when {@code
 * hydrogen.roles} includes {@code hub} (or {@code all}).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.HUB)
@EnableConfigurationProperties(CountyIngestProperties.class)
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
    @ConditionalOnMissingBean(CountyIngestRepository.class)
    @ConditionalOnBean(name = "countyDataSource")
    CountyIngestRepository jdbcCountyIngestRepository(@Qualifier("countyDataSource") DataSource countyDataSource) {
        return new JdbcCountyIngestRepository(countyDataSource);
    }

    @Bean
    CountySummaryService countySummaryService(
            CountyMetricsRepository repository, SmallCellSuppressor suppressor) {
        return new CountySummaryService(repository, suppressor);
    }

    @Bean
    @ConditionalOnMissingBean(CountyIngestSignatureVerifier.class)
    CountyIngestSignatureVerifier countyIngestSignatureVerifier(
            CountyIngestProperties properties, ObjectProvider<Clock> clockProvider) {
        return new CountyIngestSignatureVerifier(properties, clockProvider.getIfAvailable(Clock::systemUTC));
    }
}
