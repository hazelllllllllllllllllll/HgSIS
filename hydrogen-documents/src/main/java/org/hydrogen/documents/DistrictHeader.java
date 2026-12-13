package org.hydrogen.documents;

import java.util.Objects;

/**
 * Immutable district and school masthead printed at the top of official and unofficial documents.
 */
public record DistrictHeader(
        String districtName,
        String stateDistrictCode,
        String schoolName,
        String buildingCode,
        String schoolAddress,
        String schoolPhone
) {
    public DistrictHeader {
        Objects.requireNonNull(districtName, "districtName");
        if (districtName.isBlank()) {
            throw new IllegalArgumentException("districtName must not be blank");
        }
        schoolName = schoolName == null ? "" : schoolName;
        stateDistrictCode = stateDistrictCode == null ? "" : stateDistrictCode;
        buildingCode = buildingCode == null ? "" : buildingCode;
        schoolAddress = schoolAddress == null ? "" : schoolAddress;
        schoolPhone = schoolPhone == null ? "" : schoolPhone;
    }

    public DistrictHeader(String districtName, String stateDistrictCode, String schoolName, String buildingCode) {
        this(districtName, stateDistrictCode, schoolName, buildingCode, "", "");
    }
}
