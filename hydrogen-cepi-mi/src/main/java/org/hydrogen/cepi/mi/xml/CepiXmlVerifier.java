package org.hydrogen.cepi.mi.xml;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import javax.xml.validation.Validator;
import org.hydrogen.cepi.mi.CepiCollectionFamily;
import org.hydrogen.cepi.mi.validation.CepiValidationIssue;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * XXE-locked XML 1.0 parser and strict SY 2026-2027 (with SY 2025-2026 historical replay) XSD schema verifier
 * for all 7 Michigan CEPI XML collection families: MSDS, TSDL, REP, CTEIS, Early Roster, GAD, and Request for UIC.
 *
 * <p>Disables DOCTYPE declarations ({@code disallow-doctype-decl=true}), external entities, external DTDs,
 * external schemas ({@code ACCESS_EXTERNAL_DTD=""}, {@code ACCESS_EXTERNAL_SCHEMA=""}), and XInclude.
 * Auto-selects the SY 2025-2026 MSDS/TSDL XSD when an incoming payload explicitly declares
 * {@code SchemaVersionMajor="2025"} for historical replay compatibility.
 */
public final class CepiXmlVerifier {

    private static final String MSDS_2025_XSD_RESOURCE = "/cepi/xsd/msds-2025-2026.xsd";
    private static final String TSDL_2025_XSD_RESOURCE = "/cepi/xsd/tsdl-2025-2026.xsd";

    private static final String MSDS_2026_XSD_RESOURCE = "/cepi/xsd/msds-2026-2027.xsd";
    private static final String TSDL_2026_XSD_RESOURCE = "/cepi/xsd/tsdl-2026-2027.xsd";
    private static final String REP_2026_XSD_RESOURCE = "/cepi/xsd/rep-2026-2027.xsd";
    private static final String CTEIS_2026_XSD_RESOURCE = "/cepi/xsd/cteis-2026-2027.xsd";
    private static final String EARLY_ROSTER_2026_XSD_RESOURCE = "/cepi/xsd/early-roster-2026-2027.xsd";
    private static final String GAD_2026_XSD_RESOURCE = "/cepi/xsd/gad-2026-2027.xsd";
    private static final String REQUEST_FOR_UIC_2026_XSD_RESOURCE = "/cepi/xsd/request-for-uic-2026-2027.xsd";

    private static final Map<String, String> MSDS_ROOT_TO_RECORD = Map.of(
            "FallGeneralCollectionGroup", "FallGeneralCollection",
            "SpringGeneralCollectionGroup", "SpringGeneralCollection",
            "EOYGeneralCollectionGroup", "EOYGeneralCollection",
            "StudentRecordMaintenanceGroup", "StudentRecordMaintenance",
            "EarlyChildhoodGroup", "EarlyChildhood");

    private static final String TSDL_ROOT = "TSDLGroup";
    private static final String TSDL_RECORD = "TSDL";
    private static final String REP_ROOT = "REPCollection";
    private static final String CTEIS_ROOT = "CTEISCollection";
    private static final String EARLY_ROSTER_ROOT = "EarlyRosterGroup";
    private static final String EARLY_ROSTER_RECORD = "EarlyRoster";
    private static final String GAD_ROOT = "GADGroup";
    private static final String GAD_RECORD = "GAD";
    private static final String REQUEST_FOR_UIC_ROOT = "RequestForUICGroup";
    private static final String REQUEST_FOR_UIC_RECORD = "StudentRequest";

    private static final Schema MSDS_2025_SCHEMA = loadSchema(MSDS_2025_XSD_RESOURCE);
    private static final Schema TSDL_2025_SCHEMA = loadSchema(TSDL_2025_XSD_RESOURCE);

    private static final Schema MSDS_2026_SCHEMA = loadSchema(MSDS_2026_XSD_RESOURCE);
    private static final Schema TSDL_2026_SCHEMA = loadSchema(TSDL_2026_XSD_RESOURCE);
    private static final Schema REP_2026_SCHEMA = loadSchema(REP_2026_XSD_RESOURCE);
    private static final Schema CTEIS_2026_SCHEMA = loadSchema(CTEIS_2026_XSD_RESOURCE);
    private static final Schema EARLY_ROSTER_2026_SCHEMA = loadSchema(EARLY_ROSTER_2026_XSD_RESOURCE);
    private static final Schema GAD_2026_SCHEMA = loadSchema(GAD_2026_XSD_RESOURCE);
    private static final Schema REQUEST_FOR_UIC_2026_SCHEMA = loadSchema(REQUEST_FOR_UIC_2026_XSD_RESOURCE);

