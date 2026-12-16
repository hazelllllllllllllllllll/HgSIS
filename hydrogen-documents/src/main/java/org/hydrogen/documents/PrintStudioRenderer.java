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
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
import org.hydrogen.documents.AveryMailingLabelsDocument.LabelEntry;
import org.hydrogen.documents.AveryMailingLabelsDocument.LabelFormat;
import org.hydrogen.documents.MailMergeLettersDocument.LetterPage;
import org.hydrogen.documents.PhotoIdBadgeSheetDocument.BadgeCard;
import org.hydrogen.documents.PhotoIdBadgeSheetDocument.BadgeLayout;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * Pure-JVM, fail-closed OpenHTMLtoPDF renderer for Print Studio deliverables:
 * <ul>
 *   <li>CR80 ({@code 3.375in x 2.125in}) Student Photo ID Badges (8-up Letter cut sheets and 1-up CR80
 *       thermal PVC card stock) with validated JPEG/PNG portrait embedding, initials fallback, and real
 *       pure-XHTML Code 39 barcodes;</li>
 *   <li>Avery 5160 (30/sheet) and Avery 5163 (10/sheet) household mailing and student folder label sheets;</li>
 *   <li>Batch personalized family mail-merge letters formatted one letter per page for standard {@code #10}
 *       cutout business envelopes.</li>
 * </ul>
 *
 * <p>Security invariants match {@link CountDayAuditBinderRenderer} and {@link MichiganCa60PacketRenderer}:
 * DOCTYPE/XXE disabled, unconditional blocking of {@code http}, {@code https}, {@code file}, {@code ftp},
 * {@code jar}, {@code jrt}, {@code netdoc}, and {@code data}, embedded Liberation Sans Unicode font with
 * glyph verification, and sanitized PDF metadata ({@code Creator} and {@code Producer} equal
 * {@code "Hydrogen SIS"}). Portrait rendering uses a single closed, read-only {@code hydrogen-photo}
 * protocol backed strictly by the validated in-memory JPEG/PNG byte arrays supplied in
 * {@link PhotoIdBadgeSheetDocument}.
 */
public final class PrintStudioRenderer {

    private static final String METADATA_IDENTITY = "Hydrogen SIS";
    private static final String BASE_DOCUMENT_URI = "hydrogen://print-studio/";
    private static final String PHOTO_PROTOCOL = "hydrogen-photo";
    private static final String PHOTO_URI_PREFIX = "hydrogen-photo://card-";
    private static final int MAX_PHOTO_BYTES = 512 * 1024;
    private static final int MAX_BARCODE_CHARS = 18;

    private static final String EMBEDDED_FONT_RESOURCE = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
    private static final byte[] EMBEDDED_FONT_BYTES = loadEmbeddedFontBytes();
    private static final CmapLookup EMBEDDED_FONT_CMAP = loadEmbeddedFontCmap(EMBEDDED_FONT_BYTES);

    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US);
    private static final DateTimeFormatter LONG_DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);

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

    /** ISO/IEC 16388 Code 39 9-element patterns (alternating bar/space; n=narrow, w=wide). */
    private static final Map<Character, String> CODE39_PATTERNS = buildCode39Patterns();

    private final Consumer<String> blockedResourceListener;

    public PrintStudioRenderer() {
        this(uri -> {});
    }

    public PrintStudioRenderer(Consumer<String> blockedResourceListener) {
        this.blockedResourceListener = Objects.requireNonNull(blockedResourceListener, "blockedResourceListener");
    }

    // ---- 1. CR80 Student Photo ID Badges ----------------------------------------------------------------

    public String renderBadgesXhtml(PhotoIdBadgeSheetDocument doc) {
        Objects.requireNonNull(doc, "doc");
        boolean singleCr80 = doc.layout() == BadgeLayout.SINGLE_CR80;
        String title = buildBadgesTitle(doc);
        StringBuilder sb = new StringBuilder(16384);
        sb.append("<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"en\">\n")
                .append("<head>\n")
                .append("  <meta http-equiv=\"Content-Type\" content=\"application/xhtml+xml; charset=UTF-8\" />\n")
                .append("  <title>").append(XmlEscaper.escape(title)).append("</title>\n")
                .append("  <style type=\"text/css\">\n")
                .append(singleCr80 ? BADGE_SINGLE_CSS : BADGE_8UP_CSS)
                .append(BADGE_CARD_CSS)
                .append("  </style>\n")
                .append("</head>\n")
                .append("<body>\n");

        List<BadgeCard> cards = doc.cards();
        if (cards.isEmpty()) {
            sb.append("<div class=\"empty-state\">No students matched the selected badge print filters.</div>\n");
        } else if (singleCr80) {
            for (int i = 0; i < cards.size(); i++) {
                String breakClass = (i < cards.size() - 1) ? " single-card-page page-break-after" : " single-card-page";
                sb.append("<div class=\"").append(breakClass.strip()).append("\">\n");
                appendBadgeCard(sb, doc, cards.get(i), i, true);
                sb.append("</div>\n");
            }
        } else {
            int perSheet = 8;
            int totalSheets = (cards.size() + perSheet - 1) / perSheet;
            for (int sheet = 0; sheet < totalSheets; sheet++) {
                int start = sheet * perSheet;
                String sheetClass = (sheet < totalSheets - 1) ? "badge-sheet page-break-after" : "badge-sheet";
                sb.append("<div class=\"").append(sheetClass).append("\">\n");
                sb.append("<table class=\"sheet-grid\">\n");
                for (int row = 0; row < 4; row++) {
                    int leftIdx = start + (row * 2);
                    int rightIdx = leftIdx + 1;
                    if (leftIdx >= cards.size()) {
                        break;
                    }
                    sb.append("  <tr>\n");
                    sb.append("    <td class=\"slot-cell\">\n");
                    appendBadgeCard(sb, doc, cards.get(leftIdx), leftIdx, false);
                    sb.append("    </td>\n");
                    sb.append("    <td class=\"slot-gap\">&#160;</td>\n");
                    sb.append("    <td class=\"slot-cell\">\n");
                    if (rightIdx < cards.size()) {
                        appendBadgeCard(sb, doc, cards.get(rightIdx), rightIdx, false);
                    } else {
                        sb.append("      <div class=\"badge-slot-empty\">&#160;</div>\n");
                    }
                    sb.append("    </td>\n");
                    sb.append("  </tr>\n");
                }
                sb.append("</table>\n");
                sb.append("</div>\n");
            }
        }

        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    public byte[] renderBadgesPdf(PhotoIdBadgeSheetDocument doc) {
        Objects.requireNonNull(doc, "doc");
        Map<String, byte[]> validatedPhotos = collectValidatedPhotos(doc.cards());
        String xhtml = renderBadgesXhtml(doc);
        String title = XmlEscaper.stripIllegalXml10Chars(buildBadgesTitle(doc));
        return renderXhtmlToPdf(xhtml, title, validatedPhotos);
    }

    private static String buildBadgesTitle(PhotoIdBadgeSheetDocument doc) {
        String base = doc.layout() == BadgeLayout.SINGLE_CR80
                ? "Student Photo ID Badges (CR80 Thermal)"
                : "Student Photo ID Badges (8-Up Cut Sheet)";
        return doc.schoolYearLabel().isBlank() ? base : base + " - " + doc.schoolYearLabel();
    }

    private static void appendBadgeCard(
            StringBuilder sb,
            PhotoIdBadgeSheetDocument doc,
            BadgeCard card,
            int cardIndex,
            boolean thermalSingle) {
        String schoolTitle = !card.schoolName().isBlank()
                ? card.schoolName()
                : (!doc.districtName().isBlank() ? doc.districtName() : "Student Identification");
        String districtSubtitle = !doc.districtName().isBlank() && !doc.districtName().equalsIgnoreCase(schoolTitle)
                ? doc.districtName()
                : "Student Identification";
        String yearTag = !doc.schoolYearLabel().isBlank()
                ? doc.schoolYearLabel()
                : String.valueOf(doc.generatedOn().getYear());

        boolean embedPhoto = isEmbeddableRasterPhoto(card.photoContentType(), card.photoBytes());
        String initials = resolveInitials(card.initials(), card.studentName());
        String gradeText = card.gradeLevel().isBlank() ? "-" : "Grade " + card.gradeLevel();
        String idText = card.localId().isBlank() ? "-" : card.localId();
        String homeroomText = card.homeroom().isBlank() ? "" : card.homeroom();

        String cardClass = thermalSingle ? "badge-card badge-card-thermal" : "badge-card";
        sb.append("      <div class=\"").append(cardClass).append("\">\n");

        // Top dark school brand header
        sb.append("        <table class=\"badge-hdr\"><tr>\n")
                .append("          <td class=\"badge-hdr-left\">\n")
                .append("            <div class=\"badge-school\">").append(XmlEscaper.escape(truncate(schoolTitle, 34))).append("</div>\n")
                .append("            <div class=\"badge-district\">").append(XmlEscaper.escape(truncate(districtSubtitle, 40))).append("</div>\n")
                .append("          </td>\n")
                .append("          <td class=\"badge-hdr-right\">\n")
                .append("            <div class=\"badge-year\">").append(XmlEscaper.escape(truncate(yearTag, 14))).append("</div>\n")
                .append("            <div class=\"badge-role\">STUDENT ID</div>\n")
                .append("          </td>\n")
                .append("        </tr></table>\n");

        // Middle portrait + identity block
        sb.append("        <table class=\"badge-body\"><tr>\n")
                .append("          <td class=\"badge-photo-col\">\n");
        if (embedPhoto) {
            sb.append("            <img class=\"portrait-img\" src=\"")
                    .append(PHOTO_URI_PREFIX).append(cardIndex)
                    .append("\" alt=\"\" />\n");
        } else {
            sb.append("            <table class=\"initials-box\"><tr><td>")
                    .append(XmlEscaper.escape(initials))
                    .append("</td></tr></table>\n");
        }
        sb.append("          </td>\n")
                .append("          <td class=\"badge-info-col\">\n")
                .append("            <div class=\"badge-name\">").append(XmlEscaper.escape(truncate(
                        card.studentName().isBlank() ? "Student" : card.studentName(), 32))).append("</div>\n")
                .append("            <table class=\"badge-meta\">\n")
                .append("              <tr><td class=\"bm-k\">Grade</td><td class=\"bm-v\">")
                .append(XmlEscaper.escape(gradeText)).append("</td></tr>\n")
                .append("              <tr><td class=\"bm-k\">ID</td><td class=\"bm-v bm-id\">")
                .append(XmlEscaper.escape(truncate(idText, 20))).append("</td></tr>\n");
        if (!homeroomText.isBlank()) {
            sb.append("              <tr><td class=\"bm-k\">Room</td><td class=\"bm-v\">")
                    .append(XmlEscaper.escape(truncate(homeroomText, 24))).append("</td></tr>\n");
        }
        sb.append("            </table>\n")
                .append("          </td>\n")
                .append("        </tr></table>\n");

        // Optional Code 39 barcode footer strip
        if (doc.includeBarcode()) {
            String code39Value = sanitizeCode39Value(card.localId());
            if (!code39Value.isEmpty()) {
                appendCode39Barcode(sb, code39Value);
            }
        }

        sb.append("      </div>\n");
    }

    private static void appendCode39Barcode(StringBuilder sb, String value) {
        String encoded = "*" + value + "*";
        boolean compact = value.length() > 11;
        String narrow = compact ? "0.65pt" : "0.85pt";
        String wide = compact ? "1.65pt" : "2.15pt";

        sb.append("        <div class=\"bc-wrap\">\n")
                .append("          <table class=\"bc-strip\" cellpadding=\"0\" cellspacing=\"0\"><tr>\n");
        for (int c = 0; c < encoded.length(); c++) {
            String pattern = CODE39_PATTERNS.get(encoded.charAt(c));
            if (pattern == null) {
                continue;
            }
            for (int p = 0; p < pattern.length(); p++) {
                boolean isBar = (p % 2 == 0);
                String width = (pattern.charAt(p) == 'w') ? wide : narrow;
                sb.append("<td class=\"").append(isBar ? "bc-b" : "bc-s")
                        .append("\" style=\"width:").append(width).append(";\"></td>");
            }
            if (c < encoded.length() - 1) {
                sb.append("<td class=\"bc-s\" style=\"width:").append(narrow).append(";\"></td>");
            }
        }
        sb.append("\n          </tr></table>\n")
                .append("          <div class=\"bc-caption\">*").append(XmlEscaper.escape(value)).append("*</div>\n")
                .append("        </div>\n");
    }

    // ---- 2. Avery 5160 & 5163 Mailing / Folder Labels ---------------------------------------------------

    public String renderLabelsXhtml(AveryMailingLabelsDocument doc) {
        Objects.requireNonNull(doc, "doc");
        LabelFormat format = doc.format();
        boolean is5160 = format == LabelFormat.AVERY_5160;
        String title = buildLabelsTitle(doc);

        StringBuilder sb = new StringBuilder(16384);
        sb.append("<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"en\">\n")
                .append("<head>\n")
                .append("  <meta http-equiv=\"Content-Type\" content=\"application/xhtml+xml; charset=UTF-8\" />\n")
                .append("  <title>").append(XmlEscaper.escape(title)).append("</title>\n")
                .append("  <style type=\"text/css\">\n")
                .append(is5160 ? AVERY_5160_CSS : AVERY_5163_CSS)
                .append(LABELS_SHARED_CSS)
                .append("  </style>\n")
                .append("</head>\n")
                .append("<body>\n");

        List<LabelEntry> entries = doc.entries();
        if (entries.isEmpty()) {
            sb.append("<div class=\"empty-state\">No label entries matched the selected Print Studio filters.</div>\n");
        } else {
            int cols = format.columns();
            int rows = format.rows();
            int perSheet = format.labelsPerSheet();
            int totalSheets = (entries.size() + perSheet - 1) / perSheet;

            for (int sheet = 0; sheet < totalSheets; sheet++) {
                int sheetStart = sheet * perSheet;
                String sheetClass = (sheet < totalSheets - 1) ? "label-sheet page-break-after" : "label-sheet";
                sb.append("<div class=\"").append(sheetClass).append("\">\n");
                sb.append("<table class=\"label-grid\">\n");
                for (int r = 0; r < rows; r++) {
                    sb.append("  <tr>\n");
                    for (int c = 0; c < cols; c++) {
                        int idx = sheetStart + (r * cols) + c;
                        sb.append("    <td class=\"lbl-cell\">\n");
                        if (idx < entries.size()) {
                            appendLabelContent(sb, entries.get(idx), is5160);
                        } else {
                            sb.append("      <div class=\"lbl-empty\">&#160;</div>\n");
                        }
                        sb.append("    </td>\n");
                        if (c < cols - 1) {
                            sb.append("    <td class=\"lbl-gap\">&#160;</td>\n");
                        }
                    }
                    sb.append("  </tr>\n");
                }
                sb.append("</table>\n");
                sb.append("</div>\n");
            }
        }

        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    public byte[] renderLabelsPdf(AveryMailingLabelsDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String xhtml = renderLabelsXhtml(doc);
        String title = XmlEscaper.stripIllegalXml10Chars(buildLabelsTitle(doc));
        return renderXhtmlToPdf(xhtml, title, Map.of());
    }

    private static String buildLabelsTitle(AveryMailingLabelsDocument doc) {
        String fmt = doc.format() == LabelFormat.AVERY_5163 ? "Avery 5163" : "Avery 5160";
        String mode = doc.mode() == AveryMailingLabelsDocument.LabelMode.STUDENT_FOLDER
                ? "Student Folder Labels"
                : "Household Mailing Labels";
        return mode + " (" + fmt + ")";
    }

    private static void appendLabelContent(StringBuilder sb, LabelEntry entry, boolean is5160) {
        int maxLineLen = is5160 ? 38 : 54;
        sb.append("      <div class=\"lbl-box\">\n");
        if (!entry.tag().isBlank()) {
            sb.append("        <div class=\"lbl-tag\">").append(XmlEscaper.escape(truncate(entry.tag(), 26))).append("</div>\n");
        }
        if (!entry.line1().isBlank()) {
            sb.append("        <div class=\"lbl-l1\">").append(XmlEscaper.escape(truncate(entry.line1(), maxLineLen))).append("</div>\n");
        }
        if (!entry.line2().isBlank()) {
            sb.append("        <div class=\"lbl-ln\">").append(XmlEscaper.escape(truncate(entry.line2(), maxLineLen))).append("</div>\n");
        }
        if (!entry.line3().isBlank()) {
            sb.append("        <div class=\"lbl-ln\">").append(XmlEscaper.escape(truncate(entry.line3(), maxLineLen))).append("</div>\n");
        }
        if (!entry.line4().isBlank()) {
            sb.append("        <div class=\"lbl-ln lbl-l4\">").append(XmlEscaper.escape(truncate(entry.line4(), maxLineLen))).append("</div>\n");
        }
        sb.append("      </div>\n");
    }

    // ---- 3. Batch Personalized Mail-Merge Letters (#10 Business Envelope) -------------------------------

    public String renderLettersXhtml(MailMergeLettersDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String title = buildLettersTitle(doc);
        String formattedDate = formatLongDate(doc.letterDate());
        String shortGenerated = formatShortDate(doc.letterDate());

        StringBuilder sb = new StringBuilder(16384);
        sb.append("<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"en\">\n")
                .append("<head>\n")
                .append("  <meta http-equiv=\"Content-Type\" content=\"application/xhtml+xml; charset=UTF-8\" />\n")
                .append("  <title>").append(XmlEscaper.escape(title)).append("</title>\n")
                .append("  <style type=\"text/css\">\n")
                .append(LETTERS_CSS)
                .append("  </style>\n")
                .append("</head>\n")
                .append("<body>\n");

        List<LetterPage> pages = doc.pages();
        if (pages.isEmpty()) {
            sb.append("<div class=\"empty-state\">No recipients matched the selected mail-merge filters.</div>\n");
        } else {
            for (int i = 0; i < pages.size(); i++) {
                LetterPage page = pages.get(i);
                String pageClass = (i < pages.size() - 1) ? "letter-page page-break-after" : "letter-page";
                sb.append("<div class=\"").append(pageClass).append("\">\n");

                // Return address masthead (top 1.15in region)
                sb.append("  <div class=\"letter-masthead\">\n");
                if (!doc.districtName().isBlank()) {
                    sb.append("    <div class=\"lm-district\">").append(XmlEscaper.escape(doc.districtName())).append("</div>\n");
                }
                if (!doc.schoolName().isBlank() && !doc.schoolName().equalsIgnoreCase(doc.districtName())) {
                    sb.append("    <div class=\"lm-school\">").append(XmlEscaper.escape(doc.schoolName())).append("</div>\n");
                }
                for (String addrLine : doc.returnAddressLines()) {
                    sb.append("    <div class=\"lm-addr\">").append(XmlEscaper.escape(addrLine)).append("</div>\n");
                }
                sb.append("  </div>\n");

                // #10 cutout envelope recipient address pane (~2.0in from top of physical sheet, 0.75in left)
                sb.append("  <div class=\"envelope-pane\">\n");
                if (!page.recipientLine1().isBlank()) {
                    sb.append("    <div class=\"ep-name\">").append(XmlEscaper.escape(page.recipientLine1())).append("</div>\n");
                }
                if (!page.recipientLine2().isBlank()) {
                    sb.append("    <div class=\"ep-line\">").append(XmlEscaper.escape(page.recipientLine2())).append("</div>\n");
                }
                if (!page.recipientLine3().isBlank()) {
                    sb.append("    <div class=\"ep-line\">").append(XmlEscaper.escape(page.recipientLine3())).append("</div>\n");
                }
                sb.append("  </div>\n");

                // Date and student reference bar
                sb.append("  <table class=\"letter-meta\"><tr>\n")
                        .append("    <td class=\"meta-date\">").append(XmlEscaper.escape(formattedDate)).append("</td>\n")
                        .append("    <td class=\"meta-ref\">")
                        .append(page.studentReference().isBlank() ? "&#160;" : XmlEscaper.escape(page.studentReference()))
                        .append("</td>\n")
                        .append("  </tr></table>\n");

                // Subject line
                if (!page.subjectLine().isBlank()) {
                    sb.append("  <div class=\"letter-subject\">Subject: ")
                            .append(XmlEscaper.escape(page.subjectLine()))
                            .append("</div>\n");
                }

                // Escaped body paragraphs
                sb.append("  <div class=\"letter-body\">\n");
                for (String paragraph : page.paragraphs()) {
                    sb.append("    <p class=\"letter-para\">")
                            .append(escapeWithLineBreaks(paragraph))
                            .append("</p>\n");
                }
                sb.append("  </div>\n");

                // Signature block
                if (!doc.signatureName().isBlank() || !doc.signatureTitle().isBlank()) {
                    sb.append("  <div class=\"sig-block\">\n")
                            .append("    <div class=\"sig-closing\">Sincerely,</div>\n")
                            .append("    <div class=\"sig-space\">&#160;</div>\n");
                    if (!doc.signatureName().isBlank()) {
                        sb.append("    <div class=\"sig-name\">").append(XmlEscaper.escape(doc.signatureName())).append("</div>\n");
                    }
                    if (!doc.signatureTitle().isBlank()) {
                        sb.append("    <div class=\"sig-title\">").append(XmlEscaper.escape(doc.signatureTitle())).append("</div>\n");
                    }
                    sb.append("  </div>\n");
                }

                // Quiet footer
                sb.append("  <div class=\"letter-footer\">")
                        .append(XmlEscaper.escape(buildQuietFooter(doc.districtName(), doc.schoolName(), shortGenerated)))
                        .append("</div>\n");

                sb.append("</div>\n");
            }
        }

        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    public byte[] renderLettersPdf(MailMergeLettersDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String xhtml = renderLettersXhtml(doc);
        String title = XmlEscaper.stripIllegalXml10Chars(buildLettersTitle(doc));
        return renderXhtmlToPdf(xhtml, title, Map.of());
    }

    private static String buildLettersTitle(MailMergeLettersDocument doc) {
        if (!doc.pages().isEmpty() && !doc.pages().get(0).subjectLine().isBlank()) {
            return "Mail Merge Letters - " + doc.pages().get(0).subjectLine();
        }
        return doc.districtName().isBlank()
                ? "Family Mail Merge Letters"
                : doc.districtName() + " - Family Mail Merge Letters";
    }

    private static String buildQuietFooter(String districtName, String schoolName, String dateLabel) {
        StringBuilder out = new StringBuilder();
        if (!districtName.isBlank()) {
            out.append(districtName);
        }
        if (!schoolName.isBlank() && !schoolName.equalsIgnoreCase(districtName)) {
            if (!out.isEmpty()) {
                out.append(" \u00B7 ");
            }
            out.append(schoolName);
        }
        if (!out.isEmpty()) {
            out.append(" \u00B7 ");
        }
        out.append("Prepared ").append(dateLabel);
        return out.toString();
    }

    // ---- Fail-Closed OpenHTMLtoPDF Pipeline -------------------------------------------------------------

    private byte[] renderXhtmlToPdf(String xhtml, String sanitizedTitle, Map<String, byte[]> validatedPhotos) {
        Document w3cDom = parseLockedDownXhtml(xhtml);
        verifyAllVisibleCharactersRepresentable(w3cDom);
        ByteArrayOutputStream output = new ByteArrayOutputStream(16 * 1024);

        Map<String, byte[]> closedPhotoStore = validatedPhotos == null || validatedPhotos.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(validatedPhotos);

        BiPredicate<String, ExternalResourceType> resourceGuard = (uri, type) -> {
            if (!closedPhotoStore.isEmpty() && extractAllowedPhotoIndex(uri, closedPhotoStore) != null) {
                return true;
            }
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

        FSUriResolver uriResolver = closedPhotoStore.isEmpty()
                ? ZERO_EXTERNAL_URI_RESOLVER
                : (baseUri, uri) -> {
                    String key = extractAllowedPhotoIndex(uri, closedPhotoStore);
                    return key == null ? null : PHOTO_URI_PREFIX + key;
                };

        PdfRendererBuilder builder = new PdfRendererBuilder();
        builder.useFastMode();
        builder.withProducer(METADATA_IDENTITY);
        registerEmbeddedUnicodeFonts(builder);
        builder.withDiagnosticConsumer(diagnostic -> {
            // Diagnostics muted to avoid noisy stderr dumps.
        });
        builder.useExternalResourceAccessControl(
                resourceGuard,
                ExternalResourceControlPriority.RUN_BEFORE_RESOLVING_URI
        );
        builder.useExternalResourceAccessControl(
                resourceGuard,
                ExternalResourceControlPriority.RUN_AFTER_RESOLVING_URI
        );
        builder.useUriResolver(uriResolver);
        builder.useHttpStreamImplementation(refusedFactory);
        builder.useProtocolsStreamImplementation(refusedFactory, BLOCKED_PROTOCOLS);
        if (!closedPhotoStore.isEmpty()) {
            builder.useProtocolsStreamImplementation(createClosedPhotoStreamFactory(closedPhotoStore), PHOTO_PROTOCOL);
        }
        builder.withW3cDocument(w3cDom, BASE_DOCUMENT_URI);

        try (PdfBoxRenderer pdfBoxRenderer = builder.buildPdfRenderer();
             PDDocument pdDoc = pdfBoxRenderer.createPDFKeepOpen()) {
            sanitizeMetadata(pdDoc, sanitizedTitle);
            pdDoc.save(output);
        } catch (IOException | RuntimeException e) {
            throw new DocumentRenderException("Failed to render Print Studio PDF", e);
        }

        return output.toByteArray();
    }

    private FSStreamFactory createClosedPhotoStreamFactory(Map<String, byte[]> closedPhotoStore) {
        return uri -> {
            String key = extractAllowedPhotoIndex(uri, closedPhotoStore);
            if (key == null) {
                if (uri != null && !uri.isBlank()) {
                    blockedResourceListener.accept(uri);
                }
                return EMPTY_REFUSED_STREAM;
            }
            byte[] bytes = closedPhotoStore.get(key);
            if (bytes == null || bytes.length == 0) {
                return EMPTY_REFUSED_STREAM;
            }
            return new FSStream() {
                @Override
                public InputStream getStream() {
                    return new ByteArrayInputStream(bytes);
                }

                @Override
                public Reader getReader() {
                    return Reader.nullReader();
                }
            };
        };
    }

    private static Map<String, byte[]> collectValidatedPhotos(List<BadgeCard> cards) {
        if (cards == null || cards.isEmpty()) {
            return Map.of();
        }
        Map<String, byte[]> map = new LinkedHashMap<>();
        for (int i = 0; i < cards.size(); i++) {
            BadgeCard card = cards.get(i);
            byte[] bytes = card.photoBytes();
            if (isEmbeddableRasterPhoto(card.photoContentType(), bytes)) {
                map.put(Integer.toString(i), bytes);
            }
        }
        return map;
    }

    /**
     * Returns {@code true} only for verified JPEG or PNG byte arrays within bounds. WebP, SVG, HTML,
     * empty, or unknown binary payloads return {@code false} so cards fall back cleanly to initials.
     */
    static boolean isEmbeddableRasterPhoto(String contentType, byte[] bytes) {
        if (bytes == null || bytes.length < 3 || bytes.length > MAX_PHOTO_BYTES) {
            return false;
        }
        if (contentType != null && !contentType.isBlank()) {
            String lower = contentType.strip().toLowerCase(Locale.ROOT);
            if (lower.contains("webp")
                    || lower.contains("svg")
                    || lower.contains("html")
                    || lower.contains("xml")
                    || lower.contains("script")) {
                return false;
            }
        }
        boolean isJpeg = (bytes[0] & 0xFF) == 0xFF
                && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF;
        boolean isPng = bytes.length >= 8
                && bytes[0] == (byte) 0x89
                && bytes[1] == 0x50
                && bytes[2] == 0x4E
                && bytes[3] == 0x47
                && bytes[4] == 0x0D
                && bytes[5] == 0x0A
                && bytes[6] == 0x1A
                && bytes[7] == 0x0A;
        return isJpeg || isPng;
    }

    private static String extractAllowedPhotoIndex(String uri, Map<String, byte[]> closedPhotoStore) {
        if (uri == null || uri.isBlank()) {
            return null;
        }
        String trimmed = uri.strip();
        if (trimmed.contains("..")
                || trimmed.contains("\\")
                || trimmed.indexOf('\0') >= 0
                || trimmed.indexOf('\r') >= 0
                || trimmed.indexOf('\n') >= 0) {
            return null;
        }
        if (!trimmed.startsWith(PHOTO_URI_PREFIX)) {
            return null;
        }
        String index = trimmed.substring(PHOTO_URI_PREFIX.length());
        if (index.isEmpty()) {
            return null;
        }
        for (int i = 0; i < index.length(); i++) {
            char ch = index.charAt(i);
            if (ch < '0' || ch > '9') {
                return null;
            }
        }
        return closedPhotoStore.containsKey(index) ? index : null;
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
        try (InputStream in = PrintStudioRenderer.class.getResourceAsStream(EMBEDDED_FONT_RESOURCE)) {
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
                                "Unrepresentable Unicode character U+%04X in Print Studio PDF document; cannot silently substitute '#'.",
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

    // ---- Formatting & Code 39 Helpers -------------------------------------------------------------------

    private static String sanitizeCode39Value(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String upper = raw.strip().toUpperCase(Locale.ROOT);
        StringBuilder out = new StringBuilder(Math.min(upper.length(), MAX_BARCODE_CHARS));
        for (int i = 0; i < upper.length() && out.length() < MAX_BARCODE_CHARS; i++) {
            char ch = upper.charAt(i);
            if (ch != '*' && CODE39_PATTERNS.containsKey(ch)) {
                out.append(ch);
            }
        }
        return out.toString().strip();
    }

    private static String resolveInitials(String provided, String studentName) {
        if (provided != null && !provided.isBlank()) {
            String trimmed = provided.strip().toUpperCase(Locale.ROOT);
            return trimmed.length() <= 3 ? trimmed : trimmed.substring(0, 3);
        }
        if (studentName == null || studentName.isBlank()) {
            return "ST";
        }
        String[] parts = studentName.strip().split("\\s+");
        if (parts.length == 1) {
            String p = parts[0];
            return p.substring(0, Math.min(2, p.length())).toUpperCase(Locale.ROOT);
        }
        return (parts[0].substring(0, 1) + parts[parts.length - 1].substring(0, 1)).toUpperCase(Locale.ROOT);
    }

    private static String truncate(String value, int maxChars) {
        if (value == null || value.length() <= maxChars) {
            return value == null ? "" : value;
        }
        return value.substring(0, Math.max(1, maxChars - 1)).stripTrailing() + "...";
    }

    private static String escapeWithLineBreaks(String paragraph) {
        String normalized = paragraph.replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = normalized.split("\n", -1);
        StringBuilder out = new StringBuilder(normalized.length() + 16);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                out.append("<br />");
            }
            out.append(XmlEscaper.escape(lines[i]));
        }
        return out.toString();
    }

    private static String formatShortDate(LocalDate date) {
        return date == null ? "-" : SHORT_DATE.format(date);
    }

    private static String formatLongDate(LocalDate date) {
        return date == null ? "-" : LONG_DATE.format(date);
    }

    private static Map<Character, String> buildCode39Patterns() {
        Map<Character, String> m = new LinkedHashMap<>();
        m.put('0', "nnnwwnwnn");
        m.put('1', "wnnwnnnnw");
        m.put('2', "nnwwnnnnw");
        m.put('3', "wnwwnnnnn");
        m.put('4', "nnnwwnnnw");
        m.put('5', "wnnwwnnnn");
        m.put('6', "nnwwwnnnn");
        m.put('7', "nnnwnnwnw");
        m.put('8', "wnnwnnwnn");
        m.put('9', "nnwwnnwnn");
        m.put('A', "wnnnnwnnw");
        m.put('B', "nnwnnwnnw");
        m.put('C', "wnwnnwnnn");
        m.put('D', "nnnnwwnnw");
        m.put('E', "wnnnwwnnn");
        m.put('F', "nnwnwwnnn");
        m.put('G', "nnnnnwwnw");
        m.put('H', "wnnnnwwnn");
        m.put('I', "nnwnnwwnn");
        m.put('J', "nnnnwwwnn");
        m.put('K', "wnnnnnnww");
        m.put('L', "nnwnnnnww");
        m.put('M', "wnwnnnnwn");
        m.put('N', "nnnnwnnww");
        m.put('O', "wnnnwnnwn");
        m.put('P', "nnwnwnnwn");
        m.put('Q', "nnnnnnwww");
        m.put('R', "wnnnnnwwn");
        m.put('S', "nnwnnnwwn");
        m.put('T', "nnnnwnwwn");
        m.put('U', "wwnnnnnnw");
        m.put('V', "nwwnnnnnw");
        m.put('W', "wwwnnnnnn");
        m.put('X', "nwnnwnnnw");
        m.put('Y', "wwnnwnnnn");
        m.put('Z', "nwwnwnnnn");
        m.put('-', "nwnnnnwnw");
        m.put('.', "wwnnnnwnn");
        m.put(' ', "nwwnnnwnn");
        m.put('$', "nwnwnwnnn");
        m.put('/', "nwnwnnnwn");
        m.put('+', "nwnnnwnwn");
        m.put('%', "nnnwnwnwn");
        m.put('*', "nwnnwnwnn");
        return Collections.unmodifiableMap(m);
    }

    // ---- Stylesheets ------------------------------------------------------------------------------------

    private static final String BADGE_8UP_CSS = """
            @page { size: letter portrait; margin: 0.45in 0.55in; }
            body { font-family: "Hydrogen Sans", "Liberation Sans", sans-serif; color: #0f172a; margin: 0; padding: 0; }
            .badge-sheet { width: 100%; }
            .page-break-after { page-break-after: always; }
            table.sheet-grid { width: 7.05in; border-collapse: separate; border-spacing: 0; margin: 0 auto; }
            td.slot-cell { width: 3.375in; padding: 0 0 0.20in 0; vertical-align: top; }
            td.slot-gap { width: 0.30in; padding: 0; }
            .badge-slot-empty { width: 3.375in; height: 2.125in; }
            """;

    private static final String BADGE_SINGLE_CSS = """
            @page { size: 3.375in 2.125in; margin: 0; }
            body { font-family: "Hydrogen Sans", "Liberation Sans", sans-serif; color: #0f172a; margin: 0; padding: 0; }
            .single-card-page { width: 3.375in; height: 2.125in; overflow: hidden; }
            .page-break-after { page-break-after: always; }
            """;

    private static final String BADGE_CARD_CSS = """
            .badge-card { width: 3.375in; height: 2.125in; border: 0.75pt solid #94a3b8; background-color: #ffffff; box-sizing: border-box; overflow: hidden; }
            .badge-card-thermal { border: none; }
            table.badge-hdr { width: 100%; border-collapse: collapse; background-color: #0f172a; color: #ffffff; }
            td.badge-hdr-left { padding: 4.5pt 7pt; vertical-align: middle; text-align: left; }
            td.badge-hdr-right { padding: 4.5pt 7pt; vertical-align: middle; text-align: right; width: 0.90in; }
            .badge-school { font-size: 8.5pt; font-weight: bold; color: #ffffff; line-height: 1.15; }
            .badge-district { font-size: 6pt; color: #cbd5e1; line-height: 1.15; margin-top: 1pt; }
            .badge-year { font-size: 7.5pt; font-weight: bold; color: #ffffff; line-height: 1.1; }
            .badge-role { font-size: 5.8pt; font-weight: bold; color: #94a3b8; letter-spacing: 0.5pt; margin-top: 1pt; }
            table.badge-body { width: 100%; border-collapse: collapse; margin-top: 4pt; }
            td.badge-photo-col { width: 0.96in; padding: 2pt 6pt 2pt 8pt; vertical-align: top; }
            td.badge-info-col { padding: 2pt 8pt 2pt 2pt; vertical-align: top; }
            .portrait-img { width: 0.80in; height: 0.94in; border: 0.75pt solid #cbd5e1; display: block; }
            table.initials-box { width: 0.80in; height: 0.94in; border-collapse: collapse; background-color: #e2e8f0; border: 0.75pt solid #94a3b8; }
            table.initials-box td { text-align: center; vertical-align: middle; font-size: 19pt; font-weight: bold; color: #1e293b; }
            .badge-name { font-size: 10.5pt; font-weight: bold; color: #0f172a; line-height: 1.18; margin-bottom: 4pt; }
            table.badge-meta { width: 100%; border-collapse: collapse; }
            table.badge-meta td { padding: 1pt 0; vertical-align: top; }
            td.bm-k { width: 0.46in; font-size: 6.5pt; font-weight: bold; text-transform: uppercase; color: #475569; }
            td.bm-v { font-size: 7.6pt; color: #0f172a; }
            td.bm-id { font-weight: bold; }
            .bc-wrap { text-align: center; padding: 3pt 8pt 2pt 8pt; background-color: #ffffff; }
            table.bc-strip { border-collapse: collapse; margin: 0 auto; height: 16pt; }
            table.bc-strip td { padding: 0; margin: 0; border: 0; height: 16pt; font-size: 1pt; line-height: 1pt; }
            td.bc-b { background-color: #111827; }
            td.bc-s { background-color: #ffffff; }
            .bc-caption { font-size: 6.2pt; color: #334155; letter-spacing: 0.8pt; margin-top: 1.5pt; }
            .empty-state { border: 0.75pt solid #64748b; background-color: #f8fafc; padding: 12pt; font-size: 9pt; color: #334155; margin: 12pt; }
            """;

    private static final String AVERY_5160_CSS = """
            @page { size: letter portrait; margin: 0.5in 0.1875in; }
            table.label-grid { width: 8.125in; border-collapse: collapse; table-layout: fixed; }
            td.lbl-cell { width: 2.625in; height: 0.99in; padding: 5pt 8pt; vertical-align: middle; box-sizing: border-box; overflow: hidden; }
            td.lbl-gap { width: 0.125in; padding: 0; }
            .lbl-l1 { font-size: 8.6pt; font-weight: bold; color: #0f172a; line-height: 1.22; }
            .lbl-ln { font-size: 8pt; color: #1e293b; line-height: 1.22; }
            .lbl-tag { font-size: 6.2pt; font-weight: bold; text-transform: uppercase; color: #475569; margin-bottom: 1.5pt; }
            """;

    private static final String AVERY_5163_CSS = """
            @page { size: letter portrait; margin: 0.5in 0.156in; }
            table.label-grid { width: 8.188in; border-collapse: collapse; table-layout: fixed; }
            td.lbl-cell { width: 4.0in; height: 1.98in; padding: 10pt 14pt; vertical-align: middle; box-sizing: border-box; overflow: hidden; }
            td.lbl-gap { width: 0.188in; padding: 0; }
            .lbl-l1 { font-size: 11pt; font-weight: bold; color: #0f172a; line-height: 1.3; }
            .lbl-ln { font-size: 10pt; color: #1e293b; line-height: 1.3; }
            .lbl-tag { font-size: 7.4pt; font-weight: bold; text-transform: uppercase; color: #475569; margin-bottom: 3pt; }
            """;

    private static final String LABELS_SHARED_CSS = """
            body { font-family: "Hydrogen Sans", "Liberation Sans", sans-serif; color: #0f172a; margin: 0; padding: 0; }
            .label-sheet { width: 100%; }
            .page-break-after { page-break-after: always; }
            .lbl-box { width: 100%; overflow: hidden; }
            .lbl-l4 { color: #334155; margin-top: 1pt; }
            .lbl-empty { font-size: 1pt; }
            .empty-state { border: 0.75pt solid #64748b; background-color: #f8fafc; padding: 12pt; font-size: 9pt; color: #334155; margin: 12pt; }
            """;

    private static final String LETTERS_CSS = """
            @page { size: letter portrait; margin: 0.55in 0.75in; }
            body { font-family: "Hydrogen Sans", "Liberation Sans", sans-serif; font-size: 10pt; line-height: 1.45; color: #0f172a; margin: 0; padding: 0; }
            .letter-page { width: 100%; }
            .page-break-after { page-break-after: always; }
            .letter-masthead { height: 1.15in; border-bottom: 1.25pt solid #0f172a; box-sizing: border-box; overflow: hidden; }
            .lm-district { font-size: 12pt; font-weight: bold; color: #0f172a; line-height: 1.2; }
            .lm-school { font-size: 9.5pt; font-weight: bold; color: #334155; line-height: 1.25; margin-top: 1pt; }
            .lm-addr { font-size: 8.2pt; color: #475569; line-height: 1.25; }
            .envelope-pane { margin-top: 0.30in; height: 1.05in; box-sizing: border-box; overflow: hidden; }
            .ep-name { font-size: 10.5pt; font-weight: bold; color: #0f172a; line-height: 1.3; }
            .ep-line { font-size: 10pt; color: #1e293b; line-height: 1.3; }
            table.letter-meta { width: 100%; border-collapse: collapse; margin-top: 0.15in; margin-bottom: 12pt; }
            td.meta-date { font-size: 9.5pt; color: #1e293b; text-align: left; }
            td.meta-ref { font-size: 8.5pt; color: #475569; text-align: right; }
            .letter-subject { font-size: 10.5pt; font-weight: bold; color: #0f172a; margin-bottom: 12pt; }
            .letter-body { margin-bottom: 16pt; }
            .letter-para { margin: 0 0 10pt 0; font-size: 10pt; color: #0f172a; }
            .sig-block { margin-top: 18pt; page-break-inside: avoid; }
            .sig-closing { font-size: 10pt; color: #0f172a; }
            .sig-space { height: 28pt; }
            .sig-name { font-size: 10pt; font-weight: bold; color: #0f172a; }
            .sig-title { font-size: 9pt; color: #475569; }
            .letter-footer { border-top: 0.6pt solid #cbd5e1; margin-top: 24pt; padding-top: 4pt; font-size: 7.5pt; color: #64748b; }
            .empty-state { border: 0.75pt solid #64748b; background-color: #f8fafc; padding: 12pt; font-size: 9pt; color: #334155; }
            """;
}
