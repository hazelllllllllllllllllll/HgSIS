package org.hydrogen.domain.grading.gradebook;

import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.portals.PortalAccessService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring Track 2C Gradebook Power Tools &amp; Assignment Attachments services
 * without modifying {@link GradebookDomainConfig}.
 */
@Configuration(proxyBeanMethods = false)
public class GradebookPowerToolsDomainConfig {

    @Bean
    public GradebookPowerToolsService gradebookPowerToolsService(
            GradebookAccessService accessService,
            GradebookService gradebookService,
            OutreachComplianceGuard complianceGuard) {
        return new GradebookPowerToolsService(accessService, gradebookService, complianceGuard);
    }

    @Bean
    public AssignmentAttachmentService assignmentAttachmentService(
            GradebookAccessService accessService,
            PortalAccessService portalAccessService) {
        return new AssignmentAttachmentService(accessService, portalAccessService);
    }
}
