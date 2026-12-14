package org.hydrogen.domain.staff;

import java.time.Clock;
import java.time.ZoneId;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.outreach.EmailOutreachSender;
import org.hydrogen.domain.portals.PortalAccessService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring wiring for Track 1B ({@code V041}): Staff Directory, Michigan REP Credentials,
 * Staff Credential To-Dos, and Guardian Portal Bulk Invitations / Activation.
 */
@Configuration(proxyBeanMethods = false)
public class StaffDomainConfig {

    @Bean
    public StaffAccessService staffAccessService() {
        return new StaffAccessService();
    }

    @Bean
    public StaffDirectoryService staffDirectoryService(
            StaffAccessService staffAccessService,
            ObjectProvider<AppLockService> appLockServiceProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ZoneId zone = (timeZone == null || timeZone.isBlank()) ? ZoneId.of("America/Detroit") : ZoneId.of(timeZone.trim());
        return new StaffDirectoryService(
                staffAccessService,
                appLockServiceProvider.getIfAvailable(),
                Clock.systemUTC(),
                zone);
    }

    @Bean
    public StaffCredentialTodoProvider staffCredentialTodoProvider() {
        return new StaffCredentialTodoProvider();
    }

    @Bean
    public GuardianInvitationService guardianInvitationService(
            StaffAccessService staffAccessService,
            PortalAccessService portalAccessService,
            AuthIdentityRepository authIdentityRepository,
            ObjectProvider<EmailOutreachSender> emailSenderProvider,
            ObjectProvider<AppLockService> appLockServiceProvider,
            ObjectProvider<Clock> clockProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ZoneId zone = (timeZone == null || timeZone.isBlank()) ? ZoneId.of("America/Detroit") : ZoneId.of(timeZone.trim());
        Clock effectiveClock = clockProvider.getIfUnique(Clock::systemUTC);
        return new GuardianInvitationService(
                staffAccessService,
                portalAccessService,
                authIdentityRepository,
                emailSenderProvider.getIfAvailable(),
                appLockServiceProvider.getIfAvailable(),
                effectiveClock,
                zone);
    }
}
