package org.hydrogen.cepi.mi.tsdl;

import java.util.Set;

/** Valid Michigan CEPI TSDL course completion status codes. */
public enum TsdlCompletionStatus {
    CP("Completed/Passed"),
    FA("Failed"),
    IN("Incomplete"),
    WD("Withdrawn"),
    TR("Transferred");

    private static final Set<String> VALID_CODES = Set.of("CP", "FA", "IN", "WD", "TR");

    private final String description;

    TsdlCompletionStatus(String description) {
        this.description = description;
    }

    public String description() {
        return description;
    }

    public static boolean isValidCode(String code) {
        return code != null && VALID_CODES.contains(code);
    }
}
