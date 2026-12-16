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
 * Pure-JVM, fail-closed OpenHTMLtoPDF renderer for the statutory McKinney-Vento Written Explanation &amp;
 * Notice of Appeal Rights PDF ({@code 42 U.S.C. 11432(g)(3)(E)}).
 *
 * <p>Security invariants match {@link PdfDocumentRenderer} and {@link CountDayAuditBinderRenderer}:
 * DOCTYPE/XXE disabled, zero external URI resolution, blocked network/file protocols, embedded Liberation
 * Sans Unicode font with glyph verification, and sanitized PDF metadata ({@code "Hydrogen SIS"}).
 */
public final class StabilityDisputeRenderer {

    private static final String METADATA_IDENTITY = "Hydrogen SIS";
    private static final String BASE_DOCUMENT_URI = "hydrogen://stability-dispute/";
    private static final String EMBEDDED_FONT_RESOURCE = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
    private static final byte[] EMBEDDED_FONT_BYTES = loadEmbeddedFontBytes();
    private static final CmapLookup EMBEDDED_FONT_CMAP = loadEmbeddedFontCmap(EMBEDDED_FONT_BYTES);
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US);
    private static final DateTimeFormatter UTC_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.US).withZone(ZoneOffset.UTC);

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

    public StabilityDisputeRenderer() {
        this(uri -> {});
    }

    public StabilityDisputeRenderer(Consumer<String> blockedResourceListener) {
        this.blockedResourceListener = Objects.requireNonNull(blockedResourceListener, "blockedResourceListener");
    }

    public String renderXhtml(StabilityDisputeDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String title = "McKinney-Vento Written Explanation and Notice of Appeal Rights";
        StringBuilder sb = new StringBuilder(8192);
        sb.append("<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"en\">\n")
                .append("<head>\n")
                .append("  <meta http-equiv=\"Content-Type\" content=\"application/xhtml+xml; charset=UTF-8\" />\n")
                .append("  <title>").append(XmlEscaper.escape(title)).append("</title>\n")
                .append("  <style type=\"text/css\">\n")
                .append(DISPUTE_CSS)
                .append("  </style>\n")
                .append("</head>\n")
                .append("<body>\n");

        // Masthead
        sb.append("<table class=\"masthead\"><tr>\n")
                .append("  <td>\n")
                .append("    <div class=\"mh-kicker\">McKinney-Vento Homeless Assistance Act · 42 U.S.C. 11432(g)(3)(E)</div>\n")
                .append("    <div class=\"mh-district\">").append(escOrDash(doc.district().districtName())).append("</div>\n")
                .append("    <div class=\"mh-sub\">").append(escOrDash(doc.district().schoolName())).append("</div>\n")
                .append("  </td>\n")
                .append("  <td class=\"mh-right\">\n")
                .append("    <div class=\"mh-badge\">CONFIDENTIAL — TIER-3B LIAISON RECORD</div>\n")
                .append("    <div>Dispute #").append(doc.disputeId()).append(" · Case #").append(doc.stabilityCaseId()).append("</div>\n")
                .append("    <div>Issued: ").append(XmlEscaper.escape(formatShortDate(doc.writtenExplanationIssuedOn()))).append("</div>\n")
                .append("  </td>\n")
                .append("</tr></table>\n");

        sb.append("<div class=\"doc-title\">Written Explanation of Eligibility / School Selection Determination &amp; Notice of Appeal Rights</div>\n");

        sb.append("<div class=\"privacy-banner\">")
                .append("<strong>Statutory Privacy Notice (42 U.S.C. 11432(g)(3)(G) &amp; 34 CFR 99.33):</strong> ")
                .append("Information regarding a student's living situation is strictly confidential, maintained separately ")
                .append("from general cumulative student files, and may not be redisclosed without written authorization.")
                .append("</div>\n");

        // Student & Dispute Metadata
        sb.append("<div class=\"sec-heading\">1. Student &amp; Determination Summary</div>\n")
                .append("<table class=\"kv-tbl\">\n")
                .append("  <tr><td class=\"lbl\">Student Name</td><td>").append(escOrDash(doc.studentFullName())).append("</td>")
                .append("<td class=\"lbl\">Student ID</td><td>").append(escOrDash(doc.studentSisId())).append("</td></tr>\n")
                .append("  <tr><td class=\"lbl\">Grade Level</td><td>").append(escOrDash(doc.gradeLevel())).append("</td>")
                .append("<td class=\"lbl\">School of Origin</td><td>").append(escOrDash(doc.schoolOfOriginName())).append("</td></tr>\n")
                .append("  <tr><td class=\"lbl\">Dispute Opened</td><td>").append(XmlEscaper.escape(formatShortDate(doc.openedOn()))).append("</td>")
                .append("<td class=\"lbl\">Current Stage</td><td>").append(XmlEscaper.escape(formatStageLabel(doc.disputeStage()))).append("</td></tr>\n")
                .append("</table>\n");

        // Statutory Written Explanation
        sb.append("<div class=\"sec-heading\">2. Written Explanation of District Determination</div>\n")
                .append("<div class=\"rationale-box\">")
                .append(escOrDash(doc.writtenRationale()))
                .append("</div>\n");

        // Mandatory Pending-Dispute Enrollment & Transportation Protections
        sb.append("<div class=\"sec-heading\">3. Immediate Protections Pending Final Resolution</div>\n")
                .append("<table class=\"prot-tbl\">\n")
                .append("  <tr><td class=\"prot-lbl\">Pending-Dispute Immediate Enrollment (42 U.S.C. 11432(g)(3)(E)(i))</td>")
                .append("<td class=\"prot-val\">").append(doc.pendingEnrollmentEnforced() ? "ENFORCED — Student remains immediately enrolled in the requested school until all appeals conclude." : "Resolved / Closed").append("</td></tr>\n")
                .append("  <tr><td class=\"prot-lbl\">School-of-Origin Transportation (42 U.S.C. 11432(g)(1)(J)(iii))</td>")
                .append("<td class=\"prot-val\">").append(doc.pendingTransportEnforced() ? "ENFORCED — District continues providing comparable transportation to and from the school of origin during the dispute." : "Resolved / Closed").append("</td></tr>\n")
                .append("</table>\n");

        // Michigan 3-Tier Appeal Process
        sb.append("<div class=\"sec-heading\">4. Right to Appeal &amp; Michigan Dispute Resolution Procedure</div>\n")
                .append("<ol class=\"appeal-list\">\n")
                .append("  <li><strong>Step 1 — District Homeless Liaison Review:</strong> ")
                .append("You or an unaccompanied youth may initiate a dispute verbally or in writing with the District Liaison (")
                .append(escOrDash(doc.liaisonName()));
        if (!doc.liaisonContact().isBlank()) {
            sb.append(", ").append(XmlEscaper.escape(doc.liaisonContact()));
        }
        sb.append("). The liaison must assist in carrying out the dispute resolution process expeditiously.</li>\n")
                .append("  <li><strong>Step 2 — Intermediate School District (ISD / RESA) Review:</strong> ")
                .append("If the dispute is not resolved at the district level, you may request review by the regional ISD/RESA Coordinator (")
                .append(escOrDash(doc.isdCoordinatorName()));
        if (!doc.isdCoordinatorContact().isBlank()) {
            sb.append(", ").append(XmlEscaper.escape(doc.isdCoordinatorContact()));
        }
        sb.append(").</li>\n")
                .append("  <li><strong>Step 3 — Michigan Department of Education (MDE) State Appeal:</strong> ")
                .append("If you disagree with the regional decision, you have the right to appeal directly to the State Homeless Coordinator: ")
                .append(XmlEscaper.escape(doc.mdeStateCoordinatorContact()))
                .append(". Enrollment and transportation protections remain in effect throughout the MDE appeal.</li>\n")
                .append("</ol>\n");

        // Signatures
        sb.append("<div class=\"sig-box\">\n")
                .append("  <div class=\"sig-title\">Acknowledgement of Receipt &amp; Appeal Election</div>\n")
                .append("  <table class=\"sig-grid\">\n")
                .append("    <tr>")
                .append("<td style=\"width:48%;\"><div class=\"sig-line\">&#160;</div><div class=\"sig-lbl\">Parent / Guardian / Unaccompanied Youth Signature &amp; Date</div></td>")
                .append("<td style=\"width:4%;\">&#160;</td>")
                .append("<td style=\"width:48%;\"><div class=\"sig-line\">&#160;</div><div class=\"sig-lbl\">District Student Stability Liaison Signature &amp; Date</div></td>")
                .append("</tr>\n")
                .append("  </table>\n")
                .append("</div>\n");

        sb.append("<div class=\"doc-footer\">Generated ")
                .append(XmlEscaper.escape(formatUtc(doc.generatedAt())))
                .append(" · Sealed Tier-3B Stability Liaison Record · Do not file in general cumulative folder.</div>\n");

        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    public byte[] renderPdf(StabilityDisputeDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String xhtml = renderXhtml(doc);
        Document w3cDom = parseLockedDownXhtml(xhtml);
        verifyAllVisibleCharactersRepresentable(w3cDom);

        ByteArrayOutputStream output = new ByteArrayOutputStream(24 * 1024);
        PdfRendererBuilder builder = new PdfRendererBuilder();
        builder.useFastMode();
        registerEmbeddedUnicodeFonts(builder);

        BiPredicate<String, ExternalResourceType> resourceGuard = (uri, type) -> {
            if (uri != null && !uri.isBlank()) {
                blockedResourceListener.accept(uri);
            }
            return false;
        };
        FSStreamFactory refusedFactory = url -> {
            if (url != null && !url.isBlank()) {
                blockedResourceListener.accept(url);
            }
            return EMPTY_REFUSED_STREAM;
        };

        builder.useExternalResourceAccessControl(resourceGuard, ExternalResourceControlPriority.RUN_BEFORE_RESOLVING_URI);
        builder.useExternalResourceAccessControl(resourceGuard, ExternalResourceControlPriority.RUN_AFTER_RESOLVING_URI);
        builder.useUriResolver(ZERO_EXTERNAL_URI_RESOLVER);
        builder.useHttpStreamImplementation(refusedFactory);
        builder.useProtocolsStreamImplementation(refusedFactory, BLOCKED_PROTOCOLS);
        builder.withW3cDocument(w3cDom, BASE_DOCUMENT_URI);

        try (PdfBoxRenderer pdfBoxRenderer = builder.buildPdfRenderer();
             PDDocument pdDoc = pdfBoxRenderer.createPDFKeepOpen()) {
            sanitizeMetadata(pdDoc, "McKinney-Vento Written Explanation and Notice of Appeal Rights");
            pdDoc.save(output);
        } catch (IOException | RuntimeException e) {
            throw new DocumentRenderException("Failed to render McKinney-Vento Dispute Notice PDF", e);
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
        try (InputStream in = StabilityDisputeRenderer.class.getResourceAsStream(EMBEDDED_FONT_RESOURCE)) {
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
        if (body != null) {
            verifyNodeText(body);
        }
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
                                "Unrepresentable Unicode character U+%04X in PDF document; cannot silently substitute '#'.",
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

    private static String formatShortDate(LocalDate date) {
        return date == null ? "-" : SHORT_DATE.format(date);
    }

    private static String formatUtc(Instant instant) {
        return instant == null ? "-" : UTC_TIMESTAMP.format(instant);
    }

    private static String formatStageLabel(String stage) {
        if (stage == null || stage.isBlank()) {
            return "District Liaison Review";
        }
        return switch (stage.strip().toLowerCase(Locale.ROOT)) {
            case "district_review" -> "District Liaison Review";
            case "isd_review" -> "ISD / RESA Regional Review";
            case "mde_appeal" -> "Michigan Dept. of Education State Appeal";
            case "resolved_upheld" -> "Resolved — District Determination Upheld";
            case "resolved_overturned" -> "Resolved — Appeal Upheld (Overturned)";
            case "withdrawn" -> "Withdrawn";
            default -> stage.strip();
        };
    }

    private static String escOrDash(String raw) {
        if (raw == null || raw.isBlank()) {
            return "-";
        }
        String escaped = XmlEscaper.escape(raw.strip());
        return escaped.isEmpty() ? "-" : escaped;
    }

    private static final String DISPUTE_CSS = """
            @page { size: letter portrait; margin: 0.55in; }
            body { font-family: "Hydrogen Sans", "Liberation Sans", sans-serif; font-size: 9pt; line-height: 1.4; color: #111827; margin: 0; padding: 0; }
            .masthead { width: 100%; border-collapse: collapse; border-bottom: 1.5pt solid #111827; margin-bottom: 10pt; }
            .masthead td { vertical-align: bottom; padding: 0 0 6pt 0; }
            .mh-kicker { font-size: 7.5pt; font-weight: bold; text-transform: uppercase; color: #334155; }
            .mh-district { font-size: 12pt; font-weight: bold; color: #111827; margin-top: 2pt; }
            .mh-sub { font-size: 8.5pt; color: #334155; }
            .mh-right { text-align: right; font-size: 8pt; color: #1f2937; }
            .mh-badge { display: inline-block; border: 0.8pt solid #111827; padding: 1.5pt 4pt; font-size: 7pt; font-weight: bold; margin-bottom: 3pt; }
            .doc-title { font-size: 11.5pt; font-weight: bold; text-align: center; margin: 6pt 0 8pt 0; color: #111827; }
            .privacy-banner { border: 0.8pt solid #475569; background-color: #f8fafc; padding: 5pt 7pt; font-size: 8pt; margin-bottom: 10pt; }
            .sec-heading { font-size: 9.2pt; font-weight: bold; text-transform: uppercase; border-bottom: 0.8pt solid #111827; padding-bottom: 2pt; margin: 10pt 0 6pt 0; }
            table.kv-tbl, table.prot-tbl { width: 100%; border-collapse: collapse; margin-bottom: 8pt; }
            table.kv-tbl td, table.prot-tbl td { border: 0.5pt solid #64748b; padding: 4pt 6pt; font-size: 8.5pt; vertical-align: top; }
            table.kv-tbl td.lbl { width: 19%; font-weight: bold; background-color: #f1f5f9; }
            table.prot-tbl td.prot-lbl { width: 38%; font-weight: bold; background-color: #f1f5f9; }
            .rationale-box { border: 0.75pt solid #334155; padding: 7pt 9pt; min-height: 44pt; background-color: #ffffff; font-size: 8.8pt; white-space: pre-wrap; }
            .appeal-list { margin: 4pt 0 10pt 16pt; padding: 0; font-size: 8.4pt; }
            .appeal-list li { margin-bottom: 5pt; }
            .sig-box { border: 0.8pt solid #111827; padding: 8pt 10pt; margin-top: 10pt; page-break-inside: avoid; }
            .sig-title { font-size: 8.5pt; font-weight: bold; text-transform: uppercase; margin-bottom: 14pt; }
            .sig-grid { width: 100%; border-collapse: collapse; }
            .sig-line { border-bottom: 0.8pt solid #111827; height: 16pt; }
            .sig-lbl { font-size: 7.4pt; color: #334155; margin-top: 2pt; }
            .doc-footer { border-top: 0.6pt solid #475569; margin-top: 10pt; padding-top: 4pt; font-size: 7.2pt; font-style: italic; color: #334155; }
            """;
}
