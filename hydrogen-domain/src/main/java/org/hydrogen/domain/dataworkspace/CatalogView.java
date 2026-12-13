package org.hydrogen.domain.dataworkspace;

import java.util.List;
import java.util.Objects;

/** One reporting view in {@code reporting.*} or {@code reporting_plans.*} with its introspected columns. */
public record CatalogView(
        String schemaName,
        String viewName,
        String qualifiedName,
        String description,
        String sampleSql,
        List<CatalogColumn> columns) {

    public CatalogView {
        Objects.requireNonNull(schemaName, "schemaName");
        Objects.requireNonNull(viewName, "viewName");
        Objects.requireNonNull(qualifiedName, "qualifiedName");
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(sampleSql, "sampleSql");
        columns = List.copyOf(Objects.requireNonNull(columns, "columns"));
    }

    /** Space-separated lowercase search haystack for client-side catalog filtering. */
    public String searchText() {
        StringBuilder sb = new StringBuilder();
        sb.append(qualifiedName).append(' ').append(viewName).append(' ').append(description);
        for (CatalogColumn col : columns) {
            sb.append(' ').append(col.name());
        }
        return sb.toString().toLowerCase(java.util.Locale.ROOT);
    }
}
