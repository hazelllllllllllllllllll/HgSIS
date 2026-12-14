package org.hydrogen.spi.standards;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-computation state standards catalog SPI (K-5 reporting standards, domains and default proficiency scales).
 *
 * <p>Mirrors the immunization pack pattern: core stays state-neutral while a state module (for Michigan,
 * {@code MichiganK5StandardsPack}) ships a classroom-ready, fully editable starter catalog. Zero external
 * dependencies: only {@code java.*} types appear here.
 */
public interface StandardsCatalogPack {

    /** Grade value used for catalogs shared by every K-5 grade (Specials and Learner &amp; Work Habits). */
    String ALL_K5 = "ALL_K5";

    /** Language codes a pack may translate into (English is always the base text). */
    List<String> TRANSLATION_LANGUAGES = List.of("es", "ar", "bn");

    /** Stable code of the pack, e.g. {@code mi-mde-k5-2026}. */
    String packCode();

    /** Human readable pack name. */
    String displayName();

    /** Grades this pack covers: {@code K}..{@code 5} plus {@link #ALL_K5}. */
    List<String> supportedGrades();

    /** Domains (with child reporting standards) for one grade, or {@link #ALL_K5} for the shared catalog. */
    List<StandardDomainSpec> domainsForGrade(String gradeLevel);

    /** Default proficiency scales (4-point Academic Mastery and 3-point Learner &amp; Work Habits). */
    List<ProficiencyScaleSpec> defaultScales();

    /** A gradeable reporting standard. Localized labels are keyed by {@code es}, {@code ar}, {@code bn}. */
    record ReportingStandardSpec(
            String code,
            String stateRefCode,
            String labelEn,
            Map<String, String> labelTranslations,
            int sortOrder) {

        public ReportingStandardSpec {
            labelTranslations = labelTranslations == null ? Map.of() : Map.copyOf(labelTranslations);
        }
    }

    /** A subject, specials or learner-habits grouping of reporting standards. */
    record StandardDomainSpec(
            String code,
            String nameEn,
            Map<String, String> nameTranslations,
            String domainKind,
            int sortOrder,
            List<ReportingStandardSpec> standards) {

        public StandardDomainSpec {
            nameTranslations = nameTranslations == null ? Map.of() : Map.copyOf(nameTranslations);
            standards = standards == null ? List.of() : List.copyOf(standards);
        }
    }

    /** One level on a proficiency scale. {@code rank} is exact decimal text, e.g. {@code "4.00"}. */
    record ScaleLevelSpec(
            String code,
            String rank,
            boolean assessed,
            String shortEn,
            String descriptionEn,
            Map<String, String> descriptionTranslations) {

        public ScaleLevelSpec {
            descriptionTranslations = descriptionTranslations == null ? Map.of() : Map.copyOf(descriptionTranslations);
        }
    }

    /** A proficiency scale. {@code scaleKind} is {@code academic} or {@code habits}. */
    record ProficiencyScaleSpec(String scaleKind, String name, List<ScaleLevelSpec> levels) {

        public ProficiencyScaleSpec {
            levels = levels == null ? List.of() : List.copyOf(levels);
        }
    }

    /** One row of the district standards CSV. */
    record CsvRow(
            String gradeLevel,
            String domainCode,
            String domainNameEn,
            String standardCode,
            String labelEn,
            String labelEs,
            String labelAr,
            String labelBn,
            int sortOrder) {}

    /** Result of parsing a standards CSV: rows that passed validation plus per-line errors. */
    record CsvParseResult(List<CsvRow> rows, List<String> errors) {

        public CsvParseResult {
            rows = List.copyOf(rows);
            errors = List.copyOf(errors);
        }

        public boolean ok() {
            return errors.isEmpty();
        }
    }

    /** Header of the district standards CSV. */
    String CSV_HEADER =
            "grade_level,domain_code,domain_name_en,standard_code,label_en,label_es,label_ar,label_bn,sort_order";

    /** Flattens this pack into CSV rows (one per reporting standard, in grade, domain and sort order). */
    default List<CsvRow> toCsvRows() {
        List<CsvRow> out = new ArrayList<>();
        for (String grade : supportedGrades()) {
            for (StandardDomainSpec d : domainsForGrade(grade)) {
                for (ReportingStandardSpec s : d.standards()) {
                    out.add(new CsvRow(grade, d.code(), d.nameEn(), s.code(), s.labelEn(),
                            s.labelTranslations().getOrDefault("es", ""),
                            s.labelTranslations().getOrDefault("ar", ""),
                            s.labelTranslations().getOrDefault("bn", ""),
                            s.sortOrder()));
                }
            }
        }
        return out;
    }

