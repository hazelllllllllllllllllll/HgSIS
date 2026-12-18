package org.hydrogen.domain.midatahub;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.MiDataHubSisException;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.PreflightValidationReport;

/**
 * Pure, deterministic offline validator for Michigan Data Hub (MiDataHub) Ed-Fi ODS/API v7.x
 * publish payloads and Michigan 10-digit UIC inputs.
 *
 * <p>Performs zero network or database I/O so districts can inspect CEPI/Ed-Fi readiness
 * diagnostics during dry-run previews and Sandbox testing before live credentials are issued.
 */
public final class MiDataHubEdFiPayloadValidator {

    /** Minimum supported Ed-Fi school year for pre-flight validation. */
    public static final int MIN_SCHOOL_YEAR = 2000;

    /** Maximum supported Ed-Fi school year for pre-flight validation. */
    public static final int MAX_SCHOOL_YEAR = 2100;

    /** Minimum permitted exact numeric term grade percentage (inclusive). */
    public static final BigDecimal MIN_TERM_GRADE_PERCENTAGE = new BigDecimal("0.00");

    /** Maximum permitted exact numeric term grade percentage (inclusive, allowing extra credit). */
    public static final BigDecimal MAX_TERM_GRADE_PERCENTAGE = new BigDecimal("150.00");

    /** Required Ed-Fi v7.x namespace prefix for attendance event category descriptors. */
    public static final String ATTENDANCE_DESCRIPTOR_PREFIX =
            "uri://ed-fi.org/AttendanceEventCategoryDescriptor#";

    private static final Pattern FIVE_DIGIT_CODE = Pattern.compile("^[0-9]{5}$");
    private static final Pattern TEN_DIGIT_UIC = Pattern.compile("^[0-9]{10}$");
    private static final Pattern UIC_SEPARATORS = Pattern.compile("[\\s\\-\\u2010-\\u2015]+");

    private MiDataHubEdFiPayloadValidator() {}

    // ---- Pure Input & Outcome Models -------------------------------------------------------------------

    /** Active school metadata evaluated for Michigan 5-digit EEM building code readiness. */
    public record SchoolInput(long id, String name, String stateSchoolCode) {}

    /** Active course metadata evaluated for Ed-Fi {@code courseCode} completeness. */
    public record CourseInput(long id, Long schoolId, String courseCode, String title) {}

    /** Active section metadata evaluated for Ed-Fi {@code courseCode} and active school link completeness. */
    public record SectionInput(long id, Long schoolId, String courseCode, String sectionNumber) {}

    /** Active student metadata evaluated for 10-digit Michigan UIC format and uniqueness. */
    public record StudentInput(
            long id,
            String sisId,
            String stateStudentId,
            String firstName,
            String lastName) {}

    /** Attendance event evaluated for valid date and Ed-Fi {@code AttendanceEventCategoryDescriptor} URI. */
    public record AttendanceInput(
            long id,
            long studentId,
            Long schoolId,
            LocalDate attendanceDate,
            String descriptorUri) {}

    /** Term grade evaluated for course identity and exact {@link BigDecimal} percentage bounds. */
    public record TermGradeInput(
            long id,
            long studentId,
            Long sectionId,
            String courseCode,
            BigDecimal percentage,
            String letterGrade) {}

    /** Complete offline snapshot of a district's publishable Ed-Fi v7.x records. */
    public record PublishPreflightSnapshot(
            String stateDistrictCode,
            int schoolYear,
            List<SchoolInput> schools,
            List<CourseInput> courses,
            List<SectionInput> sections,
            List<StudentInput> students,
            List<AttendanceInput> attendanceEvents,
            List<TermGradeInput> termGrades) {

        public PublishPreflightSnapshot {
            schools = cleanList(schools);
            courses = cleanList(courses);
            sections = cleanList(sections);
            students = cleanList(students);
            attendanceEvents = cleanList(attendanceEvents);
            termGrades = cleanList(termGrades);
        }
    }

    /**
     * Full deterministic validation outcome combining the structured {@link PreflightValidationReport}
     * with normalized student UICs and invalid record ID sets so publishers skip malformed payloads cleanly.
     */
    public record ValidationOutcome(
            PreflightValidationReport report,
            Map<Long, String> validNormalizedUicByStudentId,
            Set<String> duplicateUics,
            Set<Long> invalidCourseIds,
            Set<Long> invalidSectionIds,
            Set<Long> invalidAttendanceIds,
            Set<Long> invalidGradeIds) {

        public ValidationOutcome {
            Objects.requireNonNull(report, "report");
            validNormalizedUicByStudentId = validNormalizedUicByStudentId == null
                    ? Map.of()
                    : Map.copyOf(validNormalizedUicByStudentId);
            duplicateUics = duplicateUics == null ? Set.of() : Set.copyOf(duplicateUics);
            invalidCourseIds = invalidCourseIds == null ? Set.of() : Set.copyOf(invalidCourseIds);
            invalidSectionIds = invalidSectionIds == null ? Set.of() : Set.copyOf(invalidSectionIds);
            invalidAttendanceIds = invalidAttendanceIds == null ? Set.of() : Set.copyOf(invalidAttendanceIds);
            invalidGradeIds = invalidGradeIds == null ? Set.of() : Set.copyOf(invalidGradeIds);
        }
    }

