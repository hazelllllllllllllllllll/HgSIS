package org.hydrogen.domain.sped.intake;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ExtractedDocument;

/**
 * Pure-JVM, zero-network-egress text extractor for incoming Transfer IEP PDFs and pasted text.
 *
 * <p>Enforces the 10 MiB hard size ceiling, strict {@code %PDF-} magic-byte validation, HTML/SVG/script
 * polyglot rejection, safe filename sanitization, and SHA-256 source fingerprinting.
 *
 * <p>When Apache PDFBox is available on the runtime classpath (PDFBox 3.x {@code Loader.loadPDF} or
 * PDFBox 2.x {@code PDDocument.load} + {@code PDFTextStripper}), extraction delegates to PDFBox in-process
 * with zero external network calls; otherwise (or for minimal synthetic PDF streams), a bounded pure-JVM
 * PDF content-stream parser extracts text safely from uncompressed and {@code /FlateDecode} streams.
 */
public class TransferIepTextExtractor {

    private static final int POLYGLOT_SCAN_LIMIT = 1024;
    private static final int MAX_FILENAME_LENGTH = 255;
    private static final int MAX_DECOMPRESSED_STREAM_BYTES = 20 * 1024 * 1024;

    private static final Pattern SAFE_FILENAME_CHARS = Pattern.compile("[^A-Za-z0-9._ -]+");
    private static final Pattern MULTI_UNDERSCORE = Pattern.compile("_+");
    private static final Pattern PAGE_TYPE_PATTERN = Pattern.compile("/Type\\s*/Page\\b(?!s)");

    private static final Set<String> DISALLOWED_EXTENSIONS = Set.of(
            "svg", "svgz", "html", "htm", "xhtml", "xml", "xsl", "xslt",
            "js", "mjs", "cjs", "jsx", "ts", "php", "jsp", "asp", "aspx",
            "exe", "dll", "bat", "cmd", "sh", "ps1", "vbs", "jar", "swf");

    /** Extracts text and SHA-256 fingerprint from a PDF upload (10 MiB max, {@code %PDF-} required). */
    public ExtractedDocument extractFromPdf(String originalFilename, byte[] pdfBytes) {
        if (pdfBytes == null || pdfBytes.length == 0) {
            throw new SpedValidationException("Upload a non-empty PDF file or paste transfer IEP text.");
        }
        if (pdfBytes.length > TransferIepDraftModels.MAX_PDF_BYTES) {
            throw new SpedValidationException(
                    "PDF exceeds the maximum allowed size of 10 MB (" + TransferIepDraftModels.MAX_PDF_BYTES + " bytes).");
        }
        rejectDisallowedExtension(originalFilename);
        validatePdfMagicAndRejectPolyglot(pdfBytes);

        String cleanFilename = sanitizeFilename(originalFilename, "transfer_iep.pdf");
        String sha256 = sha256Hex(pdfBytes);

        PdfExtractionOutcome extracted = tryExtractWithPdfBox(pdfBytes);
        if (extracted == null || extracted.text().isBlank()) {
            extracted = extractFromRawPdfStreams(pdfBytes);
        }

        String normalized = normalizeExtractedText(extracted.text());
        if (normalized.isBlank()) {
            throw new SpedValidationException(
                    "No selectable text could be extracted from the PDF. If this is a scanned image-only PDF, "
                            + "paste the transfer IEP text directly for review.");
        }

        String excerpt = buildExcerpt(normalized);
        int pageCount = Math.max(1, extracted.pageCount());
        return new ExtractedDocument(
                cleanFilename,
                sha256,
                TransferIepDraftModels.SOURCE_KIND_PDF,
                normalized,
                excerpt,
                pdfBytes.length,
                pageCount);
    }

    /** Normalizes and fingerprints pasted transfer IEP text (10 MiB UTF-8 max). */
    public ExtractedDocument extractFromPastedText(String sourceLabel, String pastedText) {
        if (pastedText == null || pastedText.isBlank()) {
            throw new SpedValidationException("Paste transfer IEP text or upload a PDF file.");
        }
        byte[] rawUtf8 = pastedText.getBytes(StandardCharsets.UTF_8);
        if (rawUtf8.length > TransferIepDraftModels.MAX_PDF_BYTES) {
            throw new SpedValidationException("Pasted text exceeds the 10 MB maximum size.");
        }
        String normalized = normalizeExtractedText(pastedText);
        if (normalized.isBlank()) {
            throw new SpedValidationException("Pasted transfer IEP text is empty after normalization.");
        }
        String cleanLabel = sanitizeFilename(sourceLabel, "pasted_transfer_iep.txt");
        byte[] normalizedBytes = normalized.getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256Hex(normalizedBytes);
        String excerpt = buildExcerpt(normalized);
        return new ExtractedDocument(
                cleanLabel,
                sha256,
                TransferIepDraftModels.SOURCE_KIND_PASTED_TEXT,
                normalized,
                excerpt,
                normalizedBytes.length,
                1);
    }

