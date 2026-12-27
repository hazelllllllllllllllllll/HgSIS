package org.hydrogen.domain.district;

import org.hydrogen.domain.home.ModularHomeService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Spring wiring for {@link DistrictSettingsService}, {@link ModuleEntitlementService}, and {@link ModularHomeService}. */
@Configuration(proxyBeanMethods = false)
public class DistrictSettingsDomainConfig {

    @Bean
    public DistrictSettingsService districtSettingsService() {
        return new DistrictSettingsService();
    }

    @Bean
    public ModuleEntitlementService moduleEntitlementService() {
        return new ModuleEntitlementService();
    }

    @Bean
    public ModularHomeService modularHomeService() {
        return new ModularHomeService();
    }
}
