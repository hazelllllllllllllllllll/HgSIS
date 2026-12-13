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
    private static final byte[] EMBEDDED_FONT_BYTES = loadEmbeddedFontBytes();
    private static final CmapLookup EMBEDDED_FONT_CMAP = loadEmbeddedFontCmap(EMBEDDED_FONT_BYTES);
    private static final int MAX_RESOURCE_BYTES = 512 * 1024;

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
}
