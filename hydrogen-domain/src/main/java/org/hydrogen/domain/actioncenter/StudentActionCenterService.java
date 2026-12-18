package org.hydrogen.domain.actioncenter;

import static org.hydrogen.domain.actioncenter.StudentActionCenterModels.*;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Core backend service for the Hydrogen SIS Student Action Center ({@code V079}).
 *
 * <p>Provides permission verification ({@code students.action_center}), live smart groups, saved
 * student group management, read-only plain-English plan previews, and transactional execution of
 * real SIS bulk actions with full {@link ActorContextConnection} attribution and append-only
 * {@code dbo.student_action_center_runs} audit logging.
 */
@Service
public class StudentActionCenterService {

    private static final int SQL_UNIQUE_INDEX_VIOLATION = 2601;
    private static final int SQL_UNIQUE_CONSTRAINT_VIOLATION = 2627;
    private static final int MAX_GROUP_NAME_LENGTH = 120;
    private static final int MAX_GROUP_DESCRIPTION_LENGTH = 400;
    private static final int MAX_PROMPT_LENGTH = 1000;
    private static final int MAX_ACTOR_NAME_LENGTH = 160;
    private static final int MAX_RECENT_RUNS = 100;
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");

    private static final Set<String> VALID_CONFERENCE_TOPICS = Set.of(
            "academic_progress",
            "edp_career",
            "attendance",
            "mtss_irip",
            "behavior_support",
            "college_financial_aid",
            "family_coordination",
            "other");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final StudentScopeService studentScope;
    private final PlainEnglishSisActionPlanner planner;
    private final Clock clock;

    @Autowired
    public StudentActionCenterService(StudentScopeService studentScope, PlainEnglishSisActionPlanner planner) {
        this(studentScope, planner, Clock.systemUTC());
    }

    public StudentActionCenterService(
            StudentScopeService studentScope,
            PlainEnglishSisActionPlanner planner,
            Clock clock) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.planner = Objects.requireNonNull(planner, "planner");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- Permission checks -----------------------------------------------------------------------------

