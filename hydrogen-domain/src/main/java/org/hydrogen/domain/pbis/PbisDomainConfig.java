package org.hydrogen.domain.pbis;

import java.time.Clock;
import java.time.ZoneId;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring for the PBIS Points &amp; Store, CICO Check-Ins, and Equity Analytics
 * domain services ({@code V091}).
 */
@Configuration(proxyBeanMethods = false)
public class PbisDomainConfig {

    @Bean
    PbisAccessService pbisAccessService(StudentScopeService studentScope) {
        return new PbisAccessService(studentScope);
    }

    @Bean
    PbisService pbisService(
            PbisAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        return new PbisService(
                access,
                locksProvider.getIfAvailable(AppLockService::new),
                Clock.system(ZoneId.of(timeZone)));
    }

    @Bean
    PbisCicoService pbisCicoService(
            PbisAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        return new PbisCicoService(
                access,
                locksProvider.getIfAvailable(AppLockService::new),
                Clock.system(ZoneId.of(timeZone)));
    }

    @Bean
    PbisEquityService pbisEquityService(PbisAccessService access) {
        return new PbisEquityService(access);
    }
}
