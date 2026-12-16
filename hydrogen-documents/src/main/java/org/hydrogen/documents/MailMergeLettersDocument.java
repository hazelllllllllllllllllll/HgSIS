package org.hydrogen.documents;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Immutable pure-JVM print model for batch personalized family mail-merge letters formatted
 * one letter per page for standard {@code #10} business envelopes.
 *
 * <p><b>Privacy invariant:</b> Models strictly school/district return address metadata, recipient
 * mailing address lines, non-confidential student reference line, subject line, body paragraphs,
 * and sender signature fields. Never carries Tier-3 confidential health, clinical, special-education,
 * housing-stability, discipline, or meal-eligibility attributes.
 */
public record MailMergeLettersDocument(
        String districtName,
        String schoolName,
        List<String> returnAddressLines,
        LocalDate letterDate,
        String signatureName,
        String signatureTitle,
        List<LetterPage> pages) {

    public MailMergeLettersDocument {
        Objects.requireNonNull(letterDate, "letterDate");
        districtName = clean(districtName);
        schoolName = clean(schoolName);
        returnAddressLines = returnAddressLines == null
                ? List.of()
                : returnAddressLines.stream()
                        .map(MailMergeLettersDocument::clean)
                        .filter(line -> !line.isEmpty())
                        .toList();
        signatureName = clean(signatureName);
        signatureTitle = clean(signatureTitle);
        pages = pages == null ? List.of() : List.copyOf(pages);
    }

    /** Single personalized letter page positioned for a standard {@code #10} envelope address pane. */
    public record LetterPage(
            String recipientLine1,
            String recipientLine2,
            String recipientLine3,
            String studentReference,
            String subjectLine,
            List<String> paragraphs) {

        public LetterPage {
            recipientLine1 = clean(recipientLine1);
            recipientLine2 = clean(recipientLine2);
            recipientLine3 = clean(recipientLine3);
            studentReference = clean(studentReference);
            subjectLine = clean(subjectLine);
            paragraphs = paragraphs == null
                    ? List.of()
                    : paragraphs.stream()
                            .map(MailMergeLettersDocument::clean)
                            .filter(line -> !line.isEmpty())
                            .toList();
        }
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }
}
