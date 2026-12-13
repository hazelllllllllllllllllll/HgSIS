package org.hydrogen.migrate;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Declarative description of one legacy export: which source column feeds each canonical field, which school
 * codes exist, how enrollment types and marks are spelled, and the FTE limits. Districts write one profile per
 * legacy system instead of the importer hard-coding any vendor's layout.
 *
 * <p>A canonical field with no mapping is read from a column of the same name. Column names are matched after
 * {@link CsvReader#normalizeHeader} (trimmed, lower-case).
 *
 * <p>Fail-closed: the planner refuses a file (code {@code MISSING_COLUMN}) that lacks the column of a required
 * field, of any field the profile maps to a differently named column, or of a field that feeds a check
 * ({@link CutoverEntity#checked()}: {@code state_student_id}, and the enrollment {@code school_year} and
 * {@code exit_date}) unless {@code absentFields} lists it as intentionally absent. Other unmapped optional fields
 * may be absent.
 *
 * <p>Open enrollments: {@code cutoverDate} decides which enrollments are imported as open (active). With a cutover
 * date, an enrollment is open when its exit date is blank or on or after that date (inclusive); without one, when
 * its exit date is blank. Open enrollments make up the report's total open FTE.
 *
 * <p>Overlap: the FTE limits (total FTE, nonpublic shared time, primary enrollments) are checked over every
 * enrollment row of each school year in the export, whatever the cutover date, at any single moment. So two
 * identical full-time primaries that both closed before a summer cutover are still refused. When enrollments are
 * compared, an exit date equal to another enrollment's entry date is a handoff, not an overlap, including when
 * either one is a same-day enrollment (entry equal to exit): a transfer recorded as exit 12/01 and entry 12/01
 * passes, and so does the chain exit 12/01, same-day 12/01, entry 12/01. Ranges overlap when they share any time
 * beyond the handoff day, so exit 12/02 against entry 12/01 overlaps. Two enrollments with identical ranges always
 * overlap, including two identical same-day enrollments, and a same-day enrollment strictly inside another's range
 * overlaps it. A blank exit date means still enrolled.
 *
 * @param name                  label shown in the report, e.g. {@code "legacy-export-v3"}
 * @param stateCode             two-letter state code, e.g. {@code MI}
 * @param schoolYear            {@code YYYY-YYYY}, e.g. {@code 2026-2027}; the default for rows without one
 * @param columns               canonical field -> source column, per entity
 * @param schoolCodes           every valid school / building code; enrollments elsewhere are orphans
 * @param enrollmentTypeCodes   source value (lower-case) -> enrollment type
 * @param validMarks            accepted transcript marks (upper-case)
 * @param numericMarks          whether a numeric mark from 0 to 100 is accepted
 * @param explicitStatuses      transcript statuses (lower-case) that make a row valid without a mark
 * @param datePatterns          accepted date patterns, tried in order
 * @param stateStudentIdPattern regex a state student id must match, or empty for no check
 * @param fteRules              FTE limits
 * @param cutoverDate           the switch-over date, deciding which enrollments are open; {@code null} (the
 *                              default) means only enrollments with a blank exit date are open
 * @param absentFields          per entity, optional checked fields the legacy export intentionally lacks; a
 *                              required field cannot be listed. Default: none
 */
public record CutoverMappingProfile(
        String name,
        String stateCode,
        String schoolYear,
        Map<CutoverEntity, Map<String, String>> columns,
        Set<String> schoolCodes,
        Map<String, EnrollmentType> enrollmentTypeCodes,
        Set<String> validMarks,
        boolean numericMarks,
        Set<String> explicitStatuses,
        List<String> datePatterns,
        String stateStudentIdPattern,
        FteRules fteRules,
        LocalDate cutoverDate,
        Map<CutoverEntity, Set<String>> absentFields) {

    public static final Map<String, EnrollmentType> DEFAULT_ENROLLMENT_TYPE_CODES = Map.of(
            "primary", EnrollmentType.PRIMARY,
            "p", EnrollmentType.PRIMARY,
            "secondary", EnrollmentType.SECONDARY,
            "s", EnrollmentType.SECONDARY,
            "nonpublic", EnrollmentType.NONPUBLIC_SHARED,
            "nonpublic_shared", EnrollmentType.NONPUBLIC_SHARED,
            "shared", EnrollmentType.NONPUBLIC_SHARED);

    public static final Set<String> DEFAULT_MARKS = Set.of(
            "A+", "A", "A-", "B+", "B", "B-", "C+", "C", "C-", "D+", "D", "D-", "E", "F",
            "P", "NP", "PASS", "FAIL", "S", "U", "CR", "NC", "I", "W", "WP", "WF", "AU");

    public static final Set<String> DEFAULT_STATUSES = Set.of(
            "in_progress", "transfer", "withdrawn", "audit", "incomplete", "waived");

    private static final Pattern YEAR = Pattern.compile("(\\d{4})-(\\d{4})");

    public CutoverMappingProfile {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(stateCode, "stateCode");
        if (!stateCode.matches("[A-Z]{2}")) {
            throw new IllegalArgumentException("stateCode must be two upper-case letters");
        }
        var m = YEAR.matcher(Objects.requireNonNull(schoolYear, "schoolYear"));
        if (!m.matches() || Integer.parseInt(m.group(2)) != Integer.parseInt(m.group(1)) + 1) {
            throw new IllegalArgumentException("schoolYear must look like 2026-2027");
        }
        Map<CutoverEntity, Map<String, String>> cols = new EnumMap<>(CutoverEntity.class);
        for (CutoverEntity e : CutoverEntity.values()) {
            Map<String, String> given = columns == null ? Map.of() : columns.getOrDefault(e, Map.of());
            for (String field : given.keySet()) {
                if (!e.fields().contains(field)) {
                    throw new IllegalArgumentException(e.label() + " has no canonical field '" + field + "'");
                }
            }
            Map<String, String> resolved = new LinkedHashMap<>();
            for (String field : e.fields()) {
                resolved.put(field, CsvReader.normalizeHeader(given.getOrDefault(field, field)));
            }
            cols.put(e, java.util.Collections.unmodifiableMap(resolved));
        }
        columns = java.util.Collections.unmodifiableMap(cols);
        schoolCodes = Set.copyOf(Objects.requireNonNull(schoolCodes, "schoolCodes"));
        if (schoolCodes.isEmpty()) {
            throw new IllegalArgumentException("schoolCodes must list at least one school");
        }
        Map<String, EnrollmentType> codes = new LinkedHashMap<>();
        Objects.requireNonNull(enrollmentTypeCodes, "enrollmentTypeCodes")
                .forEach((k, v) -> codes.put(k.trim().toLowerCase(Locale.ROOT), v));
        enrollmentTypeCodes = Map.copyOf(codes);
        validMarks = upper(Objects.requireNonNull(validMarks, "validMarks"));
        explicitStatuses = lower(Objects.requireNonNull(explicitStatuses, "explicitStatuses"));
        List<String> patterns = new ArrayList<>();
        for (String p : Objects.requireNonNull(datePatterns, "datePatterns")) {
            String fixed = p.replace("yyyy", "uuuu");
            DateTimeFormatter.ofPattern(fixed).withResolverStyle(ResolverStyle.STRICT);
            patterns.add(fixed);
        }
        if (patterns.isEmpty()) {
            throw new IllegalArgumentException("datePatterns must not be empty");
        }
        datePatterns = List.copyOf(patterns);
        stateStudentIdPattern = stateStudentIdPattern == null ? "" : stateStudentIdPattern;
        if (!stateStudentIdPattern.isEmpty()) {
            Pattern.compile(stateStudentIdPattern);
        }
        Objects.requireNonNull(fteRules, "fteRules");
        Map<CutoverEntity, Set<String>> absent = new EnumMap<>(CutoverEntity.class);
        for (CutoverEntity e : CutoverEntity.values()) {
            Set<String> given = absentFields == null ? Set.of() : absentFields.getOrDefault(e, Set.of());
            for (String field : given) {
                if (!e.fields().contains(field)) {
                    throw new IllegalArgumentException(e.label() + " has no canonical field '" + field + "'");
                }
                if (e.required().contains(field)) {
                    throw new IllegalArgumentException(e.label() + " field '" + field
                            + "' is required and cannot be declared absent");
                }
            }
            absent.put(e, Set.copyOf(given));
        }
        absentFields = java.util.Collections.unmodifiableMap(absent);
    }

    /** Whether the profile declares {@code field} of {@code entity} intentionally absent from the export. */
    public boolean declaredAbsent(CutoverEntity entity, String field) {
        return absentFields.get(entity).contains(field);
    }

    /** The normalized source column for {@code field}. */
    public String column(CutoverEntity entity, String field) {
        return columns.get(entity).get(field);
    }

    public static Builder builder(String name, String stateCode, String schoolYear) {
        return new Builder(name, stateCode, schoolYear);
    }

    private static Set<String> upper(Set<String> in) {
        Set<String> out = new LinkedHashSet<>();
        in.forEach(s -> out.add(s.trim().toUpperCase(Locale.ROOT)));
        return Set.copyOf(out);
    }

    private static Set<String> lower(Set<String> in) {
        Set<String> out = new LinkedHashSet<>();
        in.forEach(s -> out.add(s.trim().toLowerCase(Locale.ROOT)));
        return Set.copyOf(out);
    }

    /** Fluent construction with the defaults above. */
    public static final class Builder {
        private final String name;
        private final String stateCode;
        private final String schoolYear;
        private final Map<CutoverEntity, Map<String, String>> columns = new EnumMap<>(CutoverEntity.class);
        private final Set<String> schoolCodes = new LinkedHashSet<>();
        private Map<String, EnrollmentType> enrollmentTypeCodes = DEFAULT_ENROLLMENT_TYPE_CODES;
        private Set<String> validMarks = DEFAULT_MARKS;
        private boolean numericMarks = true;
        private Set<String> explicitStatuses = DEFAULT_STATUSES;
        private List<String> datePatterns = List.of("uuuu-MM-dd");
        private String stateStudentIdPattern = "";
        private FteRules fteRules = FteRules.DEFAULT;
        private LocalDate cutoverDate;
        private final Map<CutoverEntity, Set<String>> absentFields = new EnumMap<>(CutoverEntity.class);

        private Builder(String name, String stateCode, String schoolYear) {
            this.name = name;
            this.stateCode = stateCode;
            this.schoolYear = schoolYear;
        }

        /** Maps canonical {@code field} of {@code entity} to the legacy {@code sourceColumn}. */
        public Builder map(CutoverEntity entity, String field, String sourceColumn) {
            columns.computeIfAbsent(entity, e -> new LinkedHashMap<>()).put(field, sourceColumn);
            return this;
        }

        public Builder schools(String... codes) {
            schoolCodes.addAll(List.of(codes));
            return this;
        }

        public Builder enrollmentTypeCodes(Map<String, EnrollmentType> codes) {
            this.enrollmentTypeCodes = codes;
            return this;
        }

        public Builder validMarks(Set<String> marks) {
            this.validMarks = marks;
            return this;
        }

        public Builder numericMarks(boolean allowed) {
            this.numericMarks = allowed;
            return this;
        }

        public Builder explicitStatuses(Set<String> statuses) {
            this.explicitStatuses = statuses;
            return this;
        }

        public Builder datePatterns(String... patterns) {
            this.datePatterns = List.of(patterns);
            return this;
        }

        public Builder stateStudentIdPattern(String regex) {
            this.stateStudentIdPattern = regex;
            return this;
        }

        public Builder fteRules(FteRules rules) {
            this.fteRules = rules;
            return this;
        }

        /** The switch-over date; enrollments exiting on or after it are open. Overlap checks ignore it. */
        public Builder cutoverDate(LocalDate date) {
            this.cutoverDate = date;
            return this;
        }

        /** Declares that the export intentionally has no column for optional {@code field}. */
        public Builder absent(CutoverEntity entity, String field) {
            absentFields.computeIfAbsent(entity, e -> new LinkedHashSet<>()).add(field);
            return this;
        }

        public CutoverMappingProfile build() {
            return new CutoverMappingProfile(name, stateCode, schoolYear, columns, schoolCodes, enrollmentTypeCodes,
                    validMarks, numericMarks, explicitStatuses, datePatterns, stateStudentIdPattern, fteRules,
                    cutoverDate, absentFields);
        }
    }
}
