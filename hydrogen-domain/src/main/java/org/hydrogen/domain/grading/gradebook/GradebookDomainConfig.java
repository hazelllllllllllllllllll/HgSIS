package org.hydrogen.domain.grading.gradebook;

import java.time.Clock;
import java.time.ZoneId;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the gradebook domain services. */
@Configuration(proxyBeanMethods = false)
public class GradebookDomainConfig {

    /** Optional {@link Clock} bean name for deterministic tests. */
    public static final String CLOCK_BEAN = "gradebookClock";

    @Bean
    GradebookAccessService gradebookAccessService(@Qualifier(CLOCK_BEAN) ObjectProvider<Clock> clock) {
        Clock effective = clock.getIfAvailable(Clock::systemDefaultZone);
        return new GradebookAccessService(effective, effective.getZone() != null ? effective.getZone() : ZoneId.systemDefault());
    }

    @Bean
    GradebookService gradebookService(GradebookAccessService accessService, StudentScopeService studentScopeService) {
        return new GradebookService(accessService, studentScopeService);
    }

    @Bean
    TermMarkSyncService termMarkSyncService(GradebookAccessService accessService) {
        return new TermMarkSyncService(accessService);
    }
}
