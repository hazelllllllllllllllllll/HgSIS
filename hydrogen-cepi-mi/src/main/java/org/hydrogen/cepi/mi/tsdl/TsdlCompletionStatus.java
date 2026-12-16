package org.hydrogen.cepi.mi.tsdl;

import java.util.Locale;
import java.util.Set;

/**
 * Official 2025-2026 Michigan CEPI TSDL course completion status codes.
 */
public enum TsdlCompletionStatus {
    AU("Audited"),
    CF("Completed/Failed"),
    CP("Completed/Passed"),
    CS("Continuing/In Progress"),
    I("Incomplete"),
    TO("Test Out"),
    WE("Withdrawn/Exited"),
    WP("Withdrawn/Passing"),
    WF("Withdrawn/Failing");

    public static final Set<String> VALID_CODES = Set.of("AU", "CF", "CP", "CS", "I", "TO", "WE", "WP", "WF");

    private final String description;

    TsdlCompletionStatus(String description) {
        this.description = description;
    }

    public String description() {
        return description;
    }

    public static boolean isValidCode(String code) {
        return code != null && VALID_CODES.contains(code.strip());
    }

    /**
     * Maps legacy or local completion status tokens to official 2025-2026 CEPI TSDL codes:
     * {@code FA -> CF}, {@code IN -> I}, {@code WD -> WE}, {@code TR -> TO}.
     */
    public static String fromLegacyToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String upper = raw.strip().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "FA", "FAIL", "FAILED" -> "CF";
            case "IN", "INC", "INCOMPLETE" -> "I";
            case "WD", "WITHDRAWN" -> "WE";
            case "TR", "TRANSFERRED" -> "TO";
            default -> upper;
        };
    }
}
