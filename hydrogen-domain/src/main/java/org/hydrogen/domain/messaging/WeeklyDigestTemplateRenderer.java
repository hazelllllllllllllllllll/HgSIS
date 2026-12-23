package org.hydrogen.domain.messaging;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import org.hydrogen.domain.messaging.MessagingModels.CourseGradeSnapshot;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.MissingAssignmentItem;
import org.hydrogen.domain.messaging.MessagingModels.RenderedWeeklyDigest;
import org.hydrogen.domain.messaging.MessagingModels.StigmaFreeBalanceSummary;
import org.hydrogen.domain.messaging.MessagingModels.WeeklyAttendanceRollup;
import org.hydrogen.domain.messaging.MessagingModels.WeeklyDigestPayload;

/**
 * Pure, deterministic multilingual renderer for Friday Weekly Family Digests ({@code V089}).
 *
 * <p>Supports {@code en} (LTR), {@code es} (LTR), {@code ar} (RTL, {@code dir="rtl"}), and {@code bn} (LTR).
 * Strictly enforces stigma-free financial copy (zero meal-eligibility or fee-waiver labels) and escapes
 * all dynamic content in HTML output with zero inline scripts.
 */
public class WeeklyDigestTemplateRenderer {

    private static final DateTimeFormatter ISO_DATE = DateTimeFormatter.ISO_LOCAL_DATE;

    private record Labels(
            String subjectPrefix,
            String greetingPrefix,
            String introTemplate,
            String missingHeading,
            String noMissingText,
            String dueLabel,
            String gradesHeading,
            String noGradesText,
            String attendanceHeading,
            String attendanceRecorded,
            String attendancePresent,
            String attendanceTardy,
            String attendanceHalfDay,
            String attendanceExcused,
            String attendanceUnexcused,
            String balancesHeading,
            String feeBalanceLabel,
            String cafeteriaBalanceLabel,
            String balancesAllClear,
            String footerText,
            String smsTemplate) {}

    private static final Labels EN = new Labels(
            "Weekly Family Digest",
            "Hello",
            "Here is the weekly school update for %s (%s) for the week ending %s.",
            "Missing Assignments",
            "No missing published assignments recorded.",
            "Due",
            "Current Course Grades",
            "No published course grades available yet.",
            "Weekly Attendance (Mon–Fri)",
            "Days recorded",
            "Present",
            "Tardy",
            "Half-day",
            "Excused absences",
            "Unexcused absences",
            "Account Balances",
            "School fees balance due",
            "Cafeteria meal account balance",
            "No fee balance due at this time.",
            "Sign in to the Family Portal to view details or adjust your weekly digest preferences.",
            "%s Weekly Digest (%s): %d missing assignment(s), %d absence(s). Visit the Family Portal for details.");

    private static final Labels ES = new Labels(
            "Resumen Semanal Familiar",
            "Hola",
            "Aquí tiene el resumen semanal escolar de %s (%s) para la semana que termina el %s.",
            "Tareas Pendientes",
            "No hay tareas publicadas pendientes registradas.",
            "Vence",
            "Calificaciones Actuales",
            "Aún no hay calificaciones publicadas disponibles.",
            "Asistencia Semanal (Lun–Vie)",
            "Días registrados",
            "Presente",
            "Tardanza",
            "Medio día",
            "Ausencias justificadas",
            "Ausencias injustificadas",
            "Saldos de Cuenta",
            "Saldo pendiente de cuotas escolares",
            "Saldo de la cuenta de cafetería",
            "No hay saldo pendiente de cuotas en este momento.",
            "Inicie sesión en el Portal Familiar para ver detalles o cambiar sus preferencias.",
            "%s Resumen Semanal (%s): %d tarea(s) pendiente(s), %d ausencia(s). Visite el Portal Familiar.");

