package org.hydrogen.domain.roles;

import java.sql.SQLException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Component;

/**
 * Creating roles, editing what they allow, and giving them to people or taking them away.
 *
 * <p>The caller picks the district by passing that district's {@link DataSource}; the service holds no
 * tenant state. Every write runs in one transaction on a connection that names the acting person to the
 * audit triggers ({@link ActorContextConnection}), so {@code record_changes} shows who gave or ended a role.
 *
 * <p>The rules, in the order they are checked:
 * <ul>
 *   <li><b>Who may act.</b> Assigning needs {@code staff.manage} at the school (or being a district admin);
 *       creating and editing roles needs {@code roles.edit} district-wide.
 *   <li><b>A district admin</b> is anyone who holds {@code district.settings}. A district admin may assign any
 *       role, and create or edit a role with any permissions and reach.
 *   <li><b>Everyone else</b> may assign only a role that school admins may assign, and never one that holds a
 *       permission they lack at that school or reaches more students than they do there
 *       ({@link PrivilegeEscalationException}). When they create or edit a role, only what they add or widen
 *       is checked the same way.
 *   <li>The role's scope rule, the District admin role's locked permissions and reach, the last District admin
 *       assignment, and assignments synced from the roster provider are protected for everyone.
 * </ul>
 */
@Component
public class RoleService {

    private static final int MAX_NAME_LENGTH = 100;
    private static final int MAX_DESCRIPTION_LENGTH = 1000;
    private static final int MAX_KEY_BASE_LENGTH = 50;
    private static final String DISTRICT_ADMIN_KEY = "district_admin";

    /** What a new custom role is made of. {@code assignableBy} defaults to district admins only when null. */
    public record NewRole(
            String name, String description, RoleReach reach, ScopeRule scopeRule, AssignableBy assignableBy,
            Set<String> permissions) {}

    private final RoleRepository repository;

