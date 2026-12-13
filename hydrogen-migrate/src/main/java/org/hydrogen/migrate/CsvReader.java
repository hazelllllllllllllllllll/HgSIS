package org.hydrogen.migrate;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Streaming RFC 4180 CSV reader with a header row.
 *
 * <p>Handles quoted fields, embedded commas and line breaks, escaped quotes ({@code ""}), CRLF / LF / CR line
 * endings and a leading UTF-8 byte order mark. Header names are normalized (trimmed, lower-cased) so lookups do
 * not depend on column order or case. Each {@link Row} carries the 1-based physical line on which the record
 * starts. Size caps stop a hostile or broken file (for example one unterminated quote) from consuming the heap:
 * a row cap, a per-record character cap, a per-file total cap ({@link Limits#maxTotalChars()}) and an optional
 * {@link Budget} shared by every file of one run. The total caps charge each character read plus
 * {@value #CELL_OVERHEAD_CHARS} per cell, so a file of millions of empty cells is bounded too. Held in memory, a
 * budget unit costs roughly two bytes of heap, and up to three once the planner has built its canonical text,
 * which is why the default run cap is a quarter of the maximum heap.
 *
 * <p>Error messages carry the source name and line number only, never cell contents.
 */
public final class CsvReader implements AutoCloseable {

    /** Characters charged per cell on top of its length, for the map entry and string that hold it. */
    public static final int CELL_OVERHEAD_CHARS = 32;

    /**
     * Safety caps for one file.
     *
     * @param maxRows        data rows per file (default 2,000,000)
     * @param maxRecordChars characters in one record (default 1,000,000)
     * @param maxFields      fields in one record (default 512)
     * @param maxTotalChars  characters per file, plus {@value CsvReader#CELL_OVERHEAD_CHARS} per cell (default
     *                       {@value #DEFAULT_MAX_TOTAL_CHARS}: about half a million ten-column enrollment rows,
     *                       a large district's OneRoster export, and roughly 0.5 to 0.75 GB of heap)
     */
    public record Limits(long maxRows, int maxRecordChars, int maxFields, long maxTotalChars) {
        public static final long DEFAULT_MAX_TOTAL_CHARS = 256L * 1024 * 1024;
        public static final Limits DEFAULT = new Limits(2_000_000, 1_000_000, 512, DEFAULT_MAX_TOTAL_CHARS);

        public Limits {
            if (maxRows < 1 || maxRecordChars < 1 || maxFields < 1 || maxTotalChars < 1) {
                throw new IllegalArgumentException("CSV limits must be positive");
            }
        }

        /** Caps with the default per-file total. */
        public Limits(long maxRows, int maxRecordChars, int maxFields) {
            this(maxRows, maxRecordChars, maxFields, DEFAULT_MAX_TOTAL_CHARS);
        }
    }

    /**
     * A character budget shared by every file of one run (one OneRoster fetch, one cutover plan), charged the same
     * way as {@link Limits#maxTotalChars()}. Not thread-safe; a run reads its files one after another.
     */
    public static final class Budget {
        /** Upper bound of the default per-run cap: {@value}, about 1 to 1.5 GB of heap. */
        public static final long DEFAULT_MAX_RUN_CHARS = 512L * 1024 * 1024;
        /** Lower bound of the default per-run cap, so a tiny heap still reads small files: {@value}. */
        public static final long MIN_RUN_CHARS = 16L * 1024 * 1024;

        private final long max;
        private long used;

        public Budget(long max) {
            if (max < 1) {
                throw new IllegalArgumentException("budget must be positive");
            }
            this.max = max;
        }

        /** A budget with {@link #defaultRunChars()}. */
        public static Budget defaultRun() {
            return new Budget(defaultRunChars());
        }

        /**
         * The default per-run cap for this JVM: a quarter of {@link Runtime#maxMemory()}, at most
         * {@link #DEFAULT_MAX_RUN_CHARS} and at least {@link #MIN_RUN_CHARS}. With three bytes of heap per unit at
         * worst, a run refused at the cap has used about three quarters of the heap, not all of it.
         */
        public static long defaultRunChars() {
            return defaultRunChars(Runtime.getRuntime().maxMemory());
        }

        static long defaultRunChars(long maxHeapBytes) {
            return Math.max(MIN_RUN_CHARS, Math.min(DEFAULT_MAX_RUN_CHARS, maxHeapBytes / 4));
        }

        static Budget unbounded() {
            return new Budget(Long.MAX_VALUE);
        }

        public long max() {
            return max;
        }

        public long used() {
            return used;
        }

        /** Adds {@code n}; false once the cap is passed. */
        boolean charge(long n) {
            used += n;
            return used <= max;
        }
    }

    /** One data record. {@code values} is keyed by normalized header name. */
    public record Row(long lineNumber, Map<String, String> values) {
        public Row {
            values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
        }

        /**
         * The value of {@code column} with leading and trailing Unicode whitespace removed ({@link String#strip()},
         * as for header names), or {@code ""} when the column is absent. Control characters are kept, so callers
         * can refuse them rather than have them silently trimmed.
         */
        public String get(String column) {
            String v = values.get(normalizeHeader(column));
            return v == null ? "" : v.strip();
        }

        public boolean has(String column) {
            return values.containsKey(normalizeHeader(column));
        }

        /** Column names only; cell values are student data and stay out of logs. */
        @Override
        public String toString() {
            return "Row[line " + lineNumber + " columns=" + values.keySet() + "]";
        }
    }

    private static final int EOF = -1;

    private final Reader in;
    private final String source;
    private final Limits limits;
    private final Budget budget;
    private final List<String> header;
    private long line = 1;
    private long rows;
    private long fileChars;
    private int pushback = -2;
    /** Set by {@link #readRecord()}: the record was an empty physical line (no characters, no quotes). */
    private boolean blankLine;

    private CsvReader(Reader reader, String source, Limits limits, Budget budget) {
        this.in = reader instanceof BufferedReader ? reader : new BufferedReader(reader);
        this.source = Objects.requireNonNull(source, "source");
        this.limits = Objects.requireNonNull(limits, "limits");
        this.budget = Objects.requireNonNull(budget, "budget");
        this.header = readHeader();
    }

    /**
     * Opens a reader over UTF-8 bytes, charging {@code budget} as it reads. Malformed UTF-8 is reported as an
     * error, not silently replaced.
     */
    public static CsvReader open(InputStream input, String source, Limits limits, Budget budget) {
        var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        return new CsvReader(new InputStreamReader(input, decoder), source, limits, budget);
    }

    public static CsvReader open(InputStream input, String source, Limits limits) {
        return open(input, source, limits, Budget.unbounded());
    }

    public static CsvReader open(InputStream input, String source) {
        return open(input, source, Limits.DEFAULT);
    }

    public static CsvReader open(Reader reader, String source, Limits limits, Budget budget) {
        return new CsvReader(reader, source, limits, budget);
    }

    public static CsvReader open(Reader reader, String source, Limits limits) {
        return open(reader, source, limits, Budget.unbounded());
    }

    public static CsvReader open(Reader reader, String source) {
        return open(reader, source, Limits.DEFAULT);
    }

    /** Lower-cases and trims a header name, dropping a stray byte order mark. */
    public static String normalizeHeader(String name) {
        String n = name.strip();
        if (!n.isEmpty() && n.charAt(0) == '﻿') {
            n = n.substring(1).strip();
        }
        return n.toLowerCase(Locale.ROOT);
    }

    /** Normalized header names in file order. */
    public List<String> header() {
        return header;
    }

    public boolean hasColumn(String column) {
        return header.contains(normalizeHeader(column));
    }

    /** The next data record, or {@code null} at end of input. Blank lines are skipped. */
    public Row next() {
        while (true) {
            long start = line;
            List<String> fields = readRecord();
            if (fields == null) {
                return null;
            }
            if (blankLine) {
                continue;
            }
            if (fields.size() != header.size()) {
                throw new CsvFormatException(source, start,
                        "expected " + header.size() + " fields but found " + fields.size());
            }
            if (++rows > limits.maxRows()) {
                throw new CsvFormatException(source, start, "row limit of " + limits.maxRows() + " exceeded");
            }
            Map<String, String> values = new LinkedHashMap<>();
            for (int i = 0; i < header.size(); i++) {
                values.put(header.get(i), fields.get(i));
            }
            return new Row(start, values);
        }
    }

    /** Reads every remaining record. */
    public List<Row> readAll() {
        List<Row> out = new ArrayList<>();
        for (Row r = next(); r != null; r = next()) {
            out.add(r);
        }
        return out;
    }

    @Override
    public void close() {
        try {
            in.close();
        } catch (IOException e) {
            throw new UncheckedIOException(source + ": could not close input", e);
        }
    }

    private List<String> readHeader() {
        int first = read();
        if (first != '﻿' && first != EOF) {
            pushback = first;
        }
        List<String> raw = readRecord();
        if (raw == null) {
            throw new CsvFormatException(source, 1, "file is empty; a header row is required");
        }
        List<String> names = new ArrayList<>(raw.size());
        Map<String, Integer> seen = new HashMap<>();
        for (int i = 0; i < raw.size(); i++) {
            String n = normalizeHeader(raw.get(i));
            if (n.isEmpty()) {
                throw new CsvFormatException(source, 1, "header column " + (i + 1) + " is blank");
            }
            // Positions only: a headerless export makes the first data row the header, so its text is student data.
            Integer earlier = seen.putIfAbsent(n, i + 1);
            if (earlier != null) {
                throw new CsvFormatException(source, 1,
                        "duplicate header: header column " + (i + 1) + " duplicates column " + earlier);
            }
            names.add(n);
        }
        return List.copyOf(names);
    }

    private List<String> readRecord() {
        int c = read();
        if (c == EOF) {
            return null;
        }
        long start = line;
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        int recordChars = 0;
        boolean quoted = false;
        boolean afterQuote = false;
        boolean sawQuote = false;
        // Whether the current unquoted field holds anything but whitespace. Tracked as a flag: testing the
        // builder's contents on every quote made a run of literal quotes quadratic.
        boolean fieldHasContent = false;
        while (true) {
            if (++recordChars > limits.maxRecordChars()) {
                throw new CsvFormatException(source, start,
                        "record exceeds " + limits.maxRecordChars() + " characters (unterminated quote?)");
            }
            charge(1, start);
            if (quoted) {
                if (c == EOF) {
                    throw new CsvFormatException(source, start, "unterminated quoted field");
                }
                if (c == '"') {
                    int n = read();
                    if (n == '"') {
                        field.append('"');
                    } else {
                        quoted = false;
                        afterQuote = true;
                        c = n;
                        continue;
                    }
                } else {
                    if (c == '\r') {
                        int n = read();
                        if (n != '\n') {
                            pushback = n;
                        }
                        field.append('\n');
                        line++;
                    } else {
                        if (c == '\n') {
                            line++;
                        }
                        field.append((char) c);
                    }
                }
                c = read();
                continue;
            }
            if (c == ',') {
                addField(fields, field, start);
                afterQuote = false;
                fieldHasContent = false;
            } else if (c == '\r' || c == '\n' || c == EOF) {
                if (c == '\r') {
                    int n = read();
                    if (n != '\n') {
                        pushback = n;
                    }
                }
                if (c != EOF) {
                    line++;
                }
                addField(fields, field, start);
                blankLine = !sawQuote && fields.size() == 1 && fields.getFirst().isEmpty();
                return fields;
            } else if (afterQuote) {
                throw new CsvFormatException(source, start, "unexpected character after closing quote");
            } else if (c == '"' && !fieldHasContent) {
                field.setLength(0);
                quoted = true;
                sawQuote = true;
            } else {
                // A quote in the middle of an unquoted field (e.g. 5'10") is kept literally, as most
                // legacy exporters write it.
                field.append((char) c);
                if (!Character.isWhitespace(c)) {
                    fieldHasContent = true;
                }
            }
            c = read();
        }
    }

    private void addField(List<String> fields, StringBuilder field, long start) {
        if (fields.size() >= limits.maxFields()) {
            throw new CsvFormatException(source, start, "more than " + limits.maxFields() + " fields");
        }
        charge(CELL_OVERHEAD_CHARS, start);
        fields.add(field.toString());
        field.setLength(0);
    }

    private void charge(long n, long start) {
        fileChars += n;
        if (fileChars > limits.maxTotalChars()) {
            throw new CsvFormatException(source, start,
                    "file exceeds the per-file size cap of " + limits.maxTotalChars() + " characters");
        }
        if (!budget.charge(n)) {
            throw new CsvFormatException(source, start,
                    "input exceeds the run size cap of " + budget.max() + " characters across all files");
        }
    }

    private int read() {
        if (pushback != -2) {
            int c = pushback;
            pushback = -2;
            return c;
        }
        try {
            return in.read();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new CsvFormatException(source, line, "invalid UTF-8 byte sequence");
        } catch (IOException e) {
            throw new UncheckedIOException(source + " line " + line + ": read failed", e);
        }
    }
}
