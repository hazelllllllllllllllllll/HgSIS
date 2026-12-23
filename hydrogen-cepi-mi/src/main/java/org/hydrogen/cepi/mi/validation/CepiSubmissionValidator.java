package org.hydrogen.cepi.mi.validation;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.hydrogen.cepi.mi.CepiCollectionFamily;
import org.hydrogen.cepi.mi.CepiGradeCodes;
import org.hydrogen.cepi.mi.cteis.CteisExporter;
import org.hydrogen.cepi.mi.cteis.CteisRecord;
import org.hydrogen.cepi.mi.cteis.CteisSubmission;
import org.hydrogen.cepi.mi.earlyroster.EarlyRosterStudentRecord;
import org.hydrogen.cepi.mi.earlyroster.EarlyRosterSubmission;
import org.hydrogen.cepi.mi.earlyroster.EarlyRosterXmlGenerator;
import org.hydrogen.cepi.mi.eem.EemValidator;
import org.hydrogen.cepi.mi.gad.GadCohortRecord;
import org.hydrogen.cepi.mi.gad.GadExitStatusCodes;
import org.hydrogen.cepi.mi.gad.GadSubmission;
import org.hydrogen.cepi.mi.gad.GadXmlGenerator;
import org.hydrogen.cepi.mi.msds.MsdsStudentRecord;
import org.hydrogen.cepi.mi.msds.MsdsSubmission;
import org.hydrogen.cepi.mi.msds.MsdsXmlGenerator;
import org.hydrogen.cepi.mi.rep.RepStaffRecord;
import org.hydrogen.cepi.mi.rep.RepSubmission;
import org.hydrogen.cepi.mi.rep.RepXmlGenerator;
import org.hydrogen.cepi.mi.tsdl.TsdlCompletionStatus;
import org.hydrogen.cepi.mi.tsdl.TsdlCourseRecord;
import org.hydrogen.cepi.mi.tsdl.TsdlSubmission;
import org.hydrogen.cepi.mi.tsdl.TsdlXmlGenerator;
import org.hydrogen.cepi.mi.xml.CepiXmlVerifier;
import org.hydrogen.state.mi.MichiganStudentFieldValidator;

/**
 * Pre-upload structural and business-rule validator for Michigan CEPI MSDS, TSDL, REP, and CTEIS submissions.
 *
 * <p>Reuses {@link MichiganStudentFieldValidator} from {@code hydrogen-state-mi} for 10-digit UIC checks,
 * cross-checks district/building codes against {@link EemValidator} when supplied, and performs XXE-locked
 * round-trip XML + 2025-2026 XSD verification via {@link CepiXmlVerifier}.
 */
public final class CepiSubmissionValidator {

    private static final Pattern FIVE_DIGITS = Pattern.compile("\\d{5}");
    private static final Pattern TWO_DIGITS = Pattern.compile("\\d{2}");
    private static final Pattern PIC_PATTERN = Pattern.compile("\\d{6,10}");
    private static final Pattern CIP_PATTERN = Pattern.compile("\\d{2}\\.?\\d{4}");
    private static final Set<String> VALID_GENDERS = Set.of("M", "F", "X");
    private static final Set<String> VALID_FRL_CODES = Set.of("F", "R", "N");
    private static final Set<String> UNCREDENTIALED_STATUSES = Set.of("EXPIRED", "NONE");

    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final BigDecimal MAX_FTE = new BigDecimal("1.00");
    private static final BigDecimal MAX_NONPUBLIC_SHARED_TIME_FTE = new BigDecimal("0.75");
    private static final BigDecimal MAX_PERCENT = new BigDecimal("100.00");
    private static final BigDecimal MAX_CREDITS = new BigDecimal("100.00");
    private static final BigDecimal MAX_ATTENDANCE_DAYS = new BigDecimal("366.00");
    private static final int MAX_DECIMAL_PRECISION = 12;
    private static final int MAX_DECIMAL_SCALE = 10;

    private final MichiganStudentFieldValidator uicValidator = new MichiganStudentFieldValidator();
    private final MsdsXmlGenerator msdsXmlGenerator = new MsdsXmlGenerator();
    private final TsdlXmlGenerator tsdlXmlGenerator = new TsdlXmlGenerator();
    private final RepXmlGenerator repXmlGenerator = new RepXmlGenerator();
    private final CteisExporter cteisExporter = new CteisExporter();

    // ---- MSDS ------------------------------------------------------------------------------------------

    public CepiValidationReport validateMsds(MsdsSubmission submission) {
        return validateMsds(submission, null);
    }

