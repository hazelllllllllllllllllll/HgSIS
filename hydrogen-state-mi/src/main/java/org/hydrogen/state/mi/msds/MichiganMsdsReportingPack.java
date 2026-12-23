package org.hydrogen.state.mi.msds;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.hydrogen.spi.reporting.StateReportingPack;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.MsdsSpecialEdDiagnostic;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;

/**
 * Pure-JVM Michigan CEPI MSDS statutory reporting pack covering Fall General, Spring General, Student Record
 * Maintenance (SRM), Teacher-Student Data Link (TSDL), and Count Day membership FTE eligibility under
 * MCL 388.1606 and the Michigan Pupil Accounting Manual.
 *
 * <p>Stateless and free of database or network I/O; safe to share across threads.
 */
public final class MichiganMsdsReportingPack implements StateReportingPack {

    public static final String COLLECTION_FALL_GENERAL = "mi_msds_fall_general";
    public static final String COLLECTION_SPRING_GENERAL = "mi_msds_spring_general";
    public static final String COLLECTION_SRM = "mi_msds_srm";
    public static final String COLLECTION_TSDL = "mi_msds_tsdl";

    public static final String RULE_COUNT_DAY_PRESENT = "COUNT_DAY_PRESENT";
    public static final String RULE_EXCUSED_30_DAY_WINDOW = "EXCUSED_30_DAY_WINDOW";
    public static final String RULE_UNEXCUSED_10_DAY_WINDOW = "UNEXCUSED_10_DAY_WINDOW";
    public static final String RULE_COUNT_DAY_INELIGIBLE = "COUNT_DAY_INELIGIBLE";
    public static final String RULE_FTE_OUT_OF_RANGE = "FTE_OUT_OF_RANGE";
    public static final String RULE_FTE_SPLIT_EXCEEDS_ONE = "FTE_SPLIT_EXCEEDS_ONE";

    public static final String SEVERITY_ERROR = "ERROR";
    public static final String SEVERITY_WARNING = "WARNING";
    public static final String XML_MEDIA_TYPE = "application/xml; charset=utf-8";

    private static final BigDecimal ZERO_FTE = new BigDecimal("0.00");
    private static final Set<String> VALID_COMPLETION_STATUSES = Set.of(
            "AU", "CF", "CP", "CS", "I", "TO", "WE", "WP", "WF", "IP", "NC");
    private static final Set<String> VALID_ENROLLMENT_ROLES = Set.of(
            "home", "shared_time_public", "shared_time_nonpublic", "center_program");

    private static final List<CollectionSpec> COLLECTIONS = List.of(
            new CollectionSpec(
                    COLLECTION_FALL_GENERAL,
                    "Michigan CEPI MSDS Fall General Collection",
                    XML_MEDIA_TYPE,
                    ".xml"),
            new CollectionSpec(
                    COLLECTION_SPRING_GENERAL,
                    "Michigan CEPI MSDS Spring General Collection",
                    XML_MEDIA_TYPE,
                    ".xml"),
            new CollectionSpec(
                    COLLECTION_SRM,
                    "Michigan CEPI MSDS Student Record Maintenance (SRM)",
                    XML_MEDIA_TYPE,
                    ".xml"),
            new CollectionSpec(
                    COLLECTION_TSDL,
                    "Michigan CEPI MSDS Teacher-Student Data Link (TSDL)",
                    XML_MEDIA_TYPE,
                    ".xml"));

    @Override
    public List<CollectionSpec> supportedCollections() {
        return COLLECTIONS;
    }

