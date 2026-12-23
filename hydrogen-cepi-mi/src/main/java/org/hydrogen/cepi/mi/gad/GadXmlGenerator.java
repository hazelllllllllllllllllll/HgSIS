package org.hydrogen.cepi.mi.gad;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import org.hydrogen.cepi.mi.xml.CepiXmlWriter;

/**
 * Deterministic UTF-8 XML generator for SY 2026-2027 Michigan CEPI Graduation and Dropout (GAD)
 * cohort submissions ({@code <GADGroup>} / {@code <GAD>}).
 */
public final class GadXmlGenerator {

    public static final String XSI_NAMESPACE = "http://www.w3.org/2001/XMLSchema-instance";
    public static final String SCHEMA_VERSION_MAJOR = "2026";
    public static final String SCHEMA_VERSION_MINOR = "2027";
    public static final String COLLECTION_ID = "281";
    public static final String SUBMITTING_SYSTEM_NAME = "HydrogenSIS";
    public static final String SUBMITTING_SYSTEM_VERSION = "1.0";

    public static String generate(GadSubmission submission) {
        Objects.requireNonNull(submission, "submission");
        CepiXmlWriter xml = new CepiXmlWriter();

        xml.openTag(
                "GADGroup",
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

        for (GadCohortRecord record : submission.records()) {
            writeCohortRecord(xml, submission.districtCode(), record);
        }

        xml.closeTag("GADGroup");
        return xml.toXml();
    }

    public static byte[] generateBytes(GadSubmission submission) {
        return generate(submission).getBytes(StandardCharsets.UTF_8);
    }

    public String generateXml(GadSubmission submission) {
        return generate(submission);
    }

    private static void writeCohortRecord(CepiXmlWriter xml, String districtCode, GadCohortRecord r) {
        xml.openTag("GAD");
        xml.element("UIC", r.uic());
        xml.optionalElement("LocalStudentId", r.localStudentId());
        xml.element("OperatingDistrictNumber", districtCode);
        xml.element("SchoolFacilityNumber", r.buildingCode());
        xml.element("CohortYear", Integer.toString(r.cohortYear()));
        xml.element("ExitStatus", r.exitStatusCode());
        xml.dateElement("ExitDate", r.exitDate());
        String resolvedOutcome = (r.outcome() != null && !r.outcome().isBlank())
                ? r.outcome().strip().toLowerCase(Locale.ROOT)
                : GadExitStatusCodes.defaultOutcomeFor(r.exitStatusCode());
        xml.optionalElement("CohortOutcome", resolvedOutcome);
        xml.closeTag("GAD");
    }
}