    public CepiValidationReport validateMsds(MsdsSubmission submission, EemValidator eemValidator) {
        Objects.requireNonNull(submission, "submission");
        List<CepiValidationIssue> issues = new ArrayList<>();

        validateSubmissionHeader(
                submission.submittingEntityCode(),
                submission.schoolYear(),
                eemValidator,
                issues);

        if (submission.students().isEmpty()) {
            issues.add(CepiValidationIssue.warning(
                    "MSDS_EMPTY_SUBMISSION", "submission", "students",
                    "MSDS submission contains zero student records."));
            return CepiValidationReport.of(issues);
        }

        Set<MsdsBuildingUicKey> seenUicAtBuilding = new HashSet<>();
        Map<String, List<Integer>> indicesByUic = new LinkedHashMap<>();
        Map<String, BigDecimal> totalFteByUic = new LinkedHashMap<>();
        Map<String, BigDecimal> totalNonpublicFteByUic = new LinkedHashMap<>();

        LocalDate dobCeiling = submission.submissionDate() != null ? submission.submissionDate() : LocalDate.now();

        for (int i = 0; i < submission.students().size(); i++) {
            MsdsStudentRecord s = submission.students().get(i);
            String path = "students[" + i + "]";
            if (s == null) {
                issues.add(CepiValidationIssue.error(
                        "MSDS_NULL_RECORD", path, "record", "Student record must not be null."));
                continue;
            }

            boolean validUic = validateUic(s.uic(), path, "MSDS_INVALID_UIC", issues);
            requireNonBlank(s.legalFirstName(), path, "legalFirstName", "MSDS_REQUIRED_FIELD", issues);
            requireNonBlank(s.legalLastName(), path, "legalLastName", "MSDS_REQUIRED_FIELD", issues);

            if (s.dateOfBirth() == null) {
                issues.add(CepiValidationIssue.error(
                        "MSDS_REQUIRED_FIELD", path, "dateOfBirth", "Date of birth is required."));
            } else if (s.dateOfBirth().isAfter(dobCeiling)) {
                issues.add(CepiValidationIssue.error(
                        "MSDS_INVALID_DOB", path, "dateOfBirth",
                        "Date of birth cannot be after the submission date."));
            }

            if (s.gender() == null || !VALID_GENDERS.contains(s.gender().strip())) {
                issues.add(CepiValidationIssue.error(
                        "MSDS_INVALID_GENDER", path, "gender",
                        "Gender must be M, F, or X."));
            }

            boolean validDistrict = validateFiveDigitCode(
                    s.operatingDistrictCode(), path, "operatingDistrictCode", "MSDS_INVALID_DISTRICT_CODE", issues);
            boolean validBuilding = validateFiveDigitCode(
                    s.buildingCode(), path, "buildingCode", "MSDS_INVALID_BUILDING_CODE", issues);

            if (!CepiGradeCodes.isValid(s.gradeCode())) {
                issues.add(CepiValidationIssue.error(
                        "MSDS_INVALID_GRADE", path, "gradeCode",
                        "Invalid Michigan CEPI 2025-2026 grade code '" + s.gradeCode()
                                + "'. Allowed: 00-12, 14, 20, 30."));
            }

            if (eemValidator != null && validDistrict && validBuilding) {
                issues.addAll(eemValidator.validateBuilding(
                        s.operatingDistrictCode(), s.buildingCode(), s.gradeCode(), path));
            }

            if (s.entryDate() == null) {
                issues.add(CepiValidationIssue.error(
                        "MSDS_REQUIRED_FIELD", path, "entryDate", "Enrollment entry date is required."));
            }
            requireNonBlank(s.entryCode(), path, "entryCode", "MSDS_REQUIRED_FIELD", issues);

            if (s.exitDate() != null) {
                if (s.entryDate() != null && s.exitDate().isBefore(s.entryDate())) {
                    issues.add(CepiValidationIssue.error(
                            "MSDS_EXIT_BEFORE_ENTRY", path, "exitDate",
                            "Exit date (" + s.exitDate() + ") cannot precede entry date (" + s.entryDate() + ")."));
                }
                if (s.exitCode() == null || s.exitCode().isBlank()) {
                    issues.add(CepiValidationIssue.error(
                            "MSDS_EXIT_CODE_REQUIRED", path, "exitCode",
                            "Exit code is required whenever exitDate is populated."));
                }
            } else if (s.exitCode() != null && !s.exitCode().isBlank()) {
                issues.add(CepiValidationIssue.error(
                        "MSDS_EXIT_DATE_REQUIRED", path, "exitDate",
                        "Exit date is required whenever exitCode is populated."));
            }

            if (s.residencyCode() == null || !TWO_DIGITS.matcher(s.residencyCode().strip()).matches()) {
                issues.add(CepiValidationIssue.error(
                        "MSDS_INVALID_RESIDENCY_CODE", path, "residencyCode",
                        "Residency code must be exactly 2 digits."));
            }

            if (s.residentLeaNumber() != null && !s.residentLeaNumber().isBlank()
                    && !FIVE_DIGITS.matcher(s.residentLeaNumber().strip()).matches()) {
                issues.add(CepiValidationIssue.error(
                        "MSDS_INVALID_RESIDENT_LEA", path, "residentLeaNumber",
                        "Resident LEA number must be exactly 5 digits."));
            }

            // FTE rules: bounded decimal, > 0.00, <= 1.00, nonpublic shared-time <= 0.75
            boolean validFte = false;
            if (!isBoundedDecimal(s.fte())) {
                issues.add(CepiValidationIssue.error(
                        "MSDS_FTE_OUT_OF_BOUNDS", path, "fte",
                        "FTE is required and must be a bounded decimal > 0.00 and <= 1.00."));
            } else {
                if (s.fte().compareTo(ZERO) <= 0 || s.fte().compareTo(MAX_FTE) > 0) {
                    issues.add(CepiValidationIssue.error(
                            "MSDS_FTE_OUT_OF_BOUNDS", path, "fte",
                            "FTE must be > 0.00 and <= 1.00."));
                } else {
                    validFte = true;
                }
                if (s.nonpublicSharedTime() && s.fte().compareTo(MAX_NONPUBLIC_SHARED_TIME_FTE) > 0) {
                    issues.add(CepiValidationIssue.error(
                            "MSDS_NONPUBLIC_FTE_EXCEEDS_CAP", path, "fte",
                            "Nonpublic shared-time FTE cannot exceed 0.75."));
                }
            }

            validateAttendance(s, path, issues);

            if (s.specialEdEligible()
                    && (s.primaryDisabilityCode() == null || s.primaryDisabilityCode().isBlank())) {
                issues.add(CepiValidationIssue.warning(
                        "MSDS_SPED_MISSING_DISABILITY", path, "primaryDisabilityCode",
                        "Special education eligible student has no primaryDisabilityCode specified."));
            }

            if (s.freeReducedLunchCode() != null && !s.freeReducedLunchCode().isBlank()
                    && !VALID_FRL_CODES.contains(s.freeReducedLunchCode().strip())) {
                issues.add(CepiValidationIssue.error(
                        "MSDS_INVALID_FRL_CODE", path, "freeReducedLunchCode",
                        "Free/reduced lunch code must be F, R, or N, got '" + s.freeReducedLunchCode() + "'."));
            }

            if (validUic) {
                String normalizedUic = s.uic().strip();
                String dKey = s.operatingDistrictCode() == null ? "" : s.operatingDistrictCode().strip();
                String bKey = s.buildingCode() == null ? "" : s.buildingCode().strip();
                if (!seenUicAtBuilding.add(new MsdsBuildingUicKey(normalizedUic, dKey, bKey))) {
                    issues.add(CepiValidationIssue.error(
                            "MSDS_DUPLICATE_UIC", path, "uic",
                            "Duplicate student UIC in the same collection for this building."));
                }
                indicesByUic.computeIfAbsent(normalizedUic, k -> new ArrayList<>()).add(i);
                if (validFte) {
                    totalFteByUic.merge(normalizedUic, s.fte(), BigDecimal::add);
                    if (s.nonpublicSharedTime()) {
                        totalNonpublicFteByUic.merge(normalizedUic, s.fte(), BigDecimal::add);
                    }
                }
            }
        }

        // Cross-record UIC aggregation rules
        for (Map.Entry<String, List<Integer>> entry : indicesByUic.entrySet()) {
            String uic = entry.getKey();
            List<Integer> indices = entry.getValue();
            if (indices.size() > 1) {
                BigDecimal totalFte = totalFteByUic.getOrDefault(uic, ZERO);
                if (totalFte.compareTo(MAX_FTE) > 0) {
                    issues.add(CepiValidationIssue.error(
                            "MSDS_TOTAL_FTE_EXCEEDS_MAX", "students[" + indices.getLast() + "]", "fte",
                            "Total FTE across enrollments for the same student exceeds 1.00."));
                }
                BigDecimal totalSharedTime = totalNonpublicFteByUic.getOrDefault(uic, ZERO);
                if (totalSharedTime.compareTo(MAX_NONPUBLIC_SHARED_TIME_FTE) > 0) {
                    issues.add(CepiValidationIssue.error(
                            "MSDS_NONPUBLIC_FTE_EXCEEDS_CAP", "students[" + indices.getLast() + "]", "fte",
                            "Total nonpublic shared-time FTE across enrollments for the same student exceeds 0.75."));
                }
                Set<String> distinctBuildings = new HashSet<>();
                for (int idx : indices) {
                    String b = submission.students().get(idx).buildingCode();
                    distinctBuildings.add(b == null ? "" : b.strip());
                }
                if (distinctBuildings.size() > 1) {
                    issues.add(CepiValidationIssue.warning(
                            "MSDS_MULTIPLE_ENROLLMENTS_SAME_UIC", "students[" + indices.getLast() + "]", "uic",
                            "Student appears across " + distinctBuildings.size() + " buildings in this collection."));
                }
            }
        }

        return CepiValidationReport.of(issues);
    }