    @Override
    public List<CountDayEligibilityResult> evaluateCountDay(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students) {
        if (students == null || students.isEmpty()) {
            return List.of();
        }

        Map<Long, BigDecimal> combinedFteByStudent = sumPositiveFteByStudent(students);
        List<CountDayEligibilityResult> results = new ArrayList<>(students.size());

        for (StudentSubmissionRecord s : students) {
            if (s.fte() == null
                    || s.fte().compareTo(BigDecimal.ZERO) <= 0
                    || s.fte().compareTo(BigDecimal.ONE) > 0) {
                results.add(new CountDayEligibilityResult(
                        s.studentId(),
                        s.sisId(),
                        RULE_FTE_OUT_OF_RANGE,
                        false,
                        ZERO_FTE,
                        "Enrollment FTE must satisfy 0.00 < FTE <= 1.00."));
                continue;
            }

            BigDecimal combined = combinedFteByStudent.getOrDefault(s.studentId(), BigDecimal.ZERO);
            if (combined.compareTo(BigDecimal.ONE) > 0) {
                results.add(new CountDayEligibilityResult(
                        s.studentId(),
                        s.sisId(),
                        RULE_FTE_SPLIT_EXCEEDS_ONE,
                        false,
                        ZERO_FTE,
                        "Combined FTE across split or shared-time enrollments ("
                                + combined.setScale(2, RoundingMode.HALF_UP).toPlainString()
                                + ") exceeds 1.00."));
                continue;
            }

            if (header != null && header.countDate() != null) {
                if (s.entryDate() != null && s.entryDate().isAfter(header.countDate())) {
                    results.add(new CountDayEligibilityResult(
                            s.studentId(),
                            s.sisId(),
                            RULE_COUNT_DAY_INELIGIBLE,
                            false,
                            ZERO_FTE,
                            "Student entry date is after Count Day."));
                    continue;
                }
                if (s.exitDate() != null && s.exitDate().isBefore(header.countDate())) {
                    results.add(new CountDayEligibilityResult(
                            s.studentId(),
                            s.sisId(),
                            RULE_COUNT_DAY_INELIGIBLE,
                            false,
                            ZERO_FTE,
                            "Student exited prior to Count Day."));
                    continue;
                }
            }

            BigDecimal claimed = s.fte().setScale(2, RoundingMode.HALF_UP);

            if (s.presentOnCountDay()) {
                results.add(new CountDayEligibilityResult(
                        s.studentId(),
                        s.sisId(),
                        RULE_COUNT_DAY_PRESENT,
                        true,
                        claimed,
                        "Student attended and received instruction on Count Day."));
            } else if (s.excusedAbsencesAfterCountDay() > 0 && s.unexcusedAbsencesAfterCountDay() <= 0) {
                if (s.excusedAbsencesAfterCountDay() <= 30) {
                    results.add(new CountDayEligibilityResult(
                            s.studentId(),
                            s.sisId(),
                            RULE_EXCUSED_30_DAY_WINDOW,
                            true,
                            claimed,
                            "Excused absence on Count Day; student returned within 30 calendar days ("
                                    + s.excusedAbsencesAfterCountDay() + " days)."));
                } else {
                    results.add(new CountDayEligibilityResult(
                            s.studentId(),
                            s.sisId(),
                            RULE_COUNT_DAY_INELIGIBLE,
                            false,
                            ZERO_FTE,
                            "Excused absence on Count Day exceeded the 30-calendar-day return window ("
                                    + s.excusedAbsencesAfterCountDay() + " days)."));
                }
            } else if (s.unexcusedAbsencesAfterCountDay() > 0) {
                if (s.unexcusedAbsencesAfterCountDay() <= 10) {
                    results.add(new CountDayEligibilityResult(
                            s.studentId(),
                            s.sisId(),
                            RULE_UNEXCUSED_10_DAY_WINDOW,
                            true,
                            claimed,
                            "Unexcused absence on Count Day; student attended within 10 consecutive school days ("
                                    + s.unexcusedAbsencesAfterCountDay() + " school days)."));
                } else {
                    results.add(new CountDayEligibilityResult(
                            s.studentId(),
                            s.sisId(),
                            RULE_COUNT_DAY_INELIGIBLE,
                            false,
                            ZERO_FTE,
                            "Unexcused absence on Count Day exceeded the 10-school-day return window ("
                                    + s.unexcusedAbsencesAfterCountDay() + " school days)."));
                }
            } else {
                results.add(new CountDayEligibilityResult(
                        s.studentId(),
                        s.sisId(),
                        RULE_COUNT_DAY_INELIGIBLE,
                        false,
                        ZERO_FTE,
                        "Absent on Count Day without documented return within statutory period."));
            }
        }

        return List.copyOf(results);
    }

    @Override
    public CollectionExportResult generateCollection(
            String collectionCode,
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            List<CourseLinkRecord> courseLinks) {
        return generateCollection(collectionCode, header, students, courseLinks, Map.of());
    }

