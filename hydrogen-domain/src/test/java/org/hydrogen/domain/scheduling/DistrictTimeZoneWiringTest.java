package org.hydrogen.domain.scheduling;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.hydrogen.domain.grading.transcript.TranscriptPdfService;
import org.hydrogen.domain.grading.transcript.TranscriptSummaryService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class DistrictTimeZoneWiringTest {

    @AfterEach
    void resetZone() {
        SchedulingClock.configureDistrictZone(SchedulingClock.DISTRICT_ZONE);
    }

    @Test
    void schedulingPortalsAndTranscriptsHonorConfiguredDistrictTimeZone() {
        ZoneId pacific = ZoneId.of("America/Los_Angeles");
        ZoneId eastern = ZoneId.of("America/Detroit");

        SchedulingClock.configureDistrictZone(pacific);
        assertThat(SchedulingClock.districtZone()).isEqualTo(pacific);
        assertThat(SchedulingClock.today()).isEqualTo(LocalDate.now(pacific));

        // 2026-09-15T05:30:00Z is 2026-09-15 01:30 EDT in Detroit, but still 2026-09-14 22:30 PDT in Los Angeles.
        Clock fixed = Clock.fixed(Instant.parse("2026-09-15T05:30:00Z"), ZoneOffset.UTC);
        PortalAccessService detroitPortal = new PortalAccessService(fixed, eastern, new WhatIfCalculator());
        PortalAccessService pacificPortal = new PortalAccessService(fixed, pacific, new WhatIfCalculator());
        assertThat(detroitPortal.todayInDistrictZone()).isEqualTo(LocalDate.of(2026, 9, 15));
        assertThat(pacificPortal.todayInDistrictZone()).isEqualTo(LocalDate.of(2026, 9, 14));

        TranscriptPdfService pacificPdf = new TranscriptPdfService(new TranscriptSummaryService(), pacific);
        assertThat(pacificPdf.districtZone()).isEqualTo(pacific);
    }
}