    /** Whether {@code userId} currently holds an active role with {@code students.action_center}. */
    public boolean hasPermission(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return false;
        }
        try {
            Long count = JdbcClient.create(ds).sql("""
                            SELECT COUNT(*)
                            FROM dbo.user_role_assignments AS ura
                            JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                            JOIN dbo.users AS u ON u.id = ura.user_id
                            WHERE ura.user_id = ?
                              AND ura.active = 1
                              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                              AND u.status = N'active'
                              AND rp.permission_key COLLATE DATABASE_DEFAULT = N'students.action_center'
                            """)
                    .param(userId)
                    .query(Long.class)
                    .single();
            return count != null && count > 0;
        } catch (DataAccessException ex) {
            return false;
        }
    }

    private void requirePermission(DataSource ds, long userId) {
        if (!hasPermission(ds, userId)) {
            throw new ActionCenterException("Missing permission: " + PERMISSION_ACTION_CENTER);
        }
    }

    // ---- Student, Smart Group, Counselor & Saved Group Reads -------------------------------------------

    /** Lists selectable students within {@code actorUserId}'s reach and optional {@code activeSchoolId}. */
    public List<StudentRow> listStudents(DataSource ds, long actorUserId, Long activeSchoolId) {
        Objects.requireNonNull(ds, "ds");
        requirePermission(ds, actorUserId);

        ScopeFilter filter = studentScope.viewFilter(ds, actorUserId);
        if (filter.isNone()) {
            return List.of();
        }

        Long currentYearId = findCurrentSchoolYearId(ds);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT
                    s.id,
                    COALESCE(NULLIF(LTRIM(RTRIM(s.preferred_first_name)), N''), s.first_name) AS effective_first_name,
                    s.last_name,
                    s.sis_id,
                    s.grade_level,
                    sc.name AS school_name,
                    s.status,
                    ca.counselor_name,
                    CASE WHEN spa.id IS NOT NULL THEN 1 ELSE 0 END AS has_portal_account
                FROM dbo.students AS s
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                OUTER APPLY (
                    SELECT TOP (1) cu.display_name AS counselor_name
                    FROM dbo.student_counselor_assignments AS sca
                    JOIN dbo.users AS cu ON cu.id = sca.counselor_user_id
                    WHERE sca.student_id = s.id
                      AND sca.active = 1
                      AND sca.is_primary = 1
                      AND sca.effective_to IS NULL
                """);
        if (currentYearId != null) {
            sql.append(" ORDER BY CASE WHEN sca.school_year_id = ? THEN 0 ELSE 1 END, sca.effective_from DESC, sca.id DESC ");
            params.add(currentYearId);
        } else {
            sql.append(" ORDER BY sca.effective_from DESC, sca.id DESC ");
        }
        sql.append("""
                ) AS ca
                LEFT JOIN dbo.student_portal_accounts AS spa
                       ON spa.student_id = s.id AND spa.enabled = 1
                WHERE (""").append(filter.sql()).append(") ");
        params.addAll(filter.params());

        if (activeSchoolId != null && activeSchoolId > 0) {
            sql.append(" AND s.school_id = ? ");
            params.add(activeSchoolId);
        }
        sql.append(" ORDER BY s.last_name ASC, effective_first_name ASC, s.id ASC ");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, rowNum) -> {
                    String first = safeTrim(rs.getString("effective_first_name"));
                    String last = safeTrim(rs.getString("last_name"));
                    String display = (first + " " + last).trim();
                    return new StudentRow(
                            rs.getLong("id"),
                            display,
                            rs.getString("sis_id"),
                            rs.getString("grade_level"),
                            rs.getString("school_name"),
                            rs.getString("status"),
                            rs.getString("counselor_name"),
                            rs.getInt("has_portal_account") == 1);
                })
                .list();
    }

    /** Computes the 5 live smart groups scoped to {@code actorUserId} and optional {@code activeSchoolId}. */
    public List<SmartGroupView> listSmartGroups(DataSource ds, long actorUserId, Long activeSchoolId) {
        Objects.requireNonNull(ds, "ds");
        requirePermission(ds, actorUserId);

        ScopeFilter filter = studentScope.viewFilter(ds, actorUserId);
        if (filter.isNone()) {
            return List.of(
                    new SmartGroupView(SMART_ALL_ACTIVE, "All active students", "Currently active students in scope.", 0),
                    new SmartGroupView(SMART_NO_COUNSELOR, "No counselor assigned", "Active students without a primary counselor.", 0),
                    new SmartGroupView(SMART_MISSING_GUARDIAN_EMAIL, "Missing guardian email", "Active students with no guardian email on file.", 0),
                    new SmartGroupView(SMART_GRADE_9_12, "High school (Grades 9-12)", "Active students in grades 9 through 12.", 0),
                    new SmartGroupView(SMART_WITHDRAWN, "Recently withdrawn", "Students currently marked as withdrawn.", 0));
        }

        int allActive = countBySmartPredicate(ds, filter, activeSchoolId, smartPredicate(SMART_ALL_ACTIVE));
        int noCounselor = countBySmartPredicate(ds, filter, activeSchoolId, smartPredicate(SMART_NO_COUNSELOR));
        int missingEmail = countBySmartPredicate(ds, filter, activeSchoolId, smartPredicate(SMART_MISSING_GUARDIAN_EMAIL));
        int grade912 = countBySmartPredicate(ds, filter, activeSchoolId, smartPredicate(SMART_GRADE_9_12));
        int withdrawn = countBySmartPredicate(ds, filter, activeSchoolId, smartPredicate(SMART_WITHDRAWN));

        return List.of(
                new SmartGroupView(SMART_ALL_ACTIVE, "All active students", "Currently active students in scope.", allActive),
                new SmartGroupView(SMART_NO_COUNSELOR, "No counselor assigned", "Active students without a primary counselor.", noCounselor),
                new SmartGroupView(SMART_MISSING_GUARDIAN_EMAIL, "Missing guardian email", "Active students with no guardian email on file.", missingEmail),
                new SmartGroupView(SMART_GRADE_9_12, "High school (Grades 9-12)", "Active students in grades 9 through 12.", grade912),
                new SmartGroupView(SMART_WITHDRAWN, "Recently withdrawn", "Students currently marked as withdrawn.", withdrawn));
    }

    /** Resolves the ordered list of student IDs belonging to a smart group key within the actor's scope. */
    public List<Long> resolveSmartGroupStudentIds(
            DataSource ds, long actorUserId, Long activeSchoolId, String smartGroupKey) {
        Objects.requireNonNull(ds, "ds");
        requirePermission(ds, actorUserId);

        String predicate = smartPredicate(smartGroupKey);
        if (predicate == null) {
            return List.of();
        }
        ScopeFilter filter = studentScope.viewFilter(ds, actorUserId);
        if (filter.isNone()) {
            return List.of();
        }

        List<Object> params = new ArrayList<>(filter.params());
        StringBuilder sql = new StringBuilder("SELECT s.id FROM dbo.students AS s WHERE (")
                .append(filter.sql())
                .append(") AND (")
                .append(predicate)
                .append(") ");
        if (activeSchoolId != null && activeSchoolId > 0) {
            sql.append(" AND s.school_id = ? ");
            params.add(activeSchoolId);
        }
        sql.append(" ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC ");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(Long.class)
                .list();
    }

    /** Lists saved student groups with member IDs filtered to {@code actorUserId}'s reach and {@code activeSchoolId}. */
    public List<StudentGroupView> listGroups(DataSource ds, long actorUserId, Long activeSchoolId) {
        Objects.requireNonNull(ds, "ds");
        requirePermission(ds, actorUserId);

        JdbcClient jdbc = JdbcClient.create(ds);
        List<GroupMeta> groups = jdbc.sql("""
                        SELECT id, name, description
                        FROM dbo.student_groups
                        ORDER BY name ASC, id ASC
                        """)
                .query((rs, n) -> new GroupMeta(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("description")))
                .list();
        if (groups.isEmpty()) {
            return List.of();
        }

        Map<Long, List<Long>> membersByGroup = new LinkedHashMap<>();
        ScopeFilter filter = studentScope.viewFilter(ds, actorUserId);
        if (!filter.isNone()) {
            List<Object> params = new ArrayList<>(filter.params());
            StringBuilder sql = new StringBuilder("""
                    SELECT m.group_id, m.student_id
                    FROM dbo.student_group_members AS m
                    JOIN dbo.students AS s ON s.id = m.student_id
                    WHERE (""").append(filter.sql()).append(") ");
            if (activeSchoolId != null && activeSchoolId > 0) {
                sql.append(" AND s.school_id = ? ");
                params.add(activeSchoolId);
            }
            sql.append(" ORDER BY m.group_id ASC, s.last_name ASC, s.first_name ASC, m.student_id ASC ");

            jdbc.sql(sql.toString())
                    .params(params)
                    .query((rs, n) -> {
                        long gid = rs.getLong("group_id");
                        long sid = rs.getLong("student_id");
                        membersByGroup.computeIfAbsent(gid, k -> new ArrayList<>()).add(sid);
                        return null;
                    })
                    .list();
        }

        List<StudentGroupView> views = new ArrayList<>(groups.size());
        for (GroupMeta g : groups) {
            List<Long> ids = membersByGroup.getOrDefault(g.id(), List.of());
            views.add(new StudentGroupView(g.id(), g.name(), g.description(), ids.size(), ids));
        }
        return List.copyOf(views);
    }

    /** Lists active counselor display names in scope for planner hints and UI suggestions. */
    public List<String> listCounselorNames(DataSource ds, Long activeSchoolId) {
        Objects.requireNonNull(ds, "ds");
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT DISTINCT u.display_name
                FROM dbo.users AS u
                JOIN dbo.user_role_assignments AS ura ON ura.user_id = u.id
                JOIN dbo.roles AS r ON r.id = ura.role_id
                WHERE u.status = N'active'
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND (r.role_key COLLATE DATABASE_DEFAULT = N'counselor'
                       OR r.reach COLLATE DATABASE_DEFAULT = N'caseload')
                """);
        if (activeSchoolId != null && activeSchoolId > 0) {
            sql.append(" AND (ura.school_id IS NULL OR ura.school_id = ?) ");
            params.add(activeSchoolId);
        }
        sql.append(" ORDER BY u.display_name ASC ");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(String.class)
                .list();
    }

    /** Lists recent Action Center execution runs from the append-only audit ledger. */
    public List<RunHistoryItem> listRecentRuns(DataSource ds, long actorUserId, int limit) {
        Objects.requireNonNull(ds, "ds");
        requirePermission(ds, actorUserId);

        int capped = Math.min(Math.max(1, limit), MAX_RECENT_RUNS);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (?)
                            id,
                            prompt_text,
                            planner_mode,
                            actor_display_name,
                            status,
                            target_count,
                            succeeded_count,
                            skipped_count,
                            failed_count,
                            created_at
                        FROM dbo.student_action_center_runs
                        ORDER BY created_at DESC, id DESC
                        """)
                .param(capped)
                .query((rs, n) -> {
                    Timestamp ts = rs.getTimestamp("created_at");
                    return new RunHistoryItem(
                            rs.getLong("id"),
                            rs.getString("prompt_text"),
                            rs.getString("planner_mode"),
                            rs.getString("actor_display_name"),
                            rs.getString("status"),
                            rs.getInt("target_count"),
                            rs.getInt("succeeded_count"),
                            rs.getInt("skipped_count"),
                            rs.getInt("failed_count"),
                            ts != null ? ts.toInstant() : Instant.EPOCH);
                })
                .list();
    }

    // ---- Saved Group CRUD ------------------------------------------------------------------------------

    /** Creates a saved student group and adds the visible selected students inside one audited transaction. */
    public StudentGroupView createGroup(
            DataSource ds,
            long actorUserId,
            String name,
            String description,
            Collection<Long> studentIds) {
        Objects.requireNonNull(ds, "ds");
        requirePermission(ds, actorUserId);

        String trimmedName = safeTrim(name);
        if (trimmedName.isEmpty()) {
            throw new ActionCenterException("Group name is required.");
        }
        if (trimmedName.length() > MAX_GROUP_NAME_LENGTH) {
            throw new ActionCenterException("Group name must be " + MAX_GROUP_NAME_LENGTH + " characters or fewer.");
        }
        String trimmedDesc = safeTrim(description);
        if (trimmedDesc.length() > MAX_GROUP_DESCRIPTION_LENGTH) {
            trimmedDesc = trimmedDesc.substring(0, MAX_GROUP_DESCRIPTION_LENGTH).trim();
        }
        String nullableDesc = trimmedDesc.isEmpty() ? null : trimmedDesc;

        List<Long> requested = sanitizeIds(studentIds);
        List<Long> visibleIds = requested.isEmpty()
                ? List.of()
                : filterVisibleStudentIds(ds, actorUserId, null, requested);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    long groupId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.student_groups (name, description, created_by_user_id)
                            VALUES (?, ?, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        ps.setString(1, trimmedName);
                        if (nullableDesc == null) {
                            ps.setNull(2, Types.NVARCHAR);
                        } else {
                            ps.setString(2, nullableDesc);
                        }
                        ps.setLong(3, actorUserId);
                        ps.executeUpdate();
                        groupId = requireGeneratedKey(ps);
                    }

                    if (!visibleIds.isEmpty()) {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO dbo.student_group_members (group_id, student_id, added_by_user_id)
                                VALUES (?, ?, ?)
                                """)) {
                            for (Long sid : visibleIds) {
                                ps.setLong(1, groupId);
                                ps.setLong(2, sid);
                                ps.setLong(3, actorUserId);
                                ps.addBatch();
                            }
                            ps.executeBatch();
                        }
                    }

                    conn.commit();
                    return new StudentGroupView(
                            groupId, trimmedName, nullableDesc == null ? "" : nullableDesc, visibleIds.size(), visibleIds);
                } catch (SQLException ex) {
                    rollbackQuietly(conn, ex);
                    throw ex;
                } finally {
                    conn.setAutoCommit(prevAutoCommit);
                }
            });
        } catch (SQLException ex) {
            if (isDuplicateKey(ex)) {
                throw new ActionCenterException("A student group named \"" + trimmedName + "\" already exists.", ex);
            }
            throw new ActionCenterException("Unable to create student group: " + ex.getMessage(), ex);
        }
    }

    /** Deletes a saved student group (deleting its member rows first because every FK is ON DELETE NO ACTION). */
    public void deleteGroup(DataSource ds, long actorUserId, long groupId) {
        Objects.requireNonNull(ds, "ds");
        requirePermission(ds, actorUserId);
        if (groupId <= 0) {
            throw new ActionCenterException("Invalid student group.");
        }

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                boolean prevAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    try (PreparedStatement delMembers = conn.prepareStatement(
                            "DELETE FROM dbo.student_group_members WHERE group_id = ?")) {
                        delMembers.setLong(1, groupId);
                        delMembers.executeUpdate();
                    }
                    int deleted;
                    try (PreparedStatement delGroup = conn.prepareStatement(
                            "DELETE FROM dbo.student_groups WHERE id = ?")) {
                        delGroup.setLong(1, groupId);
                        deleted = delGroup.executeUpdate();
                    }
                    if (deleted == 0) {
                        conn.rollback();
                        throw new ActionCenterException("Student group not found.");
                    }
                    conn.commit();
                } catch (SQLException | RuntimeException ex) {
                    rollbackQuietly(conn, ex);
                    throw ex;
                } finally {
                    conn.setAutoCommit(prevAutoCommit);
                }
            });
        } catch (ActionCenterException ex) {
            throw ex;
        } catch (SQLException ex) {
            throw new ActionCenterException("Unable to delete student group: " + ex.getMessage(), ex);
        }
    }

    // ---- Read-Only Plan Preview ------------------------------------------------------------------------

    /** Builds a read-only {@link ActionPlan} preview without writing to the database. */
    public ActionPlan previewPlan(
            DataSource ds,
            long actorUserId,
            Long activeSchoolId,
            Collection<Long> selectedIds,
            String prompt) {
        Objects.requireNonNull(ds, "ds");
        requirePermission(ds, actorUserId);

        List<Long> requested = sanitizeIds(selectedIds);
        List<Long> visible = requested.isEmpty()
                ? List.of()
                : filterVisibleStudentIds(ds, actorUserId, activeSchoolId, requested);
        List<String> counselors = listCounselorNames(ds, activeSchoolId);
        return planner.plan(prompt, visible.size(), counselors);
    }

    // ---- Transactional Execution & Append-Only Audit Ledger --------------------------------------------

    /** Executes a confirmed {@link ActionPlan} across the selected students using a relative portal sign-in URL. */
    public ExecutionResult executePlan(
            DataSource ds,
            long actorUserId,
            Long activeSchoolId,
            Collection<Long> selectedIds,
            ActionPlan plan) {
        return executePlan(ds, actorUserId, activeSchoolId, selectedIds, plan, "");
    }

    /**
     * Executes a confirmed {@link ActionPlan} across the selected students inside an
     * {@link ActorContextConnection} transaction and appends an immutable audit record to
     * {@code dbo.student_action_center_runs}.
     */
    public ExecutionResult executePlan(
            DataSource ds,
            long actorUserId,
            Long activeSchoolId,
            Collection<Long> selectedIds,
            ActionPlan plan,
            String baseUrl) {
        Objects.requireNonNull(ds, "ds");
        requirePermission(ds, actorUserId);
        if (plan == null || plan.steps().isEmpty()) {
            throw new ActionCenterException("Action plan has no executable steps.");
        }

        List<Long> requestedIds = sanitizeIds(selectedIds);
        if (requestedIds.isEmpty()) {
            throw new ActionCenterException("Select at least one student before running actions.");
        }

        ScopeFilter filter = studentScope.viewFilter(ds, actorUserId);
        if (filter.isNone()) {
            throw new ActionCenterException("You do not have access to any students in the current scope.");
        }

        String normalizedBaseUrl = normalizeBaseUrl(baseUrl);
        LocalDate today = LocalDate.now(clock.withZone(DISTRICT_ZONE));

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    String actorDisplayName = loadUserDisplayName(conn, actorUserId);
                    Long currentYearId = findCurrentSchoolYearId(conn);
                    Map<Long, TargetStudent> visibleTargets =
                            loadVisibleTargetStudents(conn, filter, activeSchoolId, requestedIds);

                    List<StudentStepOutcome> outcomes = new ArrayList<>();
                    List<PrintableSlip> slips = new ArrayList<>();

                    for (Long reqId : requestedIds) {
                        if (!visibleTargets.containsKey(reqId)) {
                            outcomes.add(new StudentStepOutcome(
                                    reqId,
                                    "Student #" + reqId,
                                    "",
                                    "scope_check",
                                    OUTCOME_SKIPPED,
                                    "Student is outside your school reach or was not found."));
                        }
                    }

                    List<TargetStudent> targets = new ArrayList<>(visibleTargets.values());
                    for (PlannedStep step : plan.steps()) {
                        executeStep(
                                conn,
                                actorUserId,
                                actorDisplayName,
                                activeSchoolId,
                                currentYearId,
                                today,
                                normalizedBaseUrl,
                                step,
                                targets,
                                outcomes,
                                slips);
                    }

                    int succeeded = 0;
                    int skipped = 0;
                    int failed = 0;
                    for (StudentStepOutcome o : outcomes) {
                        switch (o.status()) {
                            case OUTCOME_OK -> succeeded++;
                            case OUTCOME_SKIPPED -> skipped++;
                            default -> failed++;
                        }
                    }

                    String runStatus;
                    if (failed == 0) {
                        runStatus = RUN_COMPLETED;
                    } else if (succeeded > 0 || skipped > 0) {
                        runStatus = RUN_PARTIAL;
                    } else {
                        runStatus = RUN_FAILED;
                    }

                    String summaryText = buildSummaryText(targets.size(), plan.steps().size(), succeeded, skipped, failed);
                    String planJson = JSON.writeValueAsString(plan);
                    String outcomesJson = JSON.writeValueAsString(outcomes);

                    long runId = insertRunAudit(
                            conn,
                            actorUserId,
                            actorDisplayName,
                            plan.prompt(),
                            plan.plannerMode(),
                            planJson,
                            runStatus,
                            targets.size(),
                            succeeded,
                            skipped,
                            failed,
                            outcomesJson);

                    conn.commit();
                    return new ExecutionResult(
                            runId,
                            runStatus,
                            targets.size(),
                            succeeded,
                            skipped,
                            failed,
                            outcomes,
                            slips,
                            summaryText);
                } catch (SQLException | RuntimeException ex) {
                    rollbackQuietly(conn, ex);
                    throw ex;
                } finally {
                    conn.setAutoCommit(prevAutoCommit);
                }
            });
        } catch (ActionCenterException ex) {
            throw ex;
        } catch (SQLException ex) {
            throw new ActionCenterException("Action Center execution failed: " + ex.getMessage(), ex);
        }
    }

    // ---- Step Execution Handlers -----------------------------------------------------------------------

    private void executeStep(
            Connection conn,
            long actorUserId,
            String actorDisplayName,
            Long activeSchoolId,
            Long currentYearId,
            LocalDate today,
            String baseUrl,
            PlannedStep step,
            List<TargetStudent> targets,
            List<StudentStepOutcome> outcomes,
            List<PrintableSlip> slips)
            throws SQLException {
        if (targets.isEmpty()) {
            return;
        }
        switch (step.actionKind()) {
            case ACTION_ADD_TO_GROUP -> executeAddToGroup(conn, actorUserId, step, targets, outcomes);
            case ACTION_REMOVE_FROM_GROUP -> executeRemoveFromGroup(conn, step, targets, outcomes);
            case ACTION_ASSIGN_COUNSELOR -> executeAssignCounselor(conn, actorUserId, currentYearId, today, step, targets, outcomes);
            case ACTION_LOG_COUNSELOR_NOTE -> executeLogCounselorNote(conn, actorUserId, actorDisplayName, currentYearId, today, step, targets, outcomes);
            case ACTION_QUEUE_FAMILY_NOTICE -> executeQueueFamilyNotice(conn, actorUserId, activeSchoolId, step, targets, outcomes);
            case ACTION_GENERATE_PORTAL_SLIPS -> executeGeneratePortalSlips(baseUrl, targets, outcomes, slips);
            default -> {
                for (TargetStudent st : targets) {
                    outcomes.add(new StudentStepOutcome(
                            st.studentId(),
                            st.displayName(),
                            st.sisId(),
                            step.actionKind(),
                            OUTCOME_FAILED,
                            "Unsupported action kind: " + step.actionKind()));
                }
            }
        }
    }

    private void executeAddToGroup(
            Connection conn,
            long actorUserId,
            PlannedStep step,
            List<TargetStudent> targets,
            List<StudentStepOutcome> outcomes)
            throws SQLException {
        String groupName = truncate(safeTrim(step.params().get("groupName")), MAX_GROUP_NAME_LENGTH);
        if (groupName.isEmpty()) {
            failAll(targets, ACTION_ADD_TO_GROUP, "Group name was missing.", outcomes);
            return;
        }

        Long groupId = findGroupIdByName(conn, groupName);
        if (groupId == null) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_groups (name, description, created_by_user_id)
                    VALUES (?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, groupName);
                ps.setString(2, "Created via Student Action Center");
                ps.setLong(3, actorUserId);
                ps.executeUpdate();
                groupId = requireGeneratedKey(ps);
            }
        }

        for (TargetStudent st : targets) {
            boolean exists;
            try (PreparedStatement check = conn.prepareStatement("""
                    SELECT COUNT(*)
                    FROM dbo.student_group_members
                    WHERE group_id = ? AND student_id = ?
                    """)) {
                check.setLong(1, groupId);
                check.setLong(2, st.studentId());
                try (ResultSet rs = check.executeQuery()) {
                    exists = rs.next() && rs.getInt(1) > 0;
                }
            }
            if (exists) {
                outcomes.add(new StudentStepOutcome(
                        st.studentId(),
                        st.displayName(),
                        st.sisId(),
                        ACTION_ADD_TO_GROUP,
                        OUTCOME_SKIPPED,
                        "Already a member of group \"" + groupName + "\"."));
                continue;
            }
            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.student_group_members (group_id, student_id, added_by_user_id)
                    VALUES (?, ?, ?)
                    """)) {
                ins.setLong(1, groupId);
                ins.setLong(2, st.studentId());
                ins.setLong(3, actorUserId);
                ins.executeUpdate();
            }
            outcomes.add(new StudentStepOutcome(
                    st.studentId(),
                    st.displayName(),
                    st.sisId(),
                    ACTION_ADD_TO_GROUP,
                    OUTCOME_OK,
                    "Added to group \"" + groupName + "\"."));
        }
    }

    private void executeRemoveFromGroup(
            Connection conn,
            PlannedStep step,
            List<TargetStudent> targets,
            List<StudentStepOutcome> outcomes)
            throws SQLException {
        String groupName = truncate(safeTrim(step.params().get("groupName")), MAX_GROUP_NAME_LENGTH);
        if (groupName.isEmpty()) {
            failAll(targets, ACTION_REMOVE_FROM_GROUP, "Group name was missing.", outcomes);
            return;
        }

        Long groupId = findGroupIdByName(conn, groupName);
        if (groupId == null) {
            for (TargetStudent st : targets) {
                outcomes.add(new StudentStepOutcome(
                        st.studentId(),
                        st.displayName(),
                        st.sisId(),
                        ACTION_REMOVE_FROM_GROUP,
                        OUTCOME_SKIPPED,
                        "Group \"" + groupName + "\" does not exist."));
            }
            return;
        }

        for (TargetStudent st : targets) {
            int deleted;
            try (PreparedStatement del = conn.prepareStatement("""
                    DELETE FROM dbo.student_group_members
                    WHERE group_id = ? AND student_id = ?
                    """)) {
                del.setLong(1, groupId);
                del.setLong(2, st.studentId());
                deleted = del.executeUpdate();
            }
            if (deleted > 0) {
                outcomes.add(new StudentStepOutcome(
                        st.studentId(),
                        st.displayName(),
                        st.sisId(),
                        ACTION_REMOVE_FROM_GROUP,
                        OUTCOME_OK,
                        "Removed from group \"" + groupName + "\"."));
            } else {
                outcomes.add(new StudentStepOutcome(
                        st.studentId(),
                        st.displayName(),
                        st.sisId(),
                        ACTION_REMOVE_FROM_GROUP,
                        OUTCOME_SKIPPED,
                        "Not a member of group \"" + groupName + "\"."));
            }
        }
    }

    private void executeAssignCounselor(
            Connection conn,
            long actorUserId,
            Long currentYearId,
            LocalDate today,
            PlannedStep step,
            List<TargetStudent> targets,
            List<StudentStepOutcome> outcomes)
            throws SQLException {
        String requested = safeTrim(step.params().get("counselorName"));
        if (requested.isEmpty()) {
            failAll(targets, ACTION_ASSIGN_COUNSELOR, "Counselor name was missing.", outcomes);
            return;
        }
        if (currentYearId == null) {
            failAll(targets, ACTION_ASSIGN_COUNSELOR, "No active school year is configured.", outcomes);
            return;
        }

        StaffMatch staff = resolveActiveStaffByNameOrEmail(conn, requested);
        if (staff == null) {
            failAll(targets, ACTION_ASSIGN_COUNSELOR,
                    "No unique active staff user matched \"" + requested + "\".", outcomes);
            return;
        }

        Date todaySql = Date.valueOf(today);
        for (TargetStudent st : targets) {
            Long existingId = null;
            Long existingCounselorId = null;
            try (PreparedStatement find = conn.prepareStatement("""
                    SELECT TOP (1) id, counselor_user_id
                    FROM dbo.student_counselor_assignments
                    WHERE student_id = ?
                      AND school_year_id = ?
                      AND active = 1
                      AND is_primary = 1
                      AND effective_to IS NULL
                    ORDER BY id DESC
                    """)) {
                find.setLong(1, st.studentId());
                find.setLong(2, currentYearId);
                try (ResultSet rs = find.executeQuery()) {
                    if (rs.next()) {
                        existingId = rs.getLong("id");
                        existingCounselorId = rs.getLong("counselor_user_id");
                    }
                }
            }

            if (existingCounselorId != null && existingCounselorId.longValue() == staff.userId()) {
                outcomes.add(new StudentStepOutcome(
                        st.studentId(),
                        st.displayName(),
                        st.sisId(),
                        ACTION_ASSIGN_COUNSELOR,
                        OUTCOME_SKIPPED,
                        "Already assigned to counselor " + staff.displayName() + "."));
                continue;
            }

            if (existingId != null) {
                try (PreparedStatement close = conn.prepareStatement("""
                        UPDATE dbo.student_counselor_assignments
                        SET active = 0,
                            effective_to = CASE WHEN effective_from > ? THEN effective_from ELSE ? END,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    close.setDate(1, todaySql);
                    close.setDate(2, todaySql);
                    close.setLong(3, existingId);
                    close.executeUpdate();
                }
            }

            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.student_counselor_assignments
                        (student_id, school_id, school_year_id, counselor_user_id,
                         is_primary, assignment_reason, effective_from, notes, active, assigned_by_user_id)
                    VALUES (?, ?, ?, ?, 1, N'manual_override', ?, N'Assigned via Student Action Center', 1, ?)
                    """)) {
                ins.setLong(1, st.studentId());
                ins.setLong(2, st.schoolId());
                ins.setLong(3, currentYearId);
                ins.setLong(4, staff.userId());
                ins.setDate(5, todaySql);
                ins.setLong(6, actorUserId);
                ins.executeUpdate();
            }

            outcomes.add(new StudentStepOutcome(
                    st.studentId(),
                    st.displayName(),
                    st.sisId(),
                    ACTION_ASSIGN_COUNSELOR,
                    OUTCOME_OK,
                    "Assigned primary counselor " + staff.displayName() + "."));
        }
    }

    private void executeLogCounselorNote(
            Connection conn,
            long actorUserId,
            String actorDisplayName,
            Long currentYearId,
            LocalDate today,
            PlannedStep step,
            List<TargetStudent> targets,
            List<StudentStepOutcome> outcomes)
            throws SQLException {
        if (currentYearId == null) {
            failAll(targets, ACTION_LOG_COUNSELOR_NOTE, "No active school year is configured.", outcomes);
            return;
        }
        String note = truncate(safeTrim(step.params().get("note")), 1000);
        if (note.isEmpty()) {
            note = "Flagged for counselor check-in via Student Action Center.";
        }
        String topic = safeTrim(step.params().get("topicCategory"));
        if (!VALID_CONFERENCE_TOPICS.contains(topic)) {
            topic = "other";
        }
        String attendees = truncate("Student Action Center (" + actorDisplayName + ")", 300);
        Date todaySql = Date.valueOf(today);

        for (TargetStudent st : targets) {
            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.counseling_conference_logs
                        (student_id, school_id, school_year_id, occurred_on,
                         contact_method, topic_category, attendees_text, summary, recorded_by_user_id)
                    VALUES (?, ?, ?, ?, N'in_person', ?, ?, ?, ?)
                    """)) {
                ins.setLong(1, st.studentId());
                ins.setLong(2, st.schoolId());
                ins.setLong(3, currentYearId);
                ins.setDate(4, todaySql);
                ins.setString(5, topic);
                ins.setString(6, attendees);
                ins.setString(7, note);
                ins.setLong(8, actorUserId);
                ins.executeUpdate();
            }
            outcomes.add(new StudentStepOutcome(
                    st.studentId(),
                    st.displayName(),
                    st.sisId(),
                    ACTION_LOG_COUNSELOR_NOTE,
                    OUTCOME_OK,
                    "Logged counselor check-in note."));
        }
    }

    private void executeQueueFamilyNotice(
            Connection conn,
            long actorUserId,
            Long activeSchoolId,
            PlannedStep step,
            List<TargetStudent> targets,
            List<StudentStepOutcome> outcomes)
            throws SQLException {
        String subject = truncate(safeTrim(step.params().get("subject")), 200);
        if (subject.isEmpty()) {
            subject = "Family Notice";
        }
        String body = safeTrim(step.params().get("message"));
        if (body.isEmpty()) {
            body = "Please contact school staff regarding your student.";
        }

        Long broadcastSchoolId = activeSchoolId;
        if (broadcastSchoolId == null) {
            Set<Long> schoolIds = new LinkedHashSet<>();
            for (TargetStudent st : targets) {
                schoolIds.add(st.schoolId());
            }
            if (schoolIds.size() == 1) {
                broadcastSchoolId = schoolIds.iterator().next();
            }
        }

        String audienceJson = JSON.writeValueAsString(Map.of(
                "source", "student_action_center",
                "targetCount", targets.size()));

        long broadcastId;
        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.outreach_broadcasts
                    (school_id, title, body_text, channels_json, priority, audience_filter_json, status, created_by_user_id)
                VALUES (?, ?, ?, N'["email"]', N'routine', ?, N'draft', ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            if (broadcastSchoolId == null) {
                ins.setNull(1, Types.BIGINT);
            } else {
                ins.setLong(1, broadcastSchoolId);
            }
            ins.setString(2, subject);
            ins.setString(3, body);
            ins.setString(4, audienceJson);
            ins.setLong(5, actorUserId);
            ins.executeUpdate();
            broadcastId = requireGeneratedKey(ins);
        }

        for (TargetStudent st : targets) {
            List<GuardianEmail> guardians = new ArrayList<>();
            try (PreparedStatement q = conn.prepareStatement("""
                    SELECT g.id, LTRIM(RTRIM(g.email)) AS email
                    FROM dbo.student_guardians AS sg
                    JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                    WHERE sg.student_id = ?
                      AND sg.ended_at IS NULL
                      AND g.email IS NOT NULL
                      AND LEN(LTRIM(RTRIM(g.email))) > 0
                    ORDER BY ISNULL(sg.emergency_priority, 99) ASC, g.id ASC
                    """)) {
                q.setLong(1, st.studentId());
                try (ResultSet rs = q.executeQuery()) {
                    while (rs.next()) {
                        guardians.add(new GuardianEmail(rs.getLong("id"), rs.getString("email")));
                    }
                }
            }

            if (guardians.isEmpty()) {
                outcomes.add(new StudentStepOutcome(
                        st.studentId(),
                        st.displayName(),
                        st.sisId(),
                        ACTION_QUEUE_FAMILY_NOTICE,
                        OUTCOME_SKIPPED,
                        "No guardian email on file; notice skipped."));
                continue;
            }

            try (PreparedStatement insDel = conn.prepareStatement("""
                    INSERT INTO dbo.outreach_deliveries
                        (broadcast_id, student_id, guardian_id, channel, destination_e164_or_email, status, rendered_body_text)
                    VALUES (?, ?, ?, N'email', ?, N'queued', ?)
                    """)) {
                for (GuardianEmail ge : guardians) {
                    insDel.setLong(1, broadcastId);
                    insDel.setLong(2, st.studentId());
                    insDel.setLong(3, ge.guardianId());
                    insDel.setString(4, truncate(ge.email(), 320));
                    insDel.setString(5, body);
                    insDel.addBatch();
                }
                insDel.executeBatch();
            }

            outcomes.add(new StudentStepOutcome(
                    st.studentId(),
                    st.displayName(),
                    st.sisId(),
                    ACTION_QUEUE_FAMILY_NOTICE,
                    OUTCOME_OK,
                    "Queued family notice (broadcast #" + broadcastId + ") for " + guardians.size()
                            + (guardians.size() == 1 ? " guardian." : " guardians.")));
        }
    }

    private void executeGeneratePortalSlips(
            String baseUrl,
            List<TargetStudent> targets,
            List<StudentStepOutcome> outcomes,
            List<PrintableSlip> slips) {
        String signInUrl = baseUrl.isEmpty() ? "/sign-in" : baseUrl + "/sign-in";
        for (TargetStudent st : targets) {
            boolean hasAccount = !st.portalEmail().isEmpty();
            String codeOrLink = hasAccount
                    ? st.portalEmail() + " \u00b7 " + signInUrl
                    : "SIS ID " + st.sisId() + " \u00b7 " + signInUrl;
            String instructions = hasAccount
                    ? "Visit " + signInUrl + " and sign in with your student portal account (" + st.portalEmail()
                            + ") or your school SSO badge. Keep this slip private."
                    : "Visit " + signInUrl + " using your school SSO button or contact school staff with SIS ID "
                            + st.sisId() + " to activate your student portal login.";

            slips.add(new PrintableSlip(
                    st.studentId(),
                    st.displayName(),
                    st.sisId(),
                    st.gradeLevel(),
                    st.schoolName(),
                    "Student Portal Login Slip",
                    codeOrLink,
                    instructions));

            outcomes.add(new StudentStepOutcome(
                    st.studentId(),
                    st.displayName(),
                    st.sisId(),
                    ACTION_GENERATE_PORTAL_SLIPS,
                    OUTCOME_OK,
                    hasAccount
                            ? "Generated portal sign-in slip (" + st.portalEmail() + ")."
                            : "Generated portal handout slip using SIS ID " + st.sisId() + "."));
        }
    }

    // ---- Internal SQL Helpers --------------------------------------------------------------------------

    private int countBySmartPredicate(
            DataSource ds, ScopeFilter filter, Long activeSchoolId, String predicate) {
        List<Object> params = new ArrayList<>(filter.params());
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM dbo.students AS s WHERE (")
                .append(filter.sql())
                .append(") AND (")
                .append(predicate)
                .append(") ");
        if (activeSchoolId != null && activeSchoolId > 0) {
            sql.append(" AND s.school_id = ? ");
            params.add(activeSchoolId);
        }
        Integer count = JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    private static String smartPredicate(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        return switch (key.trim().toLowerCase(Locale.ROOT)) {
            case SMART_ALL_ACTIVE -> "s.status COLLATE DATABASE_DEFAULT = N'active'";
            case SMART_NO_COUNSELOR ->
                    "s.status COLLATE DATABASE_DEFAULT = N'active' AND NOT EXISTS ("
                            + "SELECT 1 FROM dbo.student_counselor_assignments AS sca "
                            + "WHERE sca.student_id = s.id AND sca.active = 1 AND sca.is_primary = 1 AND sca.effective_to IS NULL)";
            case SMART_MISSING_GUARDIAN_EMAIL ->
                    "s.status COLLATE DATABASE_DEFAULT = N'active' AND NOT EXISTS ("
                            + "SELECT 1 FROM dbo.student_guardians AS sg "
                            + "JOIN dbo.guardians AS g ON g.id = sg.guardian_id "
                            + "WHERE sg.student_id = s.id AND sg.ended_at IS NULL "
                            + "AND g.email IS NOT NULL AND LEN(LTRIM(RTRIM(g.email))) > 0)";
            case SMART_GRADE_9_12 ->
                    "s.status COLLATE DATABASE_DEFAULT = N'active' "
                            + "AND LTRIM(RTRIM(ISNULL(s.grade_level, N''))) COLLATE DATABASE_DEFAULT IN (N'9', N'09', N'10', N'11', N'12')";
            case SMART_WITHDRAWN -> "s.status COLLATE DATABASE_DEFAULT = N'withdrawn'";
            default -> null;
        };
    }

    private List<Long> filterVisibleStudentIds(
            DataSource ds, long actorUserId, Long activeSchoolId, List<Long> candidateIds) {
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        ScopeFilter filter = studentScope.viewFilter(ds, actorUserId);
        if (filter.isNone()) {
            return List.of();
        }
        String placeholders = String.join(",", Collections.nCopies(candidateIds.size(), "?"));
        List<Object> params = new ArrayList<>(candidateIds);
        params.addAll(filter.params());

        StringBuilder sql = new StringBuilder("SELECT s.id FROM dbo.students AS s WHERE s.id IN (")
                .append(placeholders)
                .append(") AND (")
                .append(filter.sql())
                .append(") ");
        if (activeSchoolId != null && activeSchoolId > 0) {
            sql.append(" AND s.school_id = ? ");
            params.add(activeSchoolId);
        }

        Set<Long> allowed = new LinkedHashSet<>(JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(Long.class)
                .list());
        List<Long> ordered = new ArrayList<>();
        for (Long id : candidateIds) {
            if (allowed.contains(id)) {
                ordered.add(id);
            }
        }
        return ordered;
    }

    private Map<Long, TargetStudent> loadVisibleTargetStudents(
            Connection conn, ScopeFilter filter, Long activeSchoolId, List<Long> requestedIds)
            throws SQLException {
        if (requestedIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", Collections.nCopies(requestedIds.size(), "?"));
        StringBuilder sql = new StringBuilder("""
                SELECT
                    s.id,
                    COALESCE(NULLIF(LTRIM(RTRIM(s.preferred_first_name)), N''), s.first_name) AS effective_first_name,
                    s.last_name,
                    s.sis_id,
                    s.grade_level,
                    s.school_id,
                    sc.name AS school_name,
                    spa.email AS portal_email
                FROM dbo.students AS s
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                LEFT JOIN dbo.student_portal_accounts AS spa
                       ON spa.student_id = s.id AND spa.enabled = 1
                WHERE s.id IN (""").append(placeholders).append(") AND (").append(filter.sql()).append(") ");
        if (activeSchoolId != null && activeSchoolId > 0) {
            sql.append(" AND s.school_id = ? ");
        }

        Map<Long, TargetStudent> loaded = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int idx = 1;
            for (Long id : requestedIds) {
                ps.setLong(idx++, id);
            }
            for (Object param : filter.params()) {
                ps.setObject(idx++, param);
            }
            if (activeSchoolId != null && activeSchoolId > 0) {
                ps.setLong(idx, activeSchoolId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong("id");
                    String first = safeTrim(rs.getString("effective_first_name"));
                    String last = safeTrim(rs.getString("last_name"));
                    loaded.put(id, new TargetStudent(
                            id,
                            (first + " " + last).trim(),
                            safeTrim(rs.getString("sis_id")),
                            safeTrim(rs.getString("grade_level")),
                            rs.getLong("school_id"),
                            safeTrim(rs.getString("school_name")),
                            safeTrim(rs.getString("portal_email"))));
                }
            }
        }

        Map<Long, TargetStudent> ordered = new LinkedHashMap<>();
        for (Long id : requestedIds) {
            TargetStudent st = loaded.get(id);
            if (st != null) {
                ordered.put(id, st);
            }
        }
        return ordered;
    }

    private Long findCurrentSchoolYearId(DataSource ds) {
        JdbcClient jdbc = JdbcClient.create(ds);
        return jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElseGet(() -> jdbc.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY starts_on DESC, id DESC")
                        .query(Long.class)
                        .optional()
                        .orElse(null));
    }

    private Long findCurrentSchoolYearId(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC");
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                return rs.getLong(1);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TOP (1) id FROM dbo.school_years ORDER BY starts_on DESC, id DESC");
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                return rs.getLong(1);
            }
        }
        return null;
    }

    private Long findGroupIdByName(Connection conn, String groupName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id
                FROM dbo.student_groups
                WHERE name COLLATE DATABASE_DEFAULT = ?
                """)) {
            ps.setString(1, groupName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("id") : null;
            }
        }
    }

    private StaffMatch resolveActiveStaffByNameOrEmail(Connection conn, String query) throws SQLException {
        String needle = query.trim().toLowerCase(Locale.ROOT);
        List<StaffMatch> allActive = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT u.id, u.display_name, u.email,
                       CASE WHEN EXISTS (
                           SELECT 1
                           FROM dbo.user_role_assignments AS ura
                           JOIN dbo.roles AS r ON r.id = ura.role_id
                           WHERE ura.user_id = u.id
                             AND ura.active = 1
                             AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                             AND (r.role_key COLLATE DATABASE_DEFAULT = N'counselor'
                                  OR r.reach COLLATE DATABASE_DEFAULT = N'caseload')
                       ) THEN 1 ELSE 0 END AS is_counselor
                FROM dbo.users AS u
                WHERE u.status = N'active'
                  AND NOT EXISTS (SELECT 1 FROM dbo.student_portal_accounts AS spa WHERE spa.user_id = u.id)
                  AND NOT EXISTS (SELECT 1 FROM dbo.guardians AS g WHERE g.user_id = u.id)
                ORDER BY u.id ASC
                """);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                allActive.add(new StaffMatch(
                        rs.getLong("id"),
                        safeTrim(rs.getString("display_name")),
                        safeTrim(rs.getString("email")),
                        rs.getInt("is_counselor") == 1));
            }
        }

        // 1. Exact match on display_name or email (preferring counselors if somehow tied).
        List<StaffMatch> exact = allActive.stream()
                .filter(s -> s.displayName().toLowerCase(Locale.ROOT).equals(needle)
                        || s.email().toLowerCase(Locale.ROOT).equals(needle))
                .toList();
        if (exact.size() == 1) {
            return exact.getFirst();
        }
        List<StaffMatch> exactCounselors = exact.stream().filter(StaffMatch::isCounselor).toList();
        if (exactCounselors.size() == 1) {
            return exactCounselors.getFirst();
        }

        // 2. Unambiguous substring match on display_name or email.
        List<StaffMatch> partial = allActive.stream()
                .filter(s -> s.displayName().toLowerCase(Locale.ROOT).contains(needle)
                        || s.email().toLowerCase(Locale.ROOT).contains(needle))
                .toList();
        if (partial.size() == 1) {
            return partial.getFirst();
        }
        List<StaffMatch> partialCounselors = partial.stream().filter(StaffMatch::isCounselor).toList();
        if (partialCounselors.size() == 1) {
            return partialCounselors.getFirst();
        }
        return null;
    }

    private String loadUserDisplayName(Connection conn, long userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT display_name FROM dbo.users WHERE id = ?")) {
            ps.setLong(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String name = safeTrim(rs.getString("display_name"));
                    if (!name.isEmpty()) {
                        return truncate(name, MAX_ACTOR_NAME_LENGTH);
                    }
                }
            }
        }
        return "Staff User #" + userId;
    }

    private long insertRunAudit(
            Connection conn,
            long actorUserId,
            String actorDisplayName,
            String promptText,
            String plannerMode,
            String planJson,
            String status,
            int targetCount,
            int succeededCount,
            int skippedCount,
            int failedCount,
            String outcomesJson)
            throws SQLException {
        String safeMode = PLANNER_MODE_AI_ASSISTED.equals(plannerMode)
                ? PLANNER_MODE_AI_ASSISTED
                : PLANNER_MODE_DETERMINISTIC;
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.student_action_center_runs
                    (actor_user_id, actor_display_name, prompt_text, planner_mode, plan_json,
                     status, target_count, succeeded_count, skipped_count, failed_count, outcomes_json)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, actorUserId);
            ps.setString(2, truncate(actorDisplayName, MAX_ACTOR_NAME_LENGTH));
            ps.setString(3, truncate(safeTrim(promptText), MAX_PROMPT_LENGTH));
            ps.setString(4, safeMode);
            ps.setString(5, planJson);
            ps.setString(6, status);
            ps.setInt(7, targetCount);
            ps.setInt(8, succeededCount);
            ps.setInt(9, skippedCount);
            ps.setInt(10, failedCount);
            ps.setString(11, outcomesJson);
            ps.executeUpdate();
            return requireGeneratedKey(ps);
        }
    }

    private static void failAll(
            List<TargetStudent> targets,
            String actionKind,
            String message,
            List<StudentStepOutcome> outcomes) {
        for (TargetStudent st : targets) {
            outcomes.add(new StudentStepOutcome(
                    st.studentId(), st.displayName(), st.sisId(), actionKind, OUTCOME_FAILED, message));
        }
    }

    private static String buildSummaryText(
            int targetCount, int stepCount, int succeeded, int skipped, int failed) {
        StringBuilder sb = new StringBuilder();
        sb.append("Ran ").append(stepCount).append(stepCount == 1 ? " action across " : " actions across ")
                .append(targetCount).append(targetCount == 1 ? " student: " : " students: ")
                .append(succeeded).append(" succeeded");
        if (skipped > 0) {
            sb.append(", ").append(skipped).append(" skipped");
        }
        if (failed > 0) {
            sb.append(", ").append(failed).append(" failed");
        }
        sb.append('.');
        return sb.toString();
    }

    private static long requireGeneratedKey(PreparedStatement ps) throws SQLException {
        try (ResultSet keys = ps.getGeneratedKeys()) {
            if (keys.next()) {
                return keys.getLong(1);
            }
        }
        throw new SQLException("Expected generated primary key was not returned.");
    }

    private static boolean isDuplicateKey(SQLException ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLException sqlEx) {
                int code = sqlEx.getErrorCode();
                if (code == SQL_UNIQUE_INDEX_VIOLATION || code == SQL_UNIQUE_CONSTRAINT_VIOLATION) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void rollbackQuietly(Connection conn, Throwable primary) {
        try {
            conn.rollback();
        } catch (SQLException rollbackEx) {
            primary.addSuppressed(rollbackEx);
        }
    }

    private static List<Long> sanitizeIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Set<Long> unique = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id != null && id > 0) {
                unique.add(id);
            }
        }
        return List.copyOf(unique);
    }

    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "";
        }
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen).trim();
    }

    private record GroupMeta(long id, String name, String description) {}

    private record TargetStudent(
            long studentId,
            String displayName,
            String sisId,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String portalEmail) {}

    private record StaffMatch(long userId, String displayName, String email, boolean isCounselor) {}

    private record GuardianEmail(long guardianId, String email) {}
}
