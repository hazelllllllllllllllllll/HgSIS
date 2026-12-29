package org.hydrogen.domain.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Spring wiring for Zero-Trust Security domain services ({@code V105}). */
@Configuration(proxyBeanMethods = false)
public class ZeroTrustDomainConfig {

    @Bean
    public ZeroTrustPolicyService zeroTrustPolicyService() {
        return new ZeroTrustPolicyService();
    }

    @Bean
    public ZeroTrustSessionService zeroTrustSessionService(ZeroTrustPolicyService policyService) {
        return new ZeroTrustSessionService(policyService);
    }

    @Bean
    public ZeroTrustAnomalyService zeroTrustAnomalyService(
            ZeroTrustPolicyService policyService,
            ZeroTrustSessionService sessionService) {
        return new ZeroTrustAnomalyService(policyService, sessionService);
    }
}
