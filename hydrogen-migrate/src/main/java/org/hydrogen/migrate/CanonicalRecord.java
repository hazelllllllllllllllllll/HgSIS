package org.hydrogen.migrate;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * One accepted, normalized legacy row. Values are already canonical (trimmed, NFC, ISO dates, plain decimals
 * without trailing zeros), so two exports of the same data produce identical records.
 */
public record CanonicalRecord(CutoverEntity entity, long sourceLine, Map<String, String> fields) {

    public CanonicalRecord {
        Objects.requireNonNull(entity, "entity");
        fields = Collections.unmodifiableMap(new TreeMap<>(fields));
    }

    public String get(String field) {
        return fields.getOrDefault(field, "");
    }

    /**
     * The digest line: the entity label, then each non-empty field in name order as
     * {@code TAB name=length:value}, where length counts UTF-16 chars. The length prefix makes the encoding
     * unambiguous whatever the values contain. The source line is left out so row order does not matter.
     */
    public String canonicalLine() {
        StringBuilder sb = new StringBuilder(entity.label());
        fields.forEach((k, v) -> {
            if (!v.isEmpty()) {
                sb.append('\t').append(k).append('=').append(v.length()).append(':').append(v);
            }
        });
        return sb.toString();
    }

    /** Field names only; values are student data and stay out of logs. */
    @Override
    public String toString() {
        return "CanonicalRecord[" + entity.label() + " line " + sourceLine + " fields=" + fields.keySet() + "]";
    }
}
