package org.hydrogen.lms.canvas;

import java.net.URI;
import java.util.Objects;

/**
 * Verified Canvas LMS endpoint configuration with SSRF-validated base URI and redacted API bearer token.
 */
public final class CanvasConfig {

    private final URI baseUri;
    private final String bearerToken;
    private final CanvasRetryPolicy retryPolicy;
    private final boolean loopbackTestMode;

    public CanvasConfig(String baseUrl, String bearerToken) {
        this(CanvasEndpointValidator.validateBaseUri(baseUrl), bearerToken, CanvasRetryPolicy.DEFAULT, false);
    }

    public CanvasConfig(URI baseUri, String bearerToken) {
        this(baseUri, bearerToken, CanvasRetryPolicy.DEFAULT, false);
    }

    public CanvasConfig(URI baseUri, String bearerToken, CanvasRetryPolicy retryPolicy) {
        this(baseUri, bearerToken, retryPolicy, false);
    }

    /**
     * Explicit test-only constructor permitting {@code http://127.0.0.1} / {@code ::1} / {@code localhost}
     * when {@code allowLoopbackForTesting} is {@code true}. Private/link-local/metadata IP ranges and
     * userinfo URLs remain strictly rejected even when {@code allowLoopbackForTesting} is enabled.
     */
    public CanvasConfig(
            URI baseUri,
            String bearerToken,
            CanvasRetryPolicy retryPolicy,
            boolean allowLoopbackForTesting) {
        this.baseUri = CanvasEndpointValidator.validateBaseUri(baseUri, allowLoopbackForTesting);
        this.bearerToken = validateToken(bearerToken);
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy");
        this.loopbackTestMode = allowLoopbackForTesting;
    }

    public static CanvasConfig forLoopbackTesting(URI loopbackBaseUri, String bearerToken) {
        return new CanvasConfig(loopbackBaseUri, bearerToken, CanvasRetryPolicy.DEFAULT, true);
    }

    public URI baseUri() {
        return baseUri;
    }

    public CanvasRetryPolicy retryPolicy() {
        return retryPolicy;
    }

    public boolean isLoopbackTestMode() {
        return loopbackTestMode;
    }

    String bearerToken() {
        return bearerToken;
    }

    private static String validateToken(String token) {
        if (token == null) {
            throw new IllegalArgumentException("Canvas bearerToken must not be null");
        }
        String trimmed = token.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Canvas bearerToken must not be blank");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                throw new IllegalArgumentException(
                        "Canvas bearerToken must not contain whitespace or control characters");
            }
        }
        return trimmed;
    }

    @Override
    public String toString() {
        return "CanvasConfig[baseUri=" + baseUri
                + ", bearerToken=[REDACTED]"
                + ", retryPolicy=" + retryPolicy
                + ", loopbackTestMode=" + loopbackTestMode + "]";
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof CanvasConfig other)) {
            return false;
        }
        return loopbackTestMode == other.loopbackTestMode
                && baseUri.equals(other.baseUri)
                && bearerToken.equals(other.bearerToken)
                && retryPolicy.equals(other.retryPolicy);
    }

    @Override
    public int hashCode() {
        return Objects.hash(baseUri, bearerToken, retryPolicy, loopbackTestMode);
    }
}