    // ---- TSDL ------------------------------------------------------------------------------------------

    public CepiValidationReport validateTsdl(TsdlSubmission submission) {
        return validateTsdl(submission, null);
    }

    public CepiValidationReport validateTsdl(TsdlSubmission submission, EemValidator eemValidator) {
        Objects.requireNonNull(submission, "submission");
        List<CepiValidationIssue> issues = new ArrayList<>();

        validateSubmissionHeader(
                submission.submittingEntityCode(),
                submission.schoolYear(),
                eemValidator,
                issues);

        if (submission.records().isEmpty()) {
            issues.add(CepiValidationIssue.warning(
                    "TSDL_EMPTY_SUBMISSION", "submission", "records",
                    "TSDL submission contains zero course records."));
            return CepiValidationReport.of(issues);
        }

        Set<TsdlRecordKey> seenRecords = new HashSet<>();
        for (int i = 0; i < submission.records().size(); i++) {
            TsdlCourseRecord r = submission.records().get(i);
            String path = "records[" + i + "]";
            if (r == null) {
                issues.add(CepiValidationIssue.error(
                        "TSDL_NULL_RECORD", path, "record", "TSDL course record must not be null."));
                continue;
            }

            boolean validUic = validateUic(r.uic(), path, "TSDL_INVALID_UIC", issues);
            validatePic(r.pic(), path, "TSDL_INVALID_PIC", issues);

            boolean validDistrict = validateFiveDigitCode(
                    r.operatingDistrictCode(), path, "operatingDistrictCode", "TSDL_INVALID_DISTRICT_CODE", issues);
            boolean validBuilding = validateFiveDigitCode(
                    r.buildingCode(), path, "buildingCode", "TSDL_INVALID_BUILDING_CODE", issues);

            if (eemValidator != null && validDistrict && validBuilding) {
                issues.addAll(eemValidator.validateBuilding(
                        r.operatingDistrictCode(), r.buildingCode(), null, path));
            }

            boolean validSced = r.scedCourseCode() != null && FIVE_DIGITS.matcher(r.scedCourseCode().strip()).matches();
            if (!validSced) {
                issues.add(CepiValidationIssue.error(
                        "TSDL_INVALID_SCED", path, "scedCourseCode",
                        "SCED course code must be exactly 5 digits, got '" + r.scedCourseCode() + "'."));
            }

            if (r.subjectAreaCode() != null && !r.subjectAreaCode().isBlank()) {
                String subj = r.subjectAreaCode().strip();
                if (!TWO_DIGITS.matcher(subj).matches()) {
                    issues.add(CepiValidationIssue.error(
                            "TSDL_INVALID_SUBJECT_AREA", path, "subjectAreaCode",
                            "Subject area code must be exactly 2 digits, got '" + r.subjectAreaCode() + "'."));
                } else if (validSced && !r.scedCourseCode().strip().startsWith(subj)) {
                    issues.add(CepiValidationIssue.error(
                            "TSDL_SUBJECT_AREA_MISMATCH", path, "subjectAreaCode",
                            "Subject area code '" + subj + "' does not match SCED course code '"
                                    + r.scedCourseCode().strip() + "'."));
                }
            }

            requireNonBlank(r.localCourseId(), path, "localCourseId", "TSDL_REQUIRED_FIELD", issues);

            if (!TsdlCompletionStatus.isValidCode(r.completionStatus())) {
                issues.add(CepiValidationIssue.error(
                        "TSDL_INVALID_COMPLETION_STATUS", path, "completionStatus",
                        "Completion status must be AU, CF, CP, CS, I, TO, WE, WP, or WF, got '"
                                + r.completionStatus() + "'."));
            }

            boolean attemptedOk = isBoundedDecimal(r.creditsAttempted())
                    && r.creditsAttempted().compareTo(ZERO) >= 0
                    && r.creditsAttempted().compareTo(MAX_CREDITS) <= 0;
            if (!attemptedOk) {
                issues.add(CepiValidationIssue.error(
                        "TSDL_NEGATIVE_CREDITS", path, "creditsAttempted",
                        "Credits attempted must be between 0.00 and 100.00."));
            }
            boolean earnedOk = isBoundedDecimal(r.creditsEarned())
                    && r.creditsEarned().compareTo(ZERO) >= 0
                    && r.creditsEarned().compareTo(MAX_CREDITS) <= 0;
            if (!earnedOk) {
                issues.add(CepiValidationIssue.error(
                        "TSDL_NEGATIVE_CREDITS", path, "creditsEarned",
                        "Credits earned must be between 0.00 and 100.00."));
            }
            if (attemptedOk && earnedOk && r.creditsEarned().compareTo(r.creditsAttempted()) > 0) {
                issues.add(CepiValidationIssue.error(
                        "TSDL_EARNED_EXCEEDS_ATTEMPTED", path, "creditsEarned",
                        "Credits earned cannot exceed credits attempted."));
            }

            if (validUic && validSced && r.localCourseId() != null && !r.localCourseId().isBlank()) {
                TsdlRecordKey key = new TsdlRecordKey(
                        r.uic().strip(),
                        r.buildingCode() == null ? "" : r.buildingCode().strip(),
                        r.localCourseId().strip(),
                        r.scedCourseCode().strip(),
                        r.termCode() == null ? "" : r.termCode().strip());
                if (!seenRecords.add(key)) {
                    issues.add(CepiValidationIssue.error(
                            "TSDL_DUPLICATE_COURSE_RECORD", path, "localCourseId",
                            "Duplicate TSDL course record for the same student and course."));
                }
            }
        }

        return CepiValidationReport.of(issues);
    }

