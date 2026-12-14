package org.hydrogen.domain.assets;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Authorization evaluator for 1:1 Devices, Chromebooks &amp; Asset Tracking ({@code V032}/{@code V033}).
 *
 * <p>Checks {@code dbo.district_modules('assets') = 1} fail-closed on every call. Preserves the
 * {@code reach = 'none'} boundary for {@code it_technician} and {@code media_specialist}: they operate
 * scoped {@code /assets/**} workflows and barcode lookup without ever reaching {@code /students/**},
 * grades, transcripts, attendance, health, special ed, discipline, or guardian household records.
 */
public class AssetAccessService {

    private final StudentScopeService studentScope;

    public AssetAccessService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    public record DeskAccess(
            boolean moduleEnabled,
            boolean canDesk,
            boolean canKioskScan,
            boolean canManageCatalog,
            boolean canManageRepairs,
            boolean canAssessDamage,
            boolean canViewStudent,
            boolean canWithdrawalClearance,
            boolean canSendNotices,
            boolean canMdmSync,
            boolean canMdmDeviceActions,
            boolean canManageSettings,
            boolean reachNoneOnly,
            boolean districtWide,
            Set<Long> schoolIds) {

        public DeskAccess {
            schoolIds = schoolIds == null ? Set.of() : Set.copyOf(schoolIds);
        }

        public static DeskAccess denied(boolean moduleEnabled) {
            return new DeskAccess(
                    moduleEnabled, false, false, false, false, false, false,
                    false, false, false, false, false, false, false, Set.of());
        }

        public boolean hasAnyAssetWorkspaceAccess() {
            return moduleEnabled && (canDesk || canKioskScan || canManageCatalog
                    || canManageRepairs || canWithdrawalClearance || canMdmSync || canManageSettings);
        }

        public boolean allowsSchool(Long schoolId) {
            if (!moduleEnabled) {
                return false;
            }
            if (districtWide) {
                return true;
            }
            return schoolId != null && schoolIds.contains(schoolId);
        }
    }

    public record StudentAccess(
            boolean moduleEnabled,
            boolean canViewStudentAssets,
            boolean canManageActions,
            boolean blockedByReachNone) {}

    public boolean isModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'assets'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    public DeskAccess deskAccessFor(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0) {
            return DeskAccess.denied(false);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record Row(Long schoolId, String reach, String perm) {}
        List<Row> rows = jdbc.sql("""
                        SELECT ura.school_id, r.reach, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key LIKE N'assets.%'
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    boolean wasNull = rs.wasNull();
                    return new Row(wasNull ? null : s, rs.getString("reach"), rs.getString("permission_key"));
                })
                .list();

        if (rows.isEmpty()) {
            return DeskAccess.denied(true);
        }

        boolean desk = false, kiosk = false, catalog = false, repairs = false, damage = false;
        boolean viewStudent = false, withdrawal = false, notices = false, mdmSync = false;
        boolean mdmActions = false, settings = false;
        boolean districtWide = false;
        boolean hasAnyNonNoneReach = false;
        Set<Long> schools = new LinkedHashSet<>();

        for (Row row : rows) {
            switch (row.perm()) {
                case "assets.desk" -> desk = true;
                case "assets.kiosk_scan" -> kiosk = true;
                case "assets.catalog_manage" -> catalog = true;
                case "assets.repairs_manage" -> repairs = true;
                case "assets.damage_assess" -> damage = true;
                case "assets.view_student" -> viewStudent = true;
                case "assets.withdrawal_clearance" -> withdrawal = true;
                case "assets.notices_send" -> notices = true;
                case "assets.mdm_sync" -> mdmSync = true;
                case "assets.mdm_device_actions" -> mdmActions = true;
                case "assets.settings_manage" -> settings = true;
                default -> { /* ignore */ }
            }
            if (row.schoolId() == null) {
                districtWide = true;
            } else {
                schools.add(row.schoolId());
            }
            if (!"none".equals(row.reach())) {
                hasAnyNonNoneReach = true;
            }
        }

        // Also check whether the user has any other active non-'none' role assignment (dual-role user).
        if (!hasAnyNonNoneReach) {
            Integer nonNoneCount = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.user_role_assignments AS ura
                            JOIN dbo.roles AS r ON r.id = ura.role_id
                            WHERE ura.user_id = ?
                              AND ura.active = 1
                              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                              AND r.reach <> N'none'
                            """)
                    .param(userId)
                    .query(Integer.class)
                    .optional()
                    .orElse(0);
            hasAnyNonNoneReach = nonNoneCount > 0;
        }

        return new DeskAccess(
                true, desk, kiosk, catalog, repairs, damage, viewStudent, withdrawal,
                notices, mdmSync, mdmActions, settings, !hasAnyNonNoneReach,
                districtWide, schools);
    }

    /**
     * Evaluates access for the Student Record {@code Assets} pivot ({@code /students/{id}/assets}).
     * Roles with {@code reach = 'none'} ({@code it_technician}, {@code media_specialist}) are unconditionally
     * denied here because {@code StudentScopeService.canView} returns false for {@code reach = 'none'}.
     */
    public StudentAccess studentTabAccessFor(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0 || studentId <= 0) {
            return new StudentAccess(false, false, false, false);
        }
        DeskAccess desk = deskAccessFor(ds, userId);
        if (desk.reachNoneOnly()) {
            return new StudentAccess(true, false, false, true);
        }
        boolean canViewRecord = studentScope.canView(ds, userId, studentId);
        boolean canViewAssets = canViewRecord && desk.canViewStudent();
        boolean canManage = canViewAssets && (desk.canKioskScan() || desk.canWithdrawalClearance());
        return new StudentAccess(true, canViewAssets, canManage, false);
    }

    public DeskAccess requireDeskAccess(DataSource ds, long userId) {
        DeskAccess access = deskAccessFor(ds, userId);
        if (!access.moduleEnabled() || !access.hasAnyAssetWorkspaceAccess()) {
            throw new SecurityException("Not authorized to open the Assets workspace.");
        }
        return access;
    }

    public DeskAccess requireKioskAccess(DataSource ds, long userId) {
        DeskAccess access = deskAccessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canKioskScan()) {
            throw new SecurityException("Not authorized to operate the Barcode Kiosk.");
        }
        return access;
    }

    public DeskAccess requireCatalogManage(DataSource ds, long userId) {
        DeskAccess access = deskAccessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canManageCatalog()) {
            throw new SecurityException("Not authorized to manage the asset catalog.");
        }
        return access;
    }

    public DeskAccess requireWithdrawalClearance(DataSource ds, long userId) {
        DeskAccess access = deskAccessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canWithdrawalClearance()) {
            throw new SecurityException("Not authorized to manage withdrawal equipment clearances.");
        }
        return access;
    }

    public DeskAccess requireSettingsManage(DataSource ds, long userId) {
        DeskAccess access = deskAccessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canManageSettings()) {
            throw new SecurityException("Not authorized to manage district asset settings.");
        }
        return access;
    }

    public DeskAccess requireMdmDeviceActions(DataSource ds, long userId) {
        DeskAccess access = deskAccessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canMdmDeviceActions()) {
            throw new SecurityException("Not authorized to execute lost or stolen device actions.");
        }
        return access;
    }

    public DeskAccess requireDamageAssess(DataSource ds, long userId) {
        DeskAccess access = deskAccessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canAssessDamage()) {
            throw new SecurityException("Not authorized to assess asset damage charges.");
        }
        return access;
    }

    public DeskAccess requireRepairsManage(DataSource ds, long userId) {
        DeskAccess access = deskAccessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canManageRepairs()) {
            throw new SecurityException("Not authorized to manage asset repair tickets.");
        }
        return access;
    }

    public DeskAccess requireMdmSync(DataSource ds, long userId) {
        DeskAccess access = deskAccessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canMdmSync()) {
            throw new SecurityException("Not authorized to manage MDM and directory sync.");
        }
        return access;
    }
}
