package org.hydrogen.spi;

import java.nio.file.Path;

/**
 * A plugin JAR was refused. Thrown BEFORE any class of the JAR is loaded; startup must treat it as fatal
 * (fail-closed) rather than silently continuing without the plugin.
 */
public final class PluginSecurityException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** Why the JAR was refused. */
    public enum Reason {
        /** No signature, or at least one entry (including one appended after signing) is not covered by it. */
        UNSIGNED,
        /** Signature present but the content no longer matches it, or the archive is corrupt. */
        TAMPERED,
        /** Validly signed, but by a key this installation does not trust (and the JAR is not allowlisted). */
        UNTRUSTED_SIGNER,
        /** A signer certificate is expired or not yet valid. */
        EXPIRED_CERTIFICATE,
        /** The file could not be read at all. */
        UNREADABLE
    }

    private final transient Path jar;
    private final Reason reason;

    public PluginSecurityException(Path jar, Reason reason, String detail, Throwable cause) {
        super("Refused plugin '" + jar.getFileName() + "': " + reason + " - " + detail, cause);
        this.jar = jar;
        this.reason = reason;
    }

    public PluginSecurityException(Path jar, Reason reason, String detail) {
        this(jar, reason, detail, null);
    }

    /** The refused JAR as the operator placed it. */
    public Path jar() {
        return jar;
    }

    public Reason reason() {
        return reason;
    }
}
