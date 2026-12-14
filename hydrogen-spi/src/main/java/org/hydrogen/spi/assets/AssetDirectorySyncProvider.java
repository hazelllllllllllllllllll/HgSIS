package org.hydrogen.spi.assets;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.hydrogen.spi.SpiComponent;

/**
 * Pure-Java SPI seam for optional signed MDM and directory sync plugins (Google Admin Console,
 * Apple School Manager / Jamf Pro, Microsoft Intune, or custom inventory connectors).
 *
 * <p>Zero Spring, JDBC, Servlet, or vendor SDK dependencies so {@code hydrogen-spi} preserves its
 * strict architecture boundary while core works standalone via built-in CSV import/export.
 */
public interface AssetDirectorySyncProvider extends SpiComponent {

    enum MdmPlatform {
        GOOGLE_ADMIN,
        APPLE_SCHOOL_MANAGER,
        JAMF_PRO,
        MICROSOFT_INTUNE,
        GENERIC_CSV
    }

    enum MdmDeviceAction {
        DISABLE,
        REENABLE,
        DEPROVISION_CHECK
    }

    record MdmDeviceRecord(
            String externalDeviceId,
            String serialNumber,
            String assetTag,
            String modelName,
            String osVersion,
            Instant lastSeenAt,
            String orgUnitPath,
            String mdmStatus,
            String annotatedUserEmail,
            String annotatedLocation,
            Map<String, String> extraAttributes) {

        public MdmDeviceRecord {
            extraAttributes = extraAttributes == null ? Map.of() : Map.copyOf(extraAttributes);
        }
    }

    record MdmSyncPage(
            List<MdmDeviceRecord> devices,
            Optional<String> nextPageToken,
            Instant syncedAt) {

        public MdmSyncPage {
            devices = devices == null ? List.of() : List.copyOf(devices);
            nextPageToken = nextPageToken == null ? Optional.empty() : nextPageToken;
            syncedAt = Objects.requireNonNull(syncedAt, "syncedAt");
        }
    }

    record MdmActionResult(
            boolean accepted,
            String providerReferenceId,
            String statusCode,
            String message,
            Instant executedAt) {

        public MdmActionResult {
            executedAt = Objects.requireNonNull(executedAt, "executedAt");
        }
    }

    record MdmConnectionCheck(boolean ok, String summary, Instant checkedAt) {

        public MdmConnectionCheck {
            checkedAt = Objects.requireNonNull(checkedAt, "checkedAt");
        }
    }

    /** Stable identifier for this directory sync provider (e.g., {@code google-admin-api}). */
    String providerId();

    /** Target MDM platform handled by this provider. */
    MdmPlatform platform();

    /** Verifies credentials and connectivity without mutating remote directory state. */
    MdmConnectionCheck testConnection(Map<String, String> decryptedCredentials, Map<String, String> options);

    /** Pulls one page of managed device telemetry records from the remote directory. */
    MdmSyncPage pullDevices(
            Map<String, String> decryptedCredentials,
            Map<String, String> options,
            Optional<String> pageToken,
            Optional<Instant> modifiedSince);

    /** Whether this provider implements remote device actions (such as disable on stolen). */
    default boolean supportsDeviceActions() {
        return false;
    }

    /** Executes an optional remote device action (e.g., disable on lost/stolen). */
    default MdmActionResult executeDeviceAction(
            Map<String, String> decryptedCredentials,
            Map<String, String> options,
            String externalDeviceId,
            String serialNumber,
            MdmDeviceAction action,
            String reason) {
        return new MdmActionResult(
                false,
                null,
                "UNSUPPORTED",
                "Remote device actions are not enabled on provider " + providerId(),
                Instant.now());
    }
}
