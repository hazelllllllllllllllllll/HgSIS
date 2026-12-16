package org.hydrogen.cepi.mi;

import java.util.Locale;

/** Supported Michigan CEPI / MDE collection families. */
public enum CepiCollectionFamily {
    MSDS("msds"),
    TSDL("tsdl"),
    REP("rep"),
    CTEIS("cteis");

    private final String wireName;

    CepiCollectionFamily(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static CepiCollectionFamily fromWireName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("CEPI collection parameter is required (msds, tsdl, rep, or cteis).");
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "msds" -> MSDS;
            case "tsdl" -> TSDL;
            case "rep" -> REP;
            case "cteis" -> CTEIS;
            default -> throw new IllegalArgumentException(
                    "Unsupported CEPI collection '" + raw + "'. Expected one of: msds, tsdl, rep, cteis.");
        };
    }
}
