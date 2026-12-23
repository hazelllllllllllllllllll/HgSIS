package org.hydrogen.domain.hallpass;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.hallpass.HallPassModels.HallPassAccess;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Fail-closed access evaluator for the Digital Hall Pass module ({@code V085}).
 *
 * <p>Checks {@code dbo.district_modules('hall_pass') = 1} on every call and resolves active
 * {@code hallpass.*} role permissions scoped to the target school (or district-wide when
 * {@code user_role_assignments.school_id IS NULL}).
 */
public class HallPassAccessService {

    public static final String MODULE_KEY = "hall_pass";
    public static final String PERM_ISSUE = "hallpass.issue";
    public static final String PERM_MONITOR = "hallpass.monitor";
    public static final String PERM_MANAGE_DESTINATIONS = "hallpass.manage_destinations";
    public static final String PERM_ENCOUNTER_GUARDS = "hallpass.encounter_guards";
    public static final String PERM_FREEZE_CAMPUS = "hallpass.freeze_campus";

    public boolean isModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'hall_pass'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    public HallPassAccess accessForSchool(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || schoolId <= 0 || !isModuleEnabled(ds)) {
            return HallPassAccess.none();
        }
        List<String> perms = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                          AND rp.permission_key LIKE N'hallpass.%'
                        """)
                .params(actorUserId, schoolId)
                .query(String.class)
                .list();

        boolean canIssue = false;
        boolean canMonitor = false;
        boolean canManageDestinations = false;
        boolean canManageEncounterGuards = false;
        boolean canFreezeCampus = false;

        for (String perm : perms) {
            switch (perm) {
                case PERM_ISSUE -> canIssue = true;
                case PERM_MONITOR -> canMonitor = true;
                case PERM_MANAGE_DESTINATIONS -> canManageDestinations = true;
                case PERM_ENCOUNTER_GUARDS -> canManageEncounterGuards = true;
                case PERM_FREEZE_CAMPUS -> canFreezeCampus = true;
                default -> { /* ignore unknown hallpass.* keys */ }
            }
        }
        return new HallPassAccess(
                canIssue,
                canMonitor,
                canManageDestinations,
                canManageEncounterGuards,
                canFreezeCampus);
    }

    public List<Long> accessibleSchoolIds(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || !isModuleEnabled(ds)) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        record ScopeRow(Long schoolId) {}
        List<ScopeRow> assignments = jdbc.sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key LIKE N'hallpass.%'
                        """)
                .param(actorUserId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return new ScopeRow(rs.wasNull() ? null : s);
                })
                .list();

        if (assignments.isEmpty()) {
            return List.of();
        }

        boolean districtWide = false;
        Set<Long> scoped = new LinkedHashSet<>();
        for (ScopeRow row : assignments) {
            if (row.schoolId() == null) {
                districtWide = true;
                break;
            }
            scoped.add(row.schoolId());
        }

        if (districtWide) {
            return jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1 ORDER BY id")
                    .query(Long.class)
                    .list();
        }

        String placeholders = String.join(", ", scoped.stream().map(id -> "?").toList());
        return jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1 AND id IN (" + placeholders + ") ORDER BY id")
                .params(List.copyOf(scoped))
                .query(Long.class)
                .list();
    }
}
