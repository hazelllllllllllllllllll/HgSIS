package org.hydrogen.domain.customfields;

import java.util.Objects;

/**
 * One row projected by {@code reporting.student_custom_fields_v} ({@code JSON_VALUE}/{@code OPENJSON})
 * when queried as {@code sis_query}.
 */
public record StudentCustomFieldRow(
        long studentId,
        String sisId,
        long schoolId,
        String schoolName,
        String fieldKey,
        String fieldLabel,
        String fieldType,
        String fieldValue) {

    public StudentCustomFieldRow {
        Objects.requireNonNull(sisId, "sisId");
        Objects.requireNonNull(schoolName, "schoolName");
        Objects.requireNonNull(fieldKey, "fieldKey");
        Objects.requireNonNull(fieldLabel, "fieldLabel");
        Objects.requireNonNull(fieldType, "fieldType");
    }
}
