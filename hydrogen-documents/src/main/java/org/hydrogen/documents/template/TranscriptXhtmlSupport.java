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

import org.hydrogen.documents.MultilingualFontRegistry;
import org.hydrogen.documents.StudentHeader;
import org.hydrogen.documents.TranscriptDocument;

/**
 * Shared XHTML generator for official and unofficial high-school academic transcripts with
 * PDF/UA-1 semantic headings/table headers and multilingual ({@code en}, {@code es}, {@code ar},
 * {@code bn}) support.
 */
final class TranscriptXhtmlSupport {

    private TranscriptXhtmlSupport() {}

    static String render(TranscriptDocument doc, boolean officialMode) {
        return render(doc, officialMode, "en");
    }

    static String render(TranscriptDocument doc, boolean officialMode, String languageCode) {
        String lang = MultilingualFontRegistry.requireSupportedPdfLocale(languageCode, "Academic Transcript");
        Labels lbl = Labels.forLocale(lang);
        StringBuilder sb = new StringBuilder(4096);
        String docTitle = officialMode ? lbl.officialTitle : lbl.unofficialTitle;
        openDocument(sb, docTitle, lang);

        if (!officialMode) {
            sb.append("<div class=\"unofficial-watermark\">").append(esc(lbl.unofficialWatermark)).append("</div>\n");
        }

        appendMasthead(sb, doc.district(), lang);

        String bannerClass = officialMode ? "banner-official" : "banner-unofficial";
        String bannerText = officialMode ? lbl.officialBanner : lbl.unofficialBanner;
        sb.append("<table class=\"banner-table ").append(bannerClass).append("\"><tr>")
                .append("<td class=\"banner-title\">").append(esc(bannerText)).append("</td>")
                .append("<td class=\"banner-date\">").append(esc(lbl.issued)).append(" ")
                .append(esc(formatLongDate(doc.issuedDate()))).append("</td>")
                .append("</tr></table>\n");

        appendStudentBlock(sb, doc.student(), lbl);
        appendCourseHistory(sb, doc, lbl);
        appendCumulativeSummaryAndMmc(sb, doc, officialMode, lbl);
        appendAmendments(sb, doc, lbl);
        appendFooterSignature(sb, doc, officialMode, lbl);

        closeDocument(sb);
        return sb.toString();
    }

