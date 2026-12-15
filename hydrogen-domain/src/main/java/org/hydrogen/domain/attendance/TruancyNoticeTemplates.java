package org.hydrogen.domain.attendance;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-JVM multilingual notice templates for Attendance &amp; Truancy Escalation in English ({@code en}),
 * Spanish ({@code es}), Arabic ({@code ar}, RTL), and Bengali ({@code bn}).
 *
 * <p>Covers all five escalation tiers ({@code tier_1}, {@code tier_2}, {@code tier_3},
 * {@code chronic_10pct}, and {@code isd_referral}) with supportive, clear family copy.
 */
public final class TruancyNoticeTemplates {

    public static final Set<String> SUPPORTED_LANGUAGES = Set.of("en", "es", "ar", "bn");
    public static final Set<String> LATIN_PDF_LANGUAGES = Set.of("en", "es");

    private TruancyNoticeTemplates() {}

    public record LocalizedCopy(
            String languageCode,
            boolean rtl,
            String heading,
            String tierLabel,
            String salutation,
            String openingParagraph,
            String absenceTableHeading,
            String nextStepsHeading,
            String statutoryParagraph,
            String conferenceInstructions,
            String footer,
            String labelStudent,
            String labelStudentId,
            String labelGrade,
            String labelUnexcusedDays,
            String labelAbsenceRate,
            String labelSchoolYear,
            String labelDate,
            String labelCode,
            String labelStatus,
            String labelSchoolSignature,
            String labelGuardianSignature) {}

