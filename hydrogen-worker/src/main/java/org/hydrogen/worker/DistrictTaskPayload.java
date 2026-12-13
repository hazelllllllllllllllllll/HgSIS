package org.hydrogen.worker;

/**
 * What every district job carries: the district it is for, and the job's own data as a JSON string.
 *
 * <p>{@code districtSlug} is never blank, whether the payload is built in code or read back from the
 * database. A null {@code dataJson} becomes {@code "{}"}.
 */
public record DistrictTaskPayload(String districtSlug, String dataJson) {

    public DistrictTaskPayload {
        if (districtSlug == null || districtSlug.isBlank()) {
            throw new IllegalArgumentException("A district task needs a non-blank districtSlug");
        }
        if (dataJson == null) {
            dataJson = "{}";
        }
    }
}
