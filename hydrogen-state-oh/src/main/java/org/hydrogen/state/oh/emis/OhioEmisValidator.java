package org.hydrogen.state.oh.emis;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.hydrogen.spi.StudentFieldValidator.FieldViolation;
import org.hydrogen.spi.reporting.StateReportingPack.CourseLinkRecord;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;
import org.hydrogen.spi.reporting.StateReportingPack.ValidationDiagnostic;
import org.hydrogen.state.oh.OhioStudentFieldValidator;
import org.hydrogen.state.oh.attendance.OhioEmisAdmAuditor;

/**
 * Pure-JDK validator for Ohio ODEW EMIS reporting collections ({@code FD}, {@code FN}, {@code FS}, {@code GI},
 * {@code GQ}, {@code CN}, {@code LN}, and combined bundles).
 *
 * <p>Delegates SSID, IRN, and district-relationship checks to {@link OhioStudentFieldValidator}, enforces
 * non-overlapping {@code FS} standing dates, FTE bounds and per-student split caps ({@code <= 1.0000}), and
 * cross-record {@code GI}/{@code FD}/{@code FS}/{@code LN} referential integrity.
 *
 * <p><b>Zero raw PII invariant:</b> diagnostic messages never echo student names, dates of birth, SSIDs, or raw
 * user-entered field text.
 */
public final class OhioEmisValidator {

    public static final String SEVERITY_ERROR = "ERROR";
    public static final String SEVERITY_WARNING = "WARNING";

    public static final String CODE_MISSING_HEADER = "MISSING_HEADER";
    public static final String CODE_INVALID_DISTRICT_IRN = "INVALID_DISTRICT_IRN";
    public static final String CODE_MISSING_SCHOOL_YEAR = "MISSING_SCHOOL_YEAR";
    public static final String CODE_NULL_STUDENT_RECORD = "NULL_STUDENT_RECORD";
    public static final String CODE_INVALID_SSID = "INVALID_SSID";
    public static final String CODE_INVALID_BUILDING_IRN = "INVALID_BUILDING_IRN";
    public static final String CODE_INVALID_HOST_IRN = "INVALID_HOST_IRN";
    public static final String CODE_INVALID_DISTRICT_RELATIONSHIP = "INVALID_DISTRICT_RELATIONSHIP";
    public static final String CODE_MISSING_LAST_NAME = "MISSING_LAST_NAME";
    public static final String CODE_MISSING_FIRST_NAME = "MISSING_FIRST_NAME";
    public static final String CODE_MISSING_BIRTH_DATE = "MISSING_BIRTH_DATE";
    public static final String CODE_INVALID_GENDER = "INVALID_GENDER";
    public static final String CODE_MISSING_ENTRY_DATE = "MISSING_ENTRY_DATE";
    public static final String CODE_EXIT_BEFORE_ENTRY = "EXIT_BEFORE_ENTRY";
    public static final String CODE_MISSING_EXIT_CODE = "MISSING_EXIT_CODE";
    public static final String CODE_FTE_OUT_OF_RANGE = "FTE_OUT_OF_RANGE";
    public static final String CODE_FTE_SPLIT_EXCEEDS_ONE = "FTE_SPLIT_EXCEEDS_ONE";
    public static final String CODE_OVERLAPPING_FS_STANDING = "OVERLAPPING_FS_STANDING";
    public static final String CODE_NEGATIVE_ATTENDANCE_DAYS = "NEGATIVE_ATTENDANCE_DAYS";
    public static final String CODE_INCONSISTENT_STUDENT_SSID = "INCONSISTENT_STUDENT_SSID";
    public static final String CODE_DUPLICATE_SSID_ACROSS_STUDENTS = "DUPLICATE_SSID_ACROSS_STUDENTS";
    public static final String CODE_MISSING_GI_REFERENCE = "MISSING_GI_REFERENCE";
    public static final String CODE_MISSING_FS_REFERENCE = "MISSING_FS_REFERENCE";
    public static final String CODE_MISSING_FD_REFERENCE = "MISSING_FD_REFERENCE";
    public static final String CODE_MISSING_COURSE_CODE = "MISSING_COURSE_CODE";
    public static final String CODE_INVALID_SUBJECT_CODE = "INVALID_SUBJECT_CODE";
    public static final String CODE_INVALID_COMPLETION_STATUS = "INVALID_COMPLETION_STATUS";
    public static final String CODE_NEGATIVE_CREDITS_ATTEMPTED = "NEGATIVE_CREDITS_ATTEMPTED";
    public static final String CODE_NEGATIVE_CREDITS_EARNED = "NEGATIVE_CREDITS_EARNED";
    public static final String CODE_CREDITS_EARNED_EXCEEDS_ATTEMPTED = "CREDITS_EARNED_EXCEEDS_ATTEMPTED";