    // ---- REP -------------------------------------------------------------------------------------------

    public CepiValidationReport validateRep(RepSubmission submission) {
        return validateRep(submission, null);
    }

    public CepiValidationReport validateRep(RepSubmission submission, EemValidator eemValidator) {
        Objects.requireNonNull(submission, "submission");
        List<CepiValidationIssue> issues = new ArrayList<>();

        validateSubmissionHeader(
                submission.submittingEntityCode(),
                submission.schoolYear(),
                eemValidator,
                issues);

        if (submission.staff().isEmpty()) {
            issues.add(CepiValidationIssue.warning(
                    "REP_EMPTY_SUBMISSION", "submission", "staff",
                    "REP submission contains zero staff records."));
            return CepiValidationReport.of(issues);
        }

        Set<RepAssignmentKey> seenAssignments = new HashSet<>();
        Map<String, BigDecimal> totalFteByPic = new HashMap<>();
        Map<String, Integer> lastIndexByPic = new HashMap<>();

        for (int i = 0; i < submission.staff().size(); i++) {
            RepStaffRecord s = submission.staff().get(i);
            String path = "staff[" + i + "]";
            if (s == null) {
                issues.add(CepiValidationIssue.error(
                        "REP_NULL_RECORD", path, "record", "REP staff record must not be null."));
                continue;
            }

            boolean validPic = validatePic(s.pic(), path, "REP_INVALID_PIC", issues);
            requireNonBlank(s.legalFirstName(), path, "legalFirstName", "REP_REQUIRED_FIELD", issues);
            requireNonBlank(s.legalLastName(), path, "legalLastName", "REP_REQUIRED_FIELD", issues);
            if (s.dateOfBirth() == null) {
                issues.add(CepiValidationIssue.error(
                        "REP_REQUIRED_FIELD", path, "dateOfBirth", "Date of birth is required."));
            }

            boolean validDistrict = validateFiveDigitCode(
                    s.operatingDistrictCode(), path, "operatingDistrictCode", "REP_INVALID_DISTRICT_CODE", issues);
            boolean validBuilding = validateFiveDigitCode(
                    s.buildingCode(), path, "buildingCode", "REP_INVALID_BUILDING_CODE", issues);

            if (eemValidator != null && validDistrict && validBuilding) {
                issues.addAll(eemValidator.validateBuilding(
                        s.operatingDistrictCode(), s.buildingCode(), null, path));
            }

            boolean validAssignment = validateFiveDigitCode(
                    s.assignmentCode(), path, "assignmentCode", "REP_INVALID_ASSIGNMENT_CODE", issues);

            if (!isBoundedDecimal(s.fte()) || s.fte().compareTo(ZERO) <= 0 || s.fte().compareTo(MAX_FTE) > 0) {
                issues.add(CepiValidationIssue.error(
                        "REP_FTE_OUT_OF_BOUNDS", path, "fte",
                        "Staff assignment FTE must be a bounded decimal > 0.00 and <= 1.00."));
            } else if (validPic) {
                String pic = s.pic().strip();
                totalFteByPic.merge(pic, s.fte(), BigDecimal::add);
                lastIndexByPic.put(pic, i);
            }

            if (s.credentialStatus() == null || s.credentialStatus().isBlank()) {
                issues.add(CepiValidationIssue.error(
                        "REP_REQUIRED_FIELD", path, "credentialStatus", "Credential status is required."));
            } else if (UNCREDENTIALED_STATUSES.contains(s.credentialStatus().strip().toUpperCase(Locale.ROOT))) {
                issues.add(CepiValidationIssue.warning(
                        "REP_UNCREDENTIALED_ASSIGNMENT", path, "credentialStatus",
                        "Staff member has an uncredentialed assignment status."));
            }

            if (validPic && validDistrict && validBuilding && validAssignment) {
                RepAssignmentKey key = new RepAssignmentKey(
                        s.pic().strip(),
                        s.operatingDistrictCode().strip(),
                        s.buildingCode().strip(),
                        s.assignmentCode().strip());
                if (!seenAssignments.add(key)) {
                    issues.add(CepiValidationIssue.error(
                            "REP_DUPLICATE_ASSIGNMENT", path, "assignmentCode",
                            "Duplicate REP assignment for the same staff member at this building."));
                }
            }
        }

        for (Map.Entry<String, BigDecimal> entry : totalFteByPic.entrySet()) {
            if (entry.getValue().compareTo(MAX_FTE) > 0) {
                issues.add(CepiValidationIssue.error(
                        "REP_TOTAL_FTE_EXCEEDS_MAX", "staff[" + lastIndexByPic.get(entry.getKey()) + "]", "fte",
                        "Total FTE across REP assignments for the same staff member exceeds 1.00."));
            }
        }

        return CepiValidationReport.of(issues);
    }