    private static final Labels AR = new Labels(
            "الملخص الأسبوعي للأسرة",
            "مرحباً",
            "فيما يلي التحديث المدرسي الأسبوعي للطالب/ة %s (%s) للأسبوع المنتهي في %s.",
            "الواجبات الناقصة",
            "لا توجد واجبات منشورة ناقصة مسجلة.",
            "تاريخ التسليم",
            "درجات المواد الحالية",
            "لا توجد درجات منشورة متاحة حالياً.",
            "الحضور الأسبوعي (الإثنين–الجمعة)",
            "الأيام المسجلة",
            "حضور",
            "تأخر",
            "نصف يوم",
            "غياب بعذر",
            "غياب بدون عذر",
            "أرصدة الحسابات",
            "رصيد الرسوم المدرسية المستحقة",
            "رصيد حساب وجبات المقصف",
            "لا توجد رسوم مستحقة في الوقت الحالي.",
            "يرجى تسجيل الدخول إلى بوابة الأسرة لعرض التفاصيل أو تعديل تفضيلات الملخص الأسبوعي.",
            "الملخص الأسبوعي لـ %s (%s): %d واجبات ناقصة، %d أيام غياب. يرجى زيارة بوابة الأسرة للتفاصيل.");

    private static final Labels BN = new Labels(
            "সাপ্তাহিক পারিবারিক সারসংক্ষেপ",
            "নমস্কার",
            "%s (%s)-এর %s তারিখে সমাপ্ত সপ্তাহের স্কুল আপডেট নিচে দেওয়া হলো।",
            "অসম্পূর্ণ অ্যাসাইনমেন্ট",
            "কোনো প্রকাশিত অসম্পূর্ণ অ্যাসাইনমেন্ট নেই।",
            "জমার তারিখ",
            "বর্তমান কোর্সের গ্রেড",
            "এখনো কোনো প্রকাশিত কোর্স গ্রেড পাওয়া যায়নি।",
            "সাপ্তাহিক উপস্থিতি (সোম–শুক্র)",
            "নথিভুক্ত দিন",
            "উপস্থিত",
            "দেরি",
            "অর্ধ-দিবস",
            "অনুমোদিত অনুপস্থিতি",
            "অননুমোদিত অনুপস্থিতি",
            "অ্যাকাউন্ট ব্যালেন্স",
            "স্কুল ফি বকেয়া ব্যালেন্স",
            "ক্যাফেটেরিয়া খাবার অ্যাকাউন্ট ব্যালেন্স",
            "এই মুহূর্তে কোনো স্কুল ফি বকেয়া নেই।",
            "বিস্তারিত দেখতে বা সাপ্তাহিক সারসংক্ষেপের পছন্দ পরিবর্তন করতে ফ্যামিলি পোর্টালে সাইন ইন করুন।",
            "%s সাপ্তাহিক আপডেট (%s): %dটি বাকি অ্যাসাইনমেন্ট, %dটি অনুপস্থিতি। বিস্তারিত ফ্যামিলি পোর্টালে দেখুন।");

    /** Renders a complete weekly family digest in {@code payload.language()} (plain text, HTML, and SMS). */
    public RenderedWeeklyDigest render(WeeklyDigestPayload payload) {
        Objects.requireNonNull(payload, "payload");
        MessagingLanguage lang = payload.language();
        Labels labels = labelsFor(lang);
        String weekEndStr = ISO_DATE.format(payload.weekEndingDate());

        String subject = labels.subjectPrefix() + " — " + payload.studentDisplayName() + " (" + weekEndStr + ")";
        String textBody = buildTextBody(payload, labels, weekEndStr);
        String htmlBody = buildHtmlBody(payload, labels, lang, weekEndStr);
        String smsSummary = buildSmsSummary(payload, labels, weekEndStr);

        return new RenderedWeeklyDigest(lang, lang.direction(), subject, textBody, htmlBody, smsSummary);
    }

    private static Labels labelsFor(MessagingLanguage language) {
        return switch (language) {
            case EN -> EN;
            case ES -> ES;
            case AR -> AR;
            case BN -> BN;
        };
    }