    @Override
    public CollectionExportResult generateCollection(
            String collectionCode,
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            List<CourseLinkRecord> courseLinks,
            Map<Long, SpecialEducationMsdsDetail> spedDetailsByStudentId) {
        if (collectionCode == null || !isSupportedCollection(collectionCode)) {
            throw new IllegalArgumentException("Unsupported Michigan CEPI collection code: " + collectionCode);
        }

        List<StudentSubmissionRecord> safeStudents = students == null ? List.of() : students;
        List<CourseLinkRecord> safeLinks = courseLinks == null ? List.of() : courseLinks;
        Map<Long, SpecialEducationMsdsDetail> safeSpedDetails = spedDetailsByStudentId == null
                ? Map.of()
                : spedDetailsByStudentId;
        List<ValidationDiagnostic> diagnostics = new ArrayList<>();

        validateHeader(header, diagnostics);

        if (COLLECTION_TSDL.equals(collectionCode)) {
            validateCourseLinks(safeStudents, safeLinks, diagnostics);
        } else {
            validateStudents(safeStudents, diagnostics);
            validateSpecialEducationDetails(safeStudents, safeSpedDetails, diagnostics);
        }

        String fileName = buildFileName(collectionCode, header);
        boolean hasErrors = diagnostics.stream().anyMatch(d -> SEVERITY_ERROR.equals(d.severity()));
        if (hasErrors) {
            return new CollectionExportResult(
                    collectionCode,
                    fileName,
                    XML_MEDIA_TYPE,
                    new byte[0],
                    0,
                    diagnostics);
        }

        return switch (collectionCode) {
            case COLLECTION_FALL_GENERAL -> exportGeneralCollection(
                    COLLECTION_FALL_GENERAL, "Fall", fileName, header, safeStudents, safeSpedDetails, diagnostics);
            case COLLECTION_SPRING_GENERAL -> exportGeneralCollection(
                    COLLECTION_SPRING_GENERAL, "Spring", fileName, header, safeStudents, safeSpedDetails, diagnostics);
            case COLLECTION_SRM -> {
                byte[] xml = CepiMsdsXmlWriter.writeSrmCollection(header, safeStudents, safeSpedDetails);
                yield new CollectionExportResult(
                        COLLECTION_SRM, fileName, XML_MEDIA_TYPE, xml, safeStudents.size(), diagnostics);
            }
            case COLLECTION_TSDL -> {
                byte[] xml = CepiMsdsXmlWriter.writeTsdlCollection(header, safeStudents, safeLinks);
                yield new CollectionExportResult(
                        COLLECTION_TSDL, fileName, XML_MEDIA_TYPE, xml, safeLinks.size(), diagnostics);
            }
            default -> throw new IllegalArgumentException("Unsupported Michigan CEPI collection code: " + collectionCode);
        };
    }

