package org.hydrogen.domain.lottery;

import java.time.Clock;
import org.hydrogen.db.lock.AppLockService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring for the Charter &amp; School-of-Choice Cryptographic Lottery Engine
 * and Waitlist Automation services ({@code V095}).
 */
@Configuration(proxyBeanMethods = false)
public class LotteryDomainConfig {

    @Bean
    public LotteryService lotteryService(
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<Clock> clockProvider) {
        return new LotteryService(
                locksProvider.getIfAvailable(AppLockService::new),
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    public LotteryWaitlistService lotteryWaitlistService(
            LotteryService lotteryService,
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<Clock> clockProvider) {
        return new LotteryWaitlistService(
                lotteryService,
                locksProvider.getIfAvailable(AppLockService::new),
                clockProvider.getIfAvailable(Clock::systemUTC));
    }
}
