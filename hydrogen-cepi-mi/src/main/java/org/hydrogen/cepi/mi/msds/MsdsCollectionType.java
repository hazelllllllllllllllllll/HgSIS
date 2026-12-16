package org.hydrogen.cepi.mi.msds;

/**
 * Official 2025-2026 Michigan CEPI MSDS collection variants with group root element,
 * student record element, and CEPI CollectionId.
 */
public enum MsdsCollectionType {
    FALL_GENERAL("FallGeneralCollectionGroup", "FallGeneralCollection", "262"),
    SPRING_GENERAL("SpringGeneralCollectionGroup", "SpringGeneralCollection", "263"),
    EOY_GENERAL("EOYGeneralCollectionGroup", "EOYGeneralCollection", "264"),
    SRM("StudentRecordMaintenanceGroup", "StudentRecordMaintenance", "265"),
    EARLY_CHILDHOOD("EarlyChildhoodGroup", "EarlyChildhood", "266"),

    // Backwards-compatible aliases mapped to official 2025-2026 CEPI collection tags
    GENERAL_COLLECTION("FallGeneralCollectionGroup", "FallGeneralCollection", "262"),
    STUDENT_RECORD_MAINTENANCE("StudentRecordMaintenanceGroup", "StudentRecordMaintenance", "265"),
    END_OF_YEAR("EOYGeneralCollectionGroup", "EOYGeneralCollection", "264");

    private final String rootElementName;
    private final String recordElementName;
    private final String collectionId;

    MsdsCollectionType(String rootElementName, String recordElementName, String collectionId) {
        this.rootElementName = rootElementName;
        this.recordElementName = recordElementName;
        this.collectionId = collectionId;
    }

    public String rootElementName() {
        return rootElementName;
    }

    public String recordElementName() {
        return recordElementName;
    }

    public String collectionId() {
        return collectionId;
    }
}
