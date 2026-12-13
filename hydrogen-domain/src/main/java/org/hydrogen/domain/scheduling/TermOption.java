package org.hydrogen.domain.scheduling;

import java.time.LocalDate;

public record TermOption(
        long id,
        long schoolYearId,
        Long schoolId,
        String code,
        String name,
        String termKind,
        LocalDate startsOn,
        LocalDate endsOn,
        boolean isCurrent) {}
