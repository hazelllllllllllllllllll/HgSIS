package org.hydrogen.domain.roles;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;

/**
 * SQL for roles, their permissions and their assignments in one district's database.
 *
 * <p>Stateless: every method takes the {@link JdbcClient} of the connection to use, so the same code serves
 * a plain read on a pool and a write inside {@link RoleService}'s transaction on one audited connection.
 */
@Component
public class RoleRepository {

    private static final String ROLE_COLUMNS = """
            r.id, r.role_key, r.name, r.description, r.built_in, r.reach, r.scope_rule, r.assignable_by,
            r.edited_at, r.row_version""";

    // ---- catalog and roles ---------------------------------------------------------------------------

    public PermissionCatalog catalog(JdbcClient jdbc) {
        return new PermissionCatalog(jdbc.sql(
                        "SELECT permission_key, area, label, description, sensitive, sort_order "
                                + "FROM dbo.permissions ORDER BY sort_order")
                .query((rs, n) -> new PermissionDef(rs.getString("permission_key"), rs.getString("area"),
                        rs.getString("label"), rs.getString("description"), rs.getBoolean("sensitive"),
                        rs.getInt("sort_order")))
                .list());
    }

    public Optional<Role> findById(JdbcClient jdbc, long id) {
        return find(jdbc, "WHERE r.id = ?", id);
    }

    public Optional<Role> findByKey(JdbcClient jdbc, String key) {
        return find(jdbc, "WHERE r.role_key = ?", key);
    }

    private Optional<Role> find(JdbcClient jdbc, String where, Object param) {
        Optional<Role> bare = jdbc.sql("SELECT " + ROLE_COLUMNS + " FROM dbo.roles r " + where)
                .param(param)
                .query((rs, n) -> toRole(rs, Set.of()))
                .optional();
        return bare.map(role -> withPermissions(role, permissionsOf(jdbc, role.id())));
    }

    /** Every role, built-ins first, then by name, with its permissions. */
    public List<Role> listRoles(JdbcClient jdbc) {
        Map<Long, Set<String>> permissions = new HashMap<>();
        jdbc.sql("SELECT role_id, permission_key FROM dbo.role_permissions")
                .query((rs, n) -> Map.entry(rs.getLong(1), rs.getString(2)))
                .list()
                .forEach(e -> permissions.computeIfAbsent(e.getKey(), k -> new TreeSet<>()).add(e.getValue()));
        return jdbc.sql("SELECT " + ROLE_COLUMNS + " FROM dbo.roles r ORDER BY r.built_in DESC, r.name")
                .query((rs, n) -> toRole(rs, permissions.getOrDefault(rs.getLong("id"), Set.of())))
                .list();
    }

    /** Every role with the number of active assignments that hold it. */
    public List<RoleSummary> summaries(JdbcClient jdbc) {
        Map<Long, Integer> counts = new HashMap<>();
        jdbc.sql("SELECT role_id, COUNT(*) FROM dbo.user_role_assignments WHERE active = 1 GROUP BY role_id")
                .query((rs, n) -> Map.entry(rs.getLong(1), rs.getInt(2)))
                .list()
                .forEach(e -> counts.put(e.getKey(), e.getValue()));
        return listRoles(jdbc).stream().map(r -> new RoleSummary(r, counts.getOrDefault(r.id(), 0))).toList();
    }

    public Set<String> permissionsOf(JdbcClient jdbc, long roleId) {
        return new TreeSet<>(jdbc.sql("SELECT permission_key FROM dbo.role_permissions WHERE role_id = ?")
                .param(roleId).query(String.class).list());
    }

