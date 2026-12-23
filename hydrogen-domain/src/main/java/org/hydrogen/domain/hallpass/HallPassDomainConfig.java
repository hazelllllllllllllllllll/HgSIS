package org.hydrogen.domain.hallpass;

import org.hydrogen.domain.health.HealthAccessService;
import org.hydrogen.domain.health.HealthPhase2Service;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires Digital Hall Pass and Tier-3-isolated Clinic E-Pass domain services ({@code V085}). */
@Configuration(proxyBeanMethods = false)
public class HallPassDomainConfig {

    @Bean
    HallPassAccessService hallPassAccessService() {
        return new HallPassAccessService();
    }

    @Bean
    HallPassService hallPassService(HallPassAccessService accessService) {
        return new HallPassService(accessService);
    }

    @Bean
    ClinicEPassHandoffService clinicEPassHandoffService(
            HallPassAccessService hallPassAccessService,
            HealthAccessService healthAccessService,
            HealthPhase2Service healthPhase2Service) {
        return new ClinicEPassHandoffService(hallPassAccessService, healthAccessService, healthPhase2Service);
    }
}
