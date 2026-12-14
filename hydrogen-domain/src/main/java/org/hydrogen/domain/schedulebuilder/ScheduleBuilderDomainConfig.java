package org.hydrogen.domain.schedulebuilder;

import org.hydrogen.domain.scheduling.SchedulingScopeService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires Master Schedule Builder ({@code V016}) domain services. */
@Configuration(proxyBeanMethods = false)
public class ScheduleBuilderDomainConfig {

    @Bean
    ScheduleBuilderService scheduleBuilderService(SchedulingScopeService schedulingScopeService) {
        return new ScheduleBuilderService(schedulingScopeService);
    }
}
