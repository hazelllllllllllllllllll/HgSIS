package org.hydrogen.cepi.mi.eem;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import org.hydrogen.cepi.mi.validation.CepiValidationIssue;

/**
 * Cross-checks Michigan CEPI district and building codes against an Educational Entity Master (EEM) snapshot.
 *
 * <p>Verifies that every submitting district, operating district, and school/building code resolves to an
 * {@link EemEntityStatus#ACTIVE} EEM entity and flags grade-range mismatches as warnings.
 */
public final class EemValidator {

    private static final Pattern FIVE_DIGITS = Pattern.compile("\\d{5}");

    private final List<EemEntity> entities;
    private final Map<String, EemEntity> districtsByCode;
    private final Map<String, List<EemEntity>> buildingsByDistrict;
    private final Map<DistrictBuildingKey, EemEntity> buildingsByPair;
    private final Map<String, List<EemEntity>> buildingsByCode;

    public EemValidator(Collection<EemEntity> entities) {
        Objects.requireNonNull(entities, "entities");
        this.entities = List.copyOf(entities);

        Map<String, EemEntity> districtMap = new HashMap<>();
        Map<String, List<EemEntity>> byDistrict = new HashMap<>();
        Map<DistrictBuildingKey, EemEntity> byPair = new HashMap<>();
        Map<String, List<EemEntity>> byBuildingCode = new HashMap<>();

        for (EemEntity entity : this.entities) {
            if (!entity.buildingLevel()) {
                if (districtMap.putIfAbsent(entity.districtCode(), entity) != null) {
                    throw new IllegalArgumentException("Duplicate EEM district entry for code " + entity.districtCode());
                }
            } else {
                byDistrict.computeIfAbsent(entity.districtCode(), k -> new ArrayList<>()).add(entity);
                DistrictBuildingKey key = new DistrictBuildingKey(entity.districtCode(), entity.buildingCode());
                if (byPair.putIfAbsent(key, entity) != null) {
                    throw new IllegalArgumentException(
                            "Duplicate EEM building entry for " + entity.districtCode() + "/" + entity.buildingCode());
                }
                byBuildingCode.computeIfAbsent(entity.buildingCode(), k -> new ArrayList<>()).add(entity);
            }
        }
        this.districtsByCode = Map.copyOf(districtMap);
        this.buildingsByDistrict = Map.copyOf(byDistrict);
        this.buildingsByPair = Map.copyOf(byPair);
        this.buildingsByCode = Map.copyOf(byBuildingCode);
    }

    public List<EemEntity> entities() {
        return entities;
    }

    public Optional<EemEntity> findDistrict(String districtCode) {
        if (districtCode == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(districtsByCode.get(districtCode.strip()));
    }

    public Optional<EemEntity> findBuilding(String districtCode, String buildingCode) {
        if (districtCode == null || buildingCode == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(buildingsByPair.get(
                new DistrictBuildingKey(districtCode.strip(), buildingCode.strip())));
    }

    /**
     * Validates a 5-digit submitting or operating district code against active EEM entries.
     */
    public List<CepiValidationIssue> validateDistrict(String districtCode, String recordPath, String field) {
        List<CepiValidationIssue> issues = new ArrayList<>();
        if (districtCode == null || !FIVE_DIGITS.matcher(districtCode.strip()).matches()) {
            issues.add(CepiValidationIssue.error(
                    "EEM_INVALID_DISTRICT_CODE", recordPath, field,
                    "District code must be exactly 5 digits, got '" + districtCode + "'."));
            return issues;
        }
        String code = districtCode.strip();
        EemEntity district = districtsByCode.get(code);
        if (district != null) {
            if (!district.active()) {
                issues.add(CepiValidationIssue.error(
                        "EEM_ENTITY_INACTIVE", recordPath, field,
                        "EEM district " + code + " (" + district.entityName()
                                + ") is not active (status=" + district.status() + ")."));
            }
            return issues;
        }
        List<EemEntity> districtBuildings = buildingsByDistrict.get(code);
        if (districtBuildings != null && !districtBuildings.isEmpty()) {
            boolean anyActive = districtBuildings.stream().anyMatch(EemEntity::active);
            if (!anyActive) {
                issues.add(CepiValidationIssue.error(
                        "EEM_ENTITY_INACTIVE", recordPath, field,
                        "EEM district " + code + " has no active entities."));
            }
            return issues;
        }
        issues.add(CepiValidationIssue.error(
                "EEM_ENTITY_NOT_FOUND", recordPath, field,
                "District code " + code + " does not exist in the Educational Entity Master (EEM)."));
        return issues;
    }

    /**
     * Validates an operating district + building pair (and optionally a student grade code) against EEM.
     */
    public List<CepiValidationIssue> validateBuilding(
            String districtCode,
            String buildingCode,
            String gradeCode,
            String recordPath) {
        List<CepiValidationIssue> issues = new ArrayList<>();
        boolean validDistrictFormat = districtCode != null && FIVE_DIGITS.matcher(districtCode.strip()).matches();
        boolean validBuildingFormat = buildingCode != null && FIVE_DIGITS.matcher(buildingCode.strip()).matches();

        if (!validDistrictFormat || !validBuildingFormat) {
            return issues; // Format errors are reported by the primary field validator.
        }

        String dCode = districtCode.strip();
        String bCode = buildingCode.strip();

        EemEntity district = districtsByCode.get(dCode);
        if (district != null && !district.active()) {
            issues.add(CepiValidationIssue.error(
                    "EEM_ENTITY_INACTIVE", recordPath, "operatingDistrictCode",
                    "Operating district " + dCode + " (" + district.entityName()
                            + ") is not active in EEM (status=" + district.status() + ")."));
        }

        EemEntity building = buildingsByPair.get(new DistrictBuildingKey(dCode, bCode));
        if (building == null) {
            List<EemEntity> otherDistrictMatches = buildingsByCode.get(bCode);
            if (otherDistrictMatches != null && !otherDistrictMatches.isEmpty()) {
                issues.add(CepiValidationIssue.error(
                        "EEM_DISTRICT_BUILDING_MISMATCH", recordPath, "buildingCode",
                        "Building " + bCode + " exists in EEM but does not belong to operating district " + dCode + "."));
            } else {
                issues.add(CepiValidationIssue.error(
                        "EEM_ENTITY_NOT_FOUND", recordPath, "buildingCode",
                        "Building " + bCode + " under district " + dCode
                                + " does not exist in the Educational Entity Master (EEM)."));
            }
            return issues;
        }

        if (!building.active()) {
            issues.add(CepiValidationIssue.error(
                    "EEM_ENTITY_INACTIVE", recordPath, "buildingCode",
                    "EEM building " + bCode + " (" + building.entityName()
                            + ") is not active (status=" + building.status() + ")."));
            return issues;
        }

        if (gradeCode != null && !gradeCode.isBlank() && !building.servesGrade(gradeCode.strip())) {
            issues.add(CepiValidationIssue.warning(
                    "EEM_GRADE_OUT_OF_RANGE", recordPath, "gradeCode",
                    "Grade '" + gradeCode + "' is outside EEM grade range ["
                            + building.lowestGrade() + "-" + building.highestGrade()
                            + "] for building " + bCode + " (" + building.entityName() + ")."));
        }
        return issues;
    }

    private record DistrictBuildingKey(String districtCode, String buildingCode) {}
}
