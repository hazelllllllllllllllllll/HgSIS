package org.hydrogen.ai.bedrock.transport;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-JDK AWS Signature Version 4 (SigV4) request signer for Amazon Bedrock Runtime.
 * Zero AWS SDK dependencies; uses {@code javax.crypto.Mac} ({@code HmacSHA256}) and {@code SHA-256}.
 */
public final class AwsSigV4Signer {

    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final DateTimeFormatter AMZ_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private static final HexFormat HEX = HexFormat.of();

    private final Clock clock;

    public AwsSigV4Signer() {
        this(Clock.systemUTC());
    }

    public AwsSigV4Signer(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public Map<String, String> sign(
            String method,
            URI uri,
            String contentType,
            String body,
            String region,
            String service,
            AwsCredentials credentials) {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(uri, "uri");
        Objects.requireNonNull(region, "region");
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(credentials, "credentials");

        Instant now = clock.instant();
        String amzDate = AMZ_DATE_FMT.format(now);
        String dateStamp = DATE_STAMP_FMT.format(now);
        String payloadHash = sha256Hex(body == null ? "" : body);

        String host = hostHeader(uri);
        TreeMap<String, String> canonicalHeaders = new TreeMap<>();
        if (contentType != null && !contentType.isBlank()) {
            canonicalHeaders.put("content-type", contentType.trim());
        }
        canonicalHeaders.put("host", host);
        canonicalHeaders.put("x-amz-content-sha256", payloadHash);
        canonicalHeaders.put("x-amz-date", amzDate);
        if (credentials.sessionToken() != null) {
            canonicalHeaders.put("x-amz-security-token", credentials.sessionToken());
        }

        StringBuilder canonicalHeadersBuf = new StringBuilder();
        StringBuilder signedHeadersBuf = new StringBuilder();
        for (Map.Entry<String, String> entry : canonicalHeaders.entrySet()) {
            canonicalHeadersBuf.append(entry.getKey()).append(':').append(entry.getValue()).append('\n');
            if (!signedHeadersBuf.isEmpty()) {
                signedHeadersBuf.append(';');
            }
            signedHeadersBuf.append(entry.getKey());
        }
        String signedHeaders = signedHeadersBuf.toString();

        String canonicalUri = canonicalizePath(uri.getRawPath());
        String canonicalQuery = canonicalizeQuery(uri.getRawQuery());
        String canonicalRequest = method.toUpperCase(java.util.Locale.ROOT) + '\n'
                + canonicalUri + '\n'
                + canonicalQuery + '\n'
                + canonicalHeadersBuf + '\n'
                + signedHeaders + '\n'
                + payloadHash;

        String credentialScope = dateStamp + "/" + region + "/" + service + "/aws4_request";
        String stringToSign = ALGORITHM + '\n'
                + amzDate + '\n'
                + credentialScope + '\n'
                + sha256Hex(canonicalRequest);

        byte[] signingKey = deriveSigningKey(credentials.secretAccessKey(), dateStamp, region, service);
        String signature = HEX.formatHex(hmacSha256(signingKey, stringToSign));

        String authorization = ALGORITHM
                + " Credential=" + credentials.accessKeyId() + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaders
                + ", Signature=" + signature;

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", authorization);
        headers.put("X-Amz-Date", amzDate);
        headers.put("X-Amz-Content-Sha256", payloadHash);
        if (credentials.sessionToken() != null) {
            headers.put("X-Amz-Security-Token", credentials.sessionToken());
        }
        return headers;
    }

    private static String hostHeader(URI uri) {
        int port = uri.getPort();
        boolean defaultPort = port < 0
                || ("https".equalsIgnoreCase(uri.getScheme()) && port == 443)
                || ("http".equalsIgnoreCase(uri.getScheme()) && port == 80);
        return defaultPort ? uri.getHost() : uri.getHost() + ":" + port;
    }

    /** SigV4 canonical URI: encode each path segment (non-S3 double-encodes '%' from rawPath). */
    private static String canonicalizePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        StringBuilder out = new StringBuilder(rawPath.length() + 8);
        for (int i = 0; i < rawPath.length(); i++) {
            char c = rawPath.charAt(i);
            if (c == '/' || isUnreserved(c)) {
                out.append(c);
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                for (byte b : utf8) {
                    out.append('%');
                    out.append(Character.toUpperCase(Character.forDigit((b >> 4) & 0xF, 16)));
                    out.append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
                }
            }
        }
        return out.toString();
    }

    private static boolean isUnreserved(char c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '-' || c == '_' || c == '.' || c == '~';
    }

    /** SigV4 canonical query string: decode, RFC-3986 encode, and sort by (key, value). */
    private static String canonicalizeQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        String[] parts = rawQuery.split("&", -1);
        List<String[]> pairs = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            String rawKey = eq >= 0 ? part.substring(0, eq) : part;
            String rawVal = eq >= 0 ? part.substring(eq + 1) : "";
            String encKey = rfc3986Encode(URLDecoder.decode(rawKey.replace("+", "%2B"), StandardCharsets.UTF_8));
            String encVal = rfc3986Encode(URLDecoder.decode(rawVal.replace("+", "%2B"), StandardCharsets.UTF_8));
            pairs.add(new String[] {encKey, encVal});
        }
        pairs.sort(Comparator.comparing((String[] p) -> p[0]).thenComparing(p -> p[1]));
        StringBuilder out = new StringBuilder(rawQuery.length() + 8);
        for (int i = 0; i < pairs.size(); i++) {
            if (i > 0) {
                out.append('&');
            }
            out.append(pairs.get(i)[0]).append('=').append(pairs.get(i)[1]);
        }
        return out.toString();
    }

    private static String rfc3986Encode(String value) {
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(utf8.length + 8);
        for (byte b : utf8) {
            char c = (char) (b & 0xFF);
            if (isUnreserved(c)) {
                out.append(c);
            } else {
                out.append('%');
                out.append(Character.toUpperCase(Character.forDigit((b >> 4) & 0xF, 16)));
                out.append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
            }
        }
        return out.toString();
    }

    private static byte[] deriveSigningKey(String secretKey, String dateStamp, String region, String service) {
        byte[] kSecret = ("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8);
        byte[] kDate = hmacSha256(kSecret, dateStamp);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, service);
        return hmacSha256(kService, "aws4_request");
    }

    private static byte[] hmacSha256(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(key, HMAC_SHA256));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private static String sha256Hex(String data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
