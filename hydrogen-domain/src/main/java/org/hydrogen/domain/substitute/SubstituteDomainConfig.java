package org.hydrogen.domain.substitute;

import java.time.Clock;
import org.hydrogen.domain.attendance.DailyAttendanceRollupService;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.portals.PortalAccessService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the Substitute Console and Coverage Desk domain services.
 *
 * <p>{@link AuthSecrets} is resolved lazily (on the first pass issue, redeem, check, or webhook secret operation)
 * so a node role that has no sign-in configuration still starts; it only fails if a secret operation is actually
 * attempted there.
 */
@Configuration(proxyBeanMethods = false)
public class SubstituteDomainConfig {

    @Bean
    SubstituteAccessService substituteAccessService() {
        return new SubstituteAccessService();
    }

    @Bean
    SubstituteDayPassService substituteDayPassService(
            ObjectProvider<AuthSecrets> secrets, SubstituteAccessService substituteAccessService) {
        return new SubstituteDayPassService(
                () -> secrets.getObject(), substituteAccessService, Clock.systemUTC());
    }

    @Bean
    SubstituteCoverageService substituteCoverageService(
            SubstituteAccessService substituteAccessService, SubstituteDayPassService substituteDayPassService) {
        return new SubstituteCoverageService(substituteAccessService, substituteDayPassService);
    }

    @Bean
    SubstituteConsoleService substituteConsoleService(
            SubstituteAccessService substituteAccessService, DailyAttendanceRollupService rollupService) {
        return new SubstituteConsoleService(substituteAccessService, rollupService);
    }

    @Bean
    SubstituteSyncAndPayrollService substituteSyncAndPayrollService(
            SubstituteAccessService substituteAccessService, ObjectProvider<AuthSecrets> secrets) {
        return new SubstituteSyncAndPayrollService(
                substituteAccessService,
                () -> secrets.getObject(),
                Clock.system(PortalAccessService.DISTRICT_ZONE),
                PortalAccessService.DISTRICT_ZONE);
    }

    @Bean
    SubstituteTodoProvider substituteTodoProvider() {
        return new SubstituteTodoProvider(
                Clock.system(PortalAccessService.DISTRICT_ZONE),
                PortalAccessService.DISTRICT_ZONE);
    }
}
