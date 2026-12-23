package org.hydrogen.domain.documents;

import static org.hydrogen.domain.documents.StudentDocumentModels.MAX_DOCUMENT_BYTES;
import static org.hydrogen.domain.documents.StudentDocumentModels.MIME_JPEG;
import static org.hydrogen.domain.documents.StudentDocumentModels.MIME_PDF;
import static org.hydrogen.domain.documents.StudentDocumentModels.MIME_PNG;
import static org.hydrogen.domain.documents.StudentDocumentModels.MIME_WEBP;
import static org.hydrogen.domain.documents.StudentDocumentModels.MIN_DOCUMENT_BYTES;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict binary payload validator for student cumulative folder uploads ({@code V082}).
 *
 * <ul>
 *   <li>Enforces 1 byte .. 10 MiB ({@value StudentDocumentModels#MAX_DOCUMENT_BYTES} bytes);</li>
 *   <li>Sniffs magic bytes for PDF ({@code %PDF-}), JPEG ({@code FF D8 FF}), PNG (8-byte signature),
 *       and WebP ({@code RIFF....WEBP});</li>
 *   <li>Rejects SVG, HTML, XML, JavaScript, polyglot PDF/HTML payloads, dangerous extensions,
 *       and declared/detected MIME mismatches;</li>
 *   <li>Sanitizes user-supplied filenames safely for storage and {@code Content-Disposition}.</li>
 * </ul>
 */
public final class DocumentPayloadValidator {

    private static final int MAX_FILENAME_LENGTH = 255;
    private static final int POLYGLOT_SCAN_LIMIT = 1024;
    private static final Pattern SAFE_CHAR_RUN = Pattern.compile("[^A-Za-z0-9._ -]+");
    private static final Pattern MULTI_UNDERSCORE = Pattern.compile("_+");

    private static final Set<String> DISALLOWED_EXTENSIONS = Set.of(
            "svg", "svgz", "html", "htm", "xhtml", "xml", "xsl", "xslt",
            "js", "mjs", "cjs", "jsx", "ts", "php", "jsp", "asp", "aspx",
            "exe", "dll", "bat", "cmd", "sh", "ps1", "vbs", "jar", "swf");

    private DocumentPayloadValidator() {}

    public record ValidatedPayload(
            String contentType,
            String sanitizedFilename,
            int byteSize,
            String sha256Hex) {}

    /**
     * Validates size, declared MIME, filename extension, magic bytes, and polyglot markers, returning
     * the detected canonical MIME type, sanitized filename, byte size, and SHA-256 hex digest.
     */
    public static ValidatedPayload validate(
            String originalFilename,
            String declaredContentType,
            byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length < MIN_DOCUMENT_BYTES) {
            throw new IllegalArgumentException("Document payload must not be empty.");
        }
        if (rawBytes.length > MAX_DOCUMENT_BYTES) {
            throw new IllegalArgumentException(
                    "Document exceeds maximum allowed size of " + MAX_DOCUMENT_BYTES + " bytes (10 MiB).");
        }

        String normalizedDeclared = normalizeDeclaredContentType(declaredContentType);
        if (normalizedDeclared != null && isDisallowedMime(normalizedDeclared)) {
            throw new IllegalArgumentException("Disallowed document content type: " + declaredContentType);
        }

        rejectDisallowedExtension(originalFilename);

        String detected = detectContentType(rawBytes);
        if (detected == null) {
            throw new IllegalArgumentException(
                    "Unsupported or invalid document binary: only PDF, JPEG, PNG, and WebP files are permitted.");
        }

        if (MIME_PDF.equals(detected)) {
            validatePdfHeaderAndRejectPolyglot(rawBytes);
        }

        if (normalizedDeclared != null
                && !"application/octet-stream".equals(normalizedDeclared)
                && !normalizedDeclared.equals(detected)) {
            throw new IllegalArgumentException(
                    "Declared content type '" + declaredContentType
                            + "' does not match detected document format '" + detected + "'.");
        }

        String cleanFilename = sanitizeFilename(originalFilename, detected);
        String digestHex = sha256Hex(rawBytes);
        return new ValidatedPayload(detected, cleanFilename, rawBytes.length, digestHex);
    }

    /**
     * Detects the canonical MIME type purely from leading magic bytes, or returns {@code null}
     * if the bytes do not match PDF, JPEG, PNG, or WebP.
     */
    public static String detectContentType(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        // PDF: %PDF-
        if (bytes.length >= 5
                && bytes[0] == 0x25 // %
                && bytes[1] == 0x50 // P
                && bytes[2] == 0x44 // D
                && bytes[3] == 0x46 // F
                && bytes[4] == 0x2D) { // -
            return MIME_PDF;
        }
        // JPEG: FF D8 FF
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF
                && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF) {
            return MIME_JPEG;
        }
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (bytes.length >= 8
                && bytes[0] == (byte) 0x89
                && bytes[1] == 0x50
                && bytes[2] == 0x4E
                && bytes[3] == 0x47
                && bytes[4] == 0x0D
                && bytes[5] == 0x0A
                && bytes[6] == 0x1A
                && bytes[7] == 0x0A) {
            return MIME_PNG;
        }
        // WebP: RIFF....WEBP
        if (bytes.length >= 12
                && bytes[0] == 0x52 // R
                && bytes[1] == 0x49 // I
                && bytes[2] == 0x46 // F
                && bytes[3] == 0x46 // F
                && bytes[8] == 0x57 // W
                && bytes[9] == 0x45 // E
                && bytes[10] == 0x42 // B
                && bytes[11] == 0x50) { // P
            return MIME_WEBP;
        }
        return null;
    }

    /** Sanitizes an arbitrary filename without requiring a detected MIME type. */
    public static String sanitizeFilename(String originalFilename) {
        return sanitizeFilename(originalFilename, null);
    }

    /**
     * Strips path prefixes, traversal sequences, control characters, quotes, and unsafe symbols,
     * falling back to a safe default name if empty.
     */
    public static String sanitizeFilename(String originalFilename, String detectedContentType) {
        String base = originalFilename == null ? "" : originalFilename;
        // Strip directory paths (POSIX and backslash separators).
        int lastSlash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (lastSlash >= 0) {
            base = base.substring(lastSlash + 1);
        }

        // Remove control chars (including CR/LF/NUL) before normalization.
        StringBuilder stripped = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char ch = base.charAt(i);
            if (ch >= 0x20 && ch != 0x7F) {
                stripped.append(ch);
            }
        }

        String cleaned = SAFE_CHAR_RUN.matcher(stripped.toString()).replaceAll("_");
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
            cleaned = "document" + defaultExtension(detectedContentType);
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

    /** Computes a lowercase 64-character SHA-256 hex digest. */
    public static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", ex);
        }
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private static void validatePdfHeaderAndRejectPolyglot(byte[] bytes) {
        // Require a valid PDF version header like %PDF-1.4 or %PDF-2.0
        if (bytes.length < 8
                || bytes[5] < '1' || bytes[5] > '2'
                || bytes[6] != '.'
                || bytes[7] < '0' || bytes[7] > '9') {
            throw new IllegalArgumentException("Malformed PDF header: expected %PDF-1.x or %PDF-2.x.");
        }
        int scanLen = Math.min(bytes.length, POLYGLOT_SCAN_LIMIT);
        String prefixLower = new String(bytes, 0, scanLen, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
        if (prefixLower.contains("<html")
                || prefixLower.contains("<!doctype html")
                || prefixLower.contains("<script")
                || prefixLower.contains("<svg")
                || prefixLower.contains("javascript:")) {
            throw new IllegalArgumentException("Disallowed active HTML/SVG/script polyglot content detected in PDF.");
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
                throw new IllegalArgumentException("Disallowed document file extension: ." + ext);
            }
        }
    }

    private static String normalizeDeclaredContentType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String base = raw.trim();
        int semi = base.indexOf(';');
        if (semi >= 0) {
            base = base.substring(0, semi).trim();
        }
        if (base.isEmpty()) {
            return null;
        }
        String lower = base.toLowerCase(Locale.ROOT);
        if ("image/jpg".equals(lower)) {
            return MIME_JPEG;
        }
        return lower;
    }

    private static boolean isDisallowedMime(String lowerMime) {
        return lowerMime.contains("svg")
                || lowerMime.contains("html")
                || lowerMime.contains("xml")
                || lowerMime.contains("script")
                || lowerMime.contains("xhtml")
                || lowerMime.contains("ecmascript");
    }

    private static String defaultExtension(String detectedContentType) {
        if (detectedContentType == null) {
            return ".bin";
        }
        return switch (detectedContentType) {
            case MIME_PDF -> ".pdf";
            case MIME_JPEG -> ".jpg";
            case MIME_PNG -> ".png";
            case MIME_WEBP -> ".webp";
            default -> ".bin";
        };
    }
}
