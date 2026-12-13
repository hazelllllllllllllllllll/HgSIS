package org.hydrogen.domain.outreach;

import java.util.Locale;

/**
 * Broadcast category/priority matching {@code ck_outreach_broadcasts_priority} in V012
 * ({@code routine}, {@code attendance}, {@code emergency}).
 */
public enum OutreachPriority {
    ROUTINE("routine", "Standard"),
    ATTENDANCE("attendance", "Attendance"),
    EMERGENCY("emergency", "Emergency");

    private final String dbValue;
    private final String label;

    OutreachPriority(String dbValue, String label) {
        this.dbValue = dbValue;
        this.label = label;
    }

    public String dbValue() {
        return dbValue;
    }

    public String label() {
        return label;
    }

    public boolean isEmergency() {
        return this == EMERGENCY;
    }

    public static OutreachPriority fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            return ROUTINE;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "routine", "standard", "general" -> ROUTINE;
            case "attendance" -> ATTENDANCE;
            case "emergency", "urgent" -> EMERGENCY;
            default -> throw new IllegalArgumentException("Unsupported outreach category: " + raw);
        };
    }
}
