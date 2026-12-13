package org.hydrogen.domain.attendance;

import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the attendance domain services. */
@Configuration(proxyBeanMethods = false)
public class AttendanceDomainConfig {

    @Bean
    AttendanceCodeRepository attendanceCodeRepository() {
        return new AttendanceCodeRepository();
    }

    @Bean
    AttendanceAccessService attendanceAccessService(StudentScopeService studentScopeService) {
        return new AttendanceAccessService(studentScopeService);
    }

    @Bean
    DailyAttendanceRollupService dailyAttendanceRollupService() {
        return new DailyAttendanceRollupService();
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
