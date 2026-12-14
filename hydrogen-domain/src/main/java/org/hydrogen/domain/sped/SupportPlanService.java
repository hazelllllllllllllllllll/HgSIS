package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for Special Education IEP and Section 504 support plans, goals, accommodations (with
 * {@code applies_to_host_schools} host-school visibility toggle), related service minutes
 * ({@code dbo.plan_service_minutes}), team members, and explicit per-plan access grants
 * ({@code dbo.plan_access_grants}).
 *
 * <p>Every database write runs inside {@link ActorContextConnection} so SQL Server audit triggers record the
 * authenticated actor in {@code dbo.record_changes}. Every read enforces {@link SpedAccessService} three-tier
 * IDEA/FERPA boundaries so Tier 1 classroom/host viewers never receive Tier 2 or Tier 3 data.
 */
public class SupportPlanService {

    public static final Set<String> VALID_PLAN_TYPES = Set.of("iep", "plan_504");
    public static final Set<String> VALID_PLAN_STATUSES =
            Set.of("draft", "active", "expired", "exited", "transferred_in");
    public static final Set<String> VALID_ACCOMMODATION_CATEGORIES =
            Set.of("instructional", "testing", "behavioral", "assistive_tech", "environmental");
    public static final Set<String> VALID_FREQUENCY_UNITS = Set.of("week", "month", "grading_period");
    public static final Set<String> VALID_GRANT_LEVELS =
            Set.of("accommodations_only", "full_plan", "clinical_notes");

    /** Max bound IDs per {@code IN (...)}; SQL Server rejects statements over 2,100 parameters. */
    static final int IN_CHUNK_SIZE = 500;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    public record CreateSupportPlanCommand(
            long studentId,
            Long schoolId,
            String planType,
            String status,
            LocalDate effectiveOn,
            LocalDate annualReviewDueOn,
            LocalDate reevalDueOn,
            Long caseManagerUserId,
            String primaryDisabilityCode,
            String lreCode,
            String summaryJson) {}

    public record AddPlanGoalCommand(
            long supportPlanId,
            String domain,
            String goalText,
            String baseline,
            String targetCriteria,
            String progressStatus,
            LocalDate targetDate) {}

    public record AddPlanAccommodationCommand(
            long supportPlanId,
            String category,
            String description,
            boolean appliesToHostSchools,
            int sortOrder) {}

    public record AddPlanServiceLogCommand(
            long supportPlanId,
            String serviceType,
            String providerRole,
            BigDecimal minutesPerPeriod,
            String frequencyUnit,
            String setting) {}

    private final SpedAccessService accessService;

