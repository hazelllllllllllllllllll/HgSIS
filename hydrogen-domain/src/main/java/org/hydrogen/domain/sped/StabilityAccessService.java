package org.hydrogen.domain.sped;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Strict Tier-3B fail-closed authorization gate for sealed McKinney-Vento Homeless and Foster Care
 * records ({@code dbo.student_stability_cases} and {@code dbo.student_stability_access_grants}).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Grants access ONLY to active holders of {@code special_programs.mckinney_vento_liaison}
 *       (for {@code mckinney_vento} cases), {@code special_programs.foster_care_liaison}
 *       (for {@code foster_care} cases), or an explicit, unrevoked, in-date row in
 *       {@code dbo.student_stability_access_grants} for that specific {@code stability_case_id}.</li>
 *   <li>Explicitly rejects {@code district_admin}, {@code school_admin}, {@code sped.restricted},
 *       {@code special_programs_director}, {@code health.clinical_notes},
 *       {@code counseling.confidential_notes}, classroom teachers, and registrars who do NOT hold
 *       the matching liaison permission or an explicit active case grant.</li>
 *   <li>Fails closed whenever {@code dbo.district_modules('special_ed') <> 1} or
 *       {@code dbo.sped_district_settings.stability_liaison_enabled = 0}.</li>
 * </ul>
 */
public class StabilityAccessService {

    public static final String PERM_MCKINNEY_VENTO_LIAISON = "special_programs.mckinney_vento_liaison";
    public static final String PERM_FOSTER_CARE_LIAISON = "special_programs.foster_care_liaison";

    public static final String PROGRAM_MCKINNEY_VENTO = "mckinney_vento";
    public static final String PROGRAM_FOSTER_CARE = "foster_care";

    public record StabilityAccessDecision(
            boolean allowed,
            boolean viaLiaisonPermission,
            boolean viaExplicitGrant,
            boolean canManageCase,
            boolean canManageGrants) {

        public static final StabilityAccessDecision DENIED =
                new StabilityAccessDecision(false, false, false, false, false);
    }

    /** Fail-closed module + district settings switch for the Tier-3B stability liaison compartment. */
    public boolean isStabilityCompartmentEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        boolean moduleEnabled = jdbc.sql(
                        "SELECT enabled FROM dbo.district_modules WHERE module_key = N'special_ed'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
        if (!moduleEnabled) {
            return false;
        }
        return jdbc.sql("SELECT stability_liaison_enabled FROM dbo.sped_district_settings WHERE id = 1")
                .query(Boolean.class)
                .optional()
                .orElse(true);
    }