    private static final Pattern SUBJECT_CODE_PATTERN = Pattern.compile("^[0-9]{5,6}$");
    private static final Set<String> VALID_GENDERS = Set.of("M", "F", "N", "X");
    private static final Set<String> VALID_COMPLETION_STATUSES = Set.of(
            "1", "2", "3", "4", "5", "CP", "CS", "CF", "IP", "WD", "AU", "I", "NC");

    private final OhioStudentFieldValidator fieldValidator = new OhioStudentFieldValidator();

    private record StandingKey(long studentId, String buildingIrn) {}

    /**
     * Validates the submitting district header (6-digit Ohio IRN and school year label).
     */
    public void validateHeader(DistrictSubmittingHeader header, List<ValidationDiagnostic> diagnostics) {
        if (header == null) {
            diagnostics.add(error(CODE_MISSING_HEADER, 0L, null, "header",
                    "DistrictSubmittingHeader is required for Ohio EMIS submission."));
            return;
        }
        if (OhioStudentFieldValidator.normalizeIrn(header.stateDistrictCode()).isEmpty()) {
            diagnostics.add(error(CODE_INVALID_DISTRICT_IRN, 0L, null, "stateDistrictCode",
                    "Submitting Ohio district IRN must be exactly 6 ASCII digits."));
        }
        if (header.schoolYearLabel() == null || header.schoolYearLabel().isBlank()) {
            diagnostics.add(error(CODE_MISSING_SCHOOL_YEAR, 0L, null, "schoolYearLabel",
                    "School year label is required for Ohio EMIS submission."));
        }
    }

