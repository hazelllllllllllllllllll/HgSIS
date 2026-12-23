package org.hydrogen.documents;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentCatalog;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.common.PDMetadata;
import org.apache.pdfbox.pdmodel.documentinterchange.logicalstructure.PDMarkInfo;
import org.apache.pdfbox.pdmodel.documentinterchange.logicalstructure.PDStructureTreeRoot;
import org.apache.pdfbox.pdmodel.interactive.viewerpreferences.PDViewerPreferences;

/**
 * PDF/UA-1 (ISO 14289-1) accessibility metadata stamper and verifier for rendered {@link PDDocument}
 * instances.
 *
 * <p>Guarantees every emitted PDF carries:
 * <ul>
 *   <li>Sanitized document info ({@code Creator} and {@code Producer} equal {@code "Hydrogen SIS"},
 *       no OS username or host filesystem path leakage, blank {@code Author});</li>
 *   <li>{@code /StructTreeRoot} logical structure tree;</li>
 *   <li>{@code /MarkInfo /Marked true};</li>
 *   <li>BCP-47 {@code /Lang} on the document catalog ({@code en-US}, {@code es}, {@code ar}, {@code bn});</li>
 *   <li>{@code /ViewerPreferences /DisplayDocTitle true} and reading direction ({@code R2L} for RTL);</li>
 *   <li>Sanitized XMP packet declaring {@code pdfuaid:part=1} and the PDF/UA-1 extension schema.</li>
 * </ul>
 */
public final class PdfUaTagger {

    public static final String METADATA_IDENTITY = "Hydrogen SIS";
    public static final String PDF_UA_NAMESPACE = "http://www.aiim.org/pdfua/ns/id/";

    private PdfUaTagger() {}

    /**
     * Stamps sanitized document information and PDF/UA-1 catalog structures/XMP onto {@code pdDoc}.
     */
    public static void applyPdfUaMetadata(
            PDDocument pdDoc,
            String sanitizedTitle,
            String languageCode,
            boolean rtl) throws IOException {
        Objects.requireNonNull(pdDoc, "pdDoc");

        String cleanTitle = sanitizedTitle == null
                ? ""
                : XmlEscaper.stripIllegalXml10Chars(sanitizedTitle).strip();
        String bcp47Lang = MultilingualFontRegistry.toBcp47Tag(languageCode);

        // 1. Sanitize Document Information dictionary (zero OS username / host path leakage).
        PDDocumentInformation cleanInfo = new PDDocumentInformation();
        cleanInfo.setTitle(cleanTitle);
        cleanInfo.setCreator(METADATA_IDENTITY);
        cleanInfo.setProducer(METADATA_IDENTITY);
        pdDoc.setDocumentInformation(cleanInfo);

        PDDocumentCatalog catalog = pdDoc.getDocumentCatalog();
        if (catalog == null) {
            return;
        }

        // 2. Ensure /StructTreeRoot exists (populated by OpenHTMLtoPDF usePdfUaAccessbility(true)).
        if (catalog.getStructureTreeRoot() == null) {
            catalog.setStructureTreeRoot(new PDStructureTreeRoot());
        }

        // 3. Ensure /MarkInfo /Marked true.
        PDMarkInfo markInfo = catalog.getMarkInfo();
        if (markInfo == null) {
            markInfo = new PDMarkInfo();
        }
        markInfo.setMarked(true);
        catalog.setMarkInfo(markInfo);

        // 4. Stamp BCP-47 /Lang on catalog.
        catalog.setLanguage(bcp47Lang);

        // 5. Stamp /ViewerPreferences /DisplayDocTitle true and reading direction.
        PDViewerPreferences viewerPrefs = catalog.getViewerPreferences();
        if (viewerPrefs == null) {
            viewerPrefs = new PDViewerPreferences(new COSDictionary());
        }
        viewerPrefs.setDisplayDocTitle(true);
        viewerPrefs.setReadingDirection(
                rtl ? PDViewerPreferences.READING_DIRECTION.R2L : PDViewerPreferences.READING_DIRECTION.L2R);
        catalog.setViewerPreferences(viewerPrefs);

        // 6. Stamp clean UTF-8 XMP metadata packet with pdfuaid:part = 1 and sanitized creator/producer.
        byte[] xmpBytes = buildSanitizedPdfUaXmp(cleanTitle).getBytes(StandardCharsets.UTF_8);
        PDMetadata metadata = new PDMetadata(pdDoc);
        metadata.importXMPMetadata(xmpBytes);
        catalog.setMetadata(metadata);
    }

