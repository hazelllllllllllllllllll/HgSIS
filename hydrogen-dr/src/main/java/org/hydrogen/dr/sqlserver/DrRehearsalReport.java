package org.hydrogen.dr.sqlserver;

import java.time.Instant;
import java.util.List;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Structured outcome of one backup + restore rehearsal. Holds names, sizes and check results only:
 * no JDBC URL, credential or row data. JSON-serializable with Jackson 3.
 *
 * @param backupPath                 where the rehearsal .bak was written on the SQL Server host (null if none)
 * @param backupFileDeleted          true only when this run deleted its .bak and confirmed it is gone
 * @param backupFileLeftAt           non-null when a .bak this run wrote is still on the server: it holds the
 *                                   district's data unencrypted (unless a certificate was configured) and must
 *                                   be deleted or secured by hand
 * @param rehearsalDatabaseDropped   true only when this run dropped the rehearsal database
 * @param rehearsalDatabaseLeftInPlace true when a database with the rehearsal name still exists afterwards
 * @param rehearsalDatabaseLeftInPlaceReason why it was left (not provably created by this run, or the drop failed)
 */
public record DrRehearsalReport(
        String districtDatabase,
        String rehearsalDatabase,
        String backupPath,
        boolean backupFileDeleted,
        String backupFileLeftAt,
        Status status,
        boolean rehearsalDatabaseDropped,
        boolean rehearsalDatabaseLeftInPlace,
        String rehearsalDatabaseLeftInPlaceReason,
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

    /**
     * What msdb recorded about the backup: proof it was COPY_ONLY with a checksum, the only backup set in its
     * file ({@code position == 1}), and whether it was encrypted.
     */
    public record BackupInfo(boolean copyOnly, boolean hasChecksums, boolean compressed,
            long backupSizeBytes, long compressedSizeBytes, boolean verifyOnlyPassed, int position,
            boolean encrypted) {}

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
