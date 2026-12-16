package org.hydrogen.domain.registrar;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.DuplicateCandidatePair;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergeDashboard;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergeLogRow;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergePreview;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergeResult;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Transactional student and guardian duplicate detection and merge engine ({@code V056}).
 *
 * <p>Serializes every merge under {@link AppLockService} ({@code registrar:merge:{minId}:{maxId}})
 * and runs all audited SQL mutations inside one {@link ActorContextConnection} transaction so
 * SQL Server's set-based {@code dbo.record_changes} triggers capture {@code sis_actor_user_id}.
 */
@Service
public class StudentMergeService {

    private static final int LOCK_TIMEOUT_SECONDS = 15;
    private static final int MAX_REASON_LENGTH = 500;
    private static final int SQL_INVALID_OBJECT_NAME = 208;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final List<String> CHILD_TABLES = List.of(
            "enrollments",
            "student_schedules",
            "attendance_records",
            "gradebook_scores",
            "transcript_entries",
            "student_guardians",
            "household_members",
            "emergency_contacts",
            "student_photos",
            "asset_assignments",
            "fee_student_obligations",
            "support_plans",
            "residency_change_requests",
            "student_portal_accounts");

    private final StudentScopeService studentScopeService;
    private final AppLockService appLockService;

    @Autowired
    public StudentMergeService(
            StudentScopeService studentScopeService,
            ObjectProvider<AppLockService> appLockServiceProvider) {
        this(
                studentScopeService,
                appLockServiceProvider == null
                        ? new AppLockService()
                        : Objects.requireNonNullElseGet(appLockServiceProvider.getIfAvailable(), AppLockService::new));
    }

    public StudentMergeService(StudentScopeService studentScopeService, AppLockService appLockService) {
        this.studentScopeService = Objects.requireNonNull(studentScopeService, "studentScopeService");
        this.appLockService = Objects.requireNonNullElseGet(appLockService, AppLockService::new);
    }

    public StudentMergeService() {
        this(new StudentScopeService(), new AppLockService());
    }

