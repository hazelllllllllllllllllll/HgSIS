package org.hydrogen.domain.cafeteria;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Three-tier USDA 7 CFR 245.6 &amp; FERPA privacy evaluator for Cafeteria POS &amp; Child Nutrition
 * ({@code V026}/{@code V027}).
 *
 * <p>Checks {@code dbo.district_modules('cafeteria') = 1} fail-closed on every call and enforces:
 * <ul>
 *   <li>Deployment mode awareness ({@code pos_enabled = 1} for {@code full_pos} vs {@code 0} for
 *       {@code eligibility_only}).</li>
 *   <li>Tier 1/2 operational access ({@code cafeteria.accounts_view}, {@code cafeteria.pos_operate},
 *       {@code cafeteria.menus_manage}, {@code cafeteria.claims_and_gl}, {@code cafeteria.cep_audit})
 *       with ZERO individual Free/Reduced/Paid visibility.</li>
 *   <li>Tier 3 confidential meal eligibility ({@code cafeteria.eligibility_view_confidential} /
 *       {@code cafeteria.eligibility_manage}) restricted strictly to designated SFA determining/verifying
 *       officials ({@code food_service_director}, {@code cafeteria_manager} by default).</li>
 * </ul>
 */
public class CafeteriaAccessService {

    private final StudentScopeService studentScope;

    public CafeteriaAccessService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    public record DeskAccess(
            boolean moduleEnabled,
            boolean posEnabled,
            boolean canViewDesk,
            boolean canOperatePos,
            boolean canVoidAdjust,
            boolean canViewAccounts,
            boolean canManageMenus,
            boolean canLowBalanceAlerts,
            boolean canClaimsAndGl,
            boolean canManageSettings,
            boolean canViewEligibilityConfidential,
            boolean canManageEligibility,
            boolean canCepAudit,
            boolean districtWide,
            Set<Long> schoolIds) {

        public static DeskAccess denied(boolean moduleEnabled) {
            return new DeskAccess(
                    moduleEnabled, false, false, false, false, false, false, false,
                    false, false, false, false, false, false, Set.of());
        }

        public boolean allowsSchool(long schoolId) {
            return moduleEnabled && (districtWide || schoolIds.contains(schoolId));
        }

        public boolean canOpenEligibilityWorkspace() {
            return moduleEnabled && (canViewEligibilityConfidential || canManageEligibility || canCepAudit);
        }

        public boolean canOpenStudentCafeteriaTab() {
            return moduleEnabled && (canViewAccounts || canViewEligibilityConfidential || canManageEligibility);
        }
    }

    public record StudentCafeteriaAccess(
            boolean moduleEnabled,
            boolean posEnabled,
            boolean canViewOperational,
            boolean canViewConfidentialEligibility,
            boolean canManageConfidentialEligibility) {

        public boolean canViewAny() {
            return moduleEnabled && (canViewOperational || canViewConfidentialEligibility);
        }
    }

    public boolean isModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'cafeteria'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    public boolean isPosEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT pos_enabled FROM dbo.cafeteria_district_settings WHERE id = 1")
                .query(Boolean.class)
                .optional()
                .orElse(true);
    }

    public DeskAccess deskAccessFor(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0) {
            return DeskAccess.denied(false);
        }
        boolean posEnabled = isPosEnabled(ds);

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
                          AND rp.permission_key LIKE N'cafeteria.%'
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    boolean wasNull = rs.wasNull();
                    return new Row(wasNull ? null : s, rs.getString("reach"), rs.getString("permission_key"));
                })
                .list();

        boolean desk = false;
        boolean posOperate = false;
        boolean voidAdjust = false;
        boolean accountsView = false;
        boolean menusManage = false;
        boolean lowBalance = false;
        boolean claimsGl = false;
        boolean settings = false;
        boolean eligView = false;
        boolean eligManage = false;
        boolean cepAudit = false;
        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();

        for (Row row : rows) {
            switch (row.perm()) {
                case "cafeteria.desk" -> desk = true;
                case "cafeteria.pos_operate" -> posOperate = true;
                case "cafeteria.pos_void_adjust" -> voidAdjust = true;
                case "cafeteria.accounts_view" -> accountsView = true;
                case "cafeteria.menus_manage" -> menusManage = true;
                case "cafeteria.low_balance_alerts" -> lowBalance = true;
                case "cafeteria.claims_and_gl" -> claimsGl = true;
                case "cafeteria.settings_manage" -> settings = true;
                case "cafeteria.eligibility_view_confidential" -> eligView = true;
                case "cafeteria.eligibility_manage" -> eligManage = true;
                case "cafeteria.cep_audit" -> cepAudit = true;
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

        // Holding eligibility_manage implies confidential eligibility read capability.
        if (eligManage) {
            eligView = true;
        }

        return new DeskAccess(
                true, posEnabled, desk, posOperate, voidAdjust, accountsView, menusManage,
                lowBalance, claimsGl, settings, eligView, eligManage, cepAudit,
                districtWide, Set.copyOf(schools));
    }

    public StudentCafeteriaAccess studentAccessFor(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0 || studentId <= 0) {
            return new StudentCafeteriaAccess(false, false, false, false, false);
        }
        DeskAccess desk = deskAccessFor(ds, userId);
        boolean inScope = studentScope.canView(ds, userId, studentId);
        if (!inScope) {
            return new StudentCafeteriaAccess(true, desk.posEnabled(), false, false, false);
        }
        boolean operational = desk.canViewAccounts() || desk.canOperatePos();
        boolean confidentialView = desk.canViewEligibilityConfidential();
        boolean confidentialManage = desk.canManageEligibility();
        return new StudentCafeteriaAccess(true, desk.posEnabled(), operational, confidentialView, confidentialManage);
    }
}
