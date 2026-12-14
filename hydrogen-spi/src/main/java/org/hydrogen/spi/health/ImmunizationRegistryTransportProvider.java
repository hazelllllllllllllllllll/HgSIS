package org.hydrogen.spi.health;

import java.time.Instant;
import org.hydrogen.spi.SpiComponent;

/**
 * Future transport seam for signed live registry plugins (e.g., HL7 v2.5.1 QBP/RSP/VXU over MLLP/VPN).
 * Not implemented in v1; core uses file-based export/import codecs on {@link ImmunizationCompliancePack}.
 */
public interface ImmunizationRegistryTransportProvider extends SpiComponent {

    record RegistryQueryReceipt(String correlationId, String registryStudentId, String statusCode, Instant queriedAt) {}

    record RegistrySubmitReceipt(String correlationId, int acceptedCount, int rejectedCount, Instant submittedAt) {}

    String transportId();

    RegistryQueryReceipt queryStudent(String districtSlug, String stateStudentId, String lastName, String firstName);

    RegistrySubmitReceipt submitRoster(String districtSlug, String formatId, byte[] payload);
}