    /** Normalizes free-form guardian language names/codes into {@code en|es|ar|bn} or the given fallback. */
    public static String normalizeLanguage(String raw, String fallback) {
        String safeFallback = isSupported(fallback) ? fallback.toLowerCase(Locale.ROOT) : "en";
        if (raw == null || raw.isBlank()) {
            return safeFallback;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (norm.equals("en") || norm.startsWith("en-") || norm.startsWith("en_") || norm.contains("english")) {
            return "en";
        }
        if (norm.equals("es") || norm.startsWith("es-") || norm.startsWith("es_")
                || norm.contains("spanish") || norm.contains("español") || norm.contains("espanol")) {
            return "es";
        }
        if (norm.equals("ar") || norm.startsWith("ar-") || norm.startsWith("ar_")
                || norm.contains("arabic") || norm.contains("العربية")) {
            return "ar";
        }
        if (norm.equals("bn") || norm.startsWith("bn-") || norm.startsWith("bn_")
                || norm.contains("bengali") || norm.contains("bangla") || norm.contains("বাংলা")) {
            return "bn";
        }
        return safeFallback;
    }

    public static boolean isSupported(String code) {
        return code != null && SUPPORTED_LANGUAGES.contains(code.trim().toLowerCase(Locale.ROOT));
    }

    public static boolean isLatinPdfSupported(String code) {
        return code != null && LATIN_PDF_LANGUAGES.contains(code.trim().toLowerCase(Locale.ROOT));
    }

    public static String localizedDailyStatus(String languageCode, String rawStatus) {
        String lang = normalizeLanguage(languageCode, "en");
        String status = rawStatus == null ? "" : rawStatus.trim().toLowerCase(Locale.ROOT);
        return switch (lang) {
            case "es" -> switch (status) {
                case "absent_unexcused" -> "Ausencia injustificada";
                case "absent_excused" -> "Ausencia justificada";
                case "half_day_present" -> "Medio día presente";
                case "tardy" -> "Llegada tarde";
                case "present" -> "Presente";
                default -> status;
            };
            case "ar" -> switch (status) {
                case "absent_unexcused" -> "غياب غير مبرر";
                case "absent_excused" -> "غياب مبرر";
                case "half_day_present" -> "حضور نصف يوم";
                case "tardy" -> "تأخر عن الدوام";
                case "present" -> "حاضر";
                default -> status;
            };
            case "bn" -> switch (status) {
                case "absent_unexcused" -> "অননুমোদিত অনুপস্থিতি";
                case "absent_excused" -> "অনুমোদিত অনুপস্থিতি";
                case "half_day_present" -> "অর্ধদিবস উপস্থিতি";
                case "tardy" -> "বিলম্বে আগমন";
                case "present" -> "উপস্থিত";
                default -> status;
            };
            default -> switch (status) {
                case "absent_unexcused" -> "Unexcused absence";
                case "absent_excused" -> "Excused absence";
                case "half_day_present" -> "Half-day present";
                case "tardy" -> "Tardy";
                case "present" -> "Present";
                default -> status;
            };
        };
    }

    public static LocalizedCopy buildCopy(
            String rawLanguageCode,
            String tier,
            String guardianName,
            String studentName,
            String schoolName,
            String schoolYearName,
            BigDecimal unexcusedDays,
            BigDecimal absenceRatePct,
            int enrolledDays) {
        String lang = normalizeLanguage(rawLanguageCode, "en");
        String daysText = unexcusedDays == null ? "0.00" : unexcusedDays.stripTrailingZeros().toPlainString();
        String rateText = absenceRatePct == null ? "0.00" : absenceRatePct.toPlainString();
        String safeGuardian = (guardianName == null || guardianName.isBlank()) ? null : guardianName.trim();

        return switch (lang) {
            case "es" -> spanish(tier, safeGuardian, studentName, schoolName, schoolYearName, daysText, rateText, enrolledDays);
            case "ar" -> arabic(tier, safeGuardian, studentName, schoolName, schoolYearName, daysText, rateText, enrolledDays);
            case "bn" -> bengali(tier, safeGuardian, studentName, schoolName, schoolYearName, daysText, rateText, enrolledDays);
            default -> english(tier, safeGuardian, studentName, schoolName, schoolYearName, daysText, rateText, enrolledDays);
        };
    }

    private static LocalizedCopy english(
            String tier, String guardianName, String studentName, String schoolName,
            String schoolYearName, String daysText, String rateText, int enrolledDays) {
        String salutation = guardianName != null
                ? "Dear " + guardianName + ","
                : "Dear Parent or Guardian of " + studentName + ",";
        String tierLabel = switch (tier) {
            case "tier_1" -> "Tier 1 Attendance Notice";
            case "tier_2" -> "Tier 2 Attendance Conference Notice";
            case "tier_3" -> "Tier 3 Truancy Escalation Notice";
            case "chronic_10pct" -> "Chronic Absenteeism Support Notice";
            case "isd_referral" -> "County ISD Truancy Referral Notice";
            default -> "Attendance Notice";
        };
        String opening = switch (tier) {
            case "chronic_10pct" -> "Regular daily attendance is essential for student progress at " + schoolName
                    + ". During the " + schoolYearName + " school year, " + studentName + " has missed " + rateText
                    + "% of " + enrolledDays + " enrolled school days (" + daysText + " unexcused days), which meets "
                    + "the chronic absenteeism threshold.";
            case "isd_referral" -> "Following earlier attendance notices and outreach efforts during the " + schoolYearName
                    + " school year, " + studentName + " has accumulated " + daysText + " unexcused absence days ("
                    + rateText + "% total absence rate across " + enrolledDays + " enrolled days). " + schoolName
                    + " is preparing a formal truancy referral packet for the county intermediate school district (ISD).";
            default -> "Regular daily attendance supports learning and belonging at " + schoolName + ". Our records for the "
                    + schoolYearName + " school year show that " + studentName + " has accumulated " + daysText
                    + " unexcused absence days (" + rateText + "% overall absence rate across " + enrolledDays
                    + " enrolled days).";
        };
        String statutory = "Under Michigan's Revised School Code (MCL 380.1561), parents and guardians are responsible "
                + "for ensuring continuous school attendance. Continued unexcused absences may require a formal attendance "
                + "support plan and referral to the county ISD truancy liaison.";
        String conference = switch (tier) {
            case "tier_1" -> "Please contact the attendance desk at " + schoolName + " within five school days to share "
                    + "any documentation for excused absences or to discuss transportation, health, or family supports.";
            case "tier_2", "chronic_10pct" -> "Please schedule an attendance support conference with the counselor or "
                    + "attendance team at " + schoolName + " within five school days so we can identify barriers and build "
                    + "a practical attendance plan together.";
            default -> "A mandatory family attendance conference is requested immediately. Please contact the attendance "
                    + "desk at " + schoolName + " right away to review this record and coordinate next steps before county "
                    + "ISD review.";
        };
        return new LocalizedCopy(
                "en", false,
                "Student Attendance & Truancy Notice",
                tierLabel,
                salutation,
                opening,
                "Recorded Absence Dates",
                "Required Next Steps & Family Support",
                statutory,
                conference,
                schoolName + " · Attendance & Student Support Services · Keep this notice for your records.",
                "Student", "Student ID", "Grade", "Unexcused days", "Absence rate", "School year",
                "Date", "Code", "Status", "School representative signature & date", "Parent / guardian signature & date");
    }

    private static LocalizedCopy spanish(
            String tier, String guardianName, String studentName, String schoolName,
            String schoolYearName, String daysText, String rateText, int enrolledDays) {
        String salutation = guardianName != null
                ? "Estimado/a " + guardianName + ","
                : "Estimado padre, madre o tutor legal de " + studentName + ",";
        String tierLabel = switch (tier) {
            case "tier_1" -> "Aviso de Asistencia — Nivel 1";
            case "tier_2" -> "Aviso de Reunión de Asistencia — Nivel 2";
            case "tier_3" -> "Aviso de Escalamiento por Ausentismo — Nivel 3";
            case "chronic_10pct" -> "Aviso de Apoyo por Ausentismo Crónico";
            case "isd_referral" -> "Aviso de Remisión al ISD del Condado";
            default -> "Aviso de Asistencia";
        };
        String opening = switch (tier) {
            case "chronic_10pct" -> "La asistencia diaria constante es fundamental para el progreso académico en "
                    + schoolName + ". Durante el año escolar " + schoolYearName + ", " + studentName + " ha faltado al "
                    + rateText + "% de " + enrolledDays + " días inscritos (" + daysText
                    + " días injustificados), superando el umbral de ausentismo crónico.";
            case "isd_referral" -> "Después de avisos y comunicaciones previas durante el año escolar " + schoolYearName
                    + ", " + studentName + " acumula " + daysText + " días de ausencia injustificada (" + rateText
                    + "% de ausencias en " + enrolledDays + " días inscritos). " + schoolName
                    + " está preparando un paquete formal de remisión para el distrito escolar intermedio del condado (ISD).";
            default -> "La asistencia regular favorece el aprendizaje en " + schoolName + ". Nuestros registros del año "
                    + "escolar " + schoolYearName + " muestran que " + studentName + " acumula " + daysText
                    + " días de ausencia injustificada (" + rateText + "% de ausencias en " + enrolledDays
                    + " días inscritos).";
        };
        String statutory = "Conforme al Código Escolar Revisado de Michigan (MCL 380.1561), los padres y tutores son "
                + "responsables de garantizar la asistencia continua a la escuela. Las ausencias injustificadas continuas "
                + "pueden requerir un plan formal de apoyo y la remisión al enlace de asistencia del ISD del condado.";
        String conference = switch (tier) {
            case "tier_1" -> "Comuníquese con la mesa de asistencia de " + schoolName + " dentro de los próximos cinco "
                    + "días escolares para entregar justificantes médicos o conversar sobre apoyos para su familia.";
            case "tier_2", "chronic_10pct" -> "Le invitamos a programar una reunión de apoyo de asistencia con el equipo "
                    + "de consejería de " + schoolName + " dentro de cinco días escolares para identificar obstáculos y "
                    + "acordar un plan de asistencia juntos.";
            default -> "Se solicita una reunión familiar obligatoria de inmediato. Comuníquese hoy con la mesa de "
                    + "asistencia de " + schoolName + " para revisar este registro y coordinar los próximos pasos.";
        };
        return new LocalizedCopy(
                "es", false,
                "Aviso de Asistencia y Ausentismo Escolar",
                tierLabel,
                salutation,
                opening,
                "Fechas de Ausencia Registradas",
                "Próximos Pasos y Apoyo Familiar",
                statutory,
                conference,
                schoolName + " · Servicios de Asistencia y Apoyo Estudiantil · Conserve este aviso para sus registros.",
                "Estudiante", "ID de estudiante", "Grado", "Días injustificados", "Tasa de ausencia", "Año escolar",
                "Fecha", "Código", "Estado", "Firma del representante escolar y fecha", "Firma del padre / tutor y fecha");
    }

    private static LocalizedCopy arabic(
            String tier, String guardianName, String studentName, String schoolName,
            String schoolYearName, String daysText, String rateText, int enrolledDays) {
        String salutation = guardianName != null
                ? "السيد/السيدة " + guardianName + " المحترم/ة،"
                : "ولي أمر الطالب/ة " + studentName + " المحترم،";
        String tierLabel = switch (tier) {
            case "tier_1" -> "إشعار الحضور — المستوى الأول";
            case "tier_2" -> "إشعار اجتماع دعم الحضور — المستوى الثاني";
            case "tier_3" -> "إشعار تصعيد الغياب — المستوى الثالث";
            case "chronic_10pct" -> "إشعار دعم الغياب المزمن";
            case "isd_referral" -> "إشعار إحالة الحضور إلى منطقة المقاطعة التعليمية";
            default -> "إشعار الحضور والغياب";
        };
        String opening = "إن الانتظام اليومي في الحضور أساسي لنجاح الطالب في " + schoolName
                + ". تُظهر سجلات العام الدراسي " + schoolYearName + " أن الطالب/ة " + studentName
                + " قد سجل " + daysText + " يوم غياب غير مبرر (بنسبة غياب إجمالية " + rateText
                + "% من أصل " + enrolledDays + " يوماً دراسياً).";
        String statutory = "بموجب قانون التعليم في ولاية ميشيغان (MCL 380.1561)، يتحمل أولياء الأمور مسؤولية ضمان انتظام "
                + "حضور أبنائهم للمدرسة. قد يؤدي استمرار الغياب غير المبرر إلى إعداد خطة دعم رسمية أو الإحالة إلى منسق "
                + "الحضور في المنطقة التعليمية بالمقاطعة (ISD).";
        String conference = switch (tier) {
            case "tier_1" -> "يرجى التواصل مع قسم الحضور في " + schoolName + " خلال خمسة أيام دراسية لتقديم أي أعذار "
                    + "طبية أو لمناقشة سبل الدعم المتاحة للأسرة.";
            case "tier_2", "chronic_10pct" -> "يرجى تحديد موعد لاجتماع دعم الحضور مع المرشد الطلابي في " + schoolName
                    + " خلال خمسة أيام دراسية للعمل معاً على تذليل أي صعوبات تواجه انتظام الحضور.";
            default -> "نرجو التواصل الفوري مع قسم الحضور في " + schoolName + " لتحديد موعد اجتماع أسري عاجل ومراجعة "
                    + "سجل الحضور والخطوات التالية قبل الإحالة الرسمية.";
        };
        return new LocalizedCopy(
                "ar", true,
                "إشعار الحضور ومتابعة الغياب المدرسي",
                tierLabel,
                salutation,
                opening,
                "تواريخ الغياب المسجلة",
                "الخطوات التالية ودعم الأسرة",
                statutory,
                conference,
                schoolName + " · خدمات الحضور ودعم الطلاب · يرجى الاحتفاظ بهذا الإشعار في سجلاتكم.",
                "الطالب", "رقم الطالب", "الصف", "أيام الغياب غير المبرر", "نسبة الغياب", "العام الدراسي",
                "التاريخ", "الرمز", "الحالة", "توقيع ممثل المدرسة والتاريخ", "توقيع ولي الأمر والتاريخ");
    }

    private static LocalizedCopy bengali(
            String tier, String guardianName, String studentName, String schoolName,
            String schoolYearName, String daysText, String rateText, int enrolledDays) {
        String salutation = guardianName != null
                ? "প্রিয় " + guardianName + ","
                : "প্রিয় " + studentName + "-এর অভিভাবক,";
        String tierLabel = switch (tier) {
            case "tier_1" -> "উপস্থিতি বিজ্ঞপ্তি — স্তর ১";
            case "tier_2" -> "উপস্থিতি সহায়তা সভার বিজ্ঞপ্তি — স্তর ২";
            case "tier_3" -> "অনুপস্থিতি পর্যালোচনা বিজ্ঞপ্তি — স্তর ৩";
            case "chronic_10pct" -> "দীর্ঘস্থায়ী অনুপস্থিতি সহায়তা বিজ্ঞপ্তি";
            case "isd_referral" -> "কাউন্টি আইএসডি (ISD) রেফারেল বিজ্ঞপ্তি";
            default -> "উপস্থিতি বিজ্ঞপ্তি";
        };
        String opening = schoolName + "-এ শিক্ষার্থীর নিয়মিত অগ্রগতির জন্য প্রতিদিন স্কুলে উপস্থিত থাকা অত্যন্ত গুরুত্বপূর্ণ। "
                + schoolYearName + " শিক্ষাবর্ষের নথি অনুযায়ী " + studentName + "-এর মোট " + daysText
                + " দিন অননুমোদিত অনুপস্থিতি হয়েছে (" + enrolledDays + " কর্মদিবসের মধ্যে মোট অনুপস্থিতির হার "
                + rateText + "%)।";
        String statutory = "মিশিগান সংশোধিত স্কুল কোড (MCL 380.1561) অনুযায়ী শিক্ষার্থীর নিয়মিত স্কুল উপস্থিতি নিশ্চিত করা "
                + "অভিভাবকের দায়িত্ব। অননুমোদিত অনুপস্থিতি অব্যাহত থাকলে আনুষ্ঠানিক সহায়তা পরিকল্পনা এবং কাউন্টি আইএসডি "
                + "উপস্থিতি সমন্বয়কারীর নিকট রেফারেল প্রয়োজন হতে পারে।";
        String conference = switch (tier) {
            case "tier_1" -> "কোনো অনুমোদিত ছুটির কাগজপত্র জমা দিতে বা প্রয়োজনীয় সহায়তা নিয়ে আলোচনা করতে অনুগ্রহ করে "
                    + "আগামী পাঁচ স্কুল দিবসের মধ্যে " + schoolName + "-এর উপস্থিতি ডেস্কে যোগাযোগ করুন।";
            case "tier_2", "chronic_10pct" -> "উপস্থিতির প্রতিবন্ধকতা দূর করে একটি কার্যকর পরিকল্পনা তৈরি করতে অনুগ্রহ করে "
                    + "আগামী পাঁচ স্কুল দিবসের মধ্যে " + schoolName + "-এর কাউন্সেলর বা উপস্থিতি দলের সঙ্গে একটি সভার সময় নির্ধারণ করুন।";
            default -> "এই নথি পর্যালোচনা এবং পরবর্তী পদক্ষেপ নির্ধারণের জন্য জরুরি ভিত্তিতে অভিভাবক সভা প্রয়োজন। অনুগ্রহ করে "
                    + "অবিলম্বে " + schoolName + "-এর উপস্থিতি ডেস্কে যোগাযোগ করুন।";
        };
        return new LocalizedCopy(
                "bn", false,
                "শিক্ষার্থীর উপস্থিতি ও অনুপস্থিতি বিজ্ঞপ্তি",
                tierLabel,
                salutation,
                opening,
                "নথিভুক্ত অনুপস্থিতির তারিখসমূহ",
                "পরবর্তী পদক্ষেপ ও পারিবারিক সহায়তা",
                statutory,
                conference,
                schoolName + " · উপস্থিতি ও শিক্ষার্থী সহায়তা সেবা · আপনার নথির জন্য এই বিজ্ঞপ্তিটি সংরক্ষণ করুন।",
                "শিক্ষার্থী", "শিক্ষার্থী আইডি", "শ্রেণি", "অননুমোদিত দিন", "অনুপস্থিতির হার", "শিক্ষাবর্ষ",
                "তারিখ", "কোড", "অবস্থা", "স্কুল প্রতিনিধির স্বাক্ষর ও তারিখ", "অভিভাবকের স্বাক্ষর ও তারিখ");
    }
}
