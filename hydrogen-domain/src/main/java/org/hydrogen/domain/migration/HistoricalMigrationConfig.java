package org.hydrogen.domain.migration;

import java.time.Clock;
import java.util.List;
import org.hydrogen.db.lock.AppLockService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring {@link MigrationStagingService} with all registered
 * {@link HistoricalDomainLoader} beans ({@code V094}).
 */
@Configuration(proxyBeanMethods = false)
public class HistoricalMigrationConfig {

    @Bean
    MigrationStagingService migrationStagingService(
            ObjectProvider<HistoricalDomainLoader> loadersProvider,
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<Clock> clockProvider) {
        List<HistoricalDomainLoader> loaders = loadersProvider == null
                ? List.of()
                : loadersProvider.orderedStream().toList();
        return new MigrationStagingService(
                loaders,
                locksProvider == null ? new AppLockService() : locksProvider.getIfAvailable(AppLockService::new),
                clockProvider == null ? Clock.systemUTC() : clockProvider.getIfAvailable(Clock::systemUTC));
    }
}
