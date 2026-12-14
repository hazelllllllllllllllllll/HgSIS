package org.hydrogen.domain.calendar;

import org.hydrogen.db.lock.AppLockService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires District Calendar, Michigan Instructional Time Compliance, and Academic Setup domain services. */
@Configuration(proxyBeanMethods = false)
public class CalendarDomainConfig {

    @Bean
    CalendarAccessService calendarAccessService() {
        return new CalendarAccessService();
    }

    @Bean
    CalendarSetupService calendarSetupService(
            CalendarAccessService accessService,
            ObjectProvider<AppLockService> appLockProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String districtTimeZone) {
        return new CalendarSetupService(accessService, appLockProvider.getIfAvailable(), districtTimeZone);
    }

    @Bean
    AcademicSetupService academicSetupService(
            CalendarAccessService accessService, ObjectProvider<AppLockService> appLockProvider) {
        return new AcademicSetupService(accessService, appLockProvider.getIfAvailable());
    }
}
