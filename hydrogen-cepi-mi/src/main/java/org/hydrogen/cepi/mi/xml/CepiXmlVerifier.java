package org.hydrogen.cepi.mi.xml;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.hydrogen.cepi.mi.CepiCollectionFamily;
import org.hydrogen.cepi.mi.validation.CepiValidationIssue;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * XXE-locked XML 1.0 parser and structural schema verifier for Michigan CEPI XML payloads.
 *
 * <p>Disables DOCTYPE declarations ({@code disallow-doctype-decl=true}), external entities, external DTDs,
 * external schemas ({@code ACCESS_EXTERNAL_DTD=""}, {@code ACCESS_EXTERNAL_SCHEMA=""}), and XInclude.
 */
public final class CepiXmlVerifier {

    private static final Set<String> MSDS_ROOTS = Set.of("GeneralCollection", "StudentRecordMaintenance");
    private static final String TSDL_ROOT = "TSDLCollection";
    private static final String REP_ROOT = "REPCollection";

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
     * Performs XXE-locked round-trip DOM parsing and verifies the CEPI root element,
     * {@code <SubmittingEntity>}, and required record structure for the given collection family.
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
            case MSDS -> verifyMsdsDom(root, issues);
            case TSDL -> verifyTsdlDom(root, issues);
            case REP -> verifyRepDom(root, issues);
        }
        return issues;
    }

    private static void verifyMsdsDom(Element root, List<CepiValidationIssue> issues) {
        if (!MSDS_ROOTS.contains(root.getTagName())) {
            issues.add(CepiValidationIssue.error(
                    "XML_INVALID_ROOT", "xml", root.getTagName(),
                    "MSDS root element must be GeneralCollection or StudentRecordMaintenance, found <"
                            + root.getTagName() + ">."));
            return;
        }
        verifySubmittingEntity(root, issues);
        List<Element> records = directChildren(root, "StudentRecord");
        for (int i = 0; i < records.size(); i++) {
            Element rec = records.get(i);
            String path = "xml.StudentRecord[" + i + "]";
            requireChild(rec, "PersonalCore", path, issues);
            requireChild(rec, "SchoolDemographics", path, issues);
            requireChild(rec, "Enrollment", path, issues);
            requireChild(rec, "Membership", path, issues);
            requireChild(rec, "ProgramIndicators", path, issues);
        }
    }

    private static void verifyTsdlDom(Element root, List<CepiValidationIssue> issues) {
        if (!TSDL_ROOT.equals(root.getTagName())) {
            issues.add(CepiValidationIssue.error(
                    "XML_INVALID_ROOT", "xml", root.getTagName(),
                    "TSDL root element must be <TSDLCollection>, found <" + root.getTagName() + ">."));
            return;
        }
        verifySubmittingEntity(root, issues);
        List<Element> records = directChildren(root, "StudentCourseRecord");
        for (int i = 0; i < records.size(); i++) {
            Element rec = records.get(i);
            String path = "xml.StudentCourseRecord[" + i + "]";
            requireChild(rec, "UIC", path, issues);
            requireChild(rec, "PIC", path, issues);
            requireChild(rec, "SCEDCourseCode", path, issues);
            requireChild(rec, "CompletionStatus", path, issues);
            requireChild(rec, "CreditsAttempted", path, issues);
            requireChild(rec, "CreditsEarned", path, issues);
        }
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

    private static final class StrictErrorHandler implements org.xml.sax.ErrorHandler {
        @Override
        public void warning(org.xml.sax.SAXParseException exception) throws SAXException {
            throw exception;
        }

        @Override
        public void error(org.xml.sax.SAXParseException exception) throws SAXException {
            throw exception;
        }

        @Override
        public void fatalError(org.xml.sax.SAXParseException exception) throws SAXException {
            throw exception;
        }
    }
}
