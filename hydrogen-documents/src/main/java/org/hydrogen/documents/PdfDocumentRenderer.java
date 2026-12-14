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
}
