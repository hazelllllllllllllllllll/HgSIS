package org.hydrogen.domain.crdc;

import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.domain.crdc.CrdcModels.CrdcAccessDeniedException;
import org.hydrogen.domain.crdc.CrdcModels.CrdcAccessScope;
import org.hydrogen.domain.crdc.CrdcModels.SchoolOption;
import org.hydrogen.domain.crdc.CrdcModels.SchoolYearOption;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * RBAC scope evaluator for Biennial Federal CRDC reporting ({@code V091}).
 *
 * <p>Evaluates {@code crdc.view} (view runs and suppressed previews) and {@code crdc.manage}
 * (generate/finalize CRDC snapshots, inspect raw-vs-suppressed previews, and export SHA-256 CSV ZIP packs)
 * across active users and active role assignments. Roles with {@code reach = 'none'} are denied.
 */
public class CrdcAccessService {

    public static final String PERM_VIEW = CrdcModels.PERM_VIEW;
    public static final String PERM_MANAGE = CrdcModels.PERM_MANAGE;

    public CrdcAccessScope accessFor(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return CrdcAccessScope.none();
        }

        record Row(Long schoolId, String reach, String permissionKey) {}
        List<Row> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT ura.school_id, r.reach, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u
                          ON u.id = ura.user_id
                         AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (N'crdc.view', N'crdc.manage')
                        """)
                .param(actorUserId)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    boolean wasNull = rs.wasNull();
                    return new Row(wasNull ? null : schoolId, rs.getString("reach"), rs.getString("permission_key"));
                })
                .list();

        boolean districtWideView = false;
        boolean districtWideManage = false;
        Set<Long> viewableSchools = new LinkedHashSet<>();
        Set<Long> manageableSchools = new LinkedHashSet<>();

        for (Row row : rows) {
            if (row.reach() != null && "none".equalsIgnoreCase(row.reach().trim())) {
                continue;
            }
            if (PERM_MANAGE.equalsIgnoreCase(row.permissionKey())) {
                if (row.schoolId() == null) {
                    districtWideManage = true;
                    districtWideView = true;
                } else {
                    manageableSchools.add(row.schoolId());
                    viewableSchools.add(row.schoolId());
                }
            } else if (PERM_VIEW.equalsIgnoreCase(row.permissionKey())) {
                if (row.schoolId() == null) {
                    districtWideView = true;
                } else {
                    viewableSchools.add(row.schoolId());
                }
            }
        }

        boolean canView = districtWideView || !viewableSchools.isEmpty();
        boolean canManage = districtWideManage || !manageableSchools.isEmpty();
        return new CrdcAccessScope(
                canView,
                canManage,
                districtWideView,
                Set.copyOf(viewableSchools),
                districtWideManage,
                Set.copyOf(manageableSchools));
    }

    public CrdcAccessScope requireAnyView(DataSource ds, long actorUserId) {
        CrdcAccessScope scope = accessFor(ds, actorUserId);
        if (!scope.canView()) {
            throw new CrdcAccessDeniedException("Not authorized to view CRDC reporting runs.");
        }
        return scope;
    }

    public CrdcAccessScope requireView(DataSource ds, long actorUserId, Long schoolId) {
        CrdcAccessScope scope = accessFor(ds, actorUserId);
        if (!scope.canViewScope(schoolId)) {
            throw new CrdcAccessDeniedException(schoolId == null
                    ? "District-wide CRDC viewing permission is required."
                    : "School #" + schoolId + " is outside your authorized CRDC view scope.");
        }
        return scope;
    }

    public CrdcAccessScope requireManage(DataSource ds, long actorUserId, Long schoolId) {
        CrdcAccessScope scope = accessFor(ds, actorUserId);
        if (!scope.canManageScope(schoolId)) {
            throw new CrdcAccessDeniedException(schoolId == null
                    ? "District-wide CRDC management permission (crdc.manage) is required."
                    : "CRDC management permission (crdc.manage) is required for school #" + schoolId + ".");
        }
        return scope;
    }

    public CrdcAccessScope requireRawPreview(DataSource ds, long actorUserId, Long schoolId) {
        CrdcAccessScope scope = accessFor(ds, actorUserId);
        if (!scope.canViewRawCounts(schoolId)) {
            throw new CrdcAccessDeniedException(
                    "Unsuppressed CRDC raw preview requires crdc.manage permission for this scope.");
        }
        return scope;
    }

    public List<SchoolOption> listAccessibleSchools(DataSource ds, CrdcAccessScope scope) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(scope, "scope");
        if (!scope.canView()) {
            return List.of();
        }
        if (scope.districtWideView()) {
            return JdbcClient.create(ds)
                    .sql("SELECT id, name FROM dbo.schools ORDER BY name ASC, id ASC")
                    .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("name")))
                    .list();
        }
        if (scope.viewableSchoolIds().isEmpty()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>(scope.viewableSchoolIds());
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(", "));
        return JdbcClient.create(ds)
                .sql("SELECT id, name FROM dbo.schools WHERE id IN (" + placeholders + ") ORDER BY name ASC, id ASC")
                .params(ids)
                .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("name")))
                .list();
    }

    public List<SchoolYearOption> listSchoolYears(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, name, starts_on, ends_on, is_current
                        FROM dbo.school_years
                        ORDER BY is_current DESC, starts_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        toLocalDate(rs.getDate("starts_on")),
                        toLocalDate(rs.getDate("ends_on")),
                        rs.getBoolean("is_current")))
                .list();
    }

    private static LocalDate toLocalDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }
}
