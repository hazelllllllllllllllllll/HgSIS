package org.hydrogen.domain.counseling;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Three-tier privacy and deterministic caseload reach evaluator for Counseling &amp; Interventions
 * ({@code V030}/{@code V031}).
 *
 * <p>Checks {@code dbo.district_modules('counseling') = 1} fail-closed on every call. Strictly enforces:
 * <ul>
 *   <li>Tier 1: Team-visible counselor badge, EDP summary, and active MTSS classroom supports;</li>
 *   <li>Tier 2: Counseling Desk (full EDP/MMC/PC, conferences, postsecondary, 504/IEP referrals);</li>
 *   <li>Tier 3: Encrypted confidential counselor notes ({@code counseling.confidential_notes} scoped to the
 *       counselor's own caseload OR an explicit active {@code counseling_access_grants(grant_level='confidential_notes')}
 *       row — strictly isolated from {@code sped.restricted}, {@code health.clinical_notes}, and admin roles).</li>
 * </ul>
 */
public class CounselingAccessService {

    private final StudentScopeService studentScope;

    public CounselingAccessService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    public record DeskAccess(
            boolean moduleEnabled,
            boolean canViewDesk,
            boolean canManageCaseloads,
            boolean canViewEdp,
            boolean canManageEdp,
            boolean canManagePersonalCurriculum,
            boolean canViewEws,
            boolean canManageEws,
            boolean canViewMtss,
            boolean canManageMtss,
            boolean canManageConferencesPostsecondary,
            boolean canAccessConfidentialNotes,
            boolean canReviewSpedReferrals,
            boolean enrollmentDistrictWide,
            Set<Long> enrollmentSchoolIds,
            boolean caseloadDistrictWide,
            Set<Long> caseloadSchoolIds,
            boolean hasOwnClassesReach,
            boolean hasInterventionistRoleOnly) {

        public DeskAccess {
            enrollmentSchoolIds = enrollmentSchoolIds == null ? Set.of() : Set.copyOf(enrollmentSchoolIds);
            caseloadSchoolIds = caseloadSchoolIds == null ? Set.of() : Set.copyOf(caseloadSchoolIds);
        }

        public static DeskAccess denied(boolean moduleEnabled) {
            return new DeskAccess(moduleEnabled, false, false, false, false, false, false, false,
                    false, false, false, false, false, false, Set.of(), false, Set.of(), false, false);
        }

        public boolean hasEnrollmentReach() {
            return enrollmentDistrictWide || !enrollmentSchoolIds.isEmpty();
        }

        public boolean hasCaseloadReach() {
            return caseloadDistrictWide || !caseloadSchoolIds.isEmpty();
        }

        public boolean districtWide() {
            return enrollmentDistrictWide || caseloadDistrictWide;
        }

        public Set<Long> visibleSchoolIds() {
            Set<Long> out = new LinkedHashSet<>(enrollmentSchoolIds);
            out.addAll(caseloadSchoolIds);
            return Set.copyOf(out);
        }

        public boolean allowsSchoolForRules(long schoolId) {
            return moduleEnabled && canManageCaseloads
                    && (enrollmentDistrictWide || enrollmentSchoolIds.contains(schoolId));
        }

        public boolean allowsSchoolForDesk(long schoolId) {
            return moduleEnabled && (enrollmentDistrictWide || caseloadDistrictWide
                    || enrollmentSchoolIds.contains(schoolId) || caseloadSchoolIds.contains(schoolId));
        }

        public boolean canOpenCaseloadPivot() {
            return moduleEnabled && (canViewDesk || canViewEdp || canManageConferencesPostsecondary)
                    && (hasCaseloadReach() || hasEnrollmentReach());
        }

        public boolean canOpenEwsPivot() {
            return moduleEnabled && (canViewEws || canManageEws)
                    && (hasCaseloadReach() || hasEnrollmentReach() || hasInterventionistRoleOnly);
        }

        public boolean canOpenMtssPivot() {
            return moduleEnabled && (canViewMtss || canManageMtss)
                    && (canViewDesk || canManageMtss || hasCaseloadReach() || hasEnrollmentReach() || hasInterventionistRoleOnly);
        }

        public boolean canOpenEdpPivot() {
            return moduleEnabled && (canViewEdp || canManageEdp)
                    && (hasCaseloadReach() || hasEnrollmentReach());
        }

        public boolean canOpenReferralsPivot() {
            return moduleEnabled && (canManageConferencesPostsecondary || canReviewSpedReferrals)
                    && (hasCaseloadReach() || hasEnrollmentReach());
        }

        public boolean canOpenRulesPivot() {
            return moduleEnabled && canManageCaseloads && hasEnrollmentReach();
        }
    }

    public record StudentCounselingAccess(
            boolean moduleEnabled,
            boolean canViewTier1,
            boolean hostSchoolOnly,
            boolean canViewTier2,
            boolean canManageEdp,
            boolean canManagePersonalCurriculum,
            boolean canManageConferencesPostsecondary,
            boolean canAccessTier3) {

        public static StudentCounselingAccess denied(boolean moduleEnabled) {
            return new StudentCounselingAccess(moduleEnabled, false, false, false, false, false, false, false);
        }

        public boolean canViewAny() {
            return moduleEnabled && (canViewTier1 || canViewTier2 || canAccessTier3);
        }
    }

