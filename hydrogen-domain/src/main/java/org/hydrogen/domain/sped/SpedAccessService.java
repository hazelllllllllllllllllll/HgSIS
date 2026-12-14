package org.hydrogen.domain.sped;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Three-tier IDEA/FERPA authorization engine for Special Education (IEP and Section 504) records,
 * matching {@code V004} permissions and {@code V013} reporting-view boundaries.
 *
 * <ul>
 *   <li><strong>Tier 1 ({@link SpedAccessTier#ACCOMMODATIONS_ONLY}):</strong> Teachers and staff with
 *       {@code sped.view_accommodations} on an active section roster see ONLY active classroom accommodations
 *       of active plans. For visiting/hosted sections ({@code s.host_school_id IS NOT NULL} or center-owned
 *       sections where {@code s.school_id <> sp.school_id}), ONLY rows where
 *       {@code applies_to_host_schools = 1} are visible. Roles lacking {@code sped.view_accommodations}
 *       (such as {@code attendance_clerk} and {@code registrar}) receive {@link SpedAccessDecision#DENIED}.</li>
 *   <li><strong>Tier 2 ({@link SpedAccessTier#FULL_PLAN}):</strong> Active assigned case manager on THIS
 *       specific non-exited {@code support_plan_id} (never a former case manager of an exited plan), explicit
 *       unrevoked {@code plan_access_grants} on THIS specific {@code support_plan_id}, or an active role
 *       holding {@code sped.view_plans} / {@code sped.restricted} scoped to the plan's school or district.</li>
 *   <li><strong>Tier 3 ({@link SpedAccessTier#CLINICAL_NOTES}):</strong> Strictly {@code sped.restricted}
 *       (scoped to primary enrollment or active case manager on THIS non-exited plan) OR an explicit active
 *       {@code plan_access_grants(grant_level = 'clinical_notes')} on THIS specific {@code support_plan_id}.
 *       NEVER accessible to host-school staff or regular classroom teachers.</li>
 * </ul>
 */
public class SpedAccessService {

    public static final String PERM_DESK = "sped.desk";
    public static final String PERM_VIEW_ACCOMMODATIONS = "sped.view_accommodations";
    public static final String PERM_VIEW_PLANS = "sped.view_plans";
    public static final String PERM_MANAGE_IEP = "sped.manage_iep";
    public static final String PERM_MANAGE_504 = "sped.manage_504";
    public static final String PERM_RESTRICTED = "sped.restricted";

    private static final Set<String> SPED_PERMISSIONS = Set.of(
            PERM_DESK,
            PERM_VIEW_ACCOMMODATIONS,
            PERM_VIEW_PLANS,
            PERM_MANAGE_IEP,
            PERM_MANAGE_504,
            PERM_RESTRICTED);

    record RoleAssignment(Long schoolId, String reach, Set<String> permissions) {
        boolean hasAny(String... keys) {
            for (String key : keys) {
                if (permissions.contains(key)) {
                    return true;
                }
            }
            return false;
        }

        boolean coversSchool(long schoolId) {
            return this.schoolId == null || this.schoolId.longValue() == schoolId;
        }

        boolean isEnrollmentReach() {
            return "open_enrollments".equals(reach) || "all_enrollments".equals(reach);
        }

        boolean isCaseloadReach() {
            return "iep_caseload".equals(reach) || "caseload".equals(reach);
        }
    }

    record PlanMeta(
            long id,
            long studentId,
            long schoolId,
            String planType,
            String status,
            Long caseManagerUserId) {
        boolean isActive() {
            return "active".equalsIgnoreCase(status);
        }

        boolean isExited() {
            return "exited".equalsIgnoreCase(status);
        }
    }

    private record ActiveSectionMatch(long sectionId, long sectionSchoolId, Long hostSchoolId) {
        boolean isHomeSectionFor(long planSchoolId) {
            return hostSchoolId == null && sectionSchoolId == planSchoolId;
        }
    }

    /**
     * Whether {@code userId} may open the Special Education caseload index ({@code GET /sped}).
     * Roles lacking SpEd desk/plan permissions (e.g. {@code attendance_clerk}, {@code registrar}) get false.
     */
    public boolean canViewSpedDesk(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            return false;
        }
        List<RoleAssignment> roles = loadSpedRoleAssignments(jdbc, userId);
        for (RoleAssignment role : roles) {
            if (role.hasAny(PERM_DESK, PERM_VIEW_PLANS, PERM_RESTRICTED, PERM_MANAGE_IEP, PERM_MANAGE_504)) {
                return true;
            }
        }
        Integer grantCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.plan_access_grants pag
                        WHERE pag.user_id = ?
                          AND pag.revoked_at IS NULL
                          AND pag.grant_level IN (N'full_plan', N'clinical_notes')
                        """)
                .param(userId)
                .query(Integer.class)
                .single();
        return grantCount != null && grantCount > 0;
    }

    /**
     * Evaluates the exact IDEA/FERPA access tier for {@code userId} on a specific support plan {@code planId}
     * belonging to {@code studentId}.
     */
    public SpedAccessDecision evaluatePlanAccess(DataSource ds, long userId, long studentId, long planId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || studentId <= 0 || planId <= 0) {
            return SpedAccessDecision.DENIED;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            return SpedAccessDecision.DENIED;
        }
        Optional<PlanMeta> planOpt = loadPlanMeta(jdbc, studentId, planId);
        if (planOpt.isEmpty()) {
            return SpedAccessDecision.DENIED;
        }
        List<RoleAssignment> roles = loadSpedRoleAssignments(jdbc, userId);
        return evaluatePlanAccessInternal(jdbc, userId, planOpt.get(), roles, null, false);
    }

    /**
     * Evaluates the highest IDEA/FERPA access tier for {@code userId} on {@code studentId}'s Special Ed workspace
     * ({@code GET /students/{studentId}/sped}).
     */
    public SpedAccessDecision evaluateStudentAccess(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || studentId <= 0) {
            return SpedAccessDecision.DENIED;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            return SpedAccessDecision.DENIED;
        }
        List<RoleAssignment> roles = loadSpedRoleAssignments(jdbc, userId);
        List<PlanMeta> plans = loadStudentPlans(jdbc, studentId);

        if (!plans.isEmpty()) {
            SpedAccessDecision best = SpedAccessDecision.DENIED;
            boolean sawHomeAccommodations = false;
            boolean sawHostAccommodations = false;
            boolean canManageIep = false;
            boolean canManage504 = false;
            boolean canManageGrants = false;
            boolean canCreateClinical = false;

            EvalCache cache = cacheFor(jdbc, userId, plans);
            for (PlanMeta plan : plans) {
                SpedAccessDecision d = evaluatePlanAccessInternal(jdbc, userId, plan, roles, cache, false);
                if (d.tier().atLeast(best.tier())) {
                    best = d;
                }
                if (d.tier() == SpedAccessTier.ACCOMMODATIONS_ONLY) {
                    if (d.hostOnlyAccommodations()) {
                        sawHostAccommodations = true;
                    } else {
                        sawHomeAccommodations = true;
                    }
                }
                canManageIep |= d.canManageIep();
                canManage504 |= d.canManage504();
                canManageGrants |= d.canManageGrants();
                canCreateClinical |= d.canCreateClinicalNotes();
            }

            if (best.tier() == SpedAccessTier.NONE) {
                // Also check if user has home-school management permission to start a new plan even when
                // existing plans are exited (e.g. sped_director or school_admin), NEVER a caseload-only
                // former case manager of an exited plan!
                return evaluateNewPlanOnlyAccess(jdbc, studentId, roles, false);
            }

            if (best.tier() == SpedAccessTier.ACCOMMODATIONS_ONLY) {
                boolean hostOnly = sawHostAccommodations && !sawHomeAccommodations;
                return new SpedAccessDecision(
                        SpedAccessTier.ACCOMMODATIONS_ONLY, hostOnly, false, false, false, false);
            }

            return new SpedAccessDecision(
                    best.tier(),
                    false,
                    canManageIep || canCreatePlanForStudent(jdbc, studentId, roles, "iep", false),
                    canManage504 || canCreatePlanForStudent(jdbc, studentId, roles, "plan_504", false),
                    canManageGrants,
                    canCreateClinical);
        }

        // Student has NO plans yet: check enrollment-scoped SpEd permissions or active teacher roster.
        SpedAccessDecision creationDecision = evaluateNewPlanOnlyAccess(jdbc, studentId, roles, true);
        if (creationDecision.allowed()) {
            return creationDecision;
        }

        // Active classroom/host teacher with sped.view_accommodations on an active section of this student
        // may still open the read-only accommodations strip (showing "no active accommodations").
        Optional<Long> homeSchoolId = findStudentHomeSchool(jdbc, studentId);
        if (homeSchoolId.isPresent()) {
            SectionAccommodationAccess secAccess =
                    evaluateSectionAccommodationAccess(jdbc, userId, studentId, homeSchoolId.get(), roles);
            if (secAccess.allowed()) {
                return new SpedAccessDecision(
                        SpedAccessTier.ACCOMMODATIONS_ONLY, secAccess.hostOnly(), false, false, false, false);
            }
        }
        return SpedAccessDecision.DENIED;
    }

    /**
     * Whether {@code userId} may create a new {@code planType} ({@code "iep"} or {@code "plan_504"}) for
     * {@code studentId} at {@code schoolId}.
     */
    public boolean canCreatePlan(DataSource ds, long userId, long studentId, long schoolId, String planType) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || studentId <= 0 || schoolId <= 0) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            return false;
        }
        List<RoleAssignment> roles = loadSpedRoleAssignments(jdbc, userId);
        String requiredPerm = "iep".equalsIgnoreCase(planType) ? PERM_MANAGE_IEP : PERM_MANAGE_504;
        for (RoleAssignment role : roles) {
            if (!role.hasAny(requiredPerm) && !("plan_504".equalsIgnoreCase(planType) && role.hasAny(PERM_MANAGE_IEP))) {
                continue;
            }
            if (!role.coversSchool(schoolId)) {
                continue;
            }
            if (role.isEnrollmentReach() && reachesStudentByEnrollment(jdbc, studentId, role)) {
                return true;
            }
            if (role.isCaseloadReach() && hasOpenPrimaryEnrollmentAt(jdbc, studentId, schoolId)) {
                return true;
            }
        }
        return false;
    }

    /** One plan of a student together with the decision the actor holds on THAT plan alone. */
    public record PlanDecision(long planId, String planType, String status, SpedAccessDecision decision) {
        public boolean isActive() {
            return "active".equalsIgnoreCase(status);
        }
    }

    /**
     * Evaluates {@code userId} against EACH of {@code studentId}'s plans individually (never folded together), so a
     * Tier 1 grant or host/home section on one plan can never unlock any other plan's accommodations.
     */
    public List<PlanDecision> evaluateEachPlanForStudent(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || studentId <= 0) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            return List.of();
        }
        List<RoleAssignment> roles = loadSpedRoleAssignments(jdbc, userId);
        List<PlanDecision> out = new ArrayList<>();
        List<PlanMeta> plans = loadStudentPlans(jdbc, studentId);
        EvalCache cache = cacheFor(jdbc, userId, plans);
        for (PlanMeta plan : plans) {
            out.add(new PlanDecision(
                    plan.id(), plan.planType(), plan.status(),
                    evaluatePlanAccessInternal(jdbc, userId, plan, roles, cache, false)));
        }
        return List.copyOf(out);
    }

    /** Returns the subset of {@code studentId}'s plan IDs where {@code userId} holds at least Tier 2 ({@code FULL_PLAN}). */
    public Set<Long> visibleFullPlanIdsForStudent(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            return Set.of();
        }
        List<RoleAssignment> roles = loadSpedRoleAssignments(jdbc, userId);
        List<PlanMeta> plans = loadStudentPlans(jdbc, studentId);
        Set<Long> allowed = new LinkedHashSet<>();
        EvalCache cache = cacheFor(jdbc, userId, plans);
        for (PlanMeta plan : plans) {
            SpedAccessDecision decision = evaluatePlanAccessInternal(jdbc, userId, plan, roles, cache, true);
            if (decision.tier().canViewFullPlan()) {
                allowed.add(plan.id());
            }
        }
        return allowed;
    }

    /** Returns all plan IDs across the district where {@code userId} holds at least Tier 2 ({@code FULL_PLAN}). */
    public Set<Long> visibleFullPlanIdsDistrictWide(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            return Set.of();
        }
        List<RoleAssignment> roles = loadSpedRoleAssignments(jdbc, userId);
        List<PlanMeta> allPlans = jdbc.sql("""
                        SELECT id, student_id, school_id, plan_type, status, case_manager_user_id
                        FROM dbo.support_plans
                        ORDER BY id
                        """)
                .query((rs, n) -> {
                    long cmRaw = rs.getLong("case_manager_user_id");
                    Long cm = rs.wasNull() ? null : cmRaw;
                    return new PlanMeta(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getLong("school_id"),
                            rs.getString("plan_type"),
                            rs.getString("status"),
                            cm);
                })
                .list();
        // One preload of the actor's active grants and per-role enrollment reach sets replaces per-plan queries.
        EvalCache cache = EvalCache.bulk(loadActiveGrantLevels(jdbc, userId));
        Set<Long> allowed = new LinkedHashSet<>();
        for (PlanMeta plan : allPlans) {
            if (evaluatePlanAccessInternal(jdbc, userId, plan, roles, cache, true).tier().canViewFullPlan()) {
                allowed.add(plan.id());
            }
        }
        return allowed;
    }

    /** Requires at least {@code requiredTier} on {@code planId}; throws {@link SpedAccessDeniedException} otherwise. */
    public SpedAccessDecision requirePlanTier(
            DataSource ds, long userId, long studentId, long planId, SpedAccessTier requiredTier) {
        SpedAccessDecision decision = evaluatePlanAccess(ds, userId, studentId, planId);
        if (!decision.tier().atLeast(requiredTier)) {
            throw new SpedAccessDeniedException(
                    "User " + userId + " lacks " + requiredTier + " access to support plan " + planId);
        }
        return decision;
    }

    // ---- Internal evaluation -------------------------------------------------------------------------

    /**
     * Per-call memo used by the district-wide plan listing so a user with thousands of visible plans costs a
     * handful of queries instead of several per plan.
     */
    private static final class EvalCache {
        private final Map<Long, String> grantLevelsByPlan;
        private final Map<String, Set<Long>> reachedStudentsByRole = new HashMap<>();

        private EvalCache(Map<Long, String> grantLevelsByPlan) {
            this.grantLevelsByPlan = grantLevelsByPlan;
        }

        static EvalCache bulk(Map<Long, String> grantLevelsByPlan) {
            return new EvalCache(grantLevelsByPlan);
        }
    }

    /** Students with many plans share one preload of grants and enrollment reach instead of per-plan queries. */
    private EvalCache cacheFor(JdbcClient jdbc, long userId, List<PlanMeta> plans) {
        return plans.size() > BULK_PLAN_THRESHOLD ? EvalCache.bulk(loadActiveGrantLevels(jdbc, userId)) : null;
    }

    private static final int BULK_PLAN_THRESHOLD = 20;

    private SpedAccessDecision evaluatePlanAccessInternal(
            JdbcClient jdbc,
            long userId,
            PlanMeta plan,
            List<RoleAssignment> roles,
            EvalCache cache,
            boolean fullPlanOnly) {
        Optional<String> explicitGrant = cache != null
                ? Optional.ofNullable(cache.grantLevelsByPlan.get(plan.id()))
                : findActiveGrantLevel(jdbc, plan.id(), userId);

        boolean tier3 = false;
        boolean tier2 = false;
        boolean canManageIep = false;
        boolean canManage504 = false;

        // 1. Explicit active plan_access_grants on THIS specific support_plan_id.
        if (explicitGrant.isPresent()) {
            String level = explicitGrant.get();
            if ("clinical_notes".equals(level)) {
                tier3 = true;
                tier2 = true;
            } else if ("full_plan".equals(level)) {
                tier2 = true;
            }
        }

        // 2. Active role assignments for Tier 3 and Tier 2.
        for (RoleAssignment role : roles) {
            boolean reachesThisPlan = roleReachesPlanForFullOrRestricted(jdbc, userId, plan, role, cache);
            if (!reachesThisPlan) {
                continue;
            }
            if (role.hasAny(PERM_RESTRICTED)) {
                tier3 = true;
                tier2 = true;
            }
            if (role.hasAny(PERM_VIEW_PLANS)) {
                tier2 = true;
            }
            if (role.hasAny(PERM_MANAGE_IEP)) {
                tier2 = true;
                canManageIep = true;
            }
            if (role.hasAny(PERM_MANAGE_504)) {
                if ("plan_504".equalsIgnoreCase(plan.planType()) || role.hasAny(PERM_VIEW_PLANS, PERM_MANAGE_IEP)) {
                    tier2 = true;
                }
                canManage504 = true;
            }
        }

        // Grant rights follow the plan TYPE: manage_504 (e.g. school_admin) can never grant on an IEP, and a role
        // holding only sped.restricted (no manage permission) can never grant at all.
        boolean canManageGrants = "iep".equalsIgnoreCase(plan.planType())
                ? canManageIep
                : "plan_504".equalsIgnoreCase(plan.planType()) && (canManage504 || canManageIep);

        if (tier3) {
            return new SpedAccessDecision(
                    SpedAccessTier.CLINICAL_NOTES,
                    false,
                    canManageIep,
                    canManage504,
                    canManageGrants,
                    true);
        }

        if (tier2) {
            return new SpedAccessDecision(
                    SpedAccessTier.FULL_PLAN,
                    false,
                    canManageIep,
                    canManage504,
                    canManageGrants,
                    false);
        }

        if (fullPlanOnly) {
            return SpedAccessDecision.DENIED;
        }

        // 3. Tier 1 (accommodations_only).
        if (explicitGrant.isPresent() && "accommodations_only".equals(explicitGrant.get())) {
            return new SpedAccessDecision(
                    SpedAccessTier.ACCOMMODATIONS_ONLY, false, false, false, false, false);
        }

        if (!plan.isActive()) {
            // Tier 1 classroom/host accommodations only apply to ACTIVE plans.
            return SpedAccessDecision.DENIED;
        }

        // Home-school enrollment-scoped role holding sped.view_accommodations (without sped.view_plans).
        for (RoleAssignment role : roles) {
            if (!role.hasAny(PERM_VIEW_ACCOMMODATIONS, PERM_VIEW_PLANS, PERM_RESTRICTED)) {
                continue;
            }
            if (role.isEnrollmentReach() && role.coversSchool(plan.schoolId())
                    && reachesStudentByEnrollment(jdbc, plan.studentId(), role)) {
                return new SpedAccessDecision(
                        SpedAccessTier.ACCOMMODATIONS_ONLY, false, false, false, false, false);
            }
            // Active assigned case manager with accommodations-only permission (unlikely, but consistent).
            if (role.isCaseloadReach()
                    && !plan.isExited()
                    && plan.caseManagerUserId() != null
                    && plan.caseManagerUserId().longValue() == userId
                    && role.coversSchool(plan.schoolId())) {
                return new SpedAccessDecision(
                        SpedAccessTier.ACCOMMODATIONS_ONLY, false, false, false, false, false);
            }
        }

        // Active section roster check (home classroom teacher vs. host/visiting teacher or host staff).
        SectionAccommodationAccess sectionAccess =
                evaluateSectionAccommodationAccess(jdbc, userId, plan.studentId(), plan.schoolId(), roles);
        if (sectionAccess.allowed()) {
            return new SpedAccessDecision(
                    SpedAccessTier.ACCOMMODATIONS_ONLY,
                    sectionAccess.hostOnly(),
                    false,
                    false,
                    false,
                    false);
        }

        return SpedAccessDecision.DENIED;
    }

    private boolean roleReachesPlanForFullOrRestricted(
            JdbcClient jdbc, long userId, PlanMeta plan, RoleAssignment role, EvalCache cache) {
        if (role.isEnrollmentReach()) {
            if (!role.coversSchool(plan.schoolId())) {
                return false;
            }
            if (cache != null) {
                return reachesStudentByEnrollmentBulk(jdbc, plan.studentId(), role, cache);
            }
            return reachesStudentByEnrollment(jdbc, plan.studentId(), role);
        }
        if (role.isCaseloadReach()) {
            // NEVER grant access to a former case manager of an exited plan!
            if (plan.isExited()) {
                return false;
            }
            return plan.caseManagerUserId() != null
                    && plan.caseManagerUserId().longValue() == userId
                    && role.coversSchool(plan.schoolId());
        }
        return false;
    }

    private SpedAccessDecision evaluateNewPlanOnlyAccess(
            JdbcClient jdbc, long studentId, List<RoleAssignment> roles, boolean allowCaseloadStart) {
        Optional<Long> homeSchool = findStudentHomeSchool(jdbc, studentId);
        if (homeSchool.isEmpty()) {
            return SpedAccessDecision.DENIED;
        }
        long schoolId = homeSchool.get();
        boolean tier3 = false;
        boolean tier2 = false;
        boolean canManageIep = false;
        boolean canManage504 = false;

        for (RoleAssignment role : roles) {
            if (!role.coversSchool(schoolId)) {
                continue;
            }
            boolean reaches = role.isEnrollmentReach() && reachesStudentByEnrollment(jdbc, studentId, role);
            if (!reaches && allowCaseloadStart && role.isCaseloadReach()
                    && hasOpenPrimaryEnrollmentAt(jdbc, studentId, schoolId)) {
                reaches = true;
            }
            if (!reaches) {
                continue;
            }
            if (role.hasAny(PERM_RESTRICTED)) {
                tier3 = true;
                tier2 = true;
            }
            if (role.hasAny(PERM_VIEW_PLANS)) {
                tier2 = true;
            }
            if (role.hasAny(PERM_MANAGE_IEP)) {
                tier2 = true;
                canManageIep = true;
            }
            if (role.hasAny(PERM_MANAGE_504)) {
                tier2 = true;
                canManage504 = true;
            }
        }
        if (tier3) {
            return new SpedAccessDecision(
                    SpedAccessTier.CLINICAL_NOTES, false, canManageIep, canManage504, false, true);
        }
        if (tier2) {
            return new SpedAccessDecision(
                    SpedAccessTier.FULL_PLAN, false, canManageIep, canManage504, false, false);
        }
        return SpedAccessDecision.DENIED;
    }

    private boolean canCreatePlanForStudent(
            JdbcClient jdbc, long studentId, List<RoleAssignment> roles, String planType, boolean allowCaseload) {
        Optional<Long> homeSchool = findStudentHomeSchool(jdbc, studentId);
        if (homeSchool.isEmpty()) {
            return false;
        }
        long schoolId = homeSchool.get();
        String perm = "iep".equalsIgnoreCase(planType) ? PERM_MANAGE_IEP : PERM_MANAGE_504;
        for (RoleAssignment role : roles) {
            if (!role.hasAny(perm) && !("plan_504".equalsIgnoreCase(planType) && role.hasAny(PERM_MANAGE_IEP))) {
                continue;
            }
            if (!role.coversSchool(schoolId)) {
                continue;
            }
            if (role.isEnrollmentReach() && reachesStudentByEnrollment(jdbc, studentId, role)) {
                return true;
            }
            if (allowCaseload && role.isCaseloadReach() && hasOpenPrimaryEnrollmentAt(jdbc, studentId, schoolId)) {
                return true;
            }
        }
        return false;
    }

    private record SectionAccommodationAccess(boolean allowed, boolean hostOnly) {
        static final SectionAccommodationAccess NONE = new SectionAccommodationAccess(false, false);
    }

    /**
     * Checks active scheduled sections of {@code studentId} that {@code userId} reaches with a role holding
     * {@code sped.view_accommodations} (or higher).
     *
     * <p>A section is treated as a HOME section only when {@code s.host_school_id IS NULL} AND
     * {@code s.school_id == planSchoolId} AND the student holds an open primary enrollment at {@code s.school_id}.
     * Any other active section (explicit {@code host_school_id} OR center-owned {@code s.school_id != planSchoolId})
     * grants strictly host-only accommodation visibility ({@code applies_to_host_schools = 1}).
     */
    private SectionAccommodationAccess evaluateSectionAccommodationAccess(
            JdbcClient jdbc, long userId, long studentId, long planSchoolId, List<RoleAssignment> roles) {
        boolean hasAccommRole = roles.stream()
                .anyMatch(r -> r.hasAny(PERM_VIEW_ACCOMMODATIONS, PERM_VIEW_PLANS, PERM_RESTRICTED));
        if (!hasAccommRole) {
            return SectionAccommodationAccess.NONE;
        }

        LocalDate today = LocalDate.now();
        List<ActiveSectionMatch> studentSections = jdbc.sql("""
                        SELECT s.id, s.school_id, s.host_school_id
                        FROM dbo.student_schedules ss
                        JOIN dbo.sections s ON s.id = ss.section_id
                        WHERE ss.student_id = ?
                          AND ss.status = N'active'
                          AND (ss.end_date IS NULL OR ss.end_date >= ?)
                          AND s.active = 1
                        """)
                .params(studentId, java.sql.Date.valueOf(today))
                .query((rs, n) -> {
                    long hostRaw = rs.getLong("host_school_id");
                    Long host = rs.wasNull() ? null : hostRaw;
                    return new ActiveSectionMatch(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            host);
                })
                .list();

        if (studentSections.isEmpty()) {
            return SectionAccommodationAccess.NONE;
        }

        Set<Long> taughtSections = new HashSet<>(jdbc.sql("""
                        SELECT st.section_id
                        FROM dbo.section_teachers st
                        WHERE st.user_id = ?
                          AND st.active = 1
                          AND (st.starts_on IS NULL OR st.starts_on <= ?)
                          AND (st.ends_on IS NULL OR st.ends_on >= ?)
                        """)
                .params(userId, java.sql.Date.valueOf(today), java.sql.Date.valueOf(today))
                .query(Long.class)
                .list());

        boolean homeReached = false;
        boolean hostReached = false;
        boolean hasOpenPrimaryAtPlanSchool = hasOpenPrimaryEnrollmentAt(jdbc, studentId, planSchoolId);

        for (ActiveSectionMatch section : studentSections) {
            boolean userReachesSection = false;
            for (RoleAssignment role : roles) {
                if (!role.hasAny(PERM_VIEW_ACCOMMODATIONS, PERM_VIEW_PLANS, PERM_RESTRICTED)) {
                    continue;
                }
                boolean coversSectionSchool = role.schoolId() == null
                        || role.schoolId().longValue() == section.sectionSchoolId()
                        || (section.hostSchoolId() != null
                                && role.schoolId().longValue() == section.hostSchoolId().longValue());
                if (!coversSectionSchool) {
                    continue;
                }
                if (role.isEnrollmentReach()) {
                    userReachesSection = true;
                    break;
                }
                if ("own_classes".equals(role.reach()) && taughtSections.contains(section.sectionId())) {
                    userReachesSection = true;
                    break;
                }
            }
            if (!userReachesSection) {
                continue;
            }
            if (section.isHomeSectionFor(planSchoolId) && hasOpenPrimaryAtPlanSchool) {
                homeReached = true;
            } else {
                hostReached = true;
            }
        }

        if (homeReached) {
            return new SectionAccommodationAccess(true, false);
        }
        if (hostReached) {
            return new SectionAccommodationAccess(true, true);
        }
        return SectionAccommodationAccess.NONE;
    }

    /** Same semantics as {@link #reachesStudentByEnrollment} but answered from one cached set per role. */
    private boolean reachesStudentByEnrollmentBulk(
            JdbcClient jdbc, long studentId, RoleAssignment role, EvalCache cache) {
        if ("all_enrollments".equals(role.reach()) && role.schoolId() == null) {
            // The caller iterates support_plans rows, so the student row exists (foreign key).
            return true;
        }
        String key = role.schoolId() + "|" + role.reach();
        Set<Long> reached = cache.reachedStudentsByRole.computeIfAbsent(key, k -> {
            StringBuilder sql = new StringBuilder("SELECT DISTINCT e.student_id FROM dbo.enrollments e WHERE 1 = 1");
            List<Object> params = new ArrayList<>();
            if (role.schoolId() != null) {
                sql.append(" AND e.school_id = ? AND e.is_primary = 1");
                params.add(role.schoolId());
            }
            if ("open_enrollments".equals(role.reach())) {
                sql.append(" AND e.end_date IS NULL");
            }
            return new HashSet<>(jdbc.sql(sql.toString()).params(params).query(Long.class).list());
        });
        return reached.contains(studentId);
    }

    private Map<Long, String> loadActiveGrantLevels(JdbcClient jdbc, long userId) {
        record GrantRow(long planId, String level) {}
        Map<Long, String> byPlan = new HashMap<>();
        // Newest grant per plan wins, mirroring findActiveGrantLevel's ORDER BY id DESC.
        List<GrantRow> rows = jdbc.sql("""
                        SELECT pag.support_plan_id, pag.grant_level
                        FROM dbo.plan_access_grants pag
                        WHERE pag.user_id = ?
                          AND pag.revoked_at IS NULL
                        ORDER BY pag.id ASC
                        """)
                .param(userId)
                .query((rs, n) -> new GrantRow(rs.getLong("support_plan_id"), rs.getString("grant_level")))
                .list();
        for (GrantRow row : rows) {
            byPlan.put(row.planId(), row.level());
        }
        return byPlan;
    }

    private boolean reachesStudentByEnrollment(JdbcClient jdbc, long studentId, RoleAssignment role) {
        if ("all_enrollments".equals(role.reach()) && role.schoolId() == null) {
            Integer exists = jdbc.sql("SELECT COUNT(*) FROM dbo.students WHERE id = ?")
                    .param(studentId)
                    .query(Integer.class)
                    .single();
            return exists != null && exists > 0;
        }
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*) FROM dbo.enrollments e WHERE e.student_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        if (role.schoolId() != null) {
            sql.append(" AND e.school_id = ? AND e.is_primary = 1");
            params.add(role.schoolId());
        }
        if ("open_enrollments".equals(role.reach())) {
            sql.append(" AND e.end_date IS NULL");
        }
        Integer count = jdbc.sql(sql.toString()).params(params).query(Integer.class).single();
        return count != null && count > 0;
    }

    private boolean hasOpenPrimaryEnrollmentAt(JdbcClient jdbc, long studentId, long schoolId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.enrollments e
                        WHERE e.student_id = ?
                          AND e.school_id = ?
                          AND e.is_primary = 1
                          AND e.end_date IS NULL
                        """)
                .params(studentId, schoolId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private Optional<Long> findStudentHomeSchool(JdbcClient jdbc, long studentId) {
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
            return openPrimary;
        }
        return jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional();
    }

    private boolean isActiveUser(JdbcClient jdbc, long userId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(userId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private Optional<String> findActiveGrantLevel(JdbcClient jdbc, long supportPlanId, long userId) {
        return jdbc.sql("""
                        SELECT TOP 1 pag.grant_level
                        FROM dbo.plan_access_grants pag
                        WHERE pag.support_plan_id = ?
                          AND pag.user_id = ?
                          AND pag.revoked_at IS NULL
                        ORDER BY pag.id DESC
                        """)
                .params(supportPlanId, userId)
                .query(String.class)
                .optional();
    }

    private Optional<PlanMeta> loadPlanMeta(JdbcClient jdbc, long studentId, long planId) {
        return jdbc.sql("""
                        SELECT id, student_id, school_id, plan_type, status, case_manager_user_id
                        FROM dbo.support_plans
                        WHERE id = ? AND student_id = ?
                        """)
                .params(planId, studentId)
                .query((rs, n) -> {
                    long cmRaw = rs.getLong("case_manager_user_id");
                    Long cm = rs.wasNull() ? null : cmRaw;
                    return new PlanMeta(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getLong("school_id"),
                            rs.getString("plan_type"),
                            rs.getString("status"),
                            cm);
                })
                .optional();
    }

    private List<PlanMeta> loadStudentPlans(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT id, student_id, school_id, plan_type, status, case_manager_user_id
                        FROM dbo.support_plans
                        WHERE student_id = ?
                        ORDER BY CASE status WHEN N'active' THEN 0 WHEN N'draft' THEN 1 ELSE 2 END, id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    long cmRaw = rs.getLong("case_manager_user_id");
                    Long cm = rs.wasNull() ? null : cmRaw;
                    return new PlanMeta(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getLong("school_id"),
                            rs.getString("plan_type"),
                            rs.getString("status"),
                            cm);
                })
                .list();
    }

    private List<RoleAssignment> loadSpedRoleAssignments(JdbcClient jdbc, long userId) {
        record Row(long assignmentId, Long schoolId, String reach, String permKey) {}
        List<Row> rows = jdbc.sql("""
                        SELECT ura.id AS assignment_id, ura.school_id, r.reach, rp.permission_key
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.roles r ON r.id = ura.role_id
                        JOIN dbo.role_permissions rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key IN (
                              N'sped.desk',
                              N'sped.view_accommodations',
                              N'sped.view_plans',
                              N'sped.manage_iep',
                              N'sped.manage_504',
                              N'sped.restricted'
                          )
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long schoolRaw = rs.getLong("school_id");
                    Long school = rs.wasNull() ? null : schoolRaw;
                    return new Row(
                            rs.getLong("assignment_id"),
                            school,
                            rs.getString("reach"),
                            rs.getString("permission_key"));
                })
                .list();

        Map<Long, Long> schoolByAssignment = new HashMap<>();
        Map<Long, String> reachByAssignment = new HashMap<>();
        Map<Long, Set<String>> permsByAssignment = new HashMap<>();

        for (Row row : rows) {
            if (!SPED_PERMISSIONS.contains(row.permKey())) {
                continue;
            }
            schoolByAssignment.put(row.assignmentId(), row.schoolId());
            reachByAssignment.put(row.assignmentId(), row.reach());
            permsByAssignment.computeIfAbsent(row.assignmentId(), k -> new HashSet<>()).add(row.permKey());
        }

        List<RoleAssignment> result = new ArrayList<>(permsByAssignment.size());
        for (Map.Entry<Long, Set<String>> entry : permsByAssignment.entrySet()) {
            long id = entry.getKey();
            result.add(new RoleAssignment(
                    schoolByAssignment.get(id),
                    reachByAssignment.get(id),
                    Set.copyOf(entry.getValue())));
        }
        return result;
    }
}
