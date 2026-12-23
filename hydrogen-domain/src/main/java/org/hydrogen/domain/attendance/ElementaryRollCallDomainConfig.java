package org.hydrogen.domain.attendance;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring Wave 4 Track 10A ({@code V088}) Elementary AM/PM Roll-Call &amp; Lunch Count
 * service without modifying {@link AttendanceDomainConfig}.
 */
@Configuration(proxyBeanMethods = false)
public class ElementaryRollCallDomainConfig {

    @Bean
    public ElementaryRollCallService elementaryRollCallService(
            AttendanceAccessService attendanceAccessService,
            AttendanceCodeRepository attendanceCodeRepository,
            AttendanceSettings attendanceSettings) {
        return new ElementaryRollCallService(
                attendanceAccessService,
                attendanceCodeRepository,
                attendanceSettings);
    }
}
