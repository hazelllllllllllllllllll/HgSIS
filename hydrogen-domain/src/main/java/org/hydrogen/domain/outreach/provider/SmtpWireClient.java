package org.hydrogen.domain.outreach.provider;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SmtpRuntimeConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TlsMode;

/**
 * Pure-JDK, zero-dependency SMTP wire client implementing RFC 5321, RFC 3207 ({@code STARTTLS}),
 * RFC 8314 ({@code SMTPS}), and RFC 4954 ({@code AUTH PLAIN} / {@code AUTH LOGIN}).
 *
 * <ul>
 *   <li>Enforces TLS hostname verification ({@code SSLParameters.setEndpointIdentificationAlgorithm("HTTPS")})
 *       on all TLS connections.</li>
 *   <li>Rejects CR/LF header injection in {@code From}, {@code To}, display name, and {@code Subject}
 *       before opening a socket.</li>
 *   <li>Applies RFC 5321 Section 4.5.2 dot-stuffing to message bodies.</li>
 *   <li>Maps 4xx replies to retryable failures and 5xx replies to permanent failures with zero PII
 *       in returned summaries or error codes.</li>
 * </ul>
 */
public class SmtpWireClient {

    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    public static final int DEFAULT_READ_TIMEOUT_MS = 15_000;
    /** RFC 3834 loop-prevention header value for automated count-only scheduled reports. */
    public static final String AUTO_SUBMITTED_GENERATED = "auto-generated";
    /** Bulk precedence value preventing out-of-desk auto-responder loops on automated digests. */
    public static final String PRECEDENCE_BULK = "bulk";

    private static final String EHLO_DOMAIN = "hydrogen-sis.local";

    public record SmtpMessage(
            String fromAddress,
            String fromName,
            String toAddress,
            String subject,
            String body,
            String autoSubmitted,
            String precedence) {

        public SmtpMessage(
                String fromAddress,
                String fromName,
                String toAddress,
                String subject,
                String body) {
            this(fromAddress, fromName, toAddress, subject, body, null, null);
        }

        /**
         * Builds an automated message carrying RFC 3834 {@code Auto-Submitted: auto-generated} and
         * {@code Precedence: bulk} headers to prevent auto-responder loops.
         */
        public static SmtpMessage automatedReport(
                String fromAddress,
                String fromName,
                String toAddress,
                String subject,
                String body) {
            return new SmtpMessage(
                    fromAddress,
                    fromName,
                    toAddress,
                    subject,
                    body,
                    AUTO_SUBMITTED_GENERATED,
                    PRECEDENCE_BULK);
        }
    }

    public record SmtpSendOutcome(
            boolean ok,
            int smtpCode,
            String messageId,
            String errorCode,
            String errorSummary,
            boolean retryable) {

        public static SmtpSendOutcome success(int smtpCode, String messageId) {
            return new SmtpSendOutcome(true, smtpCode, messageId, null, "Accepted by SMTP relay", false);
        }

        public static SmtpSendOutcome failure(
                int smtpCode, String errorCode, String errorSummary, boolean retryable) {
            return new SmtpSendOutcome(false, smtpCode, null, errorCode, errorSummary, retryable);
        }
    }

    private final SSLSocketFactory sslSocketFactory;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final boolean allowLoopbackPlaintext;

    /** Production constructor: default JVM truststore, mandatory TLS + HTTPS hostname verification. */
    public SmtpWireClient() {
        this((SSLSocketFactory) SSLSocketFactory.getDefault(),
                DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS, false);
    }

    /** Configurable constructor supporting custom test {@link SSLSocketFactory} and loopback test seam. */
    public SmtpWireClient(
            SSLSocketFactory sslSocketFactory,
            int connectTimeoutMs,
            int readTimeoutMs,
            boolean allowLoopbackPlaintext) {
        this.sslSocketFactory = Objects.requireNonNull(sslSocketFactory, "sslSocketFactory");
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.allowLoopbackPlaintext = allowLoopbackPlaintext;
    }

