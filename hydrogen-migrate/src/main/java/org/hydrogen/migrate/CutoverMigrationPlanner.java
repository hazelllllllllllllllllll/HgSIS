package org.hydrogen.migrate;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Turns a legacy SIS CSV export into canonical records and a {@link ReconciliationReport}, refusing the cutover
 * when any preflight check fails.
 *
 * <p>Checks, all reported with line numbers and canonical field names only:
 * <ul>
 *   <li>required values present; dates, decimals, school years and enrollment types parse;</li>
 *   <li>{@code DUPLICATE_SIS_ID} / {@code DUPLICATE_STATE_STUDENT_ID}: every row sharing the value is rejected,
 *       so the outcome does not depend on row order;</li>
 *   <li>{@code FUZZY_DUPLICATE_STUDENT} (warning): different sis_id but the same birth date, last name and first
 *       initial, compared without accents or case;</li>
 *   <li>per student and school year, over open enrollments (blank exit date): total FTE at most
 *       {@link FteRules#maxTotalOpen()}, nonpublic shared time at most {@link FteRules#maxNonpublicShared()},
 *       and at most {@link FteRules#maxOpenPrimary()} primary enrollments;</li>
 *   <li>orphans: enrollments, guardian links and transcript rows naming an unknown student, and enrollments or
 *       students naming a school code the profile does not list;</li>
 *   <li>transcript credits: attempted and earned not negative, earned not above attempted, and a mark on the
 *       profile's grade scale or an explicit status.</li>
 * </ul>
 *
 * <p>Structural problems (malformed CSV, a mapped column missing from the header) throw instead of producing a
 * report, because no row from that file can be trusted.
 */
public final class CutoverMigrationPlanner {

    /** First line of the canonical text; bump the version if the encoding ever changes. */
    public static final String CANONICAL_HEADER = "hydrogen-cutover-canonical/1";

    private static final Pattern DECIMAL = Pattern.compile("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)");
    private static final Pattern SCHOOL_YEAR = Pattern.compile("(\\d{4})-(\\d{4})");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern NON_LETTERS = Pattern.compile("[^\\p{L}]+");
    private static final BigDecimal HUNDRED = new BigDecimal("100");

    private final CsvReader.Limits limits;

    public CutoverMigrationPlanner() {
        this(CsvReader.Limits.DEFAULT);
    }

    public CutoverMigrationPlanner(CsvReader.Limits limits) {
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    /** One parsed source row with its findings and typed values. */
    private static final class Row {
        final CutoverEntity entity;
        final long line;
        final Map<String, String> fields = new LinkedHashMap<>();
        final List<Finding> findings = new ArrayList<>();
        BigDecimal fte;
        BigDecimal attempted;
        BigDecimal earned;
        EnrollmentType type;
        boolean open;
        boolean yearValid = true;

        Row(CutoverEntity entity, long line) {
            this.entity = entity;
            this.line = line;
        }

        String get(String field) {
            return fields.getOrDefault(field, "");
        }

        void error(String code, String message) {
            findings.add(new Finding(Finding.Severity.ERROR, code, entity, line, message));
        }

        void warn(String code, String message) {
            findings.add(new Finding(Finding.Severity.WARNING, code, entity, line, message));
        }

        boolean rejected() {
            return findings.stream().anyMatch(f -> f.severity() == Finding.Severity.ERROR);
        }

        boolean warned() {
            return findings.stream().anyMatch(f -> f.severity() == Finding.Severity.WARNING);
        }
    }

    /** Reads, checks and reconciles one cutover bundle. Every stream in {@code sources} is closed. */
    public CutoverPlan plan(CutoverMappingProfile profile, CutoverSources sources) {
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(sources, "sources");
        Map<CutoverEntity, List<Row>> rows = new EnumMap<>(CutoverEntity.class);
        try {
            for (CutoverEntity e : CutoverEntity.values()) {
                InputStream in = sources.stream(e);
                rows.put(e, in == null ? List.of() : read(profile, e, in));
            }
        } finally {
            closeAll(sources);
        }

        checkStudents(profile, rows.get(CutoverEntity.STUDENT));
        Set<String> studentIds = rows.get(CutoverEntity.STUDENT).stream()
                .map(r -> r.get("sis_id"))
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
        for (CutoverEntity e : List.of(CutoverEntity.ENROLLMENT, CutoverEntity.GUARDIAN, CutoverEntity.TRANSCRIPT)) {
            for (Row r : rows.get(e)) {
                String id = r.get("sis_id");
                if (!id.isEmpty() && !studentIds.contains(id)) {
                    r.error("ORPHAN_STUDENT", "sis_id does not match any row in the student file");
                }
            }
        }
        checkFte(profile, rows.get(CutoverEntity.ENROLLMENT));

        return reconcile(profile, rows);
    }

    private List<Row> read(CutoverMappingProfile profile, CutoverEntity entity, InputStream in) {
        String source = entity.label() + " file";
        List<Row> out = new ArrayList<>();
        try (CsvReader csv = CsvReader.open(in, source, limits)) {
            List<String> missing = new ArrayList<>();
            for (String field : entity.fields()) {
                String column = profile.column(entity, field);
                // A required field, or one the profile maps to a differently named column, must be present:
                // silently reading blanks would switch off checks such as duplicate state ids or open FTE.
                boolean mustExist = entity.required().contains(field) || !column.equals(field);
                if (mustExist && !csv.hasColumn(column)) {
                    missing.add("'" + column + "' (" + field + ")");
                }
            }
            if (!missing.isEmpty()) {
                throw new CutoverRefusedException(source + " is missing mapped column(s) " + String.join(", ", missing));
            }
            for (CsvReader.Row raw = csv.next(); raw != null; raw = csv.next()) {
                Row row = new Row(entity, raw.lineNumber());
                for (String field : entity.fields()) {
                    String v = clean(raw.get(profile.column(entity, field)));
                    if (!v.isEmpty()) {
                        row.fields.put(field, v);
                    } else if (entity.required().contains(field)) {
                        row.error("MISSING_VALUE", "required field '" + field + "' is blank");
                    }
                }
                switch (entity) {
                    case STUDENT -> parseStudent(profile, row);
                    case ENROLLMENT -> parseEnrollment(profile, row);
                    case GUARDIAN -> { }
                    case TRANSCRIPT -> parseTranscript(profile, row);
                }
                out.add(row);
            }
        }
        return out;
    }

    private static void parseStudent(CutoverMappingProfile profile, Row row) {
        date(profile, row, "birth_date");
        String ssid = row.get("state_student_id");
        if (!ssid.isEmpty() && !profile.stateStudentIdPattern().isEmpty()
                && !ssid.matches(profile.stateStudentIdPattern())) {
            row.error("INVALID_STATE_STUDENT_ID", "state_student_id does not match the profile's "
                    + profile.stateCode() + " format");
        }
        school(profile, row);
    }

    private static void parseEnrollment(CutoverMappingProfile profile, Row row) {
        if (row.get("school_year").isEmpty()) {
            row.fields.put("school_year", profile.schoolYear());
        }
        schoolYear(row);
        school(profile, row);
        LocalDate entry = date(profile, row, "entry_date");
        LocalDate exit = date(profile, row, "exit_date");
        row.open = row.get("exit_date").isEmpty();
        if (entry != null && exit != null && exit.isBefore(entry)) {
            row.error("INVALID_DATE_RANGE", "exit_date is before entry_date");
        }
        row.fte = decimal(row, "fte");
        if (row.fte != null && row.fte.signum() < 0) {
            row.error("INVALID_FTE", "fte is negative");
            row.fte = null;
        }
        String code = row.get("enrollment_type");
        if (!code.isEmpty()) {
            row.type = profile.enrollmentTypeCodes().get(code.toLowerCase(Locale.ROOT));
            if (row.type == null) {
                row.error("INVALID_ENROLLMENT_TYPE", "enrollment_type is not one of the profile's codes");
            } else {
                row.fields.put("enrollment_type", row.type.name().toLowerCase(Locale.ROOT));
            }
        }
    }

    private static void parseTranscript(CutoverMappingProfile profile, Row row) {
        schoolYear(row);
        row.attempted = decimal(row, "credits_attempted");
        row.earned = decimal(row, "credits_earned");
        if (row.attempted != null && row.attempted.signum() < 0) {
            row.error("INVALID_CREDITS", "credits_attempted is negative");
        }
        if (row.earned != null && row.earned.signum() < 0) {
            row.error("INVALID_CREDITS", "credits_earned is negative");
        }
        if (row.attempted != null && row.earned != null && row.attempted.signum() >= 0
                && row.earned.compareTo(row.attempted) > 0) {
            row.error("CREDITS_EARNED_EXCEED_ATTEMPTED", "credits_earned is greater than credits_attempted");
        }
        String mark = row.get("mark").toUpperCase(Locale.ROOT);
        String status = row.get("status").toLowerCase(Locale.ROOT);
        if (!mark.isEmpty()) {
            row.fields.put("mark", mark);
        }
        if (!status.isEmpty()) {
            row.fields.put("status", status);
        }
        boolean markOk = !mark.isEmpty() && (profile.validMarks().contains(mark) || numericMark(profile, mark));
        boolean statusOk = !status.isEmpty() && profile.explicitStatuses().contains(status);
        if (!markOk && !statusOk) {
            row.error("INVALID_MARK", mark.isEmpty()
                    ? "no mark and no recognised status"
                    : "mark is not on the profile's grade scale and no recognised status is given");
        }
    }

    private static boolean numericMark(CutoverMappingProfile profile, String mark) {
        if (!profile.numericMarks() || !DECIMAL.matcher(mark).matches()) {
            return false;
        }
        BigDecimal v = new BigDecimal(mark);
        return v.signum() >= 0 && v.compareTo(HUNDRED) <= 0;
    }

    private static void school(CutoverMappingProfile profile, Row row) {
        String code = row.get("school_code");
        if (!code.isEmpty() && !profile.schoolCodes().contains(code)) {
            row.error("ORPHAN_SCHOOL", "school_code is not one of the profile's schools");
        }
    }

    private static void schoolYear(Row row) {
        String year = row.get("school_year");
        if (year.isEmpty()) {
            return;
        }
        var m = SCHOOL_YEAR.matcher(year);
        if (!m.matches() || Integer.parseInt(m.group(2)) != Integer.parseInt(m.group(1)) + 1) {
            row.error("INVALID_SCHOOL_YEAR", "school_year is not in YYYY-YYYY form");
            row.yearValid = false;
        }
    }

    /** Parses and rewrites the field as ISO-8601; never puts the raw text in a message. */
    private static LocalDate date(CutoverMappingProfile profile, Row row, String field) {
        String raw = row.get(field);
        if (raw.isEmpty()) {
            return null;
        }
        for (String pattern : profile.datePatterns()) {
            try {
                LocalDate d = LocalDate.parse(raw,
                        DateTimeFormatter.ofPattern(pattern, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT));
                row.fields.put(field, d.toString());
                return d;
            } catch (DateTimeParseException ignored) {
                // try the next pattern
            }
        }
        row.error("INVALID_DATE", field + " does not match any of the profile's date patterns");
        return null;
    }

    /** Parses and rewrites the field in canonical form; never puts the raw text in a message. */
    private static BigDecimal decimal(Row row, String field) {
        String raw = row.get(field);
        if (raw.isEmpty()) {
            return null;
        }
        if (!DECIMAL.matcher(raw).matches()) {
            row.error("INVALID_DECIMAL", field + " is not a decimal number");
            return null;
        }
        BigDecimal v = new BigDecimal(raw);
        row.fields.put(field, canonical(v));
        return v;
    }

    private static void checkStudents(CutoverMappingProfile profile, List<Row> students) {
        duplicates(students, "sis_id", "DUPLICATE_SIS_ID");
        duplicates(students, "state_student_id", "DUPLICATE_STATE_STUDENT_ID");

        Map<String, List<Row>> fuzzy = new TreeMap<>();
        for (Row r : students) {
            String dob = r.get("birth_date");
            String last = fold(r.get("last_name"));
            String first = fold(r.get("first_name"));
            if (dob.isEmpty() || last.isEmpty() || first.isEmpty() || r.findings.stream()
                    .anyMatch(f -> f.code().equals("INVALID_DATE"))) {
                continue;
            }
            fuzzy.computeIfAbsent(dob + '|' + last + '|' + first.charAt(0), k -> new ArrayList<>()).add(r);
        }
        for (List<Row> group : fuzzy.values()) {
            Set<String> ids = new HashSet<>();
            group.forEach(r -> ids.add(r.get("sis_id")));
            if (group.size() > 1 && ids.size() > 1) {
                for (Row r : group) {
                    r.warn("FUZZY_DUPLICATE_STUDENT", "possible duplicate of the student on " + others(group, r)
                            + ": same birth date, last name and first initial under a different sis_id");
                }
            }
        }
    }

    private static void duplicates(List<Row> rows, String field, String code) {
        Map<String, List<Row>> byValue = new LinkedHashMap<>();
        for (Row r : rows) {
            String v = r.get(field);
            if (!v.isEmpty()) {
                byValue.computeIfAbsent(v, k -> new ArrayList<>()).add(r);
            }
        }
        for (List<Row> group : byValue.values()) {
            if (group.size() > 1) {
                for (Row r : group) {
                    r.error(code, field + " is also used on " + others(group, r));
                }
            }
        }
    }

    private static void checkFte(CutoverMappingProfile profile, List<Row> enrollments) {
        FteRules rules = profile.fteRules();
        Map<String, List<Row>> groups = new TreeMap<>();
        for (Row r : enrollments) {
            // Rows with an unreadable school year are already rejected and stay out of the groups, so the raw
            // year text never reaches a message.
            if (r.open && r.yearValid && r.fte != null && r.type != null && !r.get("sis_id").isEmpty()) {
                groups.computeIfAbsent(r.get("sis_id") + '\u0000' + r.get("school_year"), k -> new ArrayList<>()).add(r);
            }
        }
        for (List<Row> group : groups.values()) {
            String year = group.getFirst().get("school_year");
            BigDecimal total = sum(group, r -> r.fte);
            if (total.compareTo(rules.maxTotalOpen()) > 0) {
                for (Row r : group) {
                    r.error("FTE_TOTAL_EXCEEDED", "open FTE for this student in " + year + " totals "
                            + total.toPlainString() + ", above the " + rules.maxTotalOpen().toPlainString()
                            + " limit (" + lines(group) + ")");
                }
            }
            List<Row> nonpublic = group.stream().filter(r -> r.type == EnrollmentType.NONPUBLIC_SHARED).toList();
            BigDecimal shared = sum(nonpublic, r -> r.fte);
            if (shared.compareTo(rules.maxNonpublicShared()) > 0) {
                for (Row r : nonpublic) {
                    r.error("NONPUBLIC_FTE_EXCEEDED", "open nonpublic shared-time FTE for this student in " + year
                            + " totals " + shared.toPlainString() + ", above the "
                            + rules.maxNonpublicShared().toPlainString() + " limit (" + lines(nonpublic) + ")");
                }
            }
            List<Row> primary = group.stream().filter(r -> r.type == EnrollmentType.PRIMARY).toList();
            if (primary.size() > rules.maxOpenPrimary()) {
                for (Row r : primary) {
                    r.error("MULTIPLE_OPEN_PRIMARY", primary.size() + " open primary enrollments for this student in "
                            + year + ", at most " + rules.maxOpenPrimary() + " allowed (" + lines(primary) + ")");
                }
            }
        }
    }

    private static CutoverPlan reconcile(CutoverMappingProfile profile, Map<CutoverEntity, List<Row>> rows) {
        Map<CutoverEntity, EntityCounts> counts = new EnumMap<>(CutoverEntity.class);
        List<Finding> findings = new ArrayList<>();
        List<CanonicalRecord> accepted = new ArrayList<>();
        BigDecimal fte = BigDecimal.ZERO;
        BigDecimal credits = BigDecimal.ZERO;
        for (CutoverEntity e : CutoverEntity.values()) {
            long ok = 0;
            long bad = 0;
            long warned = 0;
            for (Row r : rows.get(e)) {
                findings.addAll(r.findings);
                if (r.warned()) {
                    warned++;
                }
                if (r.rejected()) {
                    bad++;
                    continue;
                }
                ok++;
                accepted.add(new CanonicalRecord(e, r.line, r.fields));
                if (e == CutoverEntity.ENROLLMENT && r.open && r.fte != null) {
                    fte = fte.add(r.fte);
                }
                if (e == CutoverEntity.TRANSCRIPT && r.earned != null) {
                    credits = credits.add(r.earned);
                }
            }
            counts.put(e, new EntityCounts(ok + bad, ok, bad, warned));
        }

        accepted.sort((a, b) -> a.canonicalLine().compareTo(b.canonicalLine()));
        StringBuilder text = new StringBuilder(CANONICAL_HEADER)
                .append("\tstate=").append(profile.stateCode())
                .append("\tschoolYear=").append(profile.schoolYear())
                .append('\n');
        for (CanonicalRecord r : accepted) {
            text.append(r.canonicalLine()).append('\n');
        }
        String canonicalText = text.toString();

        ReconciliationReport report = new ReconciliationReport(profile.name(), profile.stateCode(),
                profile.schoolYear(), counts, atLeastTwoPlaces(fte), atLeastTwoPlaces(credits),
                sha256(canonicalText), findings);
        return new CutoverPlan(report, accepted, canonicalText);
    }

    /** SHA-256 of the UTF-8 bytes, lower-case hex. */
    public static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    /** Plain decimal without trailing zeros, so {@code 1}, {@code 1.0} and {@code 1.00} agree. */
    static String canonical(BigDecimal v) {
        BigDecimal s = v.stripTrailingZeros();
        if (s.scale() < 0) {
            s = s.setScale(0);
        }
        return s.toPlainString();
    }

    /** Scale-independent total: trailing zeros stripped, then at least two decimal places. */
    private static BigDecimal atLeastTwoPlaces(BigDecimal v) {
        BigDecimal s = new BigDecimal(canonical(v));
        return s.scale() < 2 ? s.setScale(2) : s;
    }

    private static BigDecimal sum(List<Row> rows, Function<Row, BigDecimal> value) {
        BigDecimal total = BigDecimal.ZERO;
        for (Row r : rows) {
            total = total.add(value.apply(r));
        }
        return total;
    }

    /** Trims, applies NFC and collapses runs of whitespace. */
    private static String clean(String raw) {
        String v = Normalizer.normalize(raw, Normalizer.Form.NFC).strip();
        return WHITESPACE.matcher(v).replaceAll(" ");
    }

    /** Accent-, case- and punctuation-insensitive form for fuzzy matching. */
    static String fold(String name) {
        String d = MARKS.matcher(Normalizer.normalize(name, Normalizer.Form.NFD)).replaceAll("");
        return NON_LETTERS.matcher(d.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    private static String others(List<Row> group, Row self) {
        List<Long> l = group.stream().filter(r -> r != self).map(r -> r.line).sorted().toList();
        return (l.size() == 1 ? "line " : "lines ")
                + l.stream().map(String::valueOf).collect(Collectors.joining(", "));
    }

    private static String lines(List<Row> group) {
        return "lines " + group.stream().map(r -> r.line).sorted().map(String::valueOf)
                .collect(Collectors.joining(", "));
    }

    private static void closeAll(CutoverSources sources) {
        for (CutoverEntity e : CutoverEntity.values()) {
            InputStream in = sources.stream(e);
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // nothing useful to do; the data was already read or the run already failed
                }
            }
        }
    }
}