    private static String buildTextBody(WeeklyDigestPayload p, Labels l, String weekEndStr) {
        StringBuilder sb = new StringBuilder();
        sb.append(l.greetingPrefix()).append(' ').append(p.guardianDisplayName()).append(",\n\n");
        sb.append(String.format(l.introTemplate(), p.studentDisplayName(), p.schoolName(), weekEndStr)).append("\n\n");

        if (p.includeGrades()) {
            sb.append(l.missingHeading()).append(":\n");
            if (p.missingAssignments().isEmpty()) {
                sb.append("  - ").append(l.noMissingText()).append('\n');
            } else {
                for (MissingAssignmentItem item : p.missingAssignments()) {
                    sb.append("  - [").append(item.courseCode()).append("] ").append(item.title());
                    if (item.dueDate() != null) {
                        sb.append(" (").append(l.dueLabel()).append(": ").append(ISO_DATE.format(item.dueDate())).append(')');
                    }
                    sb.append('\n');
                }
            }
            sb.append('\n');

            sb.append(l.gradesHeading()).append(":\n");
            if (p.courseGrades().isEmpty()) {
                sb.append("  - ").append(l.noGradesText()).append('\n');
            } else {
                for (CourseGradeSnapshot g : p.courseGrades()) {
                    sb.append("  - ").append(g.courseCode()).append(" — ").append(g.courseTitle()).append(": ");
                    sb.append(formatGrade(g)).append('\n');
                }
            }
            sb.append('\n');
        }

        if (p.includeAttendance()) {
            WeeklyAttendanceRollup a = p.attendance();
            sb.append(l.attendanceHeading()).append(" (")
                    .append(ISO_DATE.format(a.weekStart())).append(" – ").append(ISO_DATE.format(a.weekEnd())).append("):\n");
            sb.append("  - ").append(l.attendanceRecorded()).append(": ").append(a.daysRecorded()).append('\n');
            sb.append("  - ").append(l.attendancePresent()).append(": ").append(a.daysPresent()).append('\n');
            sb.append("  - ").append(l.attendanceTardy()).append(": ").append(a.daysTardy()).append('\n');
            sb.append("  - ").append(l.attendanceHalfDay()).append(": ").append(a.daysHalfDay()).append('\n');
            sb.append("  - ").append(l.attendanceExcused()).append(": ").append(a.daysAbsentExcused()).append('\n');
            sb.append("  - ").append(l.attendanceUnexcused()).append(": ").append(a.daysAbsentUnexcused()).append('\n');
            sb.append('\n');
        }

        if (p.includeBalances()) {
            StigmaFreeBalanceSummary b = p.balances();
            sb.append(l.balancesHeading()).append(":\n");
            if (b.hasFeeBalanceDue()) {
                sb.append("  - ").append(l.feeBalanceLabel()).append(": ").append(formatCurrency(b.feeBalanceDue())).append('\n');
            } else {
                sb.append("  - ").append(l.balancesAllClear()).append('\n');
            }
            sb.append("  - ").append(l.cafeteriaBalanceLabel()).append(": ")
                    .append(formatCurrency(b.cafeteriaBalanceDollars())).append("\n\n");
        }

        sb.append(l.footerText());
        return sb.toString();
    }

