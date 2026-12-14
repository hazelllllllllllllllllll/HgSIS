package org.hydrogen.domain.preenrollment;

import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires Pre-Enrollment &amp; Online Registration domain services. */
@Configuration(proxyBeanMethods = false)
public class PreEnrollmentDomainConfig {

    @Bean
    PreEnrollmentAccessService preEnrollmentAccessService() {
        return new PreEnrollmentAccessService();
    }

    @Bean
    PreEnrollmentService preEnrollmentService(
            PreEnrollmentAccessService access,
            StudentService studentService,
            StudentScopeService studentScope) {
        return new PreEnrollmentService(access, studentService, studentScope, new AppLockService());
    }
}