    // ---- CTEIS -----------------------------------------------------------------------------------------

    public CepiValidationReport validateCteis(CteisSubmission submission) {
        return validateCteis(submission, null);
    }

    public CepiValidationReport validateCteis(CteisSubmission submission, EemValidator eemValidator) {
        Objects.requireNonNull(submission, "submission");
        List<CepiValidationIssue> issues = new ArrayList<>();

        validateSubmissionHeader(
                submission.submittingEntityCode(),
                submission.schoolYear(),
                eemValidator,
                issues);

        if (submission.records().isEmpty()) {
            issues.add(CepiValidationIssue.warning(
                    "CTEIS_EMPTY_SUBMISSION", "submission", "records",
                    "CTEIS submission contains zero CTE course records."));
            return CepiValidationReport.of(issues);
        }

        for (int i = 0; i < submission.records().size(); i++) {
            CteisRecord r = submission.records().get(i);
            String path = "records[" + i + "]";
            if (r == null) {
                issues.add(CepiValidationIssue.error(
                        "CTEIS_NULL_RECORD", path, "record", "CTEIS record must not be null."));
                continue;
            }
            validateUic(r.uic(), path, "CTEIS_INVALID_UIC", issues);
            validatePic(r.pic(), path, "CTEIS_INVALID_PIC", issues);

            boolean validDistrict = validateFiveDigitCode(
                    r.operatingDistrictCode(), path, "operatingDistrictCode", "CTEIS_INVALID_DISTRICT_CODE", issues);
            boolean validBuilding = validateFiveDigitCode(
                    r.buildingCode(), path, "buildingCode", "CTEIS_INVALID_BUILDING_CODE", issues);
            if (eemValidator != null && validDistrict && validBuilding) {
                issues.addAll(eemValidator.validateBuilding(
                        r.operatingDistrictCode(), r.buildingCode(), null, path));
            }
            if (r.cteCipCode() == null || !CIP_PATTERN.matcher(r.cteCipCode().strip()).matches()) {
                issues.add(CepiValidationIssue.error(
                        "CTEIS_INVALID_CIP_CODE", path, "cteCipCode",
                        "CTE CIP code must match XX.XXXX or XXXXXX format."));
            }
            requireNonBlank(r.ctePsn(), path, "ctePsn", "CTEIS_REQUIRED_PSN", issues);
            requireNonBlank(r.localCourseId(), path, "localCourseId", "CTEIS_REQUIRED_FIELD", issues);
            if (!TsdlCompletionStatus.isValidCode(r.completionStatus())) {
                issues.add(CepiValidationIssue.error(
                        "CTEIS_INVALID_COMPLETION_STATUS", path, "completionStatus",
                        "CTEIS completion status must be AU, CF, CP, CS, I, TO, WE, WP, or WF."));
            }
        }

        return CepiValidationReport.of(issues);
    }

    // ---- Early Roster ----------------------------------------------------------------------------------

    public CepiValidationReport validateEarlyRoster(EarlyRosterSubmission submission) {
        return validateEarlyRoster(submission, null);
    }

