package org.hydrogen.domain.conferences;

import java.time.Clock;
import java.time.ZoneId;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring Parent-Teacher Conference Self-Scheduler domain services ({@code V086}).
 */
@Configuration(proxyBeanMethods = false)
public class ConferenceDomainConfig {

    @Bean
    ConferenceAccessService conferenceAccessService(
            ObjectProvider<PortalAccessService> portalAccessProvider) {
        return new ConferenceAccessService(portalAccessProvider.getIfAvailable(PortalAccessService::new));
    }

    @Bean
    ConferenceSlotService conferenceSlotService(
            ConferenceAccessService accessService,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ZoneId zone = ZoneId.of(timeZone);
        return new ConferenceSlotService(accessService, Clock.system(zone), zone);
    }

    @Bean
    ConferenceBookingService conferenceBookingService(
            ConferenceAccessService accessService,
            ObjectProvider<AppLockService> locksProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ZoneId zone = ZoneId.of(timeZone);
        AppLockService locks = locksProvider.getIfAvailable(AppLockService::new);
        return new ConferenceBookingService(accessService, locks, Clock.system(zone), zone);
    }

    @Bean
    ConferenceIcsExporter conferenceIcsExporter() {
        return new ConferenceIcsExporter();
    }
}
