package org.hydrogen.domain.onboarding;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * Pure-JVM parsing utilities for legacy SIS onboarding imports:
 * <ul>
 *   <li>RFC-4180 CSV parser (UTF-8 / BOM, quoted fields, escaped quotes, embedded newlines, CRLF/LF/CR);</li>
 *   <li>Bounded Zip extractor with zip-bomb and path-traversal rejection;</li>
 *   <li>XXE-hardened XML DOM parser for Michigan CEPI MSDS student roster XML documents.</li>
 * </ul>
 */
public final class LegacyCsvParser {

    /** Maximum raw upload size for Zip and XML payloads (25 MiB). */
    public static final int MAX_ZIP_UPLOAD_BYTES = 25 * 1024 * 1024;
    /** Maximum number of entries allowed inside a single Zip archive. */
    public static final int MAX_ZIP_ENTRIES = 100;
    /** Maximum cumulative uncompressed byte size across all entries of a Zip archive (64 MiB). */
    public static final long MAX_ZIP_UNCOMPRESSED_BYTES = 64L * 1024 * 1024;
    /** Maximum raw CSV payload size (25 MiB). */
    public static final int MAX_CSV_BYTES = 25 * 1024 * 1024;
    /** Maximum rows accepted in a single CSV file. */
    public static final int MAX_CSV_ROWS = 50_000;
    /** Maximum columns accepted in a single CSV record. */
    public static final int MAX_CSV_COLUMNS = 256;
    /** Maximum characters accepted in a single CSV record. */
    public static final int MAX_CSV_RECORD_CHARS = 256 * 1024;

    private static final Pattern DRIVE_PREFIX = Pattern.compile("^[A-Za-z]:");

    private LegacyCsvParser() {}

    /** A parsed CSV table retaining original header order and 1-based physical line numbers. */
    public record ParsedCsv(List<String> headers, List<CsvRow> rows) {
        public ParsedCsv {
            headers = headers == null ? List.of() : List.copyOf(headers);
            rows = rows == null ? List.of() : List.copyOf(rows);
        }

        public List<List<String>> sampleRows(int maxSamples) {
            int limit = Math.min(Math.max(0, maxSamples), rows.size());
            List<List<String>> out = new ArrayList<>(limit);
            for (int i = 0; i < limit; i++) {
                out.add(rows.get(i).cells());
            }
            return List.copyOf(out);
        }

        public List<List<String>> allCellRows() {
            List<List<String>> out = new ArrayList<>(rows.size());
            for (CsvRow r : rows) {
                out.add(r.cells());
            }
            return List.copyOf(out);
        }

        public List<Map<String, String>> toHeaderMaps() {
            List<String> normalized = headers.stream()
                    .map(LegacyCsvParser::normalizeHeaderKey)
                    .toList();
            List<Map<String, String>> out = new ArrayList<>(rows.size());
            for (CsvRow row : rows) {
                Map<String, String> map = new LinkedHashMap<>();
                List<String> cells = row.cells();
                for (int i = 0; i < normalized.size(); i++) {
                    String val = i < cells.size() ? cells.get(i) : "";
                    map.put(normalized.get(i), val);
                }
                out.add(Collections.unmodifiableMap(map));
            }
            return List.copyOf(out);
        }
    }

    /** A single CSV data row with its 1-based physical line number (header is line 1). */
    public record CsvRow(int lineNumber, List<String> cells) {
        public CsvRow {
            cells = cells == null ? List.of() : List.copyOf(cells);
        }
    }

    // ---- RFC-4180 CSV Parsing --------------------------------------------------------------------------

