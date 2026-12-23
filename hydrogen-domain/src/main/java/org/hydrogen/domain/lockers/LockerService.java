package org.hydrogen.domain.lockers;

import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.lockers.LockerParkingModels.*;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Core domain service for school lockers, assignments, dry-run and atomic mass assignment
 * (by grade level and/or homeroom section), combination rotation with JSON history audit,
 * out-of-service protection, instant lookup, and read-only Student Profile &amp; Portal summaries ({@code V087}).
 */
public class LockerService {

    private static final int LOCK_SECONDS = 10;
    private static final int MAX_COMBO_SLOT = 5;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final LockerParkingAccessService access;
    private final AppLockService locks;
    private final PortalAccessService portalAccess;
    private final Clock clock;

    public LockerService(
            LockerParkingAccessService access,
            AppLockService locks,
            PortalAccessService portalAccess,
            Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = locks != null ? locks : new AppLockService();
        this.portalAccess = portalAccess != null ? portalAccess : new PortalAccessService();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    // ---- Locker Inventory CRUD & Out-of-Service ------------------------------------------------------------

    public List<LockerView> listLockers(
            DataSource ds,
            long actorUserId,
            long schoolId,
            String buildingFilter,
            String hallwayFilter,
            Boolean outOfServiceFilter,
            Boolean unassignedOnly) {
        Objects.requireNonNull(ds, "ds");
        access.requireLockerView(ds, actorUserId, schoolId);

        StringBuilder sql = new StringBuilder(LOCKER_VIEW_SELECT);
        sql.append(" WHERE l.school_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(schoolId);

        if (buildingFilter != null && !buildingFilter.isBlank()) {
            sql.append(" AND l.building COLLATE DATABASE_DEFAULT = ? ");
            params.add(buildingFilter.trim());
        }
        if (hallwayFilter != null && !hallwayFilter.isBlank()) {
            sql.append(" AND l.hallway COLLATE DATABASE_DEFAULT = ? ");
            params.add(hallwayFilter.trim());
        }
        if (outOfServiceFilter != null) {
            sql.append(" AND l.out_of_service = ? ");
            params.add(outOfServiceFilter);
        }
        if (Boolean.TRUE.equals(unassignedOnly)) {
            sql.append(" AND sla.id IS NULL ");
        }
        sql.append(" ORDER BY l.building ASC, l.hallway ASC, LEN(l.locker_number) ASC, l.locker_number ASC, l.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(LockerService::mapLockerView)
                .list();
    }

    public Optional<LockerView> getLocker(DataSource ds, long actorUserId, long lockerId) {
        Objects.requireNonNull(ds, "ds");
        if (lockerId <= 0) {
            return Optional.empty();
        }
        Optional<LockerView> found = loadLockerViewById(JdbcClient.create(ds), lockerId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        access.requireLockerView(ds, actorUserId, found.get().schoolId());
        return found;
    }

    public LockerView createLocker(DataSource ds, long actorUserId, SaveLockerRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        access.requireLockerManage(ds, actorUserId, req.schoolId());

        String building = requireNonBlank(req.building(), "Building", 80);
        String hallway = requireNonBlank(req.hallway(), "Hallway", 80);
        String lockerNumber = requireNonBlank(req.lockerNumber(), "Locker number", 32);
        String combination = requireNonBlank(req.currentCombination(), "Combination", 32);
        int slot = validateSlot(req.combinationSlot() == null ? 1 : req.combinationSlot());
        String notes = trimToNull(req.notes(), 500);

        long id = locks.withTransactionLock(ds, lockerSchoolLockKey(req.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.school_lockers (
                            school_id, building, hallway, locker_number,
                            current_combination, combination_slot, combination_history_json,
                            out_of_service, notes
                        ) VALUES (?, ?, ?, ?, ?, ?, N'[]', 0, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                        .params(req.schoolId(), building, hallway, lockerNumber,
                                combination, slot, nullableText(notes))
                        .query(Long.class)
                        .single()));

        return loadLockerViewById(JdbcClient.create(ds), id).orElseThrow();
    }

    public LockerView updateLocker(DataSource ds, long actorUserId, long lockerId, SaveLockerRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (lockerId <= 0) {
            throw new IllegalArgumentException("lockerId must be positive.");
        }

        LockerView existing = loadLockerViewById(JdbcClient.create(ds), lockerId)
                .orElseThrow(() -> new IllegalArgumentException("Locker not found: " + lockerId));
        if (req.schoolId() > 0 && req.schoolId() != existing.schoolId()) {
            throw new IllegalArgumentException("Cannot move a locker to a different school.");
        }
        access.requireLockerManage(ds, actorUserId, existing.schoolId());

        String building = requireNonBlank(req.building(), "Building", 80);
        String hallway = requireNonBlank(req.hallway(), "Hallway", 80);
        String lockerNumber = requireNonBlank(req.lockerNumber(), "Locker number", 32);
        String combination = (req.currentCombination() == null || req.currentCombination().isBlank())
                ? existing.currentCombination()
                : requireNonBlank(req.currentCombination(), "Combination", 32);
        int slot = req.combinationSlot() == null ? existing.combinationSlot() : validateSlot(req.combinationSlot());
        String notes = trimToNull(req.notes(), 500);

        locks.withTransactionLock(ds, lockerSchoolLockKey(existing.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    record CurCombo(String combo, int slot, String historyJson) {}
                    CurCombo cur = jdbc.sql("""
                                    SELECT current_combination, combination_slot, combination_history_json
                                    FROM dbo.school_lockers
                                    WHERE id = ?
                                    """)
                            .param(lockerId)
                            .query((rs, n) -> new CurCombo(
                                    rs.getString("current_combination"),
                                    rs.getInt("combination_slot"),
                                    rs.getString("combination_history_json")))
                            .optional()
                            .orElseThrow(() -> new IllegalArgumentException("Locker not found: " + lockerId));

                    String nextHistory = cur.historyJson();
                    if (!cur.combo().equals(combination)) {
                        nextHistory = appendCombinationHistory(
                                cur.historyJson(), cur.slot(), cur.combo(), nowUtc(), actorUserId);
                    }

                    jdbc.sql("""
                            UPDATE dbo.school_lockers
                            SET building = ?,
                                hallway = ?,
                                locker_number = ?,
                                current_combination = ?,
                                combination_slot = ?,
                                combination_history_json = ?,
                                notes = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(building, hallway, lockerNumber, combination, slot,
                                    nextHistory, nullableText(notes), lockerId)
                            .update();
                    return null;
                }));

        return loadLockerViewById(JdbcClient.create(ds), lockerId).orElseThrow();
    }

    public LockerView setOutOfService(
            DataSource ds, long actorUserId, long lockerId, boolean outOfService, String reason) {
        Objects.requireNonNull(ds, "ds");
        if (lockerId <= 0) {
            throw new IllegalArgumentException("lockerId must be positive.");
        }
        LockerView existing = loadLockerViewById(JdbcClient.create(ds), lockerId)
                .orElseThrow(() -> new IllegalArgumentException("Locker not found: " + lockerId));
        access.requireLockerManage(ds, actorUserId, existing.schoolId());

        String cleanReason = outOfService ? trimToNull(reason, 240) : null;

        locks.withTransactionLock(ds, lockerSchoolLockKey(existing.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    if (outOfService) {
                        Integer activeCount = jdbc.sql("""
                                        SELECT COUNT(*)
                                        FROM dbo.student_locker_assignments
                                        WHERE locker_id = ?
                                          AND released_at IS NULL
                                        """)
                                .param(lockerId)
                                .query(Integer.class)
                                .single();
                        if (activeCount != null && activeCount > 0) {
                            throw new IllegalStateException(
                                    "Cannot mark an actively assigned locker out of service; release the student assignment first.");
                        }
                    }

                    jdbc.sql("""
                            UPDATE dbo.school_lockers
                            SET out_of_service = ?,
                                out_of_service_reason = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(outOfService, nullableText(cleanReason), lockerId)
                            .update();
                    return null;
                }));

        return loadLockerViewById(JdbcClient.create(ds), lockerId).orElseThrow();
    }

    // ---- Individual Assignment & Release -------------------------------------------------------------------

    public LockerAssignmentView assignLocker(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long lockerId,
            long studentId,
            Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        if (lockerId <= 0 || studentId <= 0) {
            throw new IllegalArgumentException("lockerId and studentId must be positive.");
        }
        access.requireLockerManage(ds, actorUserId, schoolId);

        long assignmentId = locks.withTransactionLock(ds, lockerSchoolLockKey(schoolId), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    long resolvedSy = resolveSchoolYearId(jdbc, schoolYearId);

                    record LockerInfo(long schoolId, boolean outOfService) {}
                    LockerInfo locker = jdbc.sql("""
                                    SELECT school_id, out_of_service
                                    FROM dbo.school_lockers
                                    WHERE id = ?
                                    """)
                            .param(lockerId)
                            .query((rs, n) -> new LockerInfo(rs.getLong("school_id"), rs.getBoolean("out_of_service")))
                            .optional()
                            .orElseThrow(() -> new IllegalArgumentException("Locker not found: " + lockerId));
                    if (locker.schoolId() != schoolId) {
                        throw new IllegalArgumentException("Locker does not belong to school " + schoolId);
                    }
                    if (locker.outOfService()) {
                        throw new IllegalStateException("Cannot assign a locker that is out of service.");
                    }

                    requireActiveStudentAtSchool(jdbc, studentId, schoolId);

                    Integer lockerActive = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.student_locker_assignments
                                    WHERE locker_id = ?
                                      AND released_at IS NULL
                                    """)
                            .param(lockerId)
                            .query(Integer.class)
                            .single();
                    if (lockerActive != null && lockerActive > 0) {
                        throw new IllegalStateException("Locker is already actively assigned to another student.");
                    }

                    Integer studentActive = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.student_locker_assignments
                                    WHERE student_id = ?
                                      AND school_year_id = ?
                                      AND released_at IS NULL
                                    """)
                            .params(studentId, resolvedSy)
                            .query(Integer.class)
                            .single();
                    if (studentActive != null && studentActive > 0) {
                        throw new IllegalStateException(
                                "Student already has an active locker assignment for this school year.");
                    }

                    return jdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.student_locker_assignments (
                                school_id, school_year_id, locker_id, student_id,
                                assigned_at, assigned_by_user_id, status
                            ) VALUES (?, ?, ?, ?, SYSUTCDATETIME(), ?, N'active');
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(schoolId, resolvedSy, lockerId, studentId, actorUserId)
                            .query(Long.class)
                            .single();
                }));

        return loadAssignmentViewById(JdbcClient.create(ds), assignmentId).orElseThrow();
    }

    public LockerAssignmentView releaseAssignment(DataSource ds, long actorUserId, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        if (assignmentId <= 0) {
            throw new IllegalArgumentException("assignmentId must be positive.");
        }

        LockerAssignmentView existing = loadAssignmentViewById(JdbcClient.create(ds), assignmentId)
                .orElseThrow(() -> new IllegalArgumentException("Locker assignment not found: " + assignmentId));
        access.requireLockerManage(ds, actorUserId, existing.schoolId());

        locks.withTransactionLock(ds, lockerSchoolLockKey(existing.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    int updated = jdbc.sql("""
                            UPDATE dbo.student_locker_assignments
                            SET status = N'released',
                                released_at = SYSUTCDATETIME(),
                                released_by_user_id = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                              AND released_at IS NULL
                            """)
                            .params(actorUserId, assignmentId)
                            .update();
                    if (updated == 0) {
                        throw new IllegalStateException("Locker assignment is already released.");
                    }
                    return null;
                }));

        return loadAssignmentViewById(JdbcClient.create(ds), assignmentId).orElseThrow();
    }

    // ---- Mass Locker Assignment (Dry-Run Preview & Atomic Commit) ------------------------------------------

    public MassAssignPreview previewMassAssign(DataSource ds, long actorUserId, MassAssignFilter filter) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(filter, "filter");
        access.requireLockerManage(ds, actorUserId, filter.schoolId());

        JdbcClient jdbc = JdbcClient.create(ds);
        long syId = resolveSchoolYearId(jdbc, filter.schoolYearId());
        validateMassAssignFilter(jdbc, filter);

        List<EligibleStudentRow> students = findEligibleUnassignedStudents(jdbc, filter, syId);
        List<AvailableLockerRow> lockers = findAvailableLockers(jdbc, filter);

        int pairCount = Math.min(students.size(), lockers.size());
        List<MassAssignPreviewRow> pairs = new ArrayList<>(pairCount);
        for (int i = 0; i < pairCount; i++) {
            EligibleStudentRow s = students.get(i);
            AvailableLockerRow l = lockers.get(i);
            pairs.add(new MassAssignPreviewRow(
                    s.studentId(), s.displayName(), s.sisId(), s.gradeLevel(),
                    l.lockerId(), l.building(), l.hallway(), l.lockerNumber()));
        }

        return new MassAssignPreview(
                filter.schoolId(),
                syId,
                students.size(),
                lockers.size(),
                pairCount,
                Math.max(0, students.size() - pairCount),
                pairs);
    }

