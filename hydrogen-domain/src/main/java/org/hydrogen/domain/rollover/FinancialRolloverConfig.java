package org.hydrogen.domain.rollover;

import java.time.Clock;
import org.hydrogen.db.lock.AppLockService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration for the Bulk Fee &amp; Cafeteria Balance Rollover engine ({@code V092}).
 */
@Configuration(proxyBeanMethods = false)
public class FinancialRolloverConfig {

    @Bean
    FinancialRolloverService financialRolloverService(
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<Clock> clockProvider) {
        return new FinancialRolloverService(
                locksProvider.getIfAvailable(AppLockService::new),
                clockProvider.getIfAvailable(Clock::systemUTC));
    }
}