    public RoleService(RoleRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    // ---- reading ------------------------------------------------------------------------------------

    public PermissionCatalog catalog(DataSource ds) {
        return repository.catalog(JdbcClient.create(ds));
    }

    public List<RoleSummary> summaries(DataSource ds) {
        return repository.summaries(JdbcClient.create(ds));
    }

    public Optional<Role> findRole(DataSource ds, long roleId) {
        return repository.findById(JdbcClient.create(ds), roleId);
    }

    public List<RoleAssignment> assignmentsOf(DataSource ds, long roleId) {
        return repository.activeAssignmentsOfRole(JdbcClient.create(ds), roleId);
    }

    public List<SchoolRef> schools(DataSource ds) {
        return repository.schools(JdbcClient.create(ds));
    }

    public Access accessOf(DataSource ds, long userId) {
        return repository.accessOf(JdbcClient.create(ds), userId);
    }

    public OptionalLong findUserIdByEmail(DataSource ds, String email) {
        return email == null || email.isBlank()
                ? OptionalLong.empty()
                : repository.findUserIdByEmail(JdbcClient.create(ds), email.trim());
    }

    /** True when the person may open the role pages: they can edit roles, assign them, or are a district admin. */
    public boolean mayAdministerRoles(DataSource ds, long userId) {
        Access access = accessOf(ds, userId);
        return access.isDistrictAdmin() || access.has(PermissionCatalog.ROLES_EDIT, null)
                || access.grants().stream().anyMatch(g -> g.permissions().contains(PermissionCatalog.STAFF_MANAGE));
    }

    /** True when the person may create and edit roles. */
    public boolean mayEditRoles(DataSource ds, long userId) {
        return accessOf(ds, userId).has(PermissionCatalog.ROLES_EDIT, null);
    }

    // ---- creating and editing roles ------------------------------------------------------------------

    /** Creates a custom role. Needs {@code roles.edit} district-wide. */
    public Role createRole(DataSource ds, long actorUserId, NewRole spec) {
        Objects.requireNonNull(spec, "spec");
        return inTransaction(ds, actorUserId, jdbc -> {
            Access actor = repository.accessOf(jdbc, actorUserId);
            requireRoleEditor(actor);

            String name = cleanName(spec.name());
            String description = cleanDescription(spec.description());
            RoleReach reach = Objects.requireNonNull(spec.reach(), "reach");
            ScopeRule scopeRule = spec.scopeRule() == null ? ScopeRule.EITHER : spec.scopeRule();
            AssignableBy assignableBy = spec.assignableBy() == null ? AssignableBy.DISTRICT_ADMINS : spec.assignableBy();
            Set<String> permissions = validPermissions(repository.catalog(jdbc), spec.permissions());

            requireNotBeyondEditor(actor, "create", permissions, reach, null, Set.of());

            long id;
            try {
                id = repository.insertRole(jdbc, uniqueKey(jdbc, name), name, description, reach, scopeRule,
                        assignableBy, actorUserId);
            } catch (DuplicateKeyException e) {
                throw new RoleException(RoleException.Kind.NAME_TAKEN,
                        "A role named \"" + name + "\" already exists. Role names are not case-sensitive.");
            }
            repository.insertPermissions(jdbc, id, permissions);
            return repository.findById(jdbc, id).orElseThrow();
        });
    }

    /**
     * Sets a role's reach and permissions. Needs {@code roles.edit} district-wide. The District admin role
     * keeps its reach and its locked permissions. When {@code expectedRowVersion} is not null and the role
     * has changed since, nothing is written ({@link RoleException.Kind#STALE}).
     */
    public Role updateRole(
            DataSource ds, long actorUserId, long roleId, RoleReach reach, Set<String> permissionKeys,
            byte[] expectedRowVersion) {
        Objects.requireNonNull(reach, "reach");
        return inTransaction(ds, actorUserId, jdbc -> {
            Access actor = repository.accessOf(jdbc, actorUserId);
            requireRoleEditor(actor);
            Role role = repository.findById(jdbc, roleId)
                    .orElseThrow(() -> new RoleException(RoleException.Kind.NOT_FOUND, "No such role."));
            Set<String> wanted = validPermissions(repository.catalog(jdbc), permissionKeys);

            if (role.key().equals(DISTRICT_ADMIN_KEY)) {
                if (!actor.isDistrictAdmin()) {
                    throw new RoleException(RoleException.Kind.NOT_ALLOWED,
                            "Only district admins can change the District admin role.");
                }
                if (reach != role.reach()) {
                    throw new RoleException(RoleException.Kind.LOCKED, "The District admin role's reach cannot change.");
                }
                Set<String> missing = new TreeSet<>(PermissionCatalog.LOCKED_ON_DISTRICT_ADMIN);
                missing.removeAll(wanted);
                if (!missing.isEmpty()) {
                    throw new RoleException(RoleException.Kind.LOCKED,
                            "The District admin role always keeps " + String.join(", ", missing) + ".");
                }
            }
            requireNotBeyondEditor(actor, "give", wanted, reach, role.reach(), role.permissions());

            if (!repository.updateReach(jdbc, roleId, reach, expectedRowVersion)) {
                throw new RoleException(RoleException.Kind.STALE,
                        "This role changed while you were editing it. Reload the page and make your change again.");
            }
            Set<String> added = new TreeSet<>(wanted);
            added.removeAll(role.permissions());
            Set<String> removed = new TreeSet<>(role.permissions());
            removed.removeAll(wanted);
            repository.deletePermissions(jdbc, roleId, removed);
            repository.insertPermissions(jdbc, roleId, added);
            return repository.findById(jdbc, roleId).orElseThrow();
        });
    }

    // ---- assigning and ending ---------------------------------------------------------------------------

    /**
     * Gives {@code userId} the role at {@code schoolId} (null = district-wide) and returns the new
     * assignment's id.
     *
     * @throws PrivilegeEscalationException if the actor is not a district admin and the role holds a
     *     permission they lack, or reaches more students than they do, at that school
     */
    public long assignRole(DataSource ds, long actorUserId, long userId, long roleId, Long schoolId) {
        return inTransaction(ds, actorUserId, jdbc -> {
            Access actor = repository.accessOf(jdbc, actorUserId);
            Role role = repository.findById(jdbc, roleId)
                    .orElseThrow(() -> new RoleException(RoleException.Kind.NOT_FOUND, "No such role."));
            boolean districtAdmin = actor.isDistrictAdmin();

            if (!districtAdmin && !actor.has(PermissionCatalog.STAFF_MANAGE, schoolId)) {
                throw new RoleException(RoleException.Kind.NOT_ALLOWED, schoolId == null
                        ? "You can give roles at your own schools, not district-wide."
                        : "You cannot give roles at this school.");
            }
            if (!role.scopeRule().allows(schoolId)) {
                throw new RoleException(RoleException.Kind.SCOPE_RULE, role.name() + " can only be given "
                        + (role.scopeRule() == ScopeRule.SCHOOL_ONLY ? "at a school." : "district-wide."));
            }
            if (!districtAdmin) {
                if (role.assignableBy() != AssignableBy.SCHOOL_ADMINS) {
                    throw new RoleException(RoleException.Kind.NOT_ALLOWED,
                            "Only district admins can give the " + role.name() + " role.");
                }
                // Built-in roles explicitly marked assignable_by = school_admins (Teacher, Attendance clerk,
                // Counselor, Registrar, Case manager, Pupil accountant, School admin) are delegated by the
                // district for school staffing (spec §5.5). Custom roles still require the actor to cover
                // every permission and reach of the role so staff cannot escalate privileges.
                if (!role.builtIn()) {
                    Set<String> missing = new TreeSet<>();
                    for (String permission : role.permissions()) {
                        if (!actor.has(permission, schoolId)) {
                            missing.add(permission);
                        }
                    }
                    boolean reachExceeded = !actor.reachCovers(role.reach(), schoolId);
                    if (!missing.isEmpty() || reachExceeded) {
                        throw escalation("give the " + role.name() + " role", missing, reachExceeded);
                    }
                }
            }
            if (!repository.userExists(jdbc, userId)) {
                throw new RoleException(RoleException.Kind.INVALID, "No such person.");
            }
            if (schoolId != null && !repository.schoolExists(jdbc, schoolId)) {
                throw new RoleException(RoleException.Kind.INVALID, "No such school.");
            }
            try {
                return repository.insertAssignment(jdbc, userId, roleId, schoolId, actorUserId);
            } catch (DuplicateKeyException e) {
                throw new RoleException(RoleException.Kind.DUPLICATE_ASSIGNMENT,
                        "This person already has the " + role.name() + " role there.");
            }
        });
    }

    /**
     * Ends an active assignment (it stays in the history). Refused for the last active District admin
     * assignment and for assignments synced from the roster provider.
     */
    public void endAssignment(DataSource ds, long actorUserId, long assignmentId) {
        inTransaction(ds, actorUserId, jdbc -> {
            RoleRepository.ActiveAssignment assignment = repository.findActiveAssignment(jdbc, assignmentId)
                    .orElseThrow(() -> new RoleException(RoleException.Kind.NOT_FOUND,
                            "That assignment does not exist or has already ended."));
            Access actor = repository.accessOf(jdbc, actorUserId);
            boolean allowed = actor.isDistrictAdmin()
                    || (actor.has(PermissionCatalog.STAFF_MANAGE, assignment.schoolId())
                            && assignment.assignableBy() == AssignableBy.SCHOOL_ADMINS);
            if (!allowed) {
                throw new RoleException(RoleException.Kind.NOT_ALLOWED, "You cannot end this assignment.");
            }
            if (assignment.fromSync()) {
                throw new RoleException(RoleException.Kind.LOCKED,
                        "This assignment comes from the roster provider and cannot be ended here.");
            }
            if (assignment.roleKey().equals(DISTRICT_ADMIN_KEY)) {
                repository.lockDistrictAdminRole(jdbc);
                if (repository.otherActiveDistrictAdmins(jdbc, assignmentId) == 0) {
                    throw new RoleException(RoleException.Kind.LAST_DISTRICT_ADMIN,
                            "This is the last active District admin. Give the role to someone else first.");
                }
            }
            repository.endAssignment(jdbc, assignmentId);
            // Clean up any stale legacy dbo.user_school_scopes rows when the user has no remaining
            // active school-wide (open_enrollments / all_enrollments) role assignment covering that school.
            jdbc.sql("""
                            DELETE uss
                            FROM dbo.user_school_scopes AS uss
                            WHERE uss.user_id = ?
                              AND NOT EXISTS (
                                  SELECT 1
                                  FROM dbo.user_role_assignments AS ura
                                  JOIN dbo.roles AS r ON r.id = ura.role_id
                                  WHERE ura.user_id = uss.user_id
                                    AND ura.active = 1
                                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                    AND r.reach IN (N'open_enrollments', N'all_enrollments')
                                    AND (ura.school_id IS NULL OR ura.school_id = uss.school_id)
                              )""")
                    .param(assignment.userId())
                    .update();
            return null;
        });
    }

    // ---- rules ---------------------------------------------------------------------------------------------

    private static void requireRoleEditor(Access actor) {
        if (!actor.has(PermissionCatalog.ROLES_EDIT, null)) {
            throw new RoleException(RoleException.Kind.NOT_ALLOWED, "You cannot create or change roles.");
        }
    }

    /**
     * For someone who is not a district admin: what they add (permissions not already on the role) must be
     * held district-wide, and a reach they change to must be covered by their own, unless it only narrows the
     * role's current reach. A role is district-wide, so only district-wide holdings count.
     */
    private static void requireNotBeyondEditor(
            Access actor, String verb, Set<String> wanted, RoleReach reach, RoleReach currentReach,
            Set<String> currentPermissions) {
        if (actor.isDistrictAdmin()) {
            return;
        }
        Set<String> missing = new TreeSet<>();
        for (String permission : wanted) {
            if (!currentPermissions.contains(permission) && !actor.has(permission, null)) {
                missing.add(permission);
            }
        }
        boolean reachExceeded = reach != currentReach
                && !(currentReach != null && currentReach.covers(reach))
                && !actor.reachCovers(reach, null);
        if (!missing.isEmpty() || reachExceeded) {
            throw escalation(verb + " a role with that access", missing, reachExceeded);
        }
    }

    private static PrivilegeEscalationException escalation(String what, Set<String> missing, boolean reachExceeded) {
        List<String> parts = new ArrayList<>();
        if (!missing.isEmpty()) {
            parts.add("permissions you do not hold: " + String.join(", ", missing));
        }
        if (reachExceeded) {
            parts.add("a wider reach (which students it covers) than yours");
        }
        return new PrivilegeEscalationException(
                "You cannot " + what + ", because it has " + String.join(" and ", parts) + ".", missing, reachExceeded);
    }

    private static Set<String> validPermissions(PermissionCatalog catalog, Set<String> keys) {
        Set<String> clean = new TreeSet<>();
        for (String key : keys == null ? Set.<String>of() : keys) {
            if (!catalog.contains(key)) {
                throw new RoleException(RoleException.Kind.INVALID, "Unknown permission \"" + key + "\".");
            }
            clean.add(key);
        }
        return clean;
    }

    private static String cleanName(String name) {
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty() || clean.length() > MAX_NAME_LENGTH) {
            throw new RoleException(RoleException.Kind.INVALID,
                    "A role needs a name of 1 to " + MAX_NAME_LENGTH + " characters.");
        }
        return clean;
    }

