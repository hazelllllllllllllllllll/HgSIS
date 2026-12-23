package org.hydrogen.cepi.mi.rep;

import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import org.hydrogen.cepi.mi.xml.CepiXmlWriter;

/**
 * Deterministic UTF-8 XML generator for Michigan CEPI Registry of Educational Personnel
 * ({@code <REPCollection>}).
 */
public final class RepXmlGenerator {

    public static final String XSI_NAMESPACE = "http://www.w3.org/2001/XMLSchema-instance";
    public static final String SCHEMA_VERSION_MAJOR = "2025";
    public static final String SCHEMA_VERSION_MINOR = "2026";
    public static final String SY_2026_2027_MAJOR = "2026";
    public static final String SY_2026_2027_MINOR = "2027";
    public static final String SUBMITTING_SYSTEM_NAME = "HydrogenSIS";
    public static final String SUBMITTING_SYSTEM_VERSION = "1.0";

    public String generateXml(RepSubmission submission) {
        return generateXml(submission, SCHEMA_VERSION_MAJOR, SCHEMA_VERSION_MINOR);
    }

    public String generateXml(RepSubmission submission, String schemaVersionMajor, String schemaVersionMinor) {
        Objects.requireNonNull(submission, "submission");
        String major = Objects.requireNonNull(schemaVersionMajor, "schemaVersionMajor");
        String minor = Objects.requireNonNull(schemaVersionMinor, "schemaVersionMinor");
        CepiXmlWriter xml = new CepiXmlWriter();

        xml.openTag(
                "REPCollection",
                "xmlns:xsi", XSI_NAMESPACE,
                "SchemaVersionMajor", major,
                "SchemaVersionMinor", minor,
                "SubmittingSystemName", SUBMITTING_SYSTEM_NAME,
                "SubmittingSystemVersion", SUBMITTING_SYSTEM_VERSION,
                "CollectionPeriod", submission.collectionPeriod(),
                "SchoolYear", submission.schoolYear(),
                "SubmissionDate", submission.submissionDate() == null
                        ? null
                        : DateTimeFormatter.ISO_LOCAL_DATE.format(submission.submissionDate()));

        xml.openTag("SubmittingEntity");
        xml.element("SubmittingEntityCode", submission.submittingEntityCode());
        xml.closeTag("SubmittingEntity");

        for (RepStaffRecord staff : submission.staff()) {
            writeStaffRecord(xml, staff);
        }

        xml.closeTag("REPCollection");
        return xml.toXml();
    }

    public byte[] generateBytes(RepSubmission submission) {
        return generateXml(submission).getBytes(StandardCharsets.UTF_8);
    }

    public byte[] generateBytes(RepSubmission submission, String schemaVersionMajor, String schemaVersionMinor) {
        return generateXml(submission, schemaVersionMajor, schemaVersionMinor).getBytes(StandardCharsets.UTF_8);
    }

    private static void writeStaffRecord(CepiXmlWriter xml, RepStaffRecord s) {
        xml.openTag("PersonnelRecord");
        xml.element("PIC", s.pic());

        xml.openTag("PersonalCore");
        xml.element("LastName", s.legalLastName());
        xml.element("FirstName", s.legalFirstName());
        xml.optionalElement("MiddleName", s.legalMiddleName());
        xml.optionalElement("Suffix", s.legalNameSuffix());
        xml.dateElement("DateOfBirth", s.dateOfBirth());
        xml.closeTag("PersonalCore");

        xml.openTag("Assignment");
        xml.element("OperatingDistrictNumber", s.operatingDistrictCode());
        xml.element("SchoolFacilityNumber", s.buildingCode());
        xml.element("AssignmentCode", s.assignmentCode());
        xml.optionalElement("FieldCode", s.fieldCode());
        xml.optionalElement("GradeSpan", s.gradeSpan());
        xml.decimalElement("FTE", s.fte(), 2);
        xml.optionalElement("EffectivenessRating", s.effectivenessRating());
        xml.optionalElement("FundingSourceCode", s.fundingSourceCode());
        xml.closeTag("Assignment");

        xml.openTag("Credential");
        xml.element("CertificationStatus", s.credentialStatus());
        xml.optionalElement("CertificateNumber", s.certificateNumber());
        xml.closeTag("Credential");

        xml.closeTag("PersonnelRecord");
    }
}