    /**
     * Validates student records for {@code GI}, {@code FS}, {@code FD}, {@code FN}, and {@code GQ} consistency:
     * SSID format, 6-digit building IRN, residency code, legal demographic presence, non-overlapping {@code FS}
     * standing dates per building, FTE range and concurrent split cap ({@code <= 1.0000}), and SSID uniqueness.
     */
    public void validateStudents(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            List<ValidationDiagnostic> diagnostics) {
        if (students == null || students.isEmpty()) {
            return;
        }

        Map<Long, String> ssidByStudentId = new HashMap<>();
        Map<String, Long> studentIdBySsid = new HashMap<>();
        Map<StandingKey, List<StudentSubmissionRecord>> standingsByStudentBuilding = new LinkedHashMap<>();
        Map<Long, List<StudentSubmissionRecord>> recordsByStudentId = new LinkedHashMap<>();
        Set<Long> inconsistentSsidFlagged = new HashSet<>();
        Set<String> duplicateSsidFlagged = new HashSet<>();

        for (StudentSubmissionRecord s : students) {
            if (s == null) {
                diagnostics.add(error(CODE_NULL_STUDENT_RECORD, 0L, null, "student",
                        "Student submission record must not be null."));
                continue;
            }

            Optional<String> validSsid = OhioStudentFieldValidator.normalizeSsid(s.stateStudentId());
            if (validSsid.isEmpty()) {
                diagnostics.add(error(CODE_INVALID_SSID, s.studentId(), s.sisId(), "stateStudentId",
                        "Ohio SSID must be exactly 2 uppercase ASCII letters followed by 7 digits with no padding."));
            } else {
                String canonicalSsid = validSsid.get();
                String existingSsid = ssidByStudentId.putIfAbsent(s.studentId(), canonicalSsid);
                if (existingSsid != null && !existingSsid.equals(canonicalSsid)
                        && inconsistentSsidFlagged.add(s.studentId())) {
                    diagnostics.add(error(CODE_INCONSISTENT_STUDENT_SSID, s.studentId(), s.sisId(), "stateStudentId",
                            "Multiple distinct SSID values were supplied for the same student record."));
                }
                Long existingStudentId = studentIdBySsid.putIfAbsent(canonicalSsid, s.studentId());
                if (existingStudentId != null && existingStudentId != s.studentId()
                        && duplicateSsidFlagged.add(canonicalSsid)) {
                    diagnostics.add(error(CODE_DUPLICATE_SSID_ACROSS_STUDENTS, s.studentId(), s.sisId(),
                            "stateStudentId",
                            "The same SSID is assigned to multiple distinct student records."));
                }
            }

            Optional<String> validIrn = OhioStudentFieldValidator.normalizeIrn(s.stateSchoolCode());
            if (validIrn.isEmpty()) {
                diagnostics.add(error(CODE_INVALID_BUILDING_IRN, s.studentId(), s.sisId(), "stateSchoolCode",
                        "Ohio building IRN must be exactly 6 ASCII digits with no padding."));
            }

            if (s.residencyCode() != null && !s.residencyCode().isBlank()) {
                List<FieldViolation> residencyViolations = fieldValidator.validate(
                        Map.of("district_relationship", s.residencyCode()));
                if (!residencyViolations.isEmpty()) {
                    diagnostics.add(error(CODE_INVALID_DISTRICT_RELATIONSHIP, s.studentId(), s.sisId(),
                            "residencyCode",
                            "District relationship code must be one of 1, 2, 3, 4, or 5 with no padding."));
                }
            }

            if (s.lastName() == null || s.lastName().isBlank()) {
                diagnostics.add(error(CODE_MISSING_LAST_NAME, s.studentId(), s.sisId(), "lastName",
                        "Student legal last name is required for EMIS GI."));
            }
            if (s.firstName() == null || s.firstName().isBlank()) {
                diagnostics.add(error(CODE_MISSING_FIRST_NAME, s.studentId(), s.sisId(), "firstName",
                        "Student legal first name is required for EMIS GI."));
            }
            if (s.birthDate() == null) {
                diagnostics.add(error(CODE_MISSING_BIRTH_DATE, s.studentId(), s.sisId(), "birthDate",
                        "Student date of birth is required for EMIS GI."));
            }
            if (s.gender() != null && !s.gender().isBlank()) {
                String normalizedGender = s.gender().trim().toUpperCase(Locale.ROOT);
                if (!VALID_GENDERS.contains(normalizedGender)) {
                    diagnostics.add(error(CODE_INVALID_GENDER, s.studentId(), s.sisId(), "gender",
                            "Student gender code must be one of M, F, N, or X."));
                }
            }

            if (s.entryDate() == null) {
                diagnostics.add(error(CODE_MISSING_ENTRY_DATE, s.studentId(), s.sisId(), "entryDate",
                        "Admission date is required for EMIS FS standing."));
            }
            if (s.exitDate() != null) {
                if (s.entryDate() != null && s.exitDate().isBefore(s.entryDate())) {
                    diagnostics.add(error(CODE_EXIT_BEFORE_ENTRY, s.studentId(), s.sisId(), "exitDate",
                            "Withdrawal date must not precede admission date."));
                }
                if (s.exitCode() == null || s.exitCode().isBlank()) {
                    diagnostics.add(error(CODE_MISSING_EXIT_CODE, s.studentId(), s.sisId(), "exitCode",
                            "Withdrawal reason code is required whenever withdrawal date is populated."));
                }
            }

            if (!OhioEmisAdmAuditor.isValidPercentOfTime(s.fte())) {
                diagnostics.add(error(CODE_FTE_OUT_OF_RANGE, s.studentId(), s.sisId(), "fte",
                        "Enrollment FTE must satisfy 0.00 < FTE <= 1.00."));
            }

            if (s.totalScheduledDays() < 0
                    || s.daysPresentOnCountDay() < 0
                    || s.excusedAbsencesAfterCountDay() < 0
                    || s.unexcusedAbsencesAfterCountDay() < 0) {
                diagnostics.add(error(CODE_NEGATIVE_ATTENDANCE_DAYS, s.studentId(), s.sisId(), "attendance",
                        "Attendance day counts must not be negative."));
            }

            recordsByStudentId.computeIfAbsent(s.studentId(), k -> new ArrayList<>()).add(s);
            if (validIrn.isPresent() && s.entryDate() != null
                    && (s.exitDate() == null || !s.exitDate().isBefore(s.entryDate()))) {
                standingsByStudentBuilding
                        .computeIfAbsent(new StandingKey(s.studentId(), validIrn.get()), k -> new ArrayList<>())
                        .add(s);
            }
        }

        validateNonOverlappingStandings(standingsByStudentBuilding, diagnostics);
        validateSplitEnrollmentFteCap(header, recordsByStudentId, diagnostics);
    }

