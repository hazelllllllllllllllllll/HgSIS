package org.hydrogen.domain.migration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration registering {@link HistoricalDomainLoader} beans for historical Discipline
 * ({@code DISCIPLINE}), Health Immunizations &amp; Waivers ({@code HEALTH_IMMUNIZATION}), Tier-1 Life-Safety
 * Health Alerts ({@code HEALTH_ALERT}), and Longitudinal Assessments ({@code ASSESSMENT}).
 */
@Configuration(proxyBeanMethods = false)
public class HistoricalDisciplineHealthAssessmentConfig {

    @Bean
    HistoricalDomainLoader historicalDisciplineEtlLoader() {
        return new HistoricalDisciplineEtlLoader();
    }

    @Bean
    HistoricalDomainLoader historicalHealthImmunizationEtlLoader() {
        return HistoricalHealthEtlLoader.immunizationLoader();
    }

    @Bean
    HistoricalDomainLoader historicalHealthAlertEtlLoader() {
        return HistoricalHealthEtlLoader.alertLoader();
    }

    @Bean
    HistoricalDomainLoader historicalAssessmentEtlLoader() {
        return new HistoricalAssessmentEtlLoader();
    }
}
