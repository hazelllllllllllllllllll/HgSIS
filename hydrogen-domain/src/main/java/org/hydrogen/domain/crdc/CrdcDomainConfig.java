package org.hydrogen.domain.crdc;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring the Biennial Federal CRDC cross-tabulation, suppression,
 * deterministic SHA-256 CSV ZIP exporter, and submission run services ({@code V091}).
 */
@Configuration(proxyBeanMethods = false)
public class CrdcDomainConfig {

    @Bean
    CrdcAccessService crdcAccessService() {
        return new CrdcAccessService();
    }

    @Bean
    CrdcCrossTabEngine crdcCrossTabEngine() {
        return new CrdcCrossTabEngine();
    }

    @Bean
    CrdcSuppressionEngine crdcSuppressionEngine() {
        return new CrdcSuppressionEngine();
    }

    @Bean
    CrdcCsvPackExporter crdcCsvPackExporter() {
        return new CrdcCsvPackExporter();
    }

    @Bean
    CrdcSubmissionService crdcSubmissionService(
            CrdcAccessService crdcAccessService,
            CrdcCrossTabEngine crdcCrossTabEngine,
            CrdcSuppressionEngine crdcSuppressionEngine,
            CrdcCsvPackExporter crdcCsvPackExporter) {
        return new CrdcSubmissionService(
                crdcAccessService,
                crdcCrossTabEngine,
                crdcSuppressionEngine,
                crdcCsvPackExporter,
                Clock.systemUTC());
    }
}
