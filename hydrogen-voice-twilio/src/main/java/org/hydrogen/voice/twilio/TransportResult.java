package org.hydrogen.voice.twilio;

public record TransportResult(
        boolean ok,
        String providerSid,
        String status,
        String errorCode,
        String errorMessage) {

    public static TransportResult success(String providerSid, String status) {
        return new TransportResult(true, providerSid, status, null, null);
    }

    public static TransportResult failure(String errorCode, String errorMessage) {
        return new TransportResult(false, null, "failed", errorCode, errorMessage);
    }
}
