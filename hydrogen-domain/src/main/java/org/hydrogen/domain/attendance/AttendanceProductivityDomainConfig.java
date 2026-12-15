package org.hydrogen.domain.attendance;

import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring Track 2B ({@code V045}) attendance productivity services without modifying
 * {@link AttendanceDomainConfig}.
 */
@Configuration(proxyBeanMethods = false)
public class AttendanceProductivityDomainConfig {

    @Bean
    AttendanceProductivityAccessService attendanceProductivityAccessService(StudentScopeService studentScopeService) {
        return new AttendanceProductivityAccessService(studentScopeService);
    }

    @Bean
    BulkAttendanceService bulkAttendanceService(
            AttendanceProductivityAccessService accessService,
            AttendanceCodeRepository codeRepository,
            DailyAttendanceRollupService rollupService,
            AttendanceSettings settings) {
        return new BulkAttendanceService(accessService, codeRepository, rollupService, settings);
    }

    @Bean
    TruancyEscalationService truancyEscalationService(
            AttendanceProductivityAccessService accessService,
            StudentScopeService studentScopeService,
            AttendanceSettings settings) {
        return new TruancyEscalationService(accessService, studentScopeService, settings);
    }
}