    /**
     * Returns {@code true} when {@code actorUserId} is an active user with an active, non-ended
     * role assignment holding {@code registrar.merge}.
     */
    public boolean canMerge(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        Long count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = ?
                        """)
                .params(actorUserId, RegistrarDataOpsModels.PERM_MERGE)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    /**
     * Detects likely duplicate non-merged students within the actor's {@link StudentScopeService} scope
     * and loads recent {@code dbo.student_merge_log} history rows.
     */
    public StudentMergeDashboard loadDashboard(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (!canMerge(ds, actorUserId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "You do not have permission to access student and guardian merge tools.");
        }

        ScopeFilter filter = studentScopeService.viewFilter(ds, actorUserId);
        if (filter.isNone()) {
            return new StudentMergeDashboard(List.of(), List.of(), true);
        }

        JdbcClient jdbc = JdbcClient.create(ds);

        String duplicateSql = """
                WITH visible_students AS (
                    SELECT s.id, s.sis_id, s.uic, s.state_student_id,
                           s.first_name, s.last_name, s.birth_date, s.grade_level,
                           COALESCE(sc.name, N'') AS school_name
                    FROM dbo.students AS s
                    LEFT JOIN dbo.schools AS sc ON sc.id = s.school_id
                    WHERE s.status COLLATE DATABASE_DEFAULT <> N'merged'
                      AND s.merged_into_student_id IS NULL
                      AND (%s)
                )
                SELECT TOP (100)
                    a.id AS primary_id,
                    a.first_name AS primary_first,
                    a.last_name AS primary_last,
                    a.sis_id AS primary_sis_id,
                    COALESCE(a.state_student_id, a.uic) AS primary_state_id,
                    a.school_name AS primary_school,
                    a.grade_level AS primary_grade,
                    a.birth_date AS primary_dob,
                    b.id AS dup_id,
                    b.first_name AS dup_first,
                    b.last_name AS dup_last,
                    b.sis_id AS dup_sis_id,
                    COALESCE(b.state_student_id, b.uic) AS dup_state_id,
                    b.school_name AS dup_school,
                    b.grade_level AS dup_grade,
                    b.birth_date AS dup_dob
                FROM visible_students AS a
                JOIN visible_students AS b ON b.id > a.id
                WHERE (LTRIM(RTRIM(a.last_name)) = LTRIM(RTRIM(b.last_name))
                       AND LTRIM(RTRIM(a.first_name)) = LTRIM(RTRIM(b.first_name)))
                   OR (a.birth_date IS NOT NULL
                       AND b.birth_date IS NOT NULL
                       AND a.birth_date = b.birth_date
                       AND LTRIM(RTRIM(a.last_name)) = LTRIM(RTRIM(b.last_name)))
                ORDER BY
                    CASE
                        WHEN LTRIM(RTRIM(a.last_name)) = LTRIM(RTRIM(b.last_name))
                         AND LTRIM(RTRIM(a.first_name)) = LTRIM(RTRIM(b.first_name))
                         AND a.birth_date IS NOT NULL AND a.birth_date = b.birth_date THEN 0
                        WHEN LTRIM(RTRIM(a.last_name)) = LTRIM(RTRIM(b.last_name))
                         AND LTRIM(RTRIM(a.first_name)) = LTRIM(RTRIM(b.first_name)) THEN 1
                        ELSE 2
                    END,
                    a.last_name, a.first_name, a.id, b.id
                """.formatted(filter.sql());

        List<DuplicateCandidatePair> duplicates = jdbc.sql(duplicateSql)
                .params(filter.params())
                .query((rs, rowNum) -> {
                    String pFirst = trimToEmpty(rs.getString("primary_first"));
                    String pLast = trimToEmpty(rs.getString("primary_last"));
                    String dFirst = trimToEmpty(rs.getString("dup_first"));
                    String dLast = trimToEmpty(rs.getString("dup_last"));
                    LocalDate pDob = rs.getObject("primary_dob", LocalDate.class);
                    LocalDate dDob = rs.getObject("dup_dob", LocalDate.class);
                    boolean sameName = pLast.equalsIgnoreCase(dLast) && pFirst.equalsIgnoreCase(dFirst);
                    boolean sameDob = pDob != null && pDob.equals(dDob);
                    String matchReason;
                    if (sameName && sameDob) {
                        matchReason = "Exact name & date of birth match";
                    } else if (sameName) {
                        matchReason = "Exact first & last name match";
                    } else {
                        matchReason = "Matching date of birth & last name";
                    }
                    return new DuplicateCandidatePair(
                            rs.getLong("primary_id"),
                            formatFullName(pFirst, pLast),
                            trimToEmpty(rs.getString("primary_sis_id")),
                            trimToNull(rs.getString("primary_state_id")),
                            trimToEmpty(rs.getString("primary_school")),
                            trimToEmpty(rs.getString("primary_grade")),
                            rs.getLong("dup_id"),
                            formatFullName(dFirst, dLast),
                            trimToEmpty(rs.getString("dup_sis_id")),
                            trimToNull(rs.getString("dup_state_id")),
                            trimToEmpty(rs.getString("dup_school")),
                            trimToEmpty(rs.getString("dup_grade")),
                            matchReason);
                })
                .list();

        String historySql = """
                SELECT TOP (50)
                    ml.id,
                    ml.survivor_student_id,
                    s.first_name AS survivor_first,
                    s.last_name AS survivor_last,
                    ml.retired_student_id,
                    r.first_name AS retired_first,
                    r.last_name AS retired_last,
                    ml.retired_sis_id,
                    ml.summary_json,
                    u.display_name AS merged_by_name,
                    ml.merged_at
                FROM dbo.student_merge_log AS ml
                JOIN dbo.students AS s ON s.id = ml.survivor_student_id
                JOIN dbo.students AS r ON r.id = ml.retired_student_id
                JOIN dbo.users AS u ON u.id = ml.merged_by_user_id
                WHERE (%s)
                ORDER BY ml.merged_at DESC, ml.id DESC
                """.formatted(filter.sql());

        List<StudentMergeLogRow> history = jdbc.sql(historySql)
                .params(filter.params())
                .query((rs, rowNum) -> new StudentMergeLogRow(
                        rs.getLong("id"),
                        rs.getLong("survivor_student_id"),
                        formatFullName(rs.getString("survivor_first"), rs.getString("survivor_last")),
                        rs.getLong("retired_student_id"),
                        formatFullName(rs.getString("retired_first"), rs.getString("retired_last")),
                        trimToEmpty(rs.getString("retired_sis_id")),
                        trimToEmpty(rs.getString("summary_json")),
                        trimToEmpty(rs.getString("merged_by_name")),
                        readUtcInstant(rs, "merged_at")))
                .list();

        return new StudentMergeDashboard(duplicates, history, true);
    }

    /**
     * Previews merging {@code retiredStudentId} into {@code survivorStudentId}, counting child records
     * to be repointed and flagging identifier or portal conflicts.
     */
    public StudentMergePreview previewMerge(
            DataSource ds, long actorUserId, long survivorStudentId, long retiredStudentId) {
        Objects.requireNonNull(ds, "ds");
        requireMergeAccess(ds, actorUserId);
        validateDistinctPositiveIds("student", survivorStudentId, retiredStudentId);
        requireStudentsInScope(ds, actorUserId, survivorStudentId, retiredStudentId);

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentSnapshot survivor = loadStudentSnapshot(jdbc, survivorStudentId);
        StudentSnapshot retired = loadStudentSnapshot(jdbc, retiredStudentId);

        Map<String, Integer> childCounts = new LinkedHashMap<>();
        for (String table : CHILD_TABLES) {
            childCounts.put(table, countChildRows(jdbc, table, retiredStudentId));
        }

        List<String> warnings = new ArrayList<>();
        boolean canExecute = true;

        if ("merged".equalsIgnoreCase(survivor.status()) || survivor.mergedIntoStudentId() != null) {
            warnings.add("Survivor student is already marked merged and cannot receive merged records.");
            canExecute = false;
        }
        if ("merged".equalsIgnoreCase(retired.status()) || retired.mergedIntoStudentId() != null) {
            warnings.add("Duplicate student is already marked merged.");
            canExecute = false;
        }

        String survivorStateId = effectiveStateId(survivor);
        String retiredStateId = effectiveStateId(retired);
        if (survivorStateId != null && retiredStateId != null && !survivorStateId.equalsIgnoreCase(retiredStateId)) {
            warnings.add("Both students have different state IDs / UICs (" + survivorStateId + " vs. "
                    + retiredStateId + "); survivor state ID will be retained.");
        }
        if (survivor.birthDate() != null && retired.birthDate() != null
                && !survivor.birthDate().equals(retired.birthDate())) {
            warnings.add("Birth dates differ (" + survivor.birthDate() + " vs. " + retired.birthDate() + ").");
        }
        if (hasActivePortalAccount(jdbc, survivorStudentId) && hasActivePortalAccount(jdbc, retiredStudentId)) {
            warnings.add("Both students have active student portal accounts; the duplicate's portal account will be disabled.");
        }

        return new StudentMergePreview(
                survivor.id(),
                formatFullName(survivor.firstName(), survivor.lastName()),
                survivor.sisId(),
                survivorStateId,
                survivor.schoolName(),
                trimToEmpty(survivor.gradeLevel()),
                retired.id(),
                formatFullName(retired.firstName(), retired.lastName()),
                retired.sisId(),
                retiredStateId,
                retired.schoolName(),
                trimToEmpty(retired.gradeLevel()),
                childCounts,
                warnings,
                canExecute);
    }

    /**
     * Transactionally merges {@code retiredStudentId} into {@code survivorStudentId} under an
     * exclusive SQL Server application lock ({@code registrar:merge:{minId}:{maxId}}).
     */
    public StudentMergeResult executeMerge(
            DataSource ds, long actorUserId, long survivorStudentId, long retiredStudentId, String reason) {
        Objects.requireNonNull(ds, "ds");
        requireMergeAccess(ds, actorUserId);
        validateDistinctPositiveIds("student", survivorStudentId, retiredStudentId);
        requireStudentsInScope(ds, actorUserId, survivorStudentId, retiredStudentId);

        long lo = Math.min(survivorStudentId, retiredStudentId);
        long hi = Math.max(survivorStudentId, retiredStudentId);
        String lockKey = "registrar:merge:" + lo + ":" + hi;
        String cleanReason = truncate(trimToNull(reason), MAX_REASON_LENGTH);

        return appLockService.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, lockedJdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn ->
                        executeMergeInTransaction(conn, actorUserId, survivorStudentId, retiredStudentId, cleanReason));
            } catch (SQLException ex) {
                throw new IllegalStateException(
                        "Failed to merge student " + retiredStudentId + " into " + survivorStudentId, ex);
            }
        });
    }

    /**
     * Transactionally merges {@code retiredGuardianId} into {@code survivorGuardianId} under
     * {@link AppLockService}, repointing open {@code dbo.student_guardians} links (ending duplicate
     * open links when the survivor is already linked), {@code dbo.household_members} (skipping
     * duplicates), {@code dbo.guardian_invitations}, and {@code dbo.student_ferpa_waivers}.
     *
     * @return total child rows repointed to the survivor guardian
     */
    public int mergeGuardians(
            DataSource ds, long actorUserId, long survivorGuardianId, long retiredGuardianId) {
        Objects.requireNonNull(ds, "ds");
        requireMergeAccess(ds, actorUserId);
        validateDistinctPositiveIds("guardian", survivorGuardianId, retiredGuardianId);

        JdbcClient jdbc = JdbcClient.create(ds);
        if (!guardianExists(jdbc, survivorGuardianId)) {
            throw new IllegalArgumentException("Survivor guardian not found: " + survivorGuardianId);
        }
        if (!guardianExists(jdbc, retiredGuardianId)) {
            throw new IllegalArgumentException("Retired guardian not found: " + retiredGuardianId);
        }

        if (guardianHasAnyStudentLink(jdbc, survivorGuardianId)
                && !studentScopeService.canViewGuardian(ds, actorUserId, survivorGuardianId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Survivor guardian " + survivorGuardianId + " is outside your student scope.");
        }
        if (guardianHasAnyStudentLink(jdbc, retiredGuardianId)
                && !studentScopeService.canViewGuardian(ds, actorUserId, retiredGuardianId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Retired guardian " + retiredGuardianId + " is outside your student scope.");
        }

        long lo = Math.min(survivorGuardianId, retiredGuardianId);
        long hi = Math.max(survivorGuardianId, retiredGuardianId);
        String lockKey = "registrar:guardian-merge:" + lo + ":" + hi;

        return appLockService.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, lockedJdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn ->
                        executeGuardianMergeInTransaction(conn, survivorGuardianId, retiredGuardianId));
            } catch (SQLException ex) {
                throw new IllegalStateException(
                        "Failed to merge guardian " + retiredGuardianId + " into " + survivorGuardianId, ex);
            }
        });
    }

    // ---- Transactional Student Merge Implementation ------------------------------------------------------

    private StudentMergeResult executeMergeInTransaction(
            Connection conn,
            long actorUserId,
            long survivorStudentId,
            long retiredStudentId,
            String reason) throws SQLException {
        StudentSnapshot survivor = loadStudentSnapshot(conn, survivorStudentId);
        StudentSnapshot retired = loadStudentSnapshot(conn, retiredStudentId);

        if ("merged".equalsIgnoreCase(survivor.status()) || survivor.mergedIntoStudentId() != null) {
            throw new IllegalStateException("Survivor student " + survivorStudentId + " is already merged.");
        }
        if ("merged".equalsIgnoreCase(retired.status()) || retired.mergedIntoStudentId() != null) {
            throw new IllegalStateException("Retired student " + retiredStudentId + " is already merged.");
        }

        Map<String, Integer> movedByTable = new LinkedHashMap<>();

        movedByTable.put("enrollments", mergeEnrollments(conn, survivorStudentId, retiredStudentId));
        movedByTable.put("student_schedules", mergeStudentSchedules(conn, survivorStudentId, retiredStudentId));
        movedByTable.put("attendance_records", mergeAttendanceRecords(conn, survivorStudentId, retiredStudentId));
        movedByTable.put("gradebook_scores", mergeGradebookScores(conn, survivorStudentId, retiredStudentId));
        movedByTable.put("transcript_entries", simpleRepointWithUpdatedAt(conn, "transcript_entries", survivorStudentId, retiredStudentId));
        movedByTable.put("student_guardians", mergeStudentGuardians(conn, survivorStudentId, retiredStudentId));
        movedByTable.put("household_members", mergeHouseholdMembersForStudent(conn, survivorStudentId, retiredStudentId));
        movedByTable.put("emergency_contacts", simpleRepointWithUpdatedAt(conn, "emergency_contacts", survivorStudentId, retiredStudentId));
        movedByTable.put("student_photos", mergeStudentPhotos(conn, survivorStudentId, retiredStudentId));
        movedByTable.put("asset_assignments", simpleRepointWithUpdatedAt(conn, "asset_assignments", survivorStudentId, retiredStudentId));
        movedByTable.put("fee_student_obligations", mergeFeeObligations(conn, survivorStudentId, retiredStudentId));
        movedByTable.put("support_plans", simpleRepointWithUpdatedAt(conn, "support_plans", survivorStudentId, retiredStudentId));
        movedByTable.put("residency_change_requests", simpleRepointWithUpdatedAt(conn, "residency_change_requests", survivorStudentId, retiredStudentId));
        movedByTable.put("student_portal_accounts", mergeStudentPortalAccounts(conn, actorUserId, survivorStudentId, retiredStudentId));

        // Copy missing UIC / state_student_id and demographics after clearing retired unique identifiers first.
        boolean copyUic = trimToNull(survivor.uic()) == null && trimToNull(retired.uic()) != null;
        boolean copyStateId = trimToNull(survivor.stateStudentId()) == null && trimToNull(retired.stateStudentId()) != null;

        try (PreparedStatement retire = conn.prepareStatement("""
                UPDATE dbo.students
                SET status = N'merged',
                    merged_into_student_id = ?,
                    uic = CASE WHEN ? = 1 THEN NULL ELSE uic END,
                    state_student_id = CASE WHEN ? = 1 THEN NULL ELSE state_student_id END,
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)) {
            retire.setLong(1, survivorStudentId);
            retire.setInt(2, copyUic ? 1 : 0);
            retire.setInt(3, copyStateId ? 1 : 0);
            retire.setLong(4, retiredStudentId);
            retire.executeUpdate();
        }

        try (PreparedStatement backfill = conn.prepareStatement("""
                UPDATE dbo.students
                SET uic = COALESCE(uic, ?),
                    state_student_id = COALESCE(state_student_id, ?),
                    middle_name = COALESCE(middle_name, ?),
                    preferred_first_name = COALESCE(preferred_first_name, ?),
                    birth_date = COALESCE(birth_date, ?),
                    gender = COALESCE(gender, ?),
                    grade_level = COALESCE(grade_level, ?),
                    graduation_cohort_year = COALESCE(graduation_cohort_year, ?),
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)) {
            setNullableString(backfill, 1, copyUic ? trimToNull(retired.uic()) : null);
            setNullableString(backfill, 2, copyStateId ? trimToNull(retired.stateStudentId()) : null);
            setNullableString(backfill, 3, trimToNull(retired.middleName()));
            setNullableString(backfill, 4, trimToNull(retired.preferredFirstName()));
            if (retired.birthDate() != null) {
                backfill.setDate(5, Date.valueOf(retired.birthDate()));
            } else {
                backfill.setNull(5, Types.DATE);
            }
            setNullableString(backfill, 6, trimToNull(retired.gender()));
            setNullableString(backfill, 7, trimToNull(retired.gradeLevel()));
            if (retired.graduationCohortYear() != null) {
                backfill.setShort(8, retired.graduationCohortYear().shortValue());
            } else {
                backfill.setNull(8, Types.SMALLINT);
            }
            backfill.setLong(9, survivorStudentId);
            backfill.executeUpdate();
        }

        int totalMoved = 0;
        for (int count : movedByTable.values()) {
            totalMoved += count;
        }

        Map<String, Object> summaryPayload = new LinkedHashMap<>();
        summaryPayload.put("survivorStudentId", survivorStudentId);
        summaryPayload.put("retiredStudentId", retiredStudentId);
        summaryPayload.put("retiredSisId", retired.sisId());
        summaryPayload.put("totalRowsMoved", totalMoved);
        summaryPayload.put("movedByTable", movedByTable);
        summaryPayload.put("copiedUic", copyUic);
        summaryPayload.put("copiedStateStudentId", copyStateId);
        if (reason != null) {
            summaryPayload.put("reason", reason);
        }
        String summaryJson = JSON.writeValueAsString(summaryPayload);

        long mergeLogId;
        try (PreparedStatement insertLog = conn.prepareStatement("""
                INSERT INTO dbo.student_merge_log
                    (survivor_student_id, retired_student_id, retired_sis_id, reason, summary_json, merged_by_user_id)
                VALUES (?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            insertLog.setLong(1, survivorStudentId);
            insertLog.setLong(2, retiredStudentId);
            insertLog.setString(3, retired.sisId());
            setNullableString(insertLog, 4, reason);
            insertLog.setString(5, summaryJson);
            insertLog.setLong(6, actorUserId);
            insertLog.executeUpdate();
            try (ResultSet keys = insertLog.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("Failed to read generated id from dbo.student_merge_log");
                }
                mergeLogId = keys.getLong(1);
            }
        }

        return new StudentMergeResult(mergeLogId, survivorStudentId, retiredStudentId, totalMoved, movedByTable);
    }

    private int mergeEnrollments(Connection conn, long survivorId, long retiredId) throws SQLException {
        // Close retired open enrollments that collide with an open survivor enrollment in the same school year
        // so ux_enrollments_one_open_primary and trg_enrollments_fte_guard are never violated.
        try (PreparedStatement closeColliding = conn.prepareStatement("""
                UPDATE r
                SET r.is_primary = 0,
                    r.end_date = CASE
                        WHEN r.start_date > CAST(SYSUTCDATETIME() AS DATE) THEN r.start_date
                        ELSE CAST(SYSUTCDATETIME() AS DATE)
                    END,
                    r.status = N'withdrawn',
                    r.updated_at = SYSUTCDATETIME()
                FROM dbo.enrollments AS r
                WHERE r.student_id = ?
                  AND r.end_date IS NULL
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.enrollments AS s
                      WHERE s.student_id = ?
                        AND s.end_date IS NULL
                        AND ((s.school_year_id IS NULL AND r.school_year_id IS NULL)
                             OR s.school_year_id = r.school_year_id)
                  )
                """)) {
            closeColliding.setLong(1, retiredId);
            closeColliding.setLong(2, survivorId);
            closeColliding.executeUpdate();
        }

        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.enrollments
                SET student_id = ?, updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeStudentSchedules(Connection conn, long survivorId, long retiredId) throws SQLException {
        // Drop active duplicate section seats on retired before repointing so ux_student_schedules_active holds.
        try (PreparedStatement dropColliding = conn.prepareStatement("""
                UPDATE r
                SET r.status = N'dropped',
                    r.end_date = COALESCE(
                        r.end_date,
                        CASE
                            WHEN r.start_date > CAST(SYSUTCDATETIME() AS DATE) THEN r.start_date
                            ELSE CAST(SYSUTCDATETIME() AS DATE)
                        END),
                    r.updated_at = SYSUTCDATETIME()
                FROM dbo.student_schedules AS r
                WHERE r.student_id = ?
                  AND r.status COLLATE DATABASE_DEFAULT = N'active'
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.student_schedules AS s
                      WHERE s.student_id = ?
                        AND s.section_id = r.section_id
                        AND s.status COLLATE DATABASE_DEFAULT = N'active'
                  )
                """)) {
            dropColliding.setLong(1, retiredId);
            dropColliding.setLong(2, survivorId);
            dropColliding.executeUpdate();
        }

        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.student_schedules
                SET student_id = ?, updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeAttendanceRecords(Connection conn, long survivorId, long retiredId) throws SQLException {
        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE r
                SET r.student_id = ?, r.updated_at = SYSUTCDATETIME()
                FROM dbo.attendance_records AS r
                WHERE r.student_id = ?
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.attendance_records AS s
                      WHERE s.student_id = ?
                        AND s.section_id = r.section_id
                        AND s.attendance_date = r.attendance_date
                  )
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            move.setLong(3, survivorId);
            return move.executeUpdate();
        }
    }

    private int mergeGradebookScores(Connection conn, long survivorId, long retiredId) throws SQLException {
        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE g
                SET g.student_id = ?, g.updated_at = SYSUTCDATETIME()
                FROM dbo.gradebook_scores AS g
                WHERE g.student_id = ?
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.gradebook_scores AS s
                      WHERE s.student_id = ?
                        AND s.assignment_id = g.assignment_id
                  )
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            move.setLong(3, survivorId);
            return move.executeUpdate();
        }
    }

    private int mergeStudentGuardians(Connection conn, long survivorId, long retiredId) throws SQLException {
        // End duplicate open guardian links on retired where survivor already has an open link to the same guardian.
        try (PreparedStatement endDup = conn.prepareStatement("""
                UPDATE sg
                SET sg.ended_at = SYSUTCDATETIME(),
                    sg.ended_reason = N'Duplicate link closed during student merge',
                    sg.updated_at = SYSUTCDATETIME()
                FROM dbo.student_guardians AS sg
                WHERE sg.student_id = ?
                  AND sg.ended_at IS NULL
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.student_guardians AS s
                      WHERE s.student_id = ?
                        AND s.guardian_id = sg.guardian_id
                        AND s.ended_at IS NULL
                  )
                """)) {
            endDup.setLong(1, retiredId);
            endDup.setLong(2, survivorId);
            endDup.executeUpdate();
        }

        // Move remaining open and non-duplicate historical links to survivor.
        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.student_guardians
                SET student_id = ?, updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                  AND (ended_at IS NULL
                       OR ended_reason IS NULL
                       OR ended_reason COLLATE DATABASE_DEFAULT <> N'Duplicate link closed during student merge')
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeHouseholdMembersForStudent(Connection conn, long survivorId, long retiredId) throws SQLException {
        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE hm
                SET hm.student_id = ?
                FROM dbo.household_members AS hm
                WHERE hm.student_id = ?
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.household_members AS s
                      WHERE s.student_id = ?
                        AND s.household_id = hm.household_id
                  )
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            move.setLong(3, survivorId);
            return move.executeUpdate();
        }
    }

    private int mergeStudentPhotos(Connection conn, long survivorId, long retiredId) throws SQLException {
        boolean survivorHasCurrent;
        try (PreparedStatement check = conn.prepareStatement(
                "SELECT COUNT(*) FROM dbo.student_photos WHERE student_id = ? AND is_current = 1")) {
            check.setLong(1, survivorId);
            try (ResultSet rs = check.executeQuery()) {
                survivorHasCurrent = rs.next() && rs.getInt(1) > 0;
            }
        }

        if (survivorHasCurrent) {
            try (PreparedStatement deactivate = conn.prepareStatement(
                    "UPDATE dbo.student_photos SET is_current = 0 WHERE student_id = ? AND is_current = 1")) {
                deactivate.setLong(1, retiredId);
                deactivate.executeUpdate();
            }
        }

        try (PreparedStatement move = conn.prepareStatement(
                "UPDATE dbo.student_photos SET student_id = ? WHERE student_id = ?")) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    private int mergeFeeObligations(Connection conn, long survivorId, long retiredId) throws SQLException {
        int retiredObligations;
        try (PreparedStatement count = conn.prepareStatement(
                "SELECT COUNT(*) FROM dbo.fee_student_obligations WHERE student_id = ?")) {
            count.setLong(1, retiredId);
            try (ResultSet rs = count.executeQuery()) {
                retiredObligations = rs.next() ? rs.getInt(1) : 0;
            }
        }
        if (retiredObligations == 0) {
            return 0;
        }

        long survivorAccountId = ensureFeeStudentAccount(conn, survivorId);
        int moved;
        try (PreparedStatement move = conn.prepareStatement("""
                UPDATE dbo.fee_student_obligations
                SET student_id = ?, account_id = ?, updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                """)) {
            move.setLong(1, survivorId);
            move.setLong(2, survivorAccountId);
            move.setLong(3, retiredId);
            moved = move.executeUpdate();
        }

        recalculateFeeAccountBalance(conn, survivorId);
        recalculateFeeAccountBalance(conn, retiredId);
        return moved;
    }

    private long ensureFeeStudentAccount(Connection conn, long studentId) throws SQLException {
        try (PreparedStatement find = conn.prepareStatement(
                "SELECT id FROM dbo.fee_student_accounts WHERE student_id = ?")) {
            find.setLong(1, studentId);
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        }
        try (PreparedStatement insert = conn.prepareStatement("""
                INSERT INTO dbo.fee_student_accounts (student_id, current_balance, last_activity_at)
                VALUES (?, 0.00, SYSUTCDATETIME())
                """, Statement.RETURN_GENERATED_KEYS)) {
            insert.setLong(1, studentId);
            insert.executeUpdate();
            try (ResultSet keys = insert.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("Failed to create fee_student_accounts row for student " + studentId);
                }
                return keys.getLong(1);
            }
        }
    }

    private void recalculateFeeAccountBalance(Connection conn, long studentId) throws SQLException {
        try (PreparedStatement recalc = conn.prepareStatement("""
                UPDATE a
                SET a.current_balance = COALESCE((
                        SELECT SUM(o.remaining_balance)
                        FROM dbo.fee_student_obligations AS o
                        WHERE o.student_id = a.student_id
                          AND o.status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                    ), 0.00),
                    a.last_activity_at = SYSUTCDATETIME(),
                    a.updated_at = SYSUTCDATETIME()
                FROM dbo.fee_student_accounts AS a
                WHERE a.student_id = ?
                """)) {
            recalc.setLong(1, studentId);
            recalc.executeUpdate();
        }
    }

    private int mergeStudentPortalAccounts(
            Connection conn, long actorUserId, long survivorId, long retiredId) throws SQLException {
        boolean survivorHasPortal;
        try (PreparedStatement check = conn.prepareStatement(
                "SELECT COUNT(*) FROM dbo.student_portal_accounts WHERE student_id = ?")) {
            check.setLong(1, survivorId);
            try (ResultSet rs = check.executeQuery()) {
                survivorHasPortal = rs.next() && rs.getInt(1) > 0;
            }
        }

        if (!survivorHasPortal) {
            try (PreparedStatement move = conn.prepareStatement("""
                    UPDATE dbo.student_portal_accounts
                    SET student_id = ?, updated_at = SYSUTCDATETIME()
                    WHERE student_id = ?
                    """)) {
                move.setLong(1, survivorId);
                move.setLong(2, retiredId);
                return move.executeUpdate();
            }
        }

        // Survivor already owns a portal account; disable any active portal account on retired.
        try (PreparedStatement revoke = conn.prepareStatement("""
                UPDATE dbo.student_portal_accounts
                SET enabled = 0,
                    revoked_at = SYSUTCDATETIME(),
                    revoked_by_user_id = ?,
                    updated_at = SYSUTCDATETIME()
                WHERE student_id = ?
                  AND enabled = 1
                """)) {
            revoke.setLong(1, actorUserId);
            revoke.setLong(2, retiredId);
            revoke.executeUpdate();
        }
        return 0;
    }

    private int simpleRepointWithUpdatedAt(
            Connection conn, String tableName, long survivorId, long retiredId) throws SQLException {
        try (PreparedStatement move = conn.prepareStatement(
                "UPDATE dbo." + tableName + " SET student_id = ?, updated_at = SYSUTCDATETIME() WHERE student_id = ?")) {
            move.setLong(1, survivorId);
            move.setLong(2, retiredId);
            return move.executeUpdate();
        }
    }

    // ---- Transactional Guardian Merge Implementation -----------------------------------------------------

    private int executeGuardianMergeInTransaction(
            Connection conn, long survivorGuardianId, long retiredGuardianId) throws SQLException {
        int moved = 0;

        // 1. End duplicate open student_guardians links where survivor is already openly linked to the student.
        try (PreparedStatement endDup = conn.prepareStatement("""
                UPDATE sg
                SET sg.ended_at = SYSUTCDATETIME(),
                    sg.ended_reason = N'Duplicate link closed during guardian merge',
                    sg.updated_at = SYSUTCDATETIME()
                FROM dbo.student_guardians AS sg
                WHERE sg.guardian_id = ?
                  AND sg.ended_at IS NULL
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.student_guardians AS s
                      WHERE s.guardian_id = ?
                        AND s.student_id = sg.student_id
                        AND s.ended_at IS NULL
                  )
                """)) {
            endDup.setLong(1, retiredGuardianId);
            endDup.setLong(2, survivorGuardianId);
            endDup.executeUpdate();
        }

        // 2. Repoint remaining open student_guardians links to survivor guardian.
        try (PreparedStatement moveLinks = conn.prepareStatement("""
                UPDATE dbo.student_guardians
                SET guardian_id = ?, updated_at = SYSUTCDATETIME()
                WHERE guardian_id = ?
                  AND ended_at IS NULL
                """)) {
            moveLinks.setLong(1, survivorGuardianId);
            moveLinks.setLong(2, retiredGuardianId);
            moved += moveLinks.executeUpdate();
        }

        // 3. Repoint non-duplicate household_members rows to survivor guardian.
        try (PreparedStatement moveHouseholds = conn.prepareStatement("""
                UPDATE hm
                SET hm.guardian_id = ?
                FROM dbo.household_members AS hm
                WHERE hm.guardian_id = ?
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.household_members AS s
                      WHERE s.guardian_id = ?
                        AND s.household_id = hm.household_id
                  )
                """)) {
            moveHouseholds.setLong(1, survivorGuardianId);
            moveHouseholds.setLong(2, retiredGuardianId);
            moveHouseholds.setLong(3, survivorGuardianId);
            moved += moveHouseholds.executeUpdate();
        }

        // 4. Repoint guardian invitations and FERPA waivers.
        try (PreparedStatement moveInvites = conn.prepareStatement("""
                UPDATE dbo.guardian_invitations
                SET guardian_id = ?, updated_at = SYSUTCDATETIME()
                WHERE guardian_id = ?
                """)) {
            moveInvites.setLong(1, survivorGuardianId);
            moveInvites.setLong(2, retiredGuardianId);
            moved += moveInvites.executeUpdate();
        }
        try (PreparedStatement moveWaivers = conn.prepareStatement("""
                UPDATE dbo.student_ferpa_waivers
                SET guardian_id = ?, updated_at = SYSUTCDATETIME()
                WHERE guardian_id = ?
                """)) {
            moveWaivers.setLong(1, survivorGuardianId);
            moveWaivers.setLong(2, retiredGuardianId);
            moved += moveWaivers.executeUpdate();
        }

        // 5. Backfill missing contact info on survivor guardian from retired guardian.
        try (PreparedStatement backfill = conn.prepareStatement("""
                UPDATE s
                SET s.email = COALESCE(s.email, r.email),
                    s.phone_mobile = COALESCE(s.phone_mobile, r.phone_mobile),
                    s.phone_home = COALESCE(s.phone_home, r.phone_home),
                    s.phone_work = COALESCE(s.phone_work, r.phone_work),
                    s.preferred_language = COALESCE(s.preferred_language, r.preferred_language),
                    s.updated_at = SYSUTCDATETIME()
                FROM dbo.guardians AS s
                JOIN dbo.guardians AS r ON r.id = ?
                WHERE s.id = ?
                """)) {
            backfill.setLong(1, retiredGuardianId);
            backfill.setLong(2, survivorGuardianId);
            backfill.executeUpdate();
        }

        return moved;
    }

    // ---- Queries & Helpers -------------------------------------------------------------------------------

    private record StudentSnapshot(
            long id,
            String sisId,
            String uic,
            String stateStudentId,
            String firstName,
            String middleName,
            String lastName,
            String preferredFirstName,
            LocalDate birthDate,
            String gender,
            String gradeLevel,
            Integer graduationCohortYear,
            String status,
            Long mergedIntoStudentId,
            String schoolName) {}

    private StudentSnapshot loadStudentSnapshot(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT s.id, s.sis_id, s.uic, s.state_student_id,
                               s.first_name, s.middle_name, s.last_name, s.preferred_first_name,
                               s.birth_date, s.gender, s.grade_level, s.graduation_cohort_year,
                               s.status, s.merged_into_student_id,
                               COALESCE(sc.name, N'') AS school_name
                        FROM dbo.students AS s
                        LEFT JOIN dbo.schools AS sc ON sc.id = s.school_id
                        WHERE s.id = ?
                        """)
                .param(studentId)
                .query((rs, rowNum) -> mapStudentSnapshot(rs))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
    }

    private StudentSnapshot loadStudentSnapshot(Connection conn, long studentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT s.id, s.sis_id, s.uic, s.state_student_id,
                       s.first_name, s.middle_name, s.last_name, s.preferred_first_name,
                       s.birth_date, s.gender, s.grade_level, s.graduation_cohort_year,
                       s.status, s.merged_into_student_id,
                       COALESCE(sc.name, N'') AS school_name
                FROM dbo.students AS s
                LEFT JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE s.id = ?
                """)) {
            ps.setLong(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Student not found: " + studentId);
                }
                return mapStudentSnapshot(rs);
            }
        }
    }

    private static StudentSnapshot mapStudentSnapshot(ResultSet rs) throws SQLException {
        long mergedIntoVal = rs.getLong("merged_into_student_id");
        Long mergedInto = rs.wasNull() ? null : mergedIntoVal;
        int cohortVal = rs.getInt("graduation_cohort_year");
        Integer cohort = rs.wasNull() ? null : cohortVal;
        return new StudentSnapshot(
                rs.getLong("id"),
                trimToEmpty(rs.getString("sis_id")),
                trimToNull(rs.getString("uic")),
                trimToNull(rs.getString("state_student_id")),
                trimToEmpty(rs.getString("first_name")),
                trimToNull(rs.getString("middle_name")),
                trimToEmpty(rs.getString("last_name")),
                trimToNull(rs.getString("preferred_first_name")),
                rs.getObject("birth_date", LocalDate.class),
                trimToNull(rs.getString("gender")),
                trimToNull(rs.getString("grade_level")),
                cohort,
                trimToEmpty(rs.getString("status")),
                mergedInto,
                trimToEmpty(rs.getString("school_name")));
    }

    private static int countChildRows(JdbcClient jdbc, String tableName, long studentId) {
        try {
            Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo." + tableName + " WHERE student_id = ?")
                    .param(studentId)
                    .query(Integer.class)
                    .single();
            return count == null ? 0 : count;
        } catch (RuntimeException ex) {
            if (isMissingObject(ex)) {
                return 0;
            }
            throw ex;
        }
    }

    private static boolean hasActivePortalAccount(JdbcClient jdbc, long studentId) {
        try {
            Integer count = jdbc.sql(
                            "SELECT COUNT(*) FROM dbo.student_portal_accounts WHERE student_id = ? AND enabled = 1")
                    .param(studentId)
                    .query(Integer.class)
                    .single();
            return count != null && count > 0;
        } catch (RuntimeException ex) {
            if (isMissingObject(ex)) {
                return false;
            }
            throw ex;
        }
    }

    private static boolean guardianExists(JdbcClient jdbc, long guardianId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.guardians WHERE id = ?")
                .param(guardianId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static boolean guardianHasAnyStudentLink(JdbcClient jdbc, long guardianId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.student_guardians WHERE guardian_id = ?")
                .param(guardianId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private void requireMergeAccess(DataSource ds, long actorUserId) {
        if (!canMerge(ds, actorUserId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Student and guardian merge requires the registrar.merge permission.");
        }
    }

    private void requireStudentsInScope(
            DataSource ds, long actorUserId, long survivorStudentId, long retiredStudentId) {
        if (!studentScopeService.canView(ds, actorUserId, survivorStudentId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Survivor student " + survivorStudentId + " is outside your student scope.");
        }
        if (!studentScopeService.canView(ds, actorUserId, retiredStudentId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Duplicate student " + retiredStudentId + " is outside your student scope.");
        }
    }

    private static void validateDistinctPositiveIds(String kind, long survivorId, long retiredId) {
        if (survivorId <= 0 || retiredId <= 0) {
            throw new IllegalArgumentException("Both " + kind + " IDs must be positive.");
        }
        if (survivorId == retiredId) {
            throw new IllegalArgumentException("Cannot merge a " + kind + " record into itself.");
        }
    }

    private static String effectiveStateId(StudentSnapshot snapshot) {
        String stateId = trimToNull(snapshot.stateStudentId());
        return stateId != null ? stateId : trimToNull(snapshot.uic());
    }

    private static String formatFullName(String firstName, String lastName) {
        String first = trimToEmpty(firstName);
        String last = trimToEmpty(lastName);
        if (first.isEmpty()) {
            return last;
        }
        if (last.isEmpty()) {
            return first;
        }
        return last + ", " + first;
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        if (ldt != null) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        Timestamp ts = rs.getTimestamp(column);
        return ts != null ? ts.toInstant() : Instant.EPOCH;
    }

    private static boolean isMissingObject(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == SQL_INVALID_OBJECT_NAME) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }
}
