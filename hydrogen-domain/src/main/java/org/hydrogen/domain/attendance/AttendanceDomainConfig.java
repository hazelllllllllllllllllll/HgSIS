package org.hydrogen.domain.attendance;

import java.time.Clock;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Wires the attendance domain services. */
@Configuration(proxyBeanMethods = false)
public class AttendanceDomainConfig {

    /** A {@link Clock} bean with this name, if one exists (tests define one), replaces the system clock. */
    public static final String CLOCK_BEAN = "attendanceClock";

    @Bean
    AttendanceSettings attendanceSettings(Environment environment, @Qualifier(CLOCK_BEAN) ObjectProvider<Clock> clock) {
        return AttendanceSettings.from(environment, clock.getIfAvailable());
    }

    @Bean
    AttendanceCodeRepository attendanceCodeRepository() {
        return new AttendanceCodeRepository();
    }

    @Bean
    AttendanceAccessService attendanceAccessService(StudentScopeService studentScopeService, AttendanceSettings settings) {
        return new AttendanceAccessService(studentScopeService, settings);
    }

    @Bean
    DailyAttendanceRollupService dailyAttendanceRollupService(AttendanceSettings settings) {
        return new DailyAttendanceRollupService(settings);
    }

    @Bean
    TakeClassAttendanceService takeClassAttendanceService(
            AttendanceCodeRepository codeRepository,
            DailyAttendanceRollupService rollupService) {
        return new TakeClassAttendanceService(codeRepository, rollupService);
    }

    @Bean
    RecordClerkMarkService recordClerkMarkService(
            AttendanceAccessService accessService,
            AttendanceCodeRepository codeRepository,
            DailyAttendanceRollupService rollupService) {
        return new RecordClerkMarkService(accessService, codeRepository, rollupService);
    }

    @Bean
    ReviewAbsenceExcuseService reviewAbsenceExcuseService(
            AttendanceAccessService accessService,
            AttendanceCodeRepository codeRepository,
            RecordClerkMarkService clerkMarkService,
            DailyAttendanceRollupService rollupService) {
        return new ReviewAbsenceExcuseService(accessService, codeRepository, clerkMarkService, rollupService);
    }

    @Bean
    AttendanceQueryService attendanceQueryService() {
        return new AttendanceQueryService();
    }
}