    public CepiValidationReport validateEarlyRoster(EarlyRosterSubmission submission, EemValidator eemValidator) {
        Objects.requireNonNull(submission, "submission");
        List<CepiValidationIssue> issues = new ArrayList<>();

        validateSubmissionHeader(
                submission.districtCode(),
                submission.schoolYear(),
                eemValidator,
                issues);

        if (submission.students().isEmpty()) {
            issues.add(CepiValidationIssue.warning(
                    "EARLY_ROSTER_EMPTY_SUBMISSION", "submission", "students",
                    "Early Roster submission contains zero student records."));
            return CepiValidationReport.of(issues);
        }

        Set<MsdsBuildingUicKey> seenUicAtBuilding = new HashSet<>();
        String districtCode = submission.districtCode();
        boolean validDistrict = districtCode != null && FIVE_DIGITS.matcher(districtCode.strip()).matches();

        for (int i = 0; i < submission.students().size(); i++) {
            EarlyRosterStudentRecord s = submission.students().get(i);
            String path = "students[" + i + "]";
            if (s == null) {
                issues.add(CepiValidationIssue.error(
                        "EARLY_ROSTER_NULL_RECORD", path, "record", "Early Roster student record must not be null."));
                continue;
            }

            boolean validUic = validateUic(s.uic(), path, "EARLY_ROSTER_INVALID_UIC", issues);
            requireNonBlank(s.firstName(), path, "firstName", "EARLY_ROSTER_REQUIRED_FIELD", issues);
            requireNonBlank(s.lastName(), path, "lastName", "EARLY_ROSTER_REQUIRED_FIELD", issues);

            if (s.birthDate() == null) {
                issues.add(CepiValidationIssue.error(
                        "EARLY_ROSTER_REQUIRED_FIELD", path, "birthDate", "Date of birth is required."));
            }

            boolean validBuilding = validateFiveDigitCode(
                    s.buildingCode(), path, "buildingCode", "EARLY_ROSTER_INVALID_BUILDING_CODE", issues);

            String normalizedGrade = CepiGradeCodes.normalize(s.gradeLevel());
            if (!CepiGradeCodes.isValid(normalizedGrade)) {
                issues.add(CepiValidationIssue.error(
                        "EARLY_ROSTER_INVALID_GRADE", path, "gradeLevel",
                        "Invalid Michigan CEPI grade code '" + s.gradeLevel()
                                + "'. Allowed: 00-12, 14, 20, 30."));
            }

            if (eemValidator != null && validDistrict && validBuilding) {
                issues.addAll(eemValidator.validateBuilding(
                        districtCode, s.buildingCode(), normalizedGrade, path));
            }

            if (s.enrollmentDate() == null) {
                issues.add(CepiValidationIssue.error(
                        "EARLY_ROSTER_REQUIRED_FIELD", path, "enrollmentDate", "Enrollment date is required."));
            } else if (s.birthDate() != null && s.birthDate().isAfter(s.enrollmentDate())) {
                issues.add(CepiValidationIssue.error(
                        "EARLY_ROSTER_INVALID_DOB", path, "birthDate",
                        "Date of birth cannot be after enrollment date."));
            }

            if (validUic && validBuilding) {
                String dKey = validDistrict ? districtCode.strip() : "";
                MsdsBuildingUicKey key = new MsdsBuildingUicKey(s.uic().strip(), dKey, s.buildingCode().strip());
                if (!seenUicAtBuilding.add(key)) {
                    issues.add(CepiValidationIssue.error(
                            "EARLY_ROSTER_DUPLICATE_UIC", path, "uic",
                            "Duplicate student UIC in the same Early Roster building."));
                }
            }
        }

        return CepiValidationReport.of(issues);
    }

    // ---- GAD (Graduation and Dropout) ------------------------------------------------------------------

    public CepiValidationReport validateGad(GadSubmission submission) {
        return validateGad(submission, null);
    }

    public CepiValidationReport validateGad(GadSubmission submission, EemValidator eemValidator) {
        Objects.requireNonNull(submission, "submission");
        List<CepiValidationIssue> issues = new ArrayList<>();

        validateSubmissionHeader(
                submission.districtCode(),
                submission.schoolYear(),
                eemValidator,
                issues);

        if (submission.records().isEmpty()) {
            issues.add(CepiValidationIssue.warning(
                    "GAD_EMPTY_SUBMISSION", "submission", "records",
                    "GAD submission contains zero cohort records."));
            return CepiValidationReport.of(issues);
        }

        Set<String> seenUics = new HashSet<>();
        String districtCode = submission.districtCode();
        boolean validDistrict = districtCode != null && FIVE_DIGITS.matcher(districtCode.strip()).matches();

        for (int i = 0; i < submission.records().size(); i++) {
            GadCohortRecord r = submission.records().get(i);
            String path = "records[" + i + "]";
            if (r == null) {
                issues.add(CepiValidationIssue.error(
                        "GAD_NULL_RECORD", path, "record", "GAD cohort record must not be null."));
                continue;
            }

            boolean validUic = validateUic(r.uic(), path, "GAD_INVALID_UIC", issues);
            boolean validBuilding = validateFiveDigitCode(
                    r.buildingCode(), path, "buildingCode", "GAD_INVALID_BUILDING_CODE", issues);

            if (eemValidator != null && validDistrict && validBuilding) {
                issues.addAll(eemValidator.validateBuilding(districtCode, r.buildingCode(), null, path));
            }

            if (r.cohortYear() < 2000 || r.cohortYear() > 2100) {
                issues.add(CepiValidationIssue.error(
                        "GAD_INVALID_COHORT_YEAR", path, "cohortYear",
                        "Cohort year must be a 4-digit year between 2000 and 2100."));
            }

            boolean validExitStatus = GadExitStatusCodes.isValid(r.exitStatusCode());
            if (!validExitStatus) {
                issues.add(CepiValidationIssue.error(
                        "GAD_INVALID_EXIT_STATUS", path, "exitStatusCode",
                        "Invalid Michigan CEPI GAD exit status code '" + r.exitStatusCode() + "'."));
            }

            if (r.outcome() != null && !r.outcome().isBlank() && !GadExitStatusCodes.isValidOutcome(r.outcome())) {
                issues.add(CepiValidationIssue.error(
                        "GAD_INVALID_OUTCOME", path, "outcome",
                        "Invalid GAD cohort outcome '" + r.outcome() + "'."));
            }

            if (validExitStatus
                    && !GadExitStatusCodes.CONTINUING_SAME_DISTRICT.equals(r.exitStatusCode().strip())
                    && r.exitDate() == null) {
                issues.add(CepiValidationIssue.warning(
                        "GAD_MISSING_EXIT_DATE", path, "exitDate",
                        "Non-continuing GAD exit status should include an exit date."));
            }

            if (validUic && !seenUics.add(r.uic().strip())) {
                issues.add(CepiValidationIssue.error(
                        "GAD_DUPLICATE_UIC", path, "uic",
                        "Duplicate student UIC in GAD cohort submission."));
            }
        }

        return CepiValidationReport.of(issues);
    }

