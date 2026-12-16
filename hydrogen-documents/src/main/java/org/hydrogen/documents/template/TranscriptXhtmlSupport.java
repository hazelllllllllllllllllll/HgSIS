package org.hydrogen.documents.template;

import static org.hydrogen.documents.template.TemplateFormatters.appendMasthead;
import static org.hydrogen.documents.template.TemplateFormatters.closeDocument;
import static org.hydrogen.documents.template.TemplateFormatters.esc;
import static org.hydrogen.documents.template.TemplateFormatters.escOrDash;
import static org.hydrogen.documents.template.TemplateFormatters.formatCredits;
import static org.hydrogen.documents.template.TemplateFormatters.formatDate;
import static org.hydrogen.documents.template.TemplateFormatters.formatGpa;
import static org.hydrogen.documents.template.TemplateFormatters.formatLongDate;
import static org.hydrogen.documents.template.TemplateFormatters.openDocument;

import org.hydrogen.documents.StudentHeader;
import org.hydrogen.documents.TranscriptDocument;

/**
 * Shared XHTML generator for official and unofficial high-school academic transcripts.
 */
final class TranscriptXhtmlSupport {

    private TranscriptXhtmlSupport() {}

    static String render(TranscriptDocument doc, boolean officialMode) {
        StringBuilder sb = new StringBuilder(4096);
        String docTitle = officialMode ? "Official Academic Transcript" : "Unofficial Transcript";
        openDocument(sb, docTitle);

        if (!officialMode) {
            sb.append("<div class=\"unofficial-watermark\">UNOFFICIAL COPY</div>\n");
        }

        appendMasthead(sb, doc.district());

        String bannerClass = officialMode ? "banner-official" : "banner-unofficial";
        String bannerText = officialMode ? "OFFICIAL ACADEMIC TRANSCRIPT" : "UNOFFICIAL TRANSCRIPT - UNOFFICIAL COPY";
        sb.append("<table class=\"banner-table ").append(bannerClass).append("\"><tr>")
                .append("<td class=\"banner-title\">").append(bannerText).append("</td>")
                .append("<td class=\"banner-date\">Issued: ").append(esc(formatLongDate(doc.issuedDate()))).append("</td>")
                .append("</tr></table>\n");

        appendStudentBlock(sb, doc.student());
        appendCourseHistory(sb, doc);
        appendCumulativeSummaryAndMmc(sb, doc, officialMode);
        appendAmendments(sb, doc);
        appendFooterSignature(sb, doc, officialMode);

        closeDocument(sb);
        return sb.toString();
    }

