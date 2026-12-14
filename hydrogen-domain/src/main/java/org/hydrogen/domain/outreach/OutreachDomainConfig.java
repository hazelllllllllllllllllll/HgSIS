package org.hydrogen.domain.outreach;

import java.time.Clock;
import java.util.function.Supplier;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Spring configuration for family outreach domain services.
 */
@Configuration(proxyBeanMethods = false)
public class OutreachDomainConfig {

    /**
     * Optional test/override hook supplying the outreach {@link Clock} without registering a second
     * {@link Clock} bean that would collide with Spring Security OAuth2's {@code Clock} lookup.
     */
    @FunctionalInterface
    public interface OutreachClockSupplier extends Supplier<Clock> {}

    @Bean
    @ConditionalOnMissingBean(OutreachSettings.class)
    public OutreachSettings outreachSettings(
            Environment environment,
            ObjectProvider<OutreachClockSupplier> clockSupplier) {
        OutreachClockSupplier supplier = clockSupplier.getIfAvailable();
        return OutreachSettings.from(environment, supplier == null ? null : supplier.get());
    }

    @Bean
    public ContactOptOutService contactOptOutService(OutreachAccessService accessService) {
        return new ContactOptOutService(accessService);
    }

    @Bean
    public OutreachComplianceGuard outreachComplianceGuard(
            ContactOptOutService optOutService,
            OutreachSettings settings) {
        return new OutreachComplianceGuard(optOutService, settings);
    }

    @Bean
    public OutreachAccessService outreachAccessService(StudentScopeService studentScope) {
        return new OutreachAccessService(studentScope);
    }

    @Bean
    public OutreachBroadcastService outreachBroadcastService(
            OutreachAccessService accessService,
            OutreachComplianceGuard complianceGuard) {
        return new OutreachBroadcastService(accessService, complianceGuard);
    }

    @Bean
    public AttendanceCalloutService attendanceCalloutService(
            OutreachAccessService accessService,
            OutreachComplianceGuard complianceGuard) {
        return new AttendanceCalloutService(accessService, complianceGuard);
    }
}
