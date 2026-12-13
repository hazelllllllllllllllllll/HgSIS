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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Streaming RFC 4180 CSV reader with a header row.
 *
 * <p>Handles quoted fields, embedded commas and line breaks, escaped quotes ({@code ""}), CRLF / LF / CR line
 * endings and a leading UTF-8 byte order mark. Header names are normalized (trimmed, lower-cased) so lookups do
 * not depend on column order or case. Each {@link Row} carries the 1-based physical line on which the record
 * starts. Size caps stop a hostile or broken file (for example one unterminated quote) from consuming the heap.
 *
 * <p>Error messages carry the source name and line number only, never cell contents.
 */
public final class CsvReader implements AutoCloseable {

    /** Safety caps. */
    public record Limits(long maxRows, int maxRecordChars, int maxFields) {
        public static final Limits DEFAULT = new Limits(2_000_000, 1_000_000, 512);

        public Limits {
            if (maxRows < 1 || maxRecordChars < 1 || maxFields < 1) {
                throw new IllegalArgumentException("CSV limits must be positive");
            }
        }
    }

    /** One data record. {@code values} is keyed by normalized header name. */
    public record Row(long lineNumber, Map<String, String> values) {
        public Row {
            values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
        }

        /** The trimmed value of {@code column}, or {@code ""} when the column is absent. */
        public String get(String column) {
            String v = values.get(normalizeHeader(column));
            return v == null ? "" : v.trim();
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
    private final List<String> header;
    private long line = 1;
    private long rows;
    private int pushback = -2;

    private CsvReader(Reader reader, String source, Limits limits) {
        this.in = reader instanceof BufferedReader ? reader : new BufferedReader(reader);
        this.source = Objects.requireNonNull(source, "source");
        this.limits = Objects.requireNonNull(limits, "limits");
        this.header = readHeader();
    }

    /** Opens a reader over UTF-8 bytes. Malformed UTF-8 is reported as an error, not silently replaced. */
    public static CsvReader open(InputStream input, String source, Limits limits) {
        var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        return new CsvReader(new InputStreamReader(input, decoder), source, limits);
    }

    public static CsvReader open(InputStream input, String source) {
        return open(input, source, Limits.DEFAULT);
    }

    public static CsvReader open(Reader reader, String source, Limits limits) {
        return new CsvReader(reader, source, limits);
    }

    public static CsvReader open(Reader reader, String source) {
        return new CsvReader(reader, source, Limits.DEFAULT);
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
            if (fields.size() == 1 && fields.getFirst().isEmpty()) {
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
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < raw.size(); i++) {
            String n = normalizeHeader(raw.get(i));
            if (n.isEmpty()) {
                throw new CsvFormatException(source, 1, "header column " + (i + 1) + " is blank");
            }
            if (!seen.add(n)) {
                throw new CsvFormatException(source, 1, "duplicate header column '" + n + "'");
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
        while (true) {
            if (++recordChars > limits.maxRecordChars()) {
                throw new CsvFormatException(source, start,
                        "record exceeds " + limits.maxRecordChars() + " characters (unterminated quote?)");
            }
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
            if (c == ',' ) {
                addField(fields, field, start);
                afterQuote = false;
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
                return fields;
            } else if (afterQuote) {
                throw new CsvFormatException(source, start, "unexpected character after closing quote");
            } else if (c == '"' && field.toString().isBlank()) {
                field.setLength(0);
                quoted = true;
            } else {
                // A quote in the middle of an unquoted field (e.g. 5'10") is kept literally, as most
                // legacy exporters write it.
                field.append((char) c);
            }
            c = read();
        }
    }

    private void addField(List<String> fields, StringBuilder field, long start) {
        if (fields.size() >= limits.maxFields()) {
            throw new CsvFormatException(source, start, "more than " + limits.maxFields() + " fields");
        }
        fields.add(field.toString());
        field.setLength(0);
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
