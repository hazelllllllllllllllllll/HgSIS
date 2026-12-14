package org.hydrogen.domain.substitute;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Access decisions for the substitute module.
 *
 * <ul>
 *   <li>The {@code substitutes} district module is checked on every decision (missing row means off).
 *   <li>Staff rights come from the {@code substitutes.*} permissions held through an active role assignment, for the
 *       assignment's school or district-wide when the assignment has no school.
 *   <li>A substitute-only account is one whose every active role assignment is the built-in {@code substitute} role.
 * </ul>
 */
public class SubstituteAccessService {

    public static final String PERM_DESK = "substitutes.desk";
    public static final String PERM_ASSIGN = "substitutes.assign_coverage";
    public static final String PERM_ISSUE_PASS = "substitutes.issue_pass";
    public static final String PERM_GRANT_GRADEBOOK = "substitutes.grant_gradebook";
    public static final String PERM_IMPORT = "substitutes.import";
    public static final String PERM_SETTINGS = "substitutes.settings";

    /** What a user may do at the Coverage Desk, per permission and school. */
    public record DeskAccess(
            boolean moduleEnabled,
            Map<String, Boolean> districtWide,
            Map<String, Set<Long>> schoolIds) {

        public boolean can(String permission, long schoolId) {
            if (!moduleEnabled) {
                return false;
            }
            return Boolean.TRUE.equals(districtWide.get(permission))
                    || schoolIds.getOrDefault(permission, Set.of()).contains(schoolId);
        }

        public boolean canAny(String permission) {
            return moduleEnabled
                    && (Boolean.TRUE.equals(districtWide.get(permission))
                            || !schoolIds.getOrDefault(permission, Set.of()).isEmpty());
        }

        /** True when the user may see the desk at every school. */
        public boolean districtWideDesk() {
            return moduleEnabled && Boolean.TRUE.equals(districtWide.get(PERM_DESK));
        }

        public Set<Long> deskSchoolIds() {
            return moduleEnabled ? schoolIds.getOrDefault(PERM_DESK, Set.of()) : Set.of();
        }

        static DeskAccess none() {
            return new DeskAccess(false, Map.of(), Map.of());
        }
    }

    /** Whether the {@code substitutes} module is switched on. A missing row is off. */
    public boolean moduleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        Integer enabled = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.district_modules WHERE module_key = N'substitutes' AND enabled = 1")
                .query(Integer.class)
                .single();
        return enabled != null && enabled > 0;
    }

    public DeskAccess deskAccess(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || !moduleEnabled(ds)) {
            return DeskAccess.none();
        }
        record Row(Long schoolId, String permission) {}
        List<Row> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT ura.school_id, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key LIKE N'substitutes.%'
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long school = rs.getLong("school_id");
                    return new Row(rs.wasNull() ? null : school, rs.getString("permission_key"));
                })
                .list();
        Map<String, Boolean> wide = new HashMap<>();
        Map<String, Set<Long>> schools = new HashMap<>();
        for (Row row : rows) {
            if (row.schoolId() == null) {
                wide.put(row.permission(), true);
            } else {
                schools.computeIfAbsent(row.permission(), k -> new HashSet<>()).add(row.schoolId());
            }
        }
        return new DeskAccess(true, Map.copyOf(wide), copyOfSets(schools));
    }

    private static Map<String, Set<Long>> copyOfSets(Map<String, Set<Long>> source) {
        Map<String, Set<Long>> copy = new HashMap<>();
        source.forEach((k, v) -> copy.put(k, Set.copyOf(v)));
        return Map.copyOf(copy);
    }

    /**
     * Whether every active role assignment of the user is the built-in {@code substitute} role. A user with no active
     * assignment at all is not a substitute-only account.
     */
    public boolean isSubstituteOnlyAccount(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return false;
        }
        record Counts(int total, int subs) {}
        Counts counts = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*) AS total,
                               COALESCE(SUM(CASE WHEN r.role_key = N'substitute' THEN 1 ELSE 0 END), 0) AS subs
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        """)
                .param(userId)
                .query((rs, n) -> new Counts(rs.getInt("total"), rs.getInt("subs")))
                .single();
        return counts.total() > 0 && counts.total() == counts.subs();
    }

    /** The school's own settings row, else the district default row, else built-in defaults. */
    public SubstituteModels.Settings settings(DataSource ds, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (1) default_pass_grace_minutes, default_pass_fallback_end_local,
                               day_pass_idle_timeout_minutes, day_pass_show_accommodations,
                               require_clerk_review_before_callouts, auto_hold_callouts_on_count_day,
                               auto_revoke_pass_on_visitor_checkout, single_use_redemption
                        FROM dbo.substitute_district_settings
                        WHERE school_id = ? OR school_id IS NULL
                        ORDER BY CASE WHEN school_id IS NULL THEN 1 ELSE 0 END
                        """)
                .param(schoolId)
                .query((rs, n) -> new SubstituteModels.Settings(
                        rs.getInt("default_pass_grace_minutes"),
                        rs.getObject("default_pass_fallback_end_local", java.time.LocalTime.class),
                        rs.getInt("day_pass_idle_timeout_minutes"),
                        rs.getBoolean("day_pass_show_accommodations"),
                        rs.getBoolean("require_clerk_review_before_callouts"),
                        rs.getBoolean("auto_hold_callouts_on_count_day"),
                        rs.getBoolean("auto_revoke_pass_on_visitor_checkout"),
                        rs.getBoolean("single_use_redemption")))
                .optional()
                .orElse(SubstituteModels.Settings.defaults());
    }

    /** The display name of an active user, for attribution snapshots. */
    public Optional<String> displayName(DataSource ds, long userId) {
        return JdbcClient.create(ds)
                .sql("SELECT display_name FROM dbo.users WHERE id = ?")
                .param(userId)
                .query(String.class)
                .optional();
    }
}