    public SupportPlanService(SpedAccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    /**
     * Lists Special Education support plans visible to {@code actorUserId} at Tier 2 ({@code FULL_PLAN}) or higher,
     * optionally filtered by {@code statusFilter} and {@code planTypeFilter}.
     */
    public List<SupportPlanSummary> listVisiblePlans(
            DataSource ds, long actorUserId, String statusFilter, String planTypeFilter) {
        Objects.requireNonNull(ds, "ds");
        if (!accessService.canViewSpedDesk(ds, actorUserId)) {
            throw new SpedAccessDeniedException("User " + actorUserId + " may not access the Special Ed desk");
        }
        Set<Long> visibleIds = accessService.visibleFullPlanIdsDistrictWide(ds, actorUserId);
        if (visibleIds.isEmpty()) {
            return List.of();
        }

        String cleanStatus = null;
        if (statusFilter != null && !statusFilter.isBlank() && !"all".equalsIgnoreCase(statusFilter.trim())) {
            String candidate = statusFilter.trim().toLowerCase(Locale.ROOT);
            if (VALID_PLAN_STATUSES.contains(candidate)) {
                cleanStatus = candidate;
            }
        }
        String cleanType = null;
        if (planTypeFilter != null && !planTypeFilter.isBlank() && !"all".equalsIgnoreCase(planTypeFilter.trim())) {
            String candidate = planTypeFilter.trim().toLowerCase(Locale.ROOT);
            if (VALID_PLAN_TYPES.contains(candidate)) {
                cleanType = candidate;
            }
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<SupportPlanSummary> merged = new ArrayList<>();
        // Chunked IN lists keep every statement under SQL Server's 2,100-parameter limit; the merged result is
        // re-sorted in Java because ORDER BY only applies within one chunk.
        for (List<Long> chunk : chunks(visibleIds, IN_CHUNK_SIZE)) {
            String placeholders = String.join(", ", chunk.stream().map(id -> "?").toList());
            StringBuilder sql = new StringBuilder("""
                    SELECT sp.id,
                           sp.student_id,
                           st.sis_id,
                           st.first_name,
                           st.last_name,
                           sp.school_id,
                           sc.name AS school_name,
                           sp.plan_type,
                           sp.status,
                           sp.effective_on,
                           sp.annual_review_due_on,
                           sp.reeval_due_on,
                           sp.case_manager_user_id,
                           cm.display_name AS case_manager_name,
                           (SELECT COUNT(*) FROM dbo.plan_accommodations pa
                             WHERE pa.support_plan_id = sp.id AND pa.active = 1) AS active_accommodation_count,
                           (SELECT COUNT(*) FROM dbo.plan_goals pg
                             WHERE pg.support_plan_id = sp.id AND pg.active = 1) AS active_goal_count,
                           (SELECT COUNT(*) FROM dbo.plan_service_minutes psm
                             WHERE psm.support_plan_id = sp.id AND psm.active = 1) AS active_service_count
                    FROM dbo.support_plans sp
                    JOIN dbo.students st ON st.id = sp.student_id
                    JOIN dbo.schools sc ON sc.id = sp.school_id
                    LEFT JOIN dbo.users cm ON cm.id = sp.case_manager_user_id
                    WHERE sp.id IN (""" + placeholders + ")");
            List<Object> params = new ArrayList<>(chunk);
            if (cleanStatus != null) {
                sql.append(" AND sp.status = ?");
                params.add(cleanStatus);
            }
            if (cleanType != null) {
                sql.append(" AND sp.plan_type = ?");
                params.add(cleanType);
            }
            merged.addAll(jdbc.sql(sql.toString())
                    .params(params)
                    .query((rs, n) -> {
                        long cmId = rs.getLong("case_manager_user_id");
                        Long caseManagerId = rs.wasNull() ? null : cmId;
                        return new SupportPlanSummary(
                                rs.getLong("id"),
                                rs.getLong("student_id"),
                                rs.getString("sis_id"),
                                rs.getString("first_name"),
                                rs.getString("last_name"),
                                rs.getLong("school_id"),
                                rs.getString("school_name"),
                                rs.getString("plan_type"),
                                rs.getString("status"),
                                localDate(rs.getDate("effective_on")),
                                localDate(rs.getDate("annual_review_due_on")),
                                localDate(rs.getDate("reeval_due_on")),
                                caseManagerId,
                                rs.getString("case_manager_name"),
                                rs.getInt("active_accommodation_count"),
                                rs.getInt("active_goal_count"),
                                rs.getInt("active_service_count"));
                    })
                    .list());
        }
        merged.sort(Comparator
                .comparingInt((SupportPlanSummary p) -> statusRank(p.status()))
                .thenComparing(p -> p.annualReviewDueOn() == null ? 1 : 0)
                .thenComparing(SupportPlanSummary::annualReviewDueOn, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(SupportPlanSummary::studentLastName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                .thenComparing(SupportPlanSummary::studentFirstName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                .thenComparingLong(SupportPlanSummary::id));
        return List.copyOf(merged);
    }

    private static int statusRank(String status) {
        if ("active".equalsIgnoreCase(status)) {
            return 0;
        }
        return "draft".equalsIgnoreCase(status) ? 1 : 2;
    }

    /** Splits {@code ids} into lists of at most {@code size} entries, preserving iteration order. */
    static List<List<Long>> chunks(Collection<Long> ids, int size) {
        List<Long> all = new ArrayList<>(ids);
        List<List<Long>> out = new ArrayList<>();
        for (int i = 0; i < all.size(); i += size) {
            out.add(all.subList(i, Math.min(all.size(), i + size)));
        }
        return out;
    }

    /**
     * Loads the tiered Special Education workspace for one student.
     *
     * <p>If the actor holds only Tier 1 ({@link SpedAccessTier#ACCOMMODATIONS_ONLY}), ONLY active accommodations
     * of active plans are loaded — and when {@code hostOnlyAccommodations} is {@code true}, strictly rows where
     * {@code applies_to_host_schools = 1}. Disability codes, LRE codes, goals, service minutes, grants, and
     * clinical notes are NEVER queried or returned for Tier 1 viewers.
     */
    public StudentSpedWorkspace loadStudentWorkspace(
            DataSource ds, long actorUserId, long studentId, Long requestedPlanId) {
        Objects.requireNonNull(ds, "ds");
        SpedAccessDecision studentAccess = accessService.evaluateStudentAccess(ds, actorUserId, studentId);
        if (!studentAccess.allowed()) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " does not have Special Ed access for student " + studentId);
        }

        JdbcClient jdbc = JdbcClient.create(ds);

        // Tier 1: strictly accommodations-only path (never queries disability, LRE, goals, services, grants, notes).
        // Accommodations are loaded strictly PER PLAN: each active plan is evaluated on its own and only the plans the
        // actor reaches on THAT plan contribute rows, filtered by THAT plan's host-only decision. A Tier 1 grant or
        // section on one plan (including an exited one) can never unlock another plan's accommodations.
        if (studentAccess.tier() == SpedAccessTier.ACCOMMODATIONS_ONLY) {
            List<PlanAccommodation> accommodations = new ArrayList<>();
            boolean anyHome = false;
            boolean anyHost = false;
            for (SpedAccessService.PlanDecision pd : accessService.evaluateEachPlanForStudent(ds, actorUserId, studentId)) {
                if (!pd.isActive() || pd.decision().tier() != SpedAccessTier.ACCOMMODATIONS_ONLY) {
                    continue;
                }
                boolean hostOnly = pd.decision().hostOnlyAccommodations();
                accommodations.addAll(loadAccommodationsForPlanFiltered(jdbc, pd.planId(), hostOnly));
                if (hostOnly) {
                    anyHost = true;
                } else {
                    anyHome = true;
                }
            }
            accommodations.sort(Comparator
                    .comparingInt((PlanAccommodation a) -> "iep".equalsIgnoreCase(a.planType()) ? 0 : 1)
                    .thenComparingInt(PlanAccommodation::sortOrder)
                    .thenComparingLong(PlanAccommodation::id));
            SpedAccessDecision tier1 = new SpedAccessDecision(
                    SpedAccessTier.ACCOMMODATIONS_ONLY,
                    !anyHome && (anyHost || studentAccess.hostOnlyAccommodations()),
                    false, false, false, false);
            return new StudentSpedWorkspace(
                    tier1,
                    List.of(),
                    null,
                    accommodations,
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    0,
                    List.of());
        }

        // Tier 2 / Tier 3: load ONLY plans this actor is explicitly permitted to view at FULL_PLAN or higher.
        Set<Long> visiblePlanIds = accessService.visibleFullPlanIdsForStudent(ds, actorUserId, studentId);
        List<SupportPlan> visiblePlans = visiblePlanIds.isEmpty()
                ? List.of()
                : loadPlansByIds(jdbc, studentId, visiblePlanIds);

        SupportPlan selectedPlan = null;
        if (requestedPlanId != null) {
            selectedPlan = visiblePlans.stream()
                    .filter(p -> p.id() == requestedPlanId.longValue())
                    .findFirst()
                    .orElseThrow(() -> new SpedAccessDeniedException(
                            "User " + actorUserId + " cannot view support plan " + requestedPlanId));
        } else if (!visiblePlans.isEmpty()) {
            selectedPlan = visiblePlans.getFirst();
        }

        SpedAccessDecision effectiveAccess = selectedPlan != null
                ? accessService.evaluatePlanAccess(ds, actorUserId, studentId, selectedPlan.id())
                : studentAccess;

        // Keep create-plan capability from studentAccess even if viewing a read-only plan.
        SpedAccessDecision mergedAccess = new SpedAccessDecision(
                effectiveAccess.tier(),
                false,
                effectiveAccess.canManageIep() || studentAccess.canManageIep(),
                effectiveAccess.canManage504() || studentAccess.canManage504(),
                effectiveAccess.canManageGrants(),
                effectiveAccess.canCreateClinicalNotes());

        List<PlanAccommodation> accommodations = selectedPlan == null
                ? List.of()
                : loadAccommodationsForPlan(jdbc, selectedPlan.id(), selectedPlan.planType());
        List<PlanGoal> goals = selectedPlan == null ? List.of() : loadGoalsForPlan(jdbc, selectedPlan.id());
        List<PlanServiceLog> serviceLogs =
                selectedPlan == null ? List.of() : loadServiceLogsForPlan(jdbc, selectedPlan.id());
        List<PlanTeamMember> teamMembers =
                selectedPlan == null ? List.of() : loadTeamMembersForPlan(jdbc, selectedPlan.id());
        List<PlanAccessGrant> grants =
                selectedPlan == null ? List.of() : loadAccessGrantsForPlan(jdbc, selectedPlan.id());
        int clinicalNoteCount = (selectedPlan != null && mergedAccess.tier().canViewClinicalNotes())
                ? countClinicalNotes(jdbc, selectedPlan.id(), studentId)
                : 0;
        List<StaffOption> staffOptions = (mergedAccess.canManageIep() || mergedAccess.canManage504() || mergedAccess.canManageGrants())
                ? loadActiveStaff(jdbc)
                : List.of();

        return new StudentSpedWorkspace(
                mergedAccess,
                visiblePlans,
                selectedPlan,
                accommodations,
                goals,
                serviceLogs,
                teamMembers,
                grants,
                clinicalNoteCount,
                staffOptions);
    }

    /** Loads one support plan if the actor holds at least Tier 2 ({@code FULL_PLAN}) access. */
    public SupportPlan getPlan(DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        List<SupportPlan> found = loadPlansByIds(JdbcClient.create(ds), studentId, Set.of(planId));
        if (found.isEmpty()) {
            throw new SpedNotFoundException("Support plan " + planId + " not found for student " + studentId);
        }
        return found.getFirst();
    }

    public List<PlanAccommodation> listAccommodationsForPlan(
            DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        SpedAccessDecision decision =
                accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.ACCOMMODATIONS_ONLY);
        JdbcClient jdbc = JdbcClient.create(ds);
        if (decision.tier() == SpedAccessTier.ACCOMMODATIONS_ONLY) {
            return loadAccommodationsForPlanFiltered(jdbc, planId, decision.hostOnlyAccommodations());
        }
        String planType = jdbc.sql("SELECT plan_type FROM dbo.support_plans WHERE id = ? AND student_id = ?")
                .params(planId, studentId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Support plan not found"));
        return loadAccommodationsForPlan(jdbc, planId, planType);
    }

    public List<PlanGoal> listGoalsForPlan(DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        return loadGoalsForPlan(JdbcClient.create(ds), planId);
    }

    public List<PlanServiceLog> listServiceLogsForPlan(
            DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        return loadServiceLogsForPlan(JdbcClient.create(ds), planId);
    }

    public List<PlanTeamMember> listTeamMembersForPlan(
            DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        return loadTeamMembersForPlan(JdbcClient.create(ds), planId);
    }

    public List<PlanAccessGrant> listAccessGrantsForPlan(
            DataSource ds, long actorUserId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        return loadAccessGrantsForPlan(JdbcClient.create(ds), planId);
    }

    // ---- Audited writes (ActorContextConnection) -----------------------------------------------------

    public long createPlan(DataSource ds, long actorUserId, CreateSupportPlanCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String planType = normalizeEnum(cmd.planType(), VALID_PLAN_TYPES, "plan_type");
        String status = cmd.status() == null || cmd.status().isBlank()
                ? "draft"
                : normalizeEnum(cmd.status(), VALID_PLAN_STATUSES, "status");

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = cmd.schoolId() != null && cmd.schoolId() > 0
                ? cmd.schoolId()
                : resolveStudentHomeSchool(jdbc, cmd.studentId());

        if (!accessService.canCreatePlan(ds, actorUserId, cmd.studentId(), schoolId, planType)) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " may not create a " + planType + " plan for student " + cmd.studentId());
        }

        String summaryJson = validateOptionalJson(cmd.summaryJson());
        String disabilityCode = cleanMax(cmd.primaryDisabilityCode(), 20);
        String lreCode = cleanMax(cmd.lreCode(), 20);
        boolean explicitCaseManager = cmd.caseManagerUserId() != null && cmd.caseManagerUserId() > 0;
        Long caseManagerId = explicitCaseManager ? cmd.caseManagerUserId() : actorUserId;
        if (explicitCaseManager) {
            requireActiveStaffAtSchool(jdbc, caseManagerId, schoolId);
        }

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean priorAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    if ("active".equals(status)) {
                        requireNoOtherActivePlan(conn, cmd.studentId(), planType, null);
                    }
                    long planId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.support_plans (
                                student_id, school_id, plan_type, status, effective_on,
                                annual_review_due_on, reeval_due_on, case_manager_user_id,
                                primary_disability_code, lre_code, summary_json, created_by_user_id
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        ps.setLong(1, cmd.studentId());
                        ps.setLong(2, schoolId);
                        ps.setString(3, planType);
                        ps.setString(4, status);
                        setNullableDate(ps, 5, cmd.effectiveOn());
                        setNullableDate(ps, 6, cmd.annualReviewDueOn());
                        setNullableDate(ps, 7, cmd.reevalDueOn());
                        setNullableLong(ps, 8, caseManagerId);
                        setNullableString(ps, 9, disabilityCode);
                        setNullableString(ps, 10, lreCode);
                        setNullableString(ps, 11, summaryJson);
                        ps.setLong(12, actorUserId);
                        ps.executeUpdate();
                        try (ResultSet keys = ps.getGeneratedKeys()) {
                            if (!keys.next()) {
                                throw new IllegalStateException("Insert into support_plans returned no key");
                            }
                            planId = keys.getLong(1);
                        }
                    }
                    conn.commit();
                    return planId;
                } catch (SQLException | RuntimeException ex) {
                    conn.rollback();
                    throw ex;
                } finally {
                    conn.setAutoCommit(priorAutoCommit);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create support plan", e);
        }
    }

