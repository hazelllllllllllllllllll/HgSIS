package org.hydrogen.domain.customfields;

import java.util.Locale;

/**
 * Entities supporting expand-only {@code custom_fields_json} storage in {@code V011}.
 */
public enum CustomFieldEntityType {
    STUDENT("student", "Student", "dbo.students"),
    ENROLLMENT("enrollment", "Enrollment", "dbo.enrollments"),
    SECTION("section", "Section", "dbo.sections");

    private final String dbValue;
    private final String label;
    private final String tableName;

    CustomFieldEntityType(String dbValue, String label, String tableName) {
        this.dbValue = dbValue;
        this.label = label;
        this.tableName = tableName;
    }

    public String dbValue() {
        return dbValue;
    }

    public String label() {
        return label;
    }

    String tableName() {
        return tableName;
    }

    public static CustomFieldEntityType fromDb(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID,
                    "Entity type is required (student, enrollment, or section).");
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "student" -> STUDENT;
            case "enrollment" -> ENROLLMENT;
            case "section" -> SECTION;
            default -> throw new CustomFieldException(
                    CustomFieldException.Kind.INVALID,
                    "Unsupported entity type '" + raw + "' (expected student, enrollment, or section).");
        };
    }
}