    private static String cleanDescription(String description) {
        String clean = description == null ? "" : description.trim();
        if (clean.length() > MAX_DESCRIPTION_LENGTH) {
            throw new RoleException(RoleException.Kind.INVALID,
                    "The description can be at most " + MAX_DESCRIPTION_LENGTH + " characters.");
        }
        return clean.isEmpty() ? null : clean;
    }

    /** A key from the name ({@code dean_of_students}), with {@code _2}, {@code _3} ... added while it is taken. */
    private String uniqueKey(JdbcClient jdbc, String name) {
        String ascii = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        String base = ascii.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
        if (base.isEmpty()) {
            base = "role";
        }
        if (base.length() > MAX_KEY_BASE_LENGTH) {
            base = base.substring(0, MAX_KEY_BASE_LENGTH).replaceAll("_+$", "");
        }
        String key = base;
        for (int n = 2; repository.roleKeyExists(jdbc, key); n++) {
            key = base + "_" + n;
        }
        return key;
    }

    // ---- transaction on an audited connection -----------------------------------------------------------

    @FunctionalInterface
    private interface TransactionalWork<T> {
        T run(JdbcClient jdbc);
    }

    /**
     * Runs {@code work} in one transaction on a connection that names {@code actorUserId} to the audit
     * triggers. Any exception rolls the whole thing back ({@link ActorContextConnection} rolls back an
     * abandoned transaction); on success this commits and restores autocommit itself.
     */
    private <T> T inTransaction(DataSource ds, long actorUserId, TransactionalWork<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, connection -> {
                boolean ownTransaction = connection.getAutoCommit();
                if (ownTransaction) {
                    connection.setAutoCommit(false);
                }
                T result = work.run(JdbcClient.create(new SingleConnectionDataSource(connection, true)));
                if (ownTransaction) {
                    connection.commit();
                    connection.setAutoCommit(true);
                }
                return result;
            });
        } catch (SQLException e) {
            throw new DataAccessResourceFailureException(
                    "Could not complete the role change", e);
        }
    }
}
