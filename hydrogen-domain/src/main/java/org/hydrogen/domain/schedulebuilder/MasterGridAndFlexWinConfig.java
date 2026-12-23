package org.hydrogen.domain.schedulebuilder;

import org.hydrogen.domain.scheduling.SchedulingScopeService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring for the Master Schedule Grid Builder and Flex/WIN domain services ({@code V093}).
 */
@Configuration(proxyBeanMethods = false)
public class MasterGridAndFlexWinConfig {

    @Bean
    MasterGridService masterGridService(SchedulingScopeService schedulingScopeService) {
        return new MasterGridService(schedulingScopeService);
    }

    @Bean
    FlexWinService flexWinService() {
        return new FlexWinService();
    }
}
