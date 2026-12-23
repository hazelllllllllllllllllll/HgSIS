package org.hydrogen.domain.forms;

import org.hydrogen.documents.PdfDocumentRenderer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring wiring for zero-egress Digital Forms PDF export ({@link DigitalFormPdfService}).
 */
@Configuration(proxyBeanMethods = false)
public class DigitalFormPdfConfig {

    @Bean
    DigitalFormPdfService digitalFormPdfService(
            DigitalFormAccessService access,
            DigitalFormAssignmentService assignmentService,
            DigitalFormSubmissionService submissionService,
            DigitalFormTemplateService templateService,
            ObjectProvider<PdfDocumentRenderer> rendererProvider) {
        return new DigitalFormPdfService(
                access,
                assignmentService,
                submissionService,
                templateService,
                rendererProvider.getIfAvailable(PdfDocumentRenderer::new));
    }
}
