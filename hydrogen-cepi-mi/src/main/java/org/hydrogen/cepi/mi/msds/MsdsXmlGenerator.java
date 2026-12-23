package org.hydrogen.cepi.mi.msds;

import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import org.hydrogen.cepi.mi.xml.CepiXmlWriter;

/**
 * Deterministic UTF-8 XML generator for official 2025-2026 Michigan CEPI MSDS submissions:
 * {@code <FallGeneralCollectionGroup>}, {@code <SpringGeneralCollectionGroup>},
 * {@code <EOYGeneralCollectionGroup>}, {@code <StudentRecordMaintenanceGroup>}, and
 * {@code <EarlyChildhoodGroup>}.
 */
public final class MsdsXmlGenerator {

    public static final String XSI_NAMESPACE = "http://www.w3.org/2001/XMLSchema-instance";
    public static final String SCHEMA_VERSION_MAJOR = "2025";
    public static final String SCHEMA_VERSION_MINOR = "2026";
    public static final String SY_2026_2027_MAJOR = "2026";
    public static final String SY_2026_2027_MINOR = "2027";
    public static final String SUBMITTING_SYSTEM_NAME = "HydrogenSIS";
    public static final String SUBMITTING_SYSTEM_VERSION = "1.0";

    public String generateXml(MsdsSubmission submission) {
        return generateXml(submission, SCHEMA_VERSION_MAJOR, SCHEMA_VERSION_MINOR);
    }

    public String generateXml(MsdsSubmission submission, String schemaVersionMajor, String schemaVersionMinor) {
        Objects.requireNonNull(submission, "submission");
        String major = Objects.requireNonNull(schemaVersionMajor, "schemaVersionMajor");
        String minor = Objects.requireNonNull(schemaVersionMinor, "schemaVersionMinor");
        MsdsCollectionType effectiveType = submission.effectiveCollectionType();
        String root = effectiveType.rootElementName();
        String recordTag = effectiveType.recordElementName();
        CepiXmlWriter xml = new CepiXmlWriter();

        xml.openTag(
                root,
                "xmlns:xsi", XSI_NAMESPACE,
                "SchemaVersionMajor", major,
                "SchemaVersionMinor", minor,
                "CollectionId", effectiveType.collectionId(),
                "SubmittingSystemName", SUBMITTING_SYSTEM_NAME,
                "SubmittingSystemVersion", SUBMITTING_SYSTEM_VERSION,
                "SchoolYear", submission.schoolYear(),
                "SubmissionDate", submission.submissionDate() == null
                        ? null
                        : DateTimeFormatter.ISO_LOCAL_DATE.format(submission.submissionDate()));

        xml.openTag("SubmittingEntity");
        xml.element("SubmittingEntityTypeCode", submission.submittingEntityTypeCode());
        xml.element("SubmittingEntityCode", submission.submittingEntityCode());
        xml.closeTag("SubmittingEntity");

        for (MsdsStudentRecord student : submission.students()) {
            writeStudentRecord(xml, recordTag, student);
        }

        xml.closeTag(root);
        return xml.toXml();
    }

    public byte[] generateBytes(MsdsSubmission submission) {
        return generateXml(submission).getBytes(StandardCharsets.UTF_8);
    }

    public byte[] generateBytes(MsdsSubmission submission, String schemaVersionMajor, String schemaVersionMinor) {
        return generateXml(submission, schemaVersionMajor, schemaVersionMinor).getBytes(StandardCharsets.UTF_8);
    }

