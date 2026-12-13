package org.hydrogen.documents;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Immutable academic transcript model supporting both {@code OFFICIAL_TRANSCRIPT} and
 * {@code UNOFFICIAL_TRANSCRIPT} rendering, exact {@link BigDecimal} credits/GPA, MMC audit progress,
 * append-only amendment footnotes, and optional registrar verification/signature blocks.
 */
public record TranscriptDocument(
        DistrictHeader district,
        StudentHeader student,
        boolean official,
        LocalDate issuedDate,
        List<TermBlock> terms,
        GpaSummary gpaSummary,
        MmcSummary mmcSummary,
        List<AmendmentFootnote> amendments,
        RegistrarSignatureBlock signatureBlock
) {
    public TranscriptDocument {
        Objects.requireNonNull(district, "district");
        Objects.requireNonNull(student, "student");
        Objects.requireNonNull(issuedDate, "issuedDate");
        Objects.requireNonNull(gpaSummary, "gpaSummary");
        terms = terms == null ? List.of() : List.copyOf(terms);
        amendments = amendments == null ? List.of() : List.copyOf(amendments);
    }

    public record TermBlock(
            String schoolYearName,
            String termName,
            String schoolName,
            BigDecimal termGpa,
            List<CourseRow> courses
    ) {
        public TermBlock {
            Objects.requireNonNull(schoolYearName, "schoolYearName");
            Objects.requireNonNull(termName, "termName");
            schoolName = schoolName == null ? "" : schoolName;
            courses = courses == null ? List.of() : List.copyOf(courses);
        }
    }

    public record CourseRow(
            String courseCode,
            String scedCode,
            String courseTitle,
            String weightTier,
            String mark,
            BigDecimal gradePoints,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned,
            List<String> notes
    ) {
        public CourseRow {
            Objects.requireNonNull(courseTitle, "courseTitle");
            Objects.requireNonNull(mark, "mark");
            Objects.requireNonNull(creditsAttempted, "creditsAttempted");
            Objects.requireNonNull(creditsEarned, "creditsEarned");
            courseCode = courseCode == null ? "" : courseCode;
            scedCode = scedCode == null ? "" : scedCode;
            weightTier = weightTier == null ? "Standard" : weightTier;
            notes = notes == null ? List.of() : List.copyOf(notes);
        }
    }

    public record GpaSummary(
            BigDecimal unweightedGpa,
            BigDecimal weightedGpa,
            BigDecimal totalCreditsAttempted,
            BigDecimal totalCreditsEarned,
            int recordedCourseCount
    ) {
        public GpaSummary {
            Objects.requireNonNull(totalCreditsAttempted, "totalCreditsAttempted");
            Objects.requireNonNull(totalCreditsEarned, "totalCreditsEarned");
        }
    }

    public record MmcSummary(
            String overallStatus,
            BigDecimal totalEarned,
            BigDecimal totalRequired,
            List<MmcAreaRow> areas
    ) {
        public MmcSummary {
            Objects.requireNonNull(overallStatus, "overallStatus");
            Objects.requireNonNull(totalEarned, "totalEarned");
            Objects.requireNonNull(totalRequired, "totalRequired");
            areas = areas == null ? List.of() : List.copyOf(areas);
        }
    }

    public record MmcAreaRow(
            String subjectArea,
            BigDecimal earned,
            BigDecimal required,
            BigDecimal remaining,
            boolean met,
            boolean personalCurriculumOverride
    ) {
        public MmcAreaRow {
            Objects.requireNonNull(subjectArea, "subjectArea");
            Objects.requireNonNull(earned, "earned");
            Objects.requireNonNull(required, "required");
            Objects.requireNonNull(remaining, "remaining");
        }
    }

    public record AmendmentFootnote(
            int sequenceNumber,
            LocalDate amendedOn,
            String courseCode,
            String previousMark,
            String amendedMark,
            String reason,
            String authorizedBy
    ) {
        public AmendmentFootnote {
            Objects.requireNonNull(amendedOn, "amendedOn");
            Objects.requireNonNull(courseCode, "courseCode");
            Objects.requireNonNull(amendedMark, "amendedMark");
            Objects.requireNonNull(reason, "reason");
            previousMark = previousMark == null ? "" : previousMark;
            authorizedBy = authorizedBy == null ? "" : authorizedBy;
        }
    }

    public record RegistrarSignatureBlock(
            String registrarName,
            String registrarTitle,
            LocalDate signedDate,
            String verificationCode
    ) {
        public RegistrarSignatureBlock {
            registrarName = registrarName == null ? "" : registrarName;
            registrarTitle = registrarTitle == null ? "" : registrarTitle;
            verificationCode = verificationCode == null ? "" : verificationCode;
        }
    }
}
