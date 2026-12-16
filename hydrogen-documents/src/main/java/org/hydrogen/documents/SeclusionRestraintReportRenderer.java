package org.hydrogen.documents;

import com.openhtmltopdf.extend.FSStream;
import com.openhtmltopdf.extend.FSStreamFactory;
import com.openhtmltopdf.extend.FSUriResolver;
import com.openhtmltopdf.outputdevice.helper.ExternalResourceControlPriority;
import com.openhtmltopdf.outputdevice.helper.ExternalResourceType;
import com.openhtmltopdf.pdfboxout.PdfBoxRenderer;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.apache.fontbox.ttf.CmapLookup;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * Pure-JVM, fail-closed OpenHTMLtoPDF renderer for the statutory Michigan {@code MCL 380.1307d}
 * Emergency Seclusion &amp; Restraint Parent Written Report PDF.
 *
 * <p>Enforces zero external network egress (DOCTYPE/XXE disabled, fail-closed
 * {@code ZERO_EXTERNAL_URI_RESOLVER}, pre/post {@code ExternalResourceAccessControl}, refused protocol
 * stream factory, embedded Liberation Sans Unicode font with glyph verification, and sanitized PDF metadata).
 */
public final class SeclusionRestraintReportRenderer {

    private static final String METADATA_IDENTITY = "Hydrogen SIS";
    private static final String BASE_DOCUMENT_URI = "hydrogen://seclusion-restraint-report/";
    private static final String EMBEDDED_FONT_RESOURCE = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
    private static final byte[] EMBEDDED_FONT_BYTES = loadEmbeddedFontBytes();
    private static final CmapLookup EMBEDDED_FONT_CMAP = loadEmbeddedFontCmap(EMBEDDED_FONT_BYTES);
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US);
    private static final DateTimeFormatter UTC_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.US)
            .withZone(ZoneOffset.UTC);

    private static final Set<String> BLOCKED_PROTOCOLS = Set.of(
            "http", "https", "file", "ftp", "jar", "jrt", "netdoc", "data"
    );

    private static final FSStream EMPTY_REFUSED_STREAM = new FSStream() {
        @Override
        public InputStream getStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public Reader getReader() {
            return Reader.nullReader();
        }
    };

    private static final FSUriResolver ZERO_EXTERNAL_URI_RESOLVER = (baseUri, uri) -> null;

    private final Consumer<String> blockedResourceListener;

    public SeclusionRestraintReportRenderer() {
        this(uri -> {});
    }

    public SeclusionRestraintReportRenderer(Consumer<String> blockedResourceListener) {
        this.blockedResourceListener = Objects.requireNonNull(blockedResourceListener, "blockedResourceListener");
    }

    public String renderXhtml(SeclusionRestraintReportDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String title = buildDocumentTitle(doc);
        StringBuilder sb = new StringBuilder(12288);
        sb.append("<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"en\">\n")
                .append("<head>\n")
                .append("  <meta http-equiv=\"Content-Type\" content=\"application/xhtml+xml; charset=UTF-8\" />\n")
                .append("  <title>").append(XmlEscaper.escape(title)).append("</title>\n")
                .append("  <style type=\"text/css\">\n")
                .append(REPORT_CSS)
                .append("  </style>\n")
                .append("</head>\n")
                .append("<body>\n")
                .append("<div class=\"sr-sheet\">\n");

        appendMasthead(sb, doc);
        if (doc.prohibitedPracticeFlagged()) {
            appendProhibitedEscalationBanner(sb, doc);
        }
        appendStudentSection(sb, doc);
        appendInterventionDetailsSection(sb, doc);
        appendNoticeAndDebriefSection(sb, doc);
        appendSignaturesAndFooter(sb, doc);

        sb.append("</div>\n</body>\n</html>\n");
        return sb.toString();
    }

    public byte[] renderPdf(SeclusionRestraintReportDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String xhtml = renderXhtml(doc);
        String title = XmlEscaper.stripIllegalXml10Chars(buildDocumentTitle(doc));
        return renderXhtmlToPdf(xhtml, title);
    }

    private static String buildDocumentTitle(SeclusionRestraintReportDocument doc) {
        return "Michigan MCL 380.1307d Parent Written Report - Event #" + doc.eventId();
    }

    private static void appendMasthead(StringBuilder sb, SeclusionRestraintReportDocument doc) {
        DistrictHeader d = doc.district();
        sb.append("<div class=\"ferpa-banner\">MICHIGAN MCL 380.1307d PARENT WRITTEN REPORT &#183; ")
                .append("EMERGENCY SECLUSION &amp; RESTRAINT &#183; CONFIDENTIAL RECORD</div>\n");
        sb.append("<table class=\"masthead\"><tr>\n")
                .append("  <td class=\"w66\">\n")
                .append("    <div class=\"mh-district\">").append(XmlEscaper.escape(d.districtName()));
        if (!d.stateDistrictCode().isBlank()) {
            sb.append(" <span class=\"mh-code\">(District Code: ")
                    .append(XmlEscaper.escape(d.stateDistrictCode())).append(")</span>");
        }
        sb.append("</div>\n");
        if (!d.schoolName().isBlank() || !d.buildingCode().isBlank()) {
            sb.append("    <div class=\"mh-sub\">");
            if (!d.schoolName().isBlank()) {
                sb.append(XmlEscaper.escape(d.schoolName()));
            }
            if (!d.buildingCode().isBlank()) {
                if (!d.schoolName().isBlank()) {
                    sb.append(" &#183; ");
                }
                sb.append("Building Code: ").append(XmlEscaper.escape(d.buildingCode()));
            }
            sb.append("</div>\n");
        }
        sb.append("  </td>\n")
                .append("  <td class=\"mh-right w34\">\n")
                .append("    <div>Report Reference: <strong>SR-").append(doc.eventId()).append("</strong></div>\n")
                .append("    <div>Prepared On: <strong>").append(XmlEscaper.escape(formatShortDate(doc.generatedOn()))).append("</strong></div>\n")
                .append("    <div>Authority: <strong>MCL 380.1307 - 380.1307h</strong></div>\n")
                .append("  </td>\n")
                .append("</tr></table>\n");
    }

    private static void appendProhibitedEscalationBanner(StringBuilder sb, SeclusionRestraintReportDocument doc) {
        sb.append("<div class=\"escalation-box\">\n")
                .append("  <div class=\"escalation-title\">URGENT COMPLIANCE ESCALATION - PROHIBITED PRACTICE FLAGGED (MCL 380.1307b)</div>\n")
                .append("  <div>A prohibited practice (<strong>")
                .append(escOrDash(formatProhibitedKind(doc.prohibitedPracticeKind())))
                .append("</strong>) was flagged on this report. Immediate district compliance investigation, parent ")
                .append("notification, and corrective action review are mandatory under Michigan law.</div>\n")
                .append("</div>\n");
    }

    private static void appendStudentSection(StringBuilder sb, SeclusionRestraintReportDocument doc) {
        StudentHeader s = doc.student();
        sb.append("<div class=\"sec-heading\">1. Student Identification</div>\n")
                .append("<table class=\"kv-grid\">\n")
                .append("  <tr>\n")
                .append("    <td class=\"w40\"><div class=\"kv-lbl\">Student Name</div><div class=\"kv-val\"><strong>")
                .append(escOrDash(s.legalFullName())).append("</strong></div></td>\n")
                .append("    <td class=\"w20\"><div class=\"kv-lbl\">Student ID</div><div class=\"kv-val mono\">")
                .append(escOrDash(s.sisId())).append("</div></td>\n")
                .append("    <td class=\"w20\"><div class=\"kv-lbl\">Grade Level</div><div class=\"kv-val\">")
                .append(escOrDash(s.gradeLevel())).append("</div></td>\n")
                .append("    <td class=\"w20\"><div class=\"kv-lbl\">Linked Incident</div><div class=\"kv-val mono\">")
                .append(escOrDash(doc.incidentNumber())).append("</div></td>\n")
                .append("  </tr>\n")
                .append("</table>\n");
    }

    private static void appendInterventionDetailsSection(StringBuilder sb, SeclusionRestraintReportDocument doc) {
        sb.append("<div class=\"sec-heading\">2. Emergency Intervention Details &amp; Safety Observation</div>\n")
                .append("<table class=\"kv-grid\">\n")
                .append("  <tr>\n")
                .append("    <td class=\"w34\"><div class=\"kv-lbl\">Intervention Kind</div><div class=\"kv-val\"><strong>")
                .append(XmlEscaper.escape(formatEventKind(doc.eventKind()))).append("</strong></div></td>\n")
                .append("    <td class=\"w22\"><div class=\"kv-lbl\">Start Time (UTC)</div><div class=\"kv-val mono\">")
                .append(XmlEscaper.escape(formatInstant(doc.occurredAt()))).append("</div></td>\n")
                .append("    <td class=\"w22\"><div class=\"kv-lbl\">End Time (UTC)</div><div class=\"kv-val mono\">")
                .append(XmlEscaper.escape(formatInstant(doc.endedAt()))).append("</div></td>\n")
                .append("    <td class=\"w22\"><div class=\"kv-lbl\">Duration</div><div class=\"kv-val mono\"><strong>")
                .append(doc.durationMinutes()).append(" minute(s)</strong></div></td>\n")
                .append("  </tr>\n")
                .append("  <tr>\n")
                .append("    <td colspan=\"2\"><div class=\"kv-lbl\">Continuous Adult Observation Verified (MCL 380.1307c)</div><div class=\"kv-val\"><strong>")
                .append(doc.continuousObservationVerified() ? "Yes - Verified" : "No - Compliance Review Required")
                .append("</strong></div></td>\n")
                .append("    <td colspan=\"2\"><div class=\"kv-lbl\">Assigned Observing Staff Member</div><div class=\"kv-val\">")
                .append(escOrDash(doc.observerName())).append("</div></td>\n")
                .append("  </tr>\n")
                .append("  <tr>\n")
                .append("    <td colspan=\"4\"><div class=\"kv-lbl\">Emergency Justification &amp; Imminent Physical Harm Description</div>")
                .append("<div class=\"kv-val narrative\">").append(escOrDash(doc.emergencyJustification())).append("</div></td>\n")
                .append("  </tr>\n")
                .append("</table>\n");
    }

    private static void appendNoticeAndDebriefSection(StringBuilder sb, SeclusionRestraintReportDocument doc) {
        sb.append("<div class=\"sec-heading\">3. Parent Notification, Debriefing &amp; Emergency Intervention Plan</div>\n")
                .append("<table class=\"kv-grid\">\n")
                .append("  <tr>\n")
                .append("    <td class=\"w34\"><div class=\"kv-lbl\">Same-Day Parent Verbal Notice</div><div class=\"kv-val mono\">")
                .append(doc.parentVerbalNoticeAt() == null ? "Pending" : XmlEscaper.escape(formatInstant(doc.parentVerbalNoticeAt())))
                .append("</div></td>\n")
                .append("    <td class=\"w33\"><div class=\"kv-lbl\">Written Report Statutory Due Date</div><div class=\"kv-val mono\"><strong>")
                .append(XmlEscaper.escape(formatShortDate(doc.writtenReportDueOn()))).append("</strong></div></td>\n")
                .append("    <td class=\"w33\"><div class=\"kv-lbl\">Written Report Sent At</div><div class=\"kv-val mono\">")
                .append(doc.writtenReportSentAt() == null ? "Pending Delivery" : XmlEscaper.escape(formatInstant(doc.writtenReportSentAt())))
                .append("</div></td>\n")
                .append("  </tr>\n")
                .append("  <tr>\n")
                .append("    <td><div class=\"kv-lbl\">Debriefing Completed On</div><div class=\"kv-val mono\">")
                .append(doc.debriefCompletedOn() == null ? "Scheduled / Pending" : XmlEscaper.escape(formatShortDate(doc.debriefCompletedOn())))
                .append("</div></td>\n")
                .append("    <td colspan=\"2\"><div class=\"kv-lbl\">Emergency Intervention Plan (EIP) Pattern Requirement</div><div class=\"kv-val\"><strong>")
                .append(doc.eipRequired()
                        ? "Required - Pattern of 2+ events in school year (MCL 380.1307c)"
                        : "Not triggered by pattern threshold")
                .append("</strong></div></td>\n")
                .append("  </tr>\n")
                .append("  <tr>\n")
                .append("    <td colspan=\"3\"><div class=\"kv-lbl\">Debriefing Summary &amp; Prevention Notes</div>")
                .append("<div class=\"kv-val narrative\">").append(escOrDash(doc.debriefNotes())).append("</div></td>\n")
                .append("  </tr>\n")
                .append("</table>\n");
    }

    private static void appendSignaturesAndFooter(StringBuilder sb, SeclusionRestraintReportDocument doc) {
        sb.append("<div class=\"cert-box\">\n")
                .append("  <div class=\"cert-title\">Statutory Notice &amp; Administrative Verification (MCL 380.1307d)</div>\n")
                .append("  <div class=\"cert-body\">Under Michigan Compiled Laws 380.1307 to 380.1307h, emergency seclusion and ")
                .append("emergency physical restraint are permitted only as a last resort in an emergency involving imminent risk ")
                .append("of physical harm to the pupil or others. This written report must be provided to the parent or legal guardian ")
                .append("within the earlier of one school day or seven calendar days following the incident.</div>\n")
                .append("  <table class=\"sig-grid\"><tr>\n")
                .append("    <td class=\"w48\"><div class=\"sig-line\"></div><div class=\"sig-lbl\">School Administrator Signature / Date</div></td>\n")
                .append("    <td class=\"w4\"></td>\n")
                .append("    <td class=\"w48\"><div class=\"sig-line\"></div><div class=\"sig-lbl\">Parent or Guardian Acknowledgment / Date</div></td>\n")
                .append("  </tr></table>\n")
                .append("</div>\n")
                .append("<div class=\"privacy-footer\">CONFIDENTIAL EDUCATION RECORD (FERPA 34 CFR 99.33). ")
                .append("This record is protected by federal and Michigan privacy law and may not be redisclosed without ")
                .append("prior written consent of the parent or eligible student except as authorized by law.</div>\n");
    }

    // ---- Fail-Closed OpenHTMLtoPDF Pipeline ------------------------------------------------------------

    private byte[] renderXhtmlToPdf(String xhtml, String sanitizedTitle) {
        Document w3cDom = parseLockedDownXhtml(xhtml);
        verifyAllVisibleCharactersRepresentable(w3cDom);
        ByteArrayOutputStream output = new ByteArrayOutputStream(16 * 1024);

        BiPredicate<String, ExternalResourceType> resourceGuard = (uri, type) -> {
            if (uri != null && !uri.isBlank()) {
                blockedResourceListener.accept(uri);
            }
            return false;
        };
        FSStreamFactory refusedFactory = uri -> {
            if (uri != null && !uri.isBlank()) {
                blockedResourceListener.accept(uri);
            }
            return EMPTY_REFUSED_STREAM;
        };

        PdfRendererBuilder builder = new PdfRendererBuilder();
        builder.useFastMode();
        builder.withProducer(METADATA_IDENTITY);
        registerEmbeddedUnicodeFonts(builder);
        builder.withDiagnosticConsumer(diagnostic -> {
            // Diagnostics muted.
        });
        builder.useExternalResourceAccessControl(
                resourceGuard,
                ExternalResourceControlPriority.RUN_BEFORE_RESOLVING_URI);
        builder.useExternalResourceAccessControl(
                resourceGuard,
                ExternalResourceControlPriority.RUN_AFTER_RESOLVING_URI);
        builder.useUriResolver(ZERO_EXTERNAL_URI_RESOLVER);
        builder.useHttpStreamImplementation(refusedFactory);
        builder.useProtocolsStreamImplementation(refusedFactory, BLOCKED_PROTOCOLS);
        builder.withW3cDocument(w3cDom, BASE_DOCUMENT_URI);

        try (PdfBoxRenderer pdfBoxRenderer = builder.buildPdfRenderer();
             PDDocument pdDoc = pdfBoxRenderer.createPDFKeepOpen()) {
            sanitizeMetadata(pdDoc, sanitizedTitle);
            pdDoc.save(output);
        } catch (IOException | RuntimeException e) {
            throw new DocumentRenderException("Failed to render Michigan MCL 380.1307d Seclusion & Restraint PDF", e);
        }

        return output.toByteArray();
    }

    private static void registerEmbeddedUnicodeFonts(PdfRendererBuilder builder) {
        for (String family : new String[] {"Hydrogen Sans", "Liberation Sans"}) {
            for (int weight : new int[] {400, 700}) {
                for (PdfRendererBuilder.FontStyle style : new PdfRendererBuilder.FontStyle[] {
                        PdfRendererBuilder.FontStyle.NORMAL, PdfRendererBuilder.FontStyle.ITALIC}) {
                    builder.useFont(
                            () -> new ByteArrayInputStream(EMBEDDED_FONT_BYTES),
                            family,
                            weight,
                            style,
                            true);
                }
            }
        }
    }

    private static byte[] loadEmbeddedFontBytes() {
        try (InputStream in = SeclusionRestraintReportRenderer.class.getResourceAsStream(EMBEDDED_FONT_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Bundled Unicode font not found: " + EMBEDDED_FONT_RESOURCE);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load bundled Unicode font: " + EMBEDDED_FONT_RESOURCE, e);
        }
    }

    private static CmapLookup loadEmbeddedFontCmap(byte[] fontBytes) {
        try (TrueTypeFont ttf = new TTFParser().parse(new RandomAccessReadBuffer(fontBytes))) {
            CmapLookup cmap = ttf.getUnicodeCmapLookup(false);
            if (cmap == null) {
                throw new IllegalStateException("Bundled Unicode font has no Unicode CMAP table");
            }
            return cmap;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to parse bundled Unicode font CMAP", e);
        }
    }

    private static void verifyAllVisibleCharactersRepresentable(Document dom) {
        Node body = dom.getElementsByTagName("body").item(0);
        if (body == null) {
            return;
        }
        verifyNodeText(body);
    }

    private static void verifyNodeText(Node node) {
        short type = node.getNodeType();
        if (type == Node.TEXT_NODE || type == Node.CDATA_SECTION_NODE) {
            String text = node.getNodeValue();
            if (text != null) {
                for (int i = 0; i < text.length(); ) {
                    int cp = text.codePointAt(i);
                    i += Character.charCount(cp);
                    if (isIgnorableForGlyphCheck(cp)) {
                        continue;
                    }
                    if (EMBEDDED_FONT_CMAP.getGlyphId(cp) == 0) {
                        throw new DocumentRenderException(String.format(
                                Locale.ROOT,
                                "Unrepresentable Unicode character U+%04X in Seclusion & Restraint PDF.",
                                cp));
                    }
                }
            }
            return;
        }
        if ("style".equalsIgnoreCase(node.getLocalName()) || "script".equalsIgnoreCase(node.getLocalName())) {
            return;
        }
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            verifyNodeText(children.item(i));
        }
    }

    private static boolean isIgnorableForGlyphCheck(int cp) {
        if (Character.isWhitespace(cp) || cp == 0x00A0 || cp == 0x00AD) {
            return true;
        }
        int charType = Character.getType(cp);
        return charType == Character.CONTROL || charType == Character.FORMAT;
    }

    private static Document parseLockedDownXhtml(String xhtml) {
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(true);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");

            DocumentBuilder builder = dbf.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
            builder.setErrorHandler(QuietSaxErrorHandler.INSTANCE);
            return builder.parse(new InputSource(new StringReader(xhtml)));
        } catch (ParserConfigurationException | SAXException | IOException e) {
            throw new DocumentRenderException("Invalid or disallowed XHTML document structure", e);
        }
    }

    private enum QuietSaxErrorHandler implements ErrorHandler {
        INSTANCE;

        @Override
        public void warning(SAXParseException exception) {}

        @Override
        public void error(SAXParseException exception) throws SAXException {
            throw exception;
        }

        @Override
        public void fatalError(SAXParseException exception) throws SAXException {
            throw exception;
        }
    }

    private static void sanitizeMetadata(PDDocument pdDoc, String cleanTitle) {
        PDDocumentInformation cleanInfo = new PDDocumentInformation();
        cleanInfo.setTitle(cleanTitle == null ? "" : XmlEscaper.stripIllegalXml10Chars(cleanTitle));
        cleanInfo.setCreator(METADATA_IDENTITY);
        cleanInfo.setProducer(METADATA_IDENTITY);
        pdDoc.setDocumentInformation(cleanInfo);
        if (pdDoc.getDocumentCatalog() != null) {
            pdDoc.getDocumentCatalog().setMetadata(null);
        }
    }

    // ---- Formatting Helpers ----------------------------------------------------------------------------

    private static String formatEventKind(String kind) {
        if ("emergency_seclusion".equalsIgnoreCase(kind)) {
            return "Emergency Seclusion";
        }
        if ("emergency_restraint".equalsIgnoreCase(kind)) {
            return "Emergency Physical Restraint";
        }
        return kind == null ? "-" : kind.strip();
    }

    private static String formatProhibitedKind(String kind) {
        if (kind == null || kind.isBlank()) {
            return "Unspecified Prohibited Practice";
        }
        return switch (kind.strip().toLowerCase(Locale.ROOT)) {
            case "prone" -> "Prone Restraint (Face-Down)";
            case "mechanical" -> "Mechanical Restraint";
            case "chemical" -> "Chemical Restraint";
            case "corporal_punishment" -> "Corporal Punishment";
            case "other_prohibited" -> "Other Prohibited Practice";
            default -> kind.strip();
        };
    }

    private static String formatShortDate(LocalDate date) {
        return date == null ? "-" : SHORT_DATE.format(date);
    }

    private static String formatInstant(Instant instant) {
        return instant == null ? "-" : UTC_TS.format(instant);
    }

    private static String escOrDash(String raw) {
        if (raw == null || raw.isBlank()) {
            return "-";
        }
        String escaped = XmlEscaper.escape(raw.strip());
        return escaped.isEmpty() ? "-" : escaped;
    }

    private static final String REPORT_CSS = """
            @page { size: letter portrait; margin: 0.5in; }
            body { font-family: "Hydrogen Sans", "Liberation Sans", sans-serif; font-size: 8.5pt; line-height: 1.35; color: #111827; margin: 0; padding: 0; }
            .sr-sheet { width: 100%; }
            .w4 { width: 4%; }
            .w20 { width: 20%; }
            .w22 { width: 22%; }
            .w33 { width: 33%; }
            .w34 { width: 34%; }
            .w40 { width: 40%; }
            .w48 { width: 48%; }
            .w66 { width: 66%; }
            .ferpa-banner { background-color: #111827; color: #ffffff; font-size: 7.4pt; font-weight: bold; text-align: center; padding: 4pt 6pt; letter-spacing: 0.4pt; margin-bottom: 8pt; }
            .escalation-box { border: 1.2pt solid #991b1b; background-color: #fef2f2; color: #7f1d1d; padding: 6pt 8pt; margin-bottom: 8pt; font-size: 8pt; }
            .escalation-title { font-weight: bold; text-transform: uppercase; margin-bottom: 2pt; }
            .masthead { width: 100%; border-collapse: collapse; border-bottom: 1.5pt solid #111827; margin-bottom: 10pt; }
            .masthead td { vertical-align: bottom; padding: 0 0 6pt 0; }
            .mh-district { font-size: 11.5pt; font-weight: bold; color: #111827; }
            .mh-code { font-size: 8.5pt; font-weight: normal; color: #334155; }
            .mh-sub { font-size: 8pt; color: #334155; margin-top: 2pt; }
            .mh-right { text-align: right; font-size: 7.8pt; color: #1f2937; }
            .sec-heading { font-size: 9pt; font-weight: bold; text-transform: uppercase; color: #111827; border-bottom: 1pt solid #111827; padding-bottom: 2pt; margin: 10pt 0 6pt 0; page-break-after: avoid; }
            .kv-grid { width: 100%; border-collapse: collapse; table-layout: fixed; margin-bottom: 8pt; }
            .kv-grid td { border: 0.6pt solid #475569; padding: 5pt 6pt; vertical-align: top; background-color: #ffffff; }
            .kv-lbl { font-size: 6.5pt; font-weight: bold; text-transform: uppercase; color: #334155; }
            .kv-val { font-size: 8.4pt; color: #111827; margin-top: 2pt; word-wrap: break-word; }
            .narrative { white-space: pre-wrap; }
            .mono { font-family: "Liberation Sans", sans-serif; font-size: 7.8pt; }
            .cert-box { border: 1pt solid #111827; padding: 8pt 10pt; margin-top: 12pt; page-break-inside: avoid; }
            .cert-title { font-size: 8.2pt; font-weight: bold; text-transform: uppercase; color: #111827; margin-bottom: 4pt; }
            .cert-body { font-size: 7.8pt; color: #1f2937; margin-bottom: 16pt; }
            .sig-grid { width: 100%; border-collapse: collapse; }
            .sig-line { border-bottom: 0.8pt solid #111827; height: 16pt; }
            .sig-lbl { font-size: 7pt; color: #334155; margin-top: 2pt; }
            .privacy-footer { border-top: 0.6pt solid #475569; margin-top: 10pt; padding-top: 4pt; font-size: 7pt; font-style: italic; color: #334155; }
            """;
}
