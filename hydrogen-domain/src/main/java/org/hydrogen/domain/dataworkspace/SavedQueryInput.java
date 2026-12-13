package org.hydrogen.domain.dataworkspace;

/** User-supplied fields for saving a new Data Workspace query. */
public record SavedQueryInput(
        String title,
        String description,
        String sqlText,
        boolean sharedWithDistrict,
        Long schoolId) {}
