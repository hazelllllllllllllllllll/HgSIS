package org.hydrogen.documents;

import com.openhtmltopdf.extend.FSStream;
import com.openhtmltopdf.extend.FSStreamFactory;
import com.openhtmltopdf.extend.FSUriResolver;
import com.openhtmltopdf.outputdevice.helper.ExternalResourceControlPriority;
import com.openhtmltopdf.outputdevice.helper.ExternalResourceType;
import com.openhtmltopdf.pdfboxout.PdfBoxRenderer;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import com.openhtmltopdf.util.XRLog;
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
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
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
    private static final String CLASSPATH_URI_PREFIX = "hydrogen://classpath/org/hydrogen/documents/";
    private static final String TABULAR_REPORT_CSS = "/org/hydrogen/documents/css/tabular-report.css";
    private static final int MAX_RESOURCE_BYTES = 512 * 1024;

    private static final Set<String> BLOCKED_PROTOCOLS = Set.of(
            "http", "https", "file", "ftp", "jar", "jrt", "netdoc", "data"
    );

    private static final HydrogenDocumentTemplatePack DEFAULT_PACK = new HydrogenDocumentTemplatePack();

    static {
        XRLog.setLoggingEnabled(false);
    }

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

    private static final FSStreamFactory REFUSED_STREAM_FACTORY = uri -> EMPTY_REFUSED_STREAM;

    private static final BiPredicate<String, ExternalResourceType> INTERNAL_RESOURCE_GUARD =
            (uri, type) -> isAllowedInternalUri(uri);

    private static final FSUriResolver FAIL_CLOSED_URI_RESOLVER = (baseUri, uri) -> {
        if (uri == null || uri.isBlank()) {
            return null;
        }
        String trimmed = uri.strip();
        if (containsPathTraversalOrIllegalChars(trimmed)) {
            return null;
        }
        if (ACTIVE_PACK_CSS_URI.equals(trimmed) || trimmed.startsWith(CLASSPATH_URI_PREFIX)) {
            return trimmed;
        }
        if (trimmed.startsWith("/org/hydrogen/documents/")) {
            return "hydrogen://classpath" + trimmed;
        }
        return null;
    };

    private final DocumentTemplatePack templatePack;
    private final OfficialTranscriptTemplate officialTranscriptTemplate = new OfficialTranscriptTemplate();
    private final UnofficialTranscriptTemplate unofficialTranscriptTemplate = new UnofficialTranscriptTemplate();
    private final ReportCardTemplate reportCardTemplate = new ReportCardTemplate();
    private final IepPlanTemplate iepPlanTemplate = new IepPlanTemplate();
    private final TabularReportTemplate tabularReportTemplate = new TabularReportTemplate();

    public PdfDocumentRenderer() {
        this(DEFAULT_PACK);
    }

    public PdfDocumentRenderer(DocumentTemplatePack templatePack) {
        this.templatePack = Objects.requireNonNull(templatePack, "templatePack");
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
        ByteArrayOutputStream output = new ByteArrayOutputStream(16 * 1024);

        PdfRendererBuilder builder = new PdfRendererBuilder();
        builder.useFastMode();
        builder.withProducer(METADATA_IDENTITY);
        builder.withDiagnosticConsumer(diagnostic -> {
            // Suppress console log noise when malicious external resources are intentionally denied.
        });
        builder.useExternalResourceAccessControl(
                INTERNAL_RESOURCE_GUARD,
                ExternalResourceControlPriority.RUN_BEFORE_RESOLVING_URI
        );
        builder.useExternalResourceAccessControl(
                INTERNAL_RESOURCE_GUARD,
                ExternalResourceControlPriority.RUN_AFTER_RESOLVING_URI
        );
        builder.useUriResolver(FAIL_CLOSED_URI_RESOLVER);
        builder.useHttpStreamImplementation(REFUSED_STREAM_FACTORY);
        builder.useProtocolsStreamImplementation(REFUSED_STREAM_FACTORY, BLOCKED_PROTOCOLS);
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
        Optional<DocumentTemplate> custom = templatePack.templates().stream()
                .filter(t -> t.kind() == kind)
                .findFirst();
        if (custom.isPresent()) {
            return loadVerifiedClasspathCss(templatePack.getClass(), custom.get().styleSheet());
        }
        DocumentTemplate fallback = DEFAULT_PACK.templates().stream()
                .filter(t -> t.kind() == kind)
                .findFirst()
                .orElseThrow(() -> new DocumentRenderException("No default template registered for " + kind));
        return loadVerifiedClasspathCss(HydrogenDocumentTemplatePack.class, fallback.styleSheet());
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
            if (uri.startsWith(CLASSPATH_URI_PREFIX)) {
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
        return ACTIVE_PACK_CSS_URI.equals(uri) || uri.startsWith(CLASSPATH_URI_PREFIX);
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
