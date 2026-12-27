package org.hydrogen.domain.comms;

import org.hydrogen.domain.outreach.OutreachAccessService;
import org.hydrogen.domain.signage.TvSignageService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Spring wiring for Unified Communications Hub domain services ({@code V104}). */
@Configuration(proxyBeanMethods = false)
public class CommsDomainConfig {

    @Bean
    public CommsGroupService commsGroupService(OutreachAccessService outreachAccessService) {
        return new CommsGroupService(outreachAccessService);
    }

    @Bean
    public CommsPostService commsPostService(
            OutreachAccessService outreachAccessService,
            CommsGroupService commsGroupService,
            ObjectProvider<TvSignageService> tvSignageServiceProvider) {
        return new CommsPostService(
                outreachAccessService,
                commsGroupService,
                tvSignageServiceProvider != null ? tvSignageServiceProvider.getIfAvailable() : null);
    }

    @Bean
    public CommsResponseService commsResponseService(CommsPostService commsPostService) {
        return new CommsResponseService(commsPostService);
    }

    @Bean
    public CommsSmartDigestService commsSmartDigestService() {
        return new CommsSmartDigestService();
    }

    @Bean
    public CommsReachabilityService commsReachabilityService(OutreachAccessService outreachAccessService) {
        return new CommsReachabilityService(outreachAccessService);
    }
}