    // ---- XML Round-Trip & Validated Generation ---------------------------------------------------------

    /**
     * Performs XXE-locked XML round-trip well-formedness, CEPI structure, and 2025-2026 XSD verification.
     */
    public CepiValidationReport verifyXml(byte[] xmlBytes, CepiCollectionFamily family) {
        return CepiValidationReport.of(CepiXmlVerifier.verifyStructure(xmlBytes, family));
    }

    /**
     * Validates an MSDS submission (and EEM if provided), generates deterministic UTF-8 XML,
     * verifies the XML with the XXE-locked parser + 2025-2026 XSD, and throws {@link CepiValidationException} fail-closed on errors.
     */
    public byte[] validateAndGenerateMsds(MsdsSubmission submission, EemValidator eemValidator) {
        CepiValidationReport report = validateMsds(submission, eemValidator);
        if (!report.valid()) {
            throw new CepiValidationException(report);
        }
        byte[] bytes = msdsXmlGenerator.generateBytes(submission);
        CepiValidationReport xmlReport = verifyXml(bytes, CepiCollectionFamily.MSDS);
        if (!xmlReport.valid()) {
            throw new CepiValidationException(xmlReport);
        }
        return bytes;
    }

    /**
     * Validates a TSDL submission (and EEM if provided), generates deterministic UTF-8 XML,
     * verifies the XML with the XXE-locked parser + 2025-2026 XSD, and throws {@link CepiValidationException} fail-closed on errors.
     */
    public byte[] validateAndGenerateTsdl(TsdlSubmission submission, EemValidator eemValidator) {
        CepiValidationReport report = validateTsdl(submission, eemValidator);
        if (!report.valid()) {
            throw new CepiValidationException(report);
        }
        byte[] bytes = tsdlXmlGenerator.generateBytes(submission);
        CepiValidationReport xmlReport = verifyXml(bytes, CepiCollectionFamily.TSDL);
        if (!xmlReport.valid()) {
            throw new CepiValidationException(xmlReport);
        }
        return bytes;
    }

    /**
     * Validates a REP submission (and EEM if provided), generates deterministic UTF-8 XML,
     * verifies the XML with the XXE-locked parser, and throws {@link CepiValidationException} fail-closed on errors.
     */
    public byte[] validateAndGenerateRep(RepSubmission submission, EemValidator eemValidator) {
        CepiValidationReport report = validateRep(submission, eemValidator);
        if (!report.valid()) {
            throw new CepiValidationException(report);
        }
        byte[] bytes = repXmlGenerator.generateBytes(submission);
        CepiValidationReport xmlReport = verifyXml(bytes, CepiCollectionFamily.REP);
        if (!xmlReport.valid()) {
            throw new CepiValidationException(xmlReport);
        }
        return bytes;
    }

    /**
     * Validates a CTEIS submission (and EEM if provided), generates deterministic UTF-8 XML,
     * verifies the XML with the XXE-locked parser + SY 2026-2027 XSD, and throws {@link CepiValidationException} fail-closed on errors.
     */
    public byte[] validateAndGenerateCteis(CteisSubmission submission, EemValidator eemValidator) {
        CepiValidationReport report = validateCteis(submission, eemValidator);
        if (!report.valid()) {
            throw new CepiValidationException(report);
        }
        byte[] bytes = cteisExporter.generateXmlBytes(submission);
        CepiValidationReport xmlReport = verifyXml(bytes, CepiCollectionFamily.CTEIS);
        if (!xmlReport.valid()) {
            throw new CepiValidationException(xmlReport);
        }
        return bytes;
    }

    /**
     * Validates an Early Roster submission (and EEM if provided), generates deterministic UTF-8 XML,
     * verifies the XML with the XXE-locked parser + SY 2026-2027 XSD, and throws {@link CepiValidationException} fail-closed on errors.
     */
    public byte[] validateAndGenerateEarlyRoster(EarlyRosterSubmission submission, EemValidator eemValidator) {
        CepiValidationReport report = validateEarlyRoster(submission, eemValidator);
        if (!report.valid()) {
            throw new CepiValidationException(report);
        }
        byte[] bytes = EarlyRosterXmlGenerator.generateBytes(submission);
        CepiValidationReport xmlReport = verifyXml(bytes, CepiCollectionFamily.EARLY_ROSTER);
        if (!xmlReport.valid()) {
            throw new CepiValidationException(xmlReport);
        }
        return bytes;
    }

