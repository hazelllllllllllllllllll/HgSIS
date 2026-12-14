package org.hydrogen.spi.transportation;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.hydrogen.spi.SpiComponent;

/**
 * Pure transport SPI seam for optional signed routing-vendor SFTP or API plugins (e.g., Tyler Traversa SFTP,
 * Wayne RESA Polyplot SFTP, Transfinder API). Core operates standalone via browser CSV upload/download with
 * zero SSH/SFTP/vendor SDK dependencies.
 */
public interface TransportationSyncTransportProvider extends SpiComponent {

    record TransportResult(boolean ok, String remotePath, String message, Instant completedAt) {}

    record PulledFile(String fileName, byte[] content, Instant pulledAt) {

        public PulledFile {
            content = content == null ? new byte[0] : content.clone();
        }

        @Override
        public byte[] content() {
            return content.clone();
        }
    }

    record ConnectionCheckResult(boolean ok, String message, Instant checkedAt) {}

    /** Stable identifier for this transport provider (e.g., {@code sftp-key-auth}, {@code traversa-sftp}). */
    String providerId();

    /** Pushes an outbound student export CSV file to the configured routing partner destination. */
    TransportResult pushExport(Map<String, String> decryptedSettings, String fileName, byte[] csvContent);

    /** Pulls the newest inbound route/stop assignment CSV from the configured routing partner, if available. */
    Optional<PulledFile> pullLatestAssignments(Map<String, String> decryptedSettings);

    /** Verifies connectivity and credentials without mutating remote files. */
    ConnectionCheckResult testConnection(Map<String, String> decryptedSettings);
}