    private static void appendStudentBlock(StringBuilder sb, StudentHeader student, Labels lbl) {
        String gradYear = student.graduationYear() == null ? "-" : String.valueOf(student.graduationYear());
        sb.append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.studentLegalName)).append("</td>")
                .append("<td class=\"val\">").append(escOrDash(student.legalFullName())).append("</td>")
                .append("<td class=\"label\">").append(esc(lbl.stateUic)).append("</td>")
                .append("<td class=\"val\">").append(escOrDash(student.stateUic())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.dateOfBirth)).append("</td>")
                .append("<td class=\"val\">").append(esc(formatDate(student.birthDate()))).append("</td>")
                .append("<td class=\"label\">").append(esc(lbl.sisId)).append("</td>")
                .append("<td class=\"val\">").append(escOrDash(student.sisId())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.gradeCohort)).append("</td>")
                .append("<td class=\"val\">").append(esc(lbl.gradePrefix)).append(" ")
                .append(escOrDash(student.gradeLevel()))
                .append(" (").append(esc(lbl.classOf)).append(" ").append(esc(gradYear)).append(")</td>")
                .append("<td class=\"label\">").append(esc(lbl.entryDate)).append("</td>")
                .append("<td class=\"val\">").append(esc(formatDate(student.entryDate()))).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");
    }

    private static void appendCourseHistory(StringBuilder sb, TranscriptDocument doc, Labels lbl) {
        sb.append("<h2 class=\"section-heading\">").append(esc(lbl.courseHistoryHeading)).append("</h2>\n");
        if (doc.terms().isEmpty()) {
            sb.append("<p class=\"muted\">").append(esc(lbl.noCourses)).append("</p>\n");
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
                sb.append(" &#160;|&#160; ").append(esc(lbl.termGpa)).append(" ").append(esc(formatGpa(term.termGpa())));
            }
            sb.append("</div>\n");

            sb.append("<table class=\"grid\">\n")
                    .append("  <thead><tr>")
                    .append("<th scope=\"col\" style=\"width:11%;\">").append(esc(lbl.colCode)).append("</th>")
                    .append("<th scope=\"col\" style=\"width:9%;\">SCED</th>")
                    .append("<th scope=\"col\" style=\"width:35%;\">").append(esc(lbl.colCourseTitle)).append("</th>")
                    .append("<th scope=\"col\" style=\"width:10%;\">").append(esc(lbl.colTier)).append("</th>")
                    .append("<th scope=\"col\" class=\"num\" style=\"width:7%;\">").append(esc(lbl.colMark)).append("</th>")
                    .append("<th scope=\"col\" class=\"num\" style=\"width:8%;\">").append(esc(lbl.colAtt)).append("</th>")
                    .append("<th scope=\"col\" class=\"num\" style=\"width:8%;\">").append(esc(lbl.colEarn)).append("</th>")
                    .append("<th scope=\"col\" style=\"width:12%;\">").append(esc(lbl.colNotes)).append("</th>")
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

    private static void appendCumulativeSummaryAndMmc(
            StringBuilder sb, TranscriptDocument doc, boolean officialMode, Labels lbl) {
        TranscriptDocument.GpaSummary gpa = doc.gpaSummary();
        TranscriptDocument.MmcSummary mmc = doc.mmcSummary();

        sb.append("<h2 class=\"section-heading\">").append(esc(lbl.cumulativeHeading)).append("</h2>\n")
                .append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.cumUnweightedGpa)).append("</td>")
                .append("<td class=\"val num\">").append(esc(formatGpa(gpa.unweightedGpa()))).append("</td>")
                .append("<td class=\"label\">").append(esc(lbl.creditsAttempted)).append("</td>")
                .append("<td class=\"val num\">").append(esc(formatCredits(gpa.totalCreditsAttempted()))).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.cumWeightedGpa)).append("</td>")
                .append("<td class=\"val num\">").append(esc(formatGpa(gpa.weightedGpa()))).append("</td>")
                .append("<td class=\"label\">").append(esc(lbl.creditsEarned)).append("</td>")
                .append("<td class=\"val num\">").append(esc(formatCredits(gpa.totalCreditsEarned()))).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">").append(esc(lbl.gradAuditStatus)).append("</td>")
                .append("<td class=\"val\">");
        if (mmc != null) {
            sb.append(esc(mmc.overallStatus()))
                    .append(" (")
                    .append(esc(formatCredits(mmc.totalEarned())))
                    .append(" / ")
                    .append(esc(formatCredits(mmc.totalRequired())))
                    .append(")");
        } else {
            sb.append(esc(lbl.notEvaluated));
        }
        sb.append("</td>")
                .append("<td class=\"label\">").append(esc(lbl.recordedCourses)).append("</td>")
                .append("<td class=\"val num\">").append(gpa.recordedCourseCount()).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");

        if (mmc != null && !mmc.areas().isEmpty()) {
            sb.append("<h2 class=\"section-heading\">").append(esc(lbl.mmcHeading)).append("</h2>\n")
                    .append("<table class=\"grid\">\n")
                    .append("  <thead><tr>")
                    .append("<th scope=\"col\" style=\"width:44%;\">").append(esc(lbl.colSubjectArea)).append("</th>")
                    .append("<th scope=\"col\" class=\"num\" style=\"width:13%;\">").append(esc(lbl.colEarned)).append("</th>")
                    .append("<th scope=\"col\" class=\"num\" style=\"width:13%;\">").append(esc(lbl.colRequired)).append("</th>")
                    .append("<th scope=\"col\" class=\"num\" style=\"width:13%;\">").append(esc(lbl.colRemaining)).append("</th>")
                    .append("<th scope=\"col\" style=\"width:17%;\">").append(esc(lbl.colStatus)).append("</th>")
                    .append("</tr></thead>\n")
                    .append("  <tbody>\n");

            for (TranscriptDocument.MmcAreaRow area : mmc.areas()) {
                String status = area.met() ? lbl.statusMet : lbl.statusInProgress;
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

    private static void appendAmendments(StringBuilder sb, TranscriptDocument doc, Labels lbl) {
        if (doc.amendments().isEmpty()) {
            return;
        }
        sb.append("<h2 class=\"section-heading\">").append(esc(lbl.amendmentsHeading)).append("</h2>\n")
                .append("<table class=\"grid\">\n")
                .append("  <thead><tr>")
                .append("<th scope=\"col\" style=\"width:14%;\">").append(esc(lbl.colAmendment)).append("</th>")
                .append("<th scope=\"col\" style=\"width:12%;\">").append(esc(lbl.colDate)).append("</th>")
                .append("<th scope=\"col\" style=\"width:12%;\">").append(esc(lbl.colCourse)).append("</th>")
                .append("<th scope=\"col\" style=\"width:14%;\">").append(esc(lbl.colMarkChange)).append("</th>")
                .append("<th scope=\"col\" style=\"width:30%;\">").append(esc(lbl.colReason)).append("</th>")
                .append("<th scope=\"col\" style=\"width:18%;\">").append(esc(lbl.colAuthorizedBy)).append("</th>")
                .append("</tr></thead>\n")
                .append("  <tbody>\n");

        for (TranscriptDocument.AmendmentFootnote fn : doc.amendments()) {
            String change = (fn.previousMark().isBlank() ? "-" : fn.previousMark()) + " -> " + fn.amendedMark();
            sb.append("    <tr>")
                    .append("<td>").append(esc(lbl.amendmentPrefix)).append(" #").append(fn.sequenceNumber()).append("</td>")
                    .append("<td>").append(esc(formatDate(fn.amendedOn()))).append("</td>")
                    .append("<td>").append(esc(fn.courseCode())).append("</td>")
                    .append("<td>").append(esc(change)).append("</td>")
                    .append("<td>").append(esc(fn.reason())).append("</td>")
                    .append("<td>").append(escOrDash(fn.authorizedBy())).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendFooterSignature(
            StringBuilder sb, TranscriptDocument doc, boolean officialMode, Labels lbl) {
        TranscriptDocument.RegistrarSignatureBlock sig = doc.signatureBlock();
        sb.append("<table class=\"signature-table\"><tr>\n")
                .append("  <td class=\"signature-cell\">");

        if (officialMode) {
            if (sig != null && !sig.registrarName().isBlank()) {
                sb.append("<div><strong>").append(esc(lbl.certifiedBy)).append("</strong> ").append(esc(sig.registrarName()));
                if (!sig.registrarTitle().isBlank()) {
                    sb.append(", ").append(esc(sig.registrarTitle()));
                }
                sb.append("</div>");
                sb.append("<div><strong>").append(esc(lbl.dateSigned)).append("</strong> ")
                        .append(esc(formatDate(sig.signedDate()))).append("</div>");
            } else {
                sb.append("<div><strong>").append(esc(lbl.registrarSignature))
                        .append("</strong> ____________________________________</div>")
                        .append("<div style=\"margin-top:6pt;\"><strong>").append(esc(lbl.dateLabel))
                        .append("</strong> ________________________</div>");
            }
            if (sig != null && !sig.verificationCode().isBlank()) {
                sb.append("<div><strong>").append(esc(lbl.verificationCode)).append("</strong> ")
                        .append(esc(sig.verificationCode())).append("</div>");
            }
        } else {
            sb.append("<strong>").append(esc(lbl.noticeLabel)).append("</strong> ")
                    .append(esc(lbl.unofficialNoticePrefix))
                    .append("<strong>").append(esc(lbl.unofficialWatermark)).append("</strong>")
                    .append(esc(lbl.unofficialNoticeSuffix));
        }

        String sealText = officialMode ? lbl.officialSeal : lbl.unofficialWatermark;
        sb.append("</td>\n")
                .append("  <td class=\"seal-cell\">").append(esc(sealText)).append("</td>\n")
                .append("</tr></table>\n");
    }

    private record Labels(
            String officialTitle,
            String unofficialTitle,
            String officialBanner,
            String unofficialBanner,
            String unofficialWatermark,
            String issued,
            String studentLegalName,
            String stateUic,
            String dateOfBirth,
            String sisId,
            String gradeCohort,
            String gradePrefix,
            String classOf,
            String entryDate,
            String courseHistoryHeading,
            String noCourses,
            String termGpa,
            String colCode,
            String colCourseTitle,
            String colTier,
            String colMark,
            String colAtt,
            String colEarn,
            String colNotes,
            String cumulativeHeading,
            String cumUnweightedGpa,
            String creditsAttempted,
            String cumWeightedGpa,
            String creditsEarned,
            String gradAuditStatus,
            String notEvaluated,
            String recordedCourses,
            String mmcHeading,
            String colSubjectArea,
            String colEarned,
            String colRequired,
            String colRemaining,
            String colStatus,
            String statusMet,
            String statusInProgress,
            String amendmentsHeading,
            String colAmendment,
            String colDate,
            String colCourse,
            String colMarkChange,
            String colReason,
            String colAuthorizedBy,
            String amendmentPrefix,
            String certifiedBy,
            String dateSigned,
            String registrarSignature,
            String dateLabel,
            String verificationCode,
            String noticeLabel,
            String unofficialNoticePrefix,
            String unofficialNoticeSuffix,
            String officialSeal
    ) {
        private static final Labels EN = new Labels(
                "Official Academic Transcript", "Unofficial Transcript",
                "OFFICIAL ACADEMIC TRANSCRIPT", "UNOFFICIAL TRANSCRIPT - UNOFFICIAL COPY", "UNOFFICIAL COPY",
                "Issued:", "Student Legal Name:", "State UIC:", "Date of Birth:", "SIS ID:",
                "Grade / Cohort Year:", "Grade", "Class of", "Entry Date:",
                "Academic Course History (High School Credit)", "No high school credit entries recorded.", "Term GPA:",
                "Code", "Course Title", "Tier", "Mark", "Att.", "Earn.", "Notes",
                "Cumulative Academic Summary", "Cumulative Unweighted GPA:", "Total Credits Attempted:",
                "Cumulative Weighted GPA:", "Total Credits Earned:", "Graduation Audit Status:", "Not Evaluated", "Recorded HS Courses:",
                "Michigan Merit Curriculum (MMC) Progress", "Subject Area", "Earned", "Required", "Remaining", "Status",
                "Met", "In Progress",
                "Append-Only Transcript Amendment Footnotes", "Amendment", "Date", "Course", "Mark Change", "Reason", "Authorized By", "Amendment",
                "Certified By:", "Date Signed:", "Registrar Signature:", "Date:", "Verification Code:",
                "Notice:", "This document is an ", " provided for student and advising reference only. It bears no official registrar seal.",
                "OFFICIAL SCHOOL SEAL"
        );

        private static final Labels ES = new Labels(
                "Expediente Académico Oficial", "Expediente No Oficial",
                "EXPEDIENTE ACADÉMICO OFICIAL", "EXPEDIENTE NO OFICIAL - COPIA NO OFICIAL", "COPIA NO OFICIAL",
                "Emitido:", "Nombre Legal del Estudiante:", "UIC Estatal:", "Fecha de Nacimiento:", "ID SIS:",
                "Grado / Cohorte:", "Grado", "Promoción", "Fecha de Ingreso:",
                "Historial de Cursos Académicos (Crédito de Preparatoria)", "No hay créditos de preparatoria registrados.", "GPA del Período:",
                "Código", "Materia", "Nivel", "Nota", "Int.", "Obt.", "Notas",
                "Resumen Académico Acumulado", "GPA Acumulado:", "Créditos Intentados:",
                "GPA Ponderado Acumulado:", "Créditos Obtenidos:", "Estado de Auditoría de Graduación:", "No Evaluado", "Cursos Registrados:",
                "Progreso del Currículo de Mérito (MMC)", "Área Temática", "Obtenidos", "Requeridos", "Restantes", "Estado",
                "Cumplido", "En Progreso",
                "Enmiendas del Expediente Académico", "Enmienda", "Fecha", "Curso", "Cambio", "Motivo", "Autorizado Por", "Enmienda",
                "Certificado Por:", "Fecha de Firma:", "Firma del Registrador:", "Fecha:", "Código de Verificación:",
                "Aviso:", "Este documento es una ", " proporcionada únicamente como referencia estudiantil.",
                "SELLO OFICIAL DE LA ESCUELA"
        );

        private static final Labels AR = new Labels(
                "السجل الأكاديمي الرسمي", "السجل الأكاديمي غير الرسمي",
                "السجل الأكاديمي الرسمي", "نسخة غير رسمية من السجل الأكاديمي", "نسخة غير رسمية",
                "تاريخ الإصدار:", "الاسم القانوني للطالب:", "المعرف الحكومي:", "تاريخ الميلاد:", "رقم الطالب:",
                "الصف / سنة التخرج:", "الصف", "دفعة", "تاريخ الالتحاق:",
                "سجل المواد الدراسية (المرحلة الثانوية)", "لا توجد مواد دراسية مسجلة في المرحلة الثانوية.", "معدل الفصل:",
                "الرمز", "اسم المادة", "المستوى", "التقدير", "المطلوب", "المكتسب", "ملاحظات",
                "الملخص الأكاديمي التراكمي", "المعدل التراكمي:", "إجمالي الوحدات المسجلة:",
                "المعدل التراكمي الموزون:", "إجمالي الوحدات المكتسبة:", "حالة مراجعة التخرج:", "غير مقيم", "المواد المسجلة:",
                "تقدم متطلبات المنهج الدراسي (MMC)", "المجال الدراسي", "المكتسب", "المطلوب", "المتبقي", "الحالة",
                "مستوفى", "قيد التنفيذ",
                "ملاحظات تعديلات السجل الأكاديمي", "تعديل", "التاريخ", "المادة", "تغيير التقدير", "السبب", "معتمد من", "تعديل",
                "معتمد من:", "تاريخ التوقيع:", "توقيع المسجل:", "التاريخ:", "رمز التحقق:",
                "تنبيه:", "هذه الوثيقة هي ", " مقدمة لأغراض المراجعة والإرشاد فقط ولا تحمل ختمًا رسميًا.",
                "الختم الرسمي للمدرسة"
        );

        private static final Labels BN = new Labels(
                "আনুষ্ঠানিক শিক্ষাগত নম্বরপত্র", "অনানুষ্ঠানিক নম্বরপত্র",
                "আনুষ্ঠানিক শিক্ষাগত নম্বরপত্র", "অনানুষ্ঠানিক নম্বরপত্র - অনানুষ্ঠানিক অনুলিপি", "অনানুষ্ঠানিক অনুলিপি",
                "প্রদানের তারিখ:", "শিক্ষার্থীর পূর্ণ নাম:", "রাজ্য আইডি:", "জন্ম তারিখ:", "শিক্ষার্থী আইডি:",
                "শ্রেণি / স্নাতক বর্ষ:", "শ্রেণি", "ব্যাচ", "ভর্তির তারিখ:",
                "মাধ্যমিক পাঠ্যক্রম ইতিহাস", "কোনো মাধ্যমিক ক্রেডিট নথিভুক্ত নেই।", "সেমিস্টার জিপিএ:",
                "কোড", "বিষয়ের নাম", "স্তর", "গ্রেড", "চেষ্টা", "অর্জিত", "মন্তব্য",
                "সর্বমোট একাডেমিক সারসংক্ষেপ", "সর্বমোট জিপিএ:", "মোট নির্ধারিত ক্রেডিট:",
                "সর্বমোট ভারিত জিপিএ:", "মোট অর্জিত ক্রেডিট:", "স্নাতক যাচাই অবস্থা:", "মূল্যায়ন করা হয়নি", "নথিভুক্ত বিষয়:",
                "পাঠ্যক্রম অগ্রগতি বিবরণী (MMC)", "বিষয় ক্ষেত্র", "অর্জিত", "প্রয়োজনীয়", "বাকি", "অবস্থা",
                "সম্পন্ন", "চলমান",
                "নম্বরপত্র সংশোধনী টীকা", "সংশোধনী", "তারিখ", "বিষয়", "নম্বর পরিবর্তন", "কারণ", "অনুমোদনকারী", "সংশোধনী",
                "প্রত্যয়নকারী:", "স্বাক্ষরের তারিখ:", "নিবন্ধকের স্বাক্ষর:", "তারিখ:", "যাচাইকরণ কোড:",
                "বিজ্ঞপ্তি:", "এই নথিটি শুধুমাত্র শিক্ষার্থীর পরামর্শের জন্য একটি ", " এবং এতে আনুষ্ঠানিক সীলমোহর নেই।",
                "বিদ্যালয়ের আনুষ্ঠানিক সীল"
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
