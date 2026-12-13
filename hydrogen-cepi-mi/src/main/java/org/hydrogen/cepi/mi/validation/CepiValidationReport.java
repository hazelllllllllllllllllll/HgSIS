package org.hydrogen.cepi.mi.validation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/** Structured validation report for Michigan CEPI MSDS, TSDL, REP, and EEM checks. */
public record CepiValidationReport(
        List<CepiValidationIssue> errors,
        List<CepiValidationIssue> warnings,
        boolean valid) {

    public CepiValidationReport {
        Objects.requireNonNull(errors, "errors");
        Objects.requireNonNull(warnings, "warnings");
        errors = List.copyOf(errors);
        warnings = List.copyOf(warnings);
        if (valid != errors.isEmpty()) {
            throw new IllegalArgumentException("valid must equal errors.isEmpty()");
        }
    }

    public static CepiValidationReport of(Collection<CepiValidationIssue> issues) {
        Objects.requireNonNull(issues, "issues");
        List<CepiValidationIssue> errs = new ArrayList<>();
        List<CepiValidationIssue> warns = new ArrayList<>();
        for (CepiValidationIssue issue : issues) {
            if (issue.severity() == CepiSeverity.ERROR) {
                errs.add(issue);
            } else {
                warns.add(issue);
            }
        }
        return new CepiValidationReport(errs, warns, errs.isEmpty());
    }

    public static CepiValidationReport empty() {
        return new CepiValidationReport(List.of(), List.of(), true);
    }

    public boolean hasErrorCode(String code) {
        return errors.stream().anyMatch(i -> i.code().equals(code));
    }

    public boolean hasWarningCode(String code) {
        return warnings.stream().anyMatch(i -> i.code().equals(code));
    }
}
