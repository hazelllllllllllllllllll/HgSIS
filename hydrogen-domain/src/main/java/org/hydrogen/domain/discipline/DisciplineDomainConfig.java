package org.hydrogen.domain.discipline;

import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the Discipline &amp; Behavior domain services. */
@Configuration(proxyBeanMethods = false)
public class DisciplineDomainConfig {

    @Bean
    DisciplineAccessService disciplineAccessService(StudentScopeService studentScopeService) {
        return new DisciplineAccessService(studentScopeService);
    }

    @Bean
    DisciplineService disciplineService(DisciplineAccessService disciplineAccessService) {
        return new DisciplineService(disciplineAccessService);
    }

    @Bean
    DisciplineBehaviorConfigService disciplineBehaviorConfigService() {
        return new DisciplineBehaviorConfigService();
    }
}
