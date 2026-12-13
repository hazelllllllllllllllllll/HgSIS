package org.hydrogen.cepi.mi.validation;

import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Thrown fail-closed when a CEPI submission fails business-rule, EEM, or XML structural validation.
 */
public final class CepiValidationException extends IllegalArgumentException {

    private final CepiValidationReport report;

    public CepiValidationException(CepiValidationReport report) {
        super(formatMessage(Objects.requireNonNull(report, "report")));
        this.report = report;
    }

    public CepiValidationReport report() {
        return report;
    }

    private static String formatMessage(CepiValidationReport report) {
        String details = report.errors().stream()
                .map(e -> e.code() + " [" + e.recordPath() + "." + e.field() + "]: " + e.message())
                .collect(Collectors.joining("; "));
        return "Michigan CEPI validation failed with " + report.errors().size() + " error(s): " + details;
    }
}
