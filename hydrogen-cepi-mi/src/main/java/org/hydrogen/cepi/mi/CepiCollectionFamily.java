package org.hydrogen.cepi.mi;

import java.util.Locale;

/** Supported Michigan CEPI XML collection families. */
public enum CepiCollectionFamily {
    MSDS("msds"),
    TSDL("tsdl"),
    REP("rep");

    private final String wireName;

    CepiCollectionFamily(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static CepiCollectionFamily fromWireName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("CEPI collection parameter is required (msds, tsdl, or rep).");
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "msds" -> MSDS;
            case "tsdl" -> TSDL;
            case "rep" -> REP;
            default -> throw new IllegalArgumentException(
                    "Unsupported CEPI collection '" + raw + "'. Expected one of: msds, tsdl, rep.");
        };
    }
}
