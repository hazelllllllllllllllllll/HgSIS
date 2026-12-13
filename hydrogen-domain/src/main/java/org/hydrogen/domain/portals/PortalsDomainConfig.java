package org.hydrogen.domain.portals;

import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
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
            @Qualifier(CLOCK_BEAN) ObjectProvider<Clock> portalClock) {
        PortalClockOverride holder = overrideClock.getIfAvailable();
        Clock effectiveClock = holder != null && holder.clock() != null
                ? holder.clock()
                : portalClock.getIfAvailable(() -> Clock.system(PortalAccessService.DISTRICT_ZONE));
        return new PortalAccessService(effectiveClock, whatIfCalculator);
    }
}