    /**
     * A student holds at most one ACTIVE plan of each type. Checked under {@code UPDLOCK, HOLDLOCK} inside the
     * caller's transaction so two concurrent creates cannot both pass.
     */
    private static void requireNoOtherActivePlan(
            java.sql.Connection conn, long studentId, String planType, Long exceptPlanId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.support_plans WITH (UPDLOCK, HOLDLOCK)
                WHERE student_id = ? AND plan_type = ? AND status = N'active' AND id <> ?
                """)) {
            ps.setLong(1, studentId);
            ps.setString(2, planType);
            ps.setLong(3, exceptPlanId == null ? 0L : exceptPlanId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) > 0) {
                    throw new SpedValidationException(
                            "Student already has an active " + planType + " plan; exit or expire it first");
                }
            }
        }
    }

    /** The case manager must be an active user holding an active role assignment covering {@code schoolId}. */
    private static void requireActiveStaffAtSchool(JdbcClient jdbc, long userId, long schoolId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.users u
                        WHERE u.id = ?
                          AND u.status = N'active'
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.user_role_assignments ura
                              WHERE ura.user_id = u.id
                                AND ura.active = 1
                                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                AND (ura.school_id IS NULL OR ura.school_id = ?)
                          )
                        """)
                .params(userId, schoolId)
                .query(Integer.class)
                .single();
        if (count == null || count == 0) {
            throw new SpedValidationException("Case manager must be an active staff member with a role at this school");
        }
    }

    public void updatePlanStatus(
            DataSource ds, long actorUserId, long studentId, long planId, String newStatus) {
        Objects.requireNonNull(ds, "ds");
        String status = normalizeEnum(newStatus, VALID_PLAN_STATUSES, "status");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, planId);
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                boolean priorAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    if ("active".equals(status)) {
                        requireNoOtherActivePlan(conn, studentId, plan.planType(), plan.id());
                    }
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.support_plans
                            SET status = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND student_id = ?
                            """)) {
                        ps.setString(1, status);
                        ps.setLong(2, plan.id());
                        ps.setLong(3, studentId);
                        ps.executeUpdate();
                    }
                    conn.commit();
                } catch (SQLException | RuntimeException ex) {
                    conn.rollback();
                    throw ex;
                } finally {
                    conn.setAutoCommit(priorAutoCommit);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update support plan status", e);
        }
    }

    public long addGoal(DataSource ds, long actorUserId, long studentId, AddPlanGoalCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, cmd.supportPlanId());
        String domain = requireTrimmed(cmd.domain(), "Goal domain", 80);
        String goalText = requireTrimmed(cmd.goalText(), "Goal text", 2000);
        String baseline = cleanMax(cmd.baseline(), 1000);
        String targetCriteria = cleanMax(cmd.targetCriteria(), 1000);
        String progressStatus = cleanMax(cmd.progressStatus(), 40);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.plan_goals (
                            support_plan_id, domain, goal_text, baseline, target_criteria,
                            progress_status, target_date, active
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, 1)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, plan.id());
                    ps.setString(2, domain);
                    ps.setString(3, goalText);
                    setNullableString(ps, 4, baseline);
                    setNullableString(ps, 5, targetCriteria);
                    setNullableString(ps, 6, progressStatus);
                    setNullableDate(ps, 7, cmd.targetDate());
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into plan_goals returned no key");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add plan goal", e);
        }
    }

    public long addAccommodation(
            DataSource ds, long actorUserId, long studentId, AddPlanAccommodationCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, cmd.supportPlanId());
        String category = normalizeEnum(cmd.category(), VALID_ACCOMMODATION_CATEGORIES, "category");
        String description = requireTrimmed(cmd.description(), "Accommodation description", 1000);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.plan_accommodations (
                            support_plan_id, category, description, applies_to_host_schools, active, sort_order
                        )
                        VALUES (?, ?, ?, ?, 1, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, plan.id());
                    ps.setString(2, category);
                    ps.setString(3, description);
                    ps.setBoolean(4, cmd.appliesToHostSchools());
                    ps.setInt(5, cmd.sortOrder());
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into plan_accommodations returned no key");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add plan accommodation", e);
        }
    }

    public void setAccommodationHostVisibility(
            DataSource ds,
            long actorUserId,
            long studentId,
            long supportPlanId,
            long accommodationId,
            boolean appliesToHostSchools) {
        Objects.requireNonNull(ds, "ds");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, supportPlanId);
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.plan_accommodations
                        SET applies_to_host_schools = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND support_plan_id = ?
                        """)) {
                    ps.setBoolean(1, appliesToHostSchools);
                    ps.setLong(2, accommodationId);
                    ps.setLong(3, plan.id());
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedNotFoundException("Accommodation " + accommodationId + " not found on plan " + plan.id());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update accommodation host visibility", e);
        }
    }

    public long addServiceLog(
            DataSource ds, long actorUserId, long studentId, AddPlanServiceLogCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SupportPlan plan = requireManageablePlan(ds, actorUserId, studentId, cmd.supportPlanId());
        String serviceType = requireTrimmed(cmd.serviceType(), "Service type", 100);
        String providerRole = cleanMax(cmd.providerRole(), 100);
        if (cmd.minutesPerPeriod() == null || cmd.minutesPerPeriod().compareTo(BigDecimal.ZERO) < 0) {
            throw new SpedValidationException("Service minutes must be zero or positive");
        }
        String frequencyUnit = normalizeEnum(cmd.frequencyUnit(), VALID_FREQUENCY_UNITS, "frequency_unit");
        String setting = cleanMax(cmd.setting(), 100);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.plan_service_minutes (
                            support_plan_id, service_type, provider_role, minutes_per_period,
                            frequency_unit, setting, active
                        )
                        VALUES (?, ?, ?, ?, ?, ?, 1)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, plan.id());
                    ps.setString(2, serviceType);
                    setNullableString(ps, 3, providerRole);
                    ps.setBigDecimal(4, cmd.minutesPerPeriod());
                    ps.setString(5, frequencyUnit);
                    setNullableString(ps, 6, setting);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into plan_service_minutes returned no key");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add plan service minutes", e);
        }
    }

    /**
     * Grants explicit per-plan access to {@code targetUserId} on {@code supportPlanId}. If an active grant already
     * exists for the same user and plan, the prior grant is revoked ({@code revoked_at = SYSUTCDATETIME()}) inside
     * the same transaction before inserting the new grant so full audit history is preserved.
     *
     * <p>Granting {@code clinical_notes} requires the actor to hold Tier 3 ({@link SpedAccessTier#CLINICAL_NOTES})
     * on this plan, preventing privilege escalation.
     */
    public long grantAccess(
            DataSource ds,
            long actorUserId,
            long studentId,
            long supportPlanId,
            long targetUserId,
            String grantLevel) {
        Objects.requireNonNull(ds, "ds");
        String cleanLevel = normalizeEnum(grantLevel, VALID_GRANT_LEVELS, "grant_level");
        SpedAccessDecision decision = requireGrantManager(ds, actorUserId, studentId, supportPlanId);
        if ("clinical_notes".equals(cleanLevel) && !decision.tier().canViewClinicalNotes()) {
            throw new SpedAccessDeniedException(
                    "Only a Tier 3 authorized user may grant clinical_notes access on plan " + supportPlanId);
        }
        if (targetUserId <= 0) {
            throw new SpedValidationException("Target user is required");
        }
        Integer userExists = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(targetUserId)
                .query(Integer.class)
                .single();
        if (userExists == null || userExists == 0) {
            throw new SpedValidationException("Target user is not an active staff account");
        }

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean priorAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    try (PreparedStatement revoke = conn.prepareStatement("""
                            UPDATE dbo.plan_access_grants
                            SET revoked_at = SYSUTCDATETIME()
                            WHERE support_plan_id = ? AND user_id = ? AND revoked_at IS NULL
                            """)) {
                        revoke.setLong(1, supportPlanId);
                        revoke.setLong(2, targetUserId);
                        revoke.executeUpdate();
                    }
                    long grantId;
                    try (PreparedStatement insert = conn.prepareStatement("""
                            INSERT INTO dbo.plan_access_grants
                                (support_plan_id, user_id, grant_level, granted_by_user_id)
                            VALUES (?, ?, ?, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        insert.setLong(1, supportPlanId);
                        insert.setLong(2, targetUserId);
                        insert.setString(3, cleanLevel);
                        insert.setLong(4, actorUserId);
                        insert.executeUpdate();
                        try (ResultSet keys = insert.getGeneratedKeys()) {
                            if (!keys.next()) {
                                throw new IllegalStateException("Insert into plan_access_grants returned no key");
                            }
                            grantId = keys.getLong(1);
                        }
                    }
                    conn.commit();
                    return grantId;
                } catch (SQLException | RuntimeException ex) {
                    conn.rollback();
                    throw ex;
                } finally {
                    conn.setAutoCommit(priorAutoCommit);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to grant plan access", e);
        }
    }

    /**
     * Revokes an explicit {@code plan_access_grants} row by setting {@code revoked_at = SYSUTCDATETIME()}
     * (never deleting the row so full audit history survives).
     */
    public void revokeAccessGrant(
            DataSource ds, long actorUserId, long studentId, long supportPlanId, long grantId) {
        Objects.requireNonNull(ds, "ds");
        requireGrantManager(ds, actorUserId, studentId, supportPlanId);
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.plan_access_grants
                        SET revoked_at = SYSUTCDATETIME()
                        WHERE id = ? AND support_plan_id = ? AND revoked_at IS NULL
                        """)) {
                    ps.setLong(1, grantId);
                    ps.setLong(2, supportPlanId);
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedNotFoundException("Active access grant " + grantId + " not found on plan " + supportPlanId);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to revoke plan access grant", e);
        }
    }

    // ---- Internal queries & validation ---------------------------------------------------------------

    /**
     * Grant add/revoke requires Tier 2+ on the plan AND management rights for that plan's TYPE
     * ({@code decision.canManagePlanType(planType)}), so a {@code manage_504} role (school_admin) can never grant or
     * revoke access on an IEP.
     */
    private SpedAccessDecision requireGrantManager(
            DataSource ds, long actorUserId, long studentId, long supportPlanId) {
        SpedAccessDecision decision = accessService.requirePlanTier(
                ds, actorUserId, studentId, supportPlanId, SpedAccessTier.FULL_PLAN);
        String planType = JdbcClient.create(ds)
                .sql("SELECT plan_type FROM dbo.support_plans WHERE id = ? AND student_id = ?")
                .params(supportPlanId, studentId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Support plan " + supportPlanId + " not found"));
        if (!decision.canManageGrants() || !decision.canManagePlanType(planType)) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " may not manage access grants on " + planType + " plan " + supportPlanId);
        }
        return decision;
    }

    private SupportPlan requireManageablePlan(DataSource ds, long actorUserId, long studentId, long planId) {
        SpedAccessDecision decision =
                accessService.requirePlanTier(ds, actorUserId, studentId, planId, SpedAccessTier.FULL_PLAN);
        List<SupportPlan> found = loadPlansByIds(JdbcClient.create(ds), studentId, Set.of(planId));
        if (found.isEmpty()) {
            throw new SpedNotFoundException("Support plan " + planId + " not found for student " + studentId);
        }
        SupportPlan plan = found.getFirst();
        if (!decision.canManagePlanType(plan.planType())) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " lacks management permission for " + plan.planType() + " plan " + planId);
        }
        return plan;
    }

    private long resolveStudentHomeSchool(JdbcClient jdbc, long studentId) {
        Optional<Long> openPrimary = jdbc.sql("""
                        SELECT TOP 1 e.school_id
                        FROM dbo.enrollments e
                        WHERE e.student_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                        ORDER BY e.start_date DESC, e.id DESC
                        """)
                .param(studentId)
                .query(Long.class)
                .optional();
        if (openPrimary.isPresent()) {
            return openPrimary.get();
        }
        return jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
    }

    private List<PlanAccommodation> loadAccommodationsForPlanFiltered(
            JdbcClient jdbc, long planId, boolean hostOnly) {
        String hostClause = hostOnly ? " AND pa.applies_to_host_schools = 1" : "";
        return jdbc.sql("""
                        SELECT pa.id,
                               pa.support_plan_id,
                               sp.plan_type,
                               pa.category,
                               pa.description,
                               pa.applies_to_host_schools,
                               pa.active,
                               pa.sort_order
                        FROM dbo.plan_accommodations pa
                        JOIN dbo.support_plans sp ON sp.id = pa.support_plan_id
                        WHERE pa.support_plan_id = ?
                          AND sp.status = N'active'
                          AND pa.active = 1
                        """ + hostClause + """
                        ORDER BY pa.sort_order ASC, pa.id ASC
                        """)
                .param(planId)
                .query((rs, n) -> new PlanAccommodation(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        rs.getString("plan_type"),
                        rs.getString("category"),
                        rs.getString("description"),
                        rs.getBoolean("applies_to_host_schools"),
                        rs.getBoolean("active"),
                        rs.getInt("sort_order")))
                .list();
    }

    private List<SupportPlan> loadPlansByIds(JdbcClient jdbc, long studentId, Set<Long> planIds) {
        List<SupportPlan> merged = new ArrayList<>();
        for (List<Long> chunk : chunks(planIds, IN_CHUNK_SIZE)) {
            merged.addAll(loadPlanChunk(jdbc, studentId, chunk));
        }
        merged.sort(Comparator
                .comparingInt((SupportPlan p) -> statusRank(p.status()))
                .thenComparing(SupportPlan::id, Comparator.reverseOrder()));
        return merged;
    }

    private List<SupportPlan> loadPlanChunk(JdbcClient jdbc, long studentId, List<Long> planIds) {
        String placeholders = String.join(", ", planIds.stream().map(id -> "?").toList());
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        params.addAll(planIds);
        return jdbc.sql("""
                        SELECT sp.id,
                               sp.student_id,
                               st.sis_id,
                               st.first_name,
                               st.last_name,
                               sp.school_id,
                               sc.name AS school_name,
                               sp.plan_type,
                               sp.status,
                               sp.effective_on,
                               sp.annual_review_due_on,
                               sp.reeval_due_on,
                               sp.case_manager_user_id,
                               cm.display_name AS case_manager_name,
                               sp.primary_disability_code,
                               sp.lre_code,
                               sp.summary_json,
                               sp.created_by_user_id,
                               sp.created_at,
                               sp.updated_at
                        FROM dbo.support_plans sp
                        JOIN dbo.students st ON st.id = sp.student_id
                        JOIN dbo.schools sc ON sc.id = sp.school_id
                        LEFT JOIN dbo.users cm ON cm.id = sp.case_manager_user_id
                        WHERE sp.student_id = ?
                          AND sp.id IN (""" + placeholders + """
                        )
                        ORDER BY CASE sp.status WHEN N'active' THEN 0 WHEN N'draft' THEN 1 ELSE 2 END,
                                 sp.id DESC
                        """)
                .params(params)
                .query((rs, n) -> {
                    long cmId = rs.getLong("case_manager_user_id");
                    Long caseManagerId = rs.wasNull() ? null : cmId;
                    long createdById = rs.getLong("created_by_user_id");
                    Long createdBy = rs.wasNull() ? null : createdById;
                    return new SupportPlan(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getString("plan_type"),
                            rs.getString("status"),
                            localDate(rs.getDate("effective_on")),
                            localDate(rs.getDate("annual_review_due_on")),
                            localDate(rs.getDate("reeval_due_on")),
                            caseManagerId,
                            rs.getString("case_manager_name"),
                            rs.getString("primary_disability_code"),
                            rs.getString("lre_code"),
                            rs.getString("summary_json"),
                            createdBy,
                            instant(rs.getTimestamp("created_at")),
                            instant(rs.getTimestamp("updated_at")));
                })
                .list();
    }

    private List<PlanAccommodation> loadAccommodationsForPlan(JdbcClient jdbc, long planId, String planType) {
        return jdbc.sql("""
                        SELECT id, support_plan_id, category, description, applies_to_host_schools, active, sort_order
                        FROM dbo.plan_accommodations
                        WHERE support_plan_id = ?
                        ORDER BY active DESC, sort_order ASC, id ASC
                        """)
                .param(planId)
                .query((rs, n) -> new PlanAccommodation(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        planType,
                        rs.getString("category"),
                        rs.getString("description"),
                        rs.getBoolean("applies_to_host_schools"),
                        rs.getBoolean("active"),
                        rs.getInt("sort_order")))
                .list();
    }

    private List<PlanGoal> loadGoalsForPlan(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT id, support_plan_id, domain, goal_text, baseline, target_criteria,
                               progress_status, target_date, active
                        FROM dbo.plan_goals
                        WHERE support_plan_id = ?
                        ORDER BY active DESC, id ASC
                        """)
                .param(planId)
                .query((rs, n) -> new PlanGoal(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        rs.getString("domain"),
                        rs.getString("goal_text"),
                        rs.getString("baseline"),
                        rs.getString("target_criteria"),
                        rs.getString("progress_status"),
                        localDate(rs.getDate("target_date")),
                        rs.getBoolean("active")))
                .list();
    }

    private List<PlanServiceLog> loadServiceLogsForPlan(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT id, support_plan_id, service_type, provider_role, minutes_per_period,
                               frequency_unit, setting, active
                        FROM dbo.plan_service_minutes
                        WHERE support_plan_id = ?
                        ORDER BY active DESC, id ASC
                        """)
                .param(planId)
                .query((rs, n) -> new PlanServiceLog(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        rs.getString("service_type"),
                        rs.getString("provider_role"),
                        rs.getBigDecimal("minutes_per_period"),
                        rs.getString("frequency_unit"),
                        rs.getString("setting"),
                        rs.getBoolean("active")))
                .list();
    }

    private List<PlanTeamMember> loadTeamMembersForPlan(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT tm.id,
                               tm.support_plan_id,
                               tm.user_id,
                               COALESCE(u.display_name, tm.external_name) AS member_name,
                               tm.role_label,
                               tm.attended_on
                        FROM dbo.plan_team_members tm
                        LEFT JOIN dbo.users u ON u.id = tm.user_id
                        WHERE tm.support_plan_id = ?
                        ORDER BY tm.id ASC
                        """)
                .param(planId)
                .query((rs, n) -> {
                    long uid = rs.getLong("user_id");
                    Long userId = rs.wasNull() ? null : uid;
                    return new PlanTeamMember(
                            rs.getLong("id"),
                            rs.getLong("support_plan_id"),
                            userId,
                            rs.getString("member_name"),
                            rs.getString("role_label"),
                            localDate(rs.getDate("attended_on")));
                })
                .list();
    }

    private List<PlanAccessGrant> loadAccessGrantsForPlan(JdbcClient jdbc, long planId) {
        return jdbc.sql("""
                        SELECT pag.id,
                               pag.support_plan_id,
                               pag.user_id,
                               u.display_name AS user_display_name,
                               u.email AS user_email,
                               pag.grant_level,
                               pag.granted_by_user_id,
                               gb.display_name AS granted_by_name,
                               pag.granted_at,
                               pag.revoked_at
                        FROM dbo.plan_access_grants pag
                        JOIN dbo.users u ON u.id = pag.user_id
                        LEFT JOIN dbo.users gb ON gb.id = pag.granted_by_user_id
                        WHERE pag.support_plan_id = ?
                        ORDER BY CASE WHEN pag.revoked_at IS NULL THEN 0 ELSE 1 END,
                                 pag.granted_at DESC,
                                 pag.id DESC
                        """)
                .param(planId)
                .query((rs, n) -> {
                    long gbId = rs.getLong("granted_by_user_id");
                    Long grantedBy = rs.wasNull() ? null : gbId;
                    return new PlanAccessGrant(
                            rs.getLong("id"),
                            rs.getLong("support_plan_id"),
                            rs.getLong("user_id"),
                            rs.getString("user_display_name"),
                            rs.getString("user_email"),
                            rs.getString("grant_level"),
                            grantedBy,
                            rs.getString("granted_by_name"),
                            instant(rs.getTimestamp("granted_at")),
                            instant(rs.getTimestamp("revoked_at")));
                })
                .list();
    }

    private int countClinicalNotes(JdbcClient jdbc, long planId, long studentId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.plan_clinical_notes
                        WHERE support_plan_id = ? AND student_id = ?
                        """)
                .params(planId, studentId)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    private List<StaffOption> loadActiveStaff(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT id, display_name, email
                        FROM dbo.users
                        WHERE status = N'active'
                        ORDER BY display_name ASC, id ASC
                        """)
                .query((rs, n) -> new StaffOption(
                        rs.getLong("id"),
                        rs.getString("display_name"),
                        rs.getString("email")))
                .list();
    }

    private static String normalizeEnum(String raw, Set<String> allowed, String field) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw new SpedValidationException("Invalid " + field + ": " + raw);
        }
        return normalized;
    }

    private static String requireTrimmed(String raw, String field, int maxLength) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLength) {
            throw new SpedValidationException(field + " must be at most " + maxLength + " characters");
        }
        return trimmed;
    }

    private static String cleanMax(String raw, int maxLength) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > maxLength) {
            throw new SpedValidationException("Field exceeds maximum length of " + maxLength);
        }
        return trimmed;
    }

    private static String validateOptionalJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            JSON.readTree(trimmed);
            return trimmed;
        } catch (RuntimeException e) {
            throw new SpedValidationException("summary_json must be valid JSON");
        }
    }

    private static LocalDate localDate(Date date) {
        return date == null ? null : date.toLocalDate();
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.DATE);
        } else {
            ps.setDate(idx, Date.valueOf(value));
        }
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, value);
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }
}
