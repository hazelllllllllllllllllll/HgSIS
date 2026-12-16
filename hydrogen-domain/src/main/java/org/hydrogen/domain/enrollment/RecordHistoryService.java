package org.hydrogen.domain.enrollment;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Reads a student's History from {@code dbo.record_changes}: changes to the student, their enrollments, their
 * guardians (the person, and the link to this student), their emergency contacts and their households, newest
 * first. A guardian's own change appears in the History of every student they are linked to.
 *
 * <p>The rows are found with one indexed query that starts from the student's current relations and also
 * from the audit's own {@code student_id} column, so a removed emergency contact or a left household is
 * still found. One change (one statement on one record) is one {@link HistoryEvent}, and paging is by
 * event, so a change is never split across two pages.
 */
public final class RecordHistoryService {

    /** Rows fetched at a time while building a page of events. */
    private static final int BATCH = 200;

    private static final Map<String, String> SUBJECTS = Map.of(
            "students", "student",
            "enrollments", "enrollment",
            "guardians", "guardian",
            "student_guardians", "guardian link",
            "emergency_contacts", "emergency contact",
            "households", "household",
            "household_members", "household member");

    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("first_name", "First name"),
            Map.entry("middle_name", "Middle name"),
            Map.entry("last_name", "Last name"),
            Map.entry("preferred_first_name", "Preferred first name"),
            Map.entry("generation_code", "Generation"),
            Map.entry("birth_date", "Birth date"),
            Map.entry("sis_id", "Student number"),
            Map.entry("state_student_id", "State student ID"),
            Map.entry("multiple_birth_order", "Multiple-birth order"),
            Map.entry("graduation_cohort_year", "Graduation cohort year"),
            Map.entry("grade_level", "Grade"),
            Map.entry("school_id", "School"),
            Map.entry("school_year_id", "School year"),
            Map.entry("fte", "FTE"),
            Map.entry("enrollment_role", "Kind of enrollment"),
            Map.entry("is_primary", "Primary"),
            Map.entry("start_date", "Start date"),
            Map.entry("end_date", "End date"),
            Map.entry("entry_code", "Entry code"),
            Map.entry("exit_code", "Exit code"),
            Map.entry("state_fields_json", "State fields"),
            Map.entry("phone_mobile", "Mobile phone"),
            Map.entry("phone_home", "Home phone"),
            Map.entry("phone_work", "Work phone"),
            Map.entry("phone_primary", "Phone"),
            Map.entry("phone_alternate", "Other phone"),
            Map.entry("preferred_phone_kind", "Preferred phone"),
            Map.entry("educational_rights", "Educational rights"),
            Map.entry("lives_with", "Lives with"),
            Map.entry("emergency_priority", "Emergency priority"),
            Map.entry("can_pick_up", "Can pick up"),
            Map.entry("street_line_1", "Street"),
            Map.entry("street_line_2", "Street line 2"),
            Map.entry("state_code", "State"),
            Map.entry("postal_code", "Postal code"),
            Map.entry("residency_verified_on", "Residency verified on"),
            Map.entry("household_id", "Household"),
            Map.entry("student_id", "Student"),
            Map.entry("guardian_id", "Guardian"),
            Map.entry("ended_at", "Ended at"),
            Map.entry("ended_reason", "Ended because"),
            Map.entry("flags_json", "Custody & contact flags"),
            Map.entry("court_order_reference", "Court order reference"),
            Map.entry("court_order_expires_on", "Court order expires"));

    private static final String HISTORY = """
            WITH rel AS (
                SELECT N'students' AS t, id AS rid FROM dbo.students WHERE id = :sid
                UNION SELECT N'enrollments', id FROM dbo.enrollments WHERE student_id = :sid
                UNION SELECT N'student_guardians', id FROM dbo.student_guardians WHERE student_id = :sid
                UNION SELECT N'guardians', guardian_id FROM dbo.student_guardians WHERE student_id = :sid
                UNION SELECT N'emergency_contacts', id FROM dbo.emergency_contacts WHERE student_id = :sid
                UNION SELECT N'household_members', id FROM dbo.household_members WHERE student_id = :sid
                UNION SELECT N'households', household_id FROM dbo.household_members WHERE student_id = :sid
                UNION SELECT table_name, record_id FROM dbo.record_changes
                    WHERE table_name IN (N'student_guardians', N'emergency_contacts', N'household_members')
                      AND column_name = N'student_id' AND COALESCE(new_value, old_value) = CAST(:sid AS NVARCHAR(20))
            )
            SELECT TOP (:rows) rc.id, rc.table_name, rc.record_id, rc.operation, rc.column_name, rc.old_value, rc.new_value,
                   rc.actor_user_id, rc.changed_at, u.display_name
            FROM dbo.record_changes rc
            JOIN rel ON rel.t = rc.table_name AND rel.rid = rc.record_id
            LEFT JOIN dbo.users u ON u.id = rc.actor_user_id
            WHERE rc.id < :before
            ORDER BY rc.id DESC
            """;

    /**
     * Up to {@code limit} events, newest first, older than {@code before} (a row id from a previous page's
     * {@link HistoryPage#nextBefore()}; null for the newest).
     */
    public HistoryPage history(DataSource ds, long studentId, int limit, Long before) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        long cursor = before == null ? Long.MAX_VALUE : before;
        List<List<RecordChange>> groups = new ArrayList<>();
        boolean exhausted = false;
        while (!exhausted && groups.size() <= limit) {
            List<RecordChange> batch = jdbc.sql(HISTORY)
                    .param("sid", studentId)
                    .param("rows", BATCH)
                    .param("before", cursor)
                    .query(RecordHistoryService::change)
                    .list();
            for (RecordChange change : batch) {
                List<RecordChange> last = groups.isEmpty() ? null : groups.get(groups.size() - 1);
                if (last != null && sameEvent(last.get(0), change)) {
                    last.add(change);
                } else {
                    List<RecordChange> group = new ArrayList<>();
                    group.add(change);
                    groups.add(group);
                }
            }
            exhausted = batch.size() < BATCH;
            if (!batch.isEmpty()) {
                cursor = batch.get(batch.size() - 1).id();
            }
        }
        boolean more = groups.size() > limit;
        List<List<RecordChange>> page = more ? groups.subList(0, limit) : groups;
        List<HistoryEvent> events = new ArrayList<>();
        long lowest = Long.MAX_VALUE;
        for (List<RecordChange> group : page) {
            events.add(event(group));
            for (RecordChange change : group) {
                lowest = Math.min(lowest, change.id());
            }
        }
        return new HistoryPage(events, more, more ? lowest : null);
    }

    private static boolean sameEvent(RecordChange a, RecordChange b) {
        return a.tableName().equals(b.tableName()) && a.recordId() == b.recordId() && a.operation().equals(b.operation())
                && Objects.equals(a.actorUserId(), b.actorUserId()) && a.changedAt().equals(b.changedAt());
    }

    private static HistoryEvent event(List<RecordChange> rows) {
        RecordChange first = rows.get(0);
        String subject = SUBJECTS.getOrDefault(first.tableName(), first.tableName());
        List<FieldChange> fields = new ArrayList<>();
        for (RecordChange row : rows) {
            fields.add(new FieldChange(row.columnName(), label(row.columnName()), row.oldValue(), row.newValue()));
        }
        boolean ended = fields.stream().anyMatch(f -> f.column().equals("ended_at") && f.newValue() != null && f.oldValue() == null);
        String verb = switch (first.operation()) {
            case "INSERT" -> "Added";
            case "DELETE" -> "Removed";
            default -> ended ? "Ended" : "Changed";
        };
        String actor = first.actorName() != null ? first.actorName() : "the system";
        StringBuilder summary = new StringBuilder(verb).append(' ').append(subject);
        if (first.operation().equals("UPDATE")) {
            summary.append(" (").append(String.join(", ", fields.stream().map(FieldChange::label).toList())).append(')');
        }
        summary.append(" · by ").append(actor);

        List<String> parts = new ArrayList<>();
        for (FieldChange field : fields) {
            parts.add(switch (first.operation()) {
                case "INSERT" -> field.label() + ": " + shown(field.newValue());
                case "DELETE" -> field.label() + ": " + shown(field.oldValue());
                default -> field.label() + ": " + shown(field.oldValue()) + " → " + shown(field.newValue());
            });
        }
        return new HistoryEvent(first.id(), first.changedAt(), first.actorName(), subject, first.operation(), first.recordId(),
                fields, summary.toString(), String.join("; ", parts));
    }

    private static String label(String column) {
        String known = LABELS.get(column);
        if (known != null) {
            return known;
        }
        String words = column.replace('_', ' ');
        return words.substring(0, 1).toUpperCase(Locale.ROOT) + words.substring(1);
    }

    private static String shown(String value) {
        return value == null || value.isEmpty() ? "none" : value;
    }

    private static RecordChange change(java.sql.ResultSet row, int n) throws java.sql.SQLException {
        long actor = row.getLong("actor_user_id");
        Long actorId = row.wasNull() ? null : actor;
        java.sql.Timestamp changed = row.getTimestamp("changed_at");
        LocalDateTime at = changed.toLocalDateTime();
        return new RecordChange(
                row.getLong("id"),
                row.getString("table_name"),
                row.getLong("record_id"),
                row.getString("operation"),
                row.getString("column_name"),
                row.getString("old_value"),
                row.getString("new_value"),
                actorId,
                row.getString("display_name"),
                at);
    }
}
