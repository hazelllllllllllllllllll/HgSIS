package org.hydrogen;

import java.util.List;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The beans every Hydrogen process needs whatever the deployment: the bounded per-district connection
 * pools, and the host-based district routing in front of the web role.
 *
 * <p>Where the district registry and the ops database come from is a deployment decision, so those two
 * beans are provided elsewhere (see {@link ConformanceConfig}). The beans each module already declares as
 * components (repositories, controllers, the Privacy Blur filter, the access log, the scheduler) are found
 * by component scanning and are not repeated here.
 */
@Configuration(proxyBeanMethods = false)
class HydrogenAppConfig {

    @Bean(destroyMethod = "close")
    TenantPoolManager tenantPoolManager(
            @Value("${hydrogen.db.max-total-connections:20}") int maxTotalConnections,
            @Value("${hydrogen.db.per-district-max-pool-size:4}") int perDistrictMaxPoolSize) {
        return new TenantPoolManager(maxTotalConnections, perDistrictMaxPoolSize);
    }

    @Bean
    TrustedProxyMatcher trustedProxyMatcher(
            @Value("${hydrogen.proxy.trusted-cidrs:127.0.0.1/32,::1/128}") List<String> trustedCidrs) {
        return new TrustedProxyMatcher(trustedCidrs);
    }

    @Bean
    @ConditionalOnHydrogenRole(HydrogenRole.WEB)
    DistrictRoutingFilter districtRoutingFilter(
            TenantRegistry registry,
            TrustedProxyMatcher trustedProxies,
            @Value("${hydrogen.setup.enabled:false}") boolean setupEnabled) {
        return new DistrictRoutingFilter(registry, trustedProxies, setupEnabled);
    }
}
