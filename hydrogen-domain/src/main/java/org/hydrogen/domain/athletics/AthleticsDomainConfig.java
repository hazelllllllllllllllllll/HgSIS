package org.hydrogen.domain.athletics;

import java.time.Clock;
import java.time.ZoneId;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.grading.transcript.TranscriptSummaryService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring for the Athletics/Activities Teams, Non-Clinical MHSAA Clearances,
 * and Weekly MHSAA Eligibility Audit domain services ({@code V092}).
 */
@Configuration(proxyBeanMethods = false)
public class AthleticsDomainConfig {

    @Bean
    AthleticsAccessService athleticsAccessService(StudentScopeService studentScope) {
        return new AthleticsAccessService(studentScope);
    }

    @Bean
    AthleticsRosterAndClearanceService athleticsRosterAndClearanceService(
            AthleticsAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        return new AthleticsRosterAndClearanceService(
                access,
                locksProvider.getIfAvailable(AppLockService::new),
                Clock.system(ZoneId.of(timeZone)));
    }

    @Bean
    MhsaaEligibilityAuditService mhsaaEligibilityAuditService(
            AthleticsAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<TranscriptSummaryService> transcriptSummaryProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        return new MhsaaEligibilityAuditService(
                access,
                locksProvider.getIfAvailable(AppLockService::new),
                transcriptSummaryProvider.getIfAvailable(TranscriptSummaryService::new),
                Clock.system(ZoneId.of(timeZone)));
    }
}
