package org.hydrogen.loadtest;

import java.net.http.HttpRequest;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Optional credentials attached to every request: none, a bearer token, or a session cookie. The
 * secret comes from a {@link Supplier} so it can be read from the environment (or rotated) and is
 * never printed: {@link #toString()} and {@link #describe()} redact it.
 */
public final class CredentialProvider {

    private static final Pattern COOKIE_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]+");

    public enum Kind {
        NONE,
        BEARER,
        SESSION_COOKIE
    }

    private static final CredentialProvider NONE = new CredentialProvider(Kind.NONE, null, () -> null);

    private final Kind kind;
    private final String cookieName;
    private final Supplier<String> secret;

    private CredentialProvider(Kind kind, String cookieName, Supplier<String> secret) {
        this.kind = kind;
        this.cookieName = cookieName;
        this.secret = secret;
    }

    public static CredentialProvider none() {
        return NONE;
    }

    public static CredentialProvider bearer(Supplier<String> token) {
        return new CredentialProvider(Kind.BEARER, null, Objects.requireNonNull(token, "token"));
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
        return new CredentialProvider(Kind.SESSION_COOKIE, name, Objects.requireNonNull(value, "value"));
    }

    public static CredentialProvider sessionCookie(String name, String value) {
        requireSecret(value, "session cookie value");
        return sessionCookie(name, () -> value);
    }

    public Kind kind() {
        return kind;
    }

    /** The current secret, for redaction only; {@code null} when there is none. */
    String currentSecret() {
        return kind == Kind.NONE ? null : secret.get();
    }

    void apply(HttpRequest.Builder builder) {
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
        return switch (kind) {
            case NONE -> "none";
            case BEARER -> "bearer [REDACTED]";
            case SESSION_COOKIE -> "cookie " + cookieName + "=[REDACTED]";
        };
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
