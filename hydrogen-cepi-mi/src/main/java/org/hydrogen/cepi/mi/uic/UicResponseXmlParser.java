package org.hydrogen.cepi.mi.uic;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * XXE-hardened DOM parser for Michigan CEPI Request-for-UIC XML responses ({@code <RequestForUICResponse>}).
 *
 * <p>Strictly disables {@code DOCTYPE} declarations, external general/parameter entities, external DTDs,
 * external schemas, and XInclude. Classifies each response record into {@link Outcome#MATCHED},
 * {@link Outcome#CONFLICT} (near-match / multiple candidate UICs), or {@link Outcome#ERROR}.
 */
public final class UicResponseXmlParser {

    private static final Pattern TEN_DIGITS = Pattern.compile("^\\d{10}$");

    public enum Outcome {
        MATCHED,
        CONFLICT,
        ERROR
    }

    public static final class UicResponseParseException extends IllegalArgumentException {
        public UicResponseParseException(String message) {
            super(message);
        }

        public UicResponseParseException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record ParsedRow(
            String localStudentId,
            Outcome outcome,
            String uic,
            List<String> candidateUics,
            String matchConfidence,
            String errorCode,
            String message) {

        public ParsedRow {
            localStudentId = trimToNull(localStudentId);
            Objects.requireNonNull(outcome, "outcome");
            uic = trimToNull(uic);
            candidateUics = candidateUics == null ? List.of() : List.copyOf(candidateUics);
            matchConfidence = trimToNull(matchConfidence);
            errorCode = trimToNull(errorCode);
            message = trimToNull(message);
        }
    }

    public record ParsedResponse(
            String submittingEntityCode,
            String batchKey,
            List<ParsedRow> rows,
            int matchedCount,
            int conflictCount,
            int errorCount) {

        public ParsedResponse {
            submittingEntityCode = trimToNull(submittingEntityCode);
            batchKey = trimToNull(batchKey);
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    public ParsedResponse parse(String responseXml) {
        if (responseXml == null || responseXml.isBlank()) {
            throw new UicResponseParseException("UIC response XML must not be null or blank.");
        }
        return parse(responseXml.getBytes(StandardCharsets.UTF_8));
    }

    public ParsedResponse parse(byte[] responseXmlBytes) {
        if (responseXmlBytes == null || responseXmlBytes.length == 0) {
            throw new UicResponseParseException("UIC response XML payload is empty.");
        }

        Document doc;
        try {
            DocumentBuilderFactory factory = newSecureDocumentBuilderFactory();
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setErrorHandler(StrictErrorHandler.INSTANCE);
            doc = builder.parse(new ByteArrayInputStream(responseXmlBytes));
        } catch (ParserConfigurationException | SAXException | IOException e) {
            throw new UicResponseParseException(
                    "UIC response XML failed XXE-locked well-formedness check: " + e.getMessage(), e);
        }

        Element root = doc.getDocumentElement();
        if (root == null) {
            throw new UicResponseParseException("UIC response XML has no root element.");
        }
        String rootTag = root.getTagName();
        if (!"RequestForUICResponse".equals(rootTag) && !"RequestForUICResponseGroup".equals(rootTag)) {
            throw new UicResponseParseException(
                    "Unexpected UIC response root element <" + rootTag
                            + ">; expected <RequestForUICResponse>.");
        }

        String submittingEntityCode = extractSubmittingEntityCode(root);
        String batchKey = trimToNull(root.getAttribute("BatchKey"));
        if (batchKey == null) {
            batchKey = firstChildText(root, "BatchKey");
        }

        List<Element> rowElements = findRowElements(root);
        List<ParsedRow> rows = new ArrayList<>(rowElements.size());
        int matched = 0;
        int conflicts = 0;
        int errors = 0;

        for (Element rowEl : rowElements) {
            ParsedRow row = parseRowElement(rowEl);
            rows.add(row);
            switch (row.outcome()) {
                case MATCHED -> matched++;
                case CONFLICT -> conflicts++;
                case ERROR -> errors++;
            }
        }

        return new ParsedResponse(submittingEntityCode, batchKey, rows, matched, conflicts, errors);
    }

    private static List<Element> findRowElements(Element root) {
        List<Element> rows = new ArrayList<>();
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (!(node instanceof Element el)) {
                continue;
            }
            String tag = el.getTagName();
            if ("StudentResponse".equals(tag)
                    || "StudentResult".equals(tag)
                    || "UICResponse".equals(tag)
                    || "ResponseRecord".equals(tag)
                    || "RequestForUICResponse".equals(tag)) {
                rows.add(el);
            }
        }
        return rows;
    }

    private static ParsedRow parseRowElement(Element rowEl) {
        String localStudentId = firstPresentChildText(rowEl, "LocalStudentId", "LocalID", "SisId");
        String rawStatus = firstPresentChildText(rowEl, "Status", "MatchStatus", "ResultStatus");
        if (rawStatus == null) {
            rawStatus = trimToNull(rowEl.getAttribute("status"));
        }
        String uic = firstPresentChildText(rowEl, "UIC", "MatchedUIC", "AssignedUIC");
        String matchConfidence = firstPresentChildText(rowEl, "MatchConfidence", "Confidence");
        String errorCode = firstPresentChildText(rowEl, "ErrorCode", "Code");
        String message = firstPresentChildText(rowEl, "Message", "ErrorMessage", "Detail");

        List<String> candidateUics = extractCandidateUics(rowEl);

        if (localStudentId == null) {
            return new ParsedRow(
                    null,
                    Outcome.ERROR,
                    null,
                    candidateUics,
                    "error",
                    errorCode != null ? errorCode : "MISSING_LOCAL_ID",
                    message != null ? message : "Response row is missing <LocalStudentId>.");
        }

        Outcome outcome = classifyOutcome(rawStatus, uic, candidateUics, errorCode);

        if (outcome == Outcome.MATCHED) {
            if (uic == null || !TEN_DIGITS.matcher(uic).matches()) {
                return new ParsedRow(
                        localStudentId,
                        Outcome.ERROR,
                        null,
                        candidateUics,
                        "error",
                        "INVALID_UIC_FORMAT",
                        "Matched response row has missing or invalid 10-digit UIC: " + (uic == null ? "<empty>" : uic));
            }
            return new ParsedRow(
                    localStudentId,
                    Outcome.MATCHED,
                    uic,
                    candidateUics,
                    matchConfidence != null ? matchConfidence : "exact",
                    null,
                    message);
        }

        if (outcome == Outcome.CONFLICT) {
            return new ParsedRow(
                    localStudentId,
                    Outcome.CONFLICT,
                    null,
                    candidateUics,
                    matchConfidence != null ? matchConfidence : "near_match",
                    errorCode != null ? errorCode : "UIC_CONFLICT",
                    message != null ? message : "Multiple or ambiguous UIC candidates returned by CEPI.");
        }

        return new ParsedRow(
                localStudentId,
                Outcome.ERROR,
                null,
                candidateUics,
                "error",
                errorCode != null ? errorCode : "CEPI_ERROR",
                message != null ? message : "CEPI rejected Request-for-UIC row.");
    }

    private static Outcome classifyOutcome(
            String rawStatus,
            String uic,
            List<String> candidateUics,
            String errorCode) {
        if (rawStatus != null) {
            String normalized = rawStatus.strip().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "matched", "match", "exact", "assigned", "created", "new_uic", "resolved" -> Outcome.MATCHED;
                case "conflict", "near_match", "multiple_match", "potential_match", "duplicate", "ambiguous" ->
                        Outcome.CONFLICT;
                case "error", "rejected", "invalid", "failed" -> Outcome.ERROR;
                default -> Outcome.ERROR;
            };
        }
        if (errorCode != null) {
            return Outcome.ERROR;
        }
        if (candidateUics.size() > 1) {
            return Outcome.CONFLICT;
        }
        if (uic != null && TEN_DIGITS.matcher(uic).matches()) {
            return Outcome.MATCHED;
        }
        return Outcome.ERROR;
    }

    private static List<String> extractCandidateUics(Element rowEl) {
        List<String> candidates = new ArrayList<>();
        Element container = firstDirectChild(rowEl, "CandidateUICs");
        if (container != null) {
            NodeList children = container.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                if (children.item(i) instanceof Element el
                        && ("UIC".equals(el.getTagName()) || "CandidateUIC".equals(el.getTagName()))) {
                    String val = trimToNull(el.getTextContent());
                    if (val != null) {
                        candidates.add(val);
                    }
                }
            }
        }
        NodeList rowChildren = rowEl.getChildNodes();
        for (int i = 0; i < rowChildren.getLength(); i++) {
            if (rowChildren.item(i) instanceof Element el && "CandidateUIC".equals(el.getTagName())) {
                String val = trimToNull(el.getTextContent());
                if (val != null && !candidates.contains(val)) {
                    candidates.add(val);
                }
            }
        }
        return candidates;
    }

    private static String extractSubmittingEntityCode(Element root) {
        Element submitting = firstDirectChild(root, "SubmittingEntity");
        if (submitting == null) {
            return null;
        }
        Element code = firstDirectChild(submitting, "SubmittingEntityCode");
        if (code != null) {
            return trimToNull(code.getTextContent());
        }
        return trimToNull(submitting.getTextContent());
    }

    private static String firstPresentChildText(Element parent, String... tagNames) {
        for (String tag : tagNames) {
            String text = firstChildText(parent, tag);
            if (text != null) {
                return text;
            }
        }
        return null;
    }

    private static String firstChildText(Element parent, String tagName) {
        Element el = firstDirectChild(parent, tagName);
        return el == null ? null : trimToNull(el.getTextContent());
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

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static DocumentBuilderFactory newSecureDocumentBuilderFactory() throws ParserConfigurationException {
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

    private enum StrictErrorHandler implements ErrorHandler {
        INSTANCE;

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
