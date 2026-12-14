package org.hydrogen.domain.visitors;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the Front Desk visitor tracking domain services. */
@Configuration(proxyBeanMethods = false)
public class VisitorDomainConfig {

    @Bean
    VisitorAccessService visitorAccessService() {
        return new VisitorAccessService();
    }

    @Bean
    VisitorService visitorService(VisitorAccessService visitorAccessService) {
        return new VisitorService(visitorAccessService);
    }
}
