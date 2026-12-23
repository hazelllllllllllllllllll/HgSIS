package org.hydrogen.cepi.mi.earlyroster;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.hydrogen.cepi.mi.CepiGradeCodes;
import org.hydrogen.cepi.mi.xml.CepiXmlWriter;

/**
 * Deterministic UTF-8 XML generator for SY 2026-2027 Michigan CEPI Early Roster submissions
 * ({@code <EarlyRosterGroup>} / {@code <EarlyRoster>}).
 */
public final class EarlyRosterXmlGenerator {

    public static final String XSI_NAMESPACE = "http://www.w3.org/2001/XMLSchema-instance";
    public static final String SCHEMA_VERSION_MAJOR = "2026";
    public static final String SCHEMA_VERSION_MINOR = "2027";
    public static final String COLLECTION_ID = "261";
    public static final String SUBMITTING_SYSTEM_NAME = "HydrogenSIS";
    public static final String SUBMITTING_SYSTEM_VERSION = "1.0";

    public static String generate(EarlyRosterSubmission submission) {
        Objects.requireNonNull(submission, "submission");
        CepiXmlWriter xml = new CepiXmlWriter();

        xml.openTag(
                "EarlyRosterGroup",
                "xmlns:xsi", XSI_NAMESPACE,
                "SchemaVersionMajor", SCHEMA_VERSION_MAJOR,
                "SchemaVersionMinor", SCHEMA_VERSION_MINOR,
                "CollectionId", COLLECTION_ID,
                "SubmittingSystemName", SUBMITTING_SYSTEM_NAME,
                "SubmittingSystemVersion", SUBMITTING_SYSTEM_VERSION,
                "SchoolYear", submission.schoolYear());

        xml.openTag("SubmittingEntity");
        xml.element("SubmittingEntityTypeCode", "D");
        xml.element("SubmittingEntityCode", submission.districtCode());
        xml.closeTag("SubmittingEntity");

        for (EarlyRosterStudentRecord student : submission.students()) {
            writeStudentRecord(xml, submission.districtCode(), student);
        }

        xml.closeTag("EarlyRosterGroup");
        return xml.toXml();
    }

    public static byte[] generateBytes(EarlyRosterSubmission submission) {
        return generate(submission).getBytes(StandardCharsets.UTF_8);
    }

    public String generateXml(EarlyRosterSubmission submission) {
        return generate(submission);
    }

    private static void writeStudentRecord(CepiXmlWriter xml, String districtCode, EarlyRosterStudentRecord s) {
        xml.openTag("EarlyRoster");

        xml.openTag("PersonalCore");
        xml.element("UIC", s.uic());
        xml.optionalElement("LocalStudentId", s.localStudentId());
        xml.element("LastName", s.lastName());
        xml.element("FirstName", s.firstName());
        xml.dateElement("DateOfBirth", s.birthDate());
        xml.closeTag("PersonalCore");

        xml.openTag("SchoolDemographics");
        xml.element("OperatingDistrictNumber", districtCode);
        xml.element("SchoolFacilityNumber", s.buildingCode());
        String normalizedGrade = CepiGradeCodes.normalize(s.gradeLevel());
        xml.element("GradeOrSetting", normalizedGrade != null ? normalizedGrade : "");
        xml.closeTag("SchoolDemographics");

        xml.openTag("Enrollment");
        xml.dateElement("EnrollmentDate", s.enrollmentDate());
        xml.closeTag("Enrollment");

        xml.closeTag("EarlyRoster");
    }
}
