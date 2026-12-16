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
import java.time.LocalDate;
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
 * Pure-JVM, fail-closed OpenHTMLtoPDF renderer for the official Michigan CA-60 Cumulative Record Folder PDF.
 *
 * <p>Security invariants match {@link CountDayAuditBinderRenderer}: DOCTYPE/XXE disabled, unconditional
 * fail-closed {@code ZERO_EXTERNAL_URI_RESOLVER}, pre- and post-resolve {@code ExternalResourceAccessControl},
 * refused protocol {@code FSStreamFactory}, embedded Liberation Sans Unicode font with glyph verification,
 * and sanitized PDF metadata ({@code Creator} and {@code Producer} equal {@code "Hydrogen SIS"}).
 */
public final class MichiganCa60PacketRenderer {

    public static final String FERPA_REDISCLOSURE_NOTICE =
            "FERPA Notice (34 CFR 99.33): These education records are disclosed on the condition that the "
                    + "receiving party will not disclose them to any other party without prior written consent "
                    + "of the parent or eligible student, except as authorized by law.";

    private static final String METADATA_IDENTITY = "Hydrogen SIS";
    private static final String BASE_DOCUMENT_URI = "hydrogen://ca60-packet/";
    private static final String EMBEDDED_FONT_RESOURCE = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
    private static final byte[] EMBEDDED_FONT_BYTES = loadEmbeddedFontBytes();
    private static final CmapLookup EMBEDDED_FONT_CMAP = loadEmbeddedFontCmap(EMBEDDED_FONT_BYTES);
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US);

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

    public MichiganCa60PacketRenderer() {
        this(uri -> {});
    }

    public MichiganCa60PacketRenderer(Consumer<String> blockedResourceListener) {
        this.blockedResourceListener = Objects.requireNonNull(blockedResourceListener, "blockedResourceListener");
    }

    public String renderXhtml(MichiganCa60PacketDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String title = buildDocumentTitle(doc);
        StringBuilder sb = new StringBuilder(16384);
        sb.append("<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"en\">\n")
                .append("<head>\n")
                .append("  <meta http-equiv=\"Content-Type\" content=\"application/xhtml+xml; charset=UTF-8\" />\n")
                .append("  <title>").append(XmlEscaper.escape(title)).append("</title>\n")
                .append("  <style type=\"text/css\">\n")
                .append(CA60_CSS)
                .append("  </style>\n")
                .append("</head>\n")
                .append("<body>\n");

        sb.append("<div class=\"ca60-sheet\">\n");
        appendMasthead(sb, doc);
        appendDemographicsSection(sb, doc);
        appendGuardiansSection(sb, doc.guardians());
        appendEnrollmentHistorySection(sb, doc.enrollmentHistory());
        appendAttendanceSummarySection(sb, doc.attendanceSummary());
        appendTranscriptSection(sb, doc);
        appendMmcProgressSection(sb, doc.mmcProgress());
        appendImmunizationSummarySection(sb, doc.immunizationSummary());
        appendStatementsOfDisagreementSection(sb, doc.statementsOfDisagreement());
        appendCertificationAndPolicyFooter(sb, doc);
        sb.append("</div>\n");

        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    public byte[] renderPdf(MichiganCa60PacketDocument doc) {
        Objects.requireNonNull(doc, "doc");
        String xhtml = renderXhtml(doc);
        String title = XmlEscaper.stripIllegalXml10Chars(buildDocumentTitle(doc));
        return renderXhtmlToPdf(xhtml, title);
    }

    // ---- XHTML Builders ---------------------------------------------------------------------------------

    private static String buildDocumentTitle(MichiganCa60PacketDocument doc) {
        String name = doc.student().legalFullName();
        return "Michigan CA-60 Cumulative Record - " + (name.isBlank() ? "Student" : name);
    }

    private static void appendMasthead(StringBuilder sb, MichiganCa60PacketDocument doc) {
        DistrictHeader d = doc.district();
        sb.append("<div class=\"ferpa-banner\">OFFICIAL MICHIGAN CA-60 CUMULATIVE RECORD &#183; ")
                .append("CONFIDENTIAL EDUCATIONAL RECORD (FERPA)</div>\n");
        sb.append("<table class=\"masthead\"><tr>\n")
                .append("  <td style=\"width:66%;\">\n")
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
                .append("    <div>Form: <strong>Michigan CA-60 Cumulative Folder</strong></div>\n")
                .append("    <div>Prepared On: <strong>").append(XmlEscaper.escape(formatShortDate(doc.generatedOn()))).append("</strong></div>\n")
                .append("    <div>Authority: <strong>MCL 380.1135</strong></div>\n")
                .append("  </td>\n")
                .append("</tr></table>\n");
    }

    private static void appendDemographicsSection(StringBuilder sb, MichiganCa60PacketDocument doc) {
        StudentHeader s = doc.student();
        String fullLegalName = buildLegalName(s.legalLastName(), s.legalFirstName(), doc.middleName());
        sb.append("<div class=\"sec-heading\">1. Student Demographics &amp; Identification</div>\n")
                .append("<table class=\"kv-grid\">\n")
                .append("  <tr>\n")
                .append("    <td style=\"width:38%;\"><div class=\"kv-lbl\">Legal Name (Last, First Middle)</div><div class=\"kv-val\"><strong>")
                .append(escOrDash(fullLegalName)).append("</strong></div></td>\n")
                .append("    <td style=\"width:18%;\"><div class=\"kv-lbl\">Date of Birth</div><div class=\"kv-val mono\">")
                .append(XmlEscaper.escape(formatShortDate(s.birthDate()))).append("</div></td>\n")
                .append("    <td style=\"width:22%;\"><div class=\"kv-lbl\">State UIC</div><div class=\"kv-val mono\">")
                .append(escOrDash(s.stateUic())).append("</div></td>\n")
                .append("    <td style=\"width:22%;\"><div class=\"kv-lbl\">Local Student ID</div><div class=\"kv-val mono\">")
                .append(escOrDash(s.sisId())).append("</div></td>\n")
                .append("  </tr>\n")
                .append("  <tr>\n")
                .append("    <td><div class=\"kv-lbl\">Residential Address</div><div class=\"kv-val\">")
                .append(escOrDash(doc.homeAddress())).append("</div></td>\n")
                .append("    <td><div class=\"kv-lbl\">Current Grade</div><div class=\"kv-val\">")
                .append(escOrDash(s.gradeLevel())).append("</div></td>\n")
                .append("    <td><div class=\"kv-lbl\">Gender / Grad Cohort</div><div class=\"kv-val\">")
                .append(escOrDash(doc.gender())).append(" &#183; ")
                .append(s.graduationYear() == null ? "-" : XmlEscaper.escape(String.valueOf(s.graduationYear())))
                .append("</div></td>\n")
                .append("    <td><div class=\"kv-lbl\">Enrollment Status</div><div class=\"kv-val\">")
                .append(escOrDash(formatStatusLabel(doc.studentStatus()))).append("</div></td>\n")
                .append("  </tr>\n")
                .append("</table>\n");
    }

    private static void appendGuardiansSection(StringBuilder sb, List<MichiganCa60PacketDocument.GuardianEntry> guardians) {
        sb.append("<div class=\"sec-heading\">2. Parent &amp; Legal Guardian Contacts</div>\n");
        if (guardians.isEmpty()) {
            sb.append("<div class=\"empty-box\">No active guardian contact records on file.</div>\n");
            return;
        }
        sb.append("<table class=\"data-tbl\">\n")
                .append("  <thead><tr>\n")
                .append("    <th style=\"width:26%;\">Guardian Name</th>\n")
                .append("    <th style=\"width:15%;\">Relationship</th>\n")
                .append("    <th style=\"width:18%;\">Primary Phone</th>\n")
                .append("    <th style=\"width:25%;\">Email</th>\n")
                .append("    <th style=\"width:8%;\" class=\"center\">Ed Rights</th>\n")
                .append("    <th style=\"width:8%;\" class=\"center\">Resides</th>\n")
                .append("  </tr></thead>\n")
                .append("  <tbody>\n");
        for (MichiganCa60PacketDocument.GuardianEntry g : guardians) {
            sb.append("    <tr>")
                    .append("<td><strong>").append(escOrDash(g.fullName())).append("</strong></td>")
                    .append("<td>").append(escOrDash(g.relationship())).append("</td>")
                    .append("<td class=\"mono\">").append(escOrDash(g.primaryPhone())).append("</td>")
                    .append("<td class=\"mono\">").append(escOrDash(g.email())).append("</td>")
                    .append("<td class=\"center\">").append(g.educationalRights() ? "Yes" : "No").append("</td>")
                    .append("<td class=\"center\">").append(g.livesWith() ? "Yes" : "No").append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendEnrollmentHistorySection(StringBuilder sb, List<MichiganCa60PacketDocument.EnrollmentEntry> rows) {
        sb.append("<div class=\"sec-heading\">3. District Enrollment History</div>\n");
        if (rows.isEmpty()) {
            sb.append("<div class=\"empty-box\">No historical enrollment records on file.</div>\n");
            return;
        }
        sb.append("<table class=\"data-tbl\">\n")
                .append("  <thead><tr>\n")
                .append("    <th style=\"width:12%;\">School Year</th>\n")
                .append("    <th style=\"width:28%;\">Building / School</th>\n")
                .append("    <th style=\"width:7%;\" class=\"center\">Grade</th>\n")
                .append("    <th style=\"width:12%;\">Entry Date</th>\n")
                .append("    <th style=\"width:12%;\">Exit Date</th>\n")
                .append("    <th style=\"width:9%;\" class=\"center\">Entry Code</th>\n")
                .append("    <th style=\"width:9%;\" class=\"center\">Exit Code</th>\n")
                .append("    <th style=\"width:11%;\">Status</th>\n")
                .append("  </tr></thead>\n")
                .append("  <tbody>\n");
        for (MichiganCa60PacketDocument.EnrollmentEntry e : rows) {
            sb.append("    <tr>")
                    .append("<td class=\"mono\">").append(escOrDash(e.schoolYearName())).append("</td>")
                    .append("<td><strong>").append(escOrDash(e.schoolName())).append("</strong></td>")
                    .append("<td class=\"center\">").append(escOrDash(e.gradeLevel())).append("</td>")
                    .append("<td class=\"mono\">").append(XmlEscaper.escape(formatShortDate(e.startDate()))).append("</td>")
                    .append("<td class=\"mono\">").append(XmlEscaper.escape(formatShortDate(e.endDate()))).append("</td>")
                    .append("<td class=\"center mono\">").append(escOrDash(e.entryCode())).append("</td>")
                    .append("<td class=\"center mono\">").append(escOrDash(e.exitCode())).append("</td>")
                    .append("<td>").append(escOrDash(formatStatusLabel(e.status()))).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendAttendanceSummarySection(StringBuilder sb, List<MichiganCa60PacketDocument.AttendanceYearSummary> rows) {
        sb.append("<div class=\"sec-heading\">4. Annual Attendance Summary by School Year</div>\n");
        if (rows.isEmpty()) {
            sb.append("<div class=\"empty-box\">No summarized daily attendance records on file.</div>\n");
            return;
        }
        sb.append("<table class=\"data-tbl\">\n")
                .append("  <thead><tr>\n")
                .append("    <th style=\"width:20%;\">School Year</th>\n")
                .append("    <th style=\"width:13%;\" class=\"num\">Days Present</th>\n")
                .append("    <th style=\"width:14%;\" class=\"num\">Excused Abs</th>\n")
                .append("    <th style=\"width:15%;\" class=\"num\">Unexcused Abs</th>\n")
                .append("    <th style=\"width:12%;\" class=\"num\">Tardies</th>\n")
                .append("    <th style=\"width:13%;\" class=\"num\">Total Days</th>\n")
                .append("    <th style=\"width:13%;\" class=\"num\">Attendance %</th>\n")
                .append("  </tr></thead>\n")
                .append("  <tbody>\n");
        for (MichiganCa60PacketDocument.AttendanceYearSummary a : rows) {
            sb.append("    <tr>")
                    .append("<td><strong>").append(escOrDash(a.schoolYearName())).append("</strong></td>")
                    .append("<td class=\"num mono\">").append(a.daysPresent()).append("</td>")
                    .append("<td class=\"num mono\">").append(a.daysExcusedAbsent()).append("</td>")
                    .append("<td class=\"num mono\">").append(a.daysUnexcusedAbsent()).append("</td>")
                    .append("<td class=\"num mono\">").append(a.daysTardy()).append("</td>")
                    .append("<td class=\"num mono\">").append(a.totalDaysRecorded()).append("</td>")
                    .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatDecimal(a.attendanceRatePct(), 1))).append("%</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendTranscriptSection(StringBuilder sb, MichiganCa60PacketDocument doc) {
        sb.append("<div class=\"sec-heading\">5. Academic Transcript &amp; Credit Summary</div>\n")
                .append("<table class=\"kpi-grid\"><tr>\n")
                .append("  <td><div class=\"kpi-lbl\">Cumulative Unweighted GPA</div><div class=\"kpi-val\">")
                .append(XmlEscaper.escape(formatDecimal(doc.cumulativeUnweightedGpa(), 3))).append("</div></td>\n")
                .append("  <td><div class=\"kpi-lbl\">Cumulative Weighted GPA</div><div class=\"kpi-val\">")
                .append(XmlEscaper.escape(formatDecimal(doc.cumulativeWeightedGpa(), 3))).append("</div></td>\n")
                .append("  <td><div class=\"kpi-lbl\">Credits Attempted</div><div class=\"kpi-val\">")
                .append(XmlEscaper.escape(formatDecimal(doc.totalCreditsAttempted(), 2))).append("</div></td>\n")
                .append("  <td class=\"kpi-accent\"><div class=\"kpi-lbl\">Credits Earned</div><div class=\"kpi-val\">")
                .append(XmlEscaper.escape(formatDecimal(doc.totalCreditsEarned(), 2))).append("</div></td>\n")
                .append("</tr></table>\n");

        List<MichiganCa60PacketDocument.TranscriptCourseEntry> courses = doc.transcriptCourses();
        if (courses.isEmpty()) {
            sb.append("<div class=\"empty-box\">No posted academic transcript courses on file.</div>\n");
            return;
        }
        sb.append("<table class=\"data-tbl\">\n")
                .append("  <thead><tr>\n")
                .append("    <th style=\"width:10%;\">Year</th>\n")
                .append("    <th style=\"width:11%;\">Term</th>\n")
                .append("    <th style=\"width:5%;\" class=\"center\">Gr</th>\n")
                .append("    <th style=\"width:12%;\">Code</th>\n")
                .append("    <th style=\"width:28%;\">Course Title</th>\n")
                .append("    <th style=\"width:12%;\">Subject</th>\n")
                .append("    <th style=\"width:6%;\" class=\"center\">Mark</th>\n")
                .append("    <th style=\"width:8%;\" class=\"num\">Att</th>\n")
                .append("    <th style=\"width:8%;\" class=\"num\">Earn</th>\n")
                .append("  </tr></thead>\n")
                .append("  <tbody>\n");
        for (MichiganCa60PacketDocument.TranscriptCourseEntry c : courses) {
            sb.append("    <tr>")
                    .append("<td class=\"mono\">").append(escOrDash(c.schoolYearName())).append("</td>")
                    .append("<td>").append(escOrDash(c.termLabel())).append("</td>")
                    .append("<td class=\"center\">").append(escOrDash(c.gradeLevel())).append("</td>")
                    .append("<td class=\"mono\">").append(escOrDash(c.courseCode())).append("</td>")
                    .append("<td><strong>").append(escOrDash(c.courseTitle())).append("</strong></td>")
                    .append("<td>").append(escOrDash(c.subjectArea())).append("</td>")
                    .append("<td class=\"center mono\"><strong>").append(escOrDash(c.letterGrade())).append("</strong></td>")
                    .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatDecimal(c.creditsAttempted(), 2))).append("</td>")
                    .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatDecimal(c.creditsEarned(), 2))).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendMmcProgressSection(StringBuilder sb, MichiganCa60PacketDocument.MmcProgressSummary mmc) {
        sb.append("<div class=\"sec-heading\">6. Michigan Merit Curriculum (MMC) Graduation Progress</div>\n")
                .append("<div class=\"rule-note\">Overall Status: <strong>")
                .append(escOrDash(mmc.statusLabel()))
                .append("</strong> &#183; Credits Earned: <strong>")
                .append(XmlEscaper.escape(formatDecimal(mmc.creditsEarned(), 2)))
                .append("</strong> / ")
                .append(XmlEscaper.escape(formatDecimal(mmc.creditsRequired(), 2)))
                .append(" Required</div>\n");

        if (mmc.areas().isEmpty()) {
            sb.append("<div class=\"empty-box\">No Michigan Merit Curriculum area breakdown recorded.</div>\n");
            return;
        }
        sb.append("<table class=\"data-tbl\">\n")
                .append("  <thead><tr>\n")
                .append("    <th style=\"width:46%;\">Requirement Area</th>\n")
                .append("    <th style=\"width:18%;\" class=\"num\">Credits Earned</th>\n")
                .append("    <th style=\"width:18%;\" class=\"num\">Credits Required</th>\n")
                .append("    <th style=\"width:18%;\" class=\"center\">Requirement Status</th>\n")
                .append("  </tr></thead>\n")
                .append("  <tbody>\n");
        for (MichiganCa60PacketDocument.MmcAreaRow area : mmc.areas()) {
            sb.append("    <tr>")
                    .append("<td><strong>").append(escOrDash(area.areaLabel())).append("</strong></td>")
                    .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatDecimal(area.creditsEarned(), 2))).append("</td>")
                    .append("<td class=\"num mono\">").append(XmlEscaper.escape(formatDecimal(area.creditsRequired(), 2))).append("</td>")
                    .append("<td class=\"center\">").append(area.met() ? "Met" : "In Progress").append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendImmunizationSummarySection(StringBuilder sb, MichiganCa60PacketDocument.ImmunizationSummary imm) {
        sb.append("<div class=\"sec-heading\">7. Michigan Immunization (MCIR) Compliance Summary</div>\n")
                .append("<table class=\"kv-grid\"><tr>\n")
                .append("  <td style=\"width:28%;\"><div class=\"kv-lbl\">MCIR Compliance Status</div><div class=\"kv-val\"><strong>")
                .append(escOrDash(formatMcirStatus(imm.mcirStatus()))).append("</strong></div></td>\n")
                .append("  <td style=\"width:22%;\"><div class=\"kv-lbl\">Reportable Cohort</div><div class=\"kv-val\">")
                .append(escOrDash(imm.cohortLabel())).append("</div></td>\n")
                .append("  <td style=\"width:18%;\"><div class=\"kv-lbl\">Verified Doses</div><div class=\"kv-val mono\">")
                .append(imm.recordedDoseCount()).append("</div></td>\n")
                .append("  <td style=\"width:16%;\"><div class=\"kv-lbl\">Active Waiver</div><div class=\"kv-val\">")
                .append(imm.hasApprovedWaiver() ? "Yes (On File)" : "No").append("</div></td>\n")
                .append("  <td style=\"width:16%;\"><div class=\"kv-lbl\">Last Reconciled</div><div class=\"kv-val mono\">")
                .append(XmlEscaper.escape(formatShortDate(imm.lastVerifiedDate()))).append("</div></td>\n")
                .append("</tr></table>\n");
    }

    private static void appendStatementsOfDisagreementSection(StringBuilder sb, List<String> statements) {
        if (statements == null || statements.isEmpty()) {
            return;
        }
        sb.append("<div class=\"sec-heading\">8. FERPA Statements of Disagreement (34 CFR 99.21)</div>\n");
        for (int i = 0; i < statements.size(); i++) {
            sb.append("<div class=\"disagreement-box\"><strong>Statement ")
                    .append(i + 1)
                    .append(":</strong> ")
                    .append(XmlEscaper.escape(statements.get(i)))
                    .append("</div>\n");
        }
    }

    private static void appendCertificationAndPolicyFooter(StringBuilder sb, MichiganCa60PacketDocument doc) {
        sb.append("<div class=\"cert-box\">\n")
                .append("  <div class=\"cert-title\">Registrar Cumulative Record Transfer Certification</div>\n")
                .append("  <div class=\"cert-body\">I certify that this Michigan CA-60 Cumulative Record packet is an accurate ")
                .append("extract of official educational records maintained by ")
                .append(XmlEscaper.escape(doc.district().districtName()))
                .append(" as of ").append(XmlEscaper.escape(formatShortDate(doc.generatedOn())))
                .append(", transmitted in accordance with FERPA (20 U.S.C. 1232g) and Michigan MCL 380.1135.</div>\n")
                .append("  <table class=\"sig-grid\"><tr>\n")
                .append("    <td style=\"width:48%;\"><div class=\"sig-line\">&#160;</div><div class=\"sig-lbl\">District Registrar / Records Custodian Signature &amp; Date</div></td>\n")
                .append("    <td style=\"width:4%;\">&#160;</td>\n")
                .append("    <td style=\"width:48%;\"><div class=\"sig-line\">&#160;</div><div class=\"sig-lbl\">Receiving School Verification &amp; Date Received</div></td>\n")
                .append("  </tr></table>\n")
                .append("</div>\n")
                .append("<div class=\"redisclosure-notice\">")
                .append(XmlEscaper.escape(FERPA_REDISCLOSURE_NOTICE))
                .append("</div>\n")
                .append("<div class=\"privacy-footer\">CONFIDENTIAL EDUCATIONAL RECORD (FERPA). ")
                .append("Tier-3 sealed clinical, counseling, housing-stability (McKinney-Vento), and confidential discipline ")
                .append("files are strictly excluded from CA-60 transfer packets per district policy.</div>\n");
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
            throw new DocumentRenderException("Failed to render Michigan CA-60 Cumulative Record PDF", e);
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
        try (InputStream in = MichiganCa60PacketRenderer.class.getResourceAsStream(EMBEDDED_FONT_RESOURCE)) {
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
                                "Unrepresentable Unicode character U+%04X in CA-60 PDF document; cannot silently substitute '#'.",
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

    private static String buildLegalName(String last, String first, String middle) {
        StringBuilder out = new StringBuilder();
        if (last != null && !last.isBlank()) {
            out.append(last.strip());
        }
        if (first != null && !first.isBlank()) {
            if (!out.isEmpty()) {
                out.append(", ");
            }
            out.append(first.strip());
        }
        if (middle != null && !middle.isBlank()) {
            if (!out.isEmpty()) {
                out.append(" ");
            }
            out.append(middle.strip());
        }
        return out.toString();
    }

    private static String formatShortDate(LocalDate date) {
        return date == null ? "-" : SHORT_DATE.format(date);
    }

    private static String formatDecimal(BigDecimal value, int scale) {
        BigDecimal safe = value == null ? BigDecimal.ZERO : value;
        return safe.setScale(scale, RoundingMode.HALF_UP).toPlainString();
    }

    private static String formatStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "-";
        }
        return switch (status.strip().toLowerCase(Locale.ROOT)) {
            case "active" -> "Active";
            case "inactive" -> "Inactive";
            case "withdrawn" -> "Withdrawn";
            case "transferred" -> "Transferred";
            case "graduated" -> "Graduated";
            case "cancelled" -> "Cancelled";
            default -> status.strip();
        };
    }

    private static String formatMcirStatus(String status) {
        if (status == null || status.isBlank()) {
            return "Not Recorded";
        }
        return switch (status.strip().toLowerCase(Locale.ROOT)) {
            case "complete" -> "Complete";
            case "provisional" -> "Provisional";
            case "waived" -> "Waived (Certified)";
            case "incomplete" -> "Incomplete";
            case "not_required" -> "Not Required";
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

    private static final String CA60_CSS = """
            @page { size: letter portrait; margin: 0.45in; }
            body { font-family: "Hydrogen Sans", "Liberation Sans", sans-serif; font-size: 8pt; line-height: 1.3; color: #111827; margin: 0; padding: 0; }
            .ca60-sheet { width: 100%; }
            .ferpa-banner { background-color: #111827; color: #ffffff; font-size: 7.4pt; font-weight: bold; text-align: center; padding: 3.5pt 6pt; letter-spacing: 0.4pt; margin-bottom: 6pt; }
            .masthead { width: 100%; border-collapse: collapse; border-bottom: 1.5pt solid #111827; margin-bottom: 8pt; }
            .masthead td { vertical-align: bottom; padding: 0 0 5pt 0; }
            .mh-district { font-size: 11.5pt; font-weight: bold; color: #111827; }
            .mh-code { font-size: 8.5pt; font-weight: normal; color: #334155; }
            .mh-sub { font-size: 8pt; color: #334155; margin-top: 1pt; }
            .mh-right { text-align: right; font-size: 7.5pt; color: #1f2937; }
            .sec-heading { font-size: 8.8pt; font-weight: bold; text-transform: uppercase; color: #111827; border-bottom: 1pt solid #111827; padding-bottom: 2pt; margin: 8pt 0 5pt 0; page-break-after: avoid; }
            .rule-note { border: 0.6pt solid #475569; background-color: #f8fafc; padding: 4pt 6pt; font-size: 7.4pt; color: #1f2937; margin-bottom: 5pt; }
            .kv-grid { width: 100%; border-collapse: collapse; table-layout: fixed; margin-bottom: 6pt; }
            .kv-grid td { border: 0.6pt solid #475569; padding: 4pt 5pt; vertical-align: top; background-color: #ffffff; }
            .kv-lbl { font-size: 6.4pt; font-weight: bold; text-transform: uppercase; color: #334155; }
            .kv-val { font-size: 8pt; color: #111827; margin-top: 1.5pt; word-wrap: break-word; }
            .kpi-grid { width: 100%; border-collapse: collapse; table-layout: fixed; margin-bottom: 6pt; }
            .kpi-grid td { border: 0.75pt solid #111827; padding: 4.5pt 6pt; vertical-align: top; background-color: #ffffff; }
            .kpi-grid td.kpi-accent { background-color: #f1f5f9; }
            .kpi-lbl { font-size: 6.4pt; font-weight: bold; text-transform: uppercase; color: #334155; }
            .kpi-val { font-size: 11pt; font-weight: bold; color: #111827; margin-top: 1.5pt; }
            table.data-tbl { width: 100%; border-collapse: collapse; margin-bottom: 6pt; }
            table.data-tbl thead { display: table-header-group; }
            table.data-tbl tr { page-break-inside: avoid; }
            table.data-tbl th { background-color: #e2e8f0; color: #111827; font-weight: bold; font-size: 6.8pt; text-transform: uppercase; text-align: left; padding: 3pt 4pt; border: 0.6pt solid #334155; }
            table.data-tbl td { font-size: 7.3pt; padding: 2.8pt 4pt; border: 0.5pt solid #64748b; vertical-align: top; word-wrap: break-word; }
            .center { text-align: center; }
            .num { text-align: right; }
            .mono { font-family: "Liberation Sans", sans-serif; font-size: 7.1pt; }
            .empty-box { border: 0.6pt solid #64748b; background-color: #f8fafc; padding: 6pt 8pt; font-size: 7.6pt; font-style: italic; color: #334155; margin-bottom: 6pt; }
            .cert-box { border: 1pt solid #111827; padding: 7pt 9pt; margin-top: 10pt; page-break-inside: avoid; }
            .cert-title { font-size: 8pt; font-weight: bold; text-transform: uppercase; color: #111827; margin-bottom: 3pt; }
            .cert-body { font-size: 7.5pt; color: #1f2937; margin-bottom: 14pt; }
            .sig-grid { width: 100%; border-collapse: collapse; }
            .sig-line { border-bottom: 0.8pt solid #111827; height: 14pt; }
            .sig-lbl { font-size: 6.8pt; color: #334155; margin-top: 2pt; }
            .disagreement-box { border: 0.6pt solid #334155; background-color: #f8fafc; padding: 4.5pt 6pt; font-size: 7.4pt; color: #111827; margin-bottom: 5pt; page-break-inside: avoid; }
            .redisclosure-notice { border: 0.75pt solid #111827; background-color: #f8fafc; margin-top: 8pt; padding: 4.5pt 6pt; font-size: 7pt; font-weight: bold; color: #111827; page-break-inside: avoid; }
            .privacy-footer { border-top: 0.6pt solid #475569; margin-top: 6pt; padding-top: 3pt; font-size: 6.8pt; font-style: italic; color: #334155; }
            """;
}