    public MassAssignResult commitMassAssign(DataSource ds, long actorUserId, MassAssignFilter filter) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(filter, "filter");
        access.requireLockerManage(ds, actorUserId, filter.schoolId());

        record CommitTxResult(long schoolYearId, int remainingUnassigned, List<Long> createdIds) {}

        CommitTxResult txResult = locks.withTransactionLock(
                ds, lockerSchoolLockKey(filter.schoolId()), LOCK_SECONDS, jdbc ->
                        runAudited(ds, actorUserId, () -> {
                            long syId = resolveSchoolYearId(jdbc, filter.schoolYearId());
                            validateMassAssignFilter(jdbc, filter);

                            List<EligibleStudentRow> students = findEligibleUnassignedStudents(jdbc, filter, syId);
                            List<AvailableLockerRow> lockers = findAvailableLockers(jdbc, filter);
                            int pairCount = Math.min(students.size(), lockers.size());

                            List<Long> createdIds = new ArrayList<>(pairCount);
                            for (int i = 0; i < pairCount; i++) {
                                EligibleStudentRow s = students.get(i);
                                AvailableLockerRow l = lockers.get(i);
                                long assignmentId = jdbc.sql("""
                                        SET NOCOUNT ON;
                                        INSERT INTO dbo.student_locker_assignments (
                                            school_id, school_year_id, locker_id, student_id,
                                            assigned_at, assigned_by_user_id, status
                                        ) VALUES (?, ?, ?, ?, SYSUTCDATETIME(), ?, N'active');
                                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                        """)
                                        .params(filter.schoolId(), syId, l.lockerId(), s.studentId(), actorUserId)
                                        .query(Long.class)
                                        .single();
                                createdIds.add(assignmentId);
                            }
                            return new CommitTxResult(syId, Math.max(0, students.size() - pairCount), createdIds);
                        }));

