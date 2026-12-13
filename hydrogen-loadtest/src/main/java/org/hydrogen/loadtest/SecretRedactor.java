package org.hydrogen.loadtest;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.regex.Pattern;

/**
 * Scrubs credentials, bearer tokens, cookies, URI userinfo, and sensitive query parameters so
 * secrets never leak into benchmark reports, diagnostic logs, or exception messages.
 */
public final class SecretRedactor {

    private static final Pattern AUTH_SCHEME_PATTERN = Pattern.compile(
            "(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern HEADER_SECRET_PATTERN = Pattern.compile(
            "(?i)\\b(Authorization|Cookie|Set-Cookie|X-Api-Key)\\s*:\\s*[^\\r\\n]+");
    private static final Pattern QUERY_SECRET_PATTERN = Pattern.compile(
            "(?i)([?&](?:token|access_token|auth|password|passwd|secret|api_key|apikey|key)=)[^&\\s\"']+");
    private static final Pattern URI_USERINFO_PATTERN = Pattern.compile(
            "(?i)(https?://)[^/@\\s]+@");

    private SecretRedactor() {}

    public static String sanitizeUri(URI uri) {
        if (uri == null) {
            return "";
        }
        try {
            URI stripped = new URI(
                    uri.getScheme(),
                    null, // strip userInfo (user:password)
                    uri.getHost(),
                    uri.getPort(),
                    uri.getPath(),
                    null, // strip query parameters from base URL summary
                    null);
            return stripped.toString();
        } catch (URISyntaxException e) {
            return redact(uri.toString(), (String) null);
        }
    }

    public static String redact(String raw, String explicitSecret) {
        return redact(raw, explicitSecret == null ? java.util.List.of() : java.util.List.of(explicitSecret));
    }

    /** Redacts each of {@code explicitSecrets} (nulls and blanks ignored) and every known secret pattern. */
    public static String redact(String raw, java.util.Collection<String> explicitSecrets) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String sanitized = raw;
        for (String secret : explicitSecrets) {
            if (secret != null && !secret.isBlank()) {
                sanitized = sanitized.replace(secret, "[REDACTED]");
            }
        }
        sanitized = URI_USERINFO_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]@");
        sanitized = AUTH_SCHEME_PATTERN.matcher(sanitized).replaceAll("$1 [REDACTED]");
        sanitized = HEADER_SECRET_PATTERN.matcher(sanitized).replaceAll("$1: [REDACTED]");
        sanitized = QUERY_SECRET_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]");
        return sanitized;
    }
}
