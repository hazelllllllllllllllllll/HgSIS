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
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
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
import org.hydrogen.documents.Form4061WorksheetPacketDocument.BuildingSummaryRow;
import org.hydrogen.documents.Form4061WorksheetPacketDocument.Ds4061Summary;
import org.hydrogen.documents.Form4061WorksheetPacketDocument.WorksheetARow;
import org.hydrogen.documents.Form4061WorksheetPacketDocument.WorksheetBRow;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * Pure-JVM, fail-closed OpenHTMLtoPDF and RFC-4180 CSV renderer for the Michigan Form DS-4061
 * Unaudited Pupil Membership Packet (DS-4061 Summary, Worksheet A, and Worksheet B).
 *
 * <p>Produces a crisp black-and-white 3-section ISD audit packet PDF:
 * <ol>
 *   <li><b>Form DS-4061</b> — District &amp; Building Unaudited Pupil Membership Summary and Reconciliation</li>
 *   <li><b>Worksheet A</b> — General Education &amp; Nonpublic Shared-Time FTE by Building, Grade &amp; Residency</li>
 *   <li><b>Worksheet B</b> — Special Education Section 52 &amp; Section 53a FTE Summary and Certification</li>
 * </ol>
 *
 * <p>Security invariants match {@link CountDayAuditBinderRenderer}: DOCTYPE/XXE disabled, zero external URI
 * resolution, embedded Liberation Sans Unicode font with glyph verification, sanitized PDF metadata
 * ({@code Creator} and {@code Producer} equal {@code "Hydrogen SIS"}), and formula-injection-hardened CSV cells.
 */
public final class Form4061WorksheetPacketRenderer {

    public static final String CSV_HEADER =
            "FormCode,BuildingCode,BuildingName,GradeLevel,CategoryCode,CategoryLabel,"
                    + "Headcount,GenEdFTE,SpedSec52FTE,SpedSec53aFTE,SharedTimeFTE,TotalFTE";

