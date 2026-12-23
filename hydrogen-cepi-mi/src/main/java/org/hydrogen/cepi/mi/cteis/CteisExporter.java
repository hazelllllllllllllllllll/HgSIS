package org.hydrogen.cepi.mi.cteis;

import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import org.hydrogen.cepi.mi.xml.CepiXmlEscaper;
import org.hydrogen.cepi.mi.xml.CepiXmlWriter;

/**
 * Deterministic UTF-8 XML and CSV exporter for Michigan MDE OCTE Career &amp; Technical Education
 * Information System (CTEIS) reporting using {@code cte_cip_code}, {@code cte_psn}, student UIC, and instructor PIC.
 */
public final class CteisExporter {

    public static final String XSI_NAMESPACE = "http://www.w3.org/2001/XMLSchema-instance";
    public static final String SCHEMA_VERSION_MAJOR = "2025";
    public static final String SCHEMA_VERSION_MINOR = "2026";
    public static final String SY_2026_2027_MAJOR = "2026";
    public static final String SY_2026_2027_MINOR = "2027";
    public static final String SUBMITTING_SYSTEM_NAME = "HydrogenSIS";
    public static final String SUBMITTING_SYSTEM_VERSION = "1.0";

    public static final String CSV_HEADER =
            "SchoolYear,OperatingDistrictCode,BuildingCode,UIC,PIC,CTECipCode,CTEPSN,CTEStatus,"
                    + "LocalCourseId,SCEDCourseCode,CompletionStatus,CreditsEarned,CourseGrade,TermCode";

    public String generateXml(CteisSubmission submission) {
        return generateXml(submission, SCHEMA_VERSION_MAJOR, SCHEMA_VERSION_MINOR);
    }

    public String generateXml(CteisSubmission submission, String schemaVersionMajor, String schemaVersionMinor) {
        Objects.requireNonNull(submission, "submission");
        String major = Objects.requireNonNull(schemaVersionMajor, "schemaVersionMajor");
        String minor = Objects.requireNonNull(schemaVersionMinor, "schemaVersionMinor");
        CepiXmlWriter xml = new CepiXmlWriter();

        xml.openTag(
                "CTEISCollection",
                "xmlns:xsi", XSI_NAMESPACE,
                "SchemaVersionMajor", major,
                "SchemaVersionMinor", minor,
                "SubmittingSystemName", SUBMITTING_SYSTEM_NAME,
                "SubmittingSystemVersion", SUBMITTING_SYSTEM_VERSION,
                "SchoolYear", submission.schoolYear(),
                "SubmissionDate", submission.submissionDate() == null
                        ? null
                        : DateTimeFormatter.ISO_LOCAL_DATE.format(submission.submissionDate()));

        xml.openTag("SubmittingEntity");
        xml.element("SubmittingEntityCode", submission.submittingEntityCode());
        xml.closeTag("SubmittingEntity");

        for (CteisRecord r : submission.records()) {
            xml.openTag("CTEISRecord");
            xml.element("UIC", r.uic());
            xml.element("PIC", r.pic());
            xml.element("OperatingDistrictNumber", r.operatingDistrictCode());
            xml.element("SchoolFacilityNumber", r.buildingCode());
            xml.element("CTECipCode", r.cteCipCode());
            xml.element("CTEPSN", r.ctePsn());
            xml.optionalElement("CTEStatus", r.cteStatus());
            xml.element("LocalCourseId", r.localCourseId());
            xml.optionalElement("LocalCourseTitle", r.localCourseTitle());
            xml.optionalElement("SCEDCourseCode", r.scedCourseCode());
            xml.element("CompletionStatus", r.completionStatus());
            xml.decimalElement("CreditsEarned", r.creditsEarned(), 2);
            xml.optionalElement("CourseGrade", r.gradeMark());
            xml.optionalElement("TermCode", r.termCode());
            xml.closeTag("CTEISRecord");
        }

        xml.closeTag("CTEISCollection");
        return xml.toXml();
    }

    public byte[] generateXmlBytes(CteisSubmission submission) {
        return generateXml(submission).getBytes(StandardCharsets.UTF_8);
    }

    public byte[] generateXmlBytes(CteisSubmission submission, String schemaVersionMajor, String schemaVersionMinor) {
        return generateXml(submission, schemaVersionMajor, schemaVersionMinor).getBytes(StandardCharsets.UTF_8);
    }

    public String generateCsv(CteisSubmission submission) {
        Objects.requireNonNull(submission, "submission");
        StringBuilder csv = new StringBuilder(1024);
        csv.append(CSV_HEADER).append("\r\n");

        for (CteisRecord r : submission.records()) {
            csv.append(csvCell(submission.schoolYear())).append(',')
                    .append(csvCell(r.operatingDistrictCode())).append(',')
                    .append(csvCell(r.buildingCode())).append(',')
                    .append(csvCell(r.uic())).append(',')
                    .append(csvCell(r.pic())).append(',')
                    .append(csvCell(r.cteCipCode())).append(',')
                    .append(csvCell(r.ctePsn())).append(',')
                    .append(csvCell(r.cteStatus())).append(',')
                    .append(csvCell(r.localCourseId())).append(',')
                    .append(csvCell(r.scedCourseCode())).append(',')
                    .append(csvCell(r.completionStatus())).append(',')
                    .append(csvCell(r.creditsEarned() == null ? "" : CepiXmlEscaper.formatDecimal(r.creditsEarned(), 2))).append(',')
                    .append(csvCell(r.gradeMark())).append(',')
                    .append(csvCell(r.termCode()))
                    .append("\r\n");
        }
        return csv.toString();
    }

    public byte[] generateCsvBytes(CteisSubmission submission) {
        return generateCsv(submission).getBytes(StandardCharsets.UTF_8);
    }

    private static String csvCell(String raw) {
        String value = raw == null ? "" : CepiXmlEscaper.stripIllegalXml10Chars(raw);
        if (!value.isEmpty()) {
            char first = value.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                value = "'" + value;
            }
        }
        boolean needsQuote = value.contains(",") || value.contains("\"")
                || value.contains("\n") || value.contains("\r");
        if (!needsQuote) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }
}
