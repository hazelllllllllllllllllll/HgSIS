package org.hydrogen.documents;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Immutable pure-JVM print model for the official Michigan CA-60 Cumulative Record Folder PDF.
 *
 * <p><b>Privacy invariant:</b> Models strictly FERPA-authorized cumulative educational record data
 * (demographics, legal guardian contacts, enrollment history, attendance summaries by school year,
 * academic transcript courses and GPA/credits, MCIR immunization compliance summary status only,
 * and Michigan Merit Curriculum graduation progress). Explicitly models zero sealed Tier-3 clinical
 * notes, zero McKinney-Vento or housing-stability flags, and zero confidential discipline records.
 */
public record MichiganCa60PacketDocument(
        DistrictHeader district,
        StudentHeader student,
        String middleName,
        String gender,
        String studentStatus,
        String homeAddress,
        LocalDate generatedOn,
        List<GuardianEntry> guardians,
        List<EnrollmentEntry> enrollmentHistory,
        List<AttendanceYearSummary> attendanceSummary,
        List<TranscriptCourseEntry> transcriptCourses,
        BigDecimal cumulativeUnweightedGpa,
        BigDecimal cumulativeWeightedGpa,
        BigDecimal totalCreditsAttempted,
        BigDecimal totalCreditsEarned,
        ImmunizationSummary immunizationSummary,
        MmcProgressSummary mmcProgress,
        List<String> statementsOfDisagreement) {

    public MichiganCa60PacketDocument(
            DistrictHeader district,
            StudentHeader student,
            String middleName,
            String gender,
            String studentStatus,
            String homeAddress,
            LocalDate generatedOn,
            List<GuardianEntry> guardians,
            List<EnrollmentEntry> enrollmentHistory,
            List<AttendanceYearSummary> attendanceSummary,
            List<TranscriptCourseEntry> transcriptCourses,
            BigDecimal cumulativeUnweightedGpa,
            BigDecimal cumulativeWeightedGpa,
            BigDecimal totalCreditsAttempted,
            BigDecimal totalCreditsEarned,
            ImmunizationSummary immunizationSummary,
            MmcProgressSummary mmcProgress) {
        this(
                district,
                student,
                middleName,
                gender,
                studentStatus,
                homeAddress,
                generatedOn,
                guardians,
                enrollmentHistory,
                attendanceSummary,
                transcriptCourses,
                cumulativeUnweightedGpa,
                cumulativeWeightedGpa,
                totalCreditsAttempted,
                totalCreditsEarned,
                immunizationSummary,
                mmcProgress,
                List.of());
    }

    public MichiganCa60PacketDocument {
        Objects.requireNonNull(district, "district");
        Objects.requireNonNull(student, "student");
        Objects.requireNonNull(generatedOn, "generatedOn");
        middleName = clean(middleName);
        gender = clean(gender);
        studentStatus = clean(studentStatus);
        homeAddress = clean(homeAddress);
        guardians = guardians == null ? List.of() : List.copyOf(guardians);
        enrollmentHistory = enrollmentHistory == null ? List.of() : List.copyOf(enrollmentHistory);
        attendanceSummary = attendanceSummary == null ? List.of() : List.copyOf(attendanceSummary);
        transcriptCourses = transcriptCourses == null ? List.of() : List.copyOf(transcriptCourses);
        cumulativeUnweightedGpa = normalizeScale(cumulativeUnweightedGpa, 3);
        cumulativeWeightedGpa = normalizeScale(cumulativeWeightedGpa, 3);
        totalCreditsAttempted = normalizeScale(totalCreditsAttempted, 2);
        totalCreditsEarned = normalizeScale(totalCreditsEarned, 2);
        immunizationSummary = immunizationSummary == null
                ? new ImmunizationSummary("Not Recorded", "", null, 0, false)
                : immunizationSummary;
        mmcProgress = mmcProgress == null
                ? new MmcProgressSummary("Not Evaluated", BigDecimal.ZERO, new BigDecimal("22.00"), List.of())
                : mmcProgress;
        statementsOfDisagreement = statementsOfDisagreement == null
                ? List.of()
                : statementsOfDisagreement.stream()
                        .map(MichiganCa60PacketDocument::clean)
                        .filter(s -> !s.isBlank())
                        .toList();
    }

    /** Parent or legal guardian contact record included in the CA-60 demographic header. */
    public record GuardianEntry(
            String fullName,
            String relationship,
            String primaryPhone,
            String email,
            boolean educationalRights,
            boolean livesWith) {
        public GuardianEntry {
            fullName = clean(fullName);
            relationship = clean(relationship);
            primaryPhone = clean(primaryPhone);
            email = clean(email);
        }
    }

    /** District building enrollment history entry. */
    public record EnrollmentEntry(
            String schoolYearName,
            String schoolName,
            String gradeLevel,
            LocalDate startDate,
            LocalDate endDate,
            String entryCode,
            String exitCode,
            String status) {
        public EnrollmentEntry {
            schoolYearName = clean(schoolYearName);
            schoolName = clean(schoolName);
            gradeLevel = clean(gradeLevel);
            entryCode = clean(entryCode);
            exitCode = clean(exitCode);
            status = clean(status);
        }
    }

    /** Aggregate annual attendance summary for one school year. */
    public record AttendanceYearSummary(
            String schoolYearName,
            int daysPresent,
            int daysExcusedAbsent,
            int daysUnexcusedAbsent,
            int daysTardy,
            int totalDaysRecorded,
            BigDecimal attendanceRatePct) {
        public AttendanceYearSummary {
            schoolYearName = clean(schoolYearName);
            daysPresent = Math.max(0, daysPresent);
            daysExcusedAbsent = Math.max(0, daysExcusedAbsent);
            daysUnexcusedAbsent = Math.max(0, daysUnexcusedAbsent);
            daysTardy = Math.max(0, daysTardy);
            totalDaysRecorded = Math.max(0, totalDaysRecorded);
            attendanceRatePct = normalizeScale(attendanceRatePct, 1);
        }
    }

    /** Official posted or amended academic transcript entry. */
    public record TranscriptCourseEntry(
            String schoolYearName,
            String termLabel,
            String gradeLevel,
            String courseCode,
            String courseTitle,
            String subjectArea,
            String letterGrade,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned,
            BigDecimal gpaPoints) {
        public TranscriptCourseEntry {
            schoolYearName = clean(schoolYearName);
            termLabel = clean(termLabel);
            gradeLevel = clean(gradeLevel);
            courseCode = clean(courseCode);
            courseTitle = clean(courseTitle);
            subjectArea = clean(subjectArea);
            letterGrade = clean(letterGrade);
            creditsAttempted = normalizeScale(creditsAttempted, 2);
            creditsEarned = normalizeScale(creditsEarned, 2);
            gpaPoints = normalizeScale(gpaPoints, 3);
        }
    }

    /** MCIR immunization compliance summary status only (zero medical diagnoses or clinic notes). */
    public record ImmunizationSummary(
            String mcirStatus,
            String cohortLabel,
            LocalDate lastVerifiedDate,
            int recordedDoseCount,
            boolean hasApprovedWaiver) {
        public ImmunizationSummary {
            mcirStatus = clean(mcirStatus);
            cohortLabel = clean(cohortLabel);
            recordedDoseCount = Math.max(0, recordedDoseCount);
        }
    }

    /** Michigan Merit Curriculum graduation progress summary. */
    public record MmcProgressSummary(
            String statusLabel,
            BigDecimal creditsEarned,
            BigDecimal creditsRequired,
            List<MmcAreaRow> areas) {
        public MmcProgressSummary {
            statusLabel = clean(statusLabel);
            creditsEarned = normalizeScale(creditsEarned, 2);
            creditsRequired = normalizeScale(creditsRequired, 2);
            areas = areas == null ? List.of() : List.copyOf(areas);
        }
    }

    /** Per-area Michigan Merit Curriculum credit progress row. */
    public record MmcAreaRow(
            String areaLabel,
            BigDecimal creditsEarned,
            BigDecimal creditsRequired,
            boolean met) {
        public MmcAreaRow {
            areaLabel = clean(areaLabel);
            creditsEarned = normalizeScale(creditsEarned, 2);
            creditsRequired = normalizeScale(creditsRequired, 2);
        }
    }

    private static BigDecimal normalizeScale(BigDecimal value, int scale) {
        return (value == null ? BigDecimal.ZERO : value).setScale(scale, RoundingMode.HALF_UP);
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }
}
