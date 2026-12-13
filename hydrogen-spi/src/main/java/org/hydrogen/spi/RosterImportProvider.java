package org.hydrogen.spi;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Imports a roster from a vendor (Clever, OneRoster, Edlink, ...). Vendor SDKs stay inside the connector JAR. */
public interface RosterImportProvider extends SpiComponent {

    /** Stable id, e.g. {@code oneroster}. */
    String providerId();

    /** Fetches the current roster snapshot using vendor settings the host decrypted for this district. */
    RosterSnapshot fetch(Map<String, String> settings);

    /** One imported row; {@code kind} is {@code student}, {@code staff}, {@code section}, {@code enrollment}, ... */
    record RosterRecord(String kind, Map<String, String> fields) {
        public RosterRecord {
            Objects.requireNonNull(kind, "kind");
            fields = Map.copyOf(fields);
        }
    }

    record RosterSnapshot(List<RosterRecord> records) {
        public RosterSnapshot {
            records = List.copyOf(records);
        }
    }
}
