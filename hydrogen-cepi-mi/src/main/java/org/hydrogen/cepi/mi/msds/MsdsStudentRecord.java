package org.hydrogen.cepi.mi.msds;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Immutable student record for a 2025-2026 Michigan CEPI MSDS collection
 * (Fall General, Spring General, EOY General, SRM, or Early Childhood).
 */
public record MsdsStudentRecord(
        String uic,
        String localStudentId,
        String legalFirstName,
        String legalMiddleName,
        String legalLastName,
        String legalNameSuffix,
        LocalDate dateOfBirth,
        String gender,
        String operatingDistrictCode,
        String buildingCode,
        String gradeCode,
        LocalDate entryDate,
        String entryCode,
        LocalDate exitDate,
        String exitCode,
        String residencyCode,
        BigDecimal fte,
        boolean nonpublicSharedTime,
        BigDecimal daysAttended,
        BigDecimal daysPossible,
        BigDecimal attendancePercent,
        boolean specialEdEligible,
        String primaryDisabilityCode,
        String specialEdProgramCode,
        boolean englishLearner,
        String freeReducedLunchCode,
        boolean homeless,
        String homelessResidenceCode,
        // Extended 2025-2026 CEPI MSDS fields
        String residentLeaNumber,
        String ethnicCode,
        boolean hispanicOrLatino,
        String contactName,
        String addressStreet,
        String addressCity,
        String addressState,
        String addressZip,
        String primaryPhone,
        String contactEmail,
        String specialEdSettingCode,
        LocalDate specialEdExitDate,
        String specialEdExitReason,
        String primaryLanguageCode,
        String homeLanguageCode,
        LocalDate elEntryDate,
        LocalDate elExitDate,
        Integer flepMonitoringYear,
        String elInstructionalProgram,
        boolean unaccompaniedYouth,
        List<MsdsDisciplineIncident> disciplineIncidents,
        boolean earlyReadingDeficiency,
        LocalDate iripIdentifiedDate,
        String iripFocusArea,
        boolean iripReadAtHomeProvided,
        boolean personalCurriculumActive,
        String personalCurriculumBasis,
        LocalDate personalCurriculumApprovedDate,
        String section25PriorDistrictCode,
        LocalDate section25FirstDayAttendance,
        LocalDate section25EnrollmentDate,
        BigDecimal section25ClaimedFte,
        boolean section25SubmittedWithin30Days) {

    public static final String DEFAULT_RESIDENT_CODE = "14";
    public static final String DEFAULT_ETHNIC_CODE = "000000";

    public MsdsStudentRecord {
        uic = stripOrNull(uic);
        localStudentId = stripOrNull(localStudentId);
        legalFirstName = stripOrNull(legalFirstName);
        legalMiddleName = stripOrNull(legalMiddleName);
        legalLastName = stripOrNull(legalLastName);
        legalNameSuffix = stripOrNull(legalNameSuffix);
        gender = stripOrNull(gender);
        operatingDistrictCode = stripOrNull(operatingDistrictCode);
        buildingCode = stripOrNull(buildingCode);
        gradeCode = stripOrNull(gradeCode);
        entryCode = stripOrNull(entryCode);
        exitCode = stripOrNull(exitCode);
        residencyCode = stripOrNull(residencyCode);
        if (residencyCode == null || residencyCode.isBlank()) {
            residencyCode = DEFAULT_RESIDENT_CODE;
        }
        primaryDisabilityCode = stripOrNull(primaryDisabilityCode);
        specialEdProgramCode = stripOrNull(specialEdProgramCode);
        freeReducedLunchCode = stripOrNull(freeReducedLunchCode);
        homelessResidenceCode = stripOrNull(homelessResidenceCode);
        residentLeaNumber = stripOrNull(residentLeaNumber);
        if (residentLeaNumber == null || residentLeaNumber.isBlank()) {
            residentLeaNumber = operatingDistrictCode;
        }
        ethnicCode = stripOrNull(ethnicCode);
        if (ethnicCode == null || !ethnicCode.matches("[01]{6}")) {
            ethnicCode = DEFAULT_ETHNIC_CODE;
        }
        contactName = stripOrNull(contactName);
        addressStreet = stripOrNull(addressStreet);
        addressCity = stripOrNull(addressCity);
        addressState = stripOrNull(addressState);
        addressZip = stripOrNull(addressZip);
        primaryPhone = stripOrNull(primaryPhone);
        contactEmail = stripOrNull(contactEmail);
        specialEdSettingCode = stripOrNull(specialEdSettingCode);
        specialEdExitReason = stripOrNull(specialEdExitReason);
        primaryLanguageCode = stripOrNull(primaryLanguageCode);
        homeLanguageCode = stripOrNull(homeLanguageCode);
        elInstructionalProgram = stripOrNull(elInstructionalProgram);
        disciplineIncidents = disciplineIncidents == null ? List.of() : List.copyOf(disciplineIncidents);
        iripFocusArea = stripOrNull(iripFocusArea);
        personalCurriculumBasis = stripOrNull(personalCurriculumBasis);
        section25PriorDistrictCode = stripOrNull(section25PriorDistrictCode);
    }

    /**
     * Backwards-compatible 28-argument constructor preserving callers built against the initial MSDS model.
     */
    public MsdsStudentRecord(
            String uic,
            String localStudentId,
            String legalFirstName,
            String legalMiddleName,
            String legalLastName,
            String legalNameSuffix,
            LocalDate dateOfBirth,
            String gender,
            String operatingDistrictCode,
            String buildingCode,
            String gradeCode,
            LocalDate entryDate,
            String entryCode,
            LocalDate exitDate,
            String exitCode,
            String residencyCode,
            BigDecimal fte,
            boolean nonpublicSharedTime,
            BigDecimal daysAttended,
            BigDecimal daysPossible,
            BigDecimal attendancePercent,
            boolean specialEdEligible,
            String primaryDisabilityCode,
            String specialEdProgramCode,
            boolean englishLearner,
            String freeReducedLunchCode,
            boolean homeless,
            String homelessResidenceCode) {
        this(
                uic,
                localStudentId,
                legalFirstName,
                legalMiddleName,
                legalLastName,
                legalNameSuffix,
                dateOfBirth,
                gender,
                operatingDistrictCode,
                buildingCode,
                gradeCode,
                entryDate,
                entryCode,
                exitDate,
                exitCode,
                residencyCode,
                fte,
                nonpublicSharedTime,
                daysAttended,
                daysPossible,
                attendancePercent,
                specialEdEligible,
                primaryDisabilityCode,
                specialEdProgramCode,
                englishLearner,
                freeReducedLunchCode,
                homeless,
                homelessResidenceCode,
                operatingDistrictCode,
                DEFAULT_ETHNIC_CODE,
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                List.of(),
                false,
                null,
                null,
                false,
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                false);
    }

    private static String stripOrNull(String v) {
        return v == null ? null : v.strip();
    }
}
