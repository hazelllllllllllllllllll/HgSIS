package org.hydrogen.domain.fees;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Three-tier privacy and authorization evaluator for Fees, Fines, Athletics &amp; Student Accounts ({@code V028}/{@code V029}).
 *
 * <p>Checks {@code dbo.district_modules('fees') = 1} fail-closed on every call. Strictly separates:
 * <ul>
 *   <li>Tier 1: Stigma-free athletic fee clearance ({@code Cleared} / {@code Pending} only).</li>
 *   <li>Tier 2: Operational student accounts, cashier desk, cash drawers, catalog, and MPSAM GL export.</li>
 *   <li>Tier 3: Confidential waiver requests ({@code fees.waivers_review}) and automatic waiver entitlements
 *       ({@code fees.waiver_entitlements_confidential} — never granted to bookkeepers, athletic directors,
 *       registrars, teachers, or school admins by default).</li>
 * </ul>
 */
public class FeeAccessService {

    private final StudentScopeService studentScope;

    public FeeAccessService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    public record DeskAccess(
            boolean moduleEnabled,
            boolean canOpenDesk,
            boolean canViewAccounts,
            boolean canManageCatalog,
            boolean canAssessCharges,
            boolean canCollectDesk,
            boolean canVoidRefundAdjust,
            boolean canCloseDrawer,
            boolean canVerifyDrawers,
            boolean canExportGl,
            boolean canReviewWaivers,
            boolean canManageConfidentialEntitlements,
            boolean canManageAthletics,
            boolean canViewAthleticClearance,
            boolean canSendReminders,
            boolean canManageGateways,
            boolean districtWide,
            Set<Long> schoolIds) {

        public static DeskAccess denied(boolean moduleEnabled) {
            return new DeskAccess(
                    moduleEnabled, false, false, false, false, false, false, false, false,
                    false, false, false, false, false, false, false, false, Set.of());
        }

        public boolean allowsSchool(long schoolId) {
            return moduleEnabled && (districtWide || schoolIds.contains(schoolId));
        }

        public boolean canAccessAnyFeesRoute() {
            return moduleEnabled && (canOpenDesk || canViewAccounts || canManageCatalog || canAssessCharges
                    || canCollectDesk || canCloseDrawer || canVerifyDrawers || canExportGl
                    || canReviewWaivers || canManageConfidentialEntitlements || canManageAthletics
                    || canViewAthleticClearance || canSendReminders || canManageGateways);
        }

        public boolean canOpenDrawersTab() {
            return moduleEnabled && (canCloseDrawer || canVerifyDrawers || canCollectDesk);
        }

        public boolean canOpenAthleticsTab() {
            return moduleEnabled && (canManageAthletics || canViewAthleticClearance);
        }

        public boolean canOpenWaiversTab() {
            return moduleEnabled && (canReviewWaivers || canManageConfidentialEntitlements);
        }

        public boolean canOpenSettingsTab() {
            return moduleEnabled && (canManageCatalog || canManageGateways);
        }

        /** Role-smart default pivot on {@code GET /fees}. */
        public String defaultPivot() {
            if ((canManageAthletics || canViewAthleticClearance) && !canCollectDesk && !canViewAccounts) {
                return "athletics";
            }
            if (canExportGl && !canCollectDesk && !canViewAccounts) {
                return "gl";
            }
            if (canCollectDesk) {
                return "desk";
            }
            if (canViewAccounts) {
                return "accounts";
            }
            if (canOpenAthleticsTab()) {
                return "athletics";
            }
            if (canExportGl) {
                return "gl";
            }
            if (canOpenWaiversTab()) {
                return "waivers";
            }
            if (canManageCatalog) {
                return "catalog";
            }
            return "desk";
        }
    }

    public record StudentFeeAccess(
            boolean moduleEnabled,
            boolean inStudentReach,
            boolean canViewAccounts,
            boolean canAssessCharges,
            boolean canCollectDesk,
            boolean canVoidRefundAdjust,
            boolean canViewAthleticClearance,
            boolean canManageAthletics,
            boolean canReviewWaivers,
            boolean canManageConfidentialEntitlements) {

        public boolean canOpenStudentFeesTab() {
            return moduleEnabled && inStudentReach && canViewAccounts;
        }
    }

    public boolean isModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'fees'")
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
                          AND rp.permission_key LIKE N'fees.%'
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    boolean wasNull = rs.wasNull();
                    return new Row(wasNull ? null : s, rs.getString("reach"), rs.getString("permission_key"));
                })
                .list();

        boolean desk = false, viewAccounts = false, catalog = false, assess = false, collect = false;
        boolean voidAdj = false, closeDrw = false, verifyDrw = false, gl = false;
        boolean reviewWaivers = false, confEntitlements = false;
        boolean manageAth = false, viewAth = false, reminders = false, gateways = false;
        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();

        for (Row row : rows) {
            switch (row.perm()) {
                case "fees.desk" -> desk = true;
                case "fees.view_accounts" -> viewAccounts = true;
                case "fees.catalog_manage" -> catalog = true;
                case "fees.assess_charges" -> assess = true;
                case "fees.collect_desk" -> collect = true;
                case "fees.void_refund_adjust" -> voidAdj = true;
                case "fees.drawer_close" -> closeDrw = true;
                case "fees.verify_drawers" -> verifyDrw = true;
                case "fees.gl_export" -> gl = true;
                case "fees.waivers_review" -> reviewWaivers = true;
                case "fees.waiver_entitlements_confidential" -> confEntitlements = true;
                case "fees.athletics_manage" -> manageAth = true;
                case "fees.athletics_clearance_view" -> viewAth = true;
                case "fees.send_reminders" -> reminders = true;
                case "fees.gateway_manage" -> gateways = true;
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
                true, desk, viewAccounts, catalog, assess, collect, voidAdj,
                closeDrw, verifyDrw, gl, reviewWaivers, confEntitlements,
                manageAth, viewAth, reminders, gateways, districtWide, Set.copyOf(schools));
    }

    public StudentFeeAccess studentAccessFor(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0 || studentId <= 0) {
            return new StudentFeeAccess(false, false, false, false, false, false, false, false, false, false);
        }
        DeskAccess desk = deskAccessFor(ds, userId);
        boolean inReach = studentScope.canView(ds, userId, studentId);
        if (!inReach) {
            return new StudentFeeAccess(true, false, false, false, false, false, false, false, false, false);
        }
        return new StudentFeeAccess(
                true,
                true,
                desk.canViewAccounts(),
                desk.canAssessCharges(),
                desk.canCollectDesk(),
                desk.canVoidRefundAdjust(),
                desk.canViewAthleticClearance(),
                desk.canManageAthletics(),
                desk.canReviewWaivers(),
                desk.canManageConfidentialEntitlements());
    }

    public StudentScopeService.ScopeFilter studentViewFilter(DataSource ds, long userId) {
        return studentScope.viewFilter(ds, userId);
    }
}
