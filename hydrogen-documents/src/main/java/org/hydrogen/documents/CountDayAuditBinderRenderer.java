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
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * Pure-JVM, fail-closed OpenHTMLtoPDF renderer for the Michigan ISD Pupil Accounting Count Day Audit Binder.
 *
 * <p>Produces a sharp, B&amp;W-friendly 4-section audit binder PDF:
 * <ol>
 *   <li><b>Executive Count Summary &amp; Building Alpha List</b> (with prorated section counts)</li>
 *   <li><b>10-Day Unexcused / 30-Day Excused / 45-Day Suspended Absence Return Verification Log</b></li>
 *   <li><b>Signed Electronic Teacher Attendance Attestation Ledger</b></li>
 *   <li><b>Master Teacher List &amp; PIC Certification Roster</b></li>
 * </ol>
 *
 * <p>Security invariants match {@link PdfDocumentRenderer}: DOCTYPE/XXE disabled, zero external URI resolution
 * (unconditional fail-closed {@code FSUriResolver}, pre- and post-resolve {@code ExternalResourceAccessControl},
 * and refused protocol {@code FSStreamFactory}), embedded Liberation Sans Unicode font with glyph verification,
 * and sanitized PDF metadata ({@code Creator} and {@code Producer} equal {@code "Hydrogen SIS"}).
 */
public final class CountDayAuditBinderRenderer {

    private static final String METADATA_IDENTITY = "Hydrogen SIS";
    private static final String BASE_DOCUMENT_URI = "hydrogen://count-day-binder/";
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

    public CountDayAuditBinderRenderer() {
        this(uri -> {});
    }

    public CountDayAuditBinderRenderer(Consumer<String> blockedResourceListener) {
        this.blockedResourceListener = Objects.requireNonNull(blockedResourceListener, "blockedResourceListener");
    }

