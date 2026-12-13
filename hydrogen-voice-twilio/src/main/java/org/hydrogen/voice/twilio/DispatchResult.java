package org.hydrogen.voice.twilio;

import java.util.Objects;

public record DispatchResult(
        Status status,
        String normalizedDestination,
        String providerSid,
        String detail) {

    public enum Status {
        SENT,
        SUPPRESSED_STOP_OPT_OUT,
        DEFERRED_QUIET_HOURS,
        INVALID_DESTINATION,
        TRANSPORT_FAILED
    }

    public DispatchResult {
        Objects.requireNonNull(status, "status is required");
    }

    public static DispatchResult sent(String normalizedDestination, String providerSid) {
        return new DispatchResult(Status.SENT, normalizedDestination, providerSid, null);
    }

    public static DispatchResult suppressedStopOptOut(String normalizedDestination) {
        return new DispatchResult(
                Status.SUPPRESSED_STOP_OPT_OUT,
                normalizedDestination,
                null,
                "SMS suppressed due to active STOP opt-out for district");
    }

    public static DispatchResult deferredQuietHours(String normalizedDestination) {
        return new DispatchResult(
                Status.DEFERRED_QUIET_HOURS,
                normalizedDestination,
                null,
                "Outreach deferred during district quiet hours");
    }

    public static DispatchResult invalidDestination(String detail) {
        return new DispatchResult(Status.INVALID_DESTINATION, null, null, detail);
    }

    public static DispatchResult transportFailed(String normalizedDestination, String detail) {
        return new DispatchResult(Status.TRANSPORT_FAILED, normalizedDestination, null, detail);
    }
}