    // ---- Primary Pre-Flight Validation Entry Points ----------------------------------------------------

    /**
     * Runs all offline Michigan CEPI / Ed-Fi v7.x pre-flight checks on {@code snapshot} and returns
     * a structured {@link PreflightValidationReport}.
     */
    public static PreflightValidationReport validate(PublishPreflightSnapshot snapshot) {
        return evaluate(snapshot).report();
    }

    /**
     * Runs all offline Michigan CEPI / Ed-Fi v7.x pre-flight checks on {@code snapshot}, returning
     * both the {@link PreflightValidationReport} and per-entity classification sets used during publish.
     */
    public static ValidationOutcome evaluate(PublishPreflightSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");

        List<String> warnings = new ArrayList<>();
        List<String> blockingErrors = new ArrayList<>();
        Set<Long> knownSchoolIds = new HashSet<>();
        Set<Long> invalidCourseIds = new HashSet<>();
        Set<Long> invalidSectionIds = new HashSet<>();
        Set<Long> invalidAttendanceIds = new HashSet<>();
        Set<Long> invalidGradeIds = new HashSet<>();

        // 1. School year bounds (2000..2100).
        if (!isValidSchoolYear(snapshot.schoolYear())) {
            blockingErrors.add(
                    "School year " + snapshot.schoolYear() + " is outside valid Ed-Fi bounds ("
                            + MIN_SCHOOL_YEAR + ".." + MAX_SCHOOL_YEAR + ").");
        }

        // 2. Michigan 5-digit district LEA code (warning only so sandbox testing is never blocked).
        String rawDistrictCode = snapshot.stateDistrictCode();
        if (!isValidFiveDigitMichiganCode(rawDistrictCode)) {
            if (rawDistrictCode == null || rawDistrictCode.isBlank()) {
                warnings.add("District LEA code is missing (expected a 5-digit Michigan EEM district code); "
                        + "using fallback LEA ID.");
            } else {
                warnings.add("District LEA code '" + rawDistrictCode.trim()
                        + "' is not a 5-digit Michigan EEM district code; using fallback LEA ID.");
            }
        }

        // 3. Michigan 5-digit EEM building codes for active schools (warning only).
        for (SchoolInput school : snapshot.schools()) {
            if (school.id() > 0) {
                knownSchoolIds.add(school.id());
            }
            String rawSchoolCode = school.stateSchoolCode();
            if (!isValidFiveDigitMichiganCode(rawSchoolCode)) {
                String schoolLabel = (school.name() != null && !school.name().isBlank())
                        ? school.name().trim()
                        : "School #" + school.id();
                if (rawSchoolCode == null || rawSchoolCode.isBlank()) {
                    warnings.add("School '" + schoolLabel
                            + "' is missing a 5-digit Michigan EEM building code; using derived schoolId.");
                } else {
                    warnings.add("School '" + schoolLabel
                            + "' has non-5-digit Michigan EEM building code '" + rawSchoolCode.trim()
                            + "'; using derived schoolId.");
                }
            }
        }

        // 4. Courses — required courseCode identity.
        for (CourseInput course : snapshot.courses()) {
            if (course.courseCode() == null || course.courseCode().isBlank()) {
                invalidCourseIds.add(course.id());
                blockingErrors.add("Course #" + course.id()
                        + " is missing a required courseCode for Ed-Fi v7.x.");
            }
        }

        // 5. Sections — required courseCode and active school link.
        for (SectionInput section : snapshot.sections()) {
            boolean invalid = false;
            if (section.courseCode() == null || section.courseCode().isBlank()) {
                blockingErrors.add("Section #" + section.id()
                        + " is missing a required courseCode for Ed-Fi v7.x.");
                invalid = true;
            }
            Long sectionSchoolId = section.schoolId();
            if (sectionSchoolId == null
                    || sectionSchoolId <= 0L
                    || (!knownSchoolIds.isEmpty() && !knownSchoolIds.contains(sectionSchoolId))) {
                blockingErrors.add("Section #" + section.id()
                        + " is missing a valid active school link (schoolId=" + sectionSchoolId + ").");
                invalid = true;
            }
            if (invalid) {
                invalidSectionIds.add(section.id());
            }
        }

        // 6. Students — 10-digit Michigan UIC format check (whitespace/hyphen tolerant) & duplicate detection.
        Map<String, List<StudentInput>> studentsByNormalizedUic = new LinkedHashMap<>();
        for (StudentInput student : snapshot.students()) {
            String rawUic = student.stateStudentId();
            String normalized = normalizeUic(rawUic);
            if (normalized == null) {
                warnings.add("Student " + formatStudentLabel(student)
                        + " is missing a valid 10-digit Michigan UIC and was skipped.");
                continue;
            }
            if (!TEN_DIGIT_UIC.matcher(normalized).matches()) {
                warnings.add("Student " + formatStudentLabel(student)
                        + " has malformed 10-digit Michigan UIC '" + rawUic.trim() + "' and was skipped.");
                continue;
            }
            studentsByNormalizedUic.computeIfAbsent(normalized, k -> new ArrayList<>()).add(student);
        }

        Map<Long, String> validNormalizedUicByStudentId = new LinkedHashMap<>();
        Set<String> duplicateUics = new LinkedHashSet<>();
        for (Map.Entry<String, List<StudentInput>> entry : studentsByNormalizedUic.entrySet()) {
            String uic = entry.getKey();
            List<StudentInput> matches = entry.getValue();
            Set<Long> distinctStudentIds = new LinkedHashSet<>();
            for (StudentInput st : matches) {
                distinctStudentIds.add(st.id());
            }
            if (distinctStudentIds.size() > 1) {
                duplicateUics.add(uic);
                StringBuilder labels = new StringBuilder();
                for (StudentInput st : matches) {
                    if (!labels.isEmpty()) {
                        labels.append(", ");
                    }
                    labels.append(formatStudentLabel(st));
                }
                blockingErrors.add("Duplicate 10-digit Michigan UIC " + uic
                        + " shared across distinct students (" + labels + "); resolve before publishing.");
            } else {
                for (StudentInput st : matches) {
                    validNormalizedUicByStudentId.put(st.id(), uic);
                }
            }
        }

        // 7. Attendance events — eventDate and Ed-Fi AttendanceEventCategoryDescriptor URI.
        for (AttendanceInput att : snapshot.attendanceEvents()) {
            boolean invalid = false;
            if (att.attendanceDate() == null) {
                blockingErrors.add("Attendance event #" + att.id()
                        + " (studentId=" + att.studentId() + ") is missing an eventDate.");
                invalid = true;
            }
            if (!isValidAttendanceDescriptorUri(att.descriptorUri())) {
                blockingErrors.add("Attendance event #" + att.id()
                        + " (studentId=" + att.studentId()
                        + ") has a missing or invalid Ed-Fi AttendanceEventCategoryDescriptor URI"
                        + " (expected '" + ATTENDANCE_DESCRIPTOR_PREFIX + "...').");
                invalid = true;
            }
            if (invalid) {
                invalidAttendanceIds.add(att.id());
            }
        }

        // 8. Term grades — exact BigDecimal bounds (0.00..150.00) and courseCode completeness.
        for (TermGradeInput grade : snapshot.termGrades()) {
            boolean invalid = false;
            if (grade.courseCode() == null || grade.courseCode().isBlank()) {
                blockingErrors.add("Term grade #" + grade.id()
                        + " (studentId=" + grade.studentId() + ") is missing a required courseCode.");
                invalid = true;
            }
            BigDecimal pct = grade.percentage();
            if (pct != null && !isValidTermGradePercentage(pct)) {
                blockingErrors.add("Term grade #" + grade.id()
                        + " (studentId=" + grade.studentId() + ") has out-of-range numeric percentage "
                        + pct.toPlainString() + " (must be between 0.00 and 150.00).");
                invalid = true;
            }
            if (invalid) {
                invalidGradeIds.add(grade.id());
            }
        }

        PreflightValidationReport report = new PreflightValidationReport(warnings, blockingErrors);
        return new ValidationOutcome(
                report,
                validNormalizedUicByStudentId,
                duplicateUics,
                invalidCourseIds,
                invalidSectionIds,
                invalidAttendanceIds,
                invalidGradeIds);
    }

