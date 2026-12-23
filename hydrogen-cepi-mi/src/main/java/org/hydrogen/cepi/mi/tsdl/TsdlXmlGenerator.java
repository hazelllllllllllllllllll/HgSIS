package org.hydrogen.cepi.mi.tsdl;

import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import org.hydrogen.cepi.mi.xml.CepiXmlWriter;

/**
 * Deterministic UTF-8 XML generator for official 2025-2026 Michigan CEPI Teacher-Student Data Link
 * ({@code <TSDLGroup>} / {@code <TSDL>}).
 */
public final class TsdlXmlGenerator {

    public static final String XSI_NAMESPACE = "http://www.w3.org/2001/XMLSchema-instance";
    public static final String SCHEMA_VERSION_MAJOR = "2025";
    public static final String SCHEMA_VERSION_MINOR = "2026";
    public static final String SY_2026_2027_MAJOR = "2026";
    public static final String SY_2026_2027_MINOR = "2027";
    public static final String COLLECTION_ID = "271";
    public static final String SUBMITTING_SYSTEM_NAME = "HydrogenSIS";
    public static final String SUBMITTING_SYSTEM_VERSION = "1.0";

    public String generateXml(TsdlSubmission submission) {
        return generateXml(submission, SCHEMA_VERSION_MAJOR, SCHEMA_VERSION_MINOR);
    }

    public String generateXml(TsdlSubmission submission, String schemaVersionMajor, String schemaVersionMinor) {
        Objects.requireNonNull(submission, "submission");
        String major = Objects.requireNonNull(schemaVersionMajor, "schemaVersionMajor");
        String minor = Objects.requireNonNull(schemaVersionMinor, "schemaVersionMinor");
        CepiXmlWriter xml = new CepiXmlWriter();

        xml.openTag(
                "TSDLGroup",
                "xmlns:xsi", XSI_NAMESPACE,
                "SchemaVersionMajor", major,
                "SchemaVersionMinor", minor,
                "CollectionId", COLLECTION_ID,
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

        for (TsdlCourseRecord record : submission.records()) {
            writeCourseRecord(xml, record);
        }

        xml.closeTag("TSDLGroup");
        return xml.toXml();
    }

    public byte[] generateBytes(TsdlSubmission submission) {
        return generateXml(submission).getBytes(StandardCharsets.UTF_8);
    }

    public byte[] generateBytes(TsdlSubmission submission, String schemaVersionMajor, String schemaVersionMinor) {
        return generateXml(submission, schemaVersionMajor, schemaVersionMinor).getBytes(StandardCharsets.UTF_8);
    }

    private static void writeCourseRecord(CepiXmlWriter xml, TsdlCourseRecord r) {
        xml.openTag("TSDL");
        xml.element("UIC", r.uic());
        xml.element("PIC", r.pic());
        xml.element("OperatingDistrictNumber", r.operatingDistrictCode());
        xml.element("SchoolFacilityNumber", r.buildingCode());
        xml.element("SCEDCourseCode", r.scedCourseCode());
        String subjectArea = (r.subjectAreaCode() != null && !r.subjectAreaCode().isBlank())
                ? r.subjectAreaCode()
                : (r.scedCourseCode() != null && r.scedCourseCode().length() >= 2
                        ? r.scedCourseCode().substring(0, 2)
                        : null);
        xml.optionalElement("SubjectAreaCode", subjectArea);
        xml.element("LocalCourseId", r.localCourseId());
        xml.optionalElement("LocalCourseTitle", r.localCourseTitle());
        xml.element("CompletionStatus", r.completionStatus());
        xml.decimalElement("CreditsAttempted", r.creditsAttempted(), 2);
        xml.decimalElement("CreditsEarned", r.creditsEarned(), 2);
        xml.optionalElement("CourseGrade", r.gradeMark());
        xml.booleanElement("DualEnrollment", r.dualEnrollment());
        xml.booleanElement("VirtualDelivery", r.virtualDelivery());
        xml.booleanElement("CTE", r.cte());
        xml.optionalElement("CTECipCode", r.cteCipCode());
        xml.optionalElement("CTEPSN", r.ctePsn());
        xml.optionalElement("TermCode", r.termCode());
        xml.closeTag("TSDL");
    }
}