    private CepiXmlVerifier() {}

    /**
     * Creates a strictly XXE-locked {@link DocumentBuilderFactory}.
     */
    public static DocumentBuilderFactory newSecureDocumentBuilderFactory() throws ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        factory.setNamespaceAware(true);
        return factory;
    }

    /**
     * Parses UTF-8 XML bytes using the XXE-locked DOM parser.
     * Rejects malformed XML, DOCTYPE declarations, external entity definitions, and illegal XML 1.0 chars.
     */
    public static Document parseSecurely(byte[] xmlBytes) throws SAXException, IOException, ParserConfigurationException {
        Objects.requireNonNull(xmlBytes, "xmlBytes");
        DocumentBuilderFactory factory = newSecureDocumentBuilderFactory();
        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new StrictErrorHandler());
        return builder.parse(new ByteArrayInputStream(xmlBytes));
    }

    /**
     * Validates an XML payload strictly against the bundled CEPI XSD for any of the 7 collection families
     * using an XXE-safe {@link SchemaFactory} and {@link Validator}.
     *
     * <p>When {@code SchemaVersionMajor="2025"} is declared on an MSDS or TSDL root element,
     * the historical SY 2025-2026 XSD is selected automatically; otherwise the SY 2026-2027 XSD is enforced.
     */
    public static List<CepiValidationIssue> verifyAgainstXsd(byte[] xmlBytes, CepiCollectionFamily family) {
        Objects.requireNonNull(family, "family");
        List<CepiValidationIssue> issues = new ArrayList<>();
        if (xmlBytes == null || xmlBytes.length == 0) {
            issues.add(CepiValidationIssue.error(
                    "XML_EMPTY", "xml", "document", "Generated XML payload is empty."));
            return issues;
        }
        Document doc;
        try {
            doc = parseSecurely(xmlBytes);
        } catch (SAXException | IOException | ParserConfigurationException e) {
            issues.add(CepiValidationIssue.error(
                    "XML_MALFORMED_OR_UNSAFE", "xml", "document",
                    "XML failed XXE-locked well-formedness check: " + e.getMessage()));
            return issues;
        }
        Schema schema = selectSchema(doc.getDocumentElement(), family);
        validateAgainstXsd(xmlBytes, schema, issues);
        return issues;
    }

    /**
     * Performs XXE-locked round-trip DOM parsing, verifies the CEPI root element,
     * {@code <SubmittingEntity>}, and required record structure, and runs strict XSD validation
     * across all 7 CEPI collection families.
     */
    public static List<CepiValidationIssue> verifyStructure(byte[] xmlBytes, CepiCollectionFamily family) {
        Objects.requireNonNull(family, "family");
        List<CepiValidationIssue> issues = new ArrayList<>();
        if (xmlBytes == null || xmlBytes.length == 0) {
            issues.add(CepiValidationIssue.error(
                    "XML_EMPTY", "xml", "document", "Generated XML payload is empty."));
            return issues;
        }

        Document doc;
        try {
            doc = parseSecurely(xmlBytes);
        } catch (SAXException | IOException | ParserConfigurationException e) {
            issues.add(CepiValidationIssue.error(
                    "XML_MALFORMED_OR_UNSAFE", "xml", "document",
                    "XML failed XXE-locked well-formedness check: " + e.getMessage()));
            return issues;
        }

        Element root = doc.getDocumentElement();
        if (root == null) {
            issues.add(CepiValidationIssue.error(
                    "XML_MISSING_ROOT", "xml", "document", "XML document has no root element."));
            return issues;
        }

        switch (family) {
            case MSDS -> verifyMsdsDom(xmlBytes, root, issues);
            case TSDL -> verifyTsdlDom(xmlBytes, root, issues);
            case REP -> verifyRepDom(xmlBytes, root, issues);
            case CTEIS -> verifyCteisDom(xmlBytes, root, issues);
            case EARLY_ROSTER -> verifyEarlyRosterDom(xmlBytes, root, issues);
            case GAD -> verifyGadDom(xmlBytes, root, issues);
            case REQUEST_FOR_UIC -> verifyRequestForUicDom(xmlBytes, root, issues);
        }
        return issues;
    }

    private static Schema selectSchema(Element root, CepiCollectionFamily family) {
        boolean is2025 = root != null && "2025".equals(root.getAttribute("SchemaVersionMajor").strip());
        return switch (family) {
            case MSDS -> is2025 ? MSDS_2025_SCHEMA : MSDS_2026_SCHEMA;
            case TSDL -> is2025 ? TSDL_2025_SCHEMA : TSDL_2026_SCHEMA;
            case REP -> REP_2026_SCHEMA;
            case CTEIS -> CTEIS_2026_SCHEMA;
            case EARLY_ROSTER -> EARLY_ROSTER_2026_SCHEMA;
            case GAD -> GAD_2026_SCHEMA;
            case REQUEST_FOR_UIC -> REQUEST_FOR_UIC_2026_SCHEMA;
        };
    }

    private static void verifyMsdsDom(byte[] xmlBytes, Element root, List<CepiValidationIssue> issues) {
        String expectedRecordTag = MSDS_ROOT_TO_RECORD.get(root.getTagName());
        if (expectedRecordTag == null) {
            issues.add(CepiValidationIssue.error(
                    "XML_INVALID_ROOT", "xml", root.getTagName(),
                    "MSDS root element must be one of FallGeneralCollectionGroup, SpringGeneralCollectionGroup, "
                            + "EOYGeneralCollectionGroup, StudentRecordMaintenanceGroup, or EarlyChildhoodGroup, found <"
                            + root.getTagName() + ">."));
            return;
        }
        verifySubmittingEntity(root, issues);
        List<Element> records = directChildren(root, expectedRecordTag);
        for (int i = 0; i < records.size(); i++) {
            Element rec = records.get(i);
            String path = "xml." + expectedRecordTag + "[" + i + "]";
            requireChild(rec, "PersonalCore", path, issues);
            requireChild(rec, "PersonalDemographics", path, issues);
            requireChild(rec, "Contacts", path, issues);
            requireChild(rec, "SchoolDemographics", path, issues);
            requireChild(rec, "Enrollment", path, issues);
            requireChild(rec, "Membership", path, issues);
        }
        validateAgainstXsd(xmlBytes, selectSchema(root, CepiCollectionFamily.MSDS), issues);
    }

    private static void verifyTsdlDom(byte[] xmlBytes, Element root, List<CepiValidationIssue> issues) {
        if (!TSDL_ROOT.equals(root.getTagName())) {
            issues.add(CepiValidationIssue.error(
                    "XML_INVALID_ROOT", "xml", root.getTagName(),
                    "TSDL root element must be <TSDLGroup>, found <" + root.getTagName() + ">."));
            return;
        }
        verifySubmittingEntity(root, issues);
        List<Element> records = directChildren(root, TSDL_RECORD);
        for (int i = 0; i < records.size(); i++) {
            Element rec = records.get(i);
            String path = "xml.TSDL[" + i + "]";
            requireChild(rec, "UIC", path, issues);
            requireChild(rec, "PIC", path, issues);
            requireChild(rec, "SCEDCourseCode", path, issues);
            requireChild(rec, "CompletionStatus", path, issues);
            requireChild(rec, "CreditsAttempted", path, issues);
            requireChild(rec, "CreditsEarned", path, issues);
        }
        validateAgainstXsd(xmlBytes, selectSchema(root, CepiCollectionFamily.TSDL), issues);
    }

    private static void verifyRepDom(byte[] xmlBytes, Element root, List<CepiValidationIssue> issues) {
        if (!REP_ROOT.equals(root.getTagName())) {
            issues.add(CepiValidationIssue.error(
                    "XML_INVALID_ROOT", "xml", root.getTagName(),
                    "REP root element must be <REPCollection>, found <" + root.getTagName() + ">."));
            return;
        }
        verifySubmittingEntity(root, issues);
        List<Element> records = directChildren(root, "PersonnelRecord");
        for (int i = 0; i < records.size(); i++) {
            Element rec = records.get(i);
            String path = "xml.PersonnelRecord[" + i + "]";
            requireChild(rec, "PIC", path, issues);
            requireChild(rec, "PersonalCore", path, issues);
            requireChild(rec, "Assignment", path, issues);
            requireChild(rec, "Credential", path, issues);
        }
        validateAgainstXsd(xmlBytes, REP_2026_SCHEMA, issues);
    }

    private static void verifyCteisDom(byte[] xmlBytes, Element root, List<CepiValidationIssue> issues) {
        if (!CTEIS_ROOT.equals(root.getTagName())) {
            issues.add(CepiValidationIssue.error(
                    "XML_INVALID_ROOT", "xml", root.getTagName(),
                    "CTEIS root element must be <CTEISCollection>, found <" + root.getTagName() + ">."));
            return;
        }
        verifySubmittingEntity(root, issues);
        List<Element> records = directChildren(root, "CTEISRecord");
        for (int i = 0; i < records.size(); i++) {
            Element rec = records.get(i);
            String path = "xml.CTEISRecord[" + i + "]";
            requireChild(rec, "UIC", path, issues);
            requireChild(rec, "PIC", path, issues);
            requireChild(rec, "CTECipCode", path, issues);
            requireChild(rec, "CTEPSN", path, issues);
            requireChild(rec, "CompletionStatus", path, issues);
        }
        validateAgainstXsd(xmlBytes, CTEIS_2026_SCHEMA, issues);
    }

    private static void verifyEarlyRosterDom(byte[] xmlBytes, Element root, List<CepiValidationIssue> issues) {
        if (!EARLY_ROSTER_ROOT.equals(root.getTagName())) {
            issues.add(CepiValidationIssue.error(
                    "XML_INVALID_ROOT", "xml", root.getTagName(),
                    "Early Roster root element must be <EarlyRosterGroup>, found <" + root.getTagName() + ">."));
            return;
        }
        verifySubmittingEntity(root, issues);
        List<Element> records = directChildren(root, EARLY_ROSTER_RECORD);
        for (int i = 0; i < records.size(); i++) {
            Element rec = records.get(i);
            String path = "xml.EarlyRoster[" + i + "]";
            requireChild(rec, "PersonalCore", path, issues);
            requireChild(rec, "SchoolDemographics", path, issues);
            requireChild(rec, "Enrollment", path, issues);
        }
        validateAgainstXsd(xmlBytes, EARLY_ROSTER_2026_SCHEMA, issues);
    }

    private static void verifyGadDom(byte[] xmlBytes, Element root, List<CepiValidationIssue> issues) {
        if (!GAD_ROOT.equals(root.getTagName())) {
            issues.add(CepiValidationIssue.error(
                    "XML_INVALID_ROOT", "xml", root.getTagName(),
                    "GAD root element must be <GADGroup>, found <" + root.getTagName() + ">."));
            return;
        }
        verifySubmittingEntity(root, issues);
        List<Element> records = directChildren(root, GAD_RECORD);
        for (int i = 0; i < records.size(); i++) {
            Element rec = records.get(i);
            String path = "xml.GAD[" + i + "]";
            requireChild(rec, "UIC", path, issues);
            requireChild(rec, "OperatingDistrictNumber", path, issues);
            requireChild(rec, "SchoolFacilityNumber", path, issues);
            requireChild(rec, "CohortYear", path, issues);
            requireChild(rec, "ExitStatus", path, issues);
        }
        validateAgainstXsd(xmlBytes, GAD_2026_SCHEMA, issues);
    }

    private static void verifyRequestForUicDom(byte[] xmlBytes, Element root, List<CepiValidationIssue> issues) {
        if (!REQUEST_FOR_UIC_ROOT.equals(root.getTagName())) {
            issues.add(CepiValidationIssue.error(
                    "XML_INVALID_ROOT", "xml", root.getTagName(),
                    "Request-for-UIC root element must be <RequestForUICGroup>, found <" + root.getTagName() + ">."));
            return;
        }
        verifySubmittingEntity(root, issues);
        List<Element> records = directChildren(root, REQUEST_FOR_UIC_RECORD);
        for (int i = 0; i < records.size(); i++) {
            Element rec = records.get(i);
            String path = "xml.StudentRequest[" + i + "]";
            requireChild(rec, "LocalStudentId", path, issues);
            requireChild(rec, "LastName", path, issues);
            requireChild(rec, "FirstName", path, issues);
            requireChild(rec, "BirthDate", path, issues);
            requireChild(rec, "Gender", path, issues);
        }
        validateAgainstXsd(xmlBytes, REQUEST_FOR_UIC_2026_SCHEMA, issues);
    }

    private static Schema loadSchema(String resourcePath) {
        try (InputStream in = CepiXmlVerifier.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("Bundled CEPI XSD schema not found: " + resourcePath);
            }
            SchemaFactory factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            return factory.newSchema(new StreamSource(in));
        } catch (SAXException | IOException e) {
            throw new IllegalStateException("Failed to load bundled CEPI XSD schema: " + resourcePath, e);
        }
    }

    private static void validateAgainstXsd(byte[] xmlBytes, Schema schema, List<CepiValidationIssue> issues) {
        try {
            Validator validator = schema.newValidator();
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            validator.setErrorHandler(new ErrorHandler() {
                @Override
                public void warning(SAXParseException e) {
                    issues.add(CepiValidationIssue.warning(
                            "XML_XSD_WARNING", "xml", "schema",
                            "XSD warning at line " + e.getLineNumber() + ": " + e.getMessage()));
                }

                @Override
                public void error(SAXParseException e) {
                    issues.add(CepiValidationIssue.error(
                            "XML_XSD_VIOLATION", "xml", "schema",
                            "XSD violation at line " + e.getLineNumber() + ": " + e.getMessage()));
                }

                @Override
                public void fatalError(SAXParseException e) throws SAXException {
                    throw e;
                }
            });
            validator.validate(new StreamSource(new ByteArrayInputStream(xmlBytes)));
        } catch (SAXException | IOException e) {
            issues.add(CepiValidationIssue.error(
                    "XML_XSD_VIOLATION", "xml", "schema",
                    "XML failed CEPI XSD validation: " + e.getMessage()));
        }
    }

    private static void verifySubmittingEntity(Element root, List<CepiValidationIssue> issues) {
        List<Element> submitting = directChildren(root, "SubmittingEntity");
        if (submitting.size() != 1) {
            issues.add(CepiValidationIssue.error(
                    "XML_MISSING_SUBMITTING_ENTITY", "xml", "SubmittingEntity",
                    "Expected exactly 1 <SubmittingEntity> element, found " + submitting.size() + "."));
            return;
        }
        Element code = firstDirectChild(submitting.getFirst(), "SubmittingEntityCode");
        if (code == null || code.getTextContent() == null || code.getTextContent().isBlank()) {
            issues.add(CepiValidationIssue.error(
                    "XML_MISSING_SUBMITTING_ENTITY_CODE", "xml.SubmittingEntity", "SubmittingEntityCode",
                    "<SubmittingEntityCode> is required and must be non-blank."));
        }
    }

    private static void requireChild(Element parent, String tagName, String path, List<CepiValidationIssue> issues) {
        if (firstDirectChild(parent, tagName) == null) {
            issues.add(CepiValidationIssue.error(
                    "XML_MISSING_ELEMENT", path, tagName,
                    "Missing required child element <" + tagName + ">."));
        }
    }

    private static Element firstDirectChild(Element parent, String tagName) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n instanceof Element el && tagName.equals(el.getTagName())) {
                return el;
            }
        }
        return null;
    }

    private static List<Element> directChildren(Element parent, String tagName) {
        List<Element> result = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n instanceof Element el && tagName.equals(el.getTagName())) {
                result.add(el);
            }
        }
        return result;
    }

    private static final class StrictErrorHandler implements ErrorHandler {
        @Override
        public void warning(SAXParseException exception) throws SAXException {
            throw exception;
        }

        @Override
        public void error(SAXParseException exception) throws SAXException {
            throw exception;
        }

        @Override
        public void fatalError(SAXParseException exception) throws SAXException {
            throw exception;
        }
    }
}
