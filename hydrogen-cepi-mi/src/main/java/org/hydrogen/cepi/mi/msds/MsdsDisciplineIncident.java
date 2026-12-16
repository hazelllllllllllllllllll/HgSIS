package org.hydrogen.cepi.mi.msds;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Immutable reportable discipline incident entry emitted under CEPI MSDS {@code <Discipline>}.
 */
public record MsdsDisciplineIncident(
        LocalDate incidentDate,
        String behaviorCode,
        String consequenceType,
        BigDecimal removalDays,
        boolean seclusionUsed,
        boolean restraintUsed) {

    public MsdsDisciplineIncident {
        behaviorCode = stripOrNull(behaviorCode);
        consequenceType = stripOrNull(consequenceType);
    }

    private static String stripOrNull(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }
}
