package org.hydrogen.cepi.mi.validation;

import java.util.Objects;

/** A single structured error or warning produced during Michigan CEPI validation. */
public record CepiValidationIssue(
        CepiSeverity severity,
        String code,
        String recordPath,
        String field,
        String message) {

    public CepiValidationIssue {
        Objects.requireNonNull(severity, "severity");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(recordPath, "recordPath");
        Objects.requireNonNull(field, "field");
        Objects.requireNonNull(message, "message");
    }

    public static CepiValidationIssue error(String code, String recordPath, String field, String message) {
        return new CepiValidationIssue(CepiSeverity.ERROR, code, recordPath, field, message);
    }

    public static CepiValidationIssue warning(String code, String recordPath, String field, String message) {
        return new CepiValidationIssue(CepiSeverity.WARNING, code, recordPath, field, message);
    }
}
