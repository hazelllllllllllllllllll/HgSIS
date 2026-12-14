package org.hydrogen.domain.standards;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** Immutable view and request models for the K-5 standards catalog and gradebook. */
public final class StandardsModels {

    private StandardsModels() {}

    /** Grades that use the K-5 standards report card. */
    public static final List<String> K5_GRADES = List.of("DK", "Y5", "TK", "K", "1", "2", "3", "4", "5");

    public static final String ALL_K5 = "ALL_K5";

    public static boolean isK5Grade(String grade) {
        return grade != null && K5_GRADES.contains(grade.trim().toUpperCase(Locale.ROOT));
    }

    // ---- Proficiency scales ------------------------------------------------------------------------------

    /** One scale level; {@code labels} holds localized descriptions keyed by language (en/es/ar/bn). */
    public record ScaleLevel(String code, BigDecimal rank, boolean assessed, Map<String, String> labels) {
        public String label(String lang) {
            return labels.getOrDefault(lang, labels.get("en"));
        }
    }

    /** A proficiency scale: {@code academic} (4-point) or {@code habits} (3-point). */
    public record Scale(String kind, List<ScaleLevel> levels) {

        public Optional<ScaleLevel> find(String code) {
            if (code == null) {
                return Optional.empty();
            }
            String c = code.strip().toUpperCase(Locale.ROOT);
            if (c.equals("N")) {
                c = "NA";
            }
            String wanted = c;
            return levels.stream().filter(l -> l.code().equals(wanted)).findFirst();
        }

        public List<ScaleLevel> assessedLevels() {
            return levels.stream().filter(ScaleLevel::assessed).toList();
        }
    }

    private static ScaleLevel lvl(String code, String rank, boolean assessed, String en, String es, String ar, String bn) {
        return new ScaleLevel(code, new BigDecimal(rank), assessed, Map.of("en", en, "es", es, "ar", ar, "bn", bn));
    }

    public static final Scale ACADEMIC = new Scale("academic", List.of(
            lvl("4", "4.00", true, "Exceeds Standard", "Supera el est\u00e1ndar", "\u064a\u0641\u0648\u0642 \u0627\u0644\u0645\u0639\u064a\u0627\u0631", "\u09ae\u09be\u09a8 \u0985\u09a4\u09bf\u0995\u09cd\u09b0\u09ae \u0995\u09b0\u09c7"),
            lvl("3", "3.00", true, "Meets Standard", "Cumple el est\u00e1ndar", "\u064a\u062d\u0642\u0642 \u0627\u0644\u0645\u0639\u064a\u0627\u0631", "\u09ae\u09be\u09a8 \u09aa\u09c2\u09b0\u09a3 \u0995\u09b0\u09c7"),
            lvl("2", "2.00", true, "Progressing Toward Standard", "Progresa hacia el est\u00e1ndar", "\u064a\u062a\u0642\u062f\u0645 \u0646\u062d\u0648 \u0627\u0644\u0645\u0639\u064a\u0627\u0631", "\u09ae\u09be\u09a8\u09c7\u09b0 \u09a6\u09bf\u0995\u09c7 \u0985\u0997\u09cd\u09b0\u09b8\u09b0 \u09b9\u099a\u09cd\u099b\u09c7"),
            lvl("1", "1.00", true, "Area of Concern", "\u00c1rea de preocupaci\u00f3n", "\u0645\u062c\u0627\u0644 \u0642\u0644\u0642", "\u0989\u09a6\u09cd\u09ac\u09c7\u0997\u09c7\u09b0 \u0995\u09cd\u09b7\u09c7\u09a4\u09cd\u09b0"),
            lvl("NA", "0.00", false, "Not Assessed This Term", "No evaluado este per\u00edodo", "\u0644\u0645 \u064a\u064f\u0642\u064a\u064e\u0651\u0645 \u0647\u0630\u0627 \u0627\u0644\u0641\u0635\u0644", "\u098f\u0987 \u09ae\u09c7\u09af\u09bc\u09be\u09a6\u09c7 \u09ae\u09c2\u09b2\u09cd\u09af\u09be\u09af\u09bc\u09bf\u09a4 \u09b9\u09af\u09bc\u09a8\u09bf")));

    public static final Scale HABITS = new Scale("habits", List.of(
            lvl("C", "3.00", true, "Consistently", "Siempre", "\u0628\u0627\u0633\u062a\u0645\u0631\u0627\u0631", "\u09b8\u09ac\u09b8\u09ae\u09af\u09bc"),
            lvl("S", "2.00", true, "Sometimes", "A veces", "\u0623\u062d\u064a\u0627\u0646\u064b\u0627", "\u09ae\u09be\u099d\u09c7 \u09ae\u09be\u099d\u09c7"),
            lvl("R", "1.00", true, "Rarely / Needs Support", "Rara vez o necesita apoyo", "\u0646\u0627\u062f\u0631\u064b\u0627 \u0623\u0648 \u064a\u062d\u062a\u0627\u062c \u0625\u0644\u0649 \u062f\u0639\u0645", "\u0995\u09a6\u09be\u099a\u09bf\u09ce \u09ac\u09be \u09b8\u09b9\u09be\u09af\u09bc\u09a4\u09be \u09aa\u09cd\u09b0\u09af\u09bc\u09cb\u099c\u09a8"),
            lvl("NA", "0.00", false, "Not Observed", "No observado", "\u0644\u0645 \u064a\u064f\u0644\u0627\u062d\u064e\u0638", "\u09aa\u09b0\u09cd\u09af\u09ac\u09c7\u0995\u09cd\u09b7\u09a3 \u0995\u09b0\u09be \u09b9\u09af\u09bc\u09a8\u09bf")));

