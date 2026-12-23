package org.hydrogen.domain.migration;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.domain.migration.MigrationModels.AppliedKeyEntry;
import org.hydrogen.domain.migration.MigrationModels.LoadRowOutcome;
import org.hydrogen.domain.migration.MigrationModels.StagedRowRecord;
import org.hydrogen.migrate.historical.DisciplineHealthAssessmentSpecs;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.hydrogen.migrate.historical.HistoricalRowSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Historical ETL loader for {@link HistoricalDomain#DISCIPLINE} ({@code V014}/{@code V068}).
 *
 * <p>Performs idempotent upserts into {@code dbo.discipline_incidents} (keyed by {@code incident_number}),
 * {@code dbo.discipline_participants} (keyed by {@code (incident_id, student_id)}), and optional
 * {@code dbo.discipline_actions} ({@code DECIMAL(5,2)} {@code removal_days}, {@code idea_mdr_required},
 * {@code action_status}). Every inserted or updated primary key is recorded in strict execution order via
 * {@link AppliedKeyRecorder} so deterministic reverse-order rollback reverses {@code discipline_actions}
 * -&gt; {@code discipline_participants} -&gt; {@code discipline_incidents} without violating
 * {@code ON DELETE NO ACTION} foreign keys.
 */
public class HistoricalDisciplineEtlLoader implements HistoricalDomainLoader {

    public static final String TABLE_INCIDENTS = "dbo.discipline_incidents";
    public static final String TABLE_PARTICIPANTS = "dbo.discipline_participants";
    public static final String TABLE_ACTIONS = "dbo.discipline_actions";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Override
    public HistoricalDomain domain() {
        return HistoricalDomain.DISCIPLINE;
    }

    @Override
    public HistoricalRowSpec rowSpec() {
        return DisciplineHealthAssessmentSpecs.disciplineSpec();
    }

    @Override
    public LoadRowOutcome applyRow(
            Connection conn,
            long actorUserId,
            long batchId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(row, "row");
        Objects.requireNonNull(recorder, "recorder");

        StudentRef student = resolveStudent(conn, row);
        long schoolId = resolveSchoolId(conn, row, student.schoolId());
        LocalDate occurredOn = parseRequiredDate(row, "occurred_on");
        long schoolYearId = resolveSchoolYearId(conn, row, occurredOn);

        boolean insertedAny = false;
        boolean updatedAny = false;

        // 1. Upsert dbo.discipline_incidents by incident_number.
        UpsertResult incident = upsertIncident(conn, actorUserId, row, schoolId, schoolYearId, occurredOn, recorder);
        insertedAny |= incident.outcome() == LoadRowOutcome.INSERTED;
        updatedAny |= incident.outcome() == LoadRowOutcome.UPDATED;

        // 2. Upsert dbo.discipline_participants by (incident_id, student_id).
        UpsertResult participant = upsertParticipant(conn, row, incident.recordId(), student.studentId(), recorder);
        insertedAny |= participant.outcome() == LoadRowOutcome.INSERTED;
        updatedAny |= participant.outcome() == LoadRowOutcome.UPDATED;

        // 3. Optional dbo.discipline_actions when action_type is present.
        String actionType = row.field("action_type").toLowerCase(Locale.ROOT);
        if (!actionType.isEmpty()) {
            UpsertResult action = upsertAction(
                    conn, actorUserId, row, incident.recordId(), student.studentId(), actionType, recorder);
            insertedAny |= action.outcome() == LoadRowOutcome.INSERTED;
            updatedAny |= action.outcome() == LoadRowOutcome.UPDATED;
        }

        if (insertedAny) {
            return LoadRowOutcome.INSERTED;
        }
        if (updatedAny) {
            return LoadRowOutcome.UPDATED;
        }
        return LoadRowOutcome.SKIPPED;
    }

    @Override
    public void rollbackAppliedKey(Connection conn, long actorUserId, AppliedKeyEntry key) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(key, "key");

        switch (key.targetTable()) {
            case TABLE_ACTIONS -> rollbackAction(conn, key);
            case TABLE_PARTICIPANTS -> rollbackParticipant(conn, key);
            case TABLE_INCIDENTS -> rollbackIncident(conn, key);
            default -> throw new IllegalArgumentException(
                    "Unsupported target table for discipline rollback: " + key.targetTable());
        }
    }

    // ---- Incident Upsert & Rollback --------------------------------------------------------------------

    private UpsertResult upsertIncident(
            Connection conn,
            long actorUserId,
            StagedRowRecord row,
            long schoolId,
            long schoolYearId,
            LocalDate occurredOn,
            AppliedKeyRecorder recorder) throws SQLException {
        String incidentNumber = row.field("incident_number");
        String occurredTime = emptyToNull(row.field("occurred_time"));
        String locationCode = row.field("location_code").toLowerCase(Locale.ROOT);
        String behaviorCode = row.field("behavior_code").toLowerCase(Locale.ROOT);
        String severity = row.field("severity").toLowerCase(Locale.ROOT);
        boolean seclusionUsed = parseBoolDefault(row.field("seclusion_used"), false);
        boolean restraintUsed = parseBoolDefault(row.field("restraint_used"), false);
        String status = row.field("status").isEmpty()
                ? "closed"
                : row.field("status").toLowerCase(Locale.ROOT);
        String summary = row.field("summary").isEmpty()
                ? "Historical discipline incident (" + behaviorCode + ")"
                : row.field("summary");

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, school_id, school_year_id, occurred_on, occurred_time,
                       location_code, behavior_code, severity, seclusion_used, restraint_used,
                       status, summary
                FROM dbo.discipline_incidents
                WHERE incident_number COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                """)) {
            ps.setString(1, incidentNumber);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long id = rs.getLong("id");
                    long priorSchoolId = rs.getLong("school_id");
                    long priorSchoolYearId = rs.getLong("school_year_id");
                    LocalDate priorOccurredOn = readDate(rs, "occurred_on");
                    String priorOccurredTime = rs.getString("occurred_time");
                    String priorLocation = rs.getString("location_code");
                    String priorBehavior = rs.getString("behavior_code");
                    String priorSeverity = rs.getString("severity");
                    boolean priorSeclusion = rs.getBoolean("seclusion_used");
                    boolean priorRestraint = rs.getBoolean("restraint_used");
                    String priorStatus = rs.getString("status");
                    String priorSummary = rs.getString("summary");

                    boolean unchanged = priorSchoolId == schoolId
                            && priorSchoolYearId == schoolYearId
                            && Objects.equals(priorOccurredOn, occurredOn)
                            && Objects.equals(priorOccurredTime, occurredTime)
                            && equalsIgnoreCase(priorLocation, locationCode)
                            && equalsIgnoreCase(priorBehavior, behaviorCode)
                            && equalsIgnoreCase(priorSeverity, severity)
                            && priorSeclusion == seclusionUsed
                            && priorRestraint == restraintUsed
                            && equalsIgnoreCase(priorStatus, status)
                            && Objects.equals(priorSummary, summary);
                    if (unchanged) {
                        return new UpsertResult(id, LoadRowOutcome.SKIPPED);
                    }

                    Map<String, Object> prior = new LinkedHashMap<>();
                    prior.put("school_id", priorSchoolId);
                    prior.put("school_year_id", priorSchoolYearId);
                    prior.put("occurred_on", priorOccurredOn == null ? null : priorOccurredOn.toString());
                    prior.put("occurred_time", priorOccurredTime);
                    prior.put("location_code", priorLocation);
                    prior.put("behavior_code", priorBehavior);
                    prior.put("severity", priorSeverity);
                    prior.put("seclusion_used", priorSeclusion);
                    prior.put("restraint_used", priorRestraint);
                    prior.put("status", priorStatus);
                    prior.put("summary", priorSummary);
                    String priorJson = JSON.writeValueAsString(prior);

                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.discipline_incidents
                            SET school_id = ?,
                                school_year_id = ?,
                                occurred_on = ?,
                                occurred_time = ?,
                                location_code = ?,
                                behavior_code = ?,
                                severity = ?,
                                seclusion_used = ?,
                                restraint_used = ?,
                                status = ?,
                                summary = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        upd.setLong(1, schoolId);
                        upd.setLong(2, schoolYearId);
                        upd.setDate(3, Date.valueOf(occurredOn));
                        setNullableString(upd, 4, occurredTime);
                        upd.setString(5, locationCode);
                        upd.setString(6, behaviorCode);
                        upd.setString(7, severity);
                        upd.setBoolean(8, seclusionUsed);
                        upd.setBoolean(9, restraintUsed);
                        upd.setString(10, status);
                        upd.setString(11, summary);
                        upd.setLong(12, id);
                        upd.executeUpdate();
                    }

                    recorder.recordUpdate(row.id(), TABLE_INCIDENTS, id, priorJson);
                    return new UpsertResult(id, LoadRowOutcome.UPDATED);
                }
            }
        }

        long insertedId = insertReturningId(conn, """
                SET NOCOUNT ON;
                INSERT INTO dbo.discipline_incidents (
                    school_id, school_year_id, incident_number, occurred_on, occurred_time,
                    location_code, behavior_code, severity, seclusion_used, restraint_used,
                    status, summary, reported_by_user_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, ps -> {
            ps.setLong(1, schoolId);
            ps.setLong(2, schoolYearId);
            ps.setString(3, incidentNumber);
            ps.setDate(4, Date.valueOf(occurredOn));
            setNullableString(ps, 5, occurredTime);
            ps.setString(6, locationCode);
            ps.setString(7, behaviorCode);
            ps.setString(8, severity);
            ps.setBoolean(9, seclusionUsed);
            ps.setBoolean(10, restraintUsed);
            ps.setString(11, status);
            ps.setString(12, summary);
            ps.setLong(13, actorUserId);
        });
        recorder.recordInsert(row.id(), TABLE_INCIDENTS, insertedId);
        return new UpsertResult(insertedId, LoadRowOutcome.INSERTED);
    }

    private void rollbackIncident(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            deleteById(conn, "DELETE FROM dbo.discipline_incidents WHERE id = ?", key.targetRecordId());
            return;
        }
        if (key.isUpdate()) {
            JsonNode snap = JSON.readTree(key.priorSnapshotJson());
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.discipline_incidents
                    SET school_id = ?,
                        school_year_id = ?,
                        occurred_on = ?,
                        occurred_time = ?,
                        location_code = ?,
                        behavior_code = ?,
                        severity = ?,
                        seclusion_used = ?,
                        restraint_used = ?,
                        status = ?,
                        summary = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, snap.path("school_id").asLong());
                upd.setLong(2, snap.path("school_year_id").asLong());
                upd.setDate(3, Date.valueOf(LocalDate.parse(snap.path("occurred_on").asText())));
                setNullableString(upd, 4, readNullableText(snap, "occurred_time"));
                upd.setString(5, snap.path("location_code").asText());
                upd.setString(6, snap.path("behavior_code").asText());
                upd.setString(7, snap.path("severity").asText());
                upd.setBoolean(8, snap.path("seclusion_used").asBoolean());
                upd.setBoolean(9, snap.path("restraint_used").asBoolean());
                upd.setString(10, snap.path("status").asText());
                upd.setString(11, snap.path("summary").asText());
                upd.setLong(12, key.targetRecordId());
                upd.executeUpdate();
            }
        }
    }

    // ---- Participant Upsert & Rollback -----------------------------------------------------------------

    private UpsertResult upsertParticipant(
            Connection conn,
            StagedRowRecord row,
            long incidentId,
            long studentId,
            AppliedKeyRecorder recorder) throws SQLException {
        String role = row.field("participant_role").toLowerCase(Locale.ROOT);
        boolean parentNotified = parseBoolDefault(row.field("parent_notified"), false);
        String notificationMethod = emptyToNull(row.field("parent_notification_method").toLowerCase(Locale.ROOT));
        String notes = emptyToNull(row.field("participant_notes"));

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, role, parent_notified, parent_notification_method, notes
                FROM dbo.discipline_participants
                WHERE incident_id = ? AND student_id = ?
                """)) {
            ps.setLong(1, incidentId);
            ps.setLong(2, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long id = rs.getLong("id");
                    String priorRole = rs.getString("role");
                    boolean priorNotified = rs.getBoolean("parent_notified");
                    String priorMethod = rs.getString("parent_notification_method");
                    String priorNotes = rs.getString("notes");

                    boolean unchanged = equalsIgnoreCase(priorRole, role)
                            && priorNotified == parentNotified
                            && equalsIgnoreCaseNullable(priorMethod, notificationMethod)
                            && Objects.equals(priorNotes, notes);
                    if (unchanged) {
                        return new UpsertResult(id, LoadRowOutcome.SKIPPED);
                    }

                    Map<String, Object> prior = new LinkedHashMap<>();
                    prior.put("role", priorRole);
                    prior.put("parent_notified", priorNotified);
                    prior.put("parent_notification_method", priorMethod);
                    prior.put("notes", priorNotes);
                    String priorJson = JSON.writeValueAsString(prior);

                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.discipline_participants
                            SET role = ?,
                                parent_notified = ?,
                                parent_notification_method = ?,
                                notes = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        upd.setString(1, role);
                        upd.setBoolean(2, parentNotified);
                        setNullableString(upd, 3, notificationMethod);
                        setNullableString(upd, 4, notes);
                        upd.setLong(5, id);
                        upd.executeUpdate();
                    }

                    recorder.recordUpdate(row.id(), TABLE_PARTICIPANTS, id, priorJson);
                    return new UpsertResult(id, LoadRowOutcome.UPDATED);
                }
            }
        }

        long insertedId = insertReturningId(conn, """
                SET NOCOUNT ON;
                INSERT INTO dbo.discipline_participants (
                    incident_id, student_id, role, parent_notified, parent_notification_method, notes
                ) VALUES (?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, ps -> {
            ps.setLong(1, incidentId);
            ps.setLong(2, studentId);
            ps.setString(3, role);
            ps.setBoolean(4, parentNotified);
            setNullableString(ps, 5, notificationMethod);
            setNullableString(ps, 6, notes);
        });
        recorder.recordInsert(row.id(), TABLE_PARTICIPANTS, insertedId);
        return new UpsertResult(insertedId, LoadRowOutcome.INSERTED);
    }

    private void rollbackParticipant(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            deleteById(conn, "DELETE FROM dbo.discipline_participants WHERE id = ?", key.targetRecordId());
            return;
        }
        if (key.isUpdate()) {
            JsonNode snap = JSON.readTree(key.priorSnapshotJson());
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.discipline_participants
                    SET role = ?,
                        parent_notified = ?,
                        parent_notification_method = ?,
                        notes = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setString(1, snap.path("role").asText());
                upd.setBoolean(2, snap.path("parent_notified").asBoolean());
                setNullableString(upd, 3, readNullableText(snap, "parent_notification_method"));
                setNullableString(upd, 4, readNullableText(snap, "notes"));
                upd.setLong(5, key.targetRecordId());
                upd.executeUpdate();
            }
        }
    }

    // ---- Action Upsert & Rollback ----------------------------------------------------------------------

    private UpsertResult upsertAction(
            Connection conn,
            long actorUserId,
            StagedRowRecord row,
            long incidentId,
            long studentId,
            String actionType,
            AppliedKeyRecorder recorder) throws SQLException {
        BigDecimal removalDays = row.field("removal_days").isEmpty()
                ? BigDecimal.ZERO.setScale(2, RoundingMode.UNNECESSARY)
                : new BigDecimal(row.field("removal_days")).setScale(2, RoundingMode.UNNECESSARY);
        LocalDate startsOn = parseOptionalDate(row.field("action_starts_on"));
        LocalDate endsOn = parseOptionalDate(row.field("action_ends_on"));
        String restorativePlan = emptyToNull(row.field("restorative_plan"));
        boolean mdrRequired = parseBoolDefault(row.field("idea_mdr_required"), false);
        LocalDate mdrCompletedOn = parseOptionalDate(row.field("idea_mdr_completed_on"));
        String actionStatus = row.field("action_status").isEmpty()
                ? "executed"
                : row.field("action_status").toLowerCase(Locale.ROOT);

        String findSql = startsOn != null
                ? """
                  SELECT TOP (1) id, removal_days, starts_on, ends_on, restorative_plan,
                         idea_mdr_required, idea_mdr_completed_on, action_status
                  FROM dbo.discipline_actions
                  WHERE incident_id = ?
                    AND student_id = ?
                    AND action_type COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                    AND starts_on = ?
                  ORDER BY id ASC
                  """
                : """
                  SELECT TOP (1) id, removal_days, starts_on, ends_on, restorative_plan,
                         idea_mdr_required, idea_mdr_completed_on, action_status
                  FROM dbo.discipline_actions
                  WHERE incident_id = ?
                    AND student_id = ?
                    AND action_type COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                    AND starts_on IS NULL
                  ORDER BY id ASC
                  """;

        try (PreparedStatement ps = conn.prepareStatement(findSql)) {
            ps.setLong(1, incidentId);
            ps.setLong(2, studentId);
            ps.setString(3, actionType);
            if (startsOn != null) {
                ps.setDate(4, Date.valueOf(startsOn));
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long id = rs.getLong("id");
                    BigDecimal priorRemovalDays = rs.getBigDecimal("removal_days");
                    LocalDate priorStartsOn = readDate(rs, "starts_on");
                    LocalDate priorEndsOn = readDate(rs, "ends_on");
                    String priorPlan = rs.getString("restorative_plan");
                    boolean priorMdrRequired = rs.getBoolean("idea_mdr_required");
                    LocalDate priorMdrCompleted = readDate(rs, "idea_mdr_completed_on");
                    String priorActionStatus = rs.getString("action_status");

                    boolean unchanged = decimalsEqual(priorRemovalDays, removalDays)
                            && Objects.equals(priorStartsOn, startsOn)
                            && Objects.equals(priorEndsOn, endsOn)
                            && Objects.equals(priorPlan, restorativePlan)
                            && priorMdrRequired == mdrRequired
                            && Objects.equals(priorMdrCompleted, mdrCompletedOn)
                            && equalsIgnoreCase(priorActionStatus, actionStatus);
                    if (unchanged) {
                        return new UpsertResult(id, LoadRowOutcome.SKIPPED);
                    }

                    Map<String, Object> prior = new LinkedHashMap<>();
                    prior.put("removal_days", priorRemovalDays == null ? "0.00" : priorRemovalDays.toPlainString());
                    prior.put("starts_on", priorStartsOn == null ? null : priorStartsOn.toString());
                    prior.put("ends_on", priorEndsOn == null ? null : priorEndsOn.toString());
                    prior.put("restorative_plan", priorPlan);
                    prior.put("idea_mdr_required", priorMdrRequired);
                    prior.put("idea_mdr_completed_on", priorMdrCompleted == null ? null : priorMdrCompleted.toString());
                    prior.put("action_status", priorActionStatus);
                    String priorJson = JSON.writeValueAsString(prior);

                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.discipline_actions
                            SET removal_days = ?,
                                starts_on = ?,
                                ends_on = ?,
                                restorative_plan = ?,
                                idea_mdr_required = ?,
                                idea_mdr_completed_on = ?,
                                action_status = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        upd.setBigDecimal(1, removalDays);
                        setNullableDate(upd, 2, startsOn);
                        setNullableDate(upd, 3, endsOn);
                        setNullableString(upd, 4, restorativePlan);
                        upd.setBoolean(5, mdrRequired);
                        setNullableDate(upd, 6, mdrCompletedOn);
                        upd.setString(7, actionStatus);
                        upd.setLong(8, id);
                        upd.executeUpdate();
                    }

                    recorder.recordUpdate(row.id(), TABLE_ACTIONS, id, priorJson);
                    return new UpsertResult(id, LoadRowOutcome.UPDATED);
                }
            }
        }

        long insertedId = insertReturningId(conn, """
                SET NOCOUNT ON;
                INSERT INTO dbo.discipline_actions (
                    incident_id, student_id, action_type, removal_days, starts_on, ends_on,
                    restorative_plan, idea_mdr_required, idea_mdr_completed_on, action_status,
                    decided_by_user_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, ps -> {
            ps.setLong(1, incidentId);
            ps.setLong(2, studentId);
            ps.setString(3, actionType);
            ps.setBigDecimal(4, removalDays);
            setNullableDate(ps, 5, startsOn);
            setNullableDate(ps, 6, endsOn);
            setNullableString(ps, 7, restorativePlan);
            ps.setBoolean(8, mdrRequired);
            setNullableDate(ps, 9, mdrCompletedOn);
            ps.setString(10, actionStatus);
            ps.setLong(11, actorUserId);
        });
        recorder.recordInsert(row.id(), TABLE_ACTIONS, insertedId);
        return new UpsertResult(insertedId, LoadRowOutcome.INSERTED);
    }

    private void rollbackAction(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            deleteById(conn, "DELETE FROM dbo.discipline_actions WHERE id = ?", key.targetRecordId());
            return;
        }
        if (key.isUpdate()) {
            JsonNode snap = JSON.readTree(key.priorSnapshotJson());
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.discipline_actions
                    SET removal_days = ?,
                        starts_on = ?,
                        ends_on = ?,
                        restorative_plan = ?,
                        idea_mdr_required = ?,
                        idea_mdr_completed_on = ?,
                        action_status = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setBigDecimal(1, new BigDecimal(snap.path("removal_days").asText()));
                setNullableDate(upd, 2, readNullableDate(snap, "starts_on"));
                setNullableDate(upd, 3, readNullableDate(snap, "ends_on"));
                setNullableString(upd, 4, readNullableText(snap, "restorative_plan"));
                upd.setBoolean(5, snap.path("idea_mdr_required").asBoolean());
                setNullableDate(upd, 6, readNullableDate(snap, "idea_mdr_completed_on"));
                upd.setString(7, snap.path("action_status").asText());
                upd.setLong(8, key.targetRecordId());
                upd.executeUpdate();
            }
        }
    }

    // ---- Shared JDBC & Resolution Helpers --------------------------------------------------------------

    private record StudentRef(long studentId, long schoolId) {}

    private record UpsertResult(long recordId, LoadRowOutcome outcome) {}

    @FunctionalInterface
    private interface SqlBinder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    private static StudentRef resolveStudent(Connection conn, StagedRowRecord row) throws SQLException {
        String sisId = row.field("student_sis_id");
        if (sisId.isEmpty() && row.studentSisId() != null) {
            sisId = row.studentSisId().strip();
        }
        if (sisId.isEmpty()) {
            throw new IllegalStateException("Missing student_sis_id on staged row line " + row.sourceLine());
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, school_id
                FROM dbo.students
                WHERE sis_id COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                """)) {
            ps.setString(1, sisId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new StudentRef(rs.getLong("id"), rs.getLong("school_id"));
                }
            }
        }
        throw new IllegalStateException("Unknown student_sis_id on staged row line " + row.sourceLine());
    }

    private static long resolveSchoolId(Connection conn, StagedRowRecord row, long defaultSchoolId)
            throws SQLException {
        String schoolCode = row.field("school_code");
        if (schoolCode.isEmpty()) {
            return defaultSchoolId;
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.schools
                WHERE state_school_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                   OR name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY id ASC
                """)) {
            ps.setString(1, schoolCode);
            ps.setString(2, schoolCode);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong("id");
                }
            }
        }
        throw new IllegalStateException("Unknown school_code on staged row line " + row.sourceLine());
    }

    private static long resolveSchoolYearId(Connection conn, StagedRowRecord row, LocalDate occurredOn)
            throws SQLException {
        String schoolYear = row.field("school_year");
        if (!schoolYear.isEmpty()) {
            String alt = alternateSchoolYearForm(schoolYear);
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT TOP (1) id
                    FROM dbo.school_years
                    WHERE name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                       OR name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                    ORDER BY id ASC
                    """)) {
                ps.setString(1, schoolYear);
                ps.setString(2, alt);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getLong("id");
                    }
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.school_years
                WHERE ? BETWEEN starts_on AND ends_on
                ORDER BY starts_on DESC, id DESC
                """)) {
            ps.setDate(1, Date.valueOf(occurredOn));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong("id");
                }
            }
        }
        throw new IllegalStateException("Unable to resolve school_year on staged row line " + row.sourceLine());
    }

    private static String alternateSchoolYearForm(String schoolYear) {
        if (schoolYear.length() == 9 && schoolYear.charAt(4) == '-') {
            return schoolYear.substring(0, 5) + schoolYear.substring(7, 9);
        }
        if (schoolYear.length() == 7 && schoolYear.charAt(4) == '-') {
            int start = Integer.parseInt(schoolYear.substring(0, 4));
            return start + "-" + (start + 1);
        }
        return schoolYear;
    }

    private static long insertReturningId(Connection conn, String sql, SqlBinder binder) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            binder.bind(ps);
            boolean hasResult = ps.execute();
            while (!hasResult && ps.getUpdateCount() != -1) {
                hasResult = ps.getMoreResults();
            }
            if (!hasResult) {
                throw new SQLException("Expected generated SCOPE_IDENTITY() result set");
            }
            try (ResultSet rs = ps.getResultSet()) {
                if (!rs.next()) {
                    throw new SQLException("Empty generated SCOPE_IDENTITY() result set");
                }
                return rs.getLong(1);
            }
        }
    }

    private static void deleteById(Connection conn, String sql, long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
    }

    private static LocalDate parseRequiredDate(StagedRowRecord row, String field) {
        return HistoricalRowSpec.parseDate(row.field(field))
                .orElseThrow(() -> new IllegalStateException(
                        "Invalid " + field + " on staged row line " + row.sourceLine()));
    }

    private static LocalDate parseOptionalDate(String raw) {
        return HistoricalRowSpec.parseDate(raw).orElse(null);
    }

    private static boolean parseBoolDefault(String raw, boolean defaultValue) {
        return HistoricalRowSpec.parseBoolean(raw).orElse(defaultValue);
    }

    private static LocalDate readDate(ResultSet rs, String column) throws SQLException {
        Date d = rs.getDate(column);
        return d == null ? null : d.toLocalDate();
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value != null) {
            ps.setString(idx, value);
        } else {
            ps.setNull(idx, Types.NVARCHAR);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate value) throws SQLException {
        if (value != null) {
            ps.setDate(idx, Date.valueOf(value));
        } else {
            ps.setNull(idx, Types.DATE);
        }
    }

    private static String readNullableText(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child == null || child.isNull() || child.isMissingNode()) ? null : child.asText();
    }

    private static LocalDate readNullableDate(JsonNode node, String field) {
        String raw = readNullableText(node, field);
        return raw == null || raw.isBlank() ? null : LocalDate.parse(raw);
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static boolean decimalsEqual(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.compareTo(b) == 0;
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    private static boolean equalsIgnoreCaseNullable(String a, String b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.equalsIgnoreCase(b);
    }
}
