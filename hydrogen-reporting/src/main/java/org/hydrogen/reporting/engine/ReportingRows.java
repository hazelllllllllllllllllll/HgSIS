package org.hydrogen.reporting.engine;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One result set: column names in select order, and each row keyed by those names in the same order.
 * A value is null where the database returned NULL. Immutable.
 */
public record ReportingRows(List<String> columns, List<Map<String, Object>> rows) {

    public ReportingRows {
        columns = List.copyOf(columns);
        List<Map<String, Object>> copied = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            // Not Map.copyOf: it refuses null values and does not keep column order.
            copied.add(Collections.unmodifiableMap(new LinkedHashMap<>(row)));
        }
        rows = Collections.unmodifiableList(copied);
    }
}
