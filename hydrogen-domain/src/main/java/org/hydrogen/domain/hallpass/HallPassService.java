package org.hydrogen.domain.hallpass;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.hallpass.HallPassModels.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Digital Hall Pass engine ({@code V085}):
 * <ul>
 *   <li>Transactional pass issuance using SQL Server {@code WITH (UPDLOCK, HOLDLOCK)} across school freeze state,
 *       destination occupancy caps, and active building passes to guarantee concurrency safety with zero race
 *       over-issuance or deadlocks;</li>
 *   <li>Silent bidirectional encounter-guard prevention that rejects guarded co-passes with neutral copy
 *       ({@link HallPassModels#NEUTRAL_UNAVAILABLE_MESSAGE}) and never reveals guard existence, peer identity,
 *       or peer destination;</li>
 *   <li>Instant building-wide campus freeze activation and lift;</li>
 *   <li>Neutral movement projection ({@link ActivePassView}) containing zero clinical fields.</li>
 * </ul>
 */
public class HallPassService {

    private final HallPassAccessService accessService;

    public HallPassService(HallPassAccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    // ---- Pass Issuance & Lifecycle -------------------------------------------------------------------------

    public IssuePassResult issuePass(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long studentId,
            Long originSectionId,
            String originRoom,
            long destinationId,
            String initiatedByRole) {
        Objects.requireNonNull(ds, "ds");
        if (schoolId <= 0) {
            throw new IllegalArgumentException("schoolId must be positive.");
        }
        if (studentId <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        if (destinationId <= 0) {
            throw new IllegalArgumentException("destinationId must be positive.");
        }

        HallPassAccess access = accessService.accessForSchool(ds, actorUserId, schoolId);
        if (!access.canIssue()) {
            throw new SecurityException("Not authorized to issue hall passes for school " + schoolId);
        }

        String role = normalizeInitiatedByRole(initiatedByRole, "staff");
        requireStudentAtSchool(ds, studentId, schoolId);
        String resolvedRoom = resolveOriginRoom(ds, schoolId, originSectionId, originRoom);

        return issuePassInternal(
                ds, actorUserId, schoolId, studentId, originSectionId, resolvedRoom, destinationId, role, false);
    }

    public IssuePassResult issueStudentSelfPass(
            DataSource ds,
            long studentUserId,
            long studentId,
            long destinationId,
            String originRoom) {
        Objects.requireNonNull(ds, "ds");
        if (!accessService.isModuleEnabled(ds)) {
            throw new SecurityException("Hall Pass module is not enabled.");
        }
        if (studentUserId <= 0 || studentId <= 0) {
            throw new SecurityException("Only an authenticated student may request a self-service hall pass.");
        }
        if (destinationId <= 0) {
            throw new IllegalArgumentException("destinationId must be positive.");
        }
        if (!isOwnStudentPortalAccount(ds, studentUserId, studentId)) {
            throw new SecurityException("Only the student may request a self-service hall pass.");
        }

        long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.students WHERE id = ? AND status = N'active'")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Active student not found."));

        String cleanRoom = trimToNull(originRoom, 40);
        return issuePassInternal(
                ds, studentUserId, schoolId, studentId, null, cleanRoom, destinationId, "student", true);
    }

    public ActivePassView markReturned(DataSource ds, long actorUserId, long passId) {
        Objects.requireNonNull(ds, "ds");
        if (passId <= 0) {
            throw new IllegalArgumentException("passId must be positive.");
        }
        if (!accessService.isModuleEnabled(ds)) {
            throw new SecurityException("Hall Pass module is not enabled.");
        }

        PassHead head = loadPassHead(ds, passId);
        HallPassAccess access = accessService.accessForSchool(ds, actorUserId, head.schoolId());
        boolean allowedStaff = access.canIssue() || access.canMonitor() || access.canFreezeCampus();
        boolean allowedSelf = !allowedStaff && isOwnStudentPortalAccount(ds, actorUserId, head.studentId());
        if (!allowedStaff && !allowedSelf) {
            throw new SecurityException("Not authorized to mark this hall pass returned.");
        }
        if (!"active".equals(head.status()) && !"overdue".equals(head.status())) {
            throw new IllegalArgumentException("Hall pass is already closed.");
        }

        return inAuditedTx(ds, actorUserId, "Failed to mark hall pass returned", conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.hall_passes
                       SET status = N'completed',
                           returned_at = SYSUTCDATETIME(),
                           returned_by_user_id = ?,
                           clinic_arrival_status = CASE
                               WHEN clinic_arrival_status = N'arrived_clinic' THEN N'returned_from_clinic'
                               ELSE clinic_arrival_status
                           END,
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ?
                       AND status IN (N'active', N'overdue')
                    """)) {
                ps.setLong(1, actorUserId);
                ps.setLong(2, passId);
                if (ps.executeUpdate() != 1) {
                    throw new IllegalArgumentException("Hall pass is already closed.");
                }
            }
            return loadPassView(conn, passId)
                    .orElseThrow(() -> new IllegalStateException("Hall pass disappeared after update."));
        });
    }

    public ActivePassView cancelPass(DataSource ds, long actorUserId, long passId, String reason) {
        Objects.requireNonNull(ds, "ds");
        if (passId <= 0) {
            throw new IllegalArgumentException("passId must be positive.");
        }
        if (!accessService.isModuleEnabled(ds)) {
            throw new SecurityException("Hall Pass module is not enabled.");
        }

        PassHead head = loadPassHead(ds, passId);
        HallPassAccess access = accessService.accessForSchool(ds, actorUserId, head.schoolId());
        if (!access.canIssue() && !access.canMonitor() && !access.canFreezeCampus()) {
            throw new SecurityException("Not authorized to cancel hall passes for school " + head.schoolId());
        }
        if (!"active".equals(head.status()) && !"overdue".equals(head.status())) {
            throw new IllegalArgumentException("Hall pass is already closed.");
        }
        String cleanReason = trimToNull(reason, 240);

        return inAuditedTx(ds, actorUserId, "Failed to cancel hall pass", conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.hall_passes
                       SET status = N'cancelled',
                           returned_at = SYSUTCDATETIME(),
                           returned_by_user_id = ?,
                           cancel_reason = ?,
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ?
                       AND status IN (N'active', N'overdue')
                    """)) {
                ps.setLong(1, actorUserId);
                setNullableString(ps, 2, cleanReason);
                ps.setLong(3, passId);
                if (ps.executeUpdate() != 1) {
                    throw new IllegalArgumentException("Hall pass is already closed.");
                }
            }
            return loadPassView(conn, passId)
                    .orElseThrow(() -> new IllegalStateException("Hall pass disappeared after cancel."));
        });
    }

    public List<ActivePassView> listActivePassesForSchool(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        HallPassAccess access = accessService.accessForSchool(ds, actorUserId, schoolId);
        if (!access.canIssue() && !access.canMonitor() && !access.canFreezeCampus()) {
            throw new SecurityException("Not authorized to view hall passes for school " + schoolId);
        }
        markOverduePasses(ds, actorUserId, schoolId);
        Instant now = Instant.now();
        return JdbcClient.create(ds)
                .sql(ACTIVE_PASS_SELECT + """
                        WHERE hp.school_id = ?
                          AND hp.status IN (N'active', N'overdue')
                        ORDER BY CASE WHEN hp.expected_return_at < SYSUTCDATETIME() THEN 0 ELSE 1 END,
                                 hp.issued_at ASC, hp.id ASC
                        """)
                .param(schoolId)
                .query((rs, n) -> mapActivePass(rs, now))
                .list();
    }

    public Optional<ActivePassView> findActivePassForStudent(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0 || !accessService.isModuleEnabled(ds)) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        return JdbcClient.create(ds)
                .sql(ACTIVE_PASS_SELECT + """
                        WHERE hp.student_id = ?
                          AND hp.status IN (N'active', N'overdue')
                        """)
                .param(studentId)
                .query((rs, n) -> mapActivePass(rs, now))
                .optional();
    }

    // ---- Destinations & Occupancy --------------------------------------------------------------------------

    public List<DestinationOccupancyRow> listDestinationsWithOccupancy(DataSource ds, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (schoolId <= 0 || !accessService.isModuleEnabled(ds)) {
            return List.of();
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT d.id, d.school_id, d.code, d.name, d.category,
                               d.max_concurrent_occupancy,
                               COUNT(hp.id) AS active_count,
                               d.max_duration_minutes,
                               d.allow_student_self_request,
                               d.is_clinic_handoff,
                               d.active,
                               d.sort_order
                        FROM dbo.hall_pass_destinations AS d
                        LEFT JOIN dbo.hall_passes AS hp
                          ON hp.destination_id = d.id
                         AND hp.status IN (N'active', N'overdue')
                        WHERE d.school_id = ?
                        GROUP BY d.id, d.school_id, d.code, d.name, d.category,
                                 d.max_concurrent_occupancy, d.max_duration_minutes,
                                 d.allow_student_self_request, d.is_clinic_handoff,
                                 d.active, d.sort_order
                        ORDER BY d.sort_order ASC, d.name ASC, d.id ASC
                        """)
                .param(schoolId)
                .query(HallPassService::mapDestinationRow)
                .list();
    }

    public DestinationOccupancyRow saveDestination(
            DataSource ds,
            long actorUserId,
            long schoolId,
            Long id,
            String code,
            String name,
            String category,
            int maxConcurrentOccupancy,
            int maxDurationMinutes,
            boolean allowStudentSelfRequest,
            boolean isClinicHandoff,
            boolean active,
            int sortOrder) {
        Objects.requireNonNull(ds, "ds");
        HallPassAccess access = accessService.accessForSchool(ds, actorUserId, schoolId);
        if (!access.canManageDestinations()) {
            throw new SecurityException("Not authorized to manage hall pass destinations for school " + schoolId);
        }
        String cleanCode = requireTrim(code, "Destination code", 40);
        String cleanName = requireTrim(name, "Destination name", 120);
        String cleanCategory = requireIn(category, HallPassModels.CATEGORIES, "Destination category");
        if (maxConcurrentOccupancy < 1) {
            throw new IllegalArgumentException("Max concurrent occupancy must be at least 1.");
        }
        if (maxDurationMinutes < 1 || maxDurationMinutes > 120) {
            throw new IllegalArgumentException("Max duration minutes must be between 1 and 120.");
        }

        long savedId = inAuditedTx(ds, actorUserId, "Failed to save hall pass destination", conn -> {
            try (PreparedStatement check = conn.prepareStatement("""
                    SELECT id
                    FROM dbo.hall_pass_destinations
                    WHERE school_id = ? AND code = ?
                    """)) {
                check.setLong(1, schoolId);
                check.setString(2, cleanCode);
                try (ResultSet rs = check.executeQuery()) {
                    if (rs.next()) {
                        long existingId = rs.getLong(1);
                        if (id == null || id <= 0 || existingId != id.longValue()) {
                            throw new IllegalArgumentException(
                                    "A hall pass destination with code '" + cleanCode + "' already exists at this school.");
                        }
                    }
                }
            }
            if (id == null || id <= 0) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.hall_pass_destinations (
                            school_id, code, name, category, max_concurrent_occupancy, max_duration_minutes,
                            allow_student_self_request, is_clinic_handoff, active, sort_order
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, schoolId);
                    ps.setString(2, cleanCode);
                    ps.setString(3, cleanName);
                    ps.setString(4, cleanCategory);
                    ps.setInt(5, maxConcurrentOccupancy);
                    ps.setInt(6, maxDurationMinutes);
                    ps.setBoolean(7, allowStudentSelfRequest);
                    ps.setBoolean(8, isClinicHandoff);
                    ps.setBoolean(9, active);
                    ps.setInt(10, sortOrder);
                    return readGeneratedId(ps);
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.hall_pass_destinations
                       SET code = ?,
                           name = ?,
                           category = ?,
                           max_concurrent_occupancy = ?,
                           max_duration_minutes = ?,
                           allow_student_self_request = ?,
                           is_clinic_handoff = ?,
                           active = ?,
                           sort_order = ?,
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ? AND school_id = ?
                    """)) {
                ps.setString(1, cleanCode);
                ps.setString(2, cleanName);
                ps.setString(3, cleanCategory);
                ps.setInt(4, maxConcurrentOccupancy);
                ps.setInt(5, maxDurationMinutes);
                ps.setBoolean(6, allowStudentSelfRequest);
                ps.setBoolean(7, isClinicHandoff);
                ps.setBoolean(8, active);
                ps.setInt(9, sortOrder);
                ps.setLong(10, id);
                ps.setLong(11, schoolId);
                if (ps.executeUpdate() != 1) {
                    throw new IllegalArgumentException("Hall pass destination not found for this school.");
                }
                return id;
            }
        });

        return JdbcClient.create(ds)
                .sql("""
                        SELECT d.id, d.school_id, d.code, d.name, d.category,
                               d.max_concurrent_occupancy,
                               COUNT(hp.id) AS active_count,
                               d.max_duration_minutes,
                               d.allow_student_self_request,
                               d.is_clinic_handoff,
                               d.active,
                               d.sort_order
                        FROM dbo.hall_pass_destinations AS d
                        LEFT JOIN dbo.hall_passes AS hp
                          ON hp.destination_id = d.id
                         AND hp.status IN (N'active', N'overdue')
                        WHERE d.id = ?
                        GROUP BY d.id, d.school_id, d.code, d.name, d.category,
                                 d.max_concurrent_occupancy, d.max_duration_minutes,
                                 d.allow_student_self_request, d.is_clinic_handoff,
                                 d.active, d.sort_order
                        """)
                .param(savedId)
                .query(HallPassService::mapDestinationRow)
                .single();
    }

    // ---- Confidential Encounter Guards ---------------------------------------------------------------------

    public List<EncounterGuardRow> listEncounterGuards(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        HallPassAccess access = accessService.accessForSchool(ds, actorUserId, schoolId);
        if (!access.canManageEncounterGuards()) {
            throw new SecurityException("Not authorized to view encounter guards for school " + schoolId);
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT g.id, g.school_id,
                               g.student_a_id, sa.last_name + N', ' + sa.first_name AS student_a_name,
                               g.student_b_id, sb.last_name + N', ' + sb.first_name AS student_b_name,
                               g.reason_code, g.admin_notes, g.active, g.starts_on, g.ends_on
                        FROM dbo.hall_pass_encounter_guards AS g
                        JOIN dbo.students AS sa ON sa.id = g.student_a_id
                        JOIN dbo.students AS sb ON sb.id = g.student_b_id
                        WHERE g.school_id = ?
                        ORDER BY g.active DESC, g.id DESC
                        """)
                .param(schoolId)
                .query(HallPassService::mapEncounterGuardRow)
                .list();
    }

    public EncounterGuardRow saveEncounterGuard(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long student1Id,
            long student2Id,
            String reasonCode,
            String adminNotes,
            LocalDate startsOn,
            LocalDate endsOn) {
        Objects.requireNonNull(ds, "ds");
        HallPassAccess access = accessService.accessForSchool(ds, actorUserId, schoolId);
        if (!access.canManageEncounterGuards()) {
            throw new SecurityException("Not authorized to manage encounter guards for school " + schoolId);
        }
        if (student1Id <= 0 || student2Id <= 0) {
            throw new IllegalArgumentException("Both student IDs must be positive.");
        }
        if (student1Id == student2Id) {
            throw new IllegalArgumentException("Encounter guard requires two distinct students.");
        }
        long studentAId = Math.min(student1Id, student2Id);
        long studentBId = Math.max(student1Id, student2Id);

        requireStudentAtSchool(ds, studentAId, schoolId);
        requireStudentAtSchool(ds, studentBId, schoolId);

        String cleanReason = trimToNull(reasonCode, 32);
        if (cleanReason == null) {
            cleanReason = "safety_separation";
        }
        String cleanNotes = trimToNull(adminNotes, 500);
        LocalDate effectiveStart = startsOn != null ? startsOn : LocalDate.now(ZoneOffset.UTC);
        if (endsOn != null && endsOn.isBefore(effectiveStart)) {
            throw new IllegalArgumentException("End date cannot be before start date.");
        }

        final String finalReason = cleanReason;
        long guardId = inAuditedTx(ds, actorUserId, "Failed to save encounter guard", conn -> {
            Long existingActiveId = null;
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT id
                    FROM dbo.hall_pass_encounter_guards WITH (UPDLOCK, HOLDLOCK)
                    WHERE school_id = ? AND student_a_id = ? AND student_b_id = ? AND active = 1
                    """)) {
                ps.setLong(1, schoolId);
                ps.setLong(2, studentAId);
                ps.setLong(3, studentBId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        existingActiveId = rs.getLong(1);
                    }
                }
            }
            if (existingActiveId != null) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.hall_pass_encounter_guards
                           SET reason_code = ?,
                               admin_notes = ?,
                               starts_on = ?,
                               ends_on = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setString(1, finalReason);
                    setNullableString(ps, 2, cleanNotes);
                    ps.setDate(3, Date.valueOf(effectiveStart));
                    setNullableDate(ps, 4, endsOn);
                    ps.setLong(5, existingActiveId);
                    ps.executeUpdate();
                }
                return existingActiveId;
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.hall_pass_encounter_guards (
                        school_id, student_a_id, student_b_id, reason_code, admin_notes,
                        active, starts_on, ends_on, created_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, schoolId);
                ps.setLong(2, studentAId);
                ps.setLong(3, studentBId);
                ps.setString(4, finalReason);
                setNullableString(ps, 5, cleanNotes);
                ps.setDate(6, Date.valueOf(effectiveStart));
                setNullableDate(ps, 7, endsOn);
                ps.setLong(8, actorUserId);
                return readGeneratedId(ps);
            }
        });

        return JdbcClient.create(ds)
                .sql("""
                        SELECT g.id, g.school_id,
                               g.student_a_id, sa.last_name + N', ' + sa.first_name AS student_a_name,
                               g.student_b_id, sb.last_name + N', ' + sb.first_name AS student_b_name,
                               g.reason_code, g.admin_notes, g.active, g.starts_on, g.ends_on
                        FROM dbo.hall_pass_encounter_guards AS g
                        JOIN dbo.students AS sa ON sa.id = g.student_a_id
                        JOIN dbo.students AS sb ON sb.id = g.student_b_id
                        WHERE g.id = ?
                        """)
                .param(guardId)
                .query(HallPassService::mapEncounterGuardRow)
                .single();
    }

    public void deactivateEncounterGuard(DataSource ds, long actorUserId, long guardId) {
        Objects.requireNonNull(ds, "ds");
        if (guardId <= 0) {
            throw new IllegalArgumentException("guardId must be positive.");
        }
        Long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.hall_pass_encounter_guards WHERE id = ?")
                .param(guardId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Encounter guard not found."));

        HallPassAccess access = accessService.accessForSchool(ds, actorUserId, schoolId);
        if (!access.canManageEncounterGuards()) {
            throw new SecurityException("Not authorized to manage encounter guards for school " + schoolId);
        }

        inAuditedTx(ds, actorUserId, "Failed to deactivate encounter guard", conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.hall_pass_encounter_guards
                       SET active = 0, updated_at = SYSUTCDATETIME()
                     WHERE id = ? AND active = 1
                    """)) {
                ps.setLong(1, guardId);
                ps.executeUpdate();
            }
            return null;
        });
    }

    // ---- Campus Freeze Controls ----------------------------------------------------------------------------

    public CampusFreezeState getFreezeState(DataSource ds, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (schoolId <= 0 || !accessService.isModuleEnabled(ds)) {
            return CampusFreezeState.inactive(schoolId);
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (1) school_id, freeze_kind, reason, activated_at, activated_by_user_id
                        FROM dbo.campus_pass_freezes
                        WHERE school_id = ? AND active = 1
                        ORDER BY activated_at DESC, id DESC
                        """)
                .param(schoolId)
                .query((rs, n) -> new CampusFreezeState(
                        true,
                        rs.getLong("school_id"),
                        rs.getString("freeze_kind"),
                        rs.getString("reason"),
                        toUtcInstant(rs.getTimestamp("activated_at")),
                        nullableLong(rs, "activated_by_user_id")))
                .optional()
                .orElseGet(() -> CampusFreezeState.inactive(schoolId));
    }

    public CampusFreezeState activateFreeze(
            DataSource ds, long actorUserId, long schoolId, String freezeKind, String reason) {
        Objects.requireNonNull(ds, "ds");
        HallPassAccess access = accessService.accessForSchool(ds, actorUserId, schoolId);
        if (!access.canFreezeCampus()) {
            throw new SecurityException("Not authorized to freeze campus hall passes for school " + schoolId);
        }
        String cleanKind = requireIn(freezeKind, HallPassModels.FREEZE_KINDS, "Freeze kind");
        String cleanReason = trimToNull(reason, 240);

        return inAuditedTx(ds, actorUserId, "Failed to activate campus pass freeze", conn -> {
            lockSchoolRow(conn, schoolId);

            Long existingId = null;
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT id
                    FROM dbo.campus_pass_freezes WITH (UPDLOCK, HOLDLOCK)
                    WHERE school_id = ? AND active = 1
                    """)) {
                ps.setLong(1, schoolId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        existingId = rs.getLong(1);
                    }
                }
            }

            if (existingId != null) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.campus_pass_freezes
                           SET freeze_kind = ?,
                               reason = ?,
                               activated_by_user_id = ?,
                               activated_at = SYSUTCDATETIME(),
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setString(1, cleanKind);
                    setNullableString(ps, 2, cleanReason);
                    ps.setLong(3, actorUserId);
                    ps.setLong(4, existingId);
                    ps.executeUpdate();
                }
            } else {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.campus_pass_freezes (
                            school_id, active, freeze_kind, reason, activated_by_user_id, activated_at
                        )
                        VALUES (?, 1, ?, ?, ?, SYSUTCDATETIME())
                        """)) {
                    ps.setLong(1, schoolId);
                    ps.setString(2, cleanKind);
                    setNullableString(ps, 3, cleanReason);
                    ps.setLong(4, actorUserId);
                    ps.executeUpdate();
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT TOP (1) school_id, freeze_kind, reason, activated_at, activated_by_user_id
                    FROM dbo.campus_pass_freezes
                    WHERE school_id = ? AND active = 1
                    """)) {
                ps.setLong(1, schoolId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return new CampusFreezeState(
                                true,
                                rs.getLong("school_id"),
                                rs.getString("freeze_kind"),
                                rs.getString("reason"),
                                toUtcInstant(rs.getTimestamp("activated_at")),
                                nullableLong(rs, "activated_by_user_id"));
                    }
                }
            }
            return CampusFreezeState.inactive(schoolId);
        });
    }

    public CampusFreezeState liftFreeze(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        HallPassAccess access = accessService.accessForSchool(ds, actorUserId, schoolId);
        if (!access.canFreezeCampus()) {
            throw new SecurityException("Not authorized to lift campus hall pass freeze for school " + schoolId);
        }

        inAuditedTx(ds, actorUserId, "Failed to lift campus pass freeze", conn -> {
            lockSchoolRow(conn, schoolId);
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.campus_pass_freezes
                       SET active = 0,
                           lifted_by_user_id = ?,
                           lifted_at = SYSUTCDATETIME(),
                           updated_at = SYSUTCDATETIME()
                     WHERE school_id = ? AND active = 1
                    """)) {
                ps.setLong(1, actorUserId);
                ps.setLong(2, schoolId);
                ps.executeUpdate();
            }
            return null;
        });

        return CampusFreezeState.inactive(schoolId);
    }

    // ---- Transactional Pass Issuance Core ------------------------------------------------------------------

    private record DestLock(
            long id,
            int maxConcurrentOccupancy,
            int maxDurationMinutes,
            boolean allowStudentSelfRequest,
            boolean isClinicHandoff,
            boolean active) {}

    private IssuePassResult issuePassInternal(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long studentId,
            Long originSectionId,
            String originRoom,
            long destinationId,
            String initiatedByRole,
            boolean studentSelfRequest) {
        return inAuditedTx(ds, actorUserId, "Failed to issue hall pass", conn -> {
            // Deterministic lock ordering: school -> freeze -> destination -> active school passes -> guards.
            lockSchoolRow(conn, schoolId);

            // 1. Check instant campus freeze.
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT TOP (1) id
                    FROM dbo.campus_pass_freezes WITH (UPDLOCK, HOLDLOCK)
                    WHERE school_id = ? AND active = 1
                    """)) {
                ps.setLong(1, schoolId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return new IssuePassResult(
                                PassOutcome.CAMPUS_FROZEN,
                                "Hall passes are currently frozen for this campus.",
                                null);
                    }
                }
            }

            // 2. Lock target destination row.
            DestLock dest = lockDestination(conn, destinationId, schoolId);
            if (!dest.active()) {
                return new IssuePassResult(
                        PassOutcome.DESTINATION_DISABLED,
                        "This hall pass destination is currently disabled.",
                        null);
            }
            if (studentSelfRequest && !dest.allowStudentSelfRequest()) {
                return new IssuePassResult(
                        PassOutcome.SELF_REQUEST_NOT_ALLOWED,
                        "Student self-requests are not allowed for this destination.",
                        null);
            }

            // 3. Lock all currently active/overdue passes in this school.
            Set<Long> activeStudentIds = new HashSet<>();
            int destinationActiveCount = 0;
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT student_id, destination_id
                    FROM dbo.hall_passes WITH (UPDLOCK, HOLDLOCK)
                    WHERE school_id = ?
                      AND status IN (N'active', N'overdue')
                    """)) {
                ps.setLong(1, schoolId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long activeSid = rs.getLong("student_id");
                        long activeDid = rs.getLong("destination_id");
                        activeStudentIds.add(activeSid);
                        if (activeDid == dest.id()) {
                            destinationActiveCount++;
                        }
                    }
                }
            }

            // Also guard against an active pass for this student in any school (unique filtered index).
            if (activeStudentIds.contains(studentId) || hasAnyActivePass(conn, studentId)) {
                return new IssuePassResult(
                        PassOutcome.ALREADY_OUT,
                        "Student already has an active hall pass.",
                        null);
            }

            // 4. Silent bidirectional encounter-guard check against all currently active/overdue students in school.
            if (!activeStudentIds.isEmpty() && hasActiveGuardedPeerOut(conn, schoolId, studentId, activeStudentIds)) {
                return new IssuePassResult(
                        PassOutcome.TEMPORARILY_UNAVAILABLE,
                        HallPassModels.NEUTRAL_UNAVAILABLE_MESSAGE,
                        null);
            }

            // 5. Enforce destination concurrent occupancy cap.
            if (destinationActiveCount >= dest.maxConcurrentOccupancy()) {
                return new IssuePassResult(
                        PassOutcome.CAP_REACHED,
                        "This destination is currently at maximum occupancy.",
                        null);
            }

            // 6. Insert new pass with UTC timestamps and neutral clinic handoff state.
            String clinicStatus = dest.isClinicHandoff() ? "pending_clinic" : "none";
            long passId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.hall_passes (
                        school_id, student_id, origin_section_id, destination_id, origin_room,
                        initiated_by_role, issued_by_user_id, status,
                        issued_at, expected_return_at, clinic_arrival_status
                    )
                    VALUES (
                        ?, ?, ?, ?, ?,
                        ?, ?, N'active',
                        SYSUTCDATETIME(), DATEADD(MINUTE, ?, SYSUTCDATETIME()), ?
                    );
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, schoolId);
                ps.setLong(2, studentId);
                setNullableLong(ps, 3, originSectionId);
                ps.setLong(4, destinationId);
                setNullableString(ps, 5, originRoom);
                ps.setString(6, initiatedByRole);
                ps.setLong(7, actorUserId);
                ps.setInt(8, dest.maxDurationMinutes());
                ps.setString(9, clinicStatus);
                passId = readGeneratedId(ps);
            }

            ActivePassView view = loadPassView(conn, passId)
                    .orElseThrow(() -> new IllegalStateException("Issued hall pass could not be reloaded."));
            return new IssuePassResult(PassOutcome.ISSUED, "Pass issued.", view);
        });
    }

    private static void lockSchoolRow(Connection conn, long schoolId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM dbo.schools WITH (UPDLOCK, HOLDLOCK) WHERE id = ?")) {
            ps.setLong(1, schoolId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("School not found: " + schoolId);
                }
            }
        }
    }

    private static DestLock lockDestination(Connection conn, long destinationId, long schoolId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, max_concurrent_occupancy, max_duration_minutes,
                       allow_student_self_request, is_clinic_handoff, active
                FROM dbo.hall_pass_destinations WITH (UPDLOCK, HOLDLOCK)
                WHERE id = ? AND school_id = ?
                """)) {
            ps.setLong(1, destinationId);
            ps.setLong(2, schoolId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Hall pass destination not found for this school.");
                }
                return new DestLock(
                        rs.getLong("id"),
                        rs.getInt("max_concurrent_occupancy"),
                        rs.getInt("max_duration_minutes"),
                        rs.getBoolean("allow_student_self_request"),
                        rs.getBoolean("is_clinic_handoff"),
                        rs.getBoolean("active"));
            }
        }
    }

    private static boolean hasAnyActivePass(Connection conn, long studentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.hall_passes WITH (UPDLOCK, HOLDLOCK)
                WHERE student_id = ? AND status IN (N'active', N'overdue')
                """)) {
            ps.setLong(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean hasActiveGuardedPeerOut(
            Connection conn, long schoolId, long studentId, Set<Long> activeStudentIds) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT CASE WHEN student_a_id = ? THEN student_b_id ELSE student_a_id END AS peer_id
                FROM dbo.hall_pass_encounter_guards WITH (UPDLOCK, HOLDLOCK)
                WHERE school_id = ?
                  AND active = 1
                  AND (student_a_id = ? OR student_b_id = ?)
                  AND starts_on <= CAST(SYSUTCDATETIME() AS DATE)
                  AND (ends_on IS NULL OR ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, schoolId);
            ps.setLong(3, studentId);
            ps.setLong(4, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long peerId = rs.getLong("peer_id");
                    if (activeStudentIds.contains(peerId)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // ---- Overdue Maintenance & Projections -----------------------------------------------------------------

    private static final String ACTIVE_PASS_SELECT = """
            SELECT hp.id, hp.school_id, hp.student_id,
                   st.last_name + N', ' + st.first_name AS student_name,
                   st.sis_id AS student_sis_id,
                   hp.origin_section_id, hp.origin_room,
                   hp.destination_id, d.name AS destination_name, d.category AS destination_category,
                   d.is_clinic_handoff, hp.initiated_by_role, hp.status,
                   hp.issued_at, hp.expected_return_at, hp.returned_at, hp.clinic_arrival_status
            FROM dbo.hall_passes AS hp
            JOIN dbo.students AS st ON st.id = hp.student_id
            JOIN dbo.hall_pass_destinations AS d ON d.id = hp.destination_id
            """;

    private void markOverduePasses(DataSource ds, long actorUserId, long schoolId) {
        Integer overdueCount = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.hall_passes
                        WHERE school_id = ?
                          AND status = N'active'
                          AND expected_return_at < SYSUTCDATETIME()
                        """)
                .param(schoolId)
                .query(Integer.class)
                .single();
        if (overdueCount == null || overdueCount == 0) {
            return;
        }
        inAuditedTx(ds, actorUserId, "Failed to update overdue hall passes", conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.hall_passes
                       SET status = N'overdue', updated_at = SYSUTCDATETIME()
                     WHERE school_id = ?
                       AND status = N'active'
                       AND expected_return_at < SYSUTCDATETIME()
                    """)) {
                ps.setLong(1, schoolId);
                ps.executeUpdate();
            }
            return null;
        });
    }

    private static Optional<ActivePassView> loadPassView(Connection conn, long passId) throws SQLException {
        Instant now = Instant.now();
        try (PreparedStatement ps = conn.prepareStatement(ACTIVE_PASS_SELECT + " WHERE hp.id = ?")) {
            ps.setLong(1, passId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapActivePass(rs, now));
            }
        }
    }

    private static ActivePassView mapActivePass(ResultSet rs, Instant now) throws SQLException {
        Instant issuedAt = toUtcInstant(rs.getTimestamp("issued_at"));
        Instant expectedReturnAt = toUtcInstant(rs.getTimestamp("expected_return_at"));
        Instant returnedAt = toUtcInstant(rs.getTimestamp("returned_at"));
        String status = rs.getString("status");
        long remainingSeconds;
        if (returnedAt != null || (!"active".equals(status) && !"overdue".equals(status))) {
            remainingSeconds = 0L;
        } else {
            remainingSeconds = Duration.between(now, expectedReturnAt).getSeconds();
            if (remainingSeconds < 0 && "active".equals(status)) {
                status = "overdue";
            }
        }
        return new ActivePassView(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getLong("student_id"),
                rs.getString("student_name"),
                rs.getString("student_sis_id"),
                nullableLong(rs, "origin_section_id"),
                rs.getString("origin_room"),
                rs.getLong("destination_id"),
                rs.getString("destination_name"),
                rs.getString("destination_category"),
                rs.getBoolean("is_clinic_handoff"),
                rs.getString("initiated_by_role"),
                status,
                issuedAt,
                expectedReturnAt,
                returnedAt,
                remainingSeconds,
                rs.getString("clinic_arrival_status"));
    }

    private static DestinationOccupancyRow mapDestinationRow(ResultSet rs, int rowNum) throws SQLException {
        return new DestinationOccupancyRow(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("code"),
                rs.getString("name"),
                rs.getString("category"),
                rs.getInt("max_concurrent_occupancy"),
                rs.getInt("active_count"),
                rs.getInt("max_duration_minutes"),
                rs.getBoolean("allow_student_self_request"),
                rs.getBoolean("is_clinic_handoff"),
                rs.getBoolean("active"),
                rs.getInt("sort_order"));
    }

    private static EncounterGuardRow mapEncounterGuardRow(ResultSet rs, int rowNum) throws SQLException {
        Date starts = rs.getDate("starts_on");
        Date ends = rs.getDate("ends_on");
        return new EncounterGuardRow(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getLong("student_a_id"),
                rs.getString("student_a_name"),
                rs.getLong("student_b_id"),
                rs.getString("student_b_name"),
                rs.getString("reason_code"),
                rs.getString("admin_notes"),
                rs.getBoolean("active"),
                starts == null ? null : starts.toLocalDate(),
                ends == null ? null : ends.toLocalDate());
    }

    // ---- Validation & Identity Helpers ---------------------------------------------------------------------

    private record PassHead(long id, long schoolId, long studentId, String status) {}

    private static PassHead loadPassHead(DataSource ds, long passId) {
        return JdbcClient.create(ds)
                .sql("SELECT id, school_id, student_id, status FROM dbo.hall_passes WHERE id = ?")
                .param(passId)
                .query((rs, n) -> new PassHead(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getLong("student_id"),
                        rs.getString("status")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Hall pass not found."));
    }

    private static void requireStudentAtSchool(DataSource ds, long studentId, long schoolId) {
        Integer found = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.students AS st
                        WHERE st.id = ?
                          AND st.status = N'active'
                          AND (
                              st.school_id = ?
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.student_schedules AS ss
                                  JOIN dbo.sections AS sec ON sec.id = ss.section_id
                                  WHERE ss.student_id = st.id
                                    AND ss.status = N'active'
                                    AND sec.active = 1
                                    AND (sec.school_id = ? OR sec.host_school_id = ?)
                              )
                          )
                        """)
                .params(studentId, schoolId, schoolId, schoolId)
                .query(Integer.class)
                .single();
        if (found == null || found == 0) {
            throw new IllegalArgumentException("Active student not found at this school.");
        }
    }

    private static String resolveOriginRoom(
            DataSource ds, long schoolId, Long originSectionId, String originRoom) {
        String cleanRoom = trimToNull(originRoom, 40);
        if (originSectionId == null) {
            return cleanRoom;
        }
        Optional<String> sectionRoom = JdbcClient.create(ds)
                .sql("""
                        SELECT COALESCE(room, N'')
                        FROM dbo.sections
                        WHERE id = ?
                          AND (school_id = ? OR host_school_id = ?)
                        """)
                .params(originSectionId, schoolId, schoolId)
                .query(String.class)
                .optional();
        if (sectionRoom.isEmpty()) {
            throw new IllegalArgumentException("Origin section does not belong to this school.");
        }
        return cleanRoom != null ? cleanRoom : trimToNull(sectionRoom.get(), 40);
    }

    /**
     * Verifies that {@code userId} is an active user linked as the student's own portal account (via
     * {@code dbo.student_portal_accounts} or {@code dbo.students.custom_fields_json -> $.portalUserId} /
     * {@code edlink_id}) and is NOT a guardian account.
     */
    static boolean isOwnStudentPortalAccount(DataSource ds, long userId, long studentId) {
        if (userId <= 0 || studentId <= 0) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Integer isGuardian = jdbc.sql("SELECT COUNT(*) FROM dbo.guardians WHERE user_id = ?")
                .param(userId)
                .query(Integer.class)
                .single();
        if (isGuardian != null && isGuardian > 0) {
            return false;
        }
        Integer linked = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.students AS s
                JOIN dbo.users AS u ON u.id = ? AND u.status = N'active'
                WHERE s.id = ?
                  AND s.status = N'active'
                  AND (
                      EXISTS (
                          SELECT 1
                          FROM dbo.student_portal_accounts AS spa
                          WHERE spa.student_id = s.id
                            AND spa.user_id = u.id
                            AND spa.enabled = 1
                            AND spa.revoked_at IS NULL
                      )
                      OR TRY_CAST(JSON_VALUE(s.custom_fields_json, N'$.portalUserId') AS BIGINT) = u.id
                      OR (s.edlink_id IS NOT NULL AND u.edlink_id IS NOT NULL AND s.edlink_id = u.edlink_id)
                  )
                """)
                .params(userId, studentId)
                .query(Integer.class)
                .single();
        return linked != null && linked > 0;
    }

    private static <T> T inAuditedTx(
            DataSource ds,
            long actorUserId,
            String errorMessage,
            ActorContextConnection.ConnectionCallback<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean previousAutoCommit = conn.getAutoCommit();
                if (previousAutoCommit) {
                    conn.setAutoCommit(false);
                }
                boolean committed = false;
                try {
                    T result = work.doInConnection(conn);
                    if (previousAutoCommit) {
                        conn.commit();
                    }
                    committed = true;
                    return result;
                } finally {
                    if (previousAutoCommit) {
                        if (!committed) {
                            try {
                                conn.rollback();
                            } catch (SQLException ignored) {
                                // Original exception takes precedence; ActorContextConnection also guards reset.
                            }
                        }
                        try {
                            conn.setAutoCommit(true);
                        } catch (SQLException ignored) {
                            // Handled by connection release/eviction.
                        }
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException(errorMessage, e);
        }
    }

    private static long readGeneratedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        return rs.getLong(1);
                    }
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }

    private static String normalizeInitiatedByRole(String raw, String defaultRole) {
        String clean = trimToNull(raw, 16);
        String normalized = (clean == null ? defaultRole : clean).toLowerCase(Locale.ROOT);
        if (!HallPassModels.INITIATED_BY_ROLES.contains(normalized)) {
            throw new IllegalArgumentException("Invalid initiatedByRole: " + raw);
        }
        return normalized;
    }

    private static String requireIn(String raw, Set<String> allowed, String field) {
        String clean = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(clean)) {
            throw new IllegalArgumentException(field + " is invalid: " + raw);
        }
        return clean;
    }

    private static String requireTrim(String raw, String field, int maxLen) {
        String clean = trimToNull(raw, maxLen);
        if (clean == null) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return clean;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int index, LocalDate value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DATE);
        } else {
            ps.setDate(index, Date.valueOf(value));
        }
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }
}
