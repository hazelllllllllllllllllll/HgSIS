package org.hydrogen.cepi.mi.msds;

import java.time.format.DateTimeFormatter;
import java.util.Objects;
import org.hydrogen.cepi.mi.xml.CepiXmlWriter;

/**
 * Deterministic UTF-8 XML generator for Michigan CEPI MSDS ({@code <GeneralCollection>} and
 * {@code <StudentRecordMaintenance>}) submissions.
 */
public final class MsdsXmlGenerator {

    public String generateXml(MsdsSubmission submission) {
        Objects.requireNonNull(submission, "submission");
        String root = submission.collectionType().rootElementName();
        CepiXmlWriter xml = new CepiXmlWriter();

        xml.openTag(
                root,
                "SchemaVersion", submission.schoolYear(),
                "CollectionType", submission.collectionType().name(),
                "CollectionPeriod", submission.collectionPeriod(),
                "SchoolYear", submission.schoolYear(),
                "SubmissionDate", submission.submissionDate() == null
                        ? null
                        : DateTimeFormatter.ISO_LOCAL_DATE.format(submission.submissionDate()));

        xml.openTag("SubmittingEntity");
        xml.element("SubmittingEntityTypeCode", submission.submittingEntityTypeCode());
        xml.element("SubmittingEntityCode", submission.submittingEntityCode());
        xml.closeTag("SubmittingEntity");

        for (MsdsStudentRecord student : submission.students()) {
            writeStudentRecord(xml, student);
        }

        xml.closeTag(root);
        return xml.toXml();
    }

    public byte[] generateBytes(MsdsSubmission submission) {
        return generateXml(submission).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static void writeStudentRecord(CepiXmlWriter xml, MsdsStudentRecord s) {
        xml.openTag("StudentRecord");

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
        xml.element("ResidencyCode", s.residencyCode());
        xml.closeTag("Enrollment");

        xml.openTag("Membership");
        xml.decimalElement("FTE", s.fte(), 2);
        xml.booleanElement("NonpublicSharedTime", s.nonpublicSharedTime());
        xml.closeTag("Membership");

        if (s.daysAttended() != null || s.daysPossible() != null || s.attendancePercent() != null) {
            xml.openTag("Attendance");
            xml.decimalElement("DaysAttended", s.daysAttended(), 2);
            xml.decimalElement("DaysPossible", s.daysPossible(), 2);
            xml.decimalElement("AttendancePercent", s.attendancePercent(), 2);
            xml.closeTag("Attendance");
        }

        if (s.specialEdEligible()
                || (s.primaryDisabilityCode() != null && !s.primaryDisabilityCode().isBlank())
                || (s.specialEdProgramCode() != null && !s.specialEdProgramCode().isBlank())) {
            xml.openTag("SpecialEducation");
            xml.booleanElement("Eligible", s.specialEdEligible());
            xml.optionalElement("PrimaryDisability", s.primaryDisabilityCode());
            xml.optionalElement("ProgramServiceCode", s.specialEdProgramCode());
            xml.closeTag("SpecialEducation");
        }

        xml.openTag("ProgramIndicators");
        xml.booleanElement("EnglishLearner", s.englishLearner());
        xml.optionalElement("FreeReducedLunch", s.freeReducedLunchCode());
        xml.booleanElement("Homeless", s.homeless());
        xml.optionalElement("HomelessResidenceCode", s.homelessResidenceCode());
        xml.closeTag("ProgramIndicators");

        xml.closeTag("StudentRecord");
    }
}
