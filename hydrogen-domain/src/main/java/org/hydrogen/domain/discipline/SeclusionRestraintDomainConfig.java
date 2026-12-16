package org.hydrogen.domain.discipline;

import org.hydrogen.documents.SeclusionRestraintReportRenderer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the Michigan MCL 380.1307 Seclusion &amp; Restraint domain service and PDF report renderer. */
@Configuration(proxyBeanMethods = false)
public class SeclusionRestraintDomainConfig {

    @Bean
    SeclusionRestraintService seclusionRestraintService() {
        return new SeclusionRestraintService();
    }

    @Bean
    SeclusionRestraintReportRenderer seclusionRestraintReportRenderer() {
        return new SeclusionRestraintReportRenderer();
    }
}