    /**
     * Whether active user {@code userId} holds the liaison permission strictly matching {@code programType}
     * ({@code mckinney_vento} or {@code foster_care}).
     */
    public boolean hasLiaisonPermission(DataSource ds, long userId, String programType) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || programType == null || programType.isBlank()) {
            return false;
        }
        String requiredPerm = permissionForProgramType(programType);
        if (requiredPerm == null) {
            return false;
        }
        if (!isStabilityCompartmentEnabled(ds)) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            return false;
        }
        return loadActiveLiaisonPermissions(jdbc, userId).contains(requiredPerm);
    }

    /** Whether active user {@code userId} holds either McKinney-Vento or Foster Care liaison permission. */
    public boolean hasAnyLiaisonPermission(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || !isStabilityCompartmentEnabled(ds)) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            return false;
        }
        return !loadActiveLiaisonPermissions(jdbc, userId).isEmpty();
    }

    /**
     * Whether {@code userId} may open the sealed stability liaison desk (holds at least one liaison
     * permission OR at least one explicit, unrevoked, non-expired {@code student_stability_access_grants} row).
     */
    public boolean canViewStabilityDesk(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || !isStabilityCompartmentEnabled(ds)) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            return false;
        }
        if (!loadActiveLiaisonPermissions(jdbc, userId).isEmpty()) {
            return true;
        }
        return !loadActiveGrantedCaseIds(jdbc, userId).isEmpty();
    }

    /** Requires desk access; throws {@link SpedAccessDeniedException} (HTTP 403) otherwise. */
    public void requireDeskAccess(DataSource ds, long userId) {
        if (!canViewStabilityDesk(ds, userId)) {
            throw new SpedAccessDeniedException(
                    "User " + userId + " lacks Tier-3B stability liaison access");
        }
    }

    /**
     * Evaluates Tier-3B access for {@code userId} on a specific {@code stabilityCaseId}.
     * Explicitly rejects every non-liaison role lacking an active, in-date case grant.
     */
    public StabilityAccessDecision evaluateCaseAccess(DataSource ds, long userId, long stabilityCaseId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || stabilityCaseId <= 0 || !isStabilityCompartmentEnabled(ds)) {
            return StabilityAccessDecision.DENIED;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            return StabilityAccessDecision.DENIED;
        }
        Optional<String> programTypeOpt = jdbc.sql(
                        "SELECT program_type FROM dbo.student_stability_cases WHERE id = ?")
                .param(stabilityCaseId)
                .query(String.class)
                .optional();
        if (programTypeOpt.isEmpty()) {
            return StabilityAccessDecision.DENIED;
        }
        String requiredPerm = permissionForProgramType(programTypeOpt.get());
        Set<String> liaisonPerms = loadActiveLiaisonPermissions(jdbc, userId);
        if (requiredPerm != null && liaisonPerms.contains(requiredPerm)) {
            return new StabilityAccessDecision(true, true, false, true, true);
        }
        if (hasActiveCaseGrant(jdbc, userId, stabilityCaseId)) {
            return new StabilityAccessDecision(true, false, true, false, false);
        }
        return StabilityAccessDecision.DENIED;
    }

    /**
     * Requires read/decrypt access to {@code stabilityCaseId}.
     * Fails closed with {@link SpedAccessDeniedException} for unauthorized callers (even if the ID does
     * not exist, preventing case-existence probing by non-liaisons).
     */
    public StabilityAccessDecision requireCaseReadAccess(DataSource ds, long userId, long stabilityCaseId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || !isStabilityCompartmentEnabled(ds)) {
            throw new SpedAccessDeniedException(
                    "Tier-3B stability liaison access denied for user " + userId);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            throw new SpedAccessDeniedException(
                    "User " + userId + " lacks Tier-3B stability liaison access");
        }
        Set<String> liaisonPerms = loadActiveLiaisonPermissions(jdbc, userId);
        Optional<String> programTypeOpt = jdbc.sql(
                        "SELECT program_type FROM dbo.student_stability_cases WHERE id = ?")
                .param(stabilityCaseId)
                .query(String.class)
                .optional();
        if (programTypeOpt.isEmpty()) {
            if (liaisonPerms.isEmpty()) {
                throw new SpedAccessDeniedException(
                        "User " + userId + " lacks Tier-3B stability liaison access");
            }
            throw new SpedNotFoundException("Stability case " + stabilityCaseId + " not found");
        }
        String requiredPerm = permissionForProgramType(programTypeOpt.get());
        if (requiredPerm != null && liaisonPerms.contains(requiredPerm)) {
            return new StabilityAccessDecision(true, true, false, true, true);
        }
        if (hasActiveCaseGrant(jdbc, userId, stabilityCaseId)) {
            return new StabilityAccessDecision(true, false, true, false, false);
        }
        throw new SpedAccessDeniedException(
                "User " + userId + " lacks Tier-3B stability liaison access to case " + stabilityCaseId);
    }

    /** Requires active liaison permission to create/manage cases of {@code programType}. */
    public void requireProgramManageAccess(DataSource ds, long userId, String programType) {
        if (!hasLiaisonPermission(ds, userId, programType)) {
            throw new SpedAccessDeniedException(
                    "User " + userId + " lacks Tier-3B liaison permission for program " + programType);
        }
    }

    /** Requires active liaison permission matching the target case's {@code program_type} to update/close/manage grants. */
    public void requireCaseManageAccess(DataSource ds, long userId, long stabilityCaseId) {
        StabilityAccessDecision decision = requireCaseReadAccess(ds, userId, stabilityCaseId);
        if (!decision.canManageCase()) {
            throw new SpedAccessDeniedException(
                    "User " + userId + " lacks Tier-3B liaison management rights on case " + stabilityCaseId);
        }
    }

    /** Requires active liaison permission matching the target case's {@code program_type} to manage grants. */
    public void requireGrantManageAccess(DataSource ds, long userId, long stabilityCaseId) {
        StabilityAccessDecision decision = requireCaseReadAccess(ds, userId, stabilityCaseId);
        if (!decision.canManageGrants()) {
            throw new SpedAccessDeniedException(
                    "User " + userId + " lacks Tier-3B liaison grant rights on case " + stabilityCaseId);
        }
    }

    /**
     * Returns the exact set of {@code dbo.student_stability_cases.id} values visible to {@code userId}
     * under Tier-3B rules (either by matching liaison permission or explicit active in-date grant).
     */
    public Set<Long> visibleCaseIds(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || !isStabilityCompartmentEnabled(ds)) {
            return Set.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isActiveUser(jdbc, userId)) {
            return Set.of();
        }
        Set<String> perms = loadActiveLiaisonPermissions(jdbc, userId);
        Set<Long> visible = new LinkedHashSet<>();

        boolean mv = perms.contains(PERM_MCKINNEY_VENTO_LIAISON);
        boolean fc = perms.contains(PERM_FOSTER_CARE_LIAISON);
        if (mv && fc) {
            visible.addAll(jdbc.sql("SELECT id FROM dbo.student_stability_cases ORDER BY id")
                    .query(Long.class)
                    .list());
        } else if (mv) {
            visible.addAll(jdbc.sql("SELECT id FROM dbo.student_stability_cases WHERE program_type = N'mckinney_vento' ORDER BY id")
                    .query(Long.class)
                    .list());
        } else if (fc) {
            visible.addAll(jdbc.sql("SELECT id FROM dbo.student_stability_cases WHERE program_type = N'foster_care' ORDER BY id")
                    .query(Long.class)
                    .list());
        }

        visible.addAll(loadActiveGrantedCaseIds(jdbc, userId));
        return Set.copyOf(visible);
    }

    /** Maps a stability {@code program_type} to its sole authorizing Tier-3B permission key. */
    public static String permissionForProgramType(String programType) {
        if (programType == null) {
            return null;
        }
        return switch (programType.trim().toLowerCase(Locale.ROOT)) {
            case PROGRAM_MCKINNEY_VENTO -> PERM_MCKINNEY_VENTO_LIAISON;
            case PROGRAM_FOSTER_CARE -> PERM_FOSTER_CARE_LIAISON;
            default -> null;
        };
    }

    private static boolean isActiveUser(JdbcClient jdbc, long userId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(userId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static Set<String> loadActiveLiaisonPermissions(JdbcClient jdbc, long userId) {
        List<String> perms = jdbc.sql("""
                        SELECT DISTINCT rp.permission_key
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.roles r ON r.id = ura.role_id
                        JOIN dbo.role_permissions rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key IN (
                              N'special_programs.mckinney_vento_liaison',
                              N'special_programs.foster_care_liaison'
                          )
                        """)
                .param(userId)
                .query(String.class)
                .list();
        return Set.copyOf(perms);
    }

    private static boolean hasActiveCaseGrant(JdbcClient jdbc, long userId, long stabilityCaseId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_stability_access_grants g
                        WHERE g.stability_case_id = ?
                          AND g.user_id = ?
                          AND g.revoked_at IS NULL
                          AND (g.expires_at IS NULL OR g.expires_at > SYSUTCDATETIME())
                        """)
                .params(stabilityCaseId, userId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static Set<Long> loadActiveGrantedCaseIds(JdbcClient jdbc, long userId) {
        List<Long> ids = jdbc.sql("""
                        SELECT DISTINCT g.stability_case_id
                        FROM dbo.student_stability_access_grants g
                        WHERE g.user_id = ?
                          AND g.revoked_at IS NULL
                          AND (g.expires_at IS NULL OR g.expires_at > SYSUTCDATETIME())
                        ORDER BY g.stability_case_id
                        """)
                .param(userId)
                .query(Long.class)
                .list();
        return new LinkedHashSet<>(ids);
    }
}
