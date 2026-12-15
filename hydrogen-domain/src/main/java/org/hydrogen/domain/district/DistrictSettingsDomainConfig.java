package org.hydrogen.domain.district;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Spring wiring for {@link DistrictSettingsService}. */
@Configuration(proxyBeanMethods = false)
public class DistrictSettingsDomainConfig {

    @Bean
    public DistrictSettingsService districtSettingsService() {
        return new DistrictSettingsService();
    }
}
