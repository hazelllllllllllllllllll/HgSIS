package org.hydrogen.dr.sqlserver;

import java.time.Instant;
import java.util.List;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Structured outcome of one backup + restore rehearsal. Holds names, sizes and check results only:
 * no JDBC URL, credential or row data. JSON-serializable with Jackson 3.
 */
public record DrRehearsalReport(
        String districtDatabase,
        String rehearsalDatabase,
        String backupPath,
        Status status,
        boolean rehearsalDatabaseDropped,
        Instant startedAt,
        Instant finishedAt,
        long durationMillis,
        BackupInfo backup,
        List<BackupFile> files,
        List<Check> checks) {

    private static final JsonMapper MAPPER =
            JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

    public enum Status { PASSED, PASSED_WITH_WARNINGS, FAILED }

    public enum Outcome { PASS, WARN, FAIL }

    /** What msdb recorded about the backup, proof it was COPY_ONLY with a checksum. */
    public record BackupInfo(boolean copyOnly, boolean hasChecksums, boolean compressed,
            long backupSizeBytes, long compressedSizeBytes, boolean verifyOnlyPassed) {}

    public record BackupFile(String logicalName, String type) {}

    public record Check(String name, Outcome outcome, String detail) {}

    public boolean passed() {
        return status != Status.FAILED;
    }

    public Check check(String name) {
        return checks.stream().filter(c -> c.name().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No check named " + name));
    }

    public String toJson() {
        return MAPPER.writeValueAsString(this);
    }
}
