package org.hydrogen.db.query;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The rows one query returned when run by {@link SisQueryRunner}. Immutable.
 *
 * <p>{@code columns} are the column names in select order. Each row maps every one of those names to
 * its value, in the same order; a value is null where the database returned NULL. {@code elapsedMs} is
 * the whole call, from opening the connection to reading the last row.
 */
public record SisQueryResult(List<String> columns, List<Map<String, Object>> rows, long elapsedMs) {

    public SisQueryResult {
        columns = List.copyOf(columns);
        List<Map<String, Object>> copied = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            // Not Map.copyOf: it refuses null values and does not keep column order.
            copied.add(Collections.unmodifiableMap(new LinkedHashMap<>(row)));
        }
        rows = Collections.unmodifiableList(copied);
    }
}