    private static void appendStudentBlock(StringBuilder sb, StudentHeader student) {
        String gradYear = student.graduationYear() == null ? "-" : String.valueOf(student.graduationYear());
        sb.append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">Student Legal Name:</td>")
                .append("<td class=\"val\">").append(escOrDash(student.legalFullName())).append("</td>")
                .append("<td class=\"label\">State UIC:</td>")
                .append("<td class=\"val\">").append(escOrDash(student.stateUic())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Date of Birth:</td>")
                .append("<td class=\"val\">").append(esc(formatDate(student.birthDate()))).append("</td>")
                .append("<td class=\"label\">SIS ID:</td>")
                .append("<td class=\"val\">").append(escOrDash(student.sisId())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Grade / Cohort Year:</td>")
                .append("<td class=\"val\">Grade ").append(escOrDash(student.gradeLevel()))
                .append(" (Class of ").append(esc(gradYear)).append(")</td>")
                .append("<td class=\"label\">Entry Date:</td>")
                .append("<td class=\"val\">").append(esc(formatDate(student.entryDate()))).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");
    }

    private static void appendCourseHistory(StringBuilder sb, TranscriptDocument doc) {
        sb.append("<div class=\"section-heading\">Academic Course History (High School Credit)</div>\n");
        if (doc.terms().isEmpty()) {
            sb.append("<p class=\"muted\">No high school credit entries recorded.</p>\n");
            return;
        }

        for (TranscriptDocument.TermBlock term : doc.terms()) {
            sb.append("<div class=\"term-heading\">")
                    .append(esc(term.schoolYearName()))
                    .append(" - ")
                    .append(esc(term.termName()));
            if (!term.schoolName().isBlank()) {
                sb.append(" (").append(esc(term.schoolName())).append(")");
            }
            if (term.termGpa() != null) {
                sb.append(" &#160;|&#160; Term GPA: ").append(esc(formatGpa(term.termGpa())));
            }
            sb.append("</div>\n");

            sb.append("<table class=\"grid\">\n")
                    .append("  <thead><tr>")
                    .append("<th style=\"width:11%;\">Code</th>")
                    .append("<th style=\"width:9%;\">SCED</th>")
                    .append("<th style=\"width:35%;\">Course Title</th>")
                    .append("<th style=\"width:10%;\">Tier</th>")
                    .append("<th class=\"num\" style=\"width:7%;\">Mark</th>")
                    .append("<th class=\"num\" style=\"width:8%;\">Att.</th>")
                    .append("<th class=\"num\" style=\"width:8%;\">Earn.</th>")
                    .append("<th style=\"width:12%;\">Notes</th>")
                    .append("</tr></thead>\n")
                    .append("  <tbody>\n");

            for (TranscriptDocument.CourseRow row : term.courses()) {
                String joinedNotes = row.notes().isEmpty() ? "" : String.join("; ", row.notes());
                sb.append("    <tr>")
                        .append("<td>").append(escOrDash(row.courseCode())).append("</td>")
                        .append("<td>").append(escOrDash(row.scedCode())).append("</td>")
                        .append("<td>").append(esc(row.courseTitle())).append("</td>")
                        .append("<td>").append(escOrDash(row.weightTier())).append("</td>")
                        .append("<td class=\"num\">").append(esc(row.mark())).append("</td>")
                        .append("<td class=\"num\">").append(esc(formatCredits(row.creditsAttempted()))).append("</td>")
                        .append("<td class=\"num\">").append(esc(formatCredits(row.creditsEarned()))).append("</td>")
                        .append("<td>").append(esc(joinedNotes)).append("</td>")
                        .append("</tr>\n");
            }
            sb.append("  </tbody>\n</table>\n");
        }
    }

    private static void appendCumulativeSummaryAndMmc(StringBuilder sb, TranscriptDocument doc, boolean officialMode) {
        TranscriptDocument.GpaSummary gpa = doc.gpaSummary();
        TranscriptDocument.MmcSummary mmc = doc.mmcSummary();

        sb.append("<div class=\"section-heading\">Cumulative Academic Summary</div>\n")
                .append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">Cumulative Unweighted GPA:</td>")
                .append("<td class=\"val num\">").append(esc(formatGpa(gpa.unweightedGpa()))).append("</td>")
                .append("<td class=\"label\">Total Credits Attempted:</td>")
                .append("<td class=\"val num\">").append(esc(formatCredits(gpa.totalCreditsAttempted()))).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Cumulative Weighted GPA:</td>")
                .append("<td class=\"val num\">").append(esc(formatGpa(gpa.weightedGpa()))).append("</td>")
                .append("<td class=\"label\">Total Credits Earned:</td>")
                .append("<td class=\"val num\">").append(esc(formatCredits(gpa.totalCreditsEarned()))).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Graduation Audit Status:</td>")
                .append("<td class=\"val\">");
        if (mmc != null) {
            sb.append(esc(mmc.overallStatus()))
                    .append(" (")
                    .append(esc(formatCredits(mmc.totalEarned())))
                    .append(" / ")
                    .append(esc(formatCredits(mmc.totalRequired())))
                    .append(")");
        } else {
            sb.append("Not Evaluated");
        }
        sb.append("</td>")
                .append("<td class=\"label\">Recorded HS Courses:</td>")
                .append("<td class=\"val num\">").append(gpa.recordedCourseCount()).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");

        if (mmc != null && !mmc.areas().isEmpty()) {
            sb.append("<div class=\"section-heading\">Michigan Merit Curriculum (MMC) Progress</div>\n")
                    .append("<table class=\"grid\">\n")
                    .append("  <thead><tr>")
                    .append("<th style=\"width:44%;\">Subject Area</th>")
                    .append("<th class=\"num\" style=\"width:13%;\">Earned</th>")
                    .append("<th class=\"num\" style=\"width:13%;\">Required</th>")
                    .append("<th class=\"num\" style=\"width:13%;\">Remaining</th>")
                    .append("<th style=\"width:17%;\">Status</th>")
                    .append("</tr></thead>\n")
                    .append("  <tbody>\n");

            for (TranscriptDocument.MmcAreaRow area : mmc.areas()) {
                String status = area.met() ? "Met" : "In Progress";
                // Suppress (PC) marker on external official transcripts (34 CFR 104.4 / P1-21).
                if (!officialMode && area.personalCurriculumOverride()) {
                    status = status + " (PC)";
                }
                sb.append("    <tr>")
                        .append("<td>").append(esc(area.subjectArea())).append("</td>")
                        .append("<td class=\"num\">").append(esc(formatCredits(area.earned()))).append("</td>")
                        .append("<td class=\"num\">").append(esc(formatCredits(area.required()))).append("</td>")
                        .append("<td class=\"num\">").append(esc(formatCredits(area.remaining()))).append("</td>")
                        .append("<td>").append(esc(status)).append("</td>")
                        .append("</tr>\n");
            }
            sb.append("  </tbody>\n</table>\n");
        }
    }

