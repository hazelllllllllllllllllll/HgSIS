package org.hydrogen.domain.customfields;

import java.util.Locale;

/**
 * Supported value data types for {@code dbo.custom_field_definitions.field_type}.
 */
public enum CustomFieldDataType {
    TEXT("text", "Text"),
    NUMBER("number", "Number"),
    DATE("date", "Date"),
    BOOLEAN("boolean", "Yes / No"),
    SELECT("select", "Select list");

    private final String dbValue;
    private final String label;

    CustomFieldDataType(String dbValue, String label) {
        this.dbValue = dbValue;
        this.label = label;
    }

    public String dbValue() {
        return dbValue;
    }

    public String label() {
        return label;
    }

    public static CustomFieldDataType fromDb(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID,
                    "Field type is required (text, number, date, boolean, or select).");
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "text" -> TEXT;
            case "number" -> NUMBER;
            case "date" -> DATE;
            case "boolean" -> BOOLEAN;
            case "select" -> SELECT;
            default -> throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID,
                    "Unsupported field type '" + raw + "' (expected text, number, date, boolean, or select).");
        };
    }
}
