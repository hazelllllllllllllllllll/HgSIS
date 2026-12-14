package org.hydrogen.domain.ai;

import java.util.List;
import java.util.Objects;

/**
 * SQL provenance attached to an assistant message whenever Ask AI executed a read-only reporting query.
 */
public record AiProvenanceEntry(String sql, List<String> referencedViews, int rowCount, boolean truncated) {

    /** Provenance of a result that was not cut. */
    public AiProvenanceEntry(String sql, List<String> referencedViews, int rowCount) {
        this(sql, referencedViews, rowCount, false);
    }


    public AiProvenanceEntry {
        Objects.requireNonNull(sql, "sql");
        referencedViews = referencedViews == null ? List.of() : List.copyOf(referencedViews);
    }
}
