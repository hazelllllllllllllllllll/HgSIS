package org.hydrogen.loadtest;

import java.net.http.HttpRequest;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Optional credentials attached to every request: none, a bearer token, or a session cookie, plus an
 * optional CSRF token sent as a header on unsafe (POST) requests only. A run has either one shared
 * provider or one per district ({@link LoadTestConfig#credentialsFor}); Hydrogen sessions only exist on
 * their own district's hosts, so live multi-district runs need one per district. Secrets come from a {@link Supplier} so they can be read from the environment (or
 * rotated) and are never printed: {@link #toString()} and {@link #describe()} redact them.
 */
public final class CredentialProvider {

    private static final Pattern COOKIE_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]+");

    public enum Kind {
        NONE,
        BEARER,
        SESSION_COOKIE
    }

    /** Hydrogen's CSRF header ({@code SessionCsrfTokenRepository.HEADER} in {@code hydrogen-web}). */
    public static final String DEFAULT_CSRF_HEADER = "X-CSRF-TOKEN";
    private static final Pattern HEADER_NAME = COOKIE_NAME;

    private static final CredentialProvider NONE = new CredentialProvider(Kind.NONE, null, () -> null, null, null);

    private final Kind kind;
    private final String cookieName;
    private final Supplier<String> secret;
    private final String csrfHeader;
    private final Supplier<String> csrfToken;

    private CredentialProvider(Kind kind, String cookieName, Supplier<String> secret, String csrfHeader,
            Supplier<String> csrfToken) {
        this.kind = kind;
        this.cookieName = cookieName;
        this.secret = secret;
        this.csrfHeader = csrfHeader;
        this.csrfToken = csrfToken;
    }

    /** A copy that also sends {@code header: token} on POST requests. */
    public CredentialProvider withCsrfToken(String header, Supplier<String> token) {
        Objects.requireNonNull(header, "header");
        if (!HEADER_NAME.matcher(header).matches()) {
            throw new IllegalArgumentException("invalid CSRF header name");
        }
        return new CredentialProvider(kind, cookieName, secret, header, Objects.requireNonNull(token, "token"));
    }

    public static CredentialProvider none() {
        return NONE;
    }

    public static CredentialProvider bearer(Supplier<String> token) {
        return new CredentialProvider(Kind.BEARER, null, Objects.requireNonNull(token, "token"), null, null);
    }

    public static CredentialProvider bearer(String token) {
        requireSecret(token, "bearer token");
        return bearer(() -> token);
    }

    public static CredentialProvider sessionCookie(String name, Supplier<String> value) {
        Objects.requireNonNull(name, "name");
        if (!COOKIE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("invalid session cookie name");
        }
        return new CredentialProvider(Kind.SESSION_COOKIE, name, Objects.requireNonNull(value, "value"), null, null);
    }

    public static CredentialProvider sessionCookie(String name, String value) {
        requireSecret(value, "session cookie value");
        return sessionCookie(name, () -> value);
    }

    public Kind kind() {
        return kind;
    }

    /** The current secret, for redaction only; {@code null} when there is none. */
    public String currentSecret() {
        return kind == Kind.NONE ? null : secret.get();
    }

    /** Every secret as it is right now (credential and CSRF token), for redaction only. */
    public java.util.List<String> currentSecrets() {
        java.util.List<String> out = new java.util.ArrayList<>(2);
        String credential = currentSecret();
        if (credential != null) {
            out.add(credential);
        }
        if (csrfToken != null && csrfToken.get() != null) {
            out.add(csrfToken.get());
        }
        return out;
    }

    void apply(HttpRequest.Builder builder) {
        apply(builder, false);
    }

    /** Attaches the credential, and the CSRF token too when {@code unsafeMethod}. */
    void apply(HttpRequest.Builder builder, boolean unsafeMethod) {
        if (unsafeMethod && csrfToken != null) {
            builder.header(csrfHeader, requireSecret(csrfToken.get(), "CSRF token"));
        }
        switch (kind) {
            case NONE -> {
                // nothing to attach
            }
            case BEARER -> builder.header("Authorization", "Bearer " + requireSecret(secret.get(), "bearer token"));
            case SESSION_COOKIE -> builder.header(
                    "Cookie", cookieName + "=" + requireSecret(secret.get(), "session cookie value"));
        }
    }

    /** A safe description such as {@code bearer [REDACTED]} or {@code cookie SESSION=[REDACTED]}. */
    public String describe() {
        String credential = switch (kind) {
            case NONE -> "none";
            case BEARER -> "bearer [REDACTED]";
            case SESSION_COOKIE -> "cookie " + cookieName + "=[REDACTED]";
        };
        return csrfToken == null ? credential : credential + ", csrf " + csrfHeader + "=[REDACTED]";
    }

    @Override
    public String toString() {
        return "CredentialProvider[" + describe() + "]";
    }

    private static String requireSecret(String value, String what) {
        if (value == null || value.isBlank() || value.chars().anyMatch(c -> c == '\r' || c == '\n')) {
            throw new IllegalArgumentException(what + " must be non-empty and single-line");
        }
        return value;
    }
}
