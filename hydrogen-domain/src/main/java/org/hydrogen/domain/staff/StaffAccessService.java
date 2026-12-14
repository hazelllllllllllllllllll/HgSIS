package org.hydrogen.domain.staff;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Authorization and building-scope evaluator for Track 1B ({@code V041}):
 * {@code staff.directory_view}, {@code staff.credentials_manage}, and {@code portals.invitations_manage}.
 *
 * <p>Reads active, non-expired {@code dbo.user_role_assignments} joined to active {@code dbo.users} and
 * {@code dbo.role_permissions}. District-wide assignments ({@code school_id IS NULL}) cover all buildings;
 * building-scoped assignments cover only their assigned school IDs.
 */
public final class StaffAccessService {

    public static final String PERM_DIRECTORY_VIEW = "staff.directory_view";
    public static final String PERM_CREDENTIALS_MANAGE = "staff.credentials_manage";
    public static final String PERM_INVITATIONS_MANAGE = "portals.invitations_manage";
    public static final String PERM_LEGACY_STAFF_MANAGE = "staff.manage";

    /** Resolved school scope for a permission check. */
    public record StaffScope(boolean districtWide, Set<Long> schoolIds) {

        public static final StaffScope NONE = new StaffScope(false, Set.of());

        public StaffScope {
            schoolIds = Set.copyOf(Objects.requireNonNull(schoolIds, "schoolIds"));
        }

        public boolean hasAccess() {
            return districtWide || !schoolIds.isEmpty();
        }

        public boolean covers(Long schoolId) {
            if (districtWide) {
                return true;
            }
            return schoolId != null && schoolIds.contains(schoolId);
        }

        public StaffScope merge(StaffScope other) {
            if (other == null || !other.hasAccess()) {
                return this;
            }
            if (!hasAccess()) {
                return other;
            }
            if (districtWide || other.districtWide()) {
                return new StaffScope(true, Set.of());
            }
            Set<Long> merged = new LinkedHashSet<>(schoolIds);
            merged.addAll(other.schoolIds());
            return new StaffScope(false, merged);
        }
    }

    /** Consolidated permissions snapshot for the staff directory and portal invitation UI. */
    public record StaffPermissions(
            StaffScope directoryView,
            StaffScope credentialsManage,
            StaffScope invitationsManage) {

        public boolean canViewDirectory() {
            return directoryView.hasAccess() || credentialsManage.hasAccess();
        }

        public boolean canManageCredentials() {
            return credentialsManage.hasAccess();
        }

        public boolean canManageInvitations() {
            return invitationsManage.hasAccess();
        }

        public StaffScope effectiveDirectoryScope() {
            return directoryView.merge(credentialsManage);
        }
    }

    public StaffPermissions evaluate(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return new StaffPermissions(StaffScope.NONE, StaffScope.NONE, StaffScope.NONE);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        StaffScope view = scopeFor(jdbc, actorUserId, Set.of(PERM_DIRECTORY_VIEW, PERM_CREDENTIALS_MANAGE, PERM_LEGACY_STAFF_MANAGE));
        StaffScope manage = scopeFor(jdbc, actorUserId, Set.of(PERM_CREDENTIALS_MANAGE));
        StaffScope invites = scopeFor(jdbc, actorUserId, Set.of(PERM_INVITATIONS_MANAGE));
        return new StaffPermissions(view, manage, invites);
    }

    public StaffScope requireDirectoryView(DataSource ds, long actorUserId) {
        StaffPermissions perms = evaluate(ds, actorUserId);
        StaffScope scope = perms.effectiveDirectoryScope();
        if (!scope.hasAccess()) {
            throw new StaffAccessDeniedException("You do not have permission to view the staff directory.");
        }
        return scope;
    }

    public StaffScope requireCredentialsManage(DataSource ds, long actorUserId, Long targetSchoolId) {
        StaffPermissions perms = evaluate(ds, actorUserId);
        StaffScope scope = perms.credentialsManage();
        if (!scope.hasAccess()) {
            throw new StaffAccessDeniedException("You do not have permission to manage staff profiles, PICs, or REP assignments.");
        }
        if (targetSchoolId == null) {
            if (!scope.districtWide()) {
                throw new StaffAccessDeniedException("District-wide staff management permission is required for unassigned staff.");
            }
        } else if (!scope.covers(targetSchoolId)) {
            throw new StaffAccessDeniedException("You do not have staff management scope for the selected school.");
        }
        return scope;
    }

    public StaffScope requireInvitationsManage(DataSource ds, long actorUserId, Long targetSchoolId) {
        StaffPermissions perms = evaluate(ds, actorUserId);
        StaffScope scope = perms.invitationsManage();
        if (!scope.hasAccess()) {
            throw new StaffAccessDeniedException("You do not have permission to manage guardian portal invitations.");
        }
        if (targetSchoolId != null && !scope.covers(targetSchoolId)) {
            throw new StaffAccessDeniedException("You do not have guardian invitation scope for the selected school.");
        }
        return scope;
    }

    private static StaffScope scopeFor(JdbcClient jdbc, long userId, Set<String> permissionKeys) {
        if (permissionKeys.isEmpty()) {
            return StaffScope.NONE;
        }
        String placeholders = String.join(", ", permissionKeys.stream().map(k -> "?").toList());
        String sql = """
                SELECT ura.school_id
                FROM dbo.user_role_assignments AS ura
                JOIN dbo.roles AS r ON r.id = ura.role_id
                JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND rp.permission_key IN (""" + placeholders + ")";

        var spec = jdbc.sql(sql).param(userId);
        for (String key : permissionKeys) {
            spec = spec.param(key);
        }
        boolean[] districtWide = {false};
        Set<Long> schools = new LinkedHashSet<>();
        spec.query((rs, n) -> {
            long sid = rs.getLong("school_id");
            if (rs.wasNull()) {
                districtWide[0] = true;
            } else {
                schools.add(sid);
            }
            return null;
        }).list();

        if (districtWide[0]) {
            return new StaffScope(true, Set.of());
        }
        return schools.isEmpty() ? StaffScope.NONE : new StaffScope(false, schools);
    }
}
