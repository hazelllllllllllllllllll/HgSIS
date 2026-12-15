package org.hydrogen.domain.portals;

import java.time.Clock;
import java.time.ZoneId;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.outreach.EmailOutreachSender;
import org.hydrogen.domain.outreach.provider.SmtpCommsSender;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration for Pilot Wave 2 Track 2A ({@code V044}):
 * 1-Click Student Portal Login Provisioning &amp; Bulk Student Portal Onboarding.
 */
@Configuration(proxyBeanMethods = false)
public class StudentPortalAccountDomainConfig {

    @Bean
    public StudentPortalAccountAccessService studentPortalAccountAccessService() {
        return new StudentPortalAccountAccessService();
    }

    @Bean
    public StudentPortalAccountService studentPortalAccountService(
            StudentPortalAccountAccessService accessService,
            ObjectProvider<SmtpCommsSender> smtpSenderProvider,
            ObjectProvider<EmailOutreachSender> emailSenderProvider,
            ObjectProvider<OpsDataSourceProvider> opsDataSourceProvider,
            ObjectProvider<AuthIdentityRepository> authIdentityRepositoryProvider,
            ObjectProvider<AppLockService> appLockServiceProvider,
            ObjectProvider<PortalsDomainConfig.PortalClockOverride> overrideClock,
            @Qualifier(PortalsDomainConfig.CLOCK_BEAN) ObjectProvider<Clock> portalClock,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String districtTimeZone) {
        ZoneId zone = (districtTimeZone == null || districtTimeZone.isBlank())
                ? ZoneId.of("America/Detroit")
                : ZoneId.of(districtTimeZone.trim());
        PortalsDomainConfig.PortalClockOverride holder = overrideClock.getIfAvailable();
        Clock effectiveClock = holder != null && holder.clock() != null
                ? holder.clock()
                : portalClock.getIfAvailable(() -> Clock.system(zone));
        EmailOutreachSender sender = smtpSenderProvider.getIfAvailable();
        if (sender == null) {
            sender = emailSenderProvider.getIfAvailable();
        }
        return new StudentPortalAccountService(
                accessService,
                sender,
                opsDataSourceProvider.getIfAvailable(),
                authIdentityRepositoryProvider.getIfAvailable(AuthIdentityRepository::new),
                appLockServiceProvider.getIfAvailable(AppLockService::new),
                effectiveClock,
                zone);
    }
}
