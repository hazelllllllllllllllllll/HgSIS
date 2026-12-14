package org.hydrogen.spi.integrations;

/**
 * Functional category for an external service registered in the Central Integration Hub.
 */
public enum IntegrationCategory {
    LMS("Instruction & LMS"),
    AI("AI & analytics"),
    COMMS("Communications"),
    IDENTITY("Identity & devices"),
    STATE("State & compliance"),
    FEEDS("District feeds"),
    FINANCE("Finance"),
    OPERATIONS("Operations"),
    PLATFORM("Platform & API");

    private final String displayLabel;

    IntegrationCategory(String displayLabel) {
        this.displayLabel = displayLabel;
    }

    /** Sentence-case display label rendered in Hub filters, cards, and Brand Banner kickers. */
    public String displayLabel() {
        return displayLabel;
    }
}
