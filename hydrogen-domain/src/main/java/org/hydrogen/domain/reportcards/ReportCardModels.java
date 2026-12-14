package org.hydrogen.domain.reportcards;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Models for the K-12 report card publishing desk, immutable snapshots and print views. */
public final class ReportCardModels {

    private ReportCardModels() {}

    public static final List<String> LANGUAGES = List.of("en", "es", "ar", "bn");
    public static final String KIND_K5 = "k5_standards";
    public static final String KIND_SECONDARY = "secondary_traditional";

    /** Maps a free-text guardian language to a supported code; anything unknown falls back to English. */
    public static String normalizeLanguage(String raw) {
        if (raw == null) {
            return "en";
        }
        String s = raw.strip().toLowerCase(Locale.ROOT);
        if (s.startsWith("es") || s.startsWith("span")) {
            return "es";
        }
        if (s.startsWith("ar")) {
            return "ar";
        }
        if (s.startsWith("bn") || s.startsWith("beng")) {
            return "bn";
        }
        return "en";
    }

    /** Languages rendered as native PDFs; Arabic and Bengali use print-styled UTF-8 HTML instead. */
    public static boolean isPdfLanguage(String lang) {
        return "en".equals(lang) || "es".equals(lang);
    }

    public record DeskAccess(
            boolean canDesk,
            boolean canPublish,
            boolean canBulkPrint,
            boolean canConfigure,
            boolean districtWide,
            Set<Long> schoolIds) {

        public static DeskAccess denied() {
            return new DeskAccess(false, false, false, false, false, Set.of());
        }

        public boolean allowsSchool(long schoolId) {
            return districtWide || schoolIds.contains(schoolId);
        }
    }

    public record PeriodOption(long id, String code, String name, String status, long schoolYearId) {}

    public record RunRow(
            long id,
            long schoolId,
            long gradingPeriodId,
            String periodCode,
            String runKind,
            String runLabel,
            String status,
            LocalDateTime portalReleaseAt,
            int studentCount,
            int familiesViewed,
            LocalDateTime publishedAt) {

        public boolean released() {
            return portalReleaseAt != null && !portalReleaseAt.isAfter(LocalDateTime.now(java.time.ZoneOffset.UTC));
        }
    }

    public record SnapshotRow(
            long id,
            long runId,
            long studentId,
            String sisId,
            String firstName,
            String lastName,
            String gradeLevel,
            String cardKind,
            int versionNumber,
            boolean current,
            String languageCode,
            String renderFormat,
            LocalDate issuedDate,
            int pageCount,
            boolean familyViewed,
            long schoolId) {}

    public record Readiness(
            int sectionsTotal,
            int sectionsPosted,
            int k5Students,
            int secondaryStudents,
            Map<String, Integer> languages) {}

    public record PublishRequest(long schoolId, long gradingPeriodId, String runKind, String runLabel, LocalDateTime portalReleaseAt) {}

    public record PublishResult(long runId, int published, int skipped, List<String> warnings) {}

    /** A loaded snapshot: metadata plus the immutable payload JSON and primary-language PDF. */
    public record SnapshotDoc(SnapshotRow row, String payloadJson, byte[] pdfBytes) {}

    // ---- Print view --------------------------------------------------------------------------------------

    /** One printed row: a domain header, a standard, a course, or a comment line. */
    public record PrintRow(String kind, String label, String teacher, List<String> marks, String comment) {}

    public record PrintView(
            long snapshotId,
            String lang,
            boolean rtl,
            Map<String, String> chrome,
            String districtName,
            String schoolName,
            String studentName,
            String sisId,
            String grade,
            String schoolYear,
            String period,
            String homeroomTeacher,
            String issuedLine,
            boolean revised,
            int version,
            String cardKind,
            List<String> columns,
            List<PrintRow> rows,
            List<String> legend,
            String accommodatedNote,
            String generalComment,
            String schoolMessage) {

        public String t(String key) {
            return chrome.getOrDefault(key, key);
        }
    }

    // ---- Localized chrome --------------------------------------------------------------------------------

    private static Map<String, String> chrome(String... kv) {
        java.util.LinkedHashMap<String, String> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return Map.copyOf(m);
    }

    private static final Map<String, Map<String, String>> CHROME = Map.of(
            "en", chrome("title", "Report Card", "student", "Student", "grade", "Grade", "year", "School Year",
                    "period", "Grading Period", "issued", "Issued", "revised", "REVISED", "homeroom", "Homeroom Teacher",
                    "standard", "Reporting Standard", "course", "Course", "teacher", "Teacher", "gradeCol", "Grade",
                    "percent", "Percent", "credits", "Credits", "comment", "Comment", "general", "Teacher Comments",
                    "legend", "Scale Legend", "school", "School",
                    "accommodated", "* Assessed with documented curriculum accommodations or modifications",
                    "print", "Print / Save PDF"),
            "es", chrome("title", "Boletín de calificaciones", "student", "Estudiante", "grade", "Grado", "year", "Año escolar",
                    "period", "Período de calificaciones", "issued", "Emitido", "revised", "REVISADO",
                    "homeroom", "Maestro(a) de aula", "standard", "Estándar de reporte", "course", "Curso",
                    "teacher", "Maestro(a)", "gradeCol", "Calificación", "percent", "Porcentaje", "credits", "Créditos",
                    "comment", "Comentario", "general", "Comentarios del maestro", "legend", "Escala de calificación",
                    "school", "Escuela",
                    "accommodated", "* Evaluado con adaptaciones o modificaciones curriculares documentadas",
                    "print", "Imprimir / Guardar PDF"),
            "ar", chrome("title", "بطاقة التقرير", "student", "الطالب", "grade", "الصف", "year", "السنة الدراسية",
                    "period", "فترة التقييم", "issued", "تاريخ الإصدار", "revised", "منقحة", "homeroom", "معلم الفصل",
                    "standard", "معيار التقرير", "course", "المقرر", "teacher", "المعلم", "gradeCol", "الدرجة",
                    "percent", "النسبة", "credits", "الساعات المعتمدة", "comment", "تعليق", "general", "تعليقات المعلم",
                    "legend", "مفتاح التقدير", "school", "المدرسة",
                    "accommodated", "* تم التقييم مع تسهيلات أو تعديلات منهجية موثقة", "print", "طباعة / حفظ PDF"),
            "bn", chrome("title", "রিপোর্ট কার্ড", "student", "শিক্ষার্থী", "grade", "শ্রেণি", "year", "শিক্ষাবর্ষ",
                    "period", "মূল্যায়ন সময়কাল", "issued", "প্রদানের তারিখ", "revised", "সংশোধিত", "homeroom", "হোমরুম শিক্ষক",
                    "standard", "রিপোর্টিং স্ট্যান্ডার্ড", "course", "কোর্স", "teacher", "শিক্ষক", "gradeCol", "গ্রেড",
                    "percent", "শতাংশ", "credits", "ক্রেডিট", "comment", "মন্তব্য", "general", "শিক্ষকের মন্তব্য",
                    "legend", "গ্রেডিং স্কেল", "school", "বিদ্যালয়",
                    "accommodated", "* নথিভুক্ত পাঠ্যক্রম সহায়তা বা পরিবর্তনসহ মূল্যায়িত", "print", "প্রিন্ট / PDF সংরক্ষণ"));

    public static Map<String, String> chromeFor(String lang) {
        return CHROME.getOrDefault(lang, CHROME.get("en"));
    }
}
