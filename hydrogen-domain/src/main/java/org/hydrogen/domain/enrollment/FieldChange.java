package org.hydrogen.domain.enrollment;

/** One field of a {@link HistoryEvent}: its name for people and the value before and after, as text. */
public record FieldChange(String column, String label, String oldValue, String newValue) {}
