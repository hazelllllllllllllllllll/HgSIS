package org.hydrogen.domain.enrollment;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Writes {@code dbo.record_changes} rows for the tables that have no audit trigger of their own
 * ({@code student_guardians}, {@code emergency_contacts}, {@code household_members}), in the same shape the
 * triggers use: one row per column, the table's bare name, and values as text. It must be called in the
 * same transaction as the change it records, so history rolls back with the change.
 *
 * <p>This stands in until those tables get triggers; when they do, the calls here must go, or every change
 * would be recorded twice.
 */
final class ManualAudit {

    private static final Set<String> ALLOWED_TABLES = Set.of("student_guardians", "emergency_contacts", "household_members");
    private static final Set<String> NEVER = Set.of("id", "created_at", "updated_at");
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final int MAX_VALUE = 4000;

    private ManualAudit() {}

    /** The row as it is now, column to value; empty when there is no such row. {@code table} is allowlisted. */
    static Map<String, Object> snapshot(JdbcClient jdbc, String table, long id) {
        if (!ALLOWED_TABLES.contains(table)) {
            throw new IllegalArgumentException("ManualAudit table not allowlisted: " + table);
        }
        var rows = jdbc.sql("SELECT * FROM dbo." + table + " WHERE id = ?").param(id).query().listOfRows();
        if (rows.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> row = new LinkedHashMap<>();
        rows.get(0).forEach((column, value) -> row.put(column.toLowerCase(java.util.Locale.ROOT), value));
        return row;
    }

    /** Records a row that has just been inserted: each column that has a value. */
    static void inserted(JdbcClient jdbc, String table, long id, Long actor) {
        write(jdbc, table, id, "INSERT", Map.of(), snapshot(jdbc, table, id), actor);
    }

    /** Records a row about to be deleted, from the snapshot taken before the delete. */
    static void deleted(JdbcClient jdbc, String table, long id, Map<String, Object> before, Long actor) {
        write(jdbc, table, id, "DELETE", before, Map.of(), actor);
    }

    /** Records what changed in a row since {@code before} was taken: each column whose value differs. */
    static void changed(JdbcClient jdbc, String table, long id, Map<String, Object> before, Long actor) {
        write(jdbc, table, id, "UPDATE", before, snapshot(jdbc, table, id), actor);
    }

    private static void write(
            JdbcClient jdbc, String table, long id, String operation, Map<String, Object> before,
            Map<String, Object> after, Long actor) {
        Map<String, Object> columns = new LinkedHashMap<>(before.isEmpty() ? after : before);
        columns.putAll(after);
        for (String column : columns.keySet()) {
            if (NEVER.contains(column)) {
                continue;
            }
            String oldValue = format(before.get(column));
            String newValue = format(after.get(column));
            if (Objects.equals(oldValue, newValue)) {
                continue;
            }
            jdbc.sql("INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?)")
                    .params(table, id, operation, column, Db.text(oldValue), Db.text(newValue), Db.bigint(actor))
                    .update();
        }
    }

    /** A value as the audit triggers write it: BIT as 1 or 0, DECIMAL with its scale, dates as ISO text. */
    static String format(Object value) {
        String text = switch (value) {
            case null -> null;
            case Boolean b -> b ? "1" : "0";
            case BigDecimal d -> d.toPlainString();
            case Timestamp t -> t.toLocalDateTime().format(TIMESTAMP);
            case LocalDateTime t -> t.format(TIMESTAMP);
            case java.sql.Date d -> d.toLocalDate().toString();
            case byte[] ignored -> null;
            default -> value.toString();
        };
        return text != null && text.length() > MAX_VALUE ? text.substring(0, MAX_VALUE) : text;
    }
}
