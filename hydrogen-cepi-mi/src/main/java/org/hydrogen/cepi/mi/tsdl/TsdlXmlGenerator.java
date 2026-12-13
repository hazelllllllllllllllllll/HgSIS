package org.hydrogen.cepi.mi.tsdl;

import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import org.hydrogen.cepi.mi.xml.CepiXmlWriter;

/**
 * Deterministic UTF-8 XML generator for Michigan CEPI Teacher-Student Data Link ({@code <TSDLCollection>}).
 */
public final class TsdlXmlGenerator {

    public String generateXml(TsdlSubmission submission) {
        Objects.requireNonNull(submission, "submission");
        CepiXmlWriter xml = new CepiXmlWriter();

        xml.openTag(
                "TSDLCollection",
                "SchemaVersion", submission.schoolYear(),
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

        xml.closeTag("TSDLCollection");
        return xml.toXml();
    }

    public byte[] generateBytes(TsdlSubmission submission) {
        return generateXml(submission).getBytes(StandardCharsets.UTF_8);
    }

    private static void writeCourseRecord(CepiXmlWriter xml, TsdlCourseRecord r) {
        xml.openTag("StudentCourseRecord");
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
        xml.optionalElement("TermCode", r.termCode());
        xml.closeTag("StudentCourseRecord");
    }
}