        JdbcClient readJdbc = JdbcClient.create(ds);
        List<LockerAssignmentView> views = new ArrayList<>(txResult.createdIds().size());
        for (Long id : txResult.createdIds()) {
            loadAssignmentViewById(readJdbc, id).ifPresent(views::add);
        }
        return new MassAssignResult(
                filter.schoolId(),
                txResult.schoolYearId(),
                views.size(),
                txResult.remainingUnassigned(),
                views);
    }

    // ---- Combination Rotation (Individual & Batch) ---------------------------------------------------------

    public LockerView rotateCombination(
            DataSource ds, long actorUserId, long lockerId, RotateCombinationRequest request) {
        Objects.requireNonNull(ds, "ds");
        if (lockerId <= 0) {
            throw new IllegalArgumentException("lockerId must be positive.");
        }
        LockerView existing = loadLockerViewById(JdbcClient.create(ds), lockerId)
                .orElseThrow(() -> new IllegalArgumentException("Locker not found: " + lockerId));
        access.requireLockerManage(ds, actorUserId, existing.schoolId());

        String explicitCombo = request == null ? null : trimToNull(request.nextCombination(), 32);
        Integer explicitSlot = request == null ? null : request.nextSlot();
        if (explicitSlot != null) {
            validateSlot(explicitSlot);
        }

        locks.withTransactionLock(ds, lockerSchoolLockKey(existing.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    rotateSingleLockerInTx(jdbc, lockerId, explicitCombo, explicitSlot, actorUserId, nowUtc());
                    return null;
                }));

        return loadLockerViewById(JdbcClient.create(ds), lockerId).orElseThrow();
    }

    public BatchRotateResult rotateCombinationsBatch(
            DataSource ds, long actorUserId, BatchRotateRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        access.requireLockerManage(ds, actorUserId, request.schoolId());

        String building = trimToNull(request.building(), 80);
        String hallway = trimToNull(request.hallway(), 80);

        List<Long> rotatedIds = locks.withTransactionLock(
                ds, lockerSchoolLockKey(request.schoolId()), LOCK_SECONDS, jdbc ->
                        runAudited(ds, actorUserId, () -> {
                            StringBuilder sql = new StringBuilder("""
                                    SELECT id
                                    FROM dbo.school_lockers
                                    WHERE school_id = ?
                                    """);
                            List<Object> params = new ArrayList<>();
                            params.add(request.schoolId());
                            if (building != null) {
                                sql.append(" AND building COLLATE DATABASE_DEFAULT = ? ");
                                params.add(building);
                            }
                            if (hallway != null) {
                                sql.append(" AND hallway COLLATE DATABASE_DEFAULT = ? ");
                                params.add(hallway);
                            }
                            sql.append(" ORDER BY building ASC, hallway ASC, LEN(locker_number) ASC, locker_number ASC, id ASC");

                            List<Long> ids = jdbc.sql(sql.toString()).params(params).query(Long.class).list();
                            Instant rotatedAt = nowUtc();
                            for (Long id : ids) {
                                rotateSingleLockerInTx(jdbc, id, null, null, actorUserId, rotatedAt);
                            }
                            return ids;
                        }));

        JdbcClient readJdbc = JdbcClient.create(ds);
        List<LockerView> views = new ArrayList<>(rotatedIds.size());
        for (Long id : rotatedIds) {
            loadLockerViewById(readJdbc, id).ifPresent(views::add);
        }
        return new BatchRotateResult(request.schoolId(), building, hallway, views.size(), views);
    }

    // ---- Instant Quick Lookup & Filter Options -------------------------------------------------------------

    public List<LockerLookupHit> quickLookup(
            DataSource ds,
            long actorUserId,
            long schoolId,
            String query,
            String building,
            String hallway,
            int limit) {
        Objects.requireNonNull(ds, "ds");
        access.requireLockerView(ds, actorUserId, schoolId);

        int clampedLimit = limit <= 0 ? 50 : Math.min(limit, 200);
        String cleanQuery = trimToNull(query, 120);
        String cleanBuilding = trimToNull(building, 80);
        String cleanHallway = trimToNull(hallway, 80);

        StringBuilder sql = new StringBuilder("""
                SELECT TOP (?)
                    l.id AS locker_id,
                    l.school_id,
                    sc.name AS school_name,
                    l.building,
                    l.hallway,
                    l.locker_number,
                    l.current_combination,
                    l.combination_slot,
                    l.out_of_service,
                    l.out_of_service_reason,
                    sla.id AS active_assignment_id,
                    st.id AS student_id,
                    st.first_name,
                    st.last_name,
                    st.preferred_first_name,
                    st.sis_id,
                    st.grade_level
                FROM dbo.school_lockers AS l
                JOIN dbo.schools AS sc ON sc.id = l.school_id
                LEFT JOIN dbo.student_locker_assignments AS sla
                  ON sla.locker_id = l.id AND sla.released_at IS NULL
                LEFT JOIN dbo.students AS st ON st.id = sla.student_id
                WHERE l.school_id = ?
                """);

        List<Object> params = new ArrayList<>();
        params.add(clampedLimit);
        params.add(schoolId);

        if (cleanBuilding != null) {
            sql.append(" AND l.building COLLATE DATABASE_DEFAULT = ? ");
            params.add(cleanBuilding);
        }
        if (cleanHallway != null) {
            sql.append(" AND l.hallway COLLATE DATABASE_DEFAULT = ? ");
            params.add(cleanHallway);
        }
        if (cleanQuery != null) {
            String like = "%" + LockerParkingModels.escapeLike(cleanQuery) + "%";
            sql.append("""
                     AND (
                         l.locker_number COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                         OR l.building COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                         OR l.hallway COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                         OR st.sis_id COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                         OR st.first_name COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                         OR st.last_name COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                         OR st.preferred_first_name COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                         OR (st.first_name + N' ' + st.last_name) COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                         OR (st.last_name + N', ' + st.first_name) COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                     )
                    """);
            for (int i = 0; i < 9; i++) {
                params.add(like);
            }
        }
        sql.append(" ORDER BY l.building ASC, l.hallway ASC, LEN(l.locker_number) ASC, l.locker_number ASC, l.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long asgnId = rs.getLong("active_assignment_id");
                    boolean asgnNull = rs.wasNull();
                    long stuId = rs.getLong("student_id");
                    boolean stuNull = rs.wasNull();
                    String stuName = stuNull
                            ? null
                            : LockerParkingModels.formatStudentName(
                                    rs.getString("first_name"),
                                    rs.getString("last_name"),
                                    rs.getString("preferred_first_name"));
                    return new LockerLookupHit(
                            rs.getLong("locker_id"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getString("building"),
                            rs.getString("hallway"),
                            rs.getString("locker_number"),
                            rs.getString("current_combination"),
                            rs.getInt("combination_slot"),
                            rs.getBoolean("out_of_service"),
                            rs.getString("out_of_service_reason"),
                            asgnNull ? null : asgnId,
                            stuNull ? null : stuId,
                            stuName,
                            stuNull ? null : rs.getString("sis_id"),
                            stuNull ? null : rs.getString("grade_level"));
                })
                .list();
    }

    public List<String> listBuildings(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        access.requireLockerView(ds, actorUserId, schoolId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT building
                        FROM dbo.school_lockers
                        WHERE school_id = ?
                        ORDER BY building ASC
                        """)
                .param(schoolId)
                .query(String.class)
                .list();
    }

    public List<String> listHallways(DataSource ds, long actorUserId, long schoolId, String building) {
        Objects.requireNonNull(ds, "ds");
        access.requireLockerView(ds, actorUserId, schoolId);
        String cleanBuilding = trimToNull(building, 80);
        StringBuilder sql = new StringBuilder("""
                SELECT DISTINCT hallway
                FROM dbo.school_lockers
                WHERE school_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(schoolId);
        if (cleanBuilding != null) {
            sql.append(" AND building COLLATE DATABASE_DEFAULT = ? ");
            params.add(cleanBuilding);
        }
        sql.append(" ORDER BY hallway ASC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query(String.class).list();
    }

    public List<String> listGradeLevels(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        access.requireLockerView(ds, actorUserId, schoolId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT COALESCE(e.grade_level, st.grade_level) AS grade_level
                        FROM dbo.enrollments AS e
                        JOIN dbo.students AS st ON st.id = e.student_id
                        WHERE e.school_id = ?
                          AND e.end_date IS NULL
                          AND e.status COLLATE DATABASE_DEFAULT = N'active'
                          AND st.status COLLATE DATABASE_DEFAULT = N'active'
                          AND COALESCE(e.grade_level, st.grade_level) IS NOT NULL
                        ORDER BY grade_level ASC
                        """)
                .param(schoolId)
                .query(String.class)
                .list();
    }

    public List<HomeroomOption> listHomerooms(DataSource ds, long actorUserId, long schoolId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        access.requireLockerView(ds, actorUserId, schoolId);
        JdbcClient jdbc = JdbcClient.create(ds);
        long syId = resolveSchoolYearId(jdbc, schoolYearId);
        return jdbc.sql("""
                        SELECT sec.id AS section_id,
                               sec.section_number,
                               co.title AS course_title,
                               sec.room,
                               (
                                   SELECT COUNT(DISTINCT ss.student_id)
                                   FROM dbo.student_schedules AS ss
                                   JOIN dbo.students AS st ON st.id = ss.student_id
                                   WHERE ss.section_id = sec.id
                                     AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                                     AND ss.end_date IS NULL
                                     AND st.status COLLATE DATABASE_DEFAULT = N'active'
                               ) AS active_student_count
                        FROM dbo.sections AS sec
                        JOIN dbo.courses AS co ON co.id = sec.course_id
                        WHERE sec.school_id = ?
                          AND sec.school_year_id = ?
                          AND sec.is_homeroom = 1
                          AND sec.active = 1
                        ORDER BY sec.section_number ASC, sec.id ASC
                        """)
                .params(schoolId, syId)
                .query((rs, n) -> new HomeroomOption(
                        rs.getLong("section_id"),
                        rs.getString("section_number"),
                        rs.getString("course_title"),
                        rs.getString("room"),
                        rs.getInt("active_student_count")))
                .list();
    }

    // ---- Read-Only Student Profile & Portal Summaries ------------------------------------------------------

    /**
     * Loads the read-only Student Profile summary card for current school-year locker and active parking permit.
     * Strictly enforces {@link org.hydrogen.domain.roles.StudentScopeService} and school-scoped RBAC while
     * omitting staff notes and historical combinations.
     */
    public StudentProfileLockerParkingSummary loadStudentProfileSummary(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        return loadStudentProfileSummaryInternal(ds, access, actorUserId, studentId);
    }

    /**
     * Loads the read-only current school-year locker and active parking permit summary for Family/Student Portal
     * callers that have already authorized the viewer via {@link PortalAccessService}. Omits staff notes and
     * historical combinations.
     */
    public PortalLockerParkingSummary loadPortalSummary(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        return loadPortalSummaryUnchecked(ds, studentId);
    }

    /**
     * Loads the read-only current school-year locker and active parking permit summary strictly gated behind
     * {@link PortalAccessService#authorizeStudentAccess(DataSource, long, long)} (including FERPA Age-18 consent).
     */
    public PortalLockerParkingSummary loadPortalSummary(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        return loadPortalSummaryAuthorized(ds, portalAccess, actorUserId, studentId);
    }

    // ---- Shared Package-Private Helpers (also used by ParkingPermitService) --------------------------------

    static StudentProfileLockerParkingSummary loadStudentProfileSummaryInternal(
            DataSource ds, LockerParkingAccessService access, long actorUserId, long studentId) {
        if (actorUserId <= 0 || studentId <= 0 || !access.canViewStudentRecord(ds, actorUserId, studentId)) {
            return new StudentProfileLockerParkingSummary(studentId, false, false, false, null, null);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Long> schoolIdOpt = jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional();
        if (schoolIdOpt.isEmpty()) {
            return new StudentProfileLockerParkingSummary(studentId, false, false, false, null, null);
        }
        SchoolAccess sa = access.accessForSchool(ds, actorUserId, schoolIdOpt.get());
        boolean canViewLocker = sa.canViewLockers();
        boolean canViewParking = sa.canViewParking();
        if (!canViewLocker && !canViewParking) {
            return new StudentProfileLockerParkingSummary(studentId, false, false, false, null, null);
        }
        Optional<Long> currentSy = findCurrentSchoolYearId(jdbc);
        if (currentSy.isEmpty()) {
            return new StudentProfileLockerParkingSummary(studentId, true, canViewLocker, canViewParking, null, null);
        }
        long syId = currentSy.get();
        StudentLockerSummary locker = canViewLocker
                ? loadStudentLockerSummary(jdbc, studentId, syId).orElse(null)
                : null;
        StudentParkingPermitSummary permit = canViewParking
                ? loadStudentParkingSummary(jdbc, studentId, syId).orElse(null)
                : null;
        return new StudentProfileLockerParkingSummary(
                studentId, true, canViewLocker, canViewParking, locker, permit);
    }

    static PortalLockerParkingSummary loadPortalSummaryUnchecked(DataSource ds, long studentId) {
        if (studentId <= 0) {
            return new PortalLockerParkingSummary(studentId, false, "STUDENT_NOT_FOUND", null, null);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Long> currentSy = findCurrentSchoolYearId(jdbc);
        if (currentSy.isEmpty()) {
            return new PortalLockerParkingSummary(studentId, true, "ALLOWED", null, null);
        }
        long syId = currentSy.get();
        StudentLockerSummary locker = loadStudentLockerSummary(jdbc, studentId, syId).orElse(null);
        StudentParkingPermitSummary permit = loadStudentParkingSummary(jdbc, studentId, syId).orElse(null);
        return new PortalLockerParkingSummary(studentId, true, "ALLOWED", locker, permit);
    }

    static PortalLockerParkingSummary loadPortalSummaryAuthorized(
            DataSource ds, PortalAccessService portalAccess, long actorUserId, long studentId) {
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            return new PortalLockerParkingSummary(studentId, false, decision.status().name(), null, null);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Long> currentSy = findCurrentSchoolYearId(jdbc);
        if (currentSy.isEmpty()) {
            return new PortalLockerParkingSummary(studentId, true, decision.status().name(), null, null);
        }
        long syId = currentSy.get();
        StudentLockerSummary locker = loadStudentLockerSummary(jdbc, studentId, syId).orElse(null);
        StudentParkingPermitSummary permit = loadStudentParkingSummary(jdbc, studentId, syId).orElse(null);
        return new PortalLockerParkingSummary(studentId, true, decision.status().name(), locker, permit);
    }

    static Optional<StudentLockerSummary> loadStudentLockerSummary(
            JdbcClient jdbc, long studentId, long schoolYearId) {
        return jdbc.sql("""
                        SELECT TOP (1)
                               sla.id AS assignment_id,
                               sla.locker_id,
                               sla.school_id,
                               sc.name AS school_name,
                               sla.school_year_id,
                               l.building,
                               l.hallway,
                               l.locker_number,
                               l.current_combination,
                               sla.assigned_at
                        FROM dbo.student_locker_assignments AS sla
                        JOIN dbo.school_lockers AS l ON l.id = sla.locker_id
                        JOIN dbo.schools AS sc ON sc.id = sla.school_id
                        WHERE sla.student_id = ?
                          AND sla.school_year_id = ?
                          AND sla.released_at IS NULL
                          AND sla.status COLLATE DATABASE_DEFAULT = N'active'
                        ORDER BY sla.assigned_at DESC, sla.id DESC
                        """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> new StudentLockerSummary(
                        rs.getLong("assignment_id"),
                        rs.getLong("locker_id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getLong("school_year_id"),
                        rs.getString("building"),
                        rs.getString("hallway"),
                        rs.getString("locker_number"),
                        rs.getString("current_combination"),
                        LockerParkingModels.toUtcInstant(rs.getTimestamp("assigned_at"))))
                .optional();
    }

    static Optional<StudentParkingPermitSummary> loadStudentParkingSummary(
            JdbcClient jdbc, long studentId, long schoolYearId) {
        return jdbc.sql("""
                        SELECT TOP (1)
                               p.id AS permit_id,
                               p.school_id,
                               sc.name AS school_name,
                               p.school_year_id,
                               p.lot_id,
                               lot.lot_code,
                               lot.name AS lot_name,
                               p.permit_number,
                               p.license_plate,
                               p.vehicle_make,
                               p.vehicle_model,
                               p.vehicle_color,
                               p.vehicle_year,
                               p.status,
                               p.fee_sync_status,
                               p.issued_at
                        FROM dbo.student_parking_permits AS p
                        JOIN dbo.parking_lots AS lot ON lot.id = p.lot_id
                        JOIN dbo.schools AS sc ON sc.id = p.school_id
                        WHERE p.student_id = ?
                          AND p.school_year_id = ?
                          AND p.status COLLATE DATABASE_DEFAULT = N'active'
                        ORDER BY p.issued_at DESC, p.id DESC
                        """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> {
                    int yearVal = rs.getInt("vehicle_year");
                    Integer vehicleYear = rs.wasNull() ? null : yearVal;
                    String make = rs.getString("vehicle_make");
                    String model = rs.getString("vehicle_model");
                    String color = rs.getString("vehicle_color");
                    return new StudentParkingPermitSummary(
                            rs.getLong("permit_id"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getLong("school_year_id"),
                            rs.getLong("lot_id"),
                            rs.getString("lot_code"),
                            rs.getString("lot_name"),
                            rs.getString("permit_number"),
                            rs.getString("license_plate"),
                            make,
                            model,
                            color,
                            vehicleYear,
                            LockerParkingModels.formatVehicleSummary(vehicleYear, color, make, model),
                            rs.getString("status"),
                            rs.getString("fee_sync_status"),
                            LockerParkingModels.toUtcInstant(rs.getTimestamp("issued_at")));
                })
                .optional();
    }

    static Optional<Long> findCurrentSchoolYearId(JdbcClient jdbc) {
        return jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional();
    }

    static long resolveSchoolYearId(JdbcClient jdbc, Long requestedSchoolYearId) {
        if (requestedSchoolYearId != null && requestedSchoolYearId > 0) {
            return requestedSchoolYearId;
        }
        return findCurrentSchoolYearId(jdbc)
                .orElseThrow(() -> new IllegalStateException("No current school year is configured."));
    }

    static void requireActiveStudentAtSchool(JdbcClient jdbc, long studentId, long schoolId) {
        Integer found = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.students AS st
                        WHERE st.id = ?
                          AND st.status COLLATE DATABASE_DEFAULT = N'active'
                          AND (
                              st.school_id = ?
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.enrollments AS e
                                  WHERE e.student_id = st.id
                                    AND e.school_id = ?
                                    AND e.end_date IS NULL
                                    AND e.status COLLATE DATABASE_DEFAULT = N'active'
                              )
                          )
                        """)
                .params(studentId, schoolId, schoolId)
                .query(Integer.class)
                .single();
        if (found == null || found == 0) {
            throw new IllegalArgumentException("Active student " + studentId + " is not enrolled at school " + schoolId);
        }
    }

    public static String generateCombination() {
        return generateCombinationAvoiding(null);
    }

    // ---- Internal Query & JSON Helpers ---------------------------------------------------------------------

    private static final String LOCKER_VIEW_SELECT = """
            SELECT l.id,
                   l.school_id,
                   sc.name AS school_name,
                   l.building,
                   l.hallway,
                   l.locker_number,
                   l.current_combination,
                   l.combination_slot,
                   l.combination_history_json,
                   l.out_of_service,
                   l.out_of_service_reason,
                   l.notes,
                   sla.id AS active_assignment_id,
                   sla.student_id AS assigned_student_id,
                   st.first_name,
                   st.last_name,
                   st.preferred_first_name,
                   st.sis_id AS assigned_student_sis_id,
                   st.grade_level AS assigned_student_grade,
                   sla.assigned_at
            FROM dbo.school_lockers AS l
            JOIN dbo.schools AS sc ON sc.id = l.school_id
            LEFT JOIN dbo.student_locker_assignments AS sla
              ON sla.locker_id = l.id AND sla.released_at IS NULL
            LEFT JOIN dbo.students AS st ON st.id = sla.student_id
            """;

    private static Optional<LockerView> loadLockerViewById(JdbcClient jdbc, long lockerId) {
        return jdbc.sql(LOCKER_VIEW_SELECT + " WHERE l.id = ?")
                .param(lockerId)
                .query(LockerService::mapLockerView)
                .optional();
    }

    private static LockerView mapLockerView(ResultSet rs, int rowNum) throws SQLException {
        long activeAsgn = rs.getLong("active_assignment_id");
        boolean asgnNull = rs.wasNull();
        long stuId = rs.getLong("assigned_student_id");
        boolean stuNull = rs.wasNull();
        String stuName = stuNull
                ? null
                : LockerParkingModels.formatStudentName(
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("preferred_first_name"));
        Timestamp assignedTs = rs.getTimestamp("assigned_at");
        return new LockerView(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("building"),
                rs.getString("hallway"),
                rs.getString("locker_number"),
                rs.getString("current_combination"),
                rs.getInt("combination_slot"),
                parseCombinationHistory(rs.getString("combination_history_json")),
                rs.getBoolean("out_of_service"),
                rs.getString("out_of_service_reason"),
                rs.getString("notes"),
                asgnNull ? null : activeAsgn,
                stuNull ? null : stuId,
                stuName,
                stuNull ? null : rs.getString("assigned_student_sis_id"),
                stuNull ? null : rs.getString("assigned_student_grade"),
                LockerParkingModels.toUtcInstant(assignedTs));
    }

    private static Optional<LockerAssignmentView> loadAssignmentViewById(JdbcClient jdbc, long assignmentId) {
        return jdbc.sql("""
                        SELECT sla.id,
                               sla.school_id,
                               sla.school_year_id,
                               sla.locker_id,
                               l.building,
                               l.hallway,
                               l.locker_number,
                               l.current_combination,
                               sla.student_id,
                               st.first_name,
                               st.last_name,
                               st.preferred_first_name,
                               st.sis_id,
                               st.grade_level,
                               sla.status,
                               sla.assigned_at,
                               sla.assigned_by_user_id,
                               sla.released_at,
                               sla.released_by_user_id
                        FROM dbo.student_locker_assignments AS sla
                        JOIN dbo.school_lockers AS l ON l.id = sla.locker_id
                        JOIN dbo.students AS st ON st.id = sla.student_id
                        WHERE sla.id = ?
                        """)
                .param(assignmentId)
                .query((rs, n) -> {
                    long asgnBy = rs.getLong("assigned_by_user_id");
                    boolean asgnByNull = rs.wasNull();
                    long relBy = rs.getLong("released_by_user_id");
                    boolean relByNull = rs.wasNull();
                    return new LockerAssignmentView(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            rs.getLong("school_year_id"),
                            rs.getLong("locker_id"),
                            rs.getString("building"),
                            rs.getString("hallway"),
                            rs.getString("locker_number"),
                            rs.getString("current_combination"),
                            rs.getLong("student_id"),
                            LockerParkingModels.formatStudentName(
                                    rs.getString("first_name"),
                                    rs.getString("last_name"),
                                    rs.getString("preferred_first_name")),
                            rs.getString("sis_id"),
                            rs.getString("grade_level"),
                            rs.getString("status"),
                            LockerParkingModels.toUtcInstant(rs.getTimestamp("assigned_at")),
                            asgnByNull ? null : asgnBy,
                            LockerParkingModels.toUtcInstant(rs.getTimestamp("released_at")),
                            relByNull ? null : relBy);
                })
                .optional();
    }

    private record EligibleStudentRow(
            long studentId, String displayName, String sisId, String gradeLevel) {}

    private record AvailableLockerRow(
            long lockerId, String building, String hallway, String lockerNumber) {}

    private static void validateMassAssignFilter(JdbcClient jdbc, MassAssignFilter filter) {
        if (filter.homeroomSectionId() != null) {
            Integer validHomeroom = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.sections
                            WHERE id = ?
                              AND school_id = ?
                              AND is_homeroom = 1
                              AND active = 1
                            """)
                    .params(filter.homeroomSectionId(), filter.schoolId())
                    .query(Integer.class)
                    .single();
            if (validHomeroom == null || validHomeroom == 0) {
                throw new IllegalArgumentException(
                        "Homeroom section not found or not marked is_homeroom = 1 at school " + filter.schoolId());
            }
        }
    }

    private static List<EligibleStudentRow> findEligibleUnassignedStudents(
            JdbcClient jdbc, MassAssignFilter filter, long schoolYearId) {
        StringBuilder sql = new StringBuilder("""
                SELECT DISTINCT
                       st.id AS student_id,
                       st.last_name,
                       st.first_name,
                       st.preferred_first_name,
                       st.sis_id,
                       COALESCE(e.grade_level, st.grade_level) AS grade_level
                FROM dbo.students AS st
                JOIN dbo.enrollments AS e
                  ON e.student_id = st.id
                 AND e.school_id = ?
                 AND e.end_date IS NULL
                 AND e.status COLLATE DATABASE_DEFAULT = N'active'
                WHERE st.status COLLATE DATABASE_DEFAULT = N'active'
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.student_locker_assignments AS sla
                      WHERE sla.student_id = st.id
                        AND sla.school_year_id = ?
                        AND sla.released_at IS NULL
                  )
                """);

        List<Object> params = new ArrayList<>();
        params.add(filter.schoolId());
        params.add(schoolYearId);

        String gradeLevel = trimToNull(filter.gradeLevel(), 10);
        if (gradeLevel != null) {
            sql.append(" AND COALESCE(e.grade_level, st.grade_level) COLLATE DATABASE_DEFAULT = ? ");
            params.add(gradeLevel);
        }
        if (filter.homeroomSectionId() != null) {
            sql.append("""
                     AND EXISTS (
                         SELECT 1
                         FROM dbo.student_schedules AS ss
                         JOIN dbo.sections AS sec ON sec.id = ss.section_id
                         WHERE ss.student_id = st.id
                           AND ss.section_id = ?
                           AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                           AND ss.end_date IS NULL
                           AND sec.school_id = ?
                           AND sec.is_homeroom = 1
                           AND sec.active = 1
                     )
                    """);
            params.add(filter.homeroomSectionId());
            params.add(filter.schoolId());
        }
        sql.append(" ORDER BY st.last_name ASC, st.first_name ASC, st.id ASC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new EligibleStudentRow(
                        rs.getLong("student_id"),
                        LockerParkingModels.formatStudentName(
                                rs.getString("first_name"),
                                rs.getString("last_name"),
                                rs.getString("preferred_first_name")),
                        rs.getString("sis_id"),
                        rs.getString("grade_level")))
                .list();
    }

    private static List<AvailableLockerRow> findAvailableLockers(JdbcClient jdbc, MassAssignFilter filter) {
        StringBuilder sql = new StringBuilder("""
                SELECT l.id AS locker_id,
                       l.building,
                       l.hallway,
                       l.locker_number
                FROM dbo.school_lockers AS l
                WHERE l.school_id = ?
                  AND l.out_of_service = 0
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.student_locker_assignments AS sla
                      WHERE sla.locker_id = l.id
                        AND sla.released_at IS NULL
                  )
                """);
        List<Object> params = new ArrayList<>();
        params.add(filter.schoolId());

        String building = trimToNull(filter.building(), 80);
        String hallway = trimToNull(filter.hallway(), 80);
        if (building != null) {
            sql.append(" AND l.building COLLATE DATABASE_DEFAULT = ? ");
            params.add(building);
        }
        if (hallway != null) {
            sql.append(" AND l.hallway COLLATE DATABASE_DEFAULT = ? ");
            params.add(hallway);
        }
        sql.append(" ORDER BY l.building ASC, l.hallway ASC, LEN(l.locker_number) ASC, l.locker_number ASC, l.id ASC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new AvailableLockerRow(
                        rs.getLong("locker_id"),
                        rs.getString("building"),
                        rs.getString("hallway"),
                        rs.getString("locker_number")))
                .list();
    }

    private static void rotateSingleLockerInTx(
            JdbcClient jdbc,
            long lockerId,
            String explicitNextCombo,
            Integer explicitNextSlot,
            long actorUserId,
            Instant rotatedAt) {
        record CurCombo(String combo, int slot, String historyJson) {}
        CurCombo cur = jdbc.sql("""
                        SELECT current_combination, combination_slot, combination_history_json
                        FROM dbo.school_lockers
                        WHERE id = ?
                        """)
                .param(lockerId)
                .query((rs, n) -> new CurCombo(
                        rs.getString("current_combination"),
                        rs.getInt("combination_slot"),
                        rs.getString("combination_history_json")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Locker not found: " + lockerId));

        int nextSlot = explicitNextSlot != null
                ? validateSlot(explicitNextSlot)
                : ((cur.slot() % MAX_COMBO_SLOT) + 1);
        String nextCombo = explicitNextCombo != null
                ? explicitNextCombo
                : generateCombinationAvoiding(cur.combo());
        String updatedHistory = appendCombinationHistory(
                cur.historyJson(), cur.slot(), cur.combo(), rotatedAt, actorUserId);

        jdbc.sql("""
                UPDATE dbo.school_lockers
                SET current_combination = ?,
                    combination_slot = ?,
                    combination_history_json = ?,
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)
                .params(nextCombo, nextSlot, updatedHistory, lockerId)
                .update();
    }

    static List<CombinationHistoryEntry> parseCombinationHistory(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = JSON.readTree(json);
            if (!root.isArray()) {
                return List.of();
            }
            List<CombinationHistoryEntry> entries = new ArrayList<>(root.size());
            for (JsonNode node : root) {
                int slot = node.path("slot").asInt(1);
                String combo = node.path("combo").asString("");
                String rotatedStr = node.path("rotated_at").asString(null);
                Instant rotatedAt = null;
                if (rotatedStr != null && !rotatedStr.isBlank()) {
                    try {
                        rotatedAt = Instant.parse(rotatedStr);
                    } catch (RuntimeException ignored) {
                        rotatedAt = null;
                    }
                }
                JsonNode actorNode = node.get("actor_user_id");
                Long actorId = (actorNode != null && !actorNode.isNull() && actorNode.canConvertToLong())
                        ? actorNode.asLong()
                        : null;
                entries.add(new CombinationHistoryEntry(slot, combo, rotatedAt, actorId));
            }
            return List.copyOf(entries);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    static String appendCombinationHistory(
            String existingJson, int priorSlot, String priorCombo, Instant rotatedAt, long actorUserId) {
        List<CombinationHistoryEntry> existing = parseCombinationHistory(existingJson);
        List<Map<String, Object>> serialized = new ArrayList<>(existing.size() + 1);
        for (CombinationHistoryEntry entry : existing) {
            serialized.add(toHistoryMap(entry.slot(), entry.combo(), entry.rotatedAt(), entry.actorUserId()));
        }
        serialized.add(toHistoryMap(priorSlot, priorCombo, rotatedAt, actorUserId));
        return JSON.writeValueAsString(serialized);
    }

    private static Map<String, Object> toHistoryMap(
            int slot, String combo, Instant rotatedAt, Long actorUserId) {
        Map<String, Object> m = new LinkedHashMap<>(4);
        m.put("slot", slot);
        m.put("combo", combo);
        m.put("rotated_at", rotatedAt == null ? null : rotatedAt.truncatedTo(ChronoUnit.MILLIS).toString());
        m.put("actor_user_id", actorUserId);
        return m;
    }

    private static String generateCombinationAvoiding(String avoidCombo) {
        for (int attempt = 0; attempt < 20; attempt++) {
            int a = RANDOM.nextInt(40);
            int b = RANDOM.nextInt(40);
            while (b == a) {
                b = RANDOM.nextInt(40);
            }
            int c = RANDOM.nextInt(40);
            while (c == b) {
                c = RANDOM.nextInt(40);
            }
            String candidate = String.format("%02d-%02d-%02d", a, b, c);
            if (!candidate.equals(avoidCombo)) {
                return candidate;
            }
        }
        return "07-19-33".equals(avoidCombo) ? "11-23-35" : "07-19-33";
    }

    private Instant nowUtc() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    private static String lockerSchoolLockKey(long schoolId) {
        return "lockers:school:" + schoolId;
    }

    private static int validateSlot(int slot) {
        if (slot < 1 || slot > MAX_COMBO_SLOT) {
            throw new IllegalArgumentException("Combination slot must be between 1 and " + MAX_COMBO_SLOT + ".");
        }
        return slot;
    }

    private static String requireNonBlank(String value, String label, int maxLen) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw new IllegalArgumentException(label + " cannot exceed " + maxLen + " characters.");
        }
        return trimmed;
    }

    private static String trimToNull(String value, int maxLen) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, Supplier<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited locker transaction failed.", e);
        }
    }
}
