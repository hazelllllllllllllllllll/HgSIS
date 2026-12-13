package org.hydrogen.domain.scheduling;

import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the scheduling domain services without publishing a global {@link AppLockService} bean that could
 * collide with enrollment or attendance configurations.
 */
@Configuration(proxyBeanMethods = false)
public class SchedulingDomainConfig {

    private final AppLockService locks = new AppLockService();

    @Bean
    public BellScheduleService bellScheduleService() {
        return new BellScheduleService();
    }

    @Bean
    public CourseSectionService courseSectionService() {
        return new CourseSectionService();
    }

    @Bean
    public ScheduleConflictChecker scheduleConflictChecker() {
        return new ScheduleConflictChecker();
    }

    @Bean
    public StudentScheduleService studentScheduleService(ScheduleConflictChecker conflictChecker) {
        return new StudentScheduleService(locks, conflictChecker);
    }

    @Bean
    public SchedulingScopeService schedulingScopeService(StudentScopeService studentScope) {
        return new SchedulingScopeService(studentScope);
    }
}