    public String renderXhtml(CountDayAuditBinderDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String title = buildDocumentTitle(doc);
        StringBuilder sb = new StringBuilder(16384);
        sb.append("<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"en\">\n")
                .append("<head>\n")
                .append("  <meta http-equiv=\"Content-Type\" content=\"application/xhtml+xml; charset=UTF-8\" />\n")
                .append("  <title>").append(XmlEscaper.escape(title)).append("</title>\n")
                .append("  <style type=\"text/css\">\n")
                .append(BINDER_CSS)
                .append("  </style>\n")
                .append("</head>\n")
                .append("<body>\n");

        // Section 1: Executive Count Summary & Building Alpha List
        sb.append("<div class=\"section-sheet\">\n");
        appendMasthead(sb, doc, "Section 1 of 4");
        appendExecutiveSummary(sb, doc);
        appendAlphaListSection(sb, doc.alphaList());
        sb.append("</div>\n");

        // Section 2: 10-Day Unexcused / 30-Day Excused / 45-Day Suspended Absence Return Verification Log
        sb.append("<div class=\"section-sheet page-break\">\n");
        appendMasthead(sb, doc, "Section 2 of 4");
        appendAbsenceReturnSection(sb, doc.absenceReturnLog(), doc.fortyFiveDayDeadline());
        sb.append("</div>\n");

        // Section 3: Signed Electronic Teacher Attendance Attestation Ledger
        sb.append("<div class=\"section-sheet page-break\">\n");
        appendMasthead(sb, doc, "Section 3 of 4");
        appendAttestationLedgerSection(sb, doc.teacherAttestations());
        sb.append("</div>\n");

        // Section 4: Master Teacher List & PIC Certification Roster
        sb.append("<div class=\"section-sheet page-break\">\n");
        appendMasthead(sb, doc, "Section 4 of 4");
        appendMasterTeacherListSection(sb, doc.masterTeacherList());
        appendCertificationFooter(sb, doc);
        sb.append("</div>\n");

        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    public byte[] renderPdf(CountDayAuditBinderDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String xhtml = renderXhtml(doc);
        String title = XmlEscaper.stripIllegalXml10Chars(buildDocumentTitle(doc));
        return renderXhtmlToPdf(xhtml, title);
    }

    // ---- XHTML Builders ---------------------------------------------------------------------------------

    private static String buildDocumentTitle(CountDayAuditBinderDocument doc) {
        String cycle = doc.cycleLabel().isBlank() ? "Count Day Audit" : doc.cycleLabel();
        return "ISD Pupil Accounting Audit Binder - " + cycle + " (" + formatShortDate(doc.countDate()) + ")";
    }

    private static void appendMasthead(StringBuilder sb, CountDayAuditBinderDocument doc, String sectionTag) {
        DistrictHeader d = doc.district();
        sb.append("<table class=\"masthead\"><tr>\n")
                .append("  <td style=\"width:66%;\">\n")
                .append("    <div class=\"mh-kicker\">Michigan Pupil Accounting &#183; ISD Audit Binder &#183; ")
                .append(XmlEscaper.escape(sectionTag)).append("</div>\n")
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
                .append("  <td class=\"mh-right\" style=\"width:34%;\">\n")
                .append("    <div class=\"mh-cycle\">")
                .append(escOrDash(doc.cycleLabel().isBlank() ? "Pupil Membership Count" : doc.cycleLabel()))
                .append("</div>\n")
                .append("    <div>Count Date: <strong>").append(XmlEscaper.escape(formatShortDate(doc.countDate()))).append("</strong></div>\n")
                .append("    <div>45-Day Suspended Deadline: <strong>").append(XmlEscaper.escape(formatShortDate(doc.fortyFiveDayDeadline()))).append("</strong></div>\n")
                .append("    <div>Audit Status: <strong>").append(XmlEscaper.escape(formatAuditStatusLabel(doc.auditStatus()))).append("</strong></div>\n")
                .append("    <div>Generated: ").append(XmlEscaper.escape(formatShortDate(doc.generatedOn()))).append("</div>\n")
                .append("  </td>\n")
                .append("</tr></table>\n");
    }

    private static void appendExecutiveSummary(StringBuilder sb, CountDayAuditBinderDocument doc) {
        sb.append("<div class=\"sec-heading\">1. Executive Count Summary &amp; Building Alpha List</div>\n");
        sb.append("<table class=\"kpi-grid\"><tr>\n")
                .append("  <td><div class=\"kpi-lbl\">Total Enrolled</div><div class=\"kpi-val\">").append(doc.totalStudents()).append("</div></td>\n")
                .append("  <td><div class=\"kpi-lbl\">Present on Count Day</div><div class=\"kpi-val\">").append(doc.presentCount()).append("</div></td>\n")
                .append("  <td><div class=\"kpi-lbl\">10/30/45-Day Returned</div><div class=\"kpi-val\">").append(doc.returnedCount()).append("</div></td>\n")
                .append("  <td><div class=\"kpi-lbl\">Pending Return</div><div class=\"kpi-val\">").append(doc.pendingCount()).append("</div></td>\n")
                .append("  <td><div class=\"kpi-lbl\">Ineligible</div><div class=\"kpi-val\">").append(doc.ineligibleCount()).append("</div></td>\n")
                .append("  <td class=\"kpi-accent\"><div class=\"kpi-lbl\">Total Claimed FTE</div><div class=\"kpi-val\">")
                .append(XmlEscaper.escape(formatFte(doc.totalClaimedFte()))).append("</div></td>\n")
                .append("</tr></table>\n");
    }

    private static void appendAlphaListSection(StringBuilder sb, List<CountDayAuditBinderDocument.AlphaRow> rows) {
        sb.append("<div class=\"sub-heading\">Building Alpha List (").append(rows.size()).append(" students)</div>\n");
        if (rows.isEmpty()) {
            sb.append("<div class=\"empty-box\">No active student determinations recorded for this Count Day audit.</div>\n");
            return;
        }
        sb.append("<table class=\"data-tbl\">\n")
                .append("  <thead><tr>\n")
                .append("    <th style=\"width:17%;\">Building</th>\n")
                .append("    <th style=\"width:21%;\">Student Name</th>\n")
                .append("    <th style=\"width:10%;\">Local ID</th>\n")
                .append("    <th style=\"width:10%;\">UIC</th>\n")
                .append("    <th style=\"width:5%;\" class=\"center\">Gr</th>\n")
                .append("    <th style=\"width:6%;\" class=\"center\">Code</th>\n")
                .append("    <th style=\"width:8%;\" class=\"center\">Sec</th>\n")
                .append("    <th style=\"width:15%;\">Determination</th>\n")
                .append("    <th style=\"width:8%;\" class=\"num\">FTE</th>\n")
                .append("  </tr></thead>\n")
                .append("  <tbody>\n");
        for (CountDayAuditBinderDocument.AlphaRow row : rows) {
            sb.append("    <tr>")
                    .append("<td>").append(escOrDash(row.schoolName())).append("</td>")
                    .append("<td><strong>").append(escOrDash(row.studentName())).append("</strong></td>")
                    .append("<td class=\"mono\">").append(escOrDash(row.localId())).append("</td>")
                    .append("<td class=\"mono\">").append(escOrDash(row.uic())).append("</td>")
                    .append("<td class=\"center\">").append(escOrDash(row.gradeLevel())).append("</td>")
                    .append("<td class=\"center mono\">").append(escOrDash(row.countDayCode())).append("</td>")
                    .append("<td class=\"center mono\">").append(XmlEscaper.escape(formatSectionProration(row.proratedSectionsEligible(), row.proratedSectionsTotal()))).append("</td>")
                    .append("<td>").append(renderStatusCellHtml(row.auditStatus())).append("</td>")
                    .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatFte(row.claimedFte()))).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendAbsenceReturnSection(
            StringBuilder sb,
            List<CountDayAuditBinderDocument.AbsenceReturnRow> rows,
            LocalDate fortyFiveDayDeadline) {
        sb.append("<div class=\"sec-heading\">2. 10-Day Unexcused / 30-Day Excused Absence Return Verification Log</div>\n")
                .append("<div class=\"rule-note\">Michigan Pupil Accounting Manual (MCL 388.1606(8)): ")
                .append("Students absent unexcused on Count Day (with verified prior attendance) must return within 10 consecutive instructional days; ")
                .append("students with documented excused absences must return within 30 calendar days; ")
                .append("students suspended or expelled on Count Day (with verified prior attendance) must return within 45 calendar days (through ")
                .append(XmlEscaper.escape(formatShortDate(fortyFiveDayDeadline))).append(").</div>\n");

        if (rows.isEmpty()) {
            sb.append("<div class=\"empty-box\">No Count Day absence return exceptions recorded. All enrolled students were present on Count Day.</div>\n");
            return;
        }

        sb.append("<table class=\"data-tbl\">\n")
                .append("  <thead><tr>\n")
                .append("    <th style=\"width:13%;\">Building</th>\n")
                .append("    <th style=\"width:15%;\">Student</th>\n")
                .append("    <th style=\"width:10%;\">ID / UIC</th>\n")
                .append("    <th style=\"width:4%;\" class=\"center\">Gr</th>\n")
                .append("    <th style=\"width:5%;\" class=\"center\">Code</th>\n")
                .append("    <th style=\"width:6%;\" class=\"center\">Sec</th>\n")
                .append("    <th style=\"width:13%;\">Status</th>\n")
                .append("    <th style=\"width:8%;\">Return</th>\n")
                .append("    <th style=\"width:8%;\">Deadline</th>\n")
                .append("    <th style=\"width:4%;\" class=\"center\">Rem</th>\n")
                .append("    <th style=\"width:14%;\">Notes &amp; Evidence</th>\n")
                .append("  </tr></thead>\n")
                .append("  <tbody>\n");
        for (CountDayAuditBinderDocument.AbsenceReturnRow row : rows) {
            String idCell = buildIdUicCell(row.localId(), row.uic());
            String notesCell = buildNotesEvidenceCell(row.auditorNotes(), row.evidenceRef());
            sb.append("    <tr>")
                    .append("<td>").append(escOrDash(row.schoolName())).append("</td>")
                    .append("<td><strong>").append(escOrDash(row.studentName())).append("</strong></td>")
                    .append("<td class=\"mono\">").append(XmlEscaper.escape(idCell)).append("</td>")
                    .append("<td class=\"center\">").append(escOrDash(row.gradeLevel())).append("</td>")
                    .append("<td class=\"center mono\">").append(escOrDash(row.countDayCode())).append("</td>")
                    .append("<td class=\"center mono\">").append(XmlEscaper.escape(formatSectionProration(row.proratedSectionsEligible(), row.proratedSectionsTotal()))).append("</td>")
                    .append("<td>").append(renderStatusCellHtml(row.auditStatus())).append("</td>")
                    .append("<td class=\"mono\">").append(XmlEscaper.escape(formatShortDate(row.returnDate()))).append("</td>")
                    .append("<td class=\"mono\">").append(XmlEscaper.escape(formatShortDate(row.deadlineDate()))).append("</td>")
                    .append("<td class=\"center mono\">").append(row.daysRemaining() == null ? "-" : row.daysRemaining()).append("</td>")
                    .append("<td>").append(escOrDash(notesCell)).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendAttestationLedgerSection(StringBuilder sb, List<CountDayAuditBinderDocument.AttestationRow> rows) {
        sb.append("<div class=\"sec-heading\">3. Signed Electronic Teacher Attendance Attestation Ledger</div>\n")
                .append("<div class=\"rule-note\">Each attestation binds the classroom teacher's electronic signature to a ")
                .append("SHA-256 cryptographic digest of the frozen Count Day section attendance marks, timestamped in UTC ")
                .append("and verified by principal co-signature.</div>\n");

        if (rows.isEmpty()) {
            sb.append("<div class=\"empty-box\">No electronic teacher attendance attestations have been signed for this audit cycle.</div>\n");
            return;
        }

        sb.append("<table class=\"data-tbl\">\n")
                .append("  <thead><tr>\n")
                .append("    <th style=\"width:14%;\">Building</th>\n")
                .append("    <th style=\"width:18%;\">Course / Section</th>\n")
                .append("    <th style=\"width:8%;\">Period</th>\n")
                .append("    <th style=\"width:14%;\">Teacher</th>\n")
                .append("    <th style=\"width:9%;\" class=\"center\">P / A / T</th>\n")
                .append("    <th style=\"width:13%;\">SHA-256 Digest</th>\n")
                .append("    <th style=\"width:11%;\">Attested (UTC)</th>\n")
                .append("    <th style=\"width:13%;\">Principal Co-Sign</th>\n")
                .append("  </tr></thead>\n")
                .append("  <tbody>\n");
        for (CountDayAuditBinderDocument.AttestationRow row : rows) {
            String courseLabel = buildCourseSectionLabel(row.courseCode(), row.courseTitle(), row.sectionNumber());
            String digestPrefix = shaPrefix(row.snapshotSha256());
            String cosignText = row.principalCosigned()
                    ? (row.cosignedByName().isBlank() ? "Co-signed" : row.cosignedByName())
                      + (row.cosignedAt() == null ? "" : " (" + formatUtc(row.cosignedAt()) + ")")
                    : "Pending";
            sb.append("    <tr>")
                    .append("<td>").append(escOrDash(row.schoolName())).append("</td>")
                    .append("<td>").append(escOrDash(courseLabel)).append("</td>")
                    .append("<td>").append(escOrDash(row.periodLabel())).append("</td>")
                    .append("<td><strong>").append(escOrDash(row.teacherName())).append("</strong></td>")
                    .append("<td class=\"center mono\">")
                    .append(row.presentCount()).append(" / ")
                    .append(row.absentCount()).append(" / ")
                    .append(row.tardyCount()).append("</td>")
                    .append("<td class=\"mono\">").append(XmlEscaper.escape(digestPrefix)).append("</td>")
                    .append("<td class=\"mono\">").append(XmlEscaper.escape(formatUtc(row.attestedAt()))).append("</td>")
                    .append("<td>").append(XmlEscaper.escape(cosignText)).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendMasterTeacherListSection(
            StringBuilder sb, List<CountDayAuditBinderDocument.MasterTeacherRow> rows) {
        sb.append("<div class=\"sec-heading\">4. Master Teacher List &amp; PIC Certification Roster</div>\n")
                .append("<div class=\"rule-note\">Michigan Pupil Accounting Audit Manual Master Teacher List: ")
                .append("lists every assigned attendance-taking classroom teacher, Michigan Personal Identification Code (PIC), ")
                .append("course/section assignment, electronic attestation timestamp (UTC), and building administrator co-signature.</div>\n");

        if (rows.isEmpty()) {
            sb.append("<div class=\"empty-box\">No teacher section assignments recorded for this Count Day audit cycle.</div>\n");
            return;
        }

        sb.append("<table class=\"data-tbl\">\n")
                .append("  <thead><tr>\n")
                .append("    <th style=\"width:15%;\">Building</th>\n")
                .append("    <th style=\"width:16%;\">Teacher Name</th>\n")
                .append("    <th style=\"width:10%;\">PIC</th>\n")
                .append("    <th style=\"width:21%;\">Course / Section</th>\n")
                .append("    <th style=\"width:8%;\">Period</th>\n")
                .append("    <th style=\"width:15%;\">Attestation (UTC)</th>\n")
                .append("    <th style=\"width:15%;\">Co-Signer</th>\n")
                .append("  </tr></thead>\n")
                .append("  <tbody>\n");
        for (CountDayAuditBinderDocument.MasterTeacherRow row : rows) {
            String courseLabel = buildCourseSectionLabel(row.courseCode(), row.courseTitle(), row.sectionNumber());
            String attText = row.attested() ? "Signed (" + formatUtc(row.attestedAt()) + ")" : "Pending";
            String cosignText = row.principalCosigned()
                    ? (row.cosignedByName().isBlank() ? "Co-signed" : row.cosignedByName())
                      + (row.cosignedAt() == null ? "" : " (" + formatUtc(row.cosignedAt()) + ")")
                    : (row.attested() ? "Pending Co-Sign" : "-");
            sb.append("    <tr>")
                    .append("<td>").append(escOrDash(row.schoolName())).append("</td>")
                    .append("<td><strong>").append(escOrDash(row.teacherName())).append("</strong></td>")
                    .append("<td class=\"mono\">").append(escOrDash(row.pic())).append("</td>")
                    .append("<td>").append(escOrDash(courseLabel)).append("</td>")
                    .append("<td>").append(escOrDash(row.periodLabel())).append("</td>")
                    .append("<td class=\"mono\">").append(XmlEscaper.escape(attText)).append("</td>")
                    .append("<td>").append(XmlEscaper.escape(cosignText)).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendCertificationFooter(StringBuilder sb, CountDayAuditBinderDocument doc) {
        sb.append("<div class=\"cert-box\">\n")
                .append("  <div class=\"cert-title\">District Pupil Accounting Certification</div>\n")
                .append("  <div class=\"cert-body\">I certify that the student membership counts, 10/30/45-day absence return records, ")
                .append("Master Teacher List, and electronic teacher attendance attestations compiled in this ISD Audit Binder accurately reflect ")
                .append("enrolled pupils for ").append(XmlEscaper.escape(doc.district().districtName()))
                .append(" on Count Date ").append(XmlEscaper.escape(formatShortDate(doc.countDate()))).append(".</div>\n")
                .append("  <table class=\"sig-grid\"><tr>\n")
                .append("    <td style=\"width:48%;\"><div class=\"sig-line\">&#160;</div><div class=\"sig-lbl\">Pupil Accounting Auditor Signature &amp; Date</div></td>\n")
                .append("    <td style=\"width:4%;\">&#160;</td>\n")
                .append("    <td style=\"width:48%;\"><div class=\"sig-line\">&#160;</div><div class=\"sig-lbl\">Superintendent / Building Administrator Signature &amp; Date</div></td>\n")
                .append("  </tr></table>\n")
                .append("</div>\n")
                .append("<div class=\"privacy-footer\">Confidential FERPA pupil accounting audit record. ")
                .append("Contains zero sealed clinical, health, counseling, or housing-stability data.</div>\n");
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
            throw new DocumentRenderException("Failed to render Count Day Audit Binder PDF", e);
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
        try (InputStream in = CountDayAuditBinderRenderer.class.getResourceAsStream(EMBEDDED_FONT_RESOURCE)) {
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

    // ---- Formatting Helpers -----------------------------------------------------------------------------

    private static String formatShortDate(LocalDate date) {
        return date == null ? "-" : SHORT_DATE.format(date);
    }

    private static String formatUtc(Instant instant) {
        return instant == null ? "-" : UTC_TIMESTAMP.format(instant);
    }

    private static String formatFte(BigDecimal fte) {
        BigDecimal safe = fte == null ? BigDecimal.ZERO : fte;
        int strippedScale = safe.stripTrailingZeros().scale();
        int targetScale = strippedScale > 2 ? 4 : 2;
        return safe.setScale(targetScale, RoundingMode.HALF_UP).toPlainString();
    }

    private static String formatSectionProration(Integer eligible, Integer total) {
        if (eligible == null || total == null || total <= 0) {
            return "-";
        }
        return eligible + " / " + total;
    }

    private static String renderStatusCellHtml(String status) {
        String label = formatDeterminationStatus(status);
        String norm = status == null ? "" : status.strip().toLowerCase(Locale.ROOT);
        if ("suspended_45_day_returned".equals(norm) || "pending_45_day_return".equals(norm)) {
            return "<span class=\"badge-45d\">45-DAY</span> " + XmlEscaper.escape(label);
        }
        return XmlEscaper.escape(label);
    }

    private static String shaPrefix(String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            return "-";
        }
        String trimmed = sha256.strip();
        return trimmed.length() <= 16 ? trimmed : trimmed.substring(0, 16) + "...";
    }

    private static String formatAuditStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Open";
        }
        return switch (status.strip().toLowerCase(Locale.ROOT)) {
            case "open" -> "Open";
            case "in_review" -> "In Review";
            case "locked" -> "Locked / Certified";
            default -> status.strip();
        };
    }

    private static String formatDeterminationStatus(String status) {
        if (status == null || status.isBlank()) {
            return "-";
        }
        return switch (status.strip().toLowerCase(Locale.ROOT)) {
            case "present_on_count_day" -> "Present on Count Day";
            case "excused_30_day_returned" -> "Excused (30-Day Returned)";
            case "unexcused_10_day_returned" -> "Unexcused (10-Day Returned)";
            case "suspended_45_day_returned" -> "Suspended (45-Day Returned)";
            case "pending_10_day_return" -> "Pending 10-Day Return";
            case "pending_30_day_return" -> "Pending 30-Day Return";
            case "pending_45_day_return" -> "Pending 45-Day Return";
            case "ineligible" -> "Ineligible";
            case "fte_split_review" -> "FTE Split Review";
            default -> status.strip();
        };
    }

    private static String buildIdUicCell(String localId, String uic) {
        boolean hasLocal = localId != null && !localId.isBlank();
        boolean hasUic = uic != null && !uic.isBlank();
        if (hasLocal && hasUic) {
            return localId + " / " + uic;
        }
        if (hasLocal) {
            return localId;
        }
        if (hasUic) {
            return uic;
        }
        return "-";
    }

    private static String buildNotesEvidenceCell(String notes, String evidenceRef) {
        boolean hasNotes = notes != null && !notes.isBlank();
        boolean hasRef = evidenceRef != null && !evidenceRef.isBlank();
        if (hasNotes && hasRef) {
            return notes + " [Ref: " + evidenceRef + "]";
        }
        if (hasNotes) {
            return notes;
        }
        if (hasRef) {
            return "Ref: " + evidenceRef;
        }
        return "-";
    }

    private static String buildCourseSectionLabel(String code, String title, String sectionNumber) {
        StringBuilder out = new StringBuilder();
        if (code != null && !code.isBlank()) {
            out.append(code);
        }
        if (title != null && !title.isBlank()) {
            if (!out.isEmpty()) {
                out.append(" - ");
            }
            out.append(title);
        }
        if (sectionNumber != null && !sectionNumber.isBlank()) {
            if (!out.isEmpty()) {
                out.append(" ");
            }
            out.append("(Sec ").append(sectionNumber).append(")");
        }
        return out.isEmpty() ? "-" : out.toString();
    }

    private static String escOrDash(String raw) {
        if (raw == null || raw.isBlank()) {
            return "-";
        }
        String escaped = XmlEscaper.escape(raw.strip());
        return escaped.isEmpty() ? "-" : escaped;
    }

    private static final String BINDER_CSS = """
            @page { size: letter portrait; margin: 0.45in; }
            body { font-family: "Hydrogen Sans", "Liberation Sans", sans-serif; font-size: 8pt; line-height: 1.3; color: #111827; margin: 0; padding: 0; }
            .section-sheet { width: 100%; }
            .page-break { page-break-before: always; }
            .masthead { width: 100%; border-collapse: collapse; border-bottom: 1.5pt solid #111827; margin-bottom: 8pt; }
            .masthead td { vertical-align: bottom; padding: 0 0 5pt 0; }
            .mh-kicker { font-size: 7pt; font-weight: bold; text-transform: uppercase; color: #334155; }
            .mh-district { font-size: 11.5pt; font-weight: bold; color: #111827; margin-top: 1pt; }
            .mh-code { font-size: 8.5pt; font-weight: normal; color: #334155; }
            .mh-sub { font-size: 8pt; color: #334155; margin-top: 1pt; }
            .mh-right { text-align: right; font-size: 7.5pt; color: #1f2937; }
            .mh-cycle { font-size: 9pt; font-weight: bold; color: #111827; margin-bottom: 1pt; }
            .sec-heading { font-size: 9.5pt; font-weight: bold; text-transform: uppercase; color: #111827; border-bottom: 1pt solid #111827; padding-bottom: 2.5pt; margin: 2pt 0 6pt 0; }
            .sub-heading { font-size: 8.2pt; font-weight: bold; text-transform: uppercase; color: #1f2937; margin: 6pt 0 4pt 0; }
            .rule-note { border: 0.6pt solid #475569; background-color: #f8fafc; padding: 4pt 6pt; font-size: 7.4pt; color: #1f2937; margin-bottom: 6pt; }
            .kpi-grid { width: 100%; border-collapse: collapse; table-layout: fixed; margin-bottom: 8pt; }
            .kpi-grid td { border: 0.75pt solid #111827; padding: 5pt 6pt; vertical-align: top; background-color: #ffffff; }
            .kpi-grid td.kpi-accent { background-color: #f1f5f9; }
            .kpi-lbl { font-size: 6.4pt; font-weight: bold; text-transform: uppercase; color: #334155; }
            .kpi-val { font-size: 12pt; font-weight: bold; color: #111827; margin-top: 2pt; }
            table.data-tbl { width: 100%; border-collapse: collapse; margin-bottom: 8pt; }
            table.data-tbl thead { display: table-header-group; }
            table.data-tbl tr { page-break-inside: avoid; }
            table.data-tbl th { background-color: #e2e8f0; color: #111827; font-weight: bold; font-size: 7pt; text-transform: uppercase; text-align: left; padding: 3.5pt 4pt; border: 0.6pt solid #334155; }
            table.data-tbl td { font-size: 7.4pt; padding: 3pt 4pt; border: 0.5pt solid #64748b; vertical-align: top; word-wrap: break-word; }
            .center { text-align: center; }
            .num { text-align: right; }
            .mono { font-family: "Liberation Sans", sans-serif; font-size: 7.1pt; }
            .empty-box { border: 0.6pt solid #64748b; background-color: #f8fafc; padding: 7pt 9pt; font-size: 8pt; font-style: italic; color: #334155; margin-bottom: 8pt; }
            .cert-box { border: 1pt solid #111827; padding: 7pt 9pt; margin-top: 10pt; page-break-inside: avoid; }
            .cert-title { font-size: 8.2pt; font-weight: bold; text-transform: uppercase; color: #111827; margin-bottom: 3pt; }
            .cert-body { font-size: 7.6pt; color: #1f2937; margin-bottom: 14pt; }
            .sig-grid { width: 100%; border-collapse: collapse; }
            .sig-line { border-bottom: 0.8pt solid #111827; height: 14pt; }
            .sig-lbl { font-size: 6.8pt; color: #334155; margin-top: 2pt; }
            .privacy-footer { border-top: 0.6pt solid #475569; margin-top: 8pt; padding-top: 3pt; font-size: 6.8pt; font-style: italic; color: #334155; }
            .badge-45d { display: inline-block; border: 0.6pt solid #111827; background-color: #f1f5f9; font-size: 6.2pt; font-weight: bold; padding: 0.5pt 3pt; margin-right: 2pt; }
            """;
}
