package org.hydrogen.domain.grading.transcript;

import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the transcript, posting/unlock, append-only amendment, GPA/MMC summary, and PDF services. */
@Configuration(proxyBeanMethods = false)
public class TranscriptDomainConfig {

    @Bean
    TranscriptAccessService transcriptAccessService(StudentScopeService studentScopeService) {
        return new TranscriptAccessService(studentScopeService);
    }

    @Bean
    TranscriptSummaryService transcriptSummaryService() {
        return new TranscriptSummaryService();
    }

    @Bean
    TranscriptPostingService transcriptPostingService(
            TranscriptAccessService accessService,
            TranscriptSummaryService summaryService) {
        return new TranscriptPostingService(accessService, summaryService, new AppLockService());
    }

    @Bean
    TranscriptAmendmentService transcriptAmendmentService(
            TranscriptAccessService accessService,
            TranscriptSummaryService summaryService) {
        return new TranscriptAmendmentService(accessService, summaryService, new AppLockService());
    }

    @Bean
    TranscriptPdfService transcriptPdfService(TranscriptSummaryService summaryService) {
        return new TranscriptPdfService(summaryService);
    }
}
