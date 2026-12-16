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
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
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
import org.hydrogen.documents.template.IepPlanTemplate;
import org.hydrogen.documents.template.OfficialTranscriptTemplate;
import org.hydrogen.documents.template.ReportCardTemplate;
import org.hydrogen.documents.template.TabularReportTemplate;
import org.hydrogen.documents.template.UnofficialTranscriptTemplate;
import org.hydrogen.spi.DocumentTemplatePack;
import org.hydrogen.spi.DocumentTemplatePack.DocumentKind;
import org.hydrogen.spi.DocumentTemplatePack.DocumentTemplate;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * Pure-JVM, fail-closed OpenHTMLtoPDF document renderer for Hydrogen SIS transcripts, report cards,
 * IEP / Section 504 plans, and custom tabular reports.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>All external network and filesystem protocols ({@code http}, {@code https}, {@code file},
 *       {@code ftp}, {@code jar}, {@code jrt}, {@code netdoc}, {@code data}) are unconditionally blocked
 *       at XML parser (DOCTYPE/XXE disabled), {@code ExternalResourceAccessControl} (pre- and post-resolve),
 *       {@code FSUriResolver}, and protocol {@code FSStreamFactory} layers.</li>
 *   <li>Only verified in-memory {@link DocumentTemplatePack} CSS and whitelisted classpath resources under
 *       {@code /org/hydrogen/documents/} can be resolved via the internal {@code hydrogen://} scheme.</li>
 *   <li>PDF metadata is sanitized so {@code Creator} and {@code Producer} equal {@code "Hydrogen SIS"}
 *       and never leak OS usernames or host filesystem paths.</li>
 * </ul>
 */
public final class PdfDocumentRenderer {

    private static final String METADATA_IDENTITY = "Hydrogen SIS";
    private static final String BASE_DOCUMENT_URI = "hydrogen://classpath/org/hydrogen/documents/";
    private static final String ACTIVE_PACK_CSS_URI = "hydrogen://pack/active.css";
    private static final String CLASSPATH_CSS_URI_PREFIX = "hydrogen://classpath/org/hydrogen/documents/css/";
    private static final String CLASSPATH_FONTS_URI_PREFIX = "hydrogen://classpath/org/hydrogen/documents/fonts/";
    private static final String TABULAR_REPORT_CSS = "/org/hydrogen/documents/css/tabular-report.css";
    private static final String EMBEDDED_FONT_RESOURCE = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
    private static final byte[] EMPTY_CSS_BYTES = new byte[0];
    private static final String DEFAULT_LOCAL_ID_LABEL = "Student ID";
    private static final String DEFAULT_FIRST_DAY_HEADING = "Welcome to School \u00B7 First Day Sheet";
    private static final String DEFAULT_APP_BOX_TITLE = "Hydrogen Mobile App \u2014 Coming Soon";
    private static final String DEFAULT_APP_BOX_MESSAGE =
            "The dedicated iOS & Android app is coming soon. Until then, open the portal link in Safari or Chrome and tap Add to Home Screen for an app-like experience.";
    private static final byte[] EMBEDDED_FONT_BYTES = loadEmbeddedFontBytes();
    private static final CmapLookup EMBEDDED_FONT_CMAP = loadEmbeddedFontCmap(EMBEDDED_FONT_BYTES);
    private static final int MAX_RESOURCE_BYTES = 512 * 1024;
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US);
    private static final DateTimeFormatter UTC_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.US).withZone(ZoneOffset.UTC);

    private static final Set<String> BLOCKED_PROTOCOLS = Set.of(
            "http", "https", "file", "ftp", "jar", "jrt", "netdoc", "data"
    );

    private static final HydrogenDocumentTemplatePack DEFAULT_PACK = new HydrogenDocumentTemplatePack();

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

    private static final FSUriResolver FAIL_CLOSED_URI_RESOLVER = (baseUri, uri) -> {
        if (uri == null || uri.isBlank()) {
            return null;
        }
        String trimmed = uri.strip();
        if (containsPathTraversalOrIllegalChars(trimmed)) {
            return null;
        }
        if (isAllowedInternalUri(trimmed)) {
            return trimmed;
        }
        return null;
    };

    private final DocumentTemplatePack templatePack;
    private final Consumer<String> blockedResourceListener;
    private final OfficialTranscriptTemplate officialTranscriptTemplate = new OfficialTranscriptTemplate();
    private final UnofficialTranscriptTemplate unofficialTranscriptTemplate = new UnofficialTranscriptTemplate();
    private final ReportCardTemplate reportCardTemplate = new ReportCardTemplate();
    private final IepPlanTemplate iepPlanTemplate = new IepPlanTemplate();
    private final TabularReportTemplate tabularReportTemplate = new TabularReportTemplate();

    public PdfDocumentRenderer() {
        this(DEFAULT_PACK, uri -> {});
    }

    public PdfDocumentRenderer(DocumentTemplatePack templatePack) {
        this(templatePack, uri -> {});
    }

    public PdfDocumentRenderer(DocumentTemplatePack templatePack, Consumer<String> blockedResourceListener) {
        this.templatePack = Objects.requireNonNull(templatePack, "templatePack");
        this.blockedResourceListener = Objects.requireNonNull(blockedResourceListener, "blockedResourceListener");
    }

    public DocumentTemplatePack templatePack() {
        return templatePack;
    }

    public String renderXhtml(TranscriptDocument document) {
        Objects.requireNonNull(document, "document");
        return document.official()
                ? officialTranscriptTemplate.render(document)
                : unofficialTranscriptTemplate.render(document);
    }

    public String renderXhtml(ReportCardDocument document) {
        Objects.requireNonNull(document, "document");
        return reportCardTemplate.render(document);
    }

    public String renderXhtml(IepPlanDocument document) {
        Objects.requireNonNull(document, "document");
        return iepPlanTemplate.render(document);
    }

    public String renderXhtml(TabularReportDocument document) {
        Objects.requireNonNull(document, "document");
        return tabularReportTemplate.render(document);
    }

    public String renderXhtml(PwnDocument document) {
        Objects.requireNonNull(document, "document");
        String lang = requireLatinPdfLocale(document.languageCode(), "Prior Written Notice");
        return buildPwnXhtml(document, "es".equals(lang));
    }

    public String renderXhtml(GoalProgressDocument document) {
        Objects.requireNonNull(document, "document");
        String lang = requireLatinPdfLocale(document.languageCode(), "IEP Goal Progress Report");
        return buildGoalProgressXhtml(document, "es".equals(lang));
    }

    public String renderXhtml(StudentSchedulePacketDocument doc) {
        Objects.requireNonNull(doc, "doc");
        return buildStudentSchedulePacketXhtml(doc);
    }

    public String renderXhtml(FirstDaySheetDocument doc) {
        Objects.requireNonNull(doc, "doc");
        return buildFirstDaySheetXhtml(doc);
    }

    public byte[] renderPdf(TranscriptDocument document) {
        Objects.requireNonNull(document, "document");
        DocumentKind kind = document.official()
                ? DocumentKind.OFFICIAL_TRANSCRIPT
                : DocumentKind.UNOFFICIAL_TRANSCRIPT;
        String title = document.official() ? "Official Academic Transcript" : "Unofficial Transcript";
        byte[] cssBytes = resolveStylesheetBytes(kind);
        return renderXhtmlToPdf(renderXhtml(document), title, cssBytes);
    }

    public byte[] renderPdf(ReportCardDocument document) {
        Objects.requireNonNull(document, "document");
        byte[] cssBytes = resolveStylesheetBytes(DocumentKind.REPORT_CARD);
        return renderXhtmlToPdf(renderXhtml(document), "Student Report Card", cssBytes);
    }

    public byte[] renderPdf(IepPlanDocument document) {
        Objects.requireNonNull(document, "document");
        byte[] cssBytes = resolveStylesheetBytes(DocumentKind.IEP);
        return renderXhtmlToPdf(renderXhtml(document), document.planKind().displayTitle(), cssBytes);
    }

    public byte[] renderPdf(TabularReportDocument document) {
        Objects.requireNonNull(document, "document");
        byte[] cssBytes = loadVerifiedClasspathCss(PdfDocumentRenderer.class, TABULAR_REPORT_CSS);
        return renderXhtmlToPdf(renderXhtml(document), XmlEscaper.stripIllegalXml10Chars(document.title()), cssBytes);
    }

    public byte[] renderPdf(PwnDocument document) {
        Objects.requireNonNull(document, "document");
        String lang = requireLatinPdfLocale(document.languageCode(), "Prior Written Notice");
        boolean spanish = "es".equals(lang);
        String title = spanish ? "Notificación Previa por Escrito" : "Prior Written Notice";
        byte[] cssBytes = resolveStylesheetBytes(DocumentKind.IEP);
        return renderXhtmlToPdf(buildPwnXhtml(document, spanish), title, cssBytes);
    }

    public byte[] renderPdf(GoalProgressDocument document) {
        Objects.requireNonNull(document, "document");
        String lang = requireLatinPdfLocale(document.languageCode(), "IEP Goal Progress Report");
        boolean spanish = "es".equals(lang);
        String title = spanish
                ? "Informe de Progreso de Metas (" + document.planType() + ")"
                : document.planType() + " Goal Progress Report";
        byte[] cssBytes = resolveStylesheetBytes(DocumentKind.IEP);
        return renderXhtmlToPdf(
                buildGoalProgressXhtml(document, spanish),
                XmlEscaper.stripIllegalXml10Chars(title),
                cssBytes);
    }

    public byte[] renderPdf(StudentSchedulePacketDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String title = doc.termLabel().isBlank()
                ? "Student Schedule Packet"
                : "Student Schedule Packet - " + doc.termLabel();
        return renderXhtmlToPdf(
                buildStudentSchedulePacketXhtml(doc),
                XmlEscaper.stripIllegalXml10Chars(title),
                EMPTY_CSS_BYTES);
    }

    public byte[] renderPdf(FirstDaySheetDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String heading = doc.welcomeHeading().isBlank() ? DEFAULT_FIRST_DAY_HEADING : doc.welcomeHeading();
        return renderXhtmlToPdf(
                buildFirstDaySheetXhtml(doc),
                XmlEscaper.stripIllegalXml10Chars(heading),
                EMPTY_CSS_BYTES);
    }

    public byte[] renderTranscript(TranscriptDocument document) {
        return renderPdf(document);
    }

    public byte[] renderReportCard(ReportCardDocument document) {
        return renderPdf(document);
    }

    public byte[] renderIepPlan(IepPlanDocument document) {
        return renderPdf(document);
    }

    public byte[] renderTabularReport(TabularReportDocument document) {
        return renderPdf(document);
    }

    public byte[] renderPwn(PwnDocument document) {
        return renderPdf(document);
    }

    public byte[] renderGoalProgress(GoalProgressDocument document) {
        return renderPdf(document);
    }

    /**
     * Package-private hook for white-box SSRF/XXE/local-file security tests against raw unescaped XHTML.
     */
    byte[] renderRawXhtmlForTesting(String rawXhtml, String documentTitle) {
        Objects.requireNonNull(rawXhtml, "rawXhtml");
        byte[] defaultCss = loadVerifiedClasspathCss(PdfDocumentRenderer.class, TABULAR_REPORT_CSS);
        return renderXhtmlToPdf(rawXhtml, documentTitle == null ? "Document" : documentTitle, defaultCss);
    }

    private byte[] renderXhtmlToPdf(String xhtml, String sanitizedTitle, byte[] activeCssBytes) {
        Document w3cDom = parseLockedDownXhtml(xhtml);
        verifyAllVisibleCharactersRepresentable(w3cDom);
        ByteArrayOutputStream output = new ByteArrayOutputStream(16 * 1024);

        BiPredicate<String, ExternalResourceType> resourceGuard = (uri, type) -> {
            boolean allowed = isAllowedInternalUri(uri);
            if (!allowed && uri != null && !uri.isBlank()) {
                blockedResourceListener.accept(uri);
            }
            return allowed;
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
            // Diagnostics handled via blockedResourceListener; avoid noisy stderr dumps.
        });
        builder.useExternalResourceAccessControl(
                resourceGuard,
                ExternalResourceControlPriority.RUN_BEFORE_RESOLVING_URI
        );
        builder.useExternalResourceAccessControl(
                resourceGuard,
                ExternalResourceControlPriority.RUN_AFTER_RESOLVING_URI
        );
        builder.useUriResolver(FAIL_CLOSED_URI_RESOLVER);
        builder.useHttpStreamImplementation(refusedFactory);
        builder.useProtocolsStreamImplementation(refusedFactory, BLOCKED_PROTOCOLS);
        builder.useProtocolsStreamImplementation(createHydrogenInternalStreamFactory(activeCssBytes), "hydrogen");
        builder.withW3cDocument(w3cDom, BASE_DOCUMENT_URI);

        try (PdfBoxRenderer pdfBoxRenderer = builder.buildPdfRenderer();
             PDDocument pdDoc = pdfBoxRenderer.createPDFKeepOpen()) {
            sanitizeMetadata(pdDoc, sanitizedTitle);
            pdDoc.save(output);
        } catch (IOException | RuntimeException e) {
            throw new DocumentRenderException("Failed to render PDF document", e);
        }

        return output.toByteArray();
    }

    private byte[] resolveStylesheetBytes(DocumentKind kind) {
        DocumentTemplate defaultTemplate = DEFAULT_PACK.templates().stream()
                .filter(t -> t.kind() == kind)
                .findFirst()
                .orElseThrow(() -> new DocumentRenderException("No default template registered for " + kind));

        Optional<DocumentTemplate> custom = templatePack.templates().stream()
                .filter(t -> t.kind() == kind)
                .findFirst();
        if (custom.isPresent()) {
            String declaredRenderClass = custom.get().renderClass();
            if (!defaultTemplate.renderClass().equals(declaredRenderClass)) {
                throw new DocumentRenderException(
                        "Unsupported custom renderClass '" + declaredRenderClass + "' for " + kind
                                + "; custom DocumentTemplatePacks currently override CSS stylesheets using "
                                + defaultTemplate.renderClass());
            }
            return loadVerifiedClasspathCss(templatePack.getClass(), custom.get().styleSheet());
        }
        return loadVerifiedClasspathCss(HydrogenDocumentTemplatePack.class, defaultTemplate.styleSheet());
    }

    private static byte[] loadVerifiedClasspathCss(Class<?> resourceOwner, String styleSheetPath) {
        if (styleSheetPath == null || styleSheetPath.isBlank()) {
            throw new DocumentRenderException("Stylesheet resource path must not be blank");
        }
        String trimmed = styleSheetPath.strip();
        if (trimmed.contains(":") || trimmed.startsWith("//") || containsPathTraversalOrIllegalChars(trimmed)) {
            throw new DocumentRenderException("Rejected non-classpath or unsafe stylesheet path: " + styleSheetPath);
        }
        if (!trimmed.toLowerCase(Locale.ROOT).endsWith(".css")) {
            throw new DocumentRenderException("Stylesheet resource must end with .css: " + styleSheetPath);
        }
        String normalized = trimmed.startsWith("/") ? trimmed : "/" + trimmed;
        try (InputStream in = resourceOwner.getResourceAsStream(normalized)) {
            if (in == null) {
                throw new DocumentRenderException("Stylesheet classpath resource not found: " + normalized);
            }
            byte[] bytes = in.readNBytes(MAX_RESOURCE_BYTES + 1);
            if (bytes.length > MAX_RESOURCE_BYTES) {
                throw new DocumentRenderException("Stylesheet exceeds maximum allowed size: " + normalized);
            }
            return bytes;
        } catch (IOException e) {
            throw new DocumentRenderException("Unable to read stylesheet resource: " + normalized, e);
        }
    }

    private static FSStreamFactory createHydrogenInternalStreamFactory(byte[] activeCssBytes) {
        return uri -> {
            if (!isAllowedInternalUri(uri)) {
                return EMPTY_REFUSED_STREAM;
            }
            if (ACTIVE_PACK_CSS_URI.equals(uri)) {
                return byteArrayFsStream(activeCssBytes);
            }
            if (uri.startsWith(CLASSPATH_CSS_URI_PREFIX) || uri.startsWith(CLASSPATH_FONTS_URI_PREFIX)) {
                String classpathPath = uri.substring("hydrogen://classpath".length());
                try (InputStream in = PdfDocumentRenderer.class.getResourceAsStream(classpathPath)) {
                    if (in == null) {
                        return EMPTY_REFUSED_STREAM;
                    }
                    byte[] bytes = in.readNBytes(MAX_RESOURCE_BYTES);
                    return byteArrayFsStream(bytes);
                } catch (IOException e) {
                    return EMPTY_REFUSED_STREAM;
                }
            }
            return EMPTY_REFUSED_STREAM;
        };
    }

    private static FSStream byteArrayFsStream(byte[] bytes) {
        return new FSStream() {
            @Override
            public InputStream getStream() {
                return new ByteArrayInputStream(bytes);
            }

            @Override
            public Reader getReader() {
                return new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8);
            }
        };
    }

    private static boolean isAllowedInternalUri(String uri) {
        if (uri == null || uri.isBlank()) {
            return false;
        }
        if (containsPathTraversalOrIllegalChars(uri)) {
            return false;
        }
        return ACTIVE_PACK_CSS_URI.equals(uri)
                || uri.startsWith(CLASSPATH_CSS_URI_PREFIX)
                || uri.startsWith(CLASSPATH_FONTS_URI_PREFIX);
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
        try (InputStream in = PdfDocumentRenderer.class.getResourceAsStream(EMBEDDED_FONT_RESOURCE)) {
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

    /**
     * Fails closed if any visible text character lacks a glyph in the embedded Unicode font,
     * preventing silent replacement with '#' on official legal records.
     */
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

    private static boolean containsPathTraversalOrIllegalChars(String value) {
        return value.contains("..")
                || value.contains("\\")
                || value.indexOf('\0') >= 0
                || value.indexOf('\r') >= 0
                || value.indexOf('\n') >= 0;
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
        public void warning(SAXParseException exception) {
            // Ignored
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

    private static String requireLatinPdfLocale(String languageCode, String documentLabel) {
        String normalized = (languageCode == null || languageCode.isBlank())
                ? "en"
                : languageCode.strip().toLowerCase(Locale.ROOT).replace('_', '-');
        String baseLang = normalized.contains("-")
                ? normalized.substring(0, normalized.indexOf('-'))
                : normalized;
        if ("en".equals(baseLang) || "es".equals(baseLang)) {
            return baseLang;
        }
        throw new IllegalArgumentException(
                "Unsupported PDF locale '" + languageCode + "' for " + documentLabel
                        + ": zero-egress PDF rendering supports Latin locales ('en', 'es') only. "
                        + "Use the UTF-8 print view (with RTL layout for 'ar' and script shaping for 'bn') instead.");
    }

    private static String buildPwnXhtml(PwnDocument doc, boolean spanish) {
        String title = spanish
                ? "Notificación Previa por Escrito (IDEA 34 CFR 300.503)"
                : "Prior Written Notice (IDEA 34 CFR 300.503)";
        StringBuilder sb = new StringBuilder(4096);
        openSpecialProgramsXhtml(sb, title, spanish ? "es" : "en");
        appendSpecialProgramsMasthead(sb, doc.district(), spanish);

        sb.append("<div class=\"plan-title\">").append(XmlEscaper.escape(title)).append("</div>\n");

        StudentHeader student = doc.student();
        String statusLabel = doc.finalized()
                ? (spanish ? "Finalizada (Inmutable)" : "Finalized (Immutable)")
                : (spanish ? "Borrador" : "Draft");

        sb.append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(spanish ? "Estudiante:" : "Student:").append("</td>")
                .append("<td class=\"val\">").append(escOrDash(student.legalFullName())).append("</td>")
                .append("<td class=\"label\">").append(spanish ? "ID SIS / UIC:" : "SIS ID / UIC:").append("</td>")
                .append("<td class=\"val\">").append(escOrDash(student.sisId()))
                .append(" / ").append(escOrDash(student.stateUic())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(spanish ? "Fecha de Nacimiento / Grado:" : "Date of Birth / Grade:").append("</td>")
                .append("<td class=\"val\">").append(XmlEscaper.escape(formatShortDate(student.birthDate())))
                .append(" (").append(spanish ? "Grado " : "Grade ").append(escOrDash(student.gradeLevel())).append(")</td>")
                .append("<td class=\"label\">").append(spanish ? "Número de Aviso:" : "Notice Number:").append("</td>")
                .append("<td class=\"val\">").append(escOrDash(doc.noticeNumber())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(spanish ? "Fecha del Aviso:" : "Notice Date:").append("</td>")
                .append("<td class=\"val\">").append(XmlEscaper.escape(formatShortDate(doc.noticeDate()))).append("</td>")
                .append("<td class=\"label\">").append(spanish ? "Emitido Por:" : "Issued By:").append("</td>")
                .append("<td class=\"val\">").append(escOrDash(doc.issuerName())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(spanish ? "Estado del Aviso:" : "Notice Status:").append("</td>")
                .append("<td class=\"val\">").append(XmlEscaper.escape(statusLabel)).append("</td>")
                .append("<td class=\"label\">").append(spanish ? "Fecha de Finalización:" : "Finalized At:").append("</td>")
                .append("<td class=\"val\">").append(XmlEscaper.escape(formatUtc(doc.finalizedAt()))).append("</td>")
                .append("</tr>\n");
        if (!doc.snapshotSha256Hex().isBlank()) {
            sb.append("  <tr>")
                    .append("<td class=\"label\">").append(spanish ? "Resumen SHA-256:" : "Document SHA-256:").append("</td>")
                    .append("<td colspan=\"3\">").append(XmlEscaper.escape(doc.snapshotSha256Hex())).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("</table>\n");

        appendPwnElement(sb,
                spanish ? "1. Acción Propuesta o Rechazada por el Distrito"
                        : "1. Action Proposed or Refused by the District",
                doc.actionProposedOrRefused());
        appendPwnElement(sb,
                spanish ? "2. Explicación de por qué el Distrito Propone o Rechaza la Acción"
                        : "2. Explanation of Why the District Proposes or Refuses the Action",
                doc.explanation());
        appendPwnElement(sb,
                spanish ? "3. Procedimientos de Evaluación, Pruebas, Registros o Informes Utilizados como Base"
                        : "3. Evaluation Procedures, Assessments, Records, or Reports Used as a Basis",
                doc.evaluationBasis());
        appendPwnElement(sb,
                spanish ? "4. Otras Opciones Consideradas y Razones por las que Fueron Rechazadas"
                        : "4. Other Options Considered and Reasons Those Options Were Rejected",
                doc.otherOptionsConsidered());
        appendPwnElement(sb,
                spanish ? "5. Otros Factores Relevantes para la Propuesta o Rechazo del Distrito"
                        : "5. Other Factors Relevant to the District's Proposal or Refusal",
                doc.otherRelevantFactors());
        appendPwnElement(sb,
                spanish ? "6. Declaración de Garantías Procesales"
                        : "6. Procedural Safeguards Statement",
                doc.safeguardsStatement());
        appendPwnElement(sb,
                spanish ? "7. Fuentes de Contacto para Obtener Asistencia"
                        : "7. Sources for Parents to Contact for Assistance",
                doc.contactResources());

        sb.append("<div class=\"confidential-notice\">")
                .append(spanish
                        ? "Registro educativo confidencial. Emitido conforme a FERPA e IDEA (34 CFR 300.503); divulgar únicamente según lo permitido por la ley."
                        : "Confidential education record. Issued under FERPA and IDEA (34 CFR 300.503); release only as permitted by law.")
                .append("</div>\n");

        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    private static String buildGoalProgressXhtml(GoalProgressDocument doc, boolean spanish) {
        String title = spanish
                ? "Informe de Progreso de Metas (" + doc.planType() + ")"
                : doc.planType() + " Goal Progress Report";
        StringBuilder sb = new StringBuilder(4096);
        openSpecialProgramsXhtml(sb, title, spanish ? "es" : "en");
        appendSpecialProgramsMasthead(sb, doc.district(), spanish);

        sb.append("<div class=\"plan-title\">").append(XmlEscaper.escape(title)).append("</div>\n");

        StudentHeader student = doc.student();
        sb.append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(spanish ? "Estudiante:" : "Student:").append("</td>")
                .append("<td class=\"val\">").append(escOrDash(student.legalFullName())).append("</td>")
                .append("<td class=\"label\">").append(spanish ? "ID SIS / UIC:" : "SIS ID / UIC:").append("</td>")
                .append("<td class=\"val\">").append(escOrDash(student.sisId()))
                .append(" / ").append(escOrDash(student.stateUic())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(spanish ? "Fecha de Nacimiento / Grado:" : "Date of Birth / Grade:").append("</td>")
                .append("<td class=\"val\">").append(XmlEscaper.escape(formatShortDate(student.birthDate())))
                .append(" (").append(spanish ? "Grado " : "Grade ").append(escOrDash(student.gradeLevel())).append(")</td>")
                .append("<td class=\"label\">").append(spanish ? "Tipo de Plan:" : "Plan Type:").append("</td>")
                .append("<td class=\"val\">").append(escOrDash(doc.planType())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(spanish ? "Período de Calificaciones:" : "Grading Period:").append("</td>")
                .append("<td class=\"val\">").append(escOrDash(doc.gradingPeriodLabel())).append("</td>")
                .append("<td class=\"label\">").append(spanish ? "Fecha del Informe:" : "Reporting Date:").append("</td>")
                .append("<td class=\"val\">").append(XmlEscaper.escape(formatShortDate(doc.reportingDate()))).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(spanish ? "Administrador de Caso:" : "Case Manager:").append("</td>")
                .append("<td class=\"val\">").append(escOrDash(doc.caseManagerName())).append("</td>")
                .append("<td class=\"label\">").append(spanish ? "Metas Informadas:" : "Goals Reported:").append("</td>")
                .append("<td class=\"val\">").append(doc.goals().size()).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");

        sb.append("<div class=\"section-heading\">")
                .append(spanish ? "Resumen del Progreso de Metas Anuales" : "Annual Goal Progress Summary")
                .append("</div>\n");

        if (doc.goals().isEmpty()) {
            sb.append("<p>")
                    .append(spanish
                            ? "No se registraron entradas de progreso de metas para este período de calificaciones."
                            : "No goal progress entries recorded for this grading period.")
                    .append("</p>\n");
        } else {
            for (GoalProgressDocument.GoalProgressLine line : doc.goals()) {
                sb.append("<div class=\"goal-box\">\n")
                        .append("  <div class=\"goal-title\">")
                        .append(spanish ? "Meta " : "Goal ")
                        .append(line.goalNumber())
                        .append(" - ")
                        .append(XmlEscaper.escape(line.domain()))
                        .append("</div>\n");

                String progressText = formatProgressStatus(line.progressCode(), line.progressLabel());
                appendGoalFieldLine(sb, spanish ? "Progreso" : "Progress", progressText);
                appendGoalFieldLine(sb, spanish ? "Meta Anual Medible" : "Measurable Annual Goal", line.measurableGoalText());
                if (!line.masteryCriteria().isBlank()) {
                    appendGoalFieldLine(sb, spanish ? "Criterios de Dominio" : "Mastery Criteria", line.masteryCriteria());
                }
                if (!line.dataSummary().isBlank()) {
                    appendGoalFieldLine(sb, spanish ? "Resumen de Datos" : "Data Summary", line.dataSummary());
                }
                if (!line.benchmarksMetSummary().isBlank()) {
                    appendGoalFieldLine(sb, spanish ? "Objetivos Intermedios Cumplidos" : "Benchmarks Met", line.benchmarksMetSummary());
                }
                if (!line.narrative().isBlank()) {
                    appendGoalFieldLine(sb, spanish ? "Comentarios de Progreso" : "Progress Narrative", line.narrative());
                }
                sb.append("</div>\n");
            }
        }

        sb.append("<div class=\"confidential-notice\">")
                .append(spanish
                        ? "Registro educativo confidencial. Informe periódico de progreso del plan de apoyo distribuido por separado del boletín de calificaciones conforme a FERPA e IDEA."
                        : "Confidential education record. Periodic support-plan progress report distributed separately from report cards and transcripts under FERPA and IDEA.")
                .append("</div>\n");

        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    private static void openSpecialProgramsXhtml(StringBuilder sb, String title, String lang) {
        sb.append("<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"").append(lang).append("\">\n")
                .append("<head>\n")
                .append("  <meta http-equiv=\"Content-Type\" content=\"application/xhtml+xml; charset=UTF-8\" />\n")
                .append("  <title>").append(XmlEscaper.escape(title)).append("</title>\n")
                .append("  <link rel=\"stylesheet\" type=\"text/css\" href=\"").append(ACTIVE_PACK_CSS_URI).append("\" />\n")
                .append("</head>\n")
                .append("<body>\n");
    }

    private static void appendSpecialProgramsMasthead(StringBuilder sb, DistrictHeader district, boolean spanish) {
        sb.append("<div class=\"masthead-district\">").append(XmlEscaper.escape(district.districtName()));
        if (!district.stateDistrictCode().isBlank()) {
            sb.append(" &#160;|&#160; ")
                    .append(spanish ? "Código de Distrito: " : "District Code: ")
                    .append(XmlEscaper.escape(district.stateDistrictCode()));
        }
        sb.append("</div>\n");

        if (!district.schoolName().isBlank() || !district.buildingCode().isBlank()) {
            sb.append("<div class=\"masthead-school\">");
            if (!district.schoolName().isBlank()) {
                sb.append(XmlEscaper.escape(district.schoolName()));
            }
            if (!district.buildingCode().isBlank()) {
                if (!district.schoolName().isBlank()) {
                    sb.append(" &#160;|&#160; ");
                }
                sb.append(spanish ? "Código de Escuela: " : "Building Code: ")
                        .append(XmlEscaper.escape(district.buildingCode()));
            }
            if (!district.schoolAddress().isBlank()) {
                sb.append(" &#160;|&#160; ").append(XmlEscaper.escape(district.schoolAddress()));
            }
            if (!district.schoolPhone().isBlank()) {
                sb.append(" &#160;|&#160; ").append(XmlEscaper.escape(district.schoolPhone()));
            }
            sb.append("</div>\n");
        }
    }

    private static void appendPwnElement(StringBuilder sb, String heading, String content) {
        sb.append("<div class=\"section-heading\">").append(XmlEscaper.escape(heading)).append("</div>\n")
                .append("<div class=\"goal-box\">\n");
        String[] paragraphs = content.split("\\r?\\n");
        boolean wroteLine = false;
        for (String paragraph : paragraphs) {
            if (!paragraph.isBlank()) {
                sb.append("  <div class=\"goal-field\">").append(XmlEscaper.escape(paragraph.strip())).append("</div>\n");
                wroteLine = true;
            }
        }
        if (!wroteLine) {
            sb.append("  <div class=\"goal-field\">-</div>\n");
        }
        sb.append("</div>\n");
    }

    private static void appendGoalFieldLine(StringBuilder sb, String label, String value) {
        sb.append("  <div class=\"goal-field\"><strong>")
                .append(XmlEscaper.escape(label))
                .append(":</strong> ")
                .append(escOrDash(value))
                .append("</div>\n");
    }

    private static String formatProgressStatus(String progressCode, String progressLabel) {
        if (!progressCode.isBlank() && !progressLabel.isBlank()) {
            return progressCode + " - " + progressLabel;
        }
        if (!progressLabel.isBlank()) {
            return progressLabel;
        }
        if (!progressCode.isBlank()) {
            return progressCode;
        }
        return "-";
    }

    private static String formatShortDate(LocalDate date) {
        return date == null ? "-" : SHORT_DATE.format(date);
    }

    private static String formatUtc(Instant instant) {
        return instant == null ? "-" : UTC_TIMESTAMP.format(instant);
    }

    private static String escOrDash(String raw) {
        if (raw == null || raw.isBlank()) {
            return "-";
        }
        String escaped = XmlEscaper.escape(raw.strip());
        return escaped.isEmpty() ? "-" : escaped;
    }

    private record HomeroomGroup(String homeroomLabel, String schoolName, List<StudentSchedulePacketDocument.StudentScheduleCard> cards) {}

    private static String buildStudentSchedulePacketXhtml(StudentSchedulePacketDocument doc) {
        StringBuilder sb = new StringBuilder(8192);
        String title = doc.termLabel().isBlank()
                ? "Student Schedule Packet"
                : "Student Schedule Packet - " + doc.termLabel();
        openInlineStyledXhtml(sb, title, SCHEDULE_PACKET_CSS);

        List<StudentSchedulePacketDocument.StudentScheduleCard> students = doc.students();
        if (students.isEmpty()) {
            sb.append("<div class=\"page-sheet\">\n");
            appendSchedulePacketHeader(sb, doc.district().districtName(), doc.district().schoolName(), doc.schoolYearName(), doc.termLabel(), doc.generatedOn());
            sb.append("<div class=\"empty-note\">No student schedules selected for this packet.</div>\n");
            sb.append("</div>\n");
            sb.append("</body>\n</html>\n");
            return sb.toString();
        }

        boolean twoUp = doc.layoutMode() == StudentSchedulePacketDocument.LayoutMode.TWO_UP;
        boolean firstPage = true;

        if (doc.includeHomeroomDividers()) {
            List<HomeroomGroup> groups = partitionByConsecutiveHomeroom(students, doc.district().schoolName());
            for (HomeroomGroup group : groups) {
                appendHomeroomDividerPage(sb, doc, group, firstPage);
                firstPage = false;
                firstPage = appendScheduleCardsPages(sb, doc, group.cards(), twoUp, firstPage);
            }
        } else {
            appendScheduleCardsPages(sb, doc, students, twoUp, firstPage);
        }

        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    private static List<HomeroomGroup> partitionByConsecutiveHomeroom(
            List<StudentSchedulePacketDocument.StudentScheduleCard> students,
            String fallbackSchoolName) {
        List<HomeroomGroup> groups = new ArrayList<>();
        String currentHomeroom = null;
        String currentSchool = null;
        List<StudentSchedulePacketDocument.StudentScheduleCard> bucket = null;

        for (StudentSchedulePacketDocument.StudentScheduleCard card : students) {
            String hr = card.homeroomLabel().isBlank() ? "Unassigned" : card.homeroomLabel();
            if (currentHomeroom == null || !currentHomeroom.equals(hr)) {
                if (bucket != null) {
                    groups.add(new HomeroomGroup(currentHomeroom, currentSchool, bucket));
                }
                currentHomeroom = hr;
                currentSchool = !card.schoolName().isBlank() ? card.schoolName() : fallbackSchoolName;
                bucket = new ArrayList<>();
            } else if ((currentSchool == null || currentSchool.isBlank()) && !card.schoolName().isBlank()) {
                currentSchool = card.schoolName();
            }
            bucket.add(card);
        }
        if (bucket != null) {
            groups.add(new HomeroomGroup(currentHomeroom, currentSchool == null ? "" : currentSchool, bucket));
        }
        return groups;
    }

    private static void appendHomeroomDividerPage(
            StringBuilder sb,
            StudentSchedulePacketDocument doc,
            HomeroomGroup group,
            boolean firstPage) {
        sb.append("<div class=\"").append(firstPage ? "page-sheet" : "page-sheet page-break").append("\">\n");
        appendSchedulePacketHeader(sb, doc.district().districtName(), group.schoolName(), doc.schoolYearName(), doc.termLabel(), doc.generatedOn());

        int count = group.cards().size();
        String countLabel = count == 1 ? "1 Schedule" : count + " Schedules";
        String schoolDisplay = group.schoolName().isBlank() ? doc.district().districtName() : group.schoolName();

        sb.append("<div class=\"divider-banner\">\n")
                .append("  <div class=\"divider-kicker\">Homeroom Distribution Cover Sheet</div>\n")
                .append("  <div class=\"divider-title\">HOMEROOM PACKET &#183; ")
                .append(XmlEscaper.escape(group.homeroomLabel()))
                .append(" &#183; ")
                .append(XmlEscaper.escape(countLabel))
                .append(" &#183; ")
                .append(XmlEscaper.escape(schoolDisplay))
                .append("</div>\n")
                .append("  <div class=\"divider-meta\">");
        appendYearTermMeta(sb, doc.schoolYearName(), doc.termLabel());
        sb.append(" &#183; Generated ").append(XmlEscaper.escape(formatShortDate(doc.generatedOn())))
                .append(" &#183; Layout: ")
                .append(doc.layoutMode() == StudentSchedulePacketDocument.LayoutMode.TWO_UP ? "2-Up Half-Sheet" : "1 Per Page")
                .append("</div>\n")
                .append("</div>\n");

        sb.append("<table class=\"sched\">\n")
                .append("  <thead><tr>")
                .append("<th class=\"center\" style=\"width:9%;\">Issued</th>")
                .append("<th style=\"width:6%;\">#</th>")
                .append("<th style=\"width:33%;\">Student Name</th>")
                .append("<th style=\"width:18%;\">ID</th>")
                .append("<th style=\"width:10%;\">Grade</th>")
                .append("<th style=\"width:24%;\">Counselor</th>")
                .append("</tr></thead>\n")
                .append("  <tbody>\n");
        for (int i = 0; i < group.cards().size(); i++) {
            StudentSchedulePacketDocument.StudentScheduleCard card = group.cards().get(i);
            sb.append("    <tr>")
                    .append("<td class=\"center\"><span class=\"chk-box\">&#160;</span></td>")
                    .append("<td>").append(i + 1).append("</td>")
                    .append("<td><strong>").append(escOrDash(card.displayName())).append("</strong></td>")
                    .append("<td>").append(escOrDash(card.localId())).append("</td>")
                    .append("<td>").append(escOrDash(card.gradeLevel())).append("</td>")
                    .append("<td>").append(escOrDash(card.counselorName())).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n")
                .append("<div class=\"note-line\">Check each student as schedules are distributed during homeroom.</div>\n")
                .append("</div>\n");
    }

    private static boolean appendScheduleCardsPages(
            StringBuilder sb,
            StudentSchedulePacketDocument doc,
            List<StudentSchedulePacketDocument.StudentScheduleCard> cards,
            boolean twoUp,
            boolean firstPage) {
        if (!twoUp) {
            for (StudentSchedulePacketDocument.StudentScheduleCard card : cards) {
                sb.append("<div class=\"").append(firstPage ? "page-sheet" : "page-sheet page-break").append("\">\n");
                appendStudentScheduleCard(sb, doc, card, false);
                sb.append("</div>\n");
                firstPage = false;
            }
            return firstPage;
        }

        for (int i = 0; i < cards.size(); i += 2) {
            sb.append("<div class=\"").append(firstPage ? "page-sheet two-up" : "page-sheet two-up page-break").append("\">\n");
            appendStudentScheduleCard(sb, doc, cards.get(i), true);
            if (i + 1 < cards.size()) {
                sb.append("<div class=\"cut-divider\">&#8212; Cut Here &#8212;</div>\n");
                appendStudentScheduleCard(sb, doc, cards.get(i + 1), true);
            }
            sb.append("</div>\n");
            firstPage = false;
        }
        return firstPage;
    }

    private static void appendStudentScheduleCard(
            StringBuilder sb,
            StudentSchedulePacketDocument doc,
            StudentSchedulePacketDocument.StudentScheduleCard card,
            boolean compact) {
        String schoolName = !card.schoolName().isBlank() ? card.schoolName() : doc.district().schoolName();
        String idLabel = card.localIdLabel().isBlank() ? DEFAULT_LOCAL_ID_LABEL : card.localIdLabel();

        sb.append("<div class=\"card\">\n");
        appendSchedulePacketHeader(sb, doc.district().districtName(), schoolName, doc.schoolYearName(), doc.termLabel(), doc.generatedOn());

        sb.append("<table class=\"student-band\">\n  <tr>")
                .append("<td style=\"width:32%;\"><div class=\"sb-lbl\">Student</div><div class=\"sb-name\">")
                .append(escOrDash(card.displayName())).append("</div></td>")
                .append("<td style=\"width:18%;\"><div class=\"sb-lbl\">").append(XmlEscaper.escape(idLabel))
                .append("</div><div class=\"sb-val\">").append(escOrDash(card.localId())).append("</div></td>")
                .append("<td style=\"width:10%;\"><div class=\"sb-lbl\">Grade</div><div class=\"sb-val\">")
                .append(escOrDash(card.gradeLevel())).append("</div></td>");
        if (!card.counselorName().isBlank()) {
            sb.append("<td style=\"width:20%;\"><div class=\"sb-lbl\">Homeroom / Advisory</div><div class=\"sb-val\">")
                    .append(escOrDash(card.homeroomLabel())).append("</div></td>")
                    .append("<td style=\"width:20%;\"><div class=\"sb-lbl\">Counselor</div><div class=\"sb-val\">")
                    .append(XmlEscaper.escape(card.counselorName())).append("</div></td>");
        } else {
            sb.append("<td style=\"width:40%;\"><div class=\"sb-lbl\">Homeroom / Advisory</div><div class=\"sb-val\">")
                    .append(escOrDash(card.homeroomLabel())).append("</div></td>");
        }
        sb.append("</tr>\n</table>\n");

        if (doc.includeBusSummary() && (!card.amBusSummary().isBlank() || !card.pmBusSummary().isBlank())) {
            appendBusSummaryStrip(sb, card.amBusSummary(), card.pmBusSummary());
        }

        if (card.rows().isEmpty()) {
            sb.append("<div class=\"empty-note\">Schedule not yet assigned</div>\n");
        } else {
            sb.append("<table class=\"sched\">\n")
                    .append("  <thead><tr>")
                    .append("<th style=\"width:9%;\">Period</th>")
                    .append("<th style=\"width:16%;\">Time</th>")
                    .append("<th style=\"width:35%;\">Course</th>")
                    .append("<th style=\"width:20%;\">Teacher</th>")
                    .append("<th style=\"width:10%;\">Room</th>")
                    .append("<th style=\"width:10%;\">Days</th>")
                    .append("</tr></thead>\n")
                    .append("  <tbody>\n");
            for (StudentSchedulePacketDocument.ScheduleRow row : card.rows()) {
                sb.append("    <tr>")
                        .append("<td><strong>").append(escOrDash(row.periodLabel())).append("</strong></td>")
                        .append("<td>").append(escOrDash(row.timeRange())).append("</td>")
                        .append("<td>");
                appendCourseCell(sb, row);
                sb.append("</td>")
                        .append("<td>").append(escOrDash(row.teacherName())).append("</td>")
                        .append("<td>").append(escOrDash(row.room())).append("</td>")
                        .append("<td>").append(escOrDash(row.daysLabel())).append("</td>")
                        .append("</tr>\n");
            }
            sb.append("  </tbody>\n</table>\n");
        }

        sb.append("<div class=\"card-footer\">Student Schedule &#183; Generated ")
                .append(XmlEscaper.escape(formatShortDate(doc.generatedOn())))
                .append(compact ? " &#183; Half-Sheet Copy" : "")
                .append("</div>\n")
                .append("</div>\n");
    }

    private static void appendSchedulePacketHeader(
            StringBuilder sb,
            String districtName,
            String schoolName,
            String schoolYearName,
            String termLabel,
            LocalDate generatedOn) {
        sb.append("<table class=\"card-header-tbl\"><tr>\n")
                .append("  <td style=\"width:62%;\">")
                .append("<div class=\"hdr-district\">").append(XmlEscaper.escape(districtName)).append("</div>");
        if (schoolName != null && !schoolName.isBlank()) {
            sb.append("<div class=\"hdr-school\">").append(XmlEscaper.escape(schoolName)).append("</div>");
        }
        sb.append("</td>\n")
                .append("  <td class=\"hdr-right\" style=\"width:38%;\">")
                .append("<div class=\"hdr-term\">");
        appendYearTermMeta(sb, schoolYearName, termLabel);
        sb.append("</div>")
                .append("<div>Student Schedule &#183; ").append(XmlEscaper.escape(formatShortDate(generatedOn))).append("</div>")
                .append("</td>\n")
                .append("</tr></table>\n");
    }

    private static String buildFirstDaySheetXhtml(FirstDaySheetDocument doc) {
        StringBuilder sb = new StringBuilder(8192);
        String heading = doc.welcomeHeading().isBlank() ? DEFAULT_FIRST_DAY_HEADING : doc.welcomeHeading();
        openInlineStyledXhtml(sb, heading, FIRST_DAY_SHEET_CSS);

        List<FirstDaySheetDocument.FirstDayStudentCard> students = doc.students();
        if (students.isEmpty()) {
            sb.append("<div class=\"page-sheet\">\n");
            appendFirstDayMasthead(sb, doc, doc.district().schoolName(), heading);
            sb.append("<div class=\"empty-note\">No students selected for First Day Sheets.</div>\n");
            appendFirstDayFooter(sb, doc);
            sb.append("</div>\n</body>\n</html>\n");
            return sb.toString();
        }

        for (int i = 0; i < students.size(); i++) {
            FirstDaySheetDocument.FirstDayStudentCard card = students.get(i);
            sb.append("<div class=\"").append(i == 0 ? "page-sheet" : "page-sheet page-break").append("\">\n");

            String schoolName = !card.schoolName().isBlank() ? card.schoolName() : doc.district().schoolName();
            appendFirstDayMasthead(sb, doc, schoolName, heading);
            appendFirstDayEssentialsGrid(sb, card);

            if (doc.includeBusSummary() && (!card.amBusSummary().isBlank() || !card.pmBusSummary().isBlank())) {
                appendBusSummaryStrip(sb, card.amBusSummary(), card.pmBusSummary());
            }

            if (doc.includeSchedule()) {
                appendFirstDayScheduleSection(sb, card.rows());
            }

            if (doc.includeLoginGuide() || doc.includeAppBox()) {
                appendFirstDayOnboardingBand(sb, doc, card);
            }

            appendFirstDayFooter(sb, doc);
            sb.append("</div>\n");
        }

        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    private static void appendFirstDayMasthead(
            StringBuilder sb,
            FirstDaySheetDocument doc,
            String schoolName,
            String heading) {
        sb.append("<table class=\"card-header-tbl\"><tr>\n")
                .append("  <td style=\"width:64%;\">")
                .append("<div class=\"hdr-district\">").append(XmlEscaper.escape(doc.district().districtName())).append("</div>");
        if (schoolName != null && !schoolName.isBlank()) {
            sb.append("<div class=\"hdr-school\">").append(XmlEscaper.escape(schoolName)).append("</div>");
        }
        sb.append("</td>\n")
                .append("  <td class=\"hdr-right\" style=\"width:36%;\">")
                .append("<div class=\"hdr-term\">");
        appendYearTermMeta(sb, doc.schoolYearName(), doc.termLabel());
        sb.append("</div>")
                .append("<div>Generated ").append(XmlEscaper.escape(formatShortDate(doc.generatedOn()))).append("</div>")
                .append("</td>\n")
                .append("</tr></table>\n");

        sb.append("<div class=\"welcome-banner\">\n")
                .append("  <div class=\"welcome-title\">").append(XmlEscaper.escape(heading)).append("</div>\n");
        if (!doc.welcomeMessage().isBlank()) {
            String[] lines = doc.welcomeMessage().split("\\r?\\n");
            for (String line : lines) {
                if (!line.isBlank()) {
                    sb.append("  <div class=\"welcome-msg\">").append(XmlEscaper.escape(line.strip())).append("</div>\n");
                }
            }
        }
        sb.append("</div>\n");
    }

    private static void appendFirstDayEssentialsGrid(
            StringBuilder sb,
            FirstDaySheetDocument.FirstDayStudentCard card) {
        String idLabel = card.localIdLabel().isBlank() ? DEFAULT_LOCAL_ID_LABEL : card.localIdLabel();
        String homeroomDisplay = card.homeroomLabel();
        if (homeroomDisplay.isBlank() && !card.rows().isEmpty()) {
            StudentSchedulePacketDocument.ScheduleRow firstRow = card.rows().get(0);
            StringBuilder fallback = new StringBuilder();
            if (!firstRow.periodLabel().isBlank()) {
                fallback.append("Per ").append(firstRow.periodLabel());
            }
            if (!firstRow.room().isBlank()) {
                if (!fallback.isEmpty()) {
                    fallback.append(" - ");
                }
                fallback.append("Rm ").append(firstRow.room());
            }
            homeroomDisplay = fallback.toString();
        }

        sb.append("<table class=\"essentials-grid\">\n  <tr>")
                .append("<td style=\"width:30%;\"><div class=\"sb-lbl\">Student</div><div class=\"sb-name\">")
                .append(escOrDash(card.displayName())).append("</div></td>")
                .append("<td style=\"width:24%;\"><div class=\"sb-lbl\">Grade &amp; ").append(XmlEscaper.escape(idLabel))
                .append("</div><div class=\"sb-val\">Grade ").append(escOrDash(card.gradeLevel()))
                .append(" &#183; ").append(escOrDash(card.localId())).append("</div></td>")
                .append("<td style=\"width:23%;\"><div class=\"sb-lbl\">Homeroom / 1st Period</div><div class=\"sb-val\">")
                .append(escOrDash(homeroomDisplay)).append("</div></td>")
                .append("<td style=\"width:23%;\"><div class=\"sb-lbl\">Counselor</div><div class=\"sb-val\">")
                .append(escOrDash(card.counselorName())).append("</div></td>")
                .append("</tr>\n</table>\n");
    }

    private static void appendFirstDayScheduleSection(
            StringBuilder sb,
            List<StudentSchedulePacketDocument.ScheduleRow> rows) {
        sb.append("<div class=\"sec-bar\">Daily Class Schedule</div>\n");
        if (rows.isEmpty()) {
            sb.append("<div class=\"empty-note\">Schedule not yet assigned</div>\n");
            return;
        }
        sb.append("<table class=\"sched\">\n")
                .append("  <thead><tr>")
                .append("<th style=\"width:10%;\">Period</th>")
                .append("<th style=\"width:18%;\">Time</th>")
                .append("<th style=\"width:36%;\">Course</th>")
                .append("<th style=\"width:22%;\">Teacher</th>")
                .append("<th style=\"width:14%;\">Room</th>")
                .append("</tr></thead>\n")
                .append("  <tbody>\n");
        for (StudentSchedulePacketDocument.ScheduleRow row : rows) {
            sb.append("    <tr>")
                    .append("<td><strong>").append(escOrDash(row.periodLabel())).append("</strong></td>")
                    .append("<td>").append(escOrDash(row.timeRange()));
            if (!row.daysLabel().isBlank()) {
                sb.append(" <span class=\"course-sec\">(").append(XmlEscaper.escape(row.daysLabel())).append(")</span>");
            }
            sb.append("</td>")
                    .append("<td>");
            appendCourseCell(sb, row);
            sb.append("</td>")
                    .append("<td>").append(escOrDash(row.teacherName())).append("</td>")
                    .append("<td>").append(escOrDash(row.room())).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendFirstDayOnboardingBand(
            StringBuilder sb,
            FirstDaySheetDocument doc,
            FirstDaySheetDocument.FirstDayStudentCard card) {
        boolean left = doc.includeLoginGuide();
        boolean right = doc.includeAppBox();

        sb.append("<table class=\"onboard-grid\"><tr>\n");
        if (left) {
            String width = right ? "55%" : "100%";
            sb.append("  <td class=\"onboard-col\" style=\"width:").append(width).append(";\">\n")
                    .append("    <div class=\"onboard-box\">\n")
                    .append("      <div class=\"onboard-hdr\">How to Log In to the Portal</div>\n")
                    .append("      <div class=\"onboard-body\">\n")
                    .append("        <div class=\"callout-strip\">\n")
                    .append("          <div class=\"callout-lbl\">Portal Address</div>\n")
                    .append("          <div class=\"callout-url\">")
                    .append(doc.portalUrl().isBlank()
                            ? "Ask your school front desk for your district portal address"
                            : XmlEscaper.escape(doc.portalUrl()))
                    .append("</div>\n")
                    .append("        </div>\n")
                    .append("        <div class=\"callout-strip\">\n")
                    .append("          <div class=\"callout-lbl\">Student Sign-In Account</div>\n");
            if (card.portalProvisioned() && !card.portalEmail().isBlank()) {
                sb.append("          <div class=\"callout-val\"><strong>").append(XmlEscaper.escape(card.portalEmail())).append("</strong></div>\n");
            } else {
                sb.append("          <div class=\"callout-pending\">Your student account will be activated soon &#8212; use your school email once issued</div>\n");
            }
            sb.append("        </div>\n")
                    .append("        <table class=\"steps-tbl\">\n")
                    .append("          <tr><td class=\"step-num\">1.</td><td>Open the portal address above on any phone, Chromebook, or computer.</td></tr>\n")
                    .append("          <tr><td class=\"step-num\">2.</td><td>Enter your school email (students) or parent/guardian email (families).</td></tr>\n")
                    .append("          <tr><td class=\"step-num\">3.</td><td>Enter the 6-digit sign-in code emailed to you.</td></tr>\n")
                    .append("          <tr><td class=\"step-num\">4.</td><td>Optional: Turn on a Passkey (Face ID, Touch ID, or device PIN) in Account Settings for 1-tap login.</td></tr>\n")
                    .append("        </table>\n")
                    .append("      </div>\n")
                    .append("    </div>\n")
                    .append("  </td>\n");
        }
        if (left && right) {
            sb.append("  <td class=\"onboard-gap\" style=\"width:2%;\">&#160;</td>\n");
        }
        if (right) {
            String width = left ? "43%" : "100%";
            String appTitle = doc.appBoxTitle().isBlank() ? DEFAULT_APP_BOX_TITLE : doc.appBoxTitle();
            String appMsg = doc.appBoxMessage().isBlank() ? DEFAULT_APP_BOX_MESSAGE : doc.appBoxMessage();
            sb.append("  <td class=\"onboard-col\" style=\"width:").append(width).append(";\">\n")
                    .append("    <div class=\"onboard-box\">\n")
                    .append("      <div class=\"onboard-hdr\">Get the Mobile App</div>\n")
                    .append("      <div class=\"onboard-body\">\n")
                    .append("        <div class=\"app-title\">").append(XmlEscaper.escape(appTitle)).append("</div>\n")
                    .append("        <div class=\"app-msg\">").append(XmlEscaper.escape(appMsg)).append("</div>\n")
                    .append("        <div class=\"store-badge\"><span class=\"badge-name\">iOS App Store</span> &#183; <span class=\"badge-tag\">Coming Soon</span></div>\n")
                    .append("        <div class=\"store-badge\"><span class=\"badge-name\">Google Play</span> &#183; <span class=\"badge-tag\">Coming Soon</span></div>\n");
            if (!doc.portalUrl().isBlank()) {
                sb.append("        <div class=\"bookmark-box\">\n")
                        .append("          <div class=\"callout-lbl\">Portal Bookmark</div>\n")
                        .append("          <div class=\"bookmark-url\">").append(XmlEscaper.escape(doc.portalUrl())).append("</div>\n")
                        .append("        </div>\n");
            }
            sb.append("      </div>\n")
                    .append("    </div>\n")
                    .append("  </td>\n");
        }
        sb.append("</tr></table>\n");
    }

    private static void appendFirstDayFooter(StringBuilder sb, FirstDaySheetDocument doc) {
        String phone = !doc.schoolPhone().isBlank() ? doc.schoolPhone() : doc.district().schoolPhone();
        sb.append("<div class=\"sheet-footer\">\n")
                .append("  <div class=\"footer-contacts\">");
        boolean wrotePart = false;
        if (!phone.isBlank()) {
            sb.append("<strong>School Phone:</strong> ").append(XmlEscaper.escape(phone));
            wrotePart = true;
        }
        if (!doc.attendanceLine().isBlank()) {
            if (wrotePart) {
                sb.append(" &#183; ");
            }
            sb.append("<strong>Attendance Line:</strong> ").append(XmlEscaper.escape(doc.attendanceLine()));
            wrotePart = true;
        }
        if (wrotePart) {
            sb.append(" &#183; ");
        }
        sb.append("<strong>Generated:</strong> ").append(XmlEscaper.escape(formatShortDate(doc.generatedOn())))
                .append("</div>\n")
                .append("  <div class=\"privacy-note\">No confidential medical, special program, or meal status information is printed on this sheet.</div>\n")
                .append("</div>\n");
    }

    private static void appendBusSummaryStrip(StringBuilder sb, String amBus, String pmBus) {
        sb.append("<div class=\"bus-strip\"><span class=\"bus-label\">Transportation:</span> ");
        if (!amBus.isBlank()) {
            sb.append("<strong>AM Bus:</strong> ").append(XmlEscaper.escape(amBus));
        }
        if (!amBus.isBlank() && !pmBus.isBlank()) {
            sb.append(" &#183; ");
        }
        if (!pmBus.isBlank()) {
            sb.append("<strong>PM Bus:</strong> ").append(XmlEscaper.escape(pmBus));
        }
        sb.append("</div>\n");
    }

    private static void appendCourseCell(StringBuilder sb, StudentSchedulePacketDocument.ScheduleRow row) {
        boolean wroteCode = false;
        if (!row.courseCode().isBlank()) {
            sb.append("<span class=\"course-code\">").append(XmlEscaper.escape(row.courseCode())).append("</span>");
            wroteCode = true;
        }
        if (!row.courseTitle().isBlank()) {
            if (wroteCode) {
                sb.append(" &#183; ");
            }
            sb.append(XmlEscaper.escape(row.courseTitle()));
        } else if (!wroteCode) {
            sb.append("-");
        }
        if (!row.sectionNumber().isBlank()) {
            sb.append(" <span class=\"course-sec\">(Sec ").append(XmlEscaper.escape(row.sectionNumber())).append(")</span>");
        }
    }

    private static void appendYearTermMeta(StringBuilder sb, String schoolYearName, String termLabel) {
        boolean hasYear = schoolYearName != null && !schoolYearName.isBlank();
        boolean hasTerm = termLabel != null && !termLabel.isBlank();
        if (hasYear) {
            sb.append(XmlEscaper.escape(schoolYearName));
        }
        if (hasYear && hasTerm) {
            sb.append(" &#183; ");
        }
        if (hasTerm) {
            sb.append(XmlEscaper.escape(termLabel));
        }
        if (!hasYear && !hasTerm) {
            sb.append("Current Term");
        }
    }

    private static void openInlineStyledXhtml(StringBuilder sb, String title, String inlineCss) {
        sb.append("<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"en\">\n")
                .append("<head>\n")
                .append("  <meta http-equiv=\"Content-Type\" content=\"application/xhtml+xml; charset=UTF-8\" />\n")
                .append("  <title>").append(XmlEscaper.escape(title)).append("</title>\n")
                .append("  <style type=\"text/css\">\n")
                .append(inlineCss)
                .append("  </style>\n")
                .append("</head>\n")
                .append("<body>\n");
    }

    private static final String SCHEDULE_PACKET_CSS = """
            @page { size: letter portrait; margin: 0.45in; }
            body { font-family: "Hydrogen Sans", "Liberation Sans", sans-serif; font-size: 8.5pt; line-height: 1.3; color: #111827; margin: 0; padding: 0; }
            .page-sheet { width: 100%; }
            .page-break { page-break-before: always; }
            .card { width: 100%; }
            .card-header-tbl { width: 100%; border-collapse: collapse; border-bottom: 1.5pt solid #111827; margin-bottom: 6pt; }
            .card-header-tbl td { vertical-align: bottom; padding: 0 0 4pt 0; }
            .hdr-district { font-size: 8pt; font-weight: bold; text-transform: uppercase; color: #334155; }
            .hdr-school { font-size: 11pt; font-weight: bold; color: #111827; }
            .hdr-right { text-align: right; font-size: 7.8pt; color: #334155; }
            .hdr-term { font-size: 9pt; font-weight: bold; color: #111827; }
            .divider-banner { border: 1.5pt solid #111827; background-color: #f1f5f9; padding: 8pt 10pt; margin: 6pt 0 8pt 0; }
            .divider-kicker { font-size: 7.2pt; font-weight: bold; text-transform: uppercase; color: #334155; margin-bottom: 2pt; }
            .divider-title { font-size: 12.5pt; font-weight: bold; color: #111827; }
            .divider-meta { font-size: 8pt; color: #334155; margin-top: 3pt; }
            .chk-box { display: inline-block; width: 8pt; height: 8pt; border: 0.75pt solid #111827; }
            .student-band { width: 100%; border-collapse: collapse; margin-bottom: 6pt; }
            .student-band td { border: 0.6pt solid #475569; padding: 4pt 6pt; vertical-align: top; }
            .sb-lbl { font-size: 6.6pt; font-weight: bold; text-transform: uppercase; color: #475569; }
            .sb-val { font-size: 8.6pt; font-weight: bold; color: #111827; margin-top: 1pt; }
            .sb-name { font-size: 10.8pt; font-weight: bold; color: #111827; margin-top: 1pt; }
            .bus-strip { border: 0.6pt solid #475569; background-color: #f8fafc; padding: 3.5pt 6pt; margin-bottom: 6pt; font-size: 8pt; }
            .bus-label { font-weight: bold; text-transform: uppercase; font-size: 7pt; color: #334155; }
            table.sched { width: 100%; border-collapse: collapse; margin-bottom: 6pt; }
            table.sched thead { display: table-header-group; }
            table.sched tr { page-break-inside: avoid; }
            table.sched th { background-color: #e2e8f0; color: #111827; font-weight: bold; font-size: 7.4pt; text-transform: uppercase; text-align: left; padding: 3.5pt 5pt; border: 0.6pt solid #475569; }
            table.sched td { font-size: 8pt; padding: 3.5pt 5pt; border: 0.5pt solid #94a3b8; vertical-align: top; }
            .course-code { font-weight: bold; color: #111827; }
            .course-sec { font-size: 7pt; color: #475569; }
            .empty-note { border: 0.6pt solid #64748b; background-color: #f8fafc; padding: 8pt 10pt; font-size: 8.5pt; font-style: italic; color: #334155; margin-bottom: 6pt; }
            .card-footer { border-top: 0.5pt solid #94a3b8; padding-top: 3pt; font-size: 7pt; color: #475569; }
            .cut-divider { border-top: 1pt dashed #475569; margin: 10pt 0 9pt 0; text-align: center; padding-top: 2pt; font-size: 6.5pt; text-transform: uppercase; color: #64748b; }
            .note-line { font-size: 7.5pt; color: #475569; margin-top: 6pt; }
            .center { text-align: center; }
            .two-up .card-header-tbl { margin-bottom: 3.5pt; }
            .two-up .card-header-tbl td { padding: 0 0 2.5pt 0; }
            .two-up .hdr-district { font-size: 7pt; }
            .two-up .hdr-school { font-size: 9.2pt; }
            .two-up .hdr-term { font-size: 8pt; }
            .two-up .hdr-right { font-size: 7pt; }
            .two-up .student-band { margin-bottom: 3.5pt; }
            .two-up .student-band td { padding: 2.5pt 4.5pt; }
            .two-up .sb-lbl { font-size: 6pt; }
            .two-up .sb-val { font-size: 7.8pt; }
            .two-up .sb-name { font-size: 9.2pt; }
            .two-up .bus-strip { padding: 2.5pt 4.5pt; margin-bottom: 3.5pt; font-size: 7.2pt; }
            .two-up table.sched { margin-bottom: 3.5pt; }
            .two-up table.sched th { font-size: 6.8pt; padding: 2pt 3.5pt; }
            .two-up table.sched td { font-size: 7.2pt; padding: 2pt 3.5pt; }
            .two-up .empty-note { padding: 5pt 7pt; font-size: 7.5pt; margin-bottom: 3.5pt; }
            .two-up .card-footer { padding-top: 2pt; font-size: 6.5pt; }
            """;

    private static final String FIRST_DAY_SHEET_CSS = """
            @page { size: letter portrait; margin: 0.45in; }
            body { font-family: "Hydrogen Sans", "Liberation Sans", sans-serif; font-size: 8.3pt; line-height: 1.3; color: #111827; margin: 0; padding: 0; }
            .page-sheet { width: 100%; }
            .page-break { page-break-before: always; }
            .card-header-tbl { width: 100%; border-collapse: collapse; margin-bottom: 5pt; }
            .card-header-tbl td { vertical-align: bottom; padding: 0 0 3pt 0; }
            .hdr-district { font-size: 8pt; font-weight: bold; text-transform: uppercase; color: #334155; }
            .hdr-school { font-size: 11.5pt; font-weight: bold; color: #111827; }
            .hdr-right { text-align: right; font-size: 7.5pt; color: #334155; }
            .hdr-term { font-size: 9pt; font-weight: bold; color: #111827; }
            .welcome-banner { border: 1.5pt solid #111827; background-color: #f1f5f9; padding: 6pt 9pt; margin-bottom: 6pt; }
            .welcome-title { font-size: 12.5pt; font-weight: bold; color: #111827; }
            .welcome-msg { font-size: 8.2pt; color: #1f2937; margin-top: 3pt; }
            .essentials-grid { width: 100%; border-collapse: collapse; table-layout: fixed; margin-bottom: 6pt; }
            .essentials-grid td { border: 0.6pt solid #475569; padding: 4pt 6pt; vertical-align: top; }
            .sb-lbl { font-size: 6.5pt; font-weight: bold; text-transform: uppercase; color: #475569; }
            .sb-val { font-size: 8.4pt; font-weight: bold; color: #111827; margin-top: 1pt; }
            .sb-name { font-size: 10.5pt; font-weight: bold; color: #111827; margin-top: 1pt; }
            .bus-strip { border: 0.6pt solid #475569; background-color: #f8fafc; padding: 3.5pt 6pt; margin-bottom: 6pt; font-size: 8pt; }
            .bus-label { font-weight: bold; text-transform: uppercase; font-size: 7pt; color: #334155; }
            .sec-bar { font-size: 8pt; font-weight: bold; text-transform: uppercase; color: #111827; border-bottom: 1pt solid #111827; padding-bottom: 2pt; margin: 4pt 0 4pt 0; }
            table.sched { width: 100%; border-collapse: collapse; margin-bottom: 7pt; }
            table.sched thead { display: table-header-group; }
            table.sched tr { page-break-inside: avoid; }
            table.sched th { background-color: #e2e8f0; color: #111827; font-weight: bold; font-size: 7.2pt; text-transform: uppercase; text-align: left; padding: 3pt 4.5pt; border: 0.6pt solid #475569; }
            table.sched td { font-size: 7.8pt; padding: 3pt 4.5pt; border: 0.5pt solid #94a3b8; vertical-align: top; }
            .course-code { font-weight: bold; color: #111827; }
            .course-sec { font-size: 6.9pt; color: #475569; }
            .empty-note { border: 0.6pt solid #64748b; background-color: #f8fafc; padding: 7pt 9pt; font-size: 8.2pt; font-style: italic; color: #334155; margin-bottom: 7pt; }
            .onboard-grid { width: 100%; border-collapse: collapse; table-layout: fixed; margin-bottom: 7pt; }
            .onboard-col { vertical-align: top; padding: 0; }
            .onboard-gap { padding: 0; }
            .onboard-box { border: 1pt solid #111827; }
            .onboard-hdr { background-color: #111827; color: #ffffff; font-size: 7.6pt; font-weight: bold; text-transform: uppercase; padding: 3.5pt 6pt; }
            .onboard-body { padding: 6pt 7pt; }
            .callout-strip { border: 0.6pt solid #64748b; background-color: #f8fafc; padding: 4pt 6pt; margin-bottom: 5pt; }
            .callout-lbl { font-size: 6.4pt; font-weight: bold; text-transform: uppercase; color: #475569; }
            .callout-url { font-size: 8.6pt; font-weight: bold; color: #111827; margin-top: 1pt; word-wrap: break-word; }
            .callout-val { font-size: 8.2pt; color: #111827; margin-top: 1pt; word-wrap: break-word; }
            .callout-pending { font-size: 7.6pt; font-style: italic; color: #334155; margin-top: 1pt; }
            table.steps-tbl { width: 100%; border-collapse: collapse; }
            table.steps-tbl td { font-size: 7.6pt; padding: 2pt 2pt 2pt 0; vertical-align: top; color: #1f2937; }
            table.steps-tbl td.step-num { width: 14pt; font-weight: bold; color: #111827; }
            .app-title { font-size: 9pt; font-weight: bold; color: #111827; margin-bottom: 3pt; }
            .app-msg { font-size: 7.6pt; color: #1f2937; margin-bottom: 6pt; }
            .store-badge { border: 1pt solid #111827; background-color: #f8fafc; padding: 3.5pt 6pt; margin-bottom: 4pt; font-size: 7.6pt; }
            .badge-name { font-weight: bold; color: #111827; }
            .badge-tag { font-weight: bold; text-transform: uppercase; font-size: 6.8pt; color: #334155; }
            .bookmark-box { border: 0.6pt dashed #475569; padding: 4pt 6pt; margin-top: 5pt; }
            .bookmark-url { font-size: 7.8pt; font-weight: bold; color: #111827; margin-top: 1pt; word-wrap: break-word; }
            .sheet-footer { border-top: 1pt solid #111827; padding-top: 4pt; margin-top: 4pt; }
            .footer-contacts { font-size: 7.6pt; color: #1f2937; }
            .privacy-note { font-size: 7pt; font-style: italic; color: #475569; margin-top: 2pt; }
            """;
}
