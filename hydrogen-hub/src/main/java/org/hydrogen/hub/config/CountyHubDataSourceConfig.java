package org.hydrogen.hub.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.flywaydb.core.api.output.MigrateResult;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.hub.migration.CountyHubMigrator;
import org.hydrogen.hub.repository.CountyIngestRepository;
import org.hydrogen.hub.repository.CountyMetricsRepository;
import org.hydrogen.hub.repository.JdbcCountyIngestRepository;
import org.hydrogen.hub.repository.JdbcCountyMetricsRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Configures the dedicated {@code countyDataSource} pool and startup Flyway migration runner for
 * {@code hydrogen_county} when {@code hydrogen.hub.db.jdbc-url} is set under {@link
 * HydrogenRole#HUB}.
 *
 * <p>Guarded by {@link ConditionalOnProperty} and {@link ConditionalOnMissingBean} so stub-backed
 * unit/MVC tests remain unaffected when no county database URL is configured.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.HUB)
@EnableConfigurationProperties(CountyHubDbProperties.class)
public class CountyHubDataSourceConfig {

    private static final Logger log = LoggerFactory.getLogger(CountyHubDataSourceConfig.class);

    @Bean(name = "countyDataSource", destroyMethod = "close")
    @ConditionalOnProperty(name = "hydrogen.hub.db.jdbc-url")
    @ConditionalOnMissingBean(name = "countyDataSource")
    HikariDataSource countyDataSource(CountyHubDbProperties properties) {
        String jdbcUrl = properties.getJdbcUrl();
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalStateException("hydrogen.hub.db.jdbc-url must not be blank");
        }
        HikariConfig config = new HikariConfig();
        config.setPoolName("hydrogen-hub-county");
        config.setJdbcUrl(jdbcUrl.trim());
        if (properties.getUsername() != null && !properties.getUsername().isBlank()) {
            config.setUsername(properties.getUsername().trim());
        }
        if (properties.getPassword() != null) {
            config.setPassword(properties.getPassword());
        }
        config.setMaximumPoolSize(properties.getMaxPoolSize());
        config.setMinimumIdle(0);
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    /**
     * Ensures JDBC repositories bind reliably when {@code countyDataSource} is registered after
     * {@link CountyHubConfiguration} during component scanning, while still backing off whenever
     * another bean (including {@link CountyHubConfiguration} or test stubs) provides the repository.
     */
    @Bean
    @ConditionalOnBean(name = "countyDataSource")
    @ConditionalOnMissingBean(CountyMetricsRepository.class)
    CountyMetricsRepository hubJdbcCountyMetricsRepository(
            @Qualifier("countyDataSource") DataSource countyDataSource) {
        return new JdbcCountyMetricsRepository(countyDataSource);
    }

    @Bean
    @ConditionalOnBean(name = "countyDataSource")
    @ConditionalOnMissingBean(CountyIngestRepository.class)
    CountyIngestRepository hubJdbcCountyIngestRepository(
            @Qualifier("countyDataSource") DataSource countyDataSource) {
        return new JdbcCountyIngestRepository(countyDataSource);
    }

    @Bean
    @ConditionalOnMissingBean(CountyHubMigrator.class)
    CountyHubMigrator countyHubMigrator() {
        return new CountyHubMigrator();
    }

    @Bean
    @ConditionalOnBean(name = "countyDataSource")
    @ConditionalOnProperty(
            name = "hydrogen.hub.db.migrate-on-startup",
            havingValue = "true",
            matchIfMissing = true)
    ApplicationRunner countyHubMigrationRunner(
            @Qualifier("countyDataSource") DataSource countyDataSource,
            CountyHubMigrator migrator) {
        return args -> {
            MigrateResult result = migrator.migrate(countyDataSource);
            log.info(
                    "County hub schema migration completed: migrationsExecuted={}, targetSchemaVersion={}",
                    result.migrationsExecuted,
                    result.targetSchemaVersion);
        };
    }
}