    /**
     * Dispatches one plain-text RFC 5322 email message over SMTP using the configured TLS mode.
     *
     * @throws IllegalArgumentException if any header field contains CR/LF control characters
     */
    public SmtpSendOutcome send(SmtpRuntimeConfig config, SmtpMessage message) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(message, "message");

        validateNoCrLf(config.host(), "SMTP host");
        validateNoCrLf(message.fromAddress(), "From address");
        validateNoCrLf(message.fromName(), "From display name");
        validateNoCrLf(message.toAddress(), "Recipient address");
        validateNoCrLf(message.subject(), "Email subject");
        validateNoCrLf(message.autoSubmitted(), "Auto-Submitted header");
        validateNoCrLf(message.precedence(), "Precedence header");

        if (message.fromAddress() == null || message.fromAddress().isBlank()) {
            throw new IllegalArgumentException("From address is required");
        }
        if (message.toAddress() == null || message.toAddress().isBlank()) {
            throw new IllegalArgumentException("Recipient address is required");
        }

        String messageId = "<" + UUID.randomUUID() + "@" + extractDomain(message.fromAddress()) + ">";
        Socket socket = null;
        try {
            if (config.tlsMode() == TlsMode.SMTPS) {
                SSLSocket ssl = (SSLSocket) sslSocketFactory.createSocket();
                configureTls(ssl);
                ssl.connect(new InetSocketAddress(config.host(), config.port()), connectTimeoutMs);
                ssl.setSoTimeout(readTimeoutMs);
                ssl.startHandshake();
                socket = ssl;
            } else {
                Socket plain = new Socket();
                plain.connect(new InetSocketAddress(config.host(), config.port()), connectTimeoutMs);
                plain.setSoTimeout(readTimeoutMs);
                socket = plain;
            }

            BufferedReader reader = readerOf(socket);
            BufferedWriter writer = writerOf(socket);

            SmtpReply greeting = readReply(reader);
            if (greeting.code() != 220) {
                return mapError("greeting", greeting);
            }

            sendLine(writer, "EHLO " + EHLO_DOMAIN);
            SmtpReply ehlo = readReply(reader);
            if (!ehlo.is2xx()) {
                return mapError("ehlo", ehlo);
            }

            if (config.tlsMode() == TlsMode.STARTTLS) {
                if (ehlo.hasCapability("STARTTLS")) {
                    sendLine(writer, "STARTTLS");
                    SmtpReply startTlsReply = readReply(reader);
                    if (startTlsReply.code() != 220) {
                        return mapError("starttls", startTlsReply);
                    }
                    SSLSocket upgraded = (SSLSocket) sslSocketFactory.createSocket(
                            socket, config.host(), config.port(), true);
                    configureTls(upgraded);
                    upgraded.setSoTimeout(readTimeoutMs);
                    upgraded.startHandshake();
                    socket = upgraded;
                    reader = readerOf(socket);
                    writer = writerOf(socket);

                    sendLine(writer, "EHLO " + EHLO_DOMAIN);
                    ehlo = readReply(reader);
                    if (!ehlo.is2xx()) {
                        return mapError("ehlo_post_tls", ehlo);
                    }
                } else if (!(allowLoopbackPlaintext && isLoopbackHost(config.host()))) {
                    sendQuitQuietly(writer);
                    return SmtpSendOutcome.failure(
                            0, "smtp_tls_required", "SMTP server did not advertise STARTTLS", false);
                }
            }

            if (config.username() != null && !config.username().isBlank()
                    && config.password() != null && !config.password().isBlank()) {
                SmtpSendOutcome authErr = authenticate(ehlo, config.username(), config.password(), reader, writer);
                if (authErr != null) {
                    sendQuitQuietly(writer);
                    return authErr;
                }
            }

            sendLine(writer, "MAIL FROM:<" + message.fromAddress().trim() + ">");
            SmtpReply mailFrom = readReply(reader);
            if (!mailFrom.is2xx()) {
                sendQuitQuietly(writer);
                return mapError("mail_from", mailFrom);
            }

            sendLine(writer, "RCPT TO:<" + message.toAddress().trim() + ">");
            SmtpReply rcptTo = readReply(reader);
            if (rcptTo.code() != 250 && rcptTo.code() != 251) {
                sendQuitQuietly(writer);
                return mapError("rcpt_to", rcptTo);
            }

            sendLine(writer, "DATA");
            SmtpReply dataReady = readReply(reader);
            if (dataReady.code() != 354) {
                sendQuitQuietly(writer);
                return mapError("data", dataReady);
            }

            writeRfc5322Payload(writer, message, messageId);
            SmtpReply dataEnd = readReply(reader);
            sendQuitQuietly(writer);

            if (!dataEnd.is2xx()) {
                return mapError("data_commit", dataEnd);
            }
            return SmtpSendOutcome.success(dataEnd.code(), messageId);
        } catch (SSLException sslEx) {
            return SmtpSendOutcome.failure(0, "smtp_tls_error", "SMTP TLS handshake failed", false);
        } catch (IOException ioEx) {
            return SmtpSendOutcome.failure(0, "smtp_network_error", "SMTP network I/O error", true);
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // Best effort close
                }
            }
        }
    }

    private SmtpSendOutcome authenticate(
            SmtpReply ehlo,
            String username,
            String password,
            BufferedReader reader,
            BufferedWriter writer) throws IOException {
        boolean supportsLoginOnly = ehlo.hasAuthMethod("LOGIN") && !ehlo.hasAuthMethod("PLAIN");
        if (supportsLoginOnly) {
            sendLine(writer, "AUTH LOGIN");
            SmtpReply userChallenge = readReply(reader);
            if (userChallenge.code() != 334) {
                return mapError("auth_login", userChallenge);
            }
            sendLine(writer, Base64.getEncoder().encodeToString(username.getBytes(StandardCharsets.UTF_8)));
            SmtpReply passChallenge = readReply(reader);
            if (passChallenge.code() != 334) {
                return mapError("auth_login_user", passChallenge);
            }
            sendLine(writer, Base64.getEncoder().encodeToString(password.getBytes(StandardCharsets.UTF_8)));
            SmtpReply authResult = readReply(reader);
            if (authResult.code() != 235) {
                return mapError("auth_login_pass", authResult);
            }
            return null;
        }

        // RFC 4954 AUTH PLAIN: base64("\0" + username + "\0" + password)
        String raw = "\u0000" + username + "\u0000" + password;
        String encoded = Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        sendLine(writer, "AUTH PLAIN " + encoded);
        SmtpReply authResult = readReply(reader);
        if (authResult.code() != 235) {
            return mapError("auth_plain", authResult);
        }
        return null;
    }

    private static void writeRfc5322Payload(
            BufferedWriter writer, SmtpMessage message, String messageId) throws IOException {
        String dateHeader = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC));
        String fromHeader = formatAddress(message.fromName(), message.fromAddress().trim());
        String subject = message.subject() == null ? "" : message.subject().trim();

        writer.write("Message-ID: " + messageId + "\r\n");
        writer.write("Date: " + dateHeader + "\r\n");
        writer.write("From: " + fromHeader + "\r\n");
        writer.write("To: <" + message.toAddress().trim() + ">\r\n");
        writer.write("Subject: " + subject + "\r\n");
        if (message.autoSubmitted() != null && !message.autoSubmitted().isBlank()) {
            writer.write("Auto-Submitted: " + message.autoSubmitted().trim() + "\r\n");
        }
        if (message.precedence() != null && !message.precedence().isBlank()) {
            writer.write("Precedence: " + message.precedence().trim() + "\r\n");
        }
        writer.write("MIME-Version: 1.0\r\n");
        writer.write("Content-Type: text/plain; charset=UTF-8\r\n");
        writer.write("Content-Transfer-Encoding: 8bit\r\n");
        writer.write("\r\n");

        String body = message.body() == null ? "" : message.body();
        String normalized = body.replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = normalized.split("\n", -1);
        for (String line : lines) {
            if (line.startsWith(".")) {
                writer.write('.');
            }
            writer.write(line);
            writer.write("\r\n");
        }
        writer.write(".\r\n");
        writer.flush();
    }

    private static String formatAddress(String displayName, String address) {
        if (displayName == null || displayName.isBlank()) {
            return "<" + address + ">";
        }
        String safeName = displayName.trim().replace("\\", "\\\\").replace("\"", "\\\"");
        return "\"" + safeName + "\" <" + address + ">";
    }

    private static void configureTls(SSLSocket socket) {
        SSLParameters params = socket.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        socket.setSSLParameters(params);
    }

    private static BufferedReader readerOf(Socket socket) throws IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
    }

    private static BufferedWriter writerOf(Socket socket) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
    }

    private static void sendLine(BufferedWriter writer, String line) throws IOException {
        writer.write(line);
        writer.write("\r\n");
        writer.flush();
    }

    private static void sendQuitQuietly(BufferedWriter writer) {
        try {
            sendLine(writer, "QUIT");
        } catch (IOException ignored) {
            // Best effort
        }
    }

    private static SmtpReply readReply(BufferedReader reader) throws IOException {
        List<String> lines = new ArrayList<>();
        int code = -1;
        while (true) {
            String line = reader.readLine();
            if (line == null) {
                throw new IOException("Unexpected EOF from SMTP server");
            }
            if (line.length() < 3) {
                throw new IOException("Malformed SMTP reply line");
            }
            code = Integer.parseInt(line.substring(0, 3));
            String rest = line.length() > 4 ? line.substring(4) : "";
            lines.add(rest);
            if (line.length() == 3 || line.charAt(3) == ' ') {
                break;
            }
        }
        return new SmtpReply(code, lines);
    }

    private static SmtpSendOutcome mapError(String stage, SmtpReply reply) {
        int code = reply.code();
        boolean retryable = code >= 400 && code < 500;
        String errorCode = retryable ? "smtp_4xx" : (code >= 500 ? "smtp_5xx" : "smtp_protocol_error");
        String summary = "SMTP " + stage + " rejected with code " + code;
        return SmtpSendOutcome.failure(code, errorCode, summary, retryable);
    }

    private static void validateNoCrLf(String value, String fieldName) {
        if (value == null) {
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\u0000') {
                throw new IllegalArgumentException(fieldName + " contains forbidden control characters");
            }
        }
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String norm = host.trim().toLowerCase(Locale.ROOT);
        return "127.0.0.1".equals(norm) || "::1".equals(norm) || "localhost".equals(norm);
    }

    private static String extractDomain(String email) {
        int at = email.indexOf('@');
        if (at > 0 && at + 1 < email.length()) {
            return email.substring(at + 1).trim();
        }
        return EHLO_DOMAIN;
    }

    private record SmtpReply(int code, List<String> lines) {

        boolean is2xx() {
            return code >= 200 && code < 300;
        }

        boolean hasCapability(String token) {
            String upper = token.toUpperCase(Locale.ROOT);
            for (String line : lines) {
                String norm = line.trim().toUpperCase(Locale.ROOT);
                if (norm.equals(upper) || norm.startsWith(upper + " ")) {
                    return true;
                }
            }
            return false;
        }

        boolean hasAuthMethod(String method) {
            String upper = method.toUpperCase(Locale.ROOT);
            for (String line : lines) {
                String norm = line.trim().toUpperCase(Locale.ROOT);
                if (norm.startsWith("AUTH ") || norm.startsWith("AUTH=")) {
                    for (String part : norm.substring(5).split("[\\s=]+")) {
                        if (upper.equals(part)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
    }
}
