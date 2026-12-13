package org.hydrogen.domain.scheduling;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

public record ResolvedSchoolDay(
        long schoolId,
        LocalDate date,
        boolean inSession,
        String dayCode,
        Long bellScheduleId,
        String bellScheduleName,
        List<BellPeriod> periods,
        String note) {

    public ResolvedSchoolDay {
        Objects.requireNonNull(date, "date");
        periods = List.copyOf(Objects.requireNonNull(periods, "periods"));
    }
}
