package org.hydrogen.documents;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable periodic IEP / Section 504 Goal Progress Report print model.
 *
 * <p>Designed to print as a standalone family educational progress packet alongside grading-period
 * report cards without embedding disability codes or Tier-3 clinical notes. Zero-egress PDF rendering
 * supports Latin locales ({@code en}, {@code es}); non-Latin locales ({@code ar}, {@code bn}) use the
 * UTF-8 HTML print view.
 */
public record GoalProgressDocument(
        DistrictHeader district,
        StudentHeader student,
        String planType,
        String gradingPeriodLabel,
        LocalDate reportingDate,
        String caseManagerName,
        String languageCode,
        List<GoalProgressLine> goals
) {
    public GoalProgressDocument {
        Objects.requireNonNull(district, "district");
        Objects.requireNonNull(student, "student");
        Objects.requireNonNull(reportingDate, "reportingDate");
        planType = (planType == null || planType.isBlank()) ? "IEP" : planType.strip();
        gradingPeriodLabel = requireNonBlank(gradingPeriodLabel, "gradingPeriodLabel");
        caseManagerName = caseManagerName == null ? "" : caseManagerName.strip();
        languageCode = (languageCode == null || languageCode.isBlank())
                ? "en"
                : languageCode.strip().toLowerCase(Locale.ROOT);
        goals = goals == null ? List.of() : List.copyOf(goals);
    }

    /**
     * Progress entry for a single annual IEP/504 goal within the reporting period.
     */
    public record GoalProgressLine(
            int goalNumber,
            String domain,
            String measurableGoalText,
            String masteryCriteria,
            String progressCode,
            String progressLabel,
            String dataSummary,
            String narrative,
            String benchmarksMetSummary
    ) {
        public GoalProgressLine {
            if (goalNumber <= 0) {
                throw new IllegalArgumentException("goalNumber must be > 0");
            }
            domain = requireNonBlank(domain, "domain");
            measurableGoalText = requireNonBlank(measurableGoalText, "measurableGoalText");
            masteryCriteria = masteryCriteria == null ? "" : masteryCriteria.strip();
            progressCode = progressCode == null ? "" : progressCode.strip();
            progressLabel = progressLabel == null ? "" : progressLabel.strip();
            dataSummary = dataSummary == null ? "" : dataSummary.strip();
            narrative = narrative == null ? "" : narrative.strip();
            benchmarksMetSummary = benchmarksMetSummary == null ? "" : benchmarksMetSummary.strip();
        }
    }

    private static String requireNonBlank(String value, String fieldName) {
        Objects.requireNonNull(value, fieldName);
        if (value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value.strip();
    }
}
