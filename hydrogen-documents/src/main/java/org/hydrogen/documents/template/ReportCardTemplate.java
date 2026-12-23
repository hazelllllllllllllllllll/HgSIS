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
import org.hydrogen.documents.MultilingualFontRegistry;
import org.hydrogen.documents.ReportCardDocument;
import org.hydrogen.documents.StudentHeader;

/**
 * Precompiled XHTML template for {@code REPORT_CARD} supporting {@code en}, {@code es},
 * {@code ar} (RTL), and {@code bn} with PDF/UA-1 semantic structure.
 */
public final class ReportCardTemplate {

    public String render(ReportCardDocument doc) {
        return render(doc, "en");
    }

    public String render(ReportCardDocument doc, String languageCode) {
        Objects.requireNonNull(doc, "document");
        String lang = MultilingualFontRegistry.requireSupportedPdfLocale(languageCode, "Report Card");
        Labels lbl = Labels.forLocale(lang);

        StringBuilder sb = new StringBuilder(4096);
        openDocument(sb, lbl.docTitlePrefix + " - " + doc.termName(), lang);

        appendMasthead(sb, doc.district(), lang);

        sb.append("<table class=\"banner-table\"><tr>")
                .append("<td class=\"banner-title\">").append(esc(lbl.bannerTitle)).append(" &#160;|&#160; ")
                .append(esc(doc.schoolYearName())).append(" - ").append(esc(doc.termName())).append("</td>")
                .append("<td class=\"banner-date\">").append(esc(lbl.issued)).append(" ")
                .append(esc(formatLongDate(doc.issuedDate()))).append("</td>")
                .append("</tr></table>\n");

        StudentHeader student = doc.student();
        sb.append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.studentName)).append("</td>")
                .append("<td class=\"val\">").append(escOrDash(student.legalFullName())).append("</td>")
                .append("<td class=\"label\">").append(esc(lbl.sisUic)).append("</td>")
                .append("<td class=\"val\">").append(escOrDash(student.sisId()))
                .append(" / ").append(escOrDash(student.stateUic())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.gradeLevel)).append("</td>")
                .append("<td class=\"val\">").append(escOrDash(student.gradeLevel())).append("</td>")
                .append("<td class=\"label\">").append(esc(lbl.dateOfBirth)).append("</td>")
                .append("<td class=\"val\">").append(esc(formatDate(student.birthDate()))).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");

        sb.append("<h2 class=\"section-heading\">").append(esc(lbl.coursesHeading)).append("</h2>\n");
        if (doc.courses().isEmpty()) {
            sb.append("<p>").append(esc(lbl.noCourses)).append("</p>\n");
        } else {
            sb.append("<table class=\"grid\">\n")
                    .append("  <thead><tr>")
                    .append("<th scope=\"col\" style=\"width:6%;\">").append(esc(lbl.colPer)).append("</th>")
                    .append("<th scope=\"col\" style=\"width:10%;\">").append(esc(lbl.colCode)).append("</th>")
                    .append("<th scope=\"col\" style=\"width:22%;\">").append(esc(lbl.colCourseTitle)).append("</th>")
                    .append("<th scope=\"col\" style=\"width:14%;\">").append(esc(lbl.colTeacher)).append("</th>")
                    .append("<th scope=\"col\" class=\"num\" style=\"width:7%;\">").append(esc(lbl.colMark)).append("</th>")
                    .append("<th scope=\"col\" class=\"num\" style=\"width:8%;\">").append(esc(lbl.colPct)).append("</th>")
                    .append("<th scope=\"col\" class=\"num\" style=\"width:7%;\">").append(esc(lbl.colCred)).append("</th>")
                    .append("<th scope=\"col\" class=\"num\" style=\"width:6%;\">").append(esc(lbl.colAbs)).append("</th>")
                    .append("<th scope=\"col\" class=\"num\" style=\"width:6%;\">").append(esc(lbl.colTdy)).append("</th>")
                    .append("<th scope=\"col\" style=\"width:14%;\">").append(esc(lbl.colComment)).append("</th>")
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
        sb.append("<h2 class=\"section-heading\">").append(esc(lbl.attendanceHeading)).append("</h2>\n")
                .append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.daysEnrolled)).append("</td>")
                .append("<td class=\"val num\">").append(esc(formatMinScale(att.daysEnrolled(), 1))).append("</td>")
                .append("<td class=\"label\">").append(esc(lbl.dailyTardies)).append("</td>")
                .append("<td class=\"val num\">").append(att.dailyTardies()).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.daysPresent)).append("</td>")
                .append("<td class=\"val num\">").append(esc(formatMinScale(att.daysPresent(), 1))).append("</td>")
                .append("<td class=\"label\">").append(esc(lbl.periodAbsences)).append("</td>")
                .append("<td class=\"val num\">").append(att.periodAbsences()).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.daysAbsent)).append("</td>")
                .append("<td class=\"val num\">").append(esc(formatMinScale(att.daysAbsent(), 1))).append("</td>")
                .append("<td class=\"label\">").append(esc(lbl.periodTardies)).append("</td>")
                .append("<td class=\"val num\">").append(att.periodTardies()).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");

        ReportCardDocument.GpaHonorSummary gpa = doc.gpaSummary();
        sb.append("<h2 class=\"section-heading\">").append(esc(lbl.gpaHeading)).append("</h2>\n")
                .append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.termUnweightedGpa)).append("</td>")
                .append("<td class=\"val num\">").append(esc(formatGpa(gpa.termUnweightedGpa()))).append("</td>")
                .append("<td class=\"label\">").append(esc(lbl.cumUnweightedGpa)).append("</td>")
                .append("<td class=\"val num\">").append(esc(formatGpa(gpa.cumulativeUnweightedGpa()))).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.termWeightedGpa)).append("</td>")
                .append("<td class=\"val num\">").append(esc(formatGpa(gpa.termWeightedGpa()))).append("</td>")
                .append("<td class=\"label\">").append(esc(lbl.cumWeightedGpa)).append("</td>")
                .append("<td class=\"val num\">").append(esc(formatGpa(gpa.cumulativeWeightedGpa()))).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.honorRoll)).append("</td>")
                .append("<td class=\"val\" colspan=\"3\">").append(escOrDash(gpa.honorRollStatus())).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");

        if (!doc.schoolMessage().isBlank()) {
            sb.append("<div class=\"message-box\"><strong>").append(esc(lbl.schoolNotes)).append("</strong> ")
                    .append(esc(doc.schoolMessage()))
                    .append("</div>\n");
        }

        closeDocument(sb);
        return sb.toString();
    }

    private record Labels(
            String docTitlePrefix,
            String bannerTitle,
            String issued,
            String studentName,
            String sisUic,
            String gradeLevel,
            String dateOfBirth,
            String coursesHeading,
            String noCourses,
            String colPer,
            String colCode,
            String colCourseTitle,
            String colTeacher,
            String colMark,
            String colPct,
            String colCred,
            String colAbs,
            String colTdy,
            String colComment,
            String attendanceHeading,
            String daysEnrolled,
            String dailyTardies,
            String daysPresent,
            String periodAbsences,
            String daysAbsent,
            String periodTardies,
            String gpaHeading,
            String termUnweightedGpa,
            String cumUnweightedGpa,
            String termWeightedGpa,
            String cumWeightedGpa,
            String honorRoll,
            String schoolNotes
    ) {
        private static final Labels EN = new Labels(
                "Academic Report Card", "STUDENT REPORT CARD", "Issued:",
                "Student Name:", "SIS ID / UIC:", "Grade Level:", "Date of Birth:",
                "Course Marks and Teacher Comments", "No course marks recorded for this term.",
                "Per.", "Code", "Course Title", "Teacher", "Mark", "Pct.", "Cred.", "Abs.", "Tdy.", "Teacher Comment",
                "Attendance Summary", "Days Enrolled:", "Daily Tardies:", "Days Present:", "Period Absences:", "Days Absent:", "Period Tardies:",
                "GPA and Honor Roll Standing", "Term Unweighted GPA:", "Cumulative Unweighted GPA:",
                "Term Weighted GPA:", "Cumulative Weighted GPA:", "Honor Roll Recognition:", "School Notes:"
        );

        private static final Labels ES = new Labels(
                "Boletín de Calificaciones", "BOLETÍN DE CALIFICACIONES", "Emitido:",
                "Estudiante:", "ID SIS / UIC:", "Grado:", "Fecha de Nacimiento:",
                "Calificaciones y Comentarios del Maestro", "No se registraron calificaciones para este período.",
                "Per.", "Código", "Materia", "Maestro", "Nota", "Porc.", "Créd.", "Aus.", "Tard.", "Comentario",
                "Resumen de Asistencia", "Días Inscritos:", "Tardanzas Diarias:", "Días Presentes:", "Ausencias por Período:", "Días Ausentes:", "Tardanzas por Período:",
                "Promedio GPA y Cuadro de Honor", "GPA del Período:", "GPA Acumulado:",
                "GPA Ponderado del Período:", "GPA Ponderado Acumulado:", "Cuadro de Honor:", "Notas de la Escuela:"
        );

        private static final Labels AR = new Labels(
                "بطاقة تقرير الدرجات", "بطاقة تقرير درجات الطالب", "تاريخ الإصدار:",
                "اسم الطالب:", "رقم الطالب / المعرف:", "الصف الدراسي:", "تاريخ الميلاد:",
                "الدرجات وملاحظات المعلمين", "لا توجد درجات مسجلة لهذا الفصل الدراسي.",
                "الحصة", "الرمز", "المادة الدراسية", "المعلم", "التقدير", "النسبة", "الوحدات", "الغياب", "التأخير", "ملاحظات المعلم",
                "ملخص الحضور والغياب", "أيام التسجيل:", "التأخير اليومي:", "أيام الحضور:", "غياب الحصص:", "أيام الغياب:", "تأخير الحصص:",
                "المعدل التراكمي ولوحة الشرف", "معدل الفصل:", "المعدل التراكمي:",
                "معدل الفصل الموزون:", "المعدل التراكمي الموزون:", "لوحة الشرف:", "ملاحظات المدرسة:"
        );

        private static final Labels BN = new Labels(
                "শিক্ষার্থীর ফলাফল বিবরণী", "শিক্ষার্থীর ফলাফল বিবরণী", "প্রদানের তারিখ:",
                "শিক্ষার্থীর নাম:", "শিক্ষার্থী আইডি:", "শ্রেণি:", "জন্ম তারিখ:",
                "বিষয়ভিত্তিক নম্বর ও শিক্ষকের মন্তব্য", "এই শিক্ষাবর্ষের জন্য কোনো নম্বর সংরক্ষিত নেই।",
                "পিরিয়ড", "কোড", "বিষয়ের নাম", "শিক্ষক", "গ্রেড", "শতাংশ", "ক্রেডিট", "অনুপস্থিতি", "বিলম্ব", "শিক্ষকের মন্তব্য",
                "উপস্থিতির সারসংক্ষেপ", "মোট নথিভুক্ত দিন:", "দৈনিক বিলম্ব:", "উপস্থিত দিন:", "পিরিয়ড অনুপস্থিতি:", "অনুপস্থিত দিন:", "পিরিয়ড বিলম্ব:",
                "জিপিএ ও সম্মাননা তালিকা", "সেমিস্টার জিপিএ:", "সর্বমোট জিপিএ:",
                "সেমিস্টার ভারিত জিপিএ:", "সর্বমোট ভারিত জিপিএ:", "সম্মাননা তালিকা:", "বিদ্যালয়ের বার্তা:"
        );

        static Labels forLocale(String lang) {
            return switch (lang) {
                case "es" -> ES;
                case "ar" -> AR;
                case "bn" -> BN;
                default -> EN;
            };
        }
    }
}
