package org.hydrogen.lms.canvas;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * SSRF-safe base URL and path-segment validator for Canvas LMS endpoints.
 *
 * <p>Enforces {@code https://} (with an explicit loopback-only test override), prohibits URL userinfo,
 * query strings, fragments, path traversal, obfuscated IPv4 encodings, and private, loopback, link-local,
 * unique-local, multicast, or cloud-metadata IP ranges ({@code 169.254.0.0/16}, {@code 10.0.0.0/8},
 * {@code 172.16.0.0/12}, {@code 192.168.0.0/16}, {@code 127.0.0.0/8}, {@code ::1}, {@code fc00::/7},
 * {@code fe80::/10}).
 */
public final class CanvasEndpointValidator {

    private static final Pattern SAFE_PATH_SEGMENT =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");
    private static final Pattern NUMERIC_OR_HEX_LABEL =
            Pattern.compile("^(?:[0-9]+|0[xX][0-9a-fA-F]+)$");
    private static final Pattern CANONICAL_DECIMAL_OCTET =
            Pattern.compile("^(?:0|[1-9][0-9]{0,2})$");

    private CanvasEndpointValidator() {}

    public static URI validateBaseUri(String rawUrl) {
        return validateBaseUri(parseUri(rawUrl), false);
    }

    public static URI validateBaseUri(URI uri) {
        return validateBaseUri(uri, false);
    }

    public static URI validateLoopbackTestUri(String rawUrl) {
        return validateBaseUri(parseUri(rawUrl), true);
    }

    public static URI validateLoopbackTestUri(URI uri) {
        return validateBaseUri(uri, true);
    }

    public static URI validateBaseUri(URI uri, boolean allowLoopbackHttp) {
        if (uri == null) {
            throw new IllegalArgumentException("Canvas base URL must not be null");
        }
        if (uri.getRawUserInfo() != null
                || (uri.getRawAuthority() != null && uri.getRawAuthority().contains("@"))) {
            throw new IllegalArgumentException("Canvas base URL must not contain userinfo credentials");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Canvas base URL must not contain query parameters or fragments");
        }

        String rawScheme = uri.getScheme();
        if (rawScheme == null || rawScheme.isBlank()) {
            throw new IllegalArgumentException("Canvas base URL must specify https:// scheme");
        }
        String scheme = rawScheme.toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !(allowLoopbackHttp && "http".equals(scheme))) {
            throw new IllegalArgumentException("Canvas base URL must use https://");
        }

        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw new IllegalArgumentException("Canvas base URL must contain a valid host");
        }

        boolean hostIsLoopback = validateHost(rawHost, allowLoopbackHttp);
        if ("http".equals(scheme) && (!allowLoopbackHttp || !hostIsLoopback)) {
            throw new IllegalArgumentException("Plain http:// is permitted only for loopback test endpoints");
        }

        int port = uri.getPort();
        if (port < -1 || port == 0 || port > 65535) {
            throw new IllegalArgumentException("Canvas base URL has an invalid port");
        }

        String normalizedPath = validateAndNormalizeBasePath(uri.getRawPath());
        try {
            return new URI(scheme, null, rawHost, port, normalizedPath, null, null);
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("Invalid Canvas base URL structure");
        }
    }

    /**
     * Validates a resolved {@link InetAddress} against SSRF blocklists before opening a socket.
     */
    public static void validateResolvedAddress(InetAddress address, boolean allowLoopback) {
        if (address == null) {
            throw new IllegalArgumentException("Resolved Canvas host address must not be null");
        }
        if (address instanceof Inet4Address ipv4) {
            validateIpv4Bytes(ipv4.getAddress(), allowLoopback);
        } else if (address instanceof Inet6Address ipv6) {
            validateIpv6Bytes(ipv6.getAddress(), allowLoopback);
        } else {
            throw new IllegalArgumentException("Unsupported IP address family for Canvas endpoint");
        }
    }

    /**
     * Checks that a reference identifier is safe to interpolate as a single URI path segment or JSON key
     * (strictly alphanumeric plus {@code . _ : -}, starting with alphanumeric, max 128 chars, never {@code ..}).
     */
    public static boolean isSafePathSegment(String segment) {
        if (segment == null || segment.isEmpty()) {
            return false;
        }
        return SAFE_PATH_SEGMENT.matcher(segment).matches() && !segment.contains("..");
    }

    public static void requireSafePathSegment(String segment, String fieldName) {
        if (!isSafePathSegment(segment)) {
            throw new IllegalArgumentException(
                    "Invalid " + fieldName + " format (path traversal or unsafe characters prohibited)");
        }
    }

    private static URI parseUri(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("Canvas base URL must not be blank");
        }
        String trimmed = rawUrl.trim();
        if (!trimmed.equals(rawUrl)) {
            throw new IllegalArgumentException("Canvas base URL must not have leading or trailing whitespace");
        }
        try {
            return new URI(trimmed);
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("Malformed Canvas base URL");
        }
    }

    /**
     * @return {@code true} if the host is an explicit loopback host/IP permitted by {@code allowLoopback}.
     */
    private static boolean validateHost(String rawHost, boolean allowLoopback) {
        if (rawHost.startsWith("[") && rawHost.endsWith("]")) {
            String inner = rawHost.substring(1, rawHost.length() - 1);
            if (inner.isEmpty() || inner.contains("%")) {
                throw new IllegalArgumentException("IPv6 zone identifiers or empty literals are prohibited");
            }
            InetAddress parsed;
            try {
                parsed = InetAddress.ofLiteral(inner);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("Invalid IPv6 literal in Canvas base URL");
            }
            validateResolvedAddress(parsed, allowLoopback);
            return parsed.isLoopbackAddress();
        }

        String host = stripTrailingDots(rawHost.toLowerCase(Locale.ROOT));
        if (host.isEmpty()) {
            throw new IllegalArgumentException("Canvas base URL host must not be empty");
        }

        if ("localhost".equals(host) || host.endsWith(".localhost")) {
            if (!allowLoopback) {
                throw new IllegalArgumentException(
                        "Canvas base URL rejects private, loopback, link-local, or metadata hosts");
            }
            return true;
        }

        if ("metadata.google.internal".equals(host)
                || host.endsWith(".internal")
                || host.endsWith(".local")) {
            throw new IllegalArgumentException(
                    "Canvas base URL rejects internal, private, link-local, or metadata hosts");
        }

        String[] labels = host.split("\\.", -1);
        boolean allNumericOrHex = true;
        for (String label : labels) {
            if (label.isEmpty()) {
                throw new IllegalArgumentException("Canvas base URL contains an empty hostname label");
            }
            if (!NUMERIC_OR_HEX_LABEL.matcher(label).matches()) {
                allNumericOrHex = false;
            }
        }

        if (allNumericOrHex) {
            if (labels.length != 4) {
                throw new IllegalArgumentException("Obfuscated IPv4 literal in Canvas base URL is prohibited");
            }
            byte[] octets = new byte[4];
            for (int i = 0; i < 4; i++) {
                String label = labels[i];
                if (!CANONICAL_DECIMAL_OCTET.matcher(label).matches()) {
                    throw new IllegalArgumentException("Non-canonical IPv4 octet in Canvas base URL is prohibited");
                }
                int value = Integer.parseInt(label);
                if (value < 0 || value > 255) {
                    throw new IllegalArgumentException("IPv4 octet out of range in Canvas base URL");
                }
                octets[i] = (byte) value;
            }
            InetAddress ipv4 = toInetAddress(octets);
            validateResolvedAddress(ipv4, allowLoopback);
            return ipv4.isLoopbackAddress();
        }

        return false;
    }

    private static void validateIpv4Bytes(byte[] b, boolean allowLoopback) {
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;

        if (b0 == 127) {
            if (!allowLoopback) {
                throw new IllegalArgumentException(
                        "Canvas base URL rejects private, loopback, link-local, or metadata IP ranges");
            }
            return;
        }

        boolean forbidden = b0 == 0 // 0.0.0.0/8
                || b0 == 10 // 10.0.0.0/8
                || (b0 == 100 && b1 >= 64 && b1 <= 127) // 100.64.0.0/10 CGNAT
                || (b0 == 169 && b1 == 254) // 169.254.0.0/16 link-local & cloud metadata (169.254.169.254)
                || (b0 == 172 && b1 >= 16 && b1 <= 31) // 172.16.0.0/12
                || (b0 == 192 && b1 == 168) // 192.168.0.0/16
                || (b0 == 198 && (b1 == 18 || b1 == 19)) // 198.18.0.0/15
                || b0 >= 224; // 224.0.0.0/4 multicast & 240.0.0.0/4 reserved/broadcast

        if (forbidden) {
            throw new IllegalArgumentException(
                    "Canvas base URL rejects private, loopback, link-local, or metadata IP ranges");
        }
    }

    private static void validateIpv6Bytes(byte[] b, boolean allowLoopback) {
        // Unspecified ::
        if (isAllZero(b, 0, 16)) {
            throw new IllegalArgumentException(
                    "Canvas base URL rejects unspecified, private, loopback, link-local, or metadata IP ranges");
        }
        // Loopback ::1
        if (isAllZero(b, 0, 15) && b[15] == 1) {
            if (!allowLoopback) {
                throw new IllegalArgumentException(
                        "Canvas base URL rejects private, loopback, link-local, or metadata IP ranges");
            }
            return;
        }
        // IPv4-mapped ::ffff:w.x.y.z, IPv4-compatible ::w.x.y.z, or NAT64 64:ff9b::w.x.y.z
        boolean ipv4Mapped = isAllZero(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
        boolean ipv4Compatible = isAllZero(b, 0, 12);
        boolean nat64 = (b[0] & 0xFF) == 0x00
                && (b[1] & 0xFF) == 0x64
                && (b[2] & 0xFF) == 0xFF
                && (b[3] & 0xFF) == 0x9B
                && isAllZero(b, 4, 12);
        if (ipv4Mapped || ipv4Compatible || nat64) {
            byte[] embeddedV4 = new byte[] {b[12], b[13], b[14], b[15]};
            // Note: embedded 127.x via IPv6 mapping is never treated as a clean loopback test override
            validateIpv4Bytes(embeddedV4, false);
            return;
        }

        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        boolean ula = (b0 & 0xFE) == 0xFC; // fc00::/7 (includes fd00:ec2::254 metadata)
        boolean linkLocal = b0 == 0xFE && (b1 & 0xC0) == 0x80; // fe80::/10
        boolean siteLocal = b0 == 0xFE && (b1 & 0xC0) == 0xC0; // fec0::/10
        boolean multicast = b0 == 0xFF; // ff00::/8
        if (ula || linkLocal || siteLocal || multicast) {
            throw new IllegalArgumentException(
                    "Canvas base URL rejects private, loopback, link-local, or metadata IPv6 ranges");
        }
    }

    private static boolean isAllZero(byte[] bytes, int fromInclusive, int toExclusive) {
        for (int i = fromInclusive; i < toExclusive; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static InetAddress toInetAddress(byte[] octets) {
        try {
            return InetAddress.getByAddress(octets);
        } catch (UnknownHostException ex) {
            throw new IllegalArgumentException("Invalid IP literal");
        }
    }

    private static String stripTrailingDots(String host) {
        int end = host.length();
        while (end > 0 && host.charAt(end - 1) == '.') {
            end--;
        }
        return host.substring(0, end);
    }

    private static String validateAndNormalizeBasePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || "/".equals(rawPath)) {
            return "";
        }
        if (rawPath.contains("\\") || rawPath.contains("%") || rawPath.contains("//")) {
            throw new IllegalArgumentException("Canvas base URL path contains prohibited characters");
        }
        String[] segments = rawPath.split("/", -1);
        for (String seg : segments) {
            if (".".equals(seg) || "..".equals(seg) || seg.contains("..")) {
                throw new IllegalArgumentException("Canvas base URL path must not contain traversal segments");
            }
        }
        String normalized = rawPath.endsWith("/") ? rawPath.substring(0, rawPath.length() - 1) : rawPath;
        return normalized;
    }
}
