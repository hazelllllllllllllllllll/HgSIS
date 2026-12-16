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
 * XXE-locked XML 1.0 parser and strict 2025-2026 XSD schema verifier for Michigan CEPI XML payloads.
 *
 * <p>Disables DOCTYPE declarations ({@code disallow-doctype-decl=true}), external entities, external DTDs,
 * external schemas ({@code ACCESS_EXTERNAL_DTD=""}, {@code ACCESS_EXTERNAL_SCHEMA=""}), and XInclude.
 * Validates MSDS and TSDL payloads against the bundled 2025-2026 CEPI XSD schemas.
 */
public final class CepiXmlVerifier {

    private static final String MSDS_XSD_RESOURCE = "/cepi/xsd/msds-2025-2026.xsd";
    private static final String TSDL_XSD_RESOURCE = "/cepi/xsd/tsdl-2025-2026.xsd";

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

    private static final Schema MSDS_SCHEMA = loadSchema(MSDS_XSD_RESOURCE);
    private static final Schema TSDL_SCHEMA = loadSchema(TSDL_XSD_RESOURCE);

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
     * Validates an XML payload strictly against the bundled 2025-2026 CEPI XSD for MSDS or TSDL
     * using an XXE-safe {@link SchemaFactory} and {@link Validator}.
     */
    public static List<CepiValidationIssue> verifyAgainstXsd(byte[] xmlBytes, CepiCollectionFamily family) {
        Objects.requireNonNull(family, "family");
        List<CepiValidationIssue> issues = new ArrayList<>();
        if (xmlBytes == null || xmlBytes.length == 0) {
            issues.add(CepiValidationIssue.error(
                    "XML_EMPTY", "xml", "document", "Generated XML payload is empty."));
            return issues;
        }
        try {
            parseSecurely(xmlBytes);
        } catch (SAXException | IOException | ParserConfigurationException e) {
            issues.add(CepiValidationIssue.error(
                    "XML_MALFORMED_OR_UNSAFE", "xml", "document",
                    "XML failed XXE-locked well-formedness check: " + e.getMessage()));
            return issues;
        }
        Schema schema = switch (family) {
            case MSDS -> MSDS_SCHEMA;
            case TSDL -> TSDL_SCHEMA;
            case REP, CTEIS -> null;
        };
        if (schema != null) {
            validateAgainstXsd(xmlBytes, schema, issues);
        }
        return issues;
    }

    /**
     * Performs XXE-locked round-trip DOM parsing, verifies the 2025-2026 CEPI root element,
     * {@code <SubmittingEntity>}, and required record structure, and runs strict XSD validation
     * for MSDS and TSDL collections.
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
            case REP -> verifyRepDom(root, issues);
            case CTEIS -> verifyCteisDom(root, issues);
        }
        return issues;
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
        validateAgainstXsd(xmlBytes, MSDS_SCHEMA, issues);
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
        validateAgainstXsd(xmlBytes, TSDL_SCHEMA, issues);
    }

    private static void verifyRepDom(Element root, List<CepiValidationIssue> issues) {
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
    }

    private static void verifyCteisDom(Element root, List<CepiValidationIssue> issues) {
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
                    "XML failed CEPI 2025-2026 XSD validation: " + e.getMessage()));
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