    /**
     * Validates course master ({@code CN}) and student course ({@code LN}) records, including referential integrity
     * against submitted {@code GI}/{@code FS} student SSIDs when {@code requireStudentSsid} is {@code true}.
     */
    public void validateCourseLinks(
            List<StudentSubmissionRecord> students,
            List<CourseLinkRecord> courseLinks,
            boolean requireStudentSsid,
            List<ValidationDiagnostic> diagnostics) {
        if (courseLinks == null || courseLinks.isEmpty()) {
            return;
        }

        Map<Long, String> sisIdByStudentId = new LinkedHashMap<>();
        Set<String> knownStudentSsids = new HashSet<>();
        if (students != null) {
            for (StudentSubmissionRecord s : students) {
                if (s == null) {
                    continue;
                }
                if (s.sisId() != null) {
                    sisIdByStudentId.putIfAbsent(s.studentId(), s.sisId());
                }
                OhioStudentFieldValidator.normalizeSsid(s.stateStudentId()).ifPresent(knownStudentSsids::add);
            }
        }

        for (CourseLinkRecord link : courseLinks) {
            if (link == null) {
                diagnostics.add(error(CODE_MISSING_COURSE_CODE, 0L, null, "courseCode",
                        "Course link record must not be null."));
                continue;
            }
            String sisId = sisIdByStudentId.get(link.studentId());

            if (requireStudentSsid) {
                Optional<String> validSsid = OhioStudentFieldValidator.normalizeSsid(link.stateStudentId());
                if (validSsid.isEmpty()) {
                    diagnostics.add(error(CODE_INVALID_SSID, link.studentId(), sisId, "stateStudentId",
                            "EMIS LN record requires a valid 9-character Ohio SSID."));
                } else if (!knownStudentSsids.isEmpty() && !knownStudentSsids.contains(validSsid.get())) {
                    diagnostics.add(error(CODE_MISSING_GI_REFERENCE, link.studentId(), sisId, "stateStudentId",
                            "EMIS LN record references a student SSID absent from GI/FS student records."));
                }
            }

            if (OhioStudentFieldValidator.normalizeIrn(link.stateSchoolCode()).isEmpty()) {
                diagnostics.add(error(CODE_INVALID_BUILDING_IRN, link.studentId(), sisId, "stateSchoolCode",
                        "Course record requires a 6-digit Ohio building IRN."));
            }
            if (link.hostStateSchoolCode() != null && !link.hostStateSchoolCode().isBlank()
                    && OhioStudentFieldValidator.normalizeIrn(link.hostStateSchoolCode()).isEmpty()) {
                diagnostics.add(error(CODE_INVALID_HOST_IRN, link.studentId(), sisId, "hostStateSchoolCode",
                        "Host or provider IRN must be exactly 6 ASCII digits."));
            }
            if (link.courseCode() == null || link.courseCode().isBlank()) {
                diagnostics.add(error(CODE_MISSING_COURSE_CODE, link.studentId(), sisId, "courseCode",
                        "Local course code is required for EMIS CN/LN."));
            }
            if (link.scedCode() == null || !SUBJECT_CODE_PATTERN.matcher(link.scedCode().trim()).matches()) {
                diagnostics.add(error(CODE_INVALID_SUBJECT_CODE, link.studentId(), sisId, "scedCode",
                        "EMIS subject code must be 5 or 6 ASCII digits."));
            }
            if (requireStudentSsid) {
                String status = link.completionStatus() == null
                        ? ""
                        : link.completionStatus().trim().toUpperCase(Locale.ROOT);
                if (!VALID_COMPLETION_STATUSES.contains(status)) {
                    diagnostics.add(error(CODE_INVALID_COMPLETION_STATUS, link.studentId(), sisId, "completionStatus",
                            "EMIS LN completion status must be a valid ODEW completion code."));
                }
            }
            if (link.creditsAttempted() != null && link.creditsAttempted().signum() < 0) {
                diagnostics.add(error(CODE_NEGATIVE_CREDITS_ATTEMPTED, link.studentId(), sisId, "creditsAttempted",
                        "Credits attempted must not be negative."));
            }
            if (link.creditsEarned() != null && link.creditsEarned().signum() < 0) {
                diagnostics.add(error(CODE_NEGATIVE_CREDITS_EARNED, link.studentId(), sisId, "creditsEarned",
                        "Credits earned must not be negative."));
            }
            if (link.creditsAttempted() != null && link.creditsEarned() != null
                    && link.creditsEarned().compareTo(link.creditsAttempted()) > 0) {
                diagnostics.add(error(CODE_CREDITS_EARNED_EXCEEDS_ATTEMPTED, link.studentId(), sisId, "creditsEarned",
                        "Credits earned must not exceed credits attempted."));
            }
        }
    }

