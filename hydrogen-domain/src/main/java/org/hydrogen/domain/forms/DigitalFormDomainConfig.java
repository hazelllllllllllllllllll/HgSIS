package org.hydrogen.domain.forms;

import java.time.Clock;
import java.time.ZoneId;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.ferpa.FerpaComplianceService;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring wiring for Digital Forms, Field-Trip Slips &amp; E-Signatures ({@code V090}).
 *
 * <p>Gracefully wires optional {@link FeeLedgerService} (skipping fee posting when Fees is absent or disabled)
 * and {@link OutreachComplianceGuard} (for 1-click unsigned-family reminders).
 */
@Configuration(proxyBeanMethods = false)
public class DigitalFormDomainConfig {

    @Bean
    DigitalFormAccessService digitalFormAccessService(
            StudentScopeService studentScope,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        return new DigitalFormAccessService(studentScope, Clock.system(ZoneId.of(timeZone)));
    }

    @Bean
    DigitalFormTemplateService digitalFormTemplateService(DigitalFormAccessService access) {
        return new DigitalFormTemplateService(access);
    }

    @Bean
    DigitalFormAssignmentService digitalFormAssignmentService(
            DigitalFormAccessService access,
            DigitalFormTemplateService templateService,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<FerpaComplianceService> ferpaProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        return new DigitalFormAssignmentService(
                access,
                templateService,
                portalAccessProvider.getIfAvailable(PortalAccessService::new),
                ferpaProvider.getIfAvailable(FerpaComplianceService::new),
                Clock.system(ZoneId.of(timeZone)));
    }

    @Bean
    DigitalFormSubmissionService digitalFormSubmissionService(
            DigitalFormAccessService access,
            DigitalFormTemplateService templateService,
            DigitalFormAssignmentService assignmentService,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<FeeLedgerService> feeLedgerProvider,
            ObjectProvider<FeeAccessService> feeAccessProvider,
            ObjectProvider<AppLockService> locksProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        return new DigitalFormSubmissionService(
                access,
                templateService,
                assignmentService,
                portalAccessProvider.getIfAvailable(PortalAccessService::new),
                feeLedgerProvider.getIfAvailable(),
                feeAccessProvider.getIfAvailable(),
                locksProvider.getIfAvailable(AppLockService::new),
                Clock.system(ZoneId.of(timeZone)));
    }

    @Bean
    @ConditionalOnBean(OutreachComplianceGuard.class)
    DigitalFormReminderService digitalFormReminderService(
            DigitalFormAccessService access,
            DigitalFormAssignmentService assignmentService,
            DigitalFormTemplateService templateService,
            OutreachComplianceGuard complianceGuard,
            ObjectProvider<FerpaComplianceService> ferpaProvider) {
        return new DigitalFormReminderService(
                access,
                assignmentService,
                templateService,
                complianceGuard,
                ferpaProvider.getIfAvailable(FerpaComplianceService::new));
    }
}
