package org.hydrogen.domain.dataworkspace;

import java.time.Instant;
import java.util.Objects;

/** One saved Data Workspace SQL query from {@code dbo.saved_queries}. */
public record SavedQuery(
        long id,
        long userId,
        String authorName,
        Long schoolId,
        String title,
        String description,
        String sqlText,
        boolean sharedWithDistrict,
        Instant createdAt,
        Instant updatedAt) {

    public SavedQuery {
        Objects.requireNonNull(authorName, "authorName");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(sqlText, "sqlText");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
    }

    public String visibilityLabel() {
        return sharedWithDistrict ? "District" : "Private";
    }
}