    /**
     * Validates cross-record {@code GI}/{@code FD}/{@code FS}/{@code GQ}/{@code LN} referential integrity across
     * pre-extracted SSID sets, emitting zero-PII diagnostics (never echoing any SSID).
     */
    public List<ValidationDiagnostic> validateCrossRecordReferentialIntegrity(
            Set<String> giSsids,
            Set<String> fdSsids,
            Set<String> fsSsids,
            Set<String> gqSsids,
            Set<String> lnSsids) {
        Set<String> safeGi = giSsids == null ? Set.of() : giSsids;
        Set<String> safeFd = fdSsids == null ? Set.of() : fdSsids;
        Set<String> safeFs = fsSsids == null ? Set.of() : fsSsids;
        Set<String> safeGq = gqSsids == null ? Set.of() : gqSsids;
        Set<String> safeLn = lnSsids == null ? Set.of() : lnSsids;

        List<ValidationDiagnostic> diagnostics = new ArrayList<>();
        int missingGiForFd = countMissing(safeFd, safeGi);
        if (missingGiForFd > 0) {
            diagnostics.add(error(CODE_MISSING_GI_REFERENCE, 0L, null, "fd",
                    "One or more EMIS FD records (" + missingGiForFd + ") have no matching GI demographic record."));
        }
        int missingGiForFs = countMissing(safeFs, safeGi);
        if (missingGiForFs > 0) {
            diagnostics.add(error(CODE_MISSING_GI_REFERENCE, 0L, null, "fs",
                    "One or more EMIS FS records (" + missingGiForFs + ") have no matching GI demographic record."));
        }
        int missingGiForGq = countMissing(safeGq, safeGi);
        if (missingGiForGq > 0) {
            diagnostics.add(error(CODE_MISSING_GI_REFERENCE, 0L, null, "gq",
                    "One or more EMIS GQ records (" + missingGiForGq + ") have no matching GI demographic record."));
        }
        int missingGiForLn = countMissing(safeLn, safeGi);
        if (missingGiForLn > 0) {
            diagnostics.add(error(CODE_MISSING_GI_REFERENCE, 0L, null, "ln",
                    "One or more EMIS LN records (" + missingGiForLn + ") have no matching GI demographic record."));
        }
        int missingFsForFd = countMissing(safeFd, safeFs);
        if (missingFsForFd > 0) {
            diagnostics.add(error(CODE_MISSING_FS_REFERENCE, 0L, null, "fd",
                    "One or more EMIS FD records (" + missingFsForFd + ") have no matching FS standing record."));
        }
        int missingFdForFs = countMissing(safeFs, safeFd);
        if (missingFdForFs > 0) {
            diagnostics.add(error(CODE_MISSING_FD_REFERENCE, 0L, null, "fs",
                    "One or more EMIS FS records (" + missingFdForFs + ") have no matching FD attribute record."));
        }
        return List.copyOf(diagnostics);
    }

    private static int countMissing(Set<String> required, Set<String> reference) {
        int missing = 0;
        for (String key : required) {
            if (!reference.contains(key)) {
                missing++;
            }
        }
        return missing;
    }