    /** Scale used by a domain: Learner &amp; Work Habits use the 3-point scale, everything else 4-point. */
    public static Scale scaleForDomainKind(String domainKind) {
        return "learner_habits".equals(domainKind) ? HABITS : ACADEMIC;
    }

    // ---- Catalog -----------------------------------------------------------------------------------------

    public record FrameworkRow(
            long id,
            Long schoolId,
            long schoolYearId,
            String code,
            String name,
            String gradeLevel,
            String sourcePackCode,
            String rollupMethod,
            BigDecimal decayRecentWeightPct,
            boolean active,
            int domainCount,
            int standardCount) {}

    public record DomainRow(
            long id,
            long frameworkId,
            String frameworkCode,
            String code,
            String nameEn,
            String domainKind,
            int sortOrder,
            int standardCount,
            Map<String, String> translations) {}

    public record StandardRow(
            long id,
            long domainId,
            String code,
            String stateRefCode,
            String labelEn,
            int sortOrder,
            Map<String, String> translations) {}

    public record CourseMapping(
            long id,
            long courseId,
            String courseCode,
            String courseTitle,
            long domainId,
            String domainCode,
            String domainName,
            String frameworkCode,
            String appliesToGradeLevel) {}

    public record CourseOption(long id, String courseCode, String title) {}

    public record ImportSummary(int frameworksCreated, int frameworksSkipped, int domains, int standards, int translations) {}

    public record CsvPreview(int validRows, List<String> errors) {
        public boolean ok() {
            return errors.isEmpty();
        }
    }

    /** Translation coverage for a framework: percent (0-100) per language over domains plus standards. */
    public record TranslationCoverage(Map<String, Integer> percentByLanguage, int totalItems) {
        public String pill() {
            return "es " + percentByLanguage.getOrDefault("es", 0) + "% | ar "
                    + percentByLanguage.getOrDefault("ar", 0) + "% | bn " + percentByLanguage.getOrDefault("bn", 0) + "%";
        }
    }

    // ---- Gradebook ---------------------------------------------------------------------------------------

    public record SectionHeader(
            long sectionId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            long schoolId,
            long schoolYearId,
            boolean homeroom) {}

    public record PeriodRow(long id, String code, String name, String status, LocalDate startsOn, LocalDate endsOn) {
        public boolean locked() {
            return "locked".equals(status);
        }
    }

    public record DomainTab(long domainId, String code, String name, String kind, int standardCount) {}

    public record GridStudent(long studentId, String sisId, String firstName, String lastName, String gradeLevel) {}

    public record GridStandard(long standardId, long domainId, String code, String stateRefCode, String label) {}

    /** One grid cell. {@code suggested} is the evidence rollup; {@code code} is the teacher's mark (may be blank). */
    public record GridCell(
            String code, boolean override, boolean accommodated, String suggested, int evidenceCount, String status) {

        public static final GridCell EMPTY = new GridCell("", false, false, null, 0, "draft");
    }

    public record EvidenceRow(long id, String title, LocalDate date, String notes, boolean published, int standardCount, int scoreCount) {}

    public record SnippetOption(long id, String label, String body) {}

    public record CommentRow(String freeTextEn, List<Long> snippetIds) {}

    /** Everything the standards gradebook screen needs for one section, period, domain and grade filter. */
    public record SectionGrid(
            SectionHeader section,
            List<PeriodRow> periods,
            PeriodRow period,
            List<DomainTab> domains,
            DomainTab domain,
            List<String> gradeFilters,
            String gradeFilter,
            List<GridStudent> students,
            List<GridStandard> standards,
            Map<String, GridCell> cells,
            Map<String, CommentRow> comments,
            List<EvidenceRow> evidence,
            List<SnippetOption> snippets,
            Scale scale,
            boolean canEdit,
            boolean canEditGeneralComment) {

        public static String cellKey(long studentId, long standardId) {
            return studentId + ":" + standardId;
        }

        public static String commentKey(long studentId, Long domainId) {
            return studentId + ":" + (domainId == null ? "general" : domainId.toString());
        }

        public GridCell cell(long studentId, long standardId) {
            return cells.getOrDefault(cellKey(studentId, standardId), GridCell.EMPTY);
        }

        public CommentRow comment(long studentId, Long domainId) {
            return comments.get(commentKey(studentId, domainId));
        }
    }

    // ---- Requests ----------------------------------------------------------------------------------------

    public record MarkEntry(long studentId, long standardId, String code, boolean accommodated) {}

    public record EvidenceScoreEntry(long studentId, long standardId, String code) {}

    public record EvidenceRequest(
            long sectionId,
            long gradingPeriodId,
            String title,
            LocalDate evidenceDate,
            String notes,
            boolean publishedToPortal,
            List<Long> standardIds,
            List<EvidenceScoreEntry> scores) {}

    public record PostResult(int posted, int blankCells) {}
}
