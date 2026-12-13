package org.hydrogen.documents.template;

import static org.hydrogen.documents.template.TemplateFormatters.appendMasthead;
import static org.hydrogen.documents.template.TemplateFormatters.closeDocument;
import static org.hydrogen.documents.template.TemplateFormatters.esc;
import static org.hydrogen.documents.template.TemplateFormatters.escOrDash;
import static org.hydrogen.documents.template.TemplateFormatters.formatCredits;
import static org.hydrogen.documents.template.TemplateFormatters.formatDate;
import static org.hydrogen.documents.template.TemplateFormatters.formatGpa;
import static org.hydrogen.documents.template.TemplateFormatters.formatLongDate;
import static org.hydrogen.documents.template.TemplateFormatters.formatMinScale;
import static org.hydrogen.documents.template.TemplateFormatters.openDocument;

import java.util.Objects;
import org.hydrogen.documents.ReportCardDocument;
import org.hydrogen.documents.StudentHeader;

/**
 * Precompiled XHTML template for {@code REPORT_CARD}.
 */
public final class ReportCardTemplate {

    public String render(ReportCardDocument doc) {
        Objects.requireNonNull(doc, "document");
        StringBuilder sb = new StringBuilder(4096);
        openDocument(sb, "Academic Report Card - " + doc.termName());

        appendMasthead(sb, doc.district());

        sb.append("<table class=\"banner-table\"><tr>")
                .append("<td class=\"banner-title\">STUDENT REPORT CARD &#160;|&#160; ")
                .append(esc(doc.schoolYearName())).append(" - ").append(esc(doc.termName())).append("</td>")
                .append("<td class=\"banner-date\">Issued: ").append(esc(formatLongDate(doc.issuedDate()))).append("</td>")
                .append("</tr></table>\n");

        StudentHeader student = doc.student();
        sb.append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">Student Name:</td>")
                .append("<td class=\"val\">").append(escOrDash(student.legalFullName())).append("</td>")
                .append("<td class=\"label\">SIS ID / UIC:</td>")
                .append("<td class=\"val\">").append(escOrDash(student.sisId()))
                .append(" / ").append(escOrDash(student.stateUic())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Grade Level:</td>")
                .append("<td class=\"val\">").append(escOrDash(student.gradeLevel())).append("</td>")
                .append("<td class=\"label\">Date of Birth:</td>")
                .append("<td class=\"val\">").append(esc(formatDate(student.birthDate()))).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");

        sb.append("<div class=\"section-heading\">Course Marks and Teacher Comments</div>\n");
        if (doc.courses().isEmpty()) {
            sb.append("<p>No course marks recorded for this term.</p>\n");
        } else {
            sb.append("<table class=\"grid\">\n")
                    .append("  <thead><tr>")
                    .append("<th style=\"width:6%;\">Per.</th>")
                    .append("<th style=\"width:10%;\">Code</th>")
                    .append("<th style=\"width:22%;\">Course Title</th>")
                    .append("<th style=\"width:14%;\">Teacher</th>")
                    .append("<th class=\"num\" style=\"width:7%;\">Mark</th>")
                    .append("<th class=\"num\" style=\"width:8%;\">Pct.</th>")
                    .append("<th class=\"num\" style=\"width:7%;\">Cred.</th>")
                    .append("<th class=\"num\" style=\"width:6%;\">Abs.</th>")
                    .append("<th class=\"num\" style=\"width:6%;\">Tdy.</th>")
                    .append("<th style=\"width:14%;\">Teacher Comment</th>")
                    .append("</tr></thead>\n")
                    .append("  <tbody>\n");

            for (ReportCardDocument.CourseGradeRow row : doc.courses()) {
                String pct = row.percentage() == null ? "-" : formatMinScale(row.percentage(), 2) + "%";
                sb.append("    <tr>")
                        .append("<td>").append(escOrDash(row.period())).append("</td>")
                        .append("<td>").append(escOrDash(row.courseCode())).append("</td>")
                        .append("<td>").append(esc(row.courseTitle())).append("</td>")
                        .append("<td>").append(escOrDash(row.teacherName())).append("</td>")
                        .append("<td class=\"num\"><strong>").append(esc(row.mark())).append("</strong></td>")
                        .append("<td class=\"num\">").append(esc(pct)).append("</td>")
                        .append("<td class=\"num\">").append(esc(formatCredits(row.creditsEarned()))).append("</td>")
                        .append("<td class=\"num\">").append(row.absences()).append("</td>")
                        .append("<td class=\"num\">").append(row.tardies()).append("</td>")
                        .append("<td class=\"comment-text\">").append(esc(row.teacherComment())).append("</td>")
                        .append("</tr>\n");
            }
            sb.append("  </tbody>\n</table>\n");
        }

        ReportCardDocument.AttendanceSummary att = doc.attendance();
        sb.append("<div class=\"section-heading\">Attendance Summary</div>\n")
                .append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">Days Enrolled:</td>")
                .append("<td class=\"val num\">").append(esc(formatMinScale(att.daysEnrolled(), 1))).append("</td>")
                .append("<td class=\"label\">Daily Tardies:</td>")
                .append("<td class=\"val num\">").append(att.dailyTardies()).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Days Present:</td>")
                .append("<td class=\"val num\">").append(esc(formatMinScale(att.daysPresent(), 1))).append("</td>")
                .append("<td class=\"label\">Period Absences:</td>")
                .append("<td class=\"val num\">").append(att.periodAbsences()).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Days Absent:</td>")
                .append("<td class=\"val num\">").append(esc(formatMinScale(att.daysAbsent(), 1))).append("</td>")
                .append("<td class=\"label\">Period Tardies:</td>")
                .append("<td class=\"val num\">").append(att.periodTardies()).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");

        ReportCardDocument.GpaHonorSummary gpa = doc.gpaSummary();
        sb.append("<div class=\"section-heading\">GPA and Honor Roll Standing</div>\n")
                .append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">Term Unweighted GPA:</td>")
                .append("<td class=\"val num\">").append(esc(formatGpa(gpa.termUnweightedGpa()))).append("</td>")
                .append("<td class=\"label\">Cumulative Unweighted GPA:</td>")
                .append("<td class=\"val num\">").append(esc(formatGpa(gpa.cumulativeUnweightedGpa()))).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Term Weighted GPA:</td>")
                .append("<td class=\"val num\">").append(esc(formatGpa(gpa.termWeightedGpa()))).append("</td>")
                .append("<td class=\"label\">Cumulative Weighted GPA:</td>")
                .append("<td class=\"val num\">").append(esc(formatGpa(gpa.cumulativeWeightedGpa()))).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Honor Roll Recognition:</td>")
                .append("<td class=\"val\" colspan=\"3\">").append(escOrDash(gpa.honorRollStatus())).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");

        if (!doc.schoolMessage().isBlank()) {
            sb.append("<div class=\"message-box\"><strong>School Notes:</strong> ")
                    .append(esc(doc.schoolMessage()))
                    .append("</div>\n");
        }

        closeDocument(sb);
        return sb.toString();
    }
}
