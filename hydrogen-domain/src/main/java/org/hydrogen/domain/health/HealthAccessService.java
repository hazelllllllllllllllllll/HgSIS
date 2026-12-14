package org.hydrogen.domain.health;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Three-tier FERPA/medical privacy access evaluator for School Health &amp; Clinic ({@code V017}/{@code V018}).
 *
 * <p>Checks {@code dbo.district_modules('health') = 1} fail-closed on every call. Strictly separates:
 * <ul>
 *   <li>Tier 1: Life-safety alerts &amp; neutral clinic presence (teachers &amp; host-school staff for
 *       {@code applies_to_host_schools = 1}).</li>
 *   <li>Tier 2A: MCIR immunizations &amp; K Vision/Hearing/KOHA screenings (nurse, health aide, registrar, admins).</li>
 *   <li>Tier 2B: Clinic visits &amp; MAR (nurse &amp; health aide ONLY).</li>
 *   <li>Tier 3: Encrypted clinical notes (school nurse / explicit active {@code health_access_grants} ONLY).</li>
 * </ul>
 */
public class HealthAccessService {

    private final StudentScopeService studentScope;

    public HealthAccessService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    public record DeskAccess(
            boolean moduleEnabled,
            boolean canViewDesk,
            boolean canViewSafetyAlerts,
            boolean canManageSafetyAlerts,
            boolean canManageImmunizations,
            boolean canManageScreenings,
            boolean canViewClinicOps,
            boolean canAccessClinicalNotes,
            boolean districtWide,
            Set<Long> schoolIds) {

        public static DeskAccess denied(boolean moduleEnabled) {
            return new DeskAccess(moduleEnabled, false, false, false, false, false, false, false, false, Set.of());
        }

        public boolean allowsSchool(long schoolId) {
            return moduleEnabled && (districtWide || schoolIds.contains(schoolId));
        }

        public boolean canOpenStudentHealthTab() {
            return moduleEnabled && (canViewSafetyAlerts || canManageImmunizations
                    || canManageScreenings || canViewClinicOps || canAccessClinicalNotes);
        }
    }

    public record StudentHealthAccess(
            boolean moduleEnabled,
            boolean canViewTier1,
            boolean hostSchoolOnly,
            boolean canManageTier1,
            boolean canViewTier2A,
            boolean canViewTier2B,
            boolean canAccessTier3) {

        public boolean canViewAny() {
            return moduleEnabled && (canViewTier1 || canViewTier2A || canViewTier2B || canAccessTier3);
        }
    }

    public boolean isModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'health'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    public DeskAccess deskAccessFor(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0) {
            return DeskAccess.denied(false);
        }
        record Row(Long schoolId, String reach, String perm) {}
        List<Row> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT ura.school_id, r.reach, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key LIKE N'health.%'
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return new Row(rs.wasNull() ? null : s, rs.getString("reach"), rs.getString("permission_key"));
                })
                .list();

        boolean desk = false, viewSafety = false, manageSafety = false, imm = false, scr = false, ops = false, notes = false;
        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();

        for (Row row : rows) {
            switch (row.perm()) {
                case "health.desk" -> desk = true;
                case "health.view_safety_alerts" -> viewSafety = true;
                case "health.manage_safety_alerts" -> manageSafety = true;
                case "health.immunizations" -> imm = true;
                case "health.screenings" -> scr = true;
                case "health.clinic_log", "health.mar" -> ops = true;
                case "health.clinical_notes" -> notes = true;
                default -> { /* ignore */ }
            }
            if ("open_enrollments".equals(row.reach()) || "all_enrollments".equals(row.reach())) {
                if (row.schoolId() == null) {
                    districtWide = true;
                } else {
                    schools.add(row.schoolId());
                }
            }
        }
        return new DeskAccess(
                true, desk, viewSafety, manageSafety, imm, scr, ops, notes, districtWide, Set.copyOf(schools));
    }

    public StudentHealthAccess studentAccessFor(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0 || studentId <= 0) {
            return new StudentHealthAccess(false, false, false, false, false, false, false);
        }
        DeskAccess desk = deskAccessFor(ds, userId);
        boolean primaryInScope = studentScope.canView(ds, userId, studentId);

        // Check active classroom teacher reach (home or host-school section).
        boolean teachesHomeSection = false;
        boolean teachesHostSection = false;
        if (desk.canViewSafetyAlerts() && !primaryInScope) {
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
                if (h.hosted()) teachesHostSection = true;
                else teachesHomeSection = true;
            }
        }

        // Check explicit per-student health_access_grants.
        List<String> grants = JdbcClient.create(ds)
                .sql("""
                        SELECT grant_level
                        FROM dbo.health_access_grants
                        WHERE student_id = ? AND user_id = ?
                          AND revoked_at IS NULL
                          AND (expires_at IS NULL OR expires_at > SYSUTCDATETIME())
                        """)
                .params(studentId, userId)
                .query(String.class)
                .list();
        boolean grantedOps = grants.contains("clinical_ops") || grants.contains("clinical_notes");
        boolean grantedNotes = grants.contains("clinical_notes");

        boolean tier1 = desk.canViewSafetyAlerts() && (primaryInScope || teachesHomeSection || teachesHostSection);
        boolean hostOnly = !primaryInScope && !teachesHomeSection && teachesHostSection;
        boolean manageT1 = desk.canManageSafetyAlerts() && primaryInScope;
        boolean tier2A = (desk.canManageImmunizations() || desk.canManageScreenings()) && primaryInScope;
        boolean tier2B = (desk.canViewClinicOps() && primaryInScope) || grantedOps;
        boolean tier3 = (desk.canAccessClinicalNotes() && primaryInScope) || grantedNotes;

        return new StudentHealthAccess(true, tier1, hostOnly, manageT1, tier2A, tier2B, tier3);
    }
}
