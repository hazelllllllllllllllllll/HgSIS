package org.hydrogen.cepi.mi;

import java.util.Locale;

/** Supported Michigan CEPI / MDE collection families. */
public enum CepiCollectionFamily {
    MSDS("msds"),
    TSDL("tsdl"),
    REP("rep"),
    CTEIS("cteis"),
    EARLY_ROSTER("early_roster"),
    GAD("gad"),
    REQUEST_FOR_UIC("request_for_uic");

    private final String wireName;

    CepiCollectionFamily(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static CepiCollectionFamily fromWireName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(
                    "CEPI collection parameter is required (msds, tsdl, rep, cteis, early_roster, gad, or request_for_uic).");
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "msds" -> MSDS;
            case "tsdl" -> TSDL;
            case "rep" -> REP;
            case "cteis" -> CTEIS;
            case "early_roster", "early-roster", "earlyroster" -> EARLY_ROSTER;
            case "gad" -> GAD;
            case "request_for_uic", "request-for-uic", "requestforuic" -> REQUEST_FOR_UIC;
            default -> throw new IllegalArgumentException(
                    "Unsupported CEPI collection '" + raw
                            + "'. Expected one of: msds, tsdl, rep, cteis, early_roster, gad, request_for_uic.");
        };
    }
}
