package org.hydrogen.domain.kiosk;

import java.time.Instant;

/** Immutable DTOs for dedicated device-paired kiosk stations. Never expose token or PIN hashes. */
public final class KioskStationModels {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_PAIRED = "paired";
    public static final String STATUS_LOCKED = "locked";
    public static final String STATUS_REVOKED = "revoked";

    private KioskStationModels() {}

    public record KioskStationView(
            long id,
            long schoolId,
            String schoolName,
            String stationName,
            KioskMode mode,
            String roomLabel,
            String status,
            boolean hasExitPin,
            boolean hasActivePairingCode,
            Instant pairingCodeExpiresAt,
            Instant pairedAt,
            Instant lastSeenAt,
            String lastSeenIp,
            long createdByUserId,
            String createdByName,
            Instant createdAt) {

        public boolean isPaired() {
            return STATUS_PAIRED.equals(status);
        }

        public boolean isLocked() {
            return STATUS_LOCKED.equals(status);
        }

        public boolean isRevoked() {
            return STATUS_REVOKED.equals(status);
        }

        public String statusLabel() {
            return switch (status) {
                case STATUS_PAIRED -> "Paired";
                case STATUS_LOCKED -> "Paused";
                case STATUS_REVOKED -> "Revoked";
                default -> "Waiting to pair";
            };
        }
    }

    public record PairingCodeIssued(
            KioskStationView station,
            String formattedPairingCode,
            Instant expiresAt) {}

    public record PairedDeviceResult(
            KioskStationView station,
            String rawDeviceToken) {}

    public record ResolvedStation(
            long id,
            long schoolId,
            String schoolName,
            String districtName,
            String stationName,
            KioskMode mode,
            String roomLabel,
            String status,
            boolean hasExitPin,
            long createdByUserId) {

        public boolean isLocked() {
            return STATUS_LOCKED.equals(status);
        }

        public boolean isActive() {
            return STATUS_PAIRED.equals(status);
        }
    }
}