    private static String buildHtmlBody(WeeklyDigestPayload p, Labels l, MessagingLanguage lang, String weekEndStr) {
        StringBuilder sb = new StringBuilder();
        sb.append("<div dir=\"").append(lang.direction()).append("\" lang=\"").append(lang.code()).append("\">");
        sb.append("<h1>").append(escapeHtml(l.subjectPrefix())).append("</h1>");
        sb.append("<p>").append(escapeHtml(l.greetingPrefix())).append(' ')
                .append(escapeHtml(p.guardianDisplayName())).append(",</p>");
        sb.append("<p>").append(escapeHtml(
                String.format(l.introTemplate(), p.studentDisplayName(), p.schoolName(), weekEndStr))).append("</p>");

        if (p.includeGrades()) {
            sb.append("<section><h2>").append(escapeHtml(l.missingHeading())).append("</h2>");
            if (p.missingAssignments().isEmpty()) {
                sb.append("<p>").append(escapeHtml(l.noMissingText())).append("</p>");
            } else {
                sb.append("<ul>");
                for (MissingAssignmentItem item : p.missingAssignments()) {
                    sb.append("<li><strong>").append(escapeHtml(item.courseCode())).append("</strong> — ")
                            .append(escapeHtml(item.title()));
                    if (item.dueDate() != null) {
                        sb.append(" (").append(escapeHtml(l.dueLabel())).append(": ")
                                .append(escapeHtml(ISO_DATE.format(item.dueDate()))).append(')');
                    }
                    sb.append("</li>");
                }
                sb.append("</ul>");
            }
            sb.append("</section>");

            sb.append("<section><h2>").append(escapeHtml(l.gradesHeading())).append("</h2>");
            if (p.courseGrades().isEmpty()) {
                sb.append("<p>").append(escapeHtml(l.noGradesText())).append("</p>");
            } else {
                sb.append("<ul>");
                for (CourseGradeSnapshot g : p.courseGrades()) {
                    sb.append("<li><strong>").append(escapeHtml(g.courseCode())).append("</strong> — ")
                            .append(escapeHtml(g.courseTitle())).append(": ")
                            .append(escapeHtml(formatGrade(g))).append("</li>");
                }
                sb.append("</ul>");
            }
            sb.append("</section>");
        }

        if (p.includeAttendance()) {
            WeeklyAttendanceRollup a = p.attendance();
            sb.append("<section><h2>").append(escapeHtml(l.attendanceHeading())).append("</h2><ul>");
            sb.append("<li>").append(escapeHtml(l.attendanceRecorded())).append(": ").append(a.daysRecorded()).append("</li>");
            sb.append("<li>").append(escapeHtml(l.attendancePresent())).append(": ").append(a.daysPresent()).append("</li>");
            sb.append("<li>").append(escapeHtml(l.attendanceTardy())).append(": ").append(a.daysTardy()).append("</li>");
            sb.append("<li>").append(escapeHtml(l.attendanceHalfDay())).append(": ").append(a.daysHalfDay()).append("</li>");
            sb.append("<li>").append(escapeHtml(l.attendanceExcused())).append(": ").append(a.daysAbsentExcused()).append("</li>");
            sb.append("<li>").append(escapeHtml(l.attendanceUnexcused())).append(": ").append(a.daysAbsentUnexcused()).append("</li>");
            sb.append("</ul></section>");
        }

        if (p.includeBalances()) {
            StigmaFreeBalanceSummary b = p.balances();
            sb.append("<section><h2>").append(escapeHtml(l.balancesHeading())).append("</h2><ul>");
            if (b.hasFeeBalanceDue()) {
                sb.append("<li>").append(escapeHtml(l.feeBalanceLabel())).append(": ")
                        .append(escapeHtml(formatCurrency(b.feeBalanceDue()))).append("</li>");
            } else {
                sb.append("<li>").append(escapeHtml(l.balancesAllClear())).append("</li>");
            }
            sb.append("<li>").append(escapeHtml(l.cafeteriaBalanceLabel())).append(": ")
                    .append(escapeHtml(formatCurrency(b.cafeteriaBalanceDollars()))).append("</li>");
            sb.append("</ul></section>");
        }

        sb.append("<p>").append(escapeHtml(l.footerText())).append("</p></div>");
        return sb.toString();
    }

    private static String buildSmsSummary(WeeklyDigestPayload p, Labels l, String weekEndStr) {
        int missing = p.includeGrades() ? p.missingAssignments().size() : 0;
        int absences = p.includeAttendance() ? p.attendance().totalAbsences() : 0;
        String summary = String.format(l.smsTemplate(), p.studentDisplayName(), weekEndStr, missing, absences);
        return summary.length() <= 320 ? summary : summary.substring(0, 317) + "...";
    }

    private static String formatGrade(CourseGradeSnapshot grade) {
        StringBuilder sb = new StringBuilder();
        if (grade.letterGrade() != null && !grade.letterGrade().isBlank()) {
            sb.append(grade.letterGrade().trim());
        }
        if (grade.percentage() != null) {
            if (!sb.isEmpty()) {
                sb.append(" (");
            }
            sb.append(grade.percentage().setScale(1, RoundingMode.HALF_UP)).append('%');
            if (grade.letterGrade() != null && !grade.letterGrade().isBlank()) {
                sb.append(')');
            }
        }
        return sb.isEmpty() ? "—" : sb.toString();
    }

    static String formatCurrency(BigDecimal amount) {
        BigDecimal safe = amount == null ? BigDecimal.ZERO : amount;
        BigDecimal scaled = safe.setScale(2, RoundingMode.HALF_UP);
        if (scaled.signum() < 0) {
            return "-$" + scaled.abs().toPlainString();
        }
        return "$" + scaled.toPlainString();
    }

    static String escapeHtml(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
