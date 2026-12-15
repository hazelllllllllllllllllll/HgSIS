package org.hydrogen.domain.attendance;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring Track 2C Classroom Seating Chart service without modifying
 * {@link AttendanceDomainConfig}.
 */
@Configuration(proxyBeanMethods = false)
public class SeatingChartDomainConfig {

    @Bean
    public SeatingChartService seatingChartService(
            AttendanceAccessService attendanceAccessService,
            AttendanceQueryService attendanceQueryService,
            TakeClassAttendanceService takeClassAttendanceService) {
        return new SeatingChartService(attendanceAccessService, attendanceQueryService, takeClassAttendanceService);
    }
}
