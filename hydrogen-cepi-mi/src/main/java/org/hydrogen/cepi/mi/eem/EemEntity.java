package org.hydrogen.cepi.mi.eem;

import java.util.Objects;
import org.hydrogen.cepi.mi.CepiGradeCodes;

/**
 * Immutable reference entry from Michigan CEPI's Educational Entity Master (EEM).
 *
 * <p>District-level records may leave {@code buildingCode} null or blank; building/school-level records
 * carry both the 5-digit {@code districtCode} and 5-digit {@code buildingCode}.
 */
public record EemEntity(
        String districtCode,
        String buildingCode,
        String entityName,
        EemEntityType entityType,
        EemEntityStatus status,
        String lowestGrade,
        String highestGrade) {

    public EemEntity {
        Objects.requireNonNull(districtCode, "districtCode");
        Objects.requireNonNull(entityName, "entityName");
        Objects.requireNonNull(entityType, "entityType");
        Objects.requireNonNull(status, "status");
        districtCode = districtCode.strip();
        buildingCode = buildingCode == null || buildingCode.isBlank() ? null : buildingCode.strip();
        entityName = entityName.strip();
        lowestGrade = lowestGrade == null || lowestGrade.isBlank() ? null : lowestGrade.strip();
        highestGrade = highestGrade == null || highestGrade.isBlank() ? null : highestGrade.strip();
    }

    public boolean active() {
        return status == EemEntityStatus.ACTIVE;
    }

    public boolean buildingLevel() {
        return buildingCode != null;
    }

    public boolean servesGrade(String gradeCode) {
        return CepiGradeCodes.isWithinRange(gradeCode, lowestGrade, highestGrade);
    }
}
