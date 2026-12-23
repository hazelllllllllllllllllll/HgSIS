package org.hydrogen.cepi.mi.uic;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Objects;
import org.hydrogen.cepi.mi.xml.CepiXmlWriter;

/**
 * Deterministic UTF-8 XML 1.0 generator for Michigan CEPI SY 2026-2027 Request-for-UIC batches
 * ({@code <RequestForUICGroup SchemaVersionMajor="2026" SchemaVersionMinor="2027">}),
 * strictly conforming to {@code /cepi/xsd/request-for-uic-2026-2027.xsd}.
 *
 * <p>Every text and attribute value is filtered and entity-escaped through {@link CepiXmlWriter}.
 */
public final class RequestForUicXmlGenerator {

    public static final String XSI_NAMESPACE = "http://www.w3.org/2001/XMLSchema-instance";
    public static final String SCHEMA_VERSION_MAJOR = "2026";
    public static final String SCHEMA_VERSION_MINOR = "2027";
    public static final String SUBMITTING_SYSTEM_NAME = "HydrogenSIS";
    public static final String SUBMITTING_SYSTEM_VERSION = "1.0";
    public static final String ROOT_ELEMENT = "RequestForUICGroup";

    public String generateXml(UicRequestBatch batch) {
        Objects.requireNonNull(batch, "batch");
        CepiXmlWriter xml = new CepiXmlWriter();

        xml.openTag(
                ROOT_ELEMENT,
                "xmlns:xsi", XSI_NAMESPACE,
                "SchemaVersionMajor", SCHEMA_VERSION_MAJOR,
                "SchemaVersionMinor", SCHEMA_VERSION_MINOR,
                "SubmittingSystemName", SUBMITTING_SYSTEM_NAME,
                "SubmittingSystemVersion", SUBMITTING_SYSTEM_VERSION,
                "BatchKey", batch.batchKey(),
                "SchoolYear", batch.schoolYear(),
                "SubmissionDate", batch.submissionDate() == null
                        ? null
                        : DateTimeFormatter.ISO_LOCAL_DATE.format(batch.submissionDate()));

        xml.openTag("SubmittingEntity");
        xml.element("SubmittingEntityCode", batch.submittingEntityCode());
        xml.closeTag("SubmittingEntity");

        for (UicRequestRecord student : batch.requests()) {
            writeStudentRequest(xml, student);
        }

        xml.closeTag(ROOT_ELEMENT);
        return xml.toXml();
    }

    public byte[] generateBytes(UicRequestBatch batch) {
        return generateXml(batch).getBytes(StandardCharsets.UTF_8);
    }

    public static String sha256Hex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable in JVM.", e);
        }
    }

    private static void writeStudentRequest(CepiXmlWriter xml, UicRequestRecord s) {
        xml.openTag("StudentRequest");
        xml.element("LocalStudentId", s.localStudentId());
        xml.element("LastName", s.lastName());
        xml.element("FirstName", s.firstName());
        xml.optionalElement("MiddleName", s.middleName());
        xml.dateElement("BirthDate", s.birthDate());
        xml.element("Gender", s.gender());
        xml.element("BuildingCode", s.buildingCode());
        xml.closeTag("StudentRequest");
    }
}