    /**
     * Validates a GAD submission (and EEM if provided), generates deterministic UTF-8 XML,
     * verifies the XML with the XXE-locked parser + SY 2026-2027 XSD, and throws {@link CepiValidationException} fail-closed on errors.
     */
    public byte[] validateAndGenerateGad(GadSubmission submission, EemValidator eemValidator) {
        CepiValidationReport report = validateGad(submission, eemValidator);
        if (!report.valid()) {
            throw new CepiValidationException(report);
        }
        byte[] bytes = GadXmlGenerator.generateBytes(submission);
        CepiValidationReport xmlReport = verifyXml(bytes, CepiCollectionFamily.GAD);
        if (!xmlReport.valid()) {
            throw new CepiValidationException(xmlReport);
        }
        return bytes;
    }

    // ---- Shared Field Checks ---------------------------------------------------------------------------

    private void validateSubmissionHeader(
            String submittingEntityCode,
            String schoolYear,
            EemValidator eemValidator,
            List<CepiValidationIssue> issues) {
        boolean validSubmittingCode = validateFiveDigitCode(
                submittingEntityCode, "submission", "submittingEntityCode", "CEPI_INVALID_SUBMITTING_ENTITY", issues);
        requireNonBlank(schoolYear, "submission", "schoolYear", "CEPI_REQUIRED_FIELD", issues);
        if (eemValidator != null && validSubmittingCode) {
            issues.addAll(eemValidator.validateDistrict(submittingEntityCode, "submission", "submittingEntityCode"));
        }
    }

    private boolean validateUic(String uic, String path, String errorCode, List<CepiValidationIssue> issues) {
        if (uic == null || uic.isBlank()) {
            issues.add(CepiValidationIssue.error(
                    errorCode, path, "uic", "10-digit Michigan UIC is required."));
            return false;
        }
        var violations = uicValidator.validate(Map.of("uic", uic));
        if (!violations.isEmpty()) {
            issues.add(CepiValidationIssue.error(
                    errorCode, path, "uic", "Michigan UIC must be exactly 10 numeric digits."));
            return false;
        }
        return true;
    }

    private static boolean validatePic(String pic, String path, String errorCode, List<CepiValidationIssue> issues) {
        if (pic == null || !PIC_PATTERN.matcher(pic.strip()).matches()) {
            issues.add(CepiValidationIssue.error(
                    errorCode, path, "pic",
                    "Michigan PIC must be 6 to 10 numeric digits."));
            return false;
        }
        return true;
    }

    private static boolean validateFiveDigitCode(
            String value,
            String path,
            String field,
            String errorCode,
            List<CepiValidationIssue> issues) {
        if (value == null || !FIVE_DIGITS.matcher(value.strip()).matches()) {
            issues.add(CepiValidationIssue.error(
                    errorCode, path, field,
                    field + " must be exactly 5 digits."));
            return false;
        }
        return true;
    }

    private static boolean isBoundedDecimal(BigDecimal value) {
        return value != null
                && value.precision() <= MAX_DECIMAL_PRECISION
                && Math.abs(value.scale()) <= MAX_DECIMAL_SCALE;
    }

    private static void requireNonBlank(
            String value,
            String path,
            String field,
            String errorCode,
            List<CepiValidationIssue> issues) {
        if (value == null || value.isBlank()) {
            issues.add(CepiValidationIssue.error(
                    errorCode, path, field, field + " is required and must not be blank."));
        }
    }

    private static void validateAttendance(MsdsStudentRecord s, String path, List<CepiValidationIssue> issues) {
        boolean attendedValid = s.daysAttended() == null
                || (isBoundedDecimal(s.daysAttended())
                        && s.daysAttended().compareTo(ZERO) >= 0
                        && s.daysAttended().compareTo(MAX_ATTENDANCE_DAYS) <= 0);
        if (!attendedValid) {
            issues.add(CepiValidationIssue.error(
                    "MSDS_INVALID_ATTENDANCE", path, "daysAttended",
                    "Days attended must be between 0.00 and 366.00."));
        }
        boolean possibleValid = s.daysPossible() == null
                || (isBoundedDecimal(s.daysPossible())
                        && s.daysPossible().compareTo(ZERO) >= 0
                        && s.daysPossible().compareTo(MAX_ATTENDANCE_DAYS) <= 0);
        if (!possibleValid) {
            issues.add(CepiValidationIssue.error(
                    "MSDS_INVALID_ATTENDANCE", path, "daysPossible",
                    "Days possible must be between 0.00 and 366.00."));
        }
        if (attendedValid && possibleValid && s.daysAttended() != null && s.daysPossible() != null
                && s.daysAttended().compareTo(s.daysPossible()) > 0) {
            issues.add(CepiValidationIssue.error(
                    "MSDS_INVALID_ATTENDANCE", path, "daysAttended",
                    "Days attended cannot exceed days possible."));
        }
        if (s.attendancePercent() != null
                && (!isBoundedDecimal(s.attendancePercent())
                        || s.attendancePercent().compareTo(ZERO) < 0
                        || s.attendancePercent().compareTo(MAX_PERCENT) > 0)) {
            issues.add(CepiValidationIssue.error(
                    "MSDS_INVALID_ATTENDANCE", path, "attendancePercent",
                    "Attendance percent must be between 0.00 and 100.00."));
        }
    }

    private record MsdsBuildingUicKey(String uic, String operatingDistrictCode, String buildingCode) {}

    private record TsdlRecordKey(
            String uic,
            String buildingCode,
            String localCourseId,
            String scedCourseCode,
            String termCode) {}

    private record RepAssignmentKey(
            String pic,
            String operatingDistrictCode,
            String buildingCode,
            String assignmentCode) {}
}
