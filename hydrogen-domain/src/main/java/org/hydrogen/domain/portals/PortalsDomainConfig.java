package org.hydrogen.domain.portals;

import java.time.Clock;
import java.time.ZoneId;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the Parent &amp; Student Portals domain services. */
@Configuration(proxyBeanMethods = false)
public class PortalsDomainConfig {

    public static final String CLOCK_BEAN = "portalClock";

    /** Optional test clock holder that avoids clashing with unqualified {@link Clock} beans in web security. */
    public record PortalClockOverride(Clock clock) {}

    @Bean
    public WhatIfCalculator whatIfCalculator() {
        return new WhatIfCalculator();
    }

    @Bean
    public PortalAccessService portalAccessService(
            WhatIfCalculator whatIfCalculator,
            ObjectProvider<PortalClockOverride> overrideClock,
            @Qualifier(CLOCK_BEAN) ObjectProvider<Clock> portalClock,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String districtTimeZone) {
        ZoneId zone = (districtTimeZone == null || districtTimeZone.isBlank())
                ? PortalAccessService.DISTRICT_ZONE
                : ZoneId.of(districtTimeZone.trim());
        PortalClockOverride holder = overrideClock.getIfAvailable();
        Clock effectiveClock = holder != null && holder.clock() != null
                ? holder.clock()
                : portalClock.getIfAvailable(() -> Clock.system(zone));
        return new PortalAccessService(effectiveClock, zone, whatIfCalculator);
    }
}
