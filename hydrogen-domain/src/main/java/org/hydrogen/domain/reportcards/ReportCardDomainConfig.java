package org.hydrogen.domain.reportcards;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the K-12 report card access and publishing services. */
@Configuration(proxyBeanMethods = false)
public class ReportCardDomainConfig {

    @Bean
    ReportCardAccessService reportCardAccessService() {
        return new ReportCardAccessService();
    }

    @Bean
    ReportCardPublishingService reportCardPublishingService(ReportCardAccessService access) {
        return new ReportCardPublishingService(access, Clock.systemUTC());
    }
}