    /** CSV text (RFC 4180 quoting) for the given rows, with {@link #CSV_HEADER}. */
    static String writeCsv(List<CsvRow> rows) {
        StringBuilder sb = new StringBuilder(CSV_HEADER).append('\n');
        for (CsvRow r : rows) {
            sb.append(csv(r.gradeLevel())).append(',')
                    .append(csv(r.domainCode())).append(',')
                    .append(csv(r.domainNameEn())).append(',')
                    .append(csv(r.standardCode())).append(',')
                    .append(csv(r.labelEn())).append(',')
                    .append(csv(r.labelEs())).append(',')
                    .append(csv(r.labelAr())).append(',')
                    .append(csv(r.labelBn())).append(',')
                    .append(r.sortOrder()).append('\n');
        }
        return sb.toString();
    }

    /**
     * Fail-closed CSV parser. Validates the header, required columns, grade values and sort order, and reports
     * every problem with its line number; callers must not commit when {@link CsvParseResult#ok()} is false.
     */
    static CsvParseResult parseCsv(String text) {
        List<CsvRow> rows = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        if (text == null || text.isBlank()) {
            errors.add("CSV is empty.");
            return new CsvParseResult(rows, errors);
        }
        List<List<String>> records = splitRecords(text.startsWith("\uFEFF") ? text.substring(1) : text);
        if (records.isEmpty() || !String.join(",", records.getFirst()).trim().equalsIgnoreCase(CSV_HEADER)) {
            errors.add("Line 1: header must be exactly: " + CSV_HEADER);
            return new CsvParseResult(rows, errors);
        }
        Map<String, Boolean> seen = new LinkedHashMap<>();
        for (int i = 1; i < records.size(); i++) {
            List<String> f = records.get(i);
            int line = i + 1;
            if (f.size() == 1 && f.getFirst().isBlank()) {
                continue;
            }
            if (f.size() != 9) {
                errors.add("Line " + line + ": expected 9 columns but found " + f.size() + ".");
                continue;
            }
            String grade = f.get(0).trim().toUpperCase();
            if (!List.of("DK", "Y5", "TK", "K", "1", "2", "3", "4", "5", ALL_K5).contains(grade)) {
                errors.add("Line " + line + ": unknown grade_level '" + f.get(0).trim() + "'.");
                continue;
            }
            String domainCode = f.get(1).trim();
            String domainName = f.get(2).trim();
            String standardCode = f.get(3).trim();
            String label = f.get(4).trim();
            if (domainCode.isEmpty() || domainName.isEmpty() || standardCode.isEmpty() || label.isEmpty()) {
                errors.add("Line " + line + ": domain_code, domain_name_en, standard_code and label_en are required.");
                continue;
            }
            if (domainCode.length() > 40 || standardCode.length() > 40 || label.length() > 400) {
                errors.add("Line " + line + ": a value exceeds its maximum length.");
                continue;
            }
            int sort;
            try {
                sort = Integer.parseInt(f.get(8).trim());
            } catch (NumberFormatException e) {
                errors.add("Line " + line + ": sort_order must be a whole number.");
                continue;
            }
            String key = grade + "|" + domainCode.toLowerCase() + "|" + standardCode.toLowerCase();
            if (seen.put(key, Boolean.TRUE) != null) {
                errors.add("Line " + line + ": duplicate standard " + standardCode + " in " + domainCode + " for " + grade + ".");
                continue;
            }
            rows.add(new CsvRow(grade, domainCode, domainName, standardCode, label,
                    f.get(5).trim(), f.get(6).trim(), f.get(7).trim(), sort));
        }
        return new CsvParseResult(rows, errors);
    }

    private static String csv(String v) {
        String s = v == null ? "" : v;
        // Neutralize spreadsheet formula injection on export while keeping RFC 4180 quoting.
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) {
            s = "'" + s;
        }
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private static List<List<String>> splitRecords(String text) {
        List<List<String>> records = new ArrayList<>();
        List<String> fields = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                fields.add(cur.toString());
                cur.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                fields.add(cur.toString());
                cur.setLength(0);
                records.add(fields);
                fields = new ArrayList<>();
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0 || !fields.isEmpty()) {
            fields.add(cur.toString());
            records.add(fields);
        }
        return records;
    }
}
