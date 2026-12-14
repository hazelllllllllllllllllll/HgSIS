package org.hydrogen.documents;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable IDEA Prior Written Notice (34 CFR 300.503) print model containing all seven statutory elements.
 *
 * <p>By design, this model represents strictly educational procedural notice records and contains NO
 * Tier-3 clinical or psychotherapy private-note fields. Zero-egress PDF rendering supports Latin locales
 * ({@code en}, {@code es}); non-Latin locales ({@code ar}, {@code bn}) use the UTF-8 HTML print view.
 */
public record PwnDocument(
        DistrictHeader district,
        StudentHeader student,
        String noticeNumber,
        String languageCode,
        LocalDate noticeDate,
        Instant finalizedAt,
        String snapshotSha256Hex,
        String issuerName,
        String actionProposedOrRefused,
        String explanation,
        String evaluationBasis,
        String otherOptionsConsidered,
        String otherRelevantFactors,
        String safeguardsStatement,
        String contactResources
) {
    public PwnDocument {
        Objects.requireNonNull(district, "district");
        Objects.requireNonNull(student, "student");
        Objects.requireNonNull(noticeDate, "noticeDate");
        noticeNumber = noticeNumber == null ? "" : noticeNumber.strip();
        languageCode = normalizeLanguageCode(languageCode);
        snapshotSha256Hex = snapshotSha256Hex == null ? "" : snapshotSha256Hex.strip();
        issuerName = issuerName == null ? "" : issuerName.strip();
        actionProposedOrRefused = requireNonBlankElement(actionProposedOrRefused, "actionProposedOrRefused");
        explanation = requireNonBlankElement(explanation, "explanation");
        evaluationBasis = requireNonBlankElement(evaluationBasis, "evaluationBasis");
        otherOptionsConsidered = requireNonBlankElement(otherOptionsConsidered, "otherOptionsConsidered");
        otherRelevantFactors = requireNonBlankElement(otherRelevantFactors, "otherRelevantFactors");
        safeguardsStatement = requireNonBlankElement(safeguardsStatement, "safeguardsStatement");
        contactResources = requireNonBlankElement(contactResources, "contactResources");
    }

    public boolean finalized() {
        return finalizedAt != null && !snapshotSha256Hex.isBlank();
    }

    private static String normalizeLanguageCode(String code) {
        if (code == null || code.isBlank()) {
            return "en";
        }
        return code.strip().toLowerCase(Locale.ROOT);
    }

    private static String requireNonBlankElement(String value, String fieldName) {
        Objects.requireNonNull(value, fieldName);
        if (value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value.strip();
    }
}
