package org.hydrogen.webhooks.delivery;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A deliberately small, strict HTTP/1.1 client exchange: one {@code POST} with {@code Connection: close}, then one
 * response read under hard limits. It never follows redirects (it has no notion of them), never reuses a connection
 * and never decodes content encodings.
 *
 * <p>Limits: each status or header line at most {@link #MAX_LINE_BYTES}; at most {@link #MAX_HEADER_COUNT} header
 * fields and {@link #MAX_HEADER_BYTES} of header block; the body is read up to the caller's cap, whether it is framed
 * by {@code Content-Length}, {@code Transfer-Encoding: chunked} or connection close. Anything that does not parse
 * cleanly (a bad status line, obsolete line folding, conflicting framing headers, a bad chunk size) is reported as
 * {@link DeliveryAttemptResult.ErrorCode#MALFORMED_RESPONSE}, never guessed at.
 */
final class Http11Exchange {

    static final int MAX_LINE_BYTES = 8 * 1024;
    static final int MAX_HEADER_COUNT = 100;
    static final int MAX_HEADER_BYTES = 32 * 1024;
    static final int MAX_CHUNK_SIZE_LINE_BYTES = 1024;
    static final int MAX_INTERIM_RESPONSES = 5;
    private static final int MAX_CHUNK_SIZE_HEX_DIGITS = 15;
    private static final int MAX_CONTENT_LENGTH_DIGITS = 18;

    /** The parts of a response the dispatcher uses. {@code retryAfter} is the raw first value, or {@code null}. */
    record Response(int status, String retryAfter, byte[] body, boolean truncated) {}

    /**
     * Called before every blocking read so the transport can set the socket timeout for the current phase (headers
     * or body) and throw once that phase's deadline has passed.
     */
    @FunctionalInterface
    interface ReadTimer {
        void beforeRead(boolean headerPhase) throws IOException;
    }

    private Http11Exchange() {}

    /**
     * The request bytes. Header names and values must already be safe; any control or non-ASCII character is refused
     * rather than sent.
     */
    static byte[] requestBytes(String target, String hostHeader, List<String[]> headers, byte[] body)
            throws DeliveryFailure {
        StringBuilder head = new StringBuilder(256);
        head.append("POST ").append(requireSafe(target)).append(" HTTP/1.1\r\n");
        head.append("Host: ").append(requireSafe(hostHeader)).append("\r\n");
        for (String[] header : headers) {
            head.append(requireSafe(header[0])).append(": ").append(requireSafe(header[1])).append("\r\n");
        }
        head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("Connection: close\r\n\r\n");
        byte[] headBytes = head.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] request = new byte[headBytes.length + body.length];
        System.arraycopy(headBytes, 0, request, 0, headBytes.length);
        System.arraycopy(body, 0, request, headBytes.length, body.length);
        return request;
    }

    private static String requireSafe(String value) throws DeliveryFailure {
        if (value == null || value.isEmpty()) {
            throw new DeliveryFailure(DeliveryAttemptResult.ErrorCode.INVALID_REQUEST);
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                throw new DeliveryFailure(DeliveryAttemptResult.ErrorCode.INVALID_REQUEST);
            }
        }
        return value;
    }

    /** Reads one final response (skipping up to {@link #MAX_INTERIM_RESPONSES} interim 1xx responses). */
    static Response readResponse(InputStream in, int maxBodyBytes, ReadTimer timer) throws IOException, DeliveryFailure {
        Reader reader = new Reader(in, timer);
        int interim = 0;
        while (true) {
            String statusLine = reader.readLine(MAX_LINE_BYTES);
            if (statusLine == null) {
                throw failure(DeliveryAttemptResult.ErrorCode.NETWORK_ERROR); // closed before any response
            }
            int status = parseStatusLine(statusLine);
            Headers headers = readHeaders(reader);
            if (status < 200) {
                if (status == 101 || ++interim > MAX_INTERIM_RESPONSES) {
                    throw malformed();
                }
                continue;
            }
            reader.headerPhase = false;
            if (status == 204 || status == 304) {
                return new Response(status, headers.retryAfter, new byte[0], false);
            }
            return readBody(reader, status, headers, maxBodyBytes);
        }
    }

    static int parseStatusLine(String line) throws DeliveryFailure {
        if (line.length() < 12 || !(line.startsWith("HTTP/1.1 ") || line.startsWith("HTTP/1.0 "))) {
            throw malformed();
        }
        char d1 = line.charAt(9);
        char d2 = line.charAt(10);
        char d3 = line.charAt(11);
        if (d1 < '1' || d1 > '5' || !isDigit(d2) || !isDigit(d3)) {
            throw malformed();
        }
        if (line.length() > 12) {
            if (line.charAt(12) != ' ') {
                throw malformed();
            }
            for (int i = 13; i < line.length(); i++) {
                char c = line.charAt(i);
                if (c != '\t' && (c < 0x20 || c == 0x7F)) {
                    throw malformed();
                }
            }
        }
        return (d1 - '0') * 100 + (d2 - '0') * 10 + (d3 - '0');
    }

    private static final class Headers {
        String retryAfter;
        final List<String> contentLength = new ArrayList<>();
        final List<String> transferEncoding = new ArrayList<>();
    }

    private static Headers readHeaders(Reader reader) throws IOException, DeliveryFailure {
        Headers headers = new Headers();
        int count = 0;
        int bytes = 0;
        while (true) {
            String line = reader.readLine(MAX_LINE_BYTES);
            if (line == null) {
                throw failure(DeliveryAttemptResult.ErrorCode.NETWORK_ERROR); // closed mid-headers
            }
            bytes += line.length() + 2;
            if (bytes > MAX_HEADER_BYTES) {
                throw malformed();
            }
            if (line.isEmpty()) {
                return headers;
            }
            if (++count > MAX_HEADER_COUNT) {
                throw malformed();
            }
            char first = line.charAt(0);
            if (first == ' ' || first == '\t') {
                throw malformed(); // obsolete line folding
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw malformed();
            }
            String name = line.substring(0, colon);
            for (int i = 0; i < name.length(); i++) {
                if (!isTokenChar(name.charAt(i))) {
                    throw malformed();
                }
            }
            String value = trimOws(line.substring(colon + 1));
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c != '\t' && (c < 0x20 || c == 0x7F)) {
                    throw malformed();
                }
            }
            switch (name.toLowerCase(Locale.ROOT)) {
                case "retry-after" -> {
                    if (headers.retryAfter == null) {
                        headers.retryAfter = value;
                    }
                }
                case "content-length" -> headers.contentLength.add(value);
                case "transfer-encoding" -> headers.transferEncoding.add(value);
                default -> { }
            }
        }
    }

    private static Response readBody(Reader reader, int status, Headers headers, int max)
            throws IOException, DeliveryFailure {
        if (!headers.transferEncoding.isEmpty()) {
            if (!headers.contentLength.isEmpty()) {
                throw malformed(); // both framings present: ambiguous, so refuse it
            }
            List<String> codings = new ArrayList<>();
            for (String value : headers.transferEncoding) {
                for (String coding : value.split(",", -1)) {
                    String c = trimOws(coding).toLowerCase(Locale.ROOT);
                    if (!c.isEmpty()) {
                        codings.add(c);
                    }
                }
            }
            if (!codings.equals(List.of("chunked"))) {
                throw malformed();
            }
            return readChunked(reader, status, headers, max);
        }
        if (!headers.contentLength.isEmpty()) {
            long length = contentLength(headers.contentLength);
            int wanted = (int) Math.min(length, max);
            byte[] body = new byte[wanted];
            reader.readFully(body, 0, wanted);
            return new Response(status, headers.retryAfter, body, length > max);
        }
        // Close-delimited: read to the cap, then one byte more to learn whether anything was cut off.
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(max, 4096));
        byte[] chunk = new byte[4096];
        while (out.size() < max) {
            int n = reader.read(chunk, 0, Math.min(chunk.length, max - out.size()));
            if (n < 0) {
                return new Response(status, headers.retryAfter, out.toByteArray(), false);
            }
            out.write(chunk, 0, n);
        }
        boolean truncated = reader.read() >= 0;
        return new Response(status, headers.retryAfter, out.toByteArray(), truncated);
    }

    private static Response readChunked(Reader reader, int status, Headers headers, int max)
            throws IOException, DeliveryFailure {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(max, 4096));
        while (true) {
            String sizeLine = reader.readLine(MAX_CHUNK_SIZE_LINE_BYTES);
            if (sizeLine == null) {
                throw failure(DeliveryAttemptResult.ErrorCode.NETWORK_ERROR);
            }
            long size = parseChunkSize(sizeLine);
            if (size == 0) {
                return new Response(status, headers.retryAfter, out.toByteArray(), false);
            }
            int room = max - out.size();
            if (room == 0) {
                return new Response(status, headers.retryAfter, out.toByteArray(), true);
            }
            int take = (int) Math.min(size, room);
            byte[] data = new byte[take];
            reader.readFully(data, 0, take);
            out.write(data, 0, take);
            if (size > take) {
                return new Response(status, headers.retryAfter, out.toByteArray(), true);
            }
            String terminator = reader.readLine(MAX_CHUNK_SIZE_LINE_BYTES);
            if (terminator == null) {
                throw failure(DeliveryAttemptResult.ErrorCode.NETWORK_ERROR);
            }
            if (!terminator.isEmpty()) {
                throw malformed(); // chunk data longer than its declared size
            }
        }
    }

    static long parseChunkSize(String line) throws DeliveryFailure {
        int semicolon = line.indexOf(';');
        String hex = semicolon >= 0 ? line.substring(0, semicolon) : line;
        if (hex.isEmpty() || hex.length() > MAX_CHUNK_SIZE_HEX_DIGITS) {
            throw malformed();
        }
        long size = 0;
        for (int i = 0; i < hex.length(); i++) {
            int digit = Character.digit(hex.charAt(i), 16);
            if (digit < 0 || hex.charAt(i) > 0x7F) {
                throw malformed();
            }
            size = (size << 4) | digit;
        }
        return size;
    }

    private static long contentLength(List<String> values) throws DeliveryFailure {
        long result = -1;
        for (String value : values) {
            for (String part : value.split(",", -1)) {
                String digits = trimOws(part);
                if (digits.isEmpty() || digits.length() > MAX_CONTENT_LENGTH_DIGITS) {
                    throw malformed();
                }
                for (int i = 0; i < digits.length(); i++) {
                    if (!isDigit(digits.charAt(i))) {
                        throw malformed();
                    }
                }
                long parsed = Long.parseLong(digits);
                if (result != -1 && parsed != result) {
                    throw malformed();
                }
                result = parsed;
            }
        }
        return result;
    }

    private static String trimOws(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && (s.charAt(start) == ' ' || s.charAt(start) == '\t')) {
            start++;
        }
        while (end > start && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) {
            end--;
        }
        return s.substring(start, end);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isTokenChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || isDigit(c) || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
    }

    private static DeliveryFailure malformed() {
        return failure(DeliveryAttemptResult.ErrorCode.MALFORMED_RESPONSE);
    }

    private static DeliveryFailure failure(DeliveryAttemptResult.ErrorCode code) {
        return new DeliveryFailure(code);
    }

    /** Buffered reader that consults the {@link ReadTimer} before every blocking read. */
    private static final class Reader {
        private final InputStream in;
        private final ReadTimer timer;
        private final byte[] buffer = new byte[8192];
        private int position;
        private int limit;
        private boolean eof;
        boolean headerPhase = true;

        Reader(InputStream in, ReadTimer timer) {
            this.in = in;
            this.timer = timer;
        }

        private boolean fill() throws IOException {
            if (eof) {
                return false;
            }
            timer.beforeRead(headerPhase);
            int n = in.read(buffer, 0, buffer.length);
            if (n < 0) {
                eof = true;
                return false;
            }
            position = 0;
            limit = n;
            return true;
        }

        int read() throws IOException {
            if (position == limit && !fill()) {
                return -1;
            }
            return buffer[position++] & 0xFF;
        }

        int read(byte[] target, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (position == limit && !fill()) {
                return -1;
            }
            int n = Math.min(length, limit - position);
            System.arraycopy(buffer, position, target, offset, n);
            position += n;
            return n;
        }

        void readFully(byte[] target, int offset, int length) throws IOException, DeliveryFailure {
            int done = 0;
            while (done < length) {
                int n = read(target, offset + done, length - done);
                if (n < 0) {
                    throw failure(DeliveryAttemptResult.ErrorCode.NETWORK_ERROR); // body shorter than declared
                }
                done += n;
            }
        }

        /**
         * One line without its terminator ({@code LF}, optionally preceded by {@code CR}), or {@code null} at a
         * clean end of stream. A line longer than {@code max}, a bare {@code CR} or a {@code NUL} is malformed.
         */
        String readLine(int max) throws IOException, DeliveryFailure {
            StringBuilder line = new StringBuilder();
            int length = 0;
            while (true) {
                int b = read();
                if (b < 0) {
                    if (length == 0) {
                        return null;
                    }
                    throw failure(DeliveryAttemptResult.ErrorCode.NETWORK_ERROR);
                }
                if (b == '\n') {
                    int end = line.length();
                    if (end > 0 && line.charAt(end - 1) == '\r') {
                        line.setLength(end - 1);
                    }
                    if (line.indexOf("\r") >= 0) {
                        throw malformed();
                    }
                    return line.toString();
                }
                if (b == 0 || ++length > max) {
                    throw malformed();
                }
                line.append((char) b);
            }
        }
    }
}