    private static void appendAmendments(StringBuilder sb, TranscriptDocument doc) {
        if (doc.amendments().isEmpty()) {
            return;
        }
        sb.append("<div class=\"section-heading\">Append-Only Transcript Amendment Footnotes</div>\n")
                .append("<table class=\"grid\">\n")
                .append("  <thead><tr>")
                .append("<th style=\"width:14%;\">Amendment</th>")
                .append("<th style=\"width:12%;\">Date</th>")
                .append("<th style=\"width:12%;\">Course</th>")
                .append("<th style=\"width:14%;\">Mark Change</th>")
                .append("<th style=\"width:30%;\">Reason</th>")
                .append("<th style=\"width:18%;\">Authorized By</th>")
                .append("</tr></thead>\n")
                .append("  <tbody>\n");

        for (TranscriptDocument.AmendmentFootnote fn : doc.amendments()) {
            String change = (fn.previousMark().isBlank() ? "-" : fn.previousMark()) + " -> " + fn.amendedMark();
            sb.append("    <tr>")
                    .append("<td>Amendment #").append(fn.sequenceNumber()).append("</td>")
                    .append("<td>").append(esc(formatDate(fn.amendedOn()))).append("</td>")
                    .append("<td>").append(esc(fn.courseCode())).append("</td>")
                    .append("<td>").append(esc(change)).append("</td>")
                    .append("<td>").append(esc(fn.reason())).append("</td>")
                    .append("<td>").append(escOrDash(fn.authorizedBy())).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendFooterSignature(StringBuilder sb, TranscriptDocument doc, boolean officialMode) {
        TranscriptDocument.RegistrarSignatureBlock sig = doc.signatureBlock();
        sb.append("<table class=\"signature-table\"><tr>\n")
                .append("  <td class=\"signature-cell\">");

        if (officialMode) {
            if (sig != null && !sig.registrarName().isBlank()) {
                sb.append("<div><strong>Certified By:</strong> ").append(esc(sig.registrarName()));
                if (!sig.registrarTitle().isBlank()) {
                    sb.append(", ").append(esc(sig.registrarTitle()));
                }
                sb.append("</div>");
                sb.append("<div><strong>Date Signed:</strong> ").append(esc(formatDate(sig.signedDate()))).append("</div>");
            } else {
                sb.append("<div><strong>Registrar Signature:</strong> ____________________________________</div>")
                        .append("<div style=\"margin-top:6pt;\"><strong>Date:</strong> ________________________</div>");
            }
            if (sig != null && !sig.verificationCode().isBlank()) {
                sb.append("<div><strong>Verification Code:</strong> ").append(esc(sig.verificationCode())).append("</div>");
            }
        } else {
            sb.append("<strong>Notice:</strong> This document is an <strong>UNOFFICIAL COPY</strong> provided for student and advising reference only. ")
                    .append("It bears no official registrar seal.");
        }

        String sealText = officialMode ? "OFFICIAL SCHOOL SEAL" : "UNOFFICIAL COPY";
        sb.append("</td>\n")
                .append("  <td class=\"seal-cell\">").append(sealText).append("</td>\n")
                .append("</tr></table>\n");
    }
}