    private CollectionExportResult exportGeneralCollection(
            String collectionCode,
            String cycleLabel,
            String fileName,
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            Map<Long, SpecialEducationMsdsDetail> spedDetailsByStudentId,
            List<ValidationDiagnostic> diagnostics) {
        List<CountDayEligibilityResult> eligibilities = evaluateCountDay(header, students);
        for (CountDayEligibilityResult elig : eligibilities) {
            if (!elig.eligible()) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_WARNING,
                        "COUNT_DAY_ZERO_CLAIM",
                        elig.studentId(),
                        elig.sisId(),
                        "presentOnCountDay",
                        "Student is ineligible for Count Day FTE claim (" + elig.ruleCode()
                                + "); GeneralEdFTE exported as 0.00."));
            }
        }
        byte[] xml = CepiMsdsXmlWriter.writeGeneralCollection(
                collectionCode, cycleLabel, header, students, eligibilities, spedDetailsByStudentId);
        return new CollectionExportResult(
                collectionCode, fileName, XML_MEDIA_TYPE, xml, students.size(), diagnostics);
    }

    private static void validateSpecialEducationDetails(
            List<StudentSubmissionRecord> students,
            Map<Long, SpecialEducationMsdsDetail> spedDetailsByStudentId,
            List<ValidationDiagnostic> diagnostics) {
        if (spedDetailsByStudentId.isEmpty()) {
            return;
        }
        Set<Long> validatedStudentIds = new java.util.HashSet<>();
        for (StudentSubmissionRecord s : students) {
            SpecialEducationMsdsDetail detail = spedDetailsByStudentId.get(s.studentId());
            if (detail == null || !validatedStudentIds.add(s.studentId())) {
                continue;
            }
            if (detail.studentId() != 0L && detail.studentId() != s.studentId()) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "SPED_DETAIL_STUDENT_MISMATCH",
                        s.studentId(),
                        s.sisId(),
                        "studentId",
                        "SpecialEducationMsdsDetail studentId (" + detail.studentId()
                                + ") does not match submission studentId (" + s.studentId() + ")."));
            }
            for (MsdsSpecialEdDiagnostic d : MichiganSpecialProgramsPack.INSTANCE.validateMsdsSpecialEd(detail)) {
                diagnostics.add(new ValidationDiagnostic(
                        d.severity(),
                        d.code(),
                        s.studentId(),
                        s.sisId(),
                        d.field(),
                        d.message()));
            }
        }
    }

    private static void validateHeader(
            DistrictSubmittingHeader header,
            List<ValidationDiagnostic> diagnostics) {
        if (header == null) {
            diagnostics.add(new ValidationDiagnostic(
                    SEVERITY_ERROR,
                    "MISSING_HEADER",
                    0L,
                    null,
                    "header",
                    "DistrictSubmittingHeader is required for CEPI MSDS submission."));
            return;
        }
        if (!isExactDigits(header.stateDistrictCode(), 5)) {
            diagnostics.add(new ValidationDiagnostic(
                    SEVERITY_ERROR,
                    "INVALID_DISTRICT_CODE",
                    0L,
                    null,
                    "stateDistrictCode",
                    "Michigan CEPI submitting district code must be exactly 5 digits."));
        }
        if (header.schoolYearLabel() == null || header.schoolYearLabel().isBlank()) {
            diagnostics.add(new ValidationDiagnostic(
                    SEVERITY_ERROR,
                    "MISSING_SCHOOL_YEAR",
                    0L,
                    null,
                    "schoolYearLabel",
                    "School year label is required for CEPI MSDS submission."));
        }
    }

    private static void validateStudents(
            List<StudentSubmissionRecord> students,
            List<ValidationDiagnostic> diagnostics) {
        Map<Long, BigDecimal> combinedFteByStudent = sumPositiveFteByStudent(students);
        Map<Long, Integer> enrollmentCountByStudent = new HashMap<>();
        for (StudentSubmissionRecord s : students) {
            enrollmentCountByStudent.merge(s.studentId(), 1, Integer::sum);
        }

        Set<Long> splitFteFlaggedStudents = new java.util.HashSet<>();

        for (StudentSubmissionRecord s : students) {
            if (!isExactDigits(s.stateStudentId(), 10)) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "INVALID_UIC",
                        s.studentId(),
                        s.sisId(),
                        "stateStudentId",
                        "Michigan UIC must be present and contain exactly 10 digits."));
            }
            if (!isExactDigits(s.stateSchoolCode(), 5)) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "INVALID_SCHOOL_CODE",
                        s.studentId(),
                        s.sisId(),
                        "stateSchoolCode",
                        "Michigan EEM stateSchoolCode must be present and contain exactly 5 digits."));
            }
            if (s.lastName() == null || s.lastName().isBlank()) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "MISSING_LAST_NAME",
                        s.studentId(),
                        s.sisId(),
                        "lastName",
                        "Student legal lastName is required."));
            }
            if (s.firstName() == null || s.firstName().isBlank()) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "MISSING_FIRST_NAME",
                        s.studentId(),
                        s.sisId(),
                        "firstName",
                        "Student legal firstName is required."));
            }
            if (s.birthDate() == null) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "MISSING_BIRTH_DATE",
                        s.studentId(),
                        s.sisId(),
                        "birthDate",
                        "Student birthDate is required for CEPI MSDS PersonalCore."));
            }
            if (s.entryDate() == null) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "MISSING_ENTRY_DATE",
                        s.studentId(),
                        s.sisId(),
                        "entryDate",
                        "Student entryDate is required for CEPI MSDS Enrollment."));
            }
            if (s.exitDate() != null) {
                if (s.entryDate() != null && s.exitDate().isBefore(s.entryDate())) {
                    diagnostics.add(new ValidationDiagnostic(
                            SEVERITY_ERROR,
                            "EXIT_BEFORE_ENTRY",
                            s.studentId(),
                            s.sisId(),
                            "exitDate",
                            "Student exitDate (" + s.exitDate() + ") must not precede entryDate (" + s.entryDate() + ")."));
                }
                if (s.exitCode() == null || s.exitCode().isBlank()) {
                    diagnostics.add(new ValidationDiagnostic(
                            SEVERITY_ERROR,
                            "MISSING_EXIT_CODE",
                            s.studentId(),
                            s.sisId(),
                            "exitCode",
                            "CEPI exitCode is required whenever exitDate is populated."));
                }
            }
            if (s.fte() == null
                    || s.fte().compareTo(BigDecimal.ZERO) <= 0
                    || s.fte().compareTo(BigDecimal.ONE) > 0) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        RULE_FTE_OUT_OF_RANGE,
                        s.studentId(),
                        s.sisId(),
                        "fte",
                        "Enrollment FTE must satisfy 0.00 < FTE <= 1.00."));
            } else if (enrollmentCountByStudent.getOrDefault(s.studentId(), 0) > 1
                    && combinedFteByStudent.getOrDefault(s.studentId(), BigDecimal.ZERO).compareTo(BigDecimal.ONE) > 0
                    && splitFteFlaggedStudents.add(s.studentId())) {
                BigDecimal combined = combinedFteByStudent.get(s.studentId()).setScale(2, RoundingMode.HALF_UP);
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        RULE_FTE_SPLIT_EXCEEDS_ONE,
                        s.studentId(),
                        s.sisId(),
                        "fte",
                        "Combined FTE across split or shared-time enrollments ("
                                + combined.toPlainString() + ") exceeds 1.00."));
            }
            if (s.enrollmentRole() != null && !s.enrollmentRole().isBlank()) {
                String role = s.enrollmentRole().trim().toLowerCase(Locale.ROOT);
                if (!VALID_ENROLLMENT_ROLES.contains(role)) {
                    diagnostics.add(new ValidationDiagnostic(
                            SEVERITY_ERROR,
                            "INVALID_ENROLLMENT_ROLE",
                            s.studentId(),
                            s.sisId(),
                            "enrollmentRole",
                            "Enrollment role '" + s.enrollmentRole() + "' must be one of " + VALID_ENROLLMENT_ROLES + "."));
                }
            }
            if (s.totalScheduledDays() < 0
                    || s.daysPresentOnCountDay() < 0
                    || s.excusedAbsencesAfterCountDay() < 0
                    || s.unexcusedAbsencesAfterCountDay() < 0) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "NEGATIVE_ATTENDANCE_DAYS",
                        s.studentId(),
                        s.sisId(),
                        "attendance",
                        "Attendance day counts must not be negative."));
            }
        }
    }

    private static void validateCourseLinks(
            List<StudentSubmissionRecord> students,
            List<CourseLinkRecord> courseLinks,
            List<ValidationDiagnostic> diagnostics) {
        Map<Long, String> sisIdByStudentId = new LinkedHashMap<>();
        for (StudentSubmissionRecord s : students) {
            if (s != null && s.sisId() != null) {
                sisIdByStudentId.putIfAbsent(s.studentId(), s.sisId());
            }
        }

        for (CourseLinkRecord link : courseLinks) {
            String sisId = sisIdByStudentId.get(link.studentId());

            if (!isExactDigits(link.stateStudentId(), 10)) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "INVALID_UIC",
                        link.studentId(),
                        sisId,
                        "stateStudentId",
                        "TSDL record requires a 10-digit Michigan UIC in stateStudentId."));
            }
            if (!isExactDigits(link.stateSchoolCode(), 5)) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "INVALID_SCHOOL_CODE",
                        link.studentId(),
                        sisId,
                        "stateSchoolCode",
                        "TSDL record requires a 5-digit Michigan EEM stateSchoolCode."));
            }
            if (link.hostStateSchoolCode() != null
                    && !link.hostStateSchoolCode().isBlank()
                    && !isExactDigits(link.hostStateSchoolCode(), 5)) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "INVALID_HOST_SCHOOL_CODE",
                        link.studentId(),
                        sisId,
                        "hostStateSchoolCode",
                        "TSDL hostStateSchoolCode for CTE or shared-time must be a 5-digit Michigan EEM code."));
            }
            if (link.courseCode() == null || link.courseCode().isBlank()) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "MISSING_COURSE_CODE",
                        link.studentId(),
                        sisId,
                        "courseCode",
                        "TSDL courseCode is required."));
            }
            if (!isExactDigits(link.scedCode(), 5)) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "INVALID_SCED_CODE",
                        link.studentId(),
                        sisId,
                        "scedCode",
                        "TSDL scedCode must be a valid 5-digit NCES SCED code."));
            }
            if (!isNumericNonBlank(link.teacherStateStaffId())) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "INVALID_TEACHER_PIC",
                        link.studentId(),
                        sisId,
                        "teacherStateStaffId",
                        "TSDL teacherStateStaffId must be a non-blank numeric Michigan PIC."));
            }
            String status = link.completionStatus() == null ? "" : link.completionStatus().trim();
            if (!VALID_COMPLETION_STATUSES.contains(status)) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "INVALID_COMPLETION_STATUS",
                        link.studentId(),
                        sisId,
                        "completionStatus",
                        "TSDL completionStatus must be a valid Michigan CEPI TSDL code (AU, CF, CP, CS, I, TO, WE, WP, WF)."));
            }
            if (link.creditsAttempted() != null && link.creditsAttempted().compareTo(BigDecimal.ZERO) < 0) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "NEGATIVE_CREDITS_ATTEMPTED",
                        link.studentId(),
                        sisId,
                        "creditsAttempted",
                        "TSDL creditsAttempted cannot be negative."));
            }
            if (link.creditsEarned() != null && link.creditsEarned().compareTo(BigDecimal.ZERO) < 0) {
                diagnostics.add(new ValidationDiagnostic(
                        SEVERITY_ERROR,
                        "NEGATIVE_CREDITS_EARNED",
                        link.studentId(),
                        sisId,
                        "creditsEarned",
                        "TSDL creditsEarned cannot be negative."));
            }
        }
    }

    private static Map<Long, BigDecimal> sumPositiveFteByStudent(List<StudentSubmissionRecord> students) {
        Map<Long, BigDecimal> sums = new HashMap<>();
        for (StudentSubmissionRecord s : students) {
            if (s != null && s.fte() != null && s.fte().compareTo(BigDecimal.ZERO) > 0) {
                sums.merge(s.studentId(), s.fte(), BigDecimal::add);
            }
        }
        return sums;
    }

    private static boolean isSupportedCollection(String code) {
        return COLLECTION_FALL_GENERAL.equals(code)
                || COLLECTION_SPRING_GENERAL.equals(code)
                || COLLECTION_SRM.equals(code)
                || COLLECTION_TSDL.equals(code);
    }

    private static String buildFileName(String collectionCode, DistrictSubmittingHeader header) {
        String district = (header != null && isExactDigits(header.stateDistrictCode(), 5))
                ? header.stateDistrictCode().trim()
                : "unknown";
        String slug = switch (collectionCode) {
            case COLLECTION_FALL_GENERAL -> "msds-fall-general";
            case COLLECTION_SPRING_GENERAL -> "msds-spring-general";
            case COLLECTION_SRM -> "msds-srm";
            case COLLECTION_TSDL -> "msds-tsdl";
            default -> "msds-export";
        };
        return slug + "-" + district + ".xml";
    }

    static String normalizeEnrollmentRole(String raw) {
        if (raw == null || raw.isBlank()) {
            return "home";
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isExactDigits(String raw, int expectedLength) {
        if (raw == null) {
            return false;
        }
        String trimmed = raw.trim();
        if (trimmed.length() != expectedLength) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch < '0' || ch > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean isNumericNonBlank(String raw) {
        if (raw == null) {
            return false;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch < '0' || ch > '9') {
                return false;
            }
        }
        return true;
    }
}
