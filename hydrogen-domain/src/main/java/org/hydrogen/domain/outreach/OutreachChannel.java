package org.hydrogen.domain.outreach;

import java.util.Locale;

/**
 * Supported family outreach delivery channels matching {@code ck_outreach_deliveries_channel} in V012.
 */
public enum OutreachChannel {
    SMS("sms", "SMS"),
    VOICE("voice", "Voice"),
    EMAIL("email", "Email");

    private final String dbValue;
    private final String label;

    OutreachChannel(String dbValue, String label) {
        this.dbValue = dbValue;
        this.label = label;
    }

    public String dbValue() {
        return dbValue;
    }

    public String label() {
        return label;
    }

    public boolean isPhoneChannel() {
        return this == SMS || this == VOICE;
    }

    public static OutreachChannel fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Outreach channel is required.");
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "sms", "text" -> SMS;
            case "voice", "call", "phone" -> VOICE;
            case "email", "mail" -> EMAIL;
            default -> throw new IllegalArgumentException("Unsupported outreach channel: " + raw);
        };
    }
}
