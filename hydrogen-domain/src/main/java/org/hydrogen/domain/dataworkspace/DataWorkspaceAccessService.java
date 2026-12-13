package org.hydrogen.domain.dataworkspace;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Checks whether an active user may open the Data Workspace and share saved queries district-wide.
 *
 * <p>Recognizes the V004 built-in {@code data.query} permission as well as the reporting aliases
 * {@code reports.sql_workspace} and {@code reports.view}, and honors the district's {@code data_workspace}
 * module switch.
 */
public class DataWorkspaceAccessService {

    public static final String MODULE_KEY = "data_workspace";
    public static final String PERM_DATA_QUERY = "data.query";
    public static final String PERM_REPORTS_SQL_WORKSPACE = "reports.sql_workspace";
    public static final String PERM_REPORTS_VIEW = "reports.view";
    public static final String PERM_SHARE_DISTRICT = "data.share_district";

    private static final Set<String> WORKSPACE_PERMISSIONS =
            Set.of(PERM_DATA_QUERY, PERM_REPORTS_SQL_WORKSPACE, PERM_REPORTS_VIEW);

    public DataWorkspaceAccess accessOf(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return DataWorkspaceAccess.DENIED;
        }
        JdbcClient jdbc = JdbcClient.create(ds);

        Boolean moduleEnabled = jdbc.sql("""
                        SELECT enabled
                        FROM dbo.district_modules
                        WHERE module_key = ?""")
                .param(MODULE_KEY)
                .query(Boolean.class)
                .optional()
                .orElse(Boolean.TRUE);
        if (!Boolean.TRUE.equals(moduleEnabled)) {
            return DataWorkspaceAccess.DENIED;
        }

        List<GrantRow> grants = jdbc.sql("""
                        SELECT ura.school_id, sc.name AS school_name, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        LEFT JOIN dbo.schools AS sc ON sc.id = ura.school_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND rp.permission_key IN (N'data.query', N'reports.sql_workspace', N'reports.view', N'data.share_district')
                        ORDER BY sc.name, ura.school_id""")
                .param(userId)
                .query((rs, rowNum) -> {
                    long rawSchool = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : rawSchool;
                    return new GrantRow(schoolId, rs.getString("school_name"), rs.getString("permission_key"));
                })
                .list();

        boolean canUse = false;
        boolean canShare = false;
        boolean districtWide = false;
        Set<Long> schoolIds = new LinkedHashSet<>();
        Set<String> schoolNames = new LinkedHashSet<>();

        for (GrantRow row : grants) {
            String perm = row.permissionKey();
            if (WORKSPACE_PERMISSIONS.contains(perm)) {
                canUse = true;
                if (row.schoolId() == null) {
                    districtWide = true;
                } else {
                    schoolIds.add(row.schoolId());
                    if (row.schoolName() != null && !row.schoolName().isBlank()) {
                        schoolNames.add(row.schoolName());
                    }
                }
            } else if (PERM_SHARE_DISTRICT.equals(perm)) {
                canShare = true;
            }
        }

        if (!canUse) {
            return DataWorkspaceAccess.DENIED;
        }
        return new DataWorkspaceAccess(true, canShare, districtWide, schoolIds, new ArrayList<>(schoolNames));
    }

    private record GrantRow(Long schoolId, String schoolName, String permissionKey) {}
}
