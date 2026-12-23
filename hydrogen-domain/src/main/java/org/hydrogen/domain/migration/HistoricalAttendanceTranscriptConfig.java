package org.hydrogen.domain.migration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration registering the four {@link HistoricalDomainLoader} beans for historical attendance
 * ({@code ATTENDANCE_DAILY}, {@code ATTENDANCE_PERIOD}) and academic history ({@code TRANSCRIPT_HISTORY},
 * {@code TERM_MARKS}) so {@link MigrationStagingService} discovers them automatically.
 */
@Configuration(proxyBeanMethods = false)
public class HistoricalAttendanceTranscriptConfig {

    @Bean
    HistoricalDomainLoader historicalAttendanceDailyLoader() {
        return HistoricalAttendanceEtlLoader.dailyLoader();
    }

    @Bean
    HistoricalDomainLoader historicalAttendancePeriodLoader() {
        return HistoricalAttendanceEtlLoader.periodLoader();
    }

    @Bean
    HistoricalDomainLoader historicalTranscriptHistoryLoader() {
        return HistoricalTranscriptEtlLoader.transcriptHistoryLoader();
    }

    @Bean
    HistoricalDomainLoader historicalTermMarksLoader() {
        return HistoricalTranscriptEtlLoader.termMarksLoader();
    }
}