    // ---- Atomic Field Validators & Normalizers ---------------------------------------------------------

    /**
     * Strips leading/trailing whitespace, internal spaces, and hyphen/dash separators from a raw UIC
     * string without removing alphanumeric characters. Returns {@code null} when null or blank.
     */
    public static String normalizeUic(String rawUic) {
        if (rawUic == null) {
            return null;
        }
        String stripped = UIC_SEPARATORS.matcher(rawUic).replaceAll("");
        return stripped.isEmpty() ? null : stripped;
    }

    /** Returns {@code true} when {@code rawUic} normalizes to exactly 10 ASCII numeric digits. */
    public static boolean isValidMichiganUic(String rawUic) {
        String normalized = normalizeUic(rawUic);
        return normalized != null && TEN_DIGIT_UIC.matcher(normalized).matches();
    }

    /**
     * Normalizes {@code rawUic} (trimming whitespace and stripping internal spaces/hyphens) and
     * enforces a strict 10-digit Michigan UIC, throwing {@link MiDataHubSisException} on invalid input.
     */
    public static String requireValidMichiganUic(String rawUic) {
        String normalized = normalizeUic(rawUic);
        if (normalized == null) {
            throw new MiDataHubSisException("Michigan UIC is required (10 numeric digits).");
        }
        if (!TEN_DIGIT_UIC.matcher(normalized).matches()) {
            throw new MiDataHubSisException(
                    "Michigan UIC must be exactly 10 numeric digits after removing spaces and hyphens.");
        }
        return normalized;
    }