    /**
     * Inspects a loaded {@link PDDocument} for all required PDF/UA-1 catalog, metadata, and hygiene markers.
     */
    public static PdfUaInspection inspect(PDDocument pdDoc) throws IOException {
        Objects.requireNonNull(pdDoc, "pdDoc");
        PDDocumentCatalog catalog = pdDoc.getDocumentCatalog();
        PDDocumentInformation info = pdDoc.getDocumentInformation();

        boolean hasStructTreeRoot = catalog != null && catalog.getStructureTreeRoot() != null;
        boolean marked = catalog != null
                && catalog.getMarkInfo() != null
                && catalog.getMarkInfo().isMarked();
        String language = catalog != null ? catalog.getLanguage() : null;
        boolean displayDocTitle = catalog != null
                && catalog.getViewerPreferences() != null
                && catalog.getViewerPreferences().displayDocTitle();
        String readingDirection = (catalog != null && catalog.getViewerPreferences() != null)
                ? catalog.getViewerPreferences().getReadingDirection()
                : null;

        String xmpXml = "";
        if (catalog != null && catalog.getMetadata() != null) {
            try (InputStream in = catalog.getMetadata().exportXMPMetadata()) {
                if (in != null) {
                    xmpXml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        boolean hasPdfUaPart1 = xmpXml.contains(PDF_UA_NAMESPACE)
                && xmpXml.contains("<pdfuaid:part>1</pdfuaid:part>");

        String creator = info != null ? info.getCreator() : null;
        String producer = info != null ? info.getProducer() : null;
        String title = info != null ? info.getTitle() : null;

        return new PdfUaInspection(
                hasStructTreeRoot,
                marked,
                language,
                displayDocTitle,
                readingDirection,
                hasPdfUaPart1,
                xmpXml,
                creator,
                producer,
                title
        );
    }

    /** Immutable PDF/UA-1 inspection summary returned by {@link #inspect(PDDocument)}. */
    public record PdfUaInspection(
            boolean hasStructTreeRoot,
            boolean marked,
            String language,
            boolean displayDocTitle,
            String readingDirection,
            boolean hasPdfUaPart1,
            String xmpXml,
            String creator,
            String producer,
            String title
    ) {
        public boolean isPdfUaCompliant() {
            return hasStructTreeRoot
                    && marked
                    && language != null && !language.isBlank()
                    && displayDocTitle
                    && hasPdfUaPart1
                    && METADATA_IDENTITY.equals(creator)
                    && METADATA_IDENTITY.equals(producer);
        }
    }

    static String buildSanitizedPdfUaXmp(String cleanTitle) {
        String escapedTitle = XmlEscaper.escape(cleanTitle == null ? "" : cleanTitle);
        return "<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n"
                + "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n"
                + "  <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n"
                + "    <rdf:Description rdf:about=\"\"\n"
                + "        xmlns:dc=\"http://purl.org/dc/elements/1.1/\"\n"
                + "        xmlns:pdf=\"http://ns.adobe.com/pdf/1.3/\"\n"
                + "        xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\"\n"
                + "        xmlns:pdfuaid=\"http://www.aiim.org/pdfua/ns/id/\"\n"
                + "        xmlns:pdfaExtension=\"http://www.aiim.org/pdfa/ns/extension/\"\n"
                + "        xmlns:pdfaSchema=\"http://www.aiim.org/pdfa/ns/schema#\"\n"
                + "        xmlns:pdfaProperty=\"http://www.aiim.org/pdfa/ns/property#\">\n"
                + "      <dc:title>\n"
                + "        <rdf:Alt>\n"
                + "          <rdf:li xml:lang=\"x-default\">" + escapedTitle + "</rdf:li>\n"
                + "        </rdf:Alt>\n"
                + "      </dc:title>\n"
                + "      <pdf:Producer>" + METADATA_IDENTITY + "</pdf:Producer>\n"
                + "      <xmp:CreatorTool>" + METADATA_IDENTITY + "</xmp:CreatorTool>\n"
                + "      <pdfuaid:part>1</pdfuaid:part>\n"
                + "      <pdfaExtension:schemas>\n"
                + "        <rdf:Bag>\n"
                + "          <rdf:li rdf:parseType=\"Resource\">\n"
                + "            <pdfaSchema:schema>PDF/UA Universal Accessibility Schema</pdfaSchema:schema>\n"
                + "            <pdfaSchema:namespaceURI>http://www.aiim.org/pdfua/ns/id/</pdfaSchema:namespaceURI>\n"
                + "            <pdfaSchema:prefix>pdfuaid</pdfaSchema:prefix>\n"
                + "            <pdfaSchema:property>\n"
                + "              <rdf:Seq>\n"
                + "                <rdf:li rdf:parseType=\"Resource\">\n"
                + "                  <pdfaProperty:name>part</pdfaProperty:name>\n"
                + "                  <pdfaProperty:valueType>Integer</pdfaProperty:valueType>\n"
                + "                  <pdfaProperty:category>internal</pdfaProperty:category>\n"
                + "                  <pdfaProperty:description>Part of ISO 14289 standard</pdfaProperty:description>\n"
                + "                </rdf:li>\n"
                + "              </rdf:Seq>\n"
                + "            </pdfaSchema:property>\n"
                + "          </rdf:li>\n"
                + "        </rdf:Bag>\n"
                + "      </pdfaExtension:schemas>\n"
                + "    </rdf:Description>\n"
                + "  </rdf:RDF>\n"
                + "</x:xmpmeta>\n"
                + "<?xpacket end=\"w\"?>";
    }
}