    /** Parses UTF-8 (with optional BOM) RFC-4180 CSV bytes into headers and rows. */
    public static ParsedCsv parseCsv(byte[] bytes, String sourceName) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("Uploaded CSV file is empty.");
        }
        if (bytes.length > MAX_CSV_BYTES) {
            throw new IllegalArgumentException(
                    "CSV upload exceeds the maximum size of " + (MAX_CSV_BYTES / (1024 * 1024)) + " MB.");
        }
        String label = (sourceName == null || sourceName.isBlank()) ? "upload.csv" : sourceName.trim();
        try (PushbackReader reader = new PushbackReader(
                new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8), 2)) {
            int first = reader.read();
            if (first == -1) {
                throw new IllegalArgumentException(label + " is empty.");
            }
            if (first != '\uFEFF') {
                reader.unread(first);
            }

            LineCounter lineCounter = new LineCounter();
            List<String> rawHeaders = readRecord(reader, lineCounter, label);
            if (rawHeaders == null || rawHeaders.isEmpty()) {
                throw new IllegalArgumentException(label + " is missing a header row.");
            }
            List<String> headers = sanitizeHeaders(rawHeaders);

            List<CsvRow> rows = new ArrayList<>();
            while (true) {
                int startLine = lineCounter.line;
                List<String> record = readRecord(reader, lineCounter, label);
                if (record == null) {
                    break;
                }
                if (isAllBlank(record)) {
                    continue;
                }
                if (rows.size() >= MAX_CSV_ROWS) {
                    throw new IllegalArgumentException(
                            label + " exceeds the maximum limit of " + MAX_CSV_ROWS + " data rows.");
                }
                List<String> normalizedCells = new ArrayList<>(headers.size());
                for (int i = 0; i < headers.size(); i++) {
                    String cell = i < record.size() ? record.get(i).trim() : "";
                    normalizedCells.add(cell);
                }
                rows.add(new CsvRow(startLine, normalizedCells));
            }
            return new ParsedCsv(headers, rows);
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not read CSV file " + label + ": " + e.getMessage(), e);
        }
    }

    private static List<String> sanitizeHeaders(List<String> rawHeaders) {
        List<String> out = new ArrayList<>(rawHeaders.size());
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < rawHeaders.size(); i++) {
            String h = rawHeaders.get(i) == null ? "" : rawHeaders.get(i).trim();
            if (!h.isEmpty() && h.charAt(0) == '\uFEFF') {
                h = h.substring(1).trim();
            }
            if (h.isEmpty()) {
                h = "Column " + (i + 1);
            }
            String key = h.toLowerCase(Locale.ROOT);
            int seen = counts.merge(key, 1, Integer::sum);
            if (seen > 1) {
                h = h + " (" + seen + ")";
            }
            out.add(h);
        }
        return out;
    }

    private static List<String> readRecord(PushbackReader reader, LineCounter counter, String label)
            throws IOException {
        int c = reader.read();
        if (c == -1) {
            return null;
        }
        int startLine = counter.line;
        List<String> fields = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        boolean afterClosingQuote = false;
        boolean hasNonWhitespace = false;
        int recordChars = 0;

        while (true) {
            if (++recordChars > MAX_CSV_RECORD_CHARS) {
                throw new IllegalArgumentException(
                        label + " line " + startLine + " exceeds the maximum record size (check for an unterminated quote).");
            }
            if (inQuotes) {
                if (c == -1) {
                    throw new IllegalArgumentException(
                            label + " line " + startLine + " contains an unterminated quoted field.");
                }
                if (c == '"') {
                    int next = reader.read();
                    if (next == '"') {
                        current.append('"');
                    } else {
                        inQuotes = false;
                        afterClosingQuote = true;
                        c = next;
                        continue;
                    }
                } else if (c == '\r') {
                    int next = reader.read();
                    if (next != '\n' && next != -1) {
                        reader.unread(next);
                    }
                    current.append('\n');
                    counter.line++;
                } else {
                    if (c == '\n') {
                        counter.line++;
                    }
                    current.append((char) c);
                }
                c = reader.read();
                continue;
            }

            if (c == ',') {
                appendField(fields, current, label, startLine);
                afterClosingQuote = false;
                hasNonWhitespace = false;
            } else if (c == '\r' || c == '\n' || c == -1) {
                if (c == '\r') {
                    int next = reader.read();
                    if (next != '\n' && next != -1) {
                        reader.unread(next);
                    }
                }
                if (c != -1) {
                    counter.line++;
                }
                appendField(fields, current, label, startLine);
                return fields;
            } else if (afterClosingQuote) {
                if (!Character.isWhitespace(c)) {
                    throw new IllegalArgumentException(
                            label + " line " + startLine + " has unexpected characters after a closing quote.");
                }
            } else if (c == '"' && !hasNonWhitespace) {
                current.setLength(0);
                inQuotes = true;
            } else {
                current.append((char) c);
                if (!Character.isWhitespace(c)) {
                    hasNonWhitespace = true;
                }
            }
            c = reader.read();
        }
    }

    private static void appendField(List<String> fields, StringBuilder current, String label, int startLine) {
        if (fields.size() >= MAX_CSV_COLUMNS) {
            throw new IllegalArgumentException(
                    label + " line " + startLine + " exceeds the maximum of " + MAX_CSV_COLUMNS + " columns.");
        }
        fields.add(current.toString());
        current.setLength(0);
    }

    private static boolean isAllBlank(List<String> cells) {
        for (String cell : cells) {
            if (cell != null && !cell.isBlank()) {
                return false;
            }
        }
        return true;
    }

    public static String normalizeHeaderKey(String header) {
        if (header == null) {
            return "";
        }
        String trimmed = header.trim();
        if (!trimmed.isEmpty() && trimmed.charAt(0) == '\uFEFF') {
            trimmed = trimmed.substring(1).trim();
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    /** Formats a single cell according to RFC-4180 CSV quoting rules. */
    public static String escapeCsvCell(String value) {
        if (value == null) {
            return "";
        }
        boolean needsQuotes = false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == ',' || ch == '"' || ch == '\n' || ch == '\r') {
                needsQuotes = true;
                break;
            }
        }
        if (!needsQuotes) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    /** Formats a row of cells as an RFC-4180 CSV line (without trailing newline). */
    public static String formatCsvRow(List<String> cells) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(escapeCsvCell(cells.get(i)));
        }
        return sb.toString();
    }

    /** Neutralizes spreadsheet formula prefixes on exported untrusted text cells. */
    public static String safeExportCell(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        char first = value.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            return "'" + value;
        }
        return value;
    }

    private static final class LineCounter {
        int line = 1;
    }

    // ---- Safe Bounded Zip Extraction -------------------------------------------------------------------

    /**
     * Safely extracts files from a Zip upload with strict zip-bomb and path-traversal protection:
     * <ul>
     *   <li>Rejects archives larger than {@value #MAX_ZIP_UPLOAD_BYTES} bytes (25 MB);</li>
     *   <li>Rejects archives with more than {@value #MAX_ZIP_ENTRIES} entries (100);</li>
     *   <li>Rejects archives whose actual uncompressed payload exceeds {@value #MAX_ZIP_UNCOMPRESSED_BYTES} bytes (64 MB);</li>
     *   <li>Rejects any entry containing {@code ..}, leading separators, drive prefixes, or NUL bytes.</li>
     * </ul>
     *
     * @return map of lowercase file basename (e.g. {@code orgs.csv}) to raw entry bytes
     */
    public static Map<String, byte[]> extractSafeZip(byte[] zipBytes) {
        if (zipBytes == null || zipBytes.length == 0) {
            throw new IllegalArgumentException("Uploaded Zip archive is empty.");
        }
        if (zipBytes.length > MAX_ZIP_UPLOAD_BYTES) {
            throw new IllegalArgumentException(
                    "Zip archive exceeds the maximum upload size of " + (MAX_ZIP_UPLOAD_BYTES / (1024 * 1024)) + " MB.");
        }

        Map<String, byte[]> files = new LinkedHashMap<>();
        int entryCount = 0;
        long totalUncompressed = 0L;
        byte[] buffer = new byte[8192];

        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw new IllegalArgumentException(
                            "Zip archive rejected: exceeds the maximum of " + MAX_ZIP_ENTRIES + " entries.");
                }
                String rawName = entry.getName();
                validateZipEntryPath(rawName);

                if (entry.isDirectory()) {
                    zis.closeEntry();
                    continue;
                }

                String normalizedPath = rawName.replace('\\', '/');
                if (normalizedPath.startsWith("__MACOSX/") || normalizedPath.contains("/__MACOSX/")) {
                    zis.closeEntry();
                    continue;
                }
                int lastSlash = normalizedPath.lastIndexOf('/');
                String baseName = lastSlash >= 0 ? normalizedPath.substring(lastSlash + 1) : normalizedPath;
                if (baseName.isBlank() || baseName.startsWith("._") || baseName.equalsIgnoreCase(".DS_Store")) {
                    zis.closeEntry();
                    continue;
                }

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                int read;
                while ((read = zis.read(buffer)) != -1) {
                    totalUncompressed += read;
                    if (totalUncompressed > MAX_ZIP_UNCOMPRESSED_BYTES) {
                        throw new IllegalArgumentException(
                                "Zip archive rejected: uncompressed payload exceeds the "
                                        + (MAX_ZIP_UNCOMPRESSED_BYTES / (1024 * 1024)) + " MB limit.");
                    }
                    out.write(buffer, 0, read);
                }
                zis.closeEntry();

                String key = baseName.toLowerCase(Locale.ROOT);
                files.put(key, out.toByteArray());
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not read Zip archive: " + e.getMessage(), e);
        }

        if (files.isEmpty()) {
            throw new IllegalArgumentException("Zip archive contains no files.");
        }
        return Collections.unmodifiableMap(files);
    }

    static void validateZipEntryPath(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            throw new IllegalArgumentException("Zip archive rejected: entry has a blank path.");
        }
        if (rawName.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Zip archive rejected: entry path contains a NUL character.");
        }
        String trimmed = rawName.trim();
        if (trimmed.startsWith("/") || trimmed.startsWith("\\") || DRIVE_PREFIX.matcher(trimmed).find()) {
            throw new IllegalArgumentException("Zip archive rejected: absolute entry path is not permitted.");
        }
        String[] segments = rawName.split("[/\\\\]");
        for (String segment : segments) {
            if ("..".equals(segment.trim())) {
                throw new IllegalArgumentException(
                        "Zip archive rejected: path traversal segment ('..') is not permitted.");
            }
        }
    }

    // ---- XXE-Hardened XML DOM Parsing ------------------------------------------------------------------

    /**
     * Parses an XML payload with DOCTYPE declarations, external general/parameter entities, external DTDs,
     * and XInclude completely disabled.
     */
    public static Document parseXmlSecure(byte[] xmlBytes) {
        if (xmlBytes == null || xmlBytes.length == 0) {
            throw new IllegalArgumentException("Uploaded XML file is empty.");
        }
        if (xmlBytes.length > MAX_ZIP_UPLOAD_BYTES) {
            throw new IllegalArgumentException(
                    "XML upload exceeds the maximum size of " + (MAX_ZIP_UPLOAD_BYTES / (1024 * 1024)) + " MB.");
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            factory.setNamespaceAware(true);

            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new ErrorHandler() {
                @Override
                public void warning(SAXParseException e) {
                    // ignore non-fatal warnings
                }

                @Override
                public void error(SAXParseException e) throws SAXException {
                    throw e;
                }

                @Override
                public void fatalError(SAXParseException e) throws SAXException {
                    throw e;
                }
            });
            return builder.parse(new ByteArrayInputStream(xmlBytes));
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("XML security parser configuration failed.", e);
        } catch (SAXException e) {
            String msg = e.getMessage() == null ? "Malformed XML payload." : e.getMessage();
            if (msg.toLowerCase(Locale.ROOT).contains("doctype")) {
                throw new IllegalArgumentException(
                        "XML rejected: DOCTYPE declarations and external entities are disabled for security.", e);
            }
            throw new IllegalArgumentException("Invalid XML document: " + msg, e);
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not read XML document: " + e.getMessage(), e);
        }
    }

    /** Returns the first direct child element whose local name matches any candidate (case-insensitive). */
    public static Element childElement(Element parent, String... localNames) {
        if (parent == null || localNames == null || localNames.length == 0) {
            return null;
        }
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node instanceof Element el) {
                String name = localNameOf(el);
                for (String candidate : localNames) {
                    if (name.equalsIgnoreCase(candidate)) {
                        return el;
                    }
                }
            }
        }
        return null;
    }

    /** Returns trimmed text of the first direct child matching any local name, or {@code null} if blank/absent. */
    public static String childText(Element parent, String... localNames) {
        Element el = childElement(parent, localNames);
        if (el == null) {
            return null;
        }
        String text = el.getTextContent();
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** Returns all descendant elements in document order whose local name matches any candidate (case-insensitive). */
    public static List<Element> descendantElements(Element root, String... localNames) {
        if (root == null || localNames == null || localNames.length == 0) {
            return List.of();
        }
        List<Element> matches = new ArrayList<>();
        NodeList all = root.getElementsByTagName("*");
        for (int i = 0; i < all.getLength(); i++) {
            Node node = all.item(i);
            if (node instanceof Element el) {
                String name = localNameOf(el);
                for (String candidate : localNames) {
                    if (name.equalsIgnoreCase(candidate)) {
                        matches.add(el);
                        break;
                    }
                }
            }
        }
        return matches;
    }

    public static String localNameOf(Element el) {
        String local = el.getLocalName();
        if (local != null && !local.isBlank()) {
            return local;
        }
        String tag = el.getTagName();
        int colon = tag.indexOf(':');
        return colon >= 0 ? tag.substring(colon + 1) : tag;
    }
}
