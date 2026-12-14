package org.hydrogen.hub.ingest;

/**
 * Thrown when inbound snapshot authentication fails (missing/malformed HMAC headers, bad
 * signature, replay timestamp outside window, unconfigured secret, unknown/inactive district, or
 * district header/body mismatch). Mapped to HTTP {@code 401 Unauthorized}.
 */
public final class CountyIngestAuthException extends RuntimeException {

    private final String reason;

    public CountyIngestAuthException(String reason) {
        super("Unauthorized snapshot ingest request");
        this.reason = reason;
    }

    /** Internal diagnostic reason for server-side logging (never returned verbatim to callers). */
    public String reason() {
        return reason;
    }
}
