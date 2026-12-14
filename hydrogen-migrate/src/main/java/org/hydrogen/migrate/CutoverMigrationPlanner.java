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
import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Turns a legacy SIS CSV export into canonical records and a {@link ReconciliationReport}, refusing the cutover
 * when any preflight check fails.
 *
 * <p>Checks, all reported with line numbers and canonical field names only:
 * <ul>
 *   <li>required values present; dates, decimals, school years and enrollment types parse. Decimals are bounded
 *       to six digits before and six after the point, so no value can make arithmetic or messages expensive;</li>
 *   <li>{@code INVALID_ID_LENGTH}: an identifier field ({@code sis_id}, {@code state_student_id},
 *       {@code guardian_id}, {@code enrollment_id}, {@code school_code}, {@code course_code}) is longer than
 *       {@value #MAX_ID_LENGTH} characters, checked before any normalisation;
 *       {@code INVALID_ID_CHARACTER}: it holds a control or format character, or a space character other than
 *       U+0020;</li>
 *   <li>{@code INVALID_CHARACTER}: any other mapped field holds a C0 or C1 control character other than tab;</li>
 *   <li>{@code DUPLICATE_SIS_ID} / {@code DUPLICATE_STATE_STUDENT_ID}: every row sharing the value is rejected,
 *       so the outcome does not depend on row order. Identifiers are compared under a fold (NFKC, then spacing,
 *       format and control characters removed, then case-folded), so {@code S1}, {@code s1}, {@code S1} plus a
 *       no-break or zero-width space, and full-width {@code Ｓ１} are one id. The same fold groups FTE. It is a
 *       comparison key only: accepted records and the digest keep the cleaned source value. Look-alike letters from different scripts (Cyrillic
 *       {@code С} and Latin {@code C}) are not folded; that is a known limitation;</li>
 *   <li>{@code STUDENT_ID_VARIANT}: an enrollment, guardian or transcript {@code sis_id} matches a student only
 *       under that fold. A loader joining on the stored value would miss the student, so the row is rejected;
 *       {@code ORPHAN_STUDENT} when it matches no student at all;</li>
 *   <li>{@code FUZZY_DUPLICATE_STUDENT} (warning): different sis_id but the same birth date, last name and first
 *       initial, compared without accents or case;</li>
 *   <li>per student and school year, over every enrollment row of that year in the export, whatever the
 *       profile's cutover date, and at any single moment (see {@link CutoverMappingProfile} for how handoffs and
 *       same-day enrollments are treated): total FTE at most {@link FteRules#maxTotalOpen()}, nonpublic
 *       shared time at most {@link FteRules#maxNonpublicShared()}, and at most {@link FteRules#maxOpenPrimary()}
 *       primary enrollments;</li>
 *   <li>orphans: enrollments, guardian links and transcript rows naming an unknown student, and enrollments or
 *       students naming a school code the profile does not list;</li>
 *   <li>transcript credits: attempted and earned not negative, earned not above attempted, and a mark on the
 *       profile's grade scale or an explicit status.</li>
 * </ul>
 *
 * <p>Structural problems (malformed CSV, a mapped or checked column missing from the header, input over the
 * per-file or per-run size cap) throw instead of producing a report, because no row from that file can be
 * trusted. The report keeps at most {@link ReconciliationReport#MAX_FINDINGS_PER_CODE} findings per file and code
 * and counts the rest, so a file of millions of bad rows cannot exhaust the heap. The error codes
 * {@code FTE_TOTAL_EXCEEDED}, {@code NONPUBLIC_FTE_EXCEEDED} and {@code MULTIPLE_OPEN_PRIMARY} keep their names;
 * "open" in a code means held at the same moment.
 */
public final class CutoverMigrationPlanner {

    /** First line of the canonical text; bump the version if the encoding ever changes. */
    public static final String CANONICAL_HEADER = "hydrogen-cutover-canonical/1";

    /** Bounded: parse cost and printed totals stay small whatever the input. */
    private static final Pattern DECIMAL = Pattern.compile("[+-]?(\\d{1,6}(\\.\\d{0,6})?|\\.\\d{1,6})");
    private static final Set<String> ID_FIELDS = Set.of(
            "sis_id", "state_student_id", "guardian_id", "enrollment_id", "school_code", "course_code");
    private static final Pattern CONTROL_OR_FORMAT = Pattern.compile("[\\p{Cc}\\p{Cf}]");
    /** C0 and C1 controls except tab, which {@link #clean} turns into a space. */
    private static final Pattern CONTROL_EXCEPT_TAB = Pattern.compile("[\\p{Cc}&&[^\\t]]");
    private static final Pattern NON_ASCII_SPACE = Pattern.compile("[\\p{Z}&&[^ ]]");
    /** Longest identifier accepted, checked on the raw value before any normalisation can expand it. */
    static final int MAX_ID_LENGTH = 64;
    private static final Pattern FOLD_REMOVED = Pattern.compile("[\\p{Z}\\p{Cf}\\p{Cc}]+");
    /** Most line numbers a message lists; the rest are counted. */
    private static final int MAX_LISTED_LINES = 10;
    private static final Pattern SCHOOL_YEAR = Pattern.compile("(\\d{4})-(\\d{4})");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern NON_LETTERS = Pattern.compile("[^\\p{L}]+");
    private static final BigDecimal HUNDRED = new BigDecimal("100");

    private final CsvReader.Limits limits;
    private final long maxRunChars;

    /** Default caps: {@link CsvReader.Limits#DEFAULT} per file, {@link CsvReader.Budget#defaultRunChars()} per plan. */
    public CutoverMigrationPlanner() {
        this(CsvReader.Limits.DEFAULT);
    }

    public CutoverMigrationPlanner(CsvReader.Limits limits) {
        this(limits, CsvReader.Budget.defaultRunChars());
    }

    /** {@code maxRunChars} caps all four files of one {@link #plan} together. */
    public CutoverMigrationPlanner(CsvReader.Limits limits, long maxRunChars) {
        this.limits = Objects.requireNonNull(limits, "limits");
        if (maxRunChars < 1) {
            throw new IllegalArgumentException("maxRunChars must be positive");
        }
        this.maxRunChars = maxRunChars;
    }

    /** The profile with its patterns compiled once per plan instead of once per row. */
    private record Context(CutoverMappingProfile profile, Pattern stateId, List<DateTimeFormatter> dates) {
        static Context of(CutoverMappingProfile profile) {
            Pattern stateId = profile.stateStudentIdPattern().isEmpty()
                    ? null
                    : Pattern.compile(profile.stateStudentIdPattern());
            List<DateTimeFormatter> dates = profile.datePatterns().stream()
                    .map(p -> DateTimeFormatter.ofPattern(p, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT))
                    .toList();
            return new Context(profile, stateId, dates);
        }
    }

    /**
     * Keeps, per file and code, the {@link ReconciliationReport#MAX_FINDINGS_PER_CODE} findings with the lowest
     * line numbers whatever order they are raised in, and counts the rest.
     */
    private static final class Findings {
        private final Map<String, PriorityQueue<Finding>> kept = new LinkedHashMap<>();
        private final Map<String, Long> raised = new LinkedHashMap<>();
        private final Map<String, Finding> sample = new LinkedHashMap<>();

        void add(Finding f) {
            String key = f.entity().name() + '|' + f.code();
            raised.merge(key, 1L, Long::sum);
            sample.putIfAbsent(key, f);
            PriorityQueue<Finding> q = kept.computeIfAbsent(key, k -> new PriorityQueue<>(Comparator.reverseOrder()));
            if (q.size() < ReconciliationReport.MAX_FINDINGS_PER_CODE) {
                q.add(f);
            } else if (f.compareTo(q.peek()) < 0) {
                q.poll();
                q.add(f);
            }
        }

        List<Finding> kept() {
            List<Finding> out = new ArrayList<>();
            kept.values().forEach(out::addAll);
            return out;
        }

        List<Finding.Suppressed> suppressed() {
            List<Finding.Suppressed> out = new ArrayList<>();
            raised.forEach((key, n) -> {
                long extra = n - kept.get(key).size();
                if (extra > 0) {
                    Finding f = sample.get(key);
                    out.add(new Finding.Suppressed(f.severity(), f.code(), f.entity(), extra));
                }
            });
            return out;
        }
    }

    /** One parsed source row with its typed values and how many findings it raised. */
    private static final class Row {
        final CutoverEntity entity;
        final long line;
        final Findings sink;
        final Map<String, String> fields = new LinkedHashMap<>();
        int errors;
        int warnings;
        boolean birthDateInvalid;
        BigDecimal fte;
        BigDecimal attempted;
        BigDecimal earned;
        EnrollmentType type;
        boolean open;
        boolean yearValid = true;
        LocalDate entry;
        LocalDate exit;
        boolean datesValid = true;

        Row(CutoverEntity entity, long line, Findings sink) {
            this.entity = entity;
            this.line = line;
            this.sink = sink;
        }

        String get(String field) {
            return fields.getOrDefault(field, "");
        }

        void error(String code, String message) {
            errors++;
            sink.add(new Finding(Finding.Severity.ERROR, code, entity, line, message));
        }

        void warn(String code, String message) {
            warnings++;
            sink.add(new Finding(Finding.Severity.WARNING, code, entity, line, message));
        }

        boolean rejected() {
            return errors > 0;
        }

        boolean warned() {
            return warnings > 0;
        }
    }

    /** Reads, checks and reconciles one cutover bundle. Every stream in {@code sources} is closed. */
    public CutoverPlan plan(CutoverMappingProfile profile, CutoverSources sources) {
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(sources, "sources");
        Context ctx = Context.of(profile);
        CsvReader.Budget budget = new CsvReader.Budget(maxRunChars);
        Findings sink = new Findings();
        Map<CutoverEntity, List<Row>> rows = new EnumMap<>(CutoverEntity.class);
        try {
            for (CutoverEntity e : CutoverEntity.values()) {
                InputStream in = sources.stream(e);
                rows.put(e, in == null ? List.of() : read(ctx, e, in, budget, sink));
            }
        } finally {
            closeAll(sources);
        }

        checkStudents(rows.get(CutoverEntity.STUDENT));
        // References must match a stored sis_id exactly; a match under the fold alone is a separate error.
        Set<String> exactIds = new HashSet<>();
        Map<String, Row> byKey = new LinkedHashMap<>();
        for (Row s : rows.get(CutoverEntity.STUDENT)) {
            String id = s.get("sis_id");
            if (!id.isEmpty()) {
                exactIds.add(id);
                byKey.putIfAbsent(idKey(id), s);
            }
        }
        for (CutoverEntity e : List.of(CutoverEntity.ENROLLMENT, CutoverEntity.GUARDIAN, CutoverEntity.TRANSCRIPT)) {
            for (Row r : rows.get(e)) {
                String id = r.get("sis_id");
                if (id.isEmpty() || exactIds.contains(id)) {
                    continue;
                }
                Row variant = byKey.get(idKey(id));
                if (variant != null) {
                    r.error("STUDENT_ID_VARIANT", "sis_id matches the student on line " + variant.line
                            + " only when case, width and spacing are ignored");
                } else {
                    r.error("ORPHAN_STUDENT", "sis_id does not match any row in the student file");
                }
            }
        }
        checkFte(profile, rows.get(CutoverEntity.ENROLLMENT));

        return reconcile(profile, rows, sink);
    }

    private List<Row> read(Context ctx, CutoverEntity entity, InputStream in, CsvReader.Budget budget,
            Findings sink) {
        CutoverMappingProfile profile = ctx.profile();
        String source = entity.label() + " file";
        List<Row> out = new ArrayList<>();
        try (CsvReader csv = CsvReader.open(in, source, limits, budget)) {
            List<String> missing = new ArrayList<>();
            for (String field : entity.fields()) {
                String column = profile.column(entity, field);
                // A required field, one the profile maps to a differently named column, or one that feeds a check
                // must be present: silently reading blanks would switch off checks such as duplicate state ids or
                // open FTE. The profile can declare a checked field intentionally absent.
                boolean mustExist = entity.required().contains(field) || !column.equals(field)
                        || (entity.checked().contains(field) && !profile.declaredAbsent(entity, field));
                if (mustExist && !csv.hasColumn(column)) {
                    missing.add("'" + column + "' (" + field + ")");
                }
            }
            if (!missing.isEmpty()) {
                throw new CutoverRefusedException("MISSING_COLUMN",
                        source + " is missing mapped column(s) " + String.join(", ", missing));
            }
            for (CsvReader.Row raw = csv.next(); raw != null; raw = csv.next()) {
                Row row = new Row(entity, raw.lineNumber(), sink);
                for (String field : entity.fields()) {
                    String column = profile.column(entity, field);
                    String unstripped = raw.values().getOrDefault(column, "");
                    String stripped = raw.get(column);
                    boolean id = ID_FIELDS.contains(field);
                    if (id && stripped.length() > MAX_ID_LENGTH) {
                        // Before any normalisation: NFKC can expand one character into eighteen.
                        row.error("INVALID_ID_LENGTH", field + " is longer than " + MAX_ID_LENGTH + " characters");
                        continue;
                    }
                    // Checked on the raw cell, before strip() or clean() can remove or fold anything.
                    if (!id && CONTROL_EXCEPT_TAB.matcher(unstripped).find()) {
                        row.error("INVALID_CHARACTER", field + " contains a control character");
                    }
                    String v = clean(stripped);
                    if (v.length() > stripped.length() && !budget.charge(v.length() - stripped.length())) {
                        // NFC can expand text up to threefold; the growth counts against the run budget.
                        throw new CsvFormatException(source, raw.lineNumber(), "input exceeds the run size cap of "
                                + budget.max() + " characters across all files");
                    }
                    if (id && !v.isEmpty()) {
                        if (CONTROL_OR_FORMAT.matcher(unstripped).find()) {
                            row.error("INVALID_ID_CHARACTER", field + " contains a control or format character");
                        } else if (NON_ASCII_SPACE.matcher(unstripped).find()) {
                            row.error("INVALID_ID_CHARACTER", field + " contains a non-ASCII space character");
                        } else if (idKey(v).isEmpty()) {
                            row.error("INVALID_ID_CHARACTER", field + " contains only spacing characters");
                        }
                    }
                    if (!v.isEmpty()) {
                        row.fields.put(field, v);
                    } else if (entity.required().contains(field)) {
                        row.error("MISSING_VALUE", "required field '" + field + "' is blank");
                    }
                }
                switch (entity) {
                    case STUDENT -> parseStudent(ctx, row);
                    case ENROLLMENT -> parseEnrollment(ctx, row);
                    case GUARDIAN -> { }
                    case TRANSCRIPT -> parseTranscript(profile, row);
                }
                out.add(row);
            }
        }
        return out;
    }

    private static void parseStudent(Context ctx, Row row) {
        CutoverMappingProfile profile = ctx.profile();
        row.birthDateInvalid = !row.get("birth_date").isEmpty() && date(ctx, row, "birth_date") == null;
        String ssid = row.get("state_student_id");
        if (!ssid.isEmpty() && ctx.stateId() != null && !ctx.stateId().matcher(ssid).matches()) {
            row.error("INVALID_STATE_STUDENT_ID", "state_student_id does not match the profile's "
                    + profile.stateCode() + " format");
        }
        school(profile, row);
    }

    private static void parseEnrollment(Context ctx, Row row) {
        CutoverMappingProfile profile = ctx.profile();
        if (row.get("school_year").isEmpty()) {
            row.fields.put("school_year", profile.schoolYear());
        }
        schoolYear(row);
        school(profile, row);
        boolean exitBlank = row.get("exit_date").isEmpty();
        LocalDate entry = date(ctx, row, "entry_date");
        LocalDate exit = date(ctx, row, "exit_date");
        row.entry = entry;
        row.exit = exit;
        row.datesValid = entry != null && (exitBlank || exit != null);
        LocalDate cutover = profile.cutoverDate();
        row.open = exitBlank || (cutover != null && exit != null && !exit.isBefore(cutover));
        if (entry != null && exit != null && exit.isBefore(entry)) {
            row.error("INVALID_DATE_RANGE", "exit_date is before entry_date");
            row.datesValid = false;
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
    private static LocalDate date(Context ctx, Row row, String field) {
        String raw = row.get(field);
        if (raw.isEmpty()) {
            return null;
        }
        for (DateTimeFormatter format : ctx.dates()) {
            try {
                LocalDate d = LocalDate.parse(raw, format);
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
            row.error("INVALID_DECIMAL", field
                    + " is not a decimal number with at most 6 digits before and 6 after the point");
            return null;
        }
        BigDecimal v = new BigDecimal(raw);
        row.fields.put(field, canonical(v));
        return v;
    }

    private static void checkStudents(List<Row> students) {
        duplicates(students, "sis_id", "DUPLICATE_SIS_ID");
        duplicates(students, "state_student_id", "DUPLICATE_STATE_STUDENT_ID");

        Map<String, List<Row>> fuzzy = new TreeMap<>();
        for (Row r : students) {
            String dob = r.get("birth_date");
            String last = fold(r.get("last_name"));
            String first = fold(r.get("first_name"));
            if (dob.isEmpty() || last.isEmpty() || first.isEmpty() || r.birthDateInvalid) {
                continue;
            }
            fuzzy.computeIfAbsent(dob + '|' + last + '|' + first.charAt(0), k -> new ArrayList<>()).add(r);
        }
        for (List<Row> group : fuzzy.values()) {
            Set<String> ids = new HashSet<>();
            group.forEach(r -> ids.add(r.get("sis_id")));
            if (group.size() > 1 && ids.size() > 1) {
                List<Long> sorted = sortedLines(group);
                for (Row r : group) {
                    r.warn("FUZZY_DUPLICATE_STUDENT", "possible duplicate of the student on " + others(sorted, r.line)
                            + ": same birth date, last name and first initial under a different sis_id");
                }
            }
        }
    }

    private static void duplicates(List<Row> rows, String field, String code) {
        Map<String, List<Row>> byValue = new LinkedHashMap<>();
        for (Row r : rows) {
            String v = idKey(r.get(field));
            if (!v.isEmpty()) {
                byValue.computeIfAbsent(v, k -> new ArrayList<>()).add(r);
            }
        }
        for (List<Row> group : byValue.values()) {
            if (group.size() > 1) {
                List<Long> sorted = sortedLines(group);
                for (Row r : group) {
                    r.error(code, field + " is also used on " + others(sorted, r.line));
                }
            }
        }
    }

    private static void checkFte(CutoverMappingProfile profile, List<Row> enrollments) {
        FteRules rules = profile.fteRules();
        // Every row of each school year takes part, whatever the cutover date: the cutover date only decides which
        // enrollments are imported as open, not which rows are checked for overlap.
        Map<String, List<Row>> groups = new TreeMap<>();
        for (Row r : enrollments) {
            // Rows with an unreadable school year or unreadable dates are already rejected and stay out of the
            // groups, so the raw text never reaches a message.
            String key = idKey(r.get("sis_id"));
            if (r.datesValid && r.yearValid && r.fte != null && r.type != null && !key.isEmpty()) {
                groups.computeIfAbsent(key + '\u0000' + r.get("school_year"), k -> new ArrayList<>()).add(r);
            }
        }
        for (List<Row> group : groups.values()) {
            String year = group.getFirst().get("school_year");
            // Each message is built once per group and shared by its rows, so a huge group stays linear.
            Peak total = peak(group, r -> r.fte, rules.maxTotalOpen());
            flag(total, "FTE_TOTAL_EXCEEDED", "concurrent FTE for this student in " + year + " totals "
                    + total.value().toPlainString() + ", above the " + rules.maxTotalOpen().toPlainString()
                    + " limit");
            List<Row> nonpublic = group.stream().filter(r -> r.type == EnrollmentType.NONPUBLIC_SHARED).toList();
            Peak shared = peak(nonpublic, r -> r.fte, rules.maxNonpublicShared());
            flag(shared, "NONPUBLIC_FTE_EXCEEDED", "concurrent nonpublic shared-time FTE for this student in " + year
                    + " totals " + shared.value().toPlainString() + ", above the "
                    + rules.maxNonpublicShared().toPlainString() + " limit");
            List<Row> primary = group.stream().filter(r -> r.type == EnrollmentType.PRIMARY).toList();
            Peak primaries = peak(primary, r -> BigDecimal.ONE, BigDecimal.valueOf(rules.maxOpenPrimary()));
            flag(primaries, "MULTIPLE_OPEN_PRIMARY", primaries.value().toPlainString()
                    + " concurrent primary enrollments for this student in " + year + ", at most "
                    + rules.maxOpenPrimary() + " allowed");
        }
    }

    private static void flag(Peak peak, String code, String message) {
        if (peak.flagged().isEmpty()) {
            return;
        }
        String full = message + " (lines " + listLines(sortedLines(peak.flagged())) + ")";
        for (Row r : peak.flagged()) {
            r.error(code, full);
        }
    }

    /** The highest total of {@code weight} and the rows that make up any total above the limit. */
    private record Peak(BigDecimal value, List<Row> flagged) {
    }

    /**
     * The most {@code rows} hold at any single moment, and the rows that take part in a total above
     * {@code limit}.
     *
     * <p>Time is continuous and measured in epoch days. An enrollment with entry before exit occupies the open
     * interval (entry, exit), or (entry, infinity) with a blank exit; a same-day enrollment (entry equal to exit)
     * occupies the single moment at its date. So:
     * <ul>
     *   <li>an exit date equal to another enrollment's entry date is a handoff, not an overlap, including when
     *       either one is a same-day enrollment (a chain exiting 12/01, same-day 12/01, entering 12/01 passes);</li>
     *   <li>ranges overlap when they share any time beyond the handoff day (exit 12/02 against entry 12/01);</li>
     *   <li>two enrollments with identical ranges always overlap, including two identical same-day ones;</li>
     *   <li>a same-day enrollment strictly inside another's range overlaps it.</li>
     * </ul>
     * A sweep over the dates keeps this O(n log n), so one huge group cannot make it quadratic.
     */
    private static Peak peak(List<Row> rows, Function<Row, BigDecimal> weight, BigDecimal limit) {
        if (rows.isEmpty()) {
            return new Peak(BigDecimal.ZERO, List.of());
        }
        TreeMap<Long, BigDecimal> starts = new TreeMap<>();
        TreeMap<Long, BigDecimal> ends = new TreeMap<>();
        TreeMap<Long, BigDecimal> points = new TreeMap<>();
        TreeSet<Long> dates = new TreeSet<>();
        for (Row r : rows) {
            BigDecimal w = weight.apply(r);
            long entry = r.entry.toEpochDay();
            dates.add(entry);
            if (isSameDay(r)) {
                points.merge(entry, w, BigDecimal::add);
            } else {
                starts.merge(entry, w, BigDecimal::add);
                if (r.exit != null) {
                    long exit = r.exit.toEpochDay();
                    ends.merge(exit, w, BigDecimal::add);
                    dates.add(exit);
                }
            }
        }
        // At each date d: first the total at the moment d (ranges strictly around d plus same-day enrollments on
        // d), then the total over the period from d to the next date (ranges that started by d and end after it).
        TreeSet<Long> overMoments = new TreeSet<>();
        TreeSet<Long> overPeriods = new TreeSet<>();
        BigDecimal running = BigDecimal.ZERO;
        BigDecimal max = BigDecimal.ZERO;
        for (long d : dates) {
            running = running.subtract(ends.getOrDefault(d, BigDecimal.ZERO));
            BigDecimal moment = running.add(points.getOrDefault(d, BigDecimal.ZERO));
            if (moment.compareTo(max) > 0) {
                max = moment;
            }
            if (moment.compareTo(limit) > 0) {
                overMoments.add(d);
            }
            running = running.add(starts.getOrDefault(d, BigDecimal.ZERO));
            if (running.compareTo(max) > 0) {
                max = running;
            }
            if (running.compareTo(limit) > 0) {
                overPeriods.add(d);
            }
        }
        if (overMoments.isEmpty() && overPeriods.isEmpty()) {
            return new Peak(max, List.of());
        }
        List<Row> flagged = new ArrayList<>();
        for (Row r : rows) {
            long entry = r.entry.toEpochDay();
            boolean over;
            if (isSameDay(r)) {
                over = overMoments.contains(entry);
            } else {
                long exit = r.exit == null ? Long.MAX_VALUE : r.exit.toEpochDay();
                Long moment = overMoments.higher(entry);
                Long period = overPeriods.ceiling(entry);
                over = (moment != null && moment < exit) || (period != null && period < exit);
            }
            if (over) {
                flagged.add(r);
            }
        }
        return new Peak(max, flagged);
    }

    private static boolean isSameDay(Row r) {
        return r.exit != null && r.exit.equals(r.entry);
    }

    private static CutoverPlan reconcile(CutoverMappingProfile profile, Map<CutoverEntity, List<Row>> rows,
            Findings sink) {
        Map<CutoverEntity, EntityCounts> counts = new EnumMap<>(CutoverEntity.class);
        List<CanonicalRecord> accepted = new ArrayList<>();
        BigDecimal fte = BigDecimal.ZERO;
        BigDecimal credits = BigDecimal.ZERO;
        for (CutoverEntity e : CutoverEntity.values()) {
            long ok = 0;
            long bad = 0;
            long warned = 0;
            for (Row r : rows.get(e)) {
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

        // Each canonical line is built once, not once per comparison.
        record Keyed(String line, CanonicalRecord record) {
        }
        List<Keyed> keyed = new ArrayList<>(accepted.size());
        accepted.forEach(r -> keyed.add(new Keyed(r.canonicalLine(), r)));
        keyed.sort(Comparator.comparing(Keyed::line));
        MessageDigest digest = newSha256();
        String headerLine = CANONICAL_HEADER
                + "\tstate=" + profile.stateCode()
                + "\tschoolYear=" + profile.schoolYear()
                + '\n';
        digest.update(headerLine.getBytes(StandardCharsets.UTF_8));
        StringBuilder text = new StringBuilder(headerLine);
        List<CanonicalRecord> sorted = new ArrayList<>(keyed.size());
        for (Keyed k : keyed) {
            text.append(k.line()).append('\n');
            digest.update(k.line().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '\n');
            sorted.add(k.record());
        }
        String canonicalText = text.toString();

        ReconciliationReport report = new ReconciliationReport(profile.name(), profile.stateCode(),
                profile.schoolYear(), counts, atLeastTwoPlaces(fte), atLeastTwoPlaces(credits),
                HexFormat.of().formatHex(digest.digest()), sink.kept(), sink.suppressed());
        return new CutoverPlan(report, sorted, canonicalText);
    }

    /** SHA-256 of the UTF-8 bytes, lower-case hex, hashed incrementally in bounded chunks. */
    public static String sha256(String text) {
        MessageDigest md = newSha256();
        int chunkChars = 16_384;
        int len = text.length();
        for (int start = 0; start < len; ) {
            int end = Math.min(len, start + chunkChars);
            // Avoid splitting a surrogate pair across chunk boundaries.
            if (end < len && Character.isHighSurrogate(text.charAt(end - 1))) {
                end--;
            }
            md.update(text.substring(start, end).getBytes(StandardCharsets.UTF_8));
            start = end;
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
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

    /** Trims, applies NFC and collapses runs of whitespace. */
    private static String clean(String raw) {
        String v = Normalizer.normalize(raw, Normalizer.Form.NFC).strip();
        return WHITESPACE.matcher(v).replaceAll(" ");
    }

    /**
     * Comparison key for identifiers: NFKC (full-width and compatibility forms fold to plain ones), then every
     * spacing, format and control character removed, then case-folded. Never written into a record.
     */
    static String idKey(String id) {
        String k = FOLD_REMOVED.matcher(Normalizer.normalize(id, Normalizer.Form.NFKC)).replaceAll("");
        return k.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    }

    /** Accent-, case- and punctuation-insensitive form for fuzzy matching. */
    static String fold(String name) {
        String d = MARKS.matcher(Normalizer.normalize(name, Normalizer.Form.NFD)).replaceAll("");
        return NON_LETTERS.matcher(d.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    private static List<Long> sortedLines(List<Row> group) {
        return group.stream().map(r -> r.line).sorted().toList();
    }

    /**
     * The other lines of a group, given its lines sorted once. Reads at most {@value #MAX_LISTED_LINES} + 1
     * entries, so building every row's message stays linear in the group size.
     */
    private static String others(List<Long> sorted, long self) {
        List<Long> shown = new ArrayList<>(MAX_LISTED_LINES);
        for (int i = 0; i < sorted.size() && shown.size() < MAX_LISTED_LINES; i++) {
            if (sorted.get(i) != self) {
                shown.add(sorted.get(i));
            }
        }
        int total = sorted.size() - 1;
        return (total == 1 ? "line " : "lines ") + format(shown, total);
    }

    /** At most {@value #MAX_LISTED_LINES} line numbers, so a huge group cannot make every message huge. */
    private static String listLines(List<Long> sorted) {
        return format(sorted.subList(0, Math.min(sorted.size(), MAX_LISTED_LINES)), sorted.size());
    }

    private static String format(List<Long> shown, int total) {
        String text = shown.stream().map(String::valueOf).collect(Collectors.joining(", "));
        return total > shown.size() ? text + " and " + (total - shown.size()) + " more" : text;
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