    public boolean roleKeyExists(JdbcClient jdbc, String key) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.roles WHERE role_key = ?").param(key).query(Integer.class).single() > 0;
    }

    /** Inserts a custom role (never built in) and returns its id. */
    public long insertRole(
            JdbcClient jdbc, String key, String name, String description, RoleReach reach, ScopeRule scopeRule,
            AssignableBy assignableBy, long createdByUserId) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("""
                        INSERT INTO dbo.roles (role_key, name, description, built_in, reach, scope_rule, assignable_by,
                                               created_by_user_id)
                        VALUES (?, ?, ?, 0, ?, ?, ?, ?)""")
                .params(key, name, description, reach.dbValue(), scopeRule.dbValue(), assignableBy.dbValue(),
                        createdByUserId)
                .update(keys);
        return Objects.requireNonNull(keys.getKey()).longValue();
    }

    public void insertPermissions(JdbcClient jdbc, long roleId, Set<String> keys) {
        for (String key : keys) {
            jdbc.sql("INSERT INTO dbo.role_permissions (role_id, permission_key) VALUES (?, ?)")
                    .params(roleId, key).update();
        }
    }

    public void deletePermissions(JdbcClient jdbc, long roleId, Set<String> keys) {
        for (String key : keys) {
            jdbc.sql("DELETE FROM dbo.role_permissions WHERE role_id = ? AND permission_key = ?")
                    .params(roleId, key).update();
        }
    }

    /**
     * Sets a role's reach and stamps it as changed (and as edited, for a built-in role), only if its row
     * version is still {@code expectedVersion} (any version when that is null). Returns false if not.
     */
    public boolean updateReach(JdbcClient jdbc, long roleId, RoleReach reach, byte[] expectedVersion) {
        String sql = "UPDATE dbo.roles SET reach = ?, "
                + "edited_at = CASE WHEN built_in = 1 THEN SYSUTCDATETIME() ELSE edited_at END, "
                + "updated_at = SYSUTCDATETIME() WHERE id = ?";
        int rows = expectedVersion == null
                ? jdbc.sql(sql).params(reach.dbValue(), roleId).update()
                : jdbc.sql(sql + " AND row_version = ?").params(reach.dbValue(), roleId, expectedVersion).update();
        return rows == 1;
    }

    // ---- people and schools -----------------------------------------------------------------------------

    public OptionalLong findUserIdByEmail(JdbcClient jdbc, String email) {
        return jdbc.sql("SELECT id FROM dbo.users WHERE email = ?").param(email).query(Long.class).optional()
                .map(OptionalLong::of).orElseGet(OptionalLong::empty);
    }

    public boolean userExists(JdbcClient jdbc, long userId) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE id = ?").param(userId).query(Integer.class).single() > 0;
    }

    public boolean schoolExists(JdbcClient jdbc, long schoolId) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.schools WHERE id = ?").param(schoolId).query(Integer.class).single() > 0;
    }

    public List<SchoolRef> schools(JdbcClient jdbc) {
        return jdbc.sql("SELECT id, name FROM dbo.schools ORDER BY name")
                .query((rs, n) -> new SchoolRef(rs.getLong("id"), rs.getString("name"))).list();
    }

    // ---- access and assignments ---------------------------------------------------------------------------

    /** The person's active assignments, each with its role's reach and permissions. */
    public Access accessOf(JdbcClient jdbc, long userId) {
        Map<Long, Access.Grant> grants = new LinkedHashMap<>();
        Map<Long, Set<String>> permissions = new HashMap<>();
        jdbc.sql("""
                        SELECT a.id, a.school_id, r.reach, rp.permission_key
                        FROM dbo.user_role_assignments a
                        JOIN dbo.roles r ON r.id = a.role_id
                        LEFT JOIN dbo.role_permissions rp ON rp.role_id = r.id
                        WHERE a.user_id = ? AND a.active = 1
                        ORDER BY a.id""")
                .param(userId)
                .query(rs -> {
                    long id = rs.getLong("id");
                    long school = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : school;
                    Set<String> keys = permissions.computeIfAbsent(id, k -> new TreeSet<>());
                    String key = rs.getString("permission_key");
                    if (key != null) {
                        keys.add(key);
                    }
                    grants.putIfAbsent(id, new Access.Grant(id, schoolId, RoleReach.fromDb(rs.getString("reach")), keys));
                });
        return new Access(new ArrayList<>(grants.values()));
    }

    /** The assignment, for ending it. Present only while it is active. */
    public record ActiveAssignment(
            long id, long userId, long roleId, String roleKey, AssignableBy assignableBy, Long schoolId,
            boolean fromSync) {}

    public Optional<ActiveAssignment> findActiveAssignment(JdbcClient jdbc, long assignmentId) {
        return jdbc.sql("""
                        SELECT a.id, a.user_id, a.role_id, r.role_key, r.assignable_by, a.school_id, a.from_sync
                        FROM dbo.user_role_assignments a JOIN dbo.roles r ON r.id = a.role_id
                        WHERE a.id = ? AND a.active = 1""")
                .param(assignmentId)
                .query((rs, n) -> {
                    long school = rs.getLong("school_id");
                    return new ActiveAssignment(rs.getLong("id"), rs.getLong("user_id"), rs.getLong("role_id"),
                            rs.getString("role_key"), AssignableBy.fromDb(rs.getString("assignable_by")),
                            rs.wasNull() ? null : school, rs.getBoolean("from_sync"));
                })
                .optional();
    }

    public List<RoleAssignment> activeAssignmentsOfRole(JdbcClient jdbc, long roleId) {
        return jdbc.sql("""
                        SELECT a.id, a.user_id, u.display_name, u.email, a.role_id, a.school_id, s.name AS school_name,
                               a.from_sync
                        FROM dbo.user_role_assignments a
                        JOIN dbo.users u ON u.id = a.user_id
                        LEFT JOIN dbo.schools s ON s.id = a.school_id
                        WHERE a.role_id = ? AND a.active = 1
                        ORDER BY u.display_name, a.id""")
                .param(roleId)
                .query((rs, n) -> {
                    long school = rs.getLong("school_id");
                    return new RoleAssignment(rs.getLong("id"), rs.getLong("user_id"), rs.getString("display_name"),
                            rs.getString("email"), rs.getLong("role_id"), rs.wasNull() ? null : school,
                            rs.getString("school_name"), rs.getBoolean("from_sync"));
                })
                .list();
    }

    /** Inserts an active assignment; a duplicate active one raises {@code DuplicateKeyException}. */
    public long insertAssignment(JdbcClient jdbc, long userId, long roleId, Long schoolId, long createdByUserId) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, created_by_user_id) "
                        + "VALUES (?, ?, ?, ?)")
                .params(userId, roleId, schoolId, createdByUserId)
                .update(keys);
        return Objects.requireNonNull(keys.getKey()).longValue();
    }

    public boolean endAssignment(JdbcClient jdbc, long assignmentId) {
        return jdbc.sql("UPDATE dbo.user_role_assignments SET active = 0, ended_at = SYSUTCDATETIME(), "
                        + "updated_at = SYSUTCDATETIME() WHERE id = ? AND active = 1")
                .param(assignmentId).update() == 1;
    }

    /**
     * Takes a lock on the District admin role row that is held until the transaction ends, so two people
     * ending the last two District admin assignments at once cannot both pass the check.
     */
    public void lockDistrictAdminRole(JdbcClient jdbc) {
        jdbc.sql("SELECT id FROM dbo.roles WITH (UPDLOCK, HOLDLOCK) WHERE role_key = N'district_admin'")
                .query(Long.class).list();
    }

    /** Active District admin assignments other than {@code exceptAssignmentId}. */
    public int otherActiveDistrictAdmins(JdbcClient jdbc, long exceptAssignmentId) {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.user_role_assignments a JOIN dbo.roles r ON r.id = a.role_id
                        WHERE r.role_key = N'district_admin' AND a.active = 1 AND a.id <> ?""")
                .param(exceptAssignmentId).query(Integer.class).single();
    }

    // ---- row mapping -------------------------------------------------------------------------------------

    private static Role toRole(ResultSet rs, Set<String> permissions) throws SQLException {
        Timestamp edited = rs.getTimestamp("edited_at");
        LocalDateTime editedAt = edited == null ? null : edited.toLocalDateTime();
        return new Role(rs.getLong("id"), rs.getString("role_key"), rs.getString("name"), rs.getString("description"),
                rs.getBoolean("built_in"), RoleReach.fromDb(rs.getString("reach")),
                ScopeRule.fromDb(rs.getString("scope_rule")), AssignableBy.fromDb(rs.getString("assignable_by")),
                editedAt, rs.getBytes("row_version"), permissions);
    }

    private static Role withPermissions(Role role, Set<String> permissions) {
        return new Role(role.id(), role.key(), role.name(), role.description(), role.builtIn(), role.reach(),
                role.scopeRule(), role.assignableBy(), role.editedAt(), role.rowVersion(), permissions);
    }
}