    /** Computes a lowercase 64-character SHA-256 hex digest. */
    public static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", ex);
        }
    }

    // ---- Validation & sanitization ---------------------------------------------------------------------

    private static void validatePdfMagicAndRejectPolyglot(byte[] bytes) {
        if (bytes.length < 8
                || bytes[0] != 0x25 // %
                || bytes[1] != 0x50 // P
                || bytes[2] != 0x44 // D
                || bytes[3] != 0x46 // F
                || bytes[4] != 0x2D // -
                || bytes[5] < '1' || bytes[5] > '2'
                || bytes[6] != '.'
                || bytes[7] < '0' || bytes[7] > '9') {
            throw new SpedValidationException(
                    "Invalid PDF file: expected a valid %PDF-1.x or %PDF-2.x header.");
        }
        int scanLen = Math.min(bytes.length, POLYGLOT_SCAN_LIMIT);
        String prefixLower = new String(bytes, 0, scanLen, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
        if (prefixLower.contains("<html")
                || prefixLower.contains("<!doctype html")
                || prefixLower.contains("<script")
                || prefixLower.contains("<svg")
                || prefixLower.contains("javascript:")) {
            throw new SpedValidationException(
                    "Disallowed active HTML, SVG, or script polyglot content detected in PDF.");
        }
    }

    private static void rejectDisallowedExtension(String filename) {
        if (filename == null || filename.isBlank()) {
            return;
        }
        int lastSlash = Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\'));
        String base = lastSlash >= 0 ? filename.substring(lastSlash + 1) : filename;
        int dot = base.lastIndexOf('.');
        if (dot >= 0 && dot < base.length() - 1) {
            String ext = base.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
            if (DISALLOWED_EXTENSIONS.contains(ext)) {
                throw new SpedValidationException("Disallowed file extension: ." + ext);
            }
        }
    }

    static String sanitizeFilename(String originalFilename, String fallback) {
        String base = originalFilename == null ? "" : originalFilename;
        int lastSlash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (lastSlash >= 0) {
            base = base.substring(lastSlash + 1);
        }
        StringBuilder stripped = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char ch = base.charAt(i);
            if (ch >= 0x20 && ch != 0x7F) {
                stripped.append(ch);
            }
        }
        String cleaned = SAFE_FILENAME_CHARS.matcher(stripped.toString()).replaceAll("_");
        while (cleaned.contains("..")) {
            cleaned = cleaned.replace("..", ".");
        }
        cleaned = MULTI_UNDERSCORE.matcher(cleaned).replaceAll("_").trim();
        while (cleaned.startsWith(".") || cleaned.startsWith("_")) {
            cleaned = cleaned.substring(1).trim();
        }
        while (cleaned.endsWith(".")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        if (cleaned.isEmpty()) {
            return fallback;
        }
        if (cleaned.length() > MAX_FILENAME_LENGTH) {
            int dot = cleaned.lastIndexOf('.');
            if (dot > 0 && dot >= cleaned.length() - 10) {
                String ext = cleaned.substring(dot);
                int maxStem = Math.max(1, MAX_FILENAME_LENGTH - ext.length());
                cleaned = cleaned.substring(0, maxStem) + ext;
            } else {
                cleaned = cleaned.substring(0, MAX_FILENAME_LENGTH);
            }
        }
        return cleaned;
    }

    static String normalizeExtractedText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String unified = raw.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder sb = new StringBuilder(Math.min(unified.length(), TransferIepDraftModels.MAX_EXTRACTED_TEXT_CHARS));
        int blankRun = 0;
        for (int i = 0; i < unified.length() && sb.length() < TransferIepDraftModels.MAX_EXTRACTED_TEXT_CHARS; i++) {
            char c = unified.charAt(i);
            if (c == '\n') {
                blankRun++;
                if (blankRun <= 2) {
                    sb.append('\n');
                }
            } else if (c == '\t') {
                blankRun = 0;
                sb.append(' ');
            } else if (c >= 0x20 && c != 0x7F) {
                blankRun = 0;
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    static String buildExcerpt(String normalizedText) {
        if (normalizedText.length() <= TransferIepDraftModels.MAX_EXCERPT_CHARS) {
            return normalizedText;
        }
        return normalizedText.substring(0, TransferIepDraftModels.MAX_EXCERPT_CHARS).trim();
    }

    // ---- Pure-JVM PDFBox runtime bridge (supports PDFBox 3.x Loader and PDFBox 2.x PDDocument) ---------

    private record PdfExtractionOutcome(String text, int pageCount) {}

    private static PdfExtractionOutcome tryExtractWithPdfBox(byte[] pdfBytes) {
        ClassLoader cl = TransferIepTextExtractor.class.getClassLoader();
        // 1. Try PDFBox 3.x: org.apache.pdfbox.Loader.loadPDF(byte[])
        Object doc = null;
        try {
            Class<?> pdDocClass = Class.forName("org.apache.pdfbox.pdmodel.PDDocument", false, cl);
            Class<?> stripperClass = Class.forName("org.apache.pdfbox.text.PDFTextStripper", false, cl);
            try {
                Class<?> loaderClass = Class.forName("org.apache.pdfbox.Loader", false, cl);
                Method loadPdf = loaderClass.getMethod("loadPDF", byte[].class);
                doc = loadPdf.invoke(null, (Object) pdfBytes);
            } catch (ClassNotFoundException | NoSuchMethodException ignored) {
                // Fall through to PDFBox 2.x PDDocument.load(byte[]).
            }
            if (doc == null) {
                Method load2x = pdDocClass.getMethod("load", byte[].class);
                doc = load2x.invoke(null, (Object) pdfBytes);
            }
            if (doc == null) {
                return null;
            }
            Object stripper = stripperClass.getDeclaredConstructor().newInstance();
            Method sortByPosition = stripperClass.getMethod("setSortByPosition", boolean.class);
            sortByPosition.invoke(stripper, Boolean.TRUE);
            Method getText = stripperClass.getMethod("getText", pdDocClass);
            String text = (String) getText.invoke(stripper, doc);
            int pages = 1;
            try {
                Method getNumberOfPages = pdDocClass.getMethod("getNumberOfPages");
                Object count = getNumberOfPages.invoke(doc);
                if (count instanceof Integer n && n > 0) {
                    pages = n;
                }
            } catch (ReflectiveOperationException ignored) {
                pages = 1;
            }
            return new PdfExtractionOutcome(text == null ? "" : text, pages);
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
            return null;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            return null;
        } finally {
            if (doc instanceof Closeable closeable) {
                try {
                    closeable.close();
                } catch (IOException ignored) {
                    // Best-effort close.
                }
            }
        }
    }

    // ---- Bounded pure-JVM PDF stream text extractor fallback (zero external dependencies) --------------

    private static PdfExtractionOutcome extractFromRawPdfStreams(byte[] pdfBytes) {
        String latin1 = new String(pdfBytes, StandardCharsets.ISO_8859_1);
        int pageCount = countPages(latin1);
        StringBuilder collected = new StringBuilder();
        int searchFrom = 0;
        int totalDecompressed = 0;

        while (searchFrom < latin1.length() && collected.length() < TransferIepDraftModels.MAX_EXTRACTED_TEXT_CHARS) {
            int streamToken = latin1.indexOf("stream", searchFrom);
            if (streamToken < 0) {
                break;
            }
            int dataStart = streamToken + 6;
            if (dataStart < pdfBytes.length && pdfBytes[dataStart] == '\r'
                    && dataStart + 1 < pdfBytes.length && pdfBytes[dataStart + 1] == '\n') {
                dataStart += 2;
            } else if (dataStart < pdfBytes.length && (pdfBytes[dataStart] == '\n' || pdfBytes[dataStart] == '\r')) {
                dataStart += 1;
            } else {
                searchFrom = streamToken + 6;
                continue;
            }
            int endStream = latin1.indexOf("endstream", dataStart);
            if (endStream < 0) {
                break;
            }
            int dataEnd = endStream;
            while (dataEnd > dataStart && (pdfBytes[dataEnd - 1] == '\n' || pdfBytes[dataEnd - 1] == '\r')) {
                dataEnd--;
            }

            int dictWindowStart = Math.max(0, streamToken - 512);
            String dictWindow = latin1.substring(dictWindowStart, streamToken);
            boolean flate = dictWindow.contains("/FlateDecode");

            byte[] streamContent = null;
            int rawLen = dataEnd - dataStart;
            if (rawLen > 0) {
                if (flate) {
                    int remainingBudget = MAX_DECOMPRESSED_STREAM_BYTES - totalDecompressed;
                    if (remainingBudget > 0) {
                        streamContent = inflateBounded(pdfBytes, dataStart, rawLen, remainingBudget);
                        if (streamContent != null) {
                            totalDecompressed += streamContent.length;
                        }
                    }
                } else {
                    streamContent = new byte[rawLen];
                    System.arraycopy(pdfBytes, dataStart, streamContent, 0, rawLen);
                }
            }

            if (streamContent != null && streamContent.length > 0) {
                String decodedStream = new String(streamContent, StandardCharsets.ISO_8859_1);
                String chunk = extractPdfTextOperators(decodedStream);
                if (!chunk.isBlank()) {
                    if (!collected.isEmpty()) {
                        collected.append('\n');
                    }
                    collected.append(chunk);
                }
            }
            searchFrom = endStream + 9;
        }
        return new PdfExtractionOutcome(collected.toString(), Math.max(1, pageCount));
    }

    private static int countPages(String latin1) {
        Matcher m = PAGE_TYPE_PATTERN.matcher(latin1);
        int count = 0;
        while (m.find()) {
            count++;
        }
        return count;
    }

    private static byte[] inflateBounded(byte[] src, int offset, int length, int maxOutputBytes) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(src, offset, length);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(length * 2, 16_384));
            byte[] buf = new byte[4096];
            while (!inflater.finished()) {
                int n = inflater.inflate(buf);
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        break;
                    }
                }
                if (out.size() + n > maxOutputBytes) {
                    return null;
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (DataFormatException ignored) {
            return null;
        } finally {
            inflater.end();
        }
    }

    /** Parses PDF {@code BT ... ET} text-showing operators ({@code Tj}, {@code TJ}, {@code '}, {@code "}). */
    private static String extractPdfTextOperators(String stream) {
        if (!stream.contains("Tj") && !stream.contains("TJ") && !stream.contains("BT")) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        int i = 0;
        int n = stream.length();
        boolean inTextObject = !stream.contains("BT");

        while (i < n && out.length() < TransferIepDraftModels.MAX_EXTRACTED_TEXT_CHARS) {
            char ch = stream.charAt(i);
            if (!inTextObject) {
                if (ch == 'B' && i + 1 < n && stream.charAt(i + 1) == 'T'
                        && isDelimiterBefore(stream, i) && isDelimiterAfter(stream, i + 2)) {
                    inTextObject = true;
                    i += 2;
                    continue;
                }
                i++;
                continue;
            }
            if (ch == 'E' && i + 1 < n && stream.charAt(i + 1) == 'T'
                    && isDelimiterBefore(stream, i) && isDelimiterAfter(stream, i + 2)) {
                inTextObject = false;
                appendNewline(out);
                i += 2;
                continue;
            }
            if (ch == '(') {
                StringBuilder lit = new StringBuilder();
                i = readPdfLiteralString(stream, i, lit);
                int nextOp = skipWhitespace(stream, i);
                if (matchesOp(stream, nextOp, "Tj") || matchesOp(stream, nextOp, "'") || matchesOp(stream, nextOp, "\"")) {
                    out.append(lit);
                    if (matchesOp(stream, nextOp, "'") || matchesOp(stream, nextOp, "\"")) {
                        appendNewline(out);
                    }
                    i = nextOp + (matchesOp(stream, nextOp, "Tj") ? 2 : 1);
                }
                continue;
            }
            if (ch == '[') {
                StringBuilder arrText = new StringBuilder();
                int j = i + 1;
                while (j < n && stream.charAt(j) != ']') {
                    char ac = stream.charAt(j);
                    if (ac == '(') {
                        j = readPdfLiteralString(stream, j, arrText);
                    } else if (ac == '<' && (j + 1 >= n || stream.charAt(j + 1) != '<')) {
                        j = readPdfHexString(stream, j, arrText);
                    } else {
                        j++;
                    }
                }
                if (j < n && stream.charAt(j) == ']') {
                    int nextOp = skipWhitespace(stream, j + 1);
                    if (matchesOp(stream, nextOp, "TJ")) {
                        out.append(arrText);
                        i = nextOp + 2;
                        continue;
                    }
                }
                i = Math.min(n, j + 1);
                continue;
            }
            if (ch == '<' && (i + 1 >= n || stream.charAt(i + 1) != '<')) {
                StringBuilder hex = new StringBuilder();
                i = readPdfHexString(stream, i, hex);
                int nextOp = skipWhitespace(stream, i);
                if (matchesOp(stream, nextOp, "Tj")) {
                    out.append(hex);
                    i = nextOp + 2;
                }
                continue;
            }
            if (ch == 'T' && i + 1 < n) {
                char second = stream.charAt(i + 1);
                if ((second == '*' || second == 'd' || second == 'D')
                        && isDelimiterBefore(stream, i) && isDelimiterAfter(stream, i + 2)) {
                    appendNewline(out);
                    i += 2;
                    continue;
                }
            }
            i++;
        }
        return out.toString();
    }

    private static int readPdfLiteralString(String s, int startParen, StringBuilder target) {
        int i = startParen + 1;
        int depth = 1;
        int n = s.length();
        while (i < n && depth > 0) {
            char c = s.charAt(i++);
            if (c == '\\' && i < n) {
                char esc = s.charAt(i++);
                switch (esc) {
                    case 'n' -> target.append('\n');
                    case 'r' -> target.append('\n');
                    case 't' -> target.append(' ');
                    case 'b' -> target.append('\b');
                    case 'f' -> target.append(' ');
                    case '(', ')', '\\' -> target.append(esc);
                    case '\r' -> {
                        if (i < n && s.charAt(i) == '\n') {
                            i++;
                        }
                    }
                    case '\n' -> {
                        // Line continuation.
                    }
                    default -> {
                        if (esc >= '0' && esc <= '7') {
                            int oct = esc - '0';
                            for (int k = 0; k < 2 && i < n; k++) {
                                char d = s.charAt(i);
                                if (d >= '0' && d <= '7') {
                                    oct = (oct * 8) + (d - '0');
                                    i++;
                                } else {
                                    break;
                                }
                            }
                            target.append((char) (oct & 0xFF));
                        } else {
                            target.append(esc);
                        }
                    }
                }
            } else if (c == '(') {
                depth++;
                target.append('(');
            } else if (c == ')') {
                depth--;
                if (depth > 0) {
                    target.append(')');
                }
            } else {
                target.append(c);
            }
        }
        return i;
    }

    private static int readPdfHexString(String s, int startAngle, StringBuilder target) {
        int i = startAngle + 1;
        int n = s.length();
        StringBuilder hex = new StringBuilder();
        while (i < n && s.charAt(i) != '>') {
            char c = s.charAt(i++);
            if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F') || (c >= 'a' && c <= 'f')) {
                hex.append(c);
            }
        }
        if (i < n && s.charAt(i) == '>') {
            i++;
        }
        if ((hex.length() & 1) == 1) {
            hex.append('0');
        }
        for (int p = 0; p + 1 < hex.length(); p += 2) {
            int val = Integer.parseInt(hex.substring(p, p + 2), 16);
            if (val >= 0x20 && val < 0x7F) {
                target.append((char) val);
            } else if (val == '\n' || val == '\r') {
                target.append('\n');
            }
        }
        return i;
    }

    private static void appendNewline(StringBuilder sb) {
        if (!sb.isEmpty() && sb.charAt(sb.length() - 1) != '\n') {
            sb.append('\n');
        }
    }

    private static int skipWhitespace(String s, int idx) {
        int i = idx;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return i;
    }

    private static boolean matchesOp(String s, int idx, String op) {
        if (idx + op.length() > s.length()) {
            return false;
        }
        if (!s.regionMatches(idx, op, 0, op.length())) {
            return false;
        }
        return isDelimiterAfter(s, idx + op.length());
    }

    private static boolean isDelimiterBefore(String s, int idx) {
        if (idx <= 0) {
            return true;
        }
        char prev = s.charAt(idx - 1);
        return Character.isWhitespace(prev) || prev == ']' || prev == ')' || prev == '>';
    }

    private static boolean isDelimiterAfter(String s, int idx) {
        if (idx >= s.length()) {
            return true;
        }
        char next = s.charAt(idx);
        return Character.isWhitespace(next) || next == '/' || next == '[' || next == '(' || next == '<';
    }
}