    /** Returns {@code true} when {@code rawCode} trims to a 5-digit numeric Michigan EEM code. */
    public static boolean isValidFiveDigitMichiganCode(String rawCode) {
        return rawCode != null && FIVE_DIGIT_CODE.matcher(rawCode.trim()).matches();
    }

    /** Returns {@code true} when {@code schoolYear} is within {@code 2000..2100} inclusive. */
    public static boolean isValidSchoolYear(int schoolYear) {
        return schoolYear >= MIN_SCHOOL_YEAR && schoolYear <= MAX_SCHOOL_YEAR;
    }

    /**
     * Returns {@code true} when {@code descriptorUri} starts with
     * {@value #ATTENDANCE_DESCRIPTOR_PREFIX} and includes a non-blank descriptor value after {@code #}.
     */
    public static boolean isValidAttendanceDescriptorUri(String descriptorUri) {
        if (descriptorUri == null || descriptorUri.isBlank()) {
            return false;
        }
        String trimmed = descriptorUri.trim();
        if (!trimmed.startsWith(ATTENDANCE_DESCRIPTOR_PREFIX)) {
            return false;
        }
        String suffix = trimmed.substring(ATTENDANCE_DESCRIPTOR_PREFIX.length());
        return !suffix.isBlank();
    }

    /**
     * Returns {@code true} when {@code percentage} is {@code null} (letter-only grade) or within
     * exact {@link BigDecimal} bounds {@code 0.00..150.00} inclusive.
     */
    public static boolean isValidTermGradePercentage(BigDecimal percentage) {
        if (percentage == null) {
            return true;
        }
        return percentage.compareTo(MIN_TERM_GRADE_PERCENTAGE) >= 0
                && percentage.compareTo(MAX_TERM_GRADE_PERCENTAGE) <= 0;
    }

    /**
     * Parses a raw term grade percentage string using exact {@link BigDecimal} arithmetic (never
     * floating point), rejecting {@code NaN}, {@code Infinity}, non-numeric input, and values
     * outside {@code 0.00..150.00}.
     */
    public static BigDecimal parseAndValidateTermGradePercentage(String rawPercentage) {
        if (rawPercentage == null || rawPercentage.isBlank()) {
            return null;
        }
        String trimmed = rawPercentage.trim();
        BigDecimal parsed;
        try {
            parsed = new BigDecimal(trimmed);
        } catch (NumberFormatException ex) {
            throw new MiDataHubSisException(
                    "Invalid numeric term grade percentage '" + trimmed + "' (expected exact decimal 0.00..150.00).",
                    ex);
        }
        if (!isValidTermGradePercentage(parsed)) {
            throw new MiDataHubSisException(
                    "Term grade percentage " + parsed.toPlainString()
                            + " is outside valid bounds (0.00..150.00).");
        }
        return parsed;
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private static String formatStudentLabel(StudentInput student) {
        String sisId = (student.sisId() != null && !student.sisId().isBlank())
                ? student.sisId().trim()
                : "ID-" + student.id();
        String last = student.lastName() != null ? student.lastName().trim() : "";
        String first = student.firstName() != null ? student.firstName().trim() : "";
        if (last.isEmpty() && first.isEmpty()) {
            return sisId;
        }
        if (last.isEmpty()) {
            return sisId + " (" + first + ")";
        }
        if (first.isEmpty()) {
            return sisId + " (" + last + ")";
        }
        return sisId + " (" + last + ", " + first + ")";
    }

    private static <T> List<T> cleanList(List<T> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        List<T> out = new ArrayList<>(input.size());
        for (T item : input) {
            if (item != null) {
                out.add(item);
            }
        }
        return List.copyOf(out);
    }
}
