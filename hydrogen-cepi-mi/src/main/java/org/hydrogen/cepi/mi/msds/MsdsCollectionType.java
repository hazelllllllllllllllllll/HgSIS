package org.hydrogen.cepi.mi.msds;

/** Michigan CEPI MSDS collection variants. */
public enum MsdsCollectionType {
    GENERAL_COLLECTION("GeneralCollection"),
    STUDENT_RECORD_MAINTENANCE("StudentRecordMaintenance"),
    END_OF_YEAR("GeneralCollection");

    private final String rootElementName;

    MsdsCollectionType(String rootElementName) {
        this.rootElementName = rootElementName;
    }

    public String rootElementName() {
        return rootElementName;
    }
}
