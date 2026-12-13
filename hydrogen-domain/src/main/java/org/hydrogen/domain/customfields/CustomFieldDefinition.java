package org.hydrogen.domain.customfields;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * One custom field schema definition from {@code dbo.custom_field_definitions}.
 */
public record CustomFieldDefinition(
        long id,
        CustomFieldEntityType entityType,
        String fieldKey,
        String label,
        CustomFieldDataType fieldType,
        List<String> options,
        boolean required,
        boolean searchable,
        int sortOrder,
        boolean active,
        Instant createdAt,
        Instant updatedAt) {

    public CustomFieldDefinition {
        Objects.requireNonNull(entityType, "entityType");
        Objects.requireNonNull(fieldKey, "fieldKey");
        Objects.requireNonNull(label, "label");
        Objects.requireNonNull(fieldType, "fieldType");
        options = options == null ? List.of() : List.copyOf(options);
    }
}