    private static final String METADATA_IDENTITY = "Hydrogen SIS";
    private static final String BASE_DOCUMENT_URI = "hydrogen://form-4061-packet/";
    private static final String EMBEDDED_FONT_RESOURCE = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
    private static final byte[] EMBEDDED_FONT_BYTES = loadEmbeddedFontBytes();
    private static final CmapLookup EMBEDDED_FONT_CMAP = loadEmbeddedFontCmap(EMBEDDED_FONT_BYTES);
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US);
    private static final DateTimeFormatter UTC_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.US).withZone(ZoneOffset.UTC);
    private static final BigDecimal ZERO_FTE = new BigDecimal("0.0000");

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

    public Form4061WorksheetPacketRenderer() {
        this(uri -> {});
    }

    public Form4061WorksheetPacketRenderer(Consumer<String> blockedResourceListener) {
        this.blockedResourceListener = Objects.requireNonNull(blockedResourceListener, "blockedResourceListener");
    }

    public String renderXhtml(Form4061WorksheetPacketDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String title = buildDocumentTitle(doc);
        StringBuilder sb = new StringBuilder(16384);
        sb.append("<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"en\">\n")
                .append("<head>\n")
                .append("  <meta http-equiv=\"Content-Type\" content=\"application/xhtml+xml; charset=UTF-8\" />\n")
                .append("  <title>").append(XmlEscaper.escape(title)).append("</title>\n")
                .append("  <style type=\"text/css\">\n")
                .append(PACKET_CSS)
                .append("  </style>\n")
                .append("</head>\n")
                .append("<body>\n");

        // Section 1: Form DS-4061 Summary & Building Breakdown
        sb.append("<div class=\"section-sheet\">\n");
        appendMasthead(sb, doc, "Form DS-4061 &#183; Section 1 of 3");
        appendDs4061Section(sb, doc);
        sb.append("</div>\n");

        // Section 2: Worksheet A (Gen-Ed & Shared-Time FTE by Grade & Residency)
        sb.append("<div class=\"section-sheet page-break\">\n");
        appendMasthead(sb, doc, "Worksheet A &#183; Section 2 of 3");
        appendWorksheetASection(sb, doc.worksheetARows());
        sb.append("</div>\n");

        // Section 3: Worksheet B (SpEd Sec 52 & Sec 53a FTE) + Certification
        sb.append("<div class=\"section-sheet page-break\">\n");
        appendMasthead(sb, doc, "Worksheet B &#183; Section 3 of 3");
        appendWorksheetBSection(sb, doc.worksheetBRows());
        appendCertificationFooter(sb, doc);
        sb.append("</div>\n");

        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    public byte[] renderPdf(Form4061WorksheetPacketDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String xhtml = renderXhtml(doc);
        String title = XmlEscaper.stripIllegalXml10Chars(buildDocumentTitle(doc));
        return renderXhtmlToPdf(xhtml, title);
    }

    /**
     * Renders a formula-injection-hardened, RFC-4180 compliant CSV (CRLF line endings) covering
     * Form DS-4061 district and building totals, Worksheet A rows, and Worksheet B rows.
     */
    public String renderCsv(Form4061WorksheetPacketDocument doc) {
        Objects.requireNonNull(doc, "doc");
        StringBuilder csv = new StringBuilder(4096);
        csv.append(CSV_HEADER).append("\r\n");

        Ds4061Summary s = doc.ds4061();
        appendCsvRow(csv,
                "DS-4061",
                doc.district().stateDistrictCode(),
                doc.district().districtName(),
                "ALL",
                "DISTRICT_TOTAL",
                "District Unaudited Membership Total",
                Integer.toString(s.totalHeadcount()),
                formatFte4(s.genEdFte()),
                formatFte4(s.spedSec52Fte()),
                formatFte4(s.spedSec53aFte()),
                formatFte4(s.sharedTimeFte()),
                formatFte4(s.totalFte()));

        for (BuildingSummaryRow b : s.buildings()) {
            appendCsvRow(csv,
                    "DS-4061",
                    b.buildingCode(),
                    b.schoolName(),
                    "ALL",
                    "BUILDING_TOTAL",
                    "Building Unaudited Membership Total",
                    Integer.toString(b.headcount()),
                    formatFte4(b.genEdFte()),
                    formatFte4(b.spedSec52Fte()),
                    formatFte4(b.spedSec53aFte()),
                    formatFte4(b.sharedTimeFte()),
                    formatFte4(b.totalFte()));
        }

        for (WorksheetARow a : doc.worksheetARows()) {
            appendCsvRow(csv,
                    "WORKSHEET_A",
                    a.buildingCode(),
                    a.schoolName(),
                    a.gradeLevel(),
                    a.residencyCode(),
                    a.residencyLabel(),
                    Integer.toString(a.headcount()),
                    formatFte4(a.genEdFte()),
                    formatFte4(ZERO_FTE),
                    formatFte4(ZERO_FTE),
                    formatFte4(a.sharedTimeFte()),
                    formatFte4(a.totalFte()));
        }

        for (WorksheetBRow b : doc.worksheetBRows()) {
            int headcount = b.sec52Headcount() + b.sec53aHeadcount();
            String code = b.disabilityCode().isBlank() ? b.programCode()
                    : (b.programCode().isBlank() ? b.disabilityCode() : b.disabilityCode() + "/" + b.programCode());
            appendCsvRow(csv,
                    "WORKSHEET_B",
                    b.buildingCode(),
                    b.schoolName(),
                    b.gradeLevel(),
                    code,
                    "Special Education Sec 52 / Sec 53a",
                    Integer.toString(headcount),
                    formatFte4(ZERO_FTE),
                    formatFte4(b.sec52Fte()),
                    formatFte4(b.sec53aFte()),
                    formatFte4(ZERO_FTE),
                    formatFte4(b.totalSpedFte()));
        }

        return csv.toString();
    }

    public byte[] renderCsvBytes(Form4061WorksheetPacketDocument doc) {
        return renderCsv(doc).getBytes(StandardCharsets.UTF_8);
    }

    // ---- XHTML Builders ---------------------------------------------------------------------------------

    private static String buildDocumentTitle(Form4061WorksheetPacketDocument doc) {
        String cycle = doc.cycleLabel().isBlank() ? "Pupil Membership Count" : doc.cycleLabel();
        return "Michigan Form DS-4061 & Worksheets A/B - " + cycle + " (" + formatShortDate(doc.countDate()) + ")";
    }

    private static void appendMasthead(StringBuilder sb, Form4061WorksheetPacketDocument doc, String sectionTag) {
        DistrictHeader d = doc.district();
        sb.append("<table class=\"masthead\"><tr>\n")
                .append("  <td style=\"width:64%;\">\n")
                .append("    <div class=\"mh-kicker\">Michigan Pupil Accounting &#183; ")
                .append(sectionTag).append("</div>\n")
                .append("    <div class=\"mh-district\">").append(XmlEscaper.escape(d.districtName()));
        if (!d.stateDistrictCode().isBlank()) {
            sb.append(" <span class=\"mh-code\">(District EEM Code: ")
                    .append(XmlEscaper.escape(d.stateDistrictCode())).append(")</span>");
        }
        sb.append("</div>\n");
        if (!doc.schoolYearLabel().isBlank()) {
            sb.append("    <div class=\"mh-sub\">School Year: ")
                    .append(XmlEscaper.escape(doc.schoolYearLabel())).append("</div>\n");
        }
        sb.append("  </td>\n")
                .append("  <td class=\"mh-right\" style=\"width:36%;\">\n")
                .append("    <div class=\"mh-cycle\">")
                .append(escOrDash(doc.cycleLabel().isBlank() ? "Pupil Membership Count" : doc.cycleLabel()))
                .append("</div>\n")
                .append("    <div>Count Date: <strong>").append(XmlEscaper.escape(formatShortDate(doc.countDate()))).append("</strong></div>\n")
                .append("    <div>Worksheet Status: <strong>").append(XmlEscaper.escape(formatStatus(doc.packetStatus()))).append("</strong></div>\n")
                .append("    <div>Generated: ").append(XmlEscaper.escape(formatShortDate(doc.generatedOn()))).append("</div>\n")
                .append("  </td>\n")
                .append("</tr></table>\n");
    }

    private static void appendDs4061Section(StringBuilder sb, Form4061WorksheetPacketDocument doc) {
        Ds4061Summary s = doc.ds4061();
        sb.append("<div class=\"sec-heading\">1. Form DS-4061 — Unaudited Pupil Membership Summary</div>\n")
                .append("<div class=\"rule-note\">Michigan State Aid Act (MCL 388.1606) unaudited pupil membership count ")
                .append("reconciling General Education FTE (Worksheet A), Nonpublic Shared-Time FTE, and ")
                .append("Special Education Section 52 &amp; Section 53a FTE (Worksheet B) to 4 decimal places.</div>\n");

        sb.append("<table class=\"kpi-grid\"><tr>\n")
                .append("  <td><div class=\"kpi-lbl\">Claimed Headcount</div><div class=\"kpi-val\">").append(s.totalHeadcount()).append("</div></td>\n")
                .append("  <td><div class=\"kpi-lbl\">Gen-Ed FTE</div><div class=\"kpi-val\">").append(XmlEscaper.escape(formatFte4(s.genEdFte()))).append("</div></td>\n")
                .append("  <td><div class=\"kpi-lbl\">Shared-Time FTE</div><div class=\"kpi-val\">").append(XmlEscaper.escape(formatFte4(s.sharedTimeFte()))).append("</div></td>\n")
                .append("  <td><div class=\"kpi-lbl\">SpEd Sec 52 FTE</div><div class=\"kpi-val\">").append(XmlEscaper.escape(formatFte4(s.spedSec52Fte()))).append("</div></td>\n")
                .append("  <td><div class=\"kpi-lbl\">SpEd Sec 53a FTE</div><div class=\"kpi-val\">").append(XmlEscaper.escape(formatFte4(s.spedSec53aFte()))).append("</div></td>\n")
                .append("  <td class=\"kpi-accent\"><div class=\"kpi-lbl\">Total DS-4061 FTE</div><div class=\"kpi-val\">")
                .append(XmlEscaper.escape(formatFte4(s.totalFte()))).append("</div></td>\n")
                .append("</tr></table>\n");

        sb.append("<div class=\"sub-heading\">Building Membership Summary (")
                .append(s.buildings().size()).append(" building(s))</div>\n");
        if (s.buildings().isEmpty()) {
            sb.append("<div class=\"empty-box\">No eligible building membership counts recorded for this Count Day audit.</div>\n");
        } else {
            sb.append("<table class=\"data-tbl\">\n")
                    .append("  <thead><tr>\n")
                    .append("    <th style=\"width:12%;\">Building Code</th>\n")
                    .append("    <th style=\"width:28%;\">Building Name</th>\n")
                    .append("    <th style=\"width:10%;\" class=\"num\">Headcount</th>\n")
                    .append("    <th style=\"width:10%;\" class=\"num\">Gen-Ed FTE</th>\n")
                    .append("    <th style=\"width:10%;\" class=\"num\">Shared-Time</th>\n")
                    .append("    <th style=\"width:10%;\" class=\"num\">SpEd Sec 52</th>\n")
                    .append("    <th style=\"width:10%;\" class=\"num\">SpEd Sec 53a</th>\n")
                    .append("    <th style=\"width:10%;\" class=\"num\">Total FTE</th>\n")
                    .append("  </tr></thead>\n")
                    .append("  <tbody>\n");
            for (BuildingSummaryRow b : s.buildings()) {
                sb.append("    <tr>")
                        .append("<td class=\"mono\">").append(escOrDash(b.buildingCode())).append("</td>")
                        .append("<td><strong>").append(escOrDash(b.schoolName())).append("</strong></td>")
                        .append("<td class=\"num mono\">").append(b.headcount()).append("</td>")
                        .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatFte4(b.genEdFte()))).append("</td>")
                        .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatFte4(b.sharedTimeFte()))).append("</td>")
                        .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatFte4(b.spedSec52Fte()))).append("</td>")
                        .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatFte4(b.spedSec53aFte()))).append("</td>")
                        .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(b.totalFte()))).append("</strong></td>")
                        .append("</tr>\n");
            }
            sb.append("    <tr class=\"total-row\">")
                    .append("<td colspan=\"2\"><strong>District DS-4061 Total</strong></td>")
                    .append("<td class=\"num mono\"><strong>").append(s.totalHeadcount()).append("</strong></td>")
                    .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(s.genEdFte()))).append("</strong></td>")
                    .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(s.sharedTimeFte()))).append("</strong></td>")
                    .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(s.spedSec52Fte()))).append("</strong></td>")
                    .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(s.spedSec53aFte()))).append("</strong></td>")
                    .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(s.totalFte()))).append("</strong></td>")
                    .append("</tr>\n")
                    .append("  </tbody>\n</table>\n");
        }

        // Cross-worksheet reconciliation box
        BigDecimal wsATotal = doc.worksheetARows().stream()
                .map(WorksheetARow::totalFte)
                .reduce(ZERO_FTE, BigDecimal::add)
                .setScale(4, RoundingMode.HALF_UP);
        BigDecimal wsBTotal = doc.worksheetBRows().stream()
                .map(WorksheetBRow::totalSpedFte)
                .reduce(ZERO_FTE, BigDecimal::add)
                .setScale(4, RoundingMode.HALF_UP);
        BigDecimal combined = wsATotal.add(wsBTotal).setScale(4, RoundingMode.HALF_UP);
        BigDecimal variance = s.totalFte().subtract(combined).setScale(4, RoundingMode.HALF_UP);

        sb.append("<div class=\"sub-heading\">Cross-Worksheet Reconciliation Proof</div>\n")
                .append("<table class=\"data-tbl\">\n")
                .append("  <thead><tr>\n")
                .append("    <th style=\"width:30%;\">Worksheet A Total FTE</th>\n")
                .append("    <th style=\"width:30%;\">Worksheet B Total SpEd FTE</th>\n")
                .append("    <th style=\"width:20%;\" class=\"num\">Combined (A + B)</th>\n")
                .append("    <th style=\"width:20%;\" class=\"num\">Variance vs DS-4061</th>\n")
                .append("  </tr></thead>\n")
                .append("  <tbody><tr>\n")
                .append("    <td class=\"mono\">").append(XmlEscaper.escape(formatFte4(wsATotal))).append("</td>\n")
                .append("    <td class=\"mono\">").append(XmlEscaper.escape(formatFte4(wsBTotal))).append("</td>\n")
                .append("    <td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(combined))).append("</strong></td>\n")
                .append("    <td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(variance))).append("</strong></td>\n")
                .append("  </tr></tbody>\n")
                .append("</table>\n");
    }

    private static void appendWorksheetASection(StringBuilder sb, List<WorksheetARow> rows) {
        sb.append("<div class=\"sec-heading\">2. Worksheet A — General Education &amp; Shared-Time FTE by Grade &amp; Residency</div>\n")
                .append("<div class=\"rule-note\">Disaggregates general education and nonpublic shared-time membership FTE ")
                .append("by building EEM code, grade level, and Michigan CEPI student residency code ")
                .append("(e.g., 14 = Resident, 02/03 = Section 105/105c Schools of Choice, 04/06 = Nonresident / Shared-Time).</div>\n");

        if (rows.isEmpty()) {
            sb.append("<div class=\"empty-box\">No General Education or Shared-Time FTE rows recorded for this audit.</div>\n");
            return;
        }

        int totalHeadcount = 0;
        BigDecimal totalGenEd = ZERO_FTE;
        BigDecimal totalShared = ZERO_FTE;
        BigDecimal totalFte = ZERO_FTE;

        sb.append("<table class=\"data-tbl\">\n")
                .append("  <thead><tr>\n")
                .append("    <th style=\"width:10%;\">Bldg Code</th>\n")
                .append("    <th style=\"width:24%;\">Building</th>\n")
                .append("    <th style=\"width:7%;\" class=\"center\">Grade</th>\n")
                .append("    <th style=\"width:8%;\" class=\"center\">Res Code</th>\n")
                .append("    <th style=\"width:19%;\">Residency Category</th>\n")
                .append("    <th style=\"width:8%;\" class=\"num\">Count</th>\n")
                .append("    <th style=\"width:8%;\" class=\"num\">Gen-Ed</th>\n")
                .append("    <th style=\"width:8%;\" class=\"num\">Shared</th>\n")
                .append("    <th style=\"width:8%;\" class=\"num\">Total FTE</th>\n")
                .append("  </tr></thead>\n")
                .append("  <tbody>\n");
        for (WorksheetARow r : rows) {
            totalHeadcount += r.headcount();
            totalGenEd = totalGenEd.add(r.genEdFte());
            totalShared = totalShared.add(r.sharedTimeFte());
            totalFte = totalFte.add(r.totalFte());
            sb.append("    <tr>")
                    .append("<td class=\"mono\">").append(escOrDash(r.buildingCode())).append("</td>")
                    .append("<td>").append(escOrDash(r.schoolName())).append("</td>")
                    .append("<td class=\"center mono\">").append(escOrDash(r.gradeLevel())).append("</td>")
                    .append("<td class=\"center mono\">").append(escOrDash(r.residencyCode())).append("</td>")
                    .append("<td>").append(escOrDash(r.residencyLabel())).append("</td>")
                    .append("<td class=\"num mono\">").append(r.headcount()).append("</td>")
                    .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatFte4(r.genEdFte()))).append("</td>")
                    .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatFte4(r.sharedTimeFte()))).append("</td>")
                    .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(r.totalFte()))).append("</strong></td>")
                    .append("</tr>\n");
        }
        sb.append("    <tr class=\"total-row\">")
                .append("<td colspan=\"5\"><strong>Worksheet A Total</strong></td>")
                .append("<td class=\"num mono\"><strong>").append(totalHeadcount).append("</strong></td>")
                .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(totalGenEd))).append("</strong></td>")
                .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(totalShared))).append("</strong></td>")
                .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(totalFte))).append("</strong></td>")
                .append("</tr>\n")
                .append("  </tbody>\n</table>\n");
    }

    private static void appendWorksheetBSection(StringBuilder sb, List<WorksheetBRow> rows) {
        sb.append("<div class=\"sec-heading\">3. Worksheet B — Special Education FTE (Section 52 &amp; Section 53a)</div>\n")
                .append("<div class=\"rule-note\">Reports Special Education membership FTE segregated into ")
                .append("MCL 388.1652 (Section 52 standard special education reimbursement) and ")
                .append("MCL 388.1653a (Section 53a court-placed / state-assigned high-cost placements) by building, ")
                .append("grade level, primary disability code, and MDE program service code.</div>\n");

        if (rows.isEmpty()) {
            sb.append("<div class=\"empty-box\">No Special Education Section 52 or Section 53a FTE rows recorded for this audit.</div>\n");
            return;
        }

        int totalSec52Count = 0;
        BigDecimal totalSec52Fte = ZERO_FTE;
        int totalSec53aCount = 0;
        BigDecimal totalSec53aFte = ZERO_FTE;
        BigDecimal totalSpedFte = ZERO_FTE;

        sb.append("<table class=\"data-tbl\">\n")
                .append("  <thead><tr>\n")
                .append("    <th style=\"width:10%;\">Bldg Code</th>\n")
                .append("    <th style=\"width:24%;\">Building</th>\n")
                .append("    <th style=\"width:7%;\" class=\"center\">Grade</th>\n")
                .append("    <th style=\"width:9%;\" class=\"center\">Disability</th>\n")
                .append("    <th style=\"width:10%;\" class=\"center\">Program</th>\n")
                .append("    <th style=\"width:8%;\" class=\"num\">Sec 52 Ct</th>\n")
                .append("    <th style=\"width:8%;\" class=\"num\">Sec 52 FTE</th>\n")
                .append("    <th style=\"width:8%;\" class=\"num\">Sec 53a Ct</th>\n")
                .append("    <th style=\"width:8%;\" class=\"num\">Sec 53a FTE</th>\n")
                .append("    <th style=\"width:8%;\" class=\"num\">Total SpEd</th>\n")
                .append("  </tr></thead>\n")
                .append("  <tbody>\n");
        for (WorksheetBRow r : rows) {
            totalSec52Count += r.sec52Headcount();
            totalSec52Fte = totalSec52Fte.add(r.sec52Fte());
            totalSec53aCount += r.sec53aHeadcount();
            totalSec53aFte = totalSec53aFte.add(r.sec53aFte());
            totalSpedFte = totalSpedFte.add(r.totalSpedFte());
            sb.append("    <tr>")
                    .append("<td class=\"mono\">").append(escOrDash(r.buildingCode())).append("</td>")
                    .append("<td>").append(escOrDash(r.schoolName())).append("</td>")
                    .append("<td class=\"center mono\">").append(escOrDash(r.gradeLevel())).append("</td>")
                    .append("<td class=\"center mono\">").append(escOrDash(r.disabilityCode())).append("</td>")
                    .append("<td class=\"center mono\">").append(escOrDash(r.programCode())).append("</td>")
                    .append("<td class=\"num mono\">").append(r.sec52Headcount()).append("</td>")
                    .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatFte4(r.sec52Fte()))).append("</td>")
                    .append("<td class=\"num mono\">").append(r.sec53aHeadcount()).append("</td>")
                    .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatFte4(r.sec53aFte()))).append("</td>")
                    .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(r.totalSpedFte()))).append("</strong></td>")
                    .append("</tr>\n");
        }
        sb.append("    <tr class=\"total-row\">")
                .append("<td colspan=\"5\"><strong>Worksheet B Total</strong></td>")
                .append("<td class=\"num mono\"><strong>").append(totalSec52Count).append("</strong></td>")
                .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(totalSec52Fte))).append("</strong></td>")
                .append("<td class=\"num mono\"><strong>").append(totalSec53aCount).append("</strong></td>")
                .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(totalSec53aFte))).append("</strong></td>")
                .append("<td class=\"num mono\"><strong>").append(XmlEscaper.escape(formatFte4(totalSpedFte))).append("</strong></td>")
                .append("</tr>\n")
                .append("  </tbody>\n</table>\n");
    }

    private static void appendCertificationFooter(StringBuilder sb, Form4061WorksheetPacketDocument doc) {
        sb.append("<div class=\"cert-box\">\n")
                .append("  <div class=\"cert-title\">District Form DS-4061 &amp; Worksheets A/B Certification</div>\n")
                .append("  <div class=\"cert-body\">I certify that the unaudited pupil membership totals reported on ")
                .append("Form DS-4061, Worksheet A, and Worksheet B accurately represent eligible pupils enrolled in ")
                .append(XmlEscaper.escape(doc.district().districtName()))
                .append(" for Count Date ").append(XmlEscaper.escape(formatShortDate(doc.countDate()))).append(".");
        if (!doc.certifiedByName().isBlank() || doc.certifiedAt() != null) {
            sb.append(" Certified electronically by <strong>")
                    .append(escOrDash(doc.certifiedByName()))
                    .append("</strong> on <span class=\"mono\">")
                    .append(XmlEscaper.escape(formatUtc(doc.certifiedAt())))
                    .append("</span>.");
        }
        sb.append("</div>\n");
        if (!doc.packetSha256().isBlank()) {
            sb.append("  <div class=\"digest-line\">Packet SHA-256 Digest: <span class=\"mono\">")
                    .append(XmlEscaper.escape(doc.packetSha256())).append("</span></div>\n");
        }
        sb.append("  <table class=\"sig-grid\"><tr>\n")
                .append("    <td style=\"width:48%;\"><div class=\"sig-line\">&#160;</div><div class=\"sig-lbl\">District Pupil Accountant Signature &amp; Date</div></td>\n")
                .append("    <td style=\"width:4%;\">&#160;</td>\n")
                .append("    <td style=\"width:48%;\"><div class=\"sig-line\">&#160;</div><div class=\"sig-lbl\">Superintendent / ISD Auditor Signature &amp; Date</div></td>\n")
                .append("  </tr></table>\n")
                .append("</div>\n")
                .append("<div class=\"privacy-footer\">Aggregate Michigan pupil accounting audit record. ")
                .append("Contains zero student PII, zero household income details, and zero sealed Tier-3 clinical, counseling, or housing-stability narratives.</div>\n");
    }

    // ---- Fail-Closed OpenHTMLtoPDF Pipeline -------------------------------------------------------------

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
        builder.useUriResolver(ZERO_EXTERNAL_URI_RESOLVER);
        builder.useHttpStreamImplementation(refusedFactory);
        builder.useProtocolsStreamImplementation(refusedFactory, BLOCKED_PROTOCOLS);
        builder.withW3cDocument(w3cDom, BASE_DOCUMENT_URI);

        try (PdfBoxRenderer pdfBoxRenderer = builder.buildPdfRenderer();
             PDDocument pdDoc = pdfBoxRenderer.createPDFKeepOpen()) {
            sanitizeMetadata(pdDoc, sanitizedTitle);
            pdDoc.save(output);
        } catch (IOException | RuntimeException e) {
            throw new DocumentRenderException("Failed to render Form DS-4061 Worksheet Packet PDF", e);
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
        try (InputStream in = Form4061WorksheetPacketRenderer.class.getResourceAsStream(EMBEDDED_FONT_RESOURCE)) {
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

    // ---- CSV & Formatting Helpers -----------------------------------------------------------------------

    private static void appendCsvRow(StringBuilder csv, String... fields) {
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) {
                csv.append(',');
            }
            csv.append(csvCell(fields[i]));
        }
        csv.append("\r\n");
    }

    static String csvCell(String raw) {
        String value = raw == null ? "" : XmlEscaper.stripIllegalXml10Chars(raw);
        if (!value.isEmpty()) {
            char first = value.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                value = "'" + value;
            }
        }
        boolean needsQuote = value.contains(",") || value.contains("\"")
                || value.contains("\n") || value.contains("\r");
        if (!needsQuote) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static String formatShortDate(LocalDate date) {
        return date == null ? "-" : SHORT_DATE.format(date);
    }

    private static String formatUtc(Instant instant) {
        return instant == null ? "-" : UTC_TIMESTAMP.format(instant);
    }

    private static String formatFte4(BigDecimal value) {
        BigDecimal safe = value == null ? ZERO_FTE : value;
        return safe.setScale(4, RoundingMode.HALF_UP).toPlainString();
    }

    private static String formatStatus(String status) {
        if (status == null || status.isBlank()) {
            return "Draft";
        }
        return switch (status.strip().toLowerCase(Locale.ROOT)) {
            case "certified" -> "Certified";
            case "draft" -> "Draft";
            default -> status.strip();
        };
    }

    private static String escOrDash(String raw) {
        if (raw == null || raw.isBlank()) {
            return "-";
        }
        String escaped = XmlEscaper.escape(raw.strip());
        return escaped.isEmpty() ? "-" : escaped;
    }

    private static final String PACKET_CSS = """
            @page { size: letter portrait; margin: 0.45in; }
            body { font-family: "Hydrogen Sans", "Liberation Sans", sans-serif; font-size: 8pt; line-height: 1.3; color: #111111; margin: 0; padding: 0; }
            .section-sheet { width: 100%; }
            .page-break { page-break-before: always; }
            .masthead { width: 100%; border-collapse: collapse; border-bottom: 1.5pt solid #000000; margin-bottom: 8pt; }
            .masthead td { vertical-align: bottom; padding: 0 0 5pt 0; }
            .mh-kicker { font-size: 7pt; font-weight: bold; text-transform: uppercase; color: #333333; }
            .mh-district { font-size: 11.5pt; font-weight: bold; color: #000000; margin-top: 1pt; }
            .mh-code { font-size: 8.5pt; font-weight: normal; color: #333333; }
            .mh-sub { font-size: 8pt; color: #333333; margin-top: 1pt; }
            .mh-right { text-align: right; font-size: 7.5pt; color: #111111; }
            .mh-cycle { font-size: 9pt; font-weight: bold; color: #000000; margin-bottom: 1pt; }
            .sec-heading { font-size: 9.5pt; font-weight: bold; text-transform: uppercase; color: #000000; border-bottom: 1pt solid #000000; padding-bottom: 2.5pt; margin: 2pt 0 6pt 0; }
            .sub-heading { font-size: 8.2pt; font-weight: bold; text-transform: uppercase; color: #111111; margin: 6pt 0 4pt 0; }
            .rule-note { border: 0.6pt solid #333333; background-color: #f5f5f5; padding: 4pt 6pt; font-size: 7.4pt; color: #111111; margin-bottom: 6pt; }
            .kpi-grid { width: 100%; border-collapse: collapse; table-layout: fixed; margin-bottom: 8pt; }
            .kpi-grid td { border: 0.75pt solid #000000; padding: 5pt 6pt; vertical-align: top; background-color: #ffffff; }
            .kpi-grid td.kpi-accent { background-color: #e5e5e5; }
            .kpi-lbl { font-size: 6.2pt; font-weight: bold; text-transform: uppercase; color: #333333; }
            .kpi-val { font-size: 11pt; font-weight: bold; color: #000000; margin-top: 2pt; }
            table.data-tbl { width: 100%; border-collapse: collapse; margin-bottom: 8pt; }
            table.data-tbl thead { display: table-header-group; }
            table.data-tbl tr { page-break-inside: avoid; }
            table.data-tbl th { background-color: #e5e5e5; color: #000000; font-weight: bold; font-size: 6.9pt; text-transform: uppercase; text-align: left; padding: 3.5pt 4pt; border: 0.6pt solid #222222; }
            table.data-tbl td { font-size: 7.3pt; padding: 3pt 4pt; border: 0.5pt solid #555555; vertical-align: top; word-wrap: break-word; }
            table.data-tbl tr.total-row td { background-color: #f0f0f0; border-top: 1pt solid #000000; }
            .center { text-align: center; }
            .num { text-align: right; }
            .mono { font-family: "Liberation Sans", sans-serif; font-size: 7.1pt; }
            .empty-box { border: 0.6pt solid #555555; background-color: #f5f5f5; padding: 7pt 9pt; font-size: 8pt; font-style: italic; color: #333333; margin-bottom: 8pt; }
            .cert-box { border: 1pt solid #000000; padding: 7pt 9pt; margin-top: 10pt; page-break-inside: avoid; }
            .cert-title { font-size: 8.2pt; font-weight: bold; text-transform: uppercase; color: #000000; margin-bottom: 3pt; }
            .cert-body { font-size: 7.6pt; color: #111111; margin-bottom: 6pt; }
            .digest-line { font-size: 7pt; color: #222222; margin-bottom: 10pt; word-break: break-all; }
            .sig-grid { width: 100%; border-collapse: collapse; }
            .sig-line { border-bottom: 0.8pt solid #000000; height: 14pt; }
            .sig-lbl { font-size: 6.8pt; color: #333333; margin-top: 2pt; }
            .privacy-footer { border-top: 0.6pt solid #333333; margin-top: 8pt; padding-top: 3pt; font-size: 6.8pt; font-style: italic; color: #333333; }
            """;
}