    private static void validateNonOverlappingStandings(
            Map<StandingKey, List<StudentSubmissionRecord>> standingsByStudentBuilding,
            List<ValidationDiagnostic> diagnostics) {
        for (List<StudentSubmissionRecord> records : standingsByStudentBuilding.values()) {
            if (records.size() < 2) {
                continue;
            }
            List<StudentSubmissionRecord> sorted = new ArrayList<>(records);
            sorted.sort((a, b) -> {
                int cmp = a.entryDate().compareTo(b.entryDate());
                if (cmp != 0) {
                    return cmp;
                }
                LocalDate endA = a.exitDate() == null ? LocalDate.MAX : a.exitDate();
                LocalDate endB = b.exitDate() == null ? LocalDate.MAX : b.exitDate();
                return endA.compareTo(endB);
            });

            boolean overlapFound = false;
            LocalDate maxEnd = sorted.getFirst().exitDate() == null ? LocalDate.MAX : sorted.getFirst().exitDate();
            for (int i = 1; i < sorted.size(); i++) {
                StudentSubmissionRecord current = sorted.get(i);
                if (!current.entryDate().isAfter(maxEnd)) {
                    overlapFound = true;
                    break;
                }
                LocalDate currentEnd = current.exitDate() == null ? LocalDate.MAX : current.exitDate();
                if (currentEnd.isAfter(maxEnd)) {
                    maxEnd = currentEnd;
                }
            }
            if (overlapFound) {
                StudentSubmissionRecord first = sorted.getFirst();
                diagnostics.add(error(CODE_OVERLAPPING_FS_STANDING, first.studentId(), first.sisId(), "entryDate",
                        "Student has overlapping EMIS FS standing date ranges at the same building IRN."));
            }
        }
    }

    private static void validateSplitEnrollmentFteCap(
            DistrictSubmittingHeader header,
            Map<Long, List<StudentSubmissionRecord>> recordsByStudentId,
            List<ValidationDiagnostic> diagnostics) {
        LocalDate countDate = header == null ? null : header.countDate();
        for (List<StudentSubmissionRecord> records : recordsByStudentId.values()) {
            if (records.size() < 2) {
                continue;
            }
            List<StudentSubmissionRecord> valid = new ArrayList<>();
            Set<LocalDate> probeDates = new HashSet<>();
            if (countDate != null) {
                probeDates.add(countDate);
            }
            for (StudentSubmissionRecord r : records) {
                if (!OhioEmisAdmAuditor.isValidPercentOfTime(r.fte())) {
                    continue;
                }
                if (r.entryDate() != null && r.exitDate() != null && r.exitDate().isBefore(r.entryDate())) {
                    continue;
                }
                valid.add(r);
                if (r.entryDate() != null) {
                    probeDates.add(r.entryDate());
                }
            }
            if (valid.size() < 2) {
                continue;
            }

            BigDecimal maxConcurrent = BigDecimal.ZERO;
            if (probeDates.isEmpty()) {
                for (StudentSubmissionRecord r : valid) {
                    maxConcurrent = maxConcurrent.add(r.fte());
                }
            } else {
                for (LocalDate probe : probeDates) {
                    BigDecimal sum = BigDecimal.ZERO;
                    for (StudentSubmissionRecord r : valid) {
                        boolean started = r.entryDate() == null || !r.entryDate().isAfter(probe);
                        boolean notExited = r.exitDate() == null || !r.exitDate().isBefore(probe);
                        if (started && notExited) {
                            sum = sum.add(r.fte());
                        }
                    }
                    if (sum.compareTo(maxConcurrent) > 0) {
                        maxConcurrent = sum;
                    }
                }
            }

            if (maxConcurrent.compareTo(BigDecimal.ONE) > 0) {
                StudentSubmissionRecord first = valid.getFirst();
                diagnostics.add(error(CODE_FTE_SPLIT_EXCEEDS_ONE, first.studentId(), first.sisId(), "fte",
                        "Combined concurrent FTE across split enrollments ("
                                + maxConcurrent.setScale(4, RoundingMode.HALF_UP).toPlainString()
                                + ") exceeds 1.0000."));
            }
        }
    }

    private static ValidationDiagnostic error(
            String code,
            long studentId,
            String sisId,
            String field,
            String message) {
        return new ValidationDiagnostic(SEVERITY_ERROR, code, studentId, sisId, field, message);
    }
}
