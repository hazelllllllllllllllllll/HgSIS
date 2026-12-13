package org.hydrogen.domain.grading.gradebook;

import java.util.Locale;
import java.util.Optional;

/**
 * Score status codes persisted in {@code dbo.gradebook_scores.status_code} (V009).
 */
public enum ScoreStatus {
    SCORED("scored"),
    MISSING("missing"),
    EXEMPT("exempt"),
    LATE("late"),
    INCOMPLETE("incomplete");

    private final String dbValue;

    ScoreStatus(String dbValue) {
        this.dbValue = dbValue;
    }

    public String dbValue() {
        return dbValue;
    }

    public static Optional<ScoreStatus> fromDbValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "scored" -> Optional.of(SCORED);
            case "missing" -> Optional.of(MISSING);
            case "exempt", "excused" -> Optional.of(EXEMPT);
            case "late" -> Optional.of(LATE);
            case "incomplete" -> Optional.of(INCOMPLETE);
            default -> Optional.empty();
        };
    }
}