    private static void writeStudentRecord(CepiXmlWriter xml, String recordTag, MsdsStudentRecord s) {
        xml.openTag(recordTag);

        xml.openTag("PersonalCore");
        xml.element("UIC", s.uic());
        xml.optionalElement("LocalStudentId", s.localStudentId());
        xml.element("LastName", s.legalLastName());
        xml.element("FirstName", s.legalFirstName());
        xml.optionalElement("MiddleName", s.legalMiddleName());
        xml.optionalElement("Suffix", s.legalNameSuffix());
        xml.dateElement("DateOfBirth", s.dateOfBirth());
        xml.element("Gender", s.gender());
        xml.closeTag("PersonalCore");

        xml.openTag("PersonalDemographics");
        xml.element("EthnicCode", s.ethnicCode());
        xml.booleanElement("HispanicOrLatino", s.hispanicOrLatino());
        xml.closeTag("PersonalDemographics");

        xml.openTag("Contacts");
        xml.optionalElement("ContactName", s.contactName());
        xml.optionalElement("AddressStreet", s.addressStreet());
        xml.optionalElement("AddressCity", s.addressCity());
        xml.optionalElement("AddressState", s.addressState());
        xml.optionalElement("AddressZip", s.addressZip());
        xml.optionalElement("PrimaryPhone", s.primaryPhone());
        xml.optionalElement("ContactEmail", s.contactEmail());
        xml.closeTag("Contacts");

        xml.openTag("SchoolDemographics");
        xml.element("OperatingDistrictNumber", s.operatingDistrictCode());
        xml.element("SchoolFacilityNumber", s.buildingCode());
        xml.element("GradeOrSetting", s.gradeCode());
        xml.closeTag("SchoolDemographics");

        xml.openTag("Enrollment");
        xml.dateElement("EnrollmentDate", s.entryDate());
        xml.element("EntryCode", s.entryCode());
        xml.dateElement("ExitDate", s.exitDate());
        xml.optionalElement("ExitStatus", s.exitCode());
        String residency = (s.residencyCode() == null || s.residencyCode().isBlank())
                ? MsdsStudentRecord.DEFAULT_RESIDENT_CODE
                : s.residencyCode();
        String residentLea = (s.residentLeaNumber() == null || s.residentLeaNumber().isBlank())
                ? s.operatingDistrictCode()
                : s.residentLeaNumber();
        xml.element("StudentResidency", residency);
        xml.element("ResidentLEANumber", residentLea);
        xml.closeTag("Enrollment");

        xml.openTag("Membership");
        xml.decimalElement("GeneralEducationFTE", s.fte(), 2);
        xml.booleanElement("NonpublicSharedTime", s.nonpublicSharedTime());
        xml.closeTag("Membership");

        if (s.daysAttended() != null || s.daysPossible() != null || s.attendancePercent() != null) {
            xml.openTag("Attendance");
            xml.decimalElement("DaysAttended", s.daysAttended(), 2);
            xml.decimalElement("DaysPossible", s.daysPossible(), 2);
            xml.decimalElement("AttendancePercent", s.attendancePercent(), 2);
            xml.closeTag("Attendance");
        }

        if (s.freeReducedLunchCode() != null && !s.freeReducedLunchCode().isBlank()) {
            xml.openTag("SNE");
            xml.element("EligibilityCode", s.freeReducedLunchCode());
            xml.closeTag("SNE");
        }

        if (s.englishLearner()
                || s.elExitDate() != null
                || s.flepMonitoringYear() != null
                || (s.elInstructionalProgram() != null && !s.elInstructionalProgram().isBlank())) {
            xml.openTag("LEP");
            xml.booleanElement("EnglishLearner", s.englishLearner());
            xml.optionalElement("PrimaryLanguage", s.primaryLanguageCode());
            xml.optionalElement("HomeLanguage", s.homeLanguageCode());
            xml.dateElement("LEPEntryDate", s.elEntryDate());
            xml.dateElement("LEPExitDate", s.elExitDate());
            if (s.flepMonitoringYear() != null) {
                xml.element("FLEPMonitoringYear", s.flepMonitoringYear().toString());
            }
            xml.optionalElement("LEPInstructionalProgram", s.elInstructionalProgram());
            xml.closeTag("LEP");
        }

        if (s.homeless()
                || (s.homelessResidenceCode() != null && !s.homelessResidenceCode().isBlank())) {
            xml.openTag("HomelessDemographics");
            xml.booleanElement("Homeless", s.homeless());
            xml.optionalElement("PrimaryNighttimeResidence", s.homelessResidenceCode());
            xml.booleanElement("UnaccompaniedYouth", s.unaccompaniedYouth());
            xml.closeTag("HomelessDemographics");
        }

        if (s.specialEdEligible()
                || (s.primaryDisabilityCode() != null && !s.primaryDisabilityCode().isBlank())
                || (s.specialEdProgramCode() != null && !s.specialEdProgramCode().isBlank())
                || (s.specialEdSettingCode() != null && !s.specialEdSettingCode().isBlank())
                || s.specialEdExitDate() != null) {
            xml.openTag("SpecialEducation");
            xml.booleanElement("Eligible", s.specialEdEligible());
            xml.optionalElement("PrimaryDisability", s.primaryDisabilityCode());
            xml.optionalElement("ProgramServiceCode", s.specialEdProgramCode());
            xml.optionalElement("EducationalSetting", s.specialEdSettingCode());
            xml.dateElement("SpecialEdExitDate", s.specialEdExitDate());
            xml.optionalElement("SpecialEdExitReason", s.specialEdExitReason());
            xml.closeTag("SpecialEducation");
        }

        if (s.disciplineIncidents() != null && !s.disciplineIncidents().isEmpty()) {
            xml.openTag("Discipline");
            for (MsdsDisciplineIncident inc : s.disciplineIncidents()) {
                xml.openTag("DisciplineIncident");
                xml.dateElement("IncidentDate", inc.incidentDate());
                xml.element("BehaviorCode", inc.behaviorCode());
                xml.optionalElement("ConsequenceType", inc.consequenceType());
                xml.decimalElement("RemovalDays", inc.removalDays(), 2);
                xml.booleanElement("SeclusionUsed", inc.seclusionUsed());
                xml.booleanElement("RestraintUsed", inc.restraintUsed());
                xml.closeTag("DisciplineIncident");
            }
            xml.closeTag("Discipline");
        }

        if (s.earlyReadingDeficiency()) {
            xml.openTag("EarlyReadingDeficiency");
            xml.booleanElement("IRIPStatus", true);
            xml.dateElement("IRIPIdentifiedDate", s.iripIdentifiedDate());
            xml.optionalElement("IRIPFocusArea", s.iripFocusArea());
            xml.booleanElement("ReadAtHomeProvided", s.iripReadAtHomeProvided());
            xml.closeTag("EarlyReadingDeficiency");
        }

        if (s.personalCurriculumActive()) {
            xml.openTag("PersonalCurriculum");
            xml.booleanElement("PersonalCurriculumActive", true);
            xml.optionalElement("ModificationBasis", s.personalCurriculumBasis());
            xml.dateElement("ApprovedDate", s.personalCurriculumApprovedDate());
            xml.closeTag("PersonalCurriculum");
        }

        if (s.section25PriorDistrictCode() != null && !s.section25PriorDistrictCode().isBlank()
                && s.section25EnrollmentDate() != null
                && s.section25ClaimedFte() != null) {
            xml.openTag("Section25");
            xml.element("PriorDistrictNumber", s.section25PriorDistrictCode());
            xml.dateElement("FirstDayInAttendance",
                    s.section25FirstDayAttendance() != null ? s.section25FirstDayAttendance() : s.section25EnrollmentDate());
            xml.dateElement("Section25EnrollmentDate", s.section25EnrollmentDate());
            xml.decimalElement("Section25ClaimedFTE", s.section25ClaimedFte(), 2);
            xml.booleanElement("SubmittedWithin30Days", s.section25SubmittedWithin30Days());
            xml.closeTag("Section25");
        }

        xml.closeTag(recordTag);
    }
}
