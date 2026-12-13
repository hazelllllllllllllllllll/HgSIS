package org.hydrogen.domain.dataworkspace;

import java.util.Objects;

/** One column in a reporting view exposed by the Data Workspace schema browser. */
public record CatalogColumn(String name, String dataType, boolean nullable) {

    public CatalogColumn {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(dataType, "dataType");
    }
}