    public boolean isModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'counseling'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    public DeskAccess deskAccessFor(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0) {
            return DeskAccess.denied(false);
        }
        record Row(Long schoolId, String reach, String roleKey, String perm) {}
        List<Row> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT ura.school_id, r.reach, r.role_key, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        LEFT JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    boolean schoolNull = rs.wasNull();
                    return new Row(
                            schoolNull ? null : s,
                            rs.getString("reach"),
                            rs.getString("role_key"),
                            rs.getString("permission_key"));
                })
                .list();

        boolean desk = false, manageCaseloads = false, edpView = false, edpManage = false, pcManage = false;
        boolean ewsView = false, ewsManage = false, mtssView = false, mtssManage = false;
        boolean confPostsec = false, confNotes = false, spedReferrals = false;
        boolean enrollmentWide = false, caseloadWide = false, ownClasses = false;
        boolean hasNonInterventionistRole = false, hasInterventionist = false;
        Set<Long> enrollmentSchools = new LinkedHashSet<>();
        Set<Long> caseloadSchools = new LinkedHashSet<>();

        for (Row row : rows) {
            if ("interventionist".equals(row.roleKey())) {
                hasInterventionist = true;
            } else if (row.roleKey() != null) {
                hasNonInterventionistRole = true;
            }
            if (row.perm() != null) {
                switch (row.perm()) {
                    case "counseling.desk" -> desk = true;
                    case "counseling.manage_caseloads" -> manageCaseloads = true;
                    case "counseling.edp_view" -> edpView = true;
                    case "counseling.edp_manage" -> edpManage = true;
                    case "counseling.personal_curriculum" -> pcManage = true;
                    case "counseling.ews_view" -> ewsView = true;
                    case "counseling.ews_manage" -> ewsManage = true;
                    case "counseling.mtss_view" -> mtssView = true;
                    case "counseling.mtss_manage" -> mtssManage = true;
                    case "counseling.conferences_postsecondary" -> confPostsec = true;
                    case "counseling.confidential_notes" -> confNotes = true;
                    case "sped.view_plans", "sped.desk", "sped.manage_504", "sped.manage_iep" -> spedReferrals = true;
                    default -> { /* ignore unrelated permissions */ }
                }
            }
            if ("open_enrollments".equals(row.reach()) || "all_enrollments".equals(row.reach())) {
                if (row.schoolId() == null) {
                    enrollmentWide = true;
                } else {
                    enrollmentSchools.add(row.schoolId());
                }
            } else if ("caseload".equals(row.reach())) {
                if (row.schoolId() == null) {
                    caseloadWide = true;
                } else {
                    caseloadSchools.add(row.schoolId());
                }
            } else if ("own_classes".equals(row.reach())) {
                ownClasses = true;
            }
        }

        return new DeskAccess(
                true, desk, manageCaseloads, edpView, edpManage, pcManage,
                ewsView, ewsManage, mtssView, mtssManage, confPostsec, confNotes, spedReferrals,
                enrollmentWide, enrollmentSchools, caseloadWide, caseloadSchools,
                ownClasses, hasInterventionist && !hasNonInterventionistRole);
    }

    /** True when {@code studentId} is currently in {@code userId}'s active counselor caseload (Layer 1 or Layer 2). */
    public boolean isInCounselorCaseload(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || studentId <= 0) {
            return false;
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND r.reach = N'caseload'
                          AND EXISTS (
                              SELECT 1 FROM sis_internal.student_in_counselor_caseload(?, ura.user_id, ura.school_id, NULL)
                          )
                        """)
                .params(userId, studentId)
                .query(Integer.class)
                .optional()
                .orElse(0) > 0;
    }

    public StudentCounselingAccess studentAccessFor(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0 || studentId <= 0) {
            return StudentCounselingAccess.denied(false);
        }
        DeskAccess desk = deskAccessFor(ds, userId);
        boolean enrollmentInScope = studentScope.canView(ds, userId, studentId);
        boolean caseloadInScope = desk.hasCaseloadReach() && isInCounselorCaseload(ds, userId, studentId);
        boolean primaryReach = enrollmentInScope || caseloadInScope;

        // Check active classroom teacher reach (home vs host-school section).
        boolean teachesHomeSection = false;
        boolean teachesHostSection = false;
        if (!primaryReach && (desk.canViewEdp() || desk.canViewMtss())) {
            record TeachHit(boolean hosted) {}
            List<TeachHit> hits = JdbcClient.create(ds)
                    .sql("""
                            SELECT CASE WHEN sec.host_school_id IS NOT NULL THEN 1 ELSE 0 END AS is_hosted
                            FROM dbo.student_schedules AS ss
                            JOIN dbo.sections AS sec ON sec.id = ss.section_id
                            JOIN dbo.section_teachers AS st ON st.section_id = sec.id
                            WHERE ss.student_id = ?
                              AND ss.status = N'active'
                              AND st.user_id = ?
                              AND st.active = 1
                              AND (st.ends_on IS NULL OR st.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                            """)
                    .params(studentId, userId)
                    .query((rs, n) -> new TeachHit(rs.getInt("is_hosted") == 1))
                    .list();
            for (TeachHit h : hits) {
                if (h.hosted()) {
                    teachesHostSection = true;
                } else {
                    teachesHomeSection = true;
                }
            }
        }

        // Check active MTSS plan staff assignment (scopes interventionist with reach = 'none').
        boolean onMtssPlanStaff = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.mtss_plan_staff AS mps
                        JOIN dbo.mtss_intervention_plans AS mp ON mp.id = mps.plan_id
                        WHERE mp.student_id = ?
                          AND mps.user_id = ?
                          AND mps.active = 1
                        """)
                .params(studentId, userId)
                .query(Integer.class)
                .optional()
                .orElse(0) > 0;

        // Check active IEP caseload assignment.
        boolean onIepCaseload = !primaryReach && JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.support_plans
                        WHERE student_id = ?
                          AND case_manager_user_id = ?
                          AND status = N'active'
                        """)
                .params(studentId, userId)
                .query(Integer.class)
                .optional()
                .orElse(0) > 0;

        // Check explicit per-student counseling_access_grants.
        List<String> grants = JdbcClient.create(ds)
                .sql("""
                        SELECT grant_level
                        FROM dbo.counseling_access_grants
                        WHERE student_id = ? AND user_id = ?
                          AND revoked_at IS NULL
                          AND (expires_at IS NULL OR expires_at > SYSUTCDATETIME())
                        """)
                .params(studentId, userId)
                .query(String.class)
                .list();
        boolean grantedDesk = grants.contains("counseling_desk") || grants.contains("confidential_notes");
        boolean grantedNotes = grants.contains("confidential_notes");

        // Tier-3 note access: strictly caseload-scoped holder of counseling.confidential_notes OR explicit grant.
        boolean hasNotePermissionOnCaseload = desk.canAccessConfidentialNotes() && isInCounselorCaseloadWithNotePermission(ds, userId, studentId);

        boolean tier1 = ((desk.canViewEdp() || desk.canViewMtss() || desk.canViewDesk())
                && (primaryReach || teachesHomeSection || teachesHostSection || onMtssPlanStaff || onIepCaseload))
                || grantedDesk;
        boolean hostOnly = !primaryReach && !teachesHomeSection && !onMtssPlanStaff && !onIepCaseload
                && !grantedDesk && teachesHostSection;
        boolean tier2 = ((desk.canViewDesk() || desk.canManageEdp() || desk.canManagePersonalCurriculum()
                || desk.canViewEws() || desk.canManageConferencesPostsecondary())
                && primaryReach)
                || (onMtssPlanStaff && (desk.canViewEws() || desk.canManageMtss()))
                || grantedDesk;
        boolean manageEdp = desk.canManageEdp() && primaryReach;
        boolean managePc = desk.canManagePersonalCurriculum() && primaryReach;
        boolean manageConfPostsec = (desk.canManageConferencesPostsecondary() && primaryReach) || grantedDesk;
        boolean tier3 = hasNotePermissionOnCaseload || grantedNotes;

        return new StudentCounselingAccess(
                true, tier1, hostOnly, tier2, manageEdp, managePc, manageConfPostsec, tier3);
    }

    /** True when {@code userId} holds an active assignment on {@code dbo.mtss_plan_staff} for {@code planId}. */
    public boolean isAssignedToMtssPlan(DataSource ds, long userId, long planId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || planId <= 0) {
            return false;
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.mtss_plan_staff
                        WHERE plan_id = ? AND user_id = ? AND active = 1
                        """)
                .params(planId, userId)
                .query(Integer.class)
                .optional()
                .orElse(0) > 0;
    }

    /**
     * True when {@code userId} holds an active role with {@code counseling.mtss_manage} scoped to
     * {@code schoolId} (or district-wide {@code school_id IS NULL}), including {@code interventionist}
     * ({@code reach = 'none'}) when creating a new MTSS plan at their building.
     */
    public boolean canManageMtssAtSchool(DataSource ds, long userId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0 || schoolId <= 0) {
            return false;
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                             AND rp.permission_key = N'counseling.mtss_manage'
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                        """)
                .params(userId, schoolId)
                .query(Integer.class)
                .optional()
                .orElse(0) > 0;
    }

    private static boolean isInCounselorCaseloadWithNotePermission(DataSource ds, long userId, long studentId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                             AND rp.permission_key = N'counseling.confidential_notes'
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND r.reach = N'caseload'
                          AND EXISTS (
                              SELECT 1 FROM sis_internal.student_in_counselor_caseload(?, ura.user_id, ura.school_id, NULL)
                          )
                        """)
                .params(userId, studentId)
                .query(Integer.class)
                .optional()
                .orElse(0) > 0;
    }
}
