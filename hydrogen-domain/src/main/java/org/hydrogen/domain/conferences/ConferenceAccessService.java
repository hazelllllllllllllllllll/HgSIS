package org.hydrogen.domain.conferences;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceAccessDeniedException;
import org.hydrogen.domain.conferences.ConferenceModels.ConferenceAccess;
import org.hydrogen.domain.conferences.ConferenceModels.PortalGuardianProfile;
import org.hydrogen.domain.portals.GuardianPortalFlags;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.AccessStatus;
import org.hydrogen.domain.portals.PortalAccessService.LinkedStudentCard;
import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Fail-closed access evaluator for Parent-Teacher Conference Self-Scheduling ({@code V086}).
 *
 * <p>Staff authorization checks {@code dbo.district_modules('conferences') = 1} and resolves active
 * {@code conferences.*} role permissions scoped to the target school (or district-wide when
 * {@code user_role_assignments.school_id IS NULL}). Family portal authorization delegates to
 * {@link PortalAccessService} so FERPA Age-18 transfer-of-rights, {@code no_contact}, and
 * {@code educational_rights} gates are uniformly enforced.
 */
public class ConferenceAccessService {

    public static final String MODULE_KEY = "conferences";
    public static final String PERM_VIEW = "conferences.view";
    public static final String PERM_MANAGE = "conferences.manage";
    public static final String PERM_INTERPRETER_QUEUE = "conferences.interpreter_queue";

    private final PortalAccessService portalAccessService;

    public ConferenceAccessService() {
        this(new PortalAccessService());
    }

    public ConferenceAccessService(PortalAccessService portalAccessService) {
        this.portalAccessService = Objects.requireNonNull(portalAccessService, "portalAccessService");
    }

    public PortalAccessService portalAccessService() {
        return portalAccessService;
    }

    /** True when {@code dbo.district_modules('conferences')} is enabled. */
    public boolean isModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key COLLATE DATABASE_DEFAULT = N'conferences'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    /** Evaluates staff conference permissions for {@code actorUserId} at {@code schoolId}. */
    public ConferenceAccess accessForSchool(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || schoolId <= 0 || !isModuleEnabled(ds)) {
            return ConferenceAccess.none();
        }
        List<String> perms = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u
                          ON u.id = ura.user_id
                         AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                          AND rp.permission_key COLLATE DATABASE_DEFAULT LIKE N'conferences.%'
                        """)
                .params(actorUserId, schoolId)
                .query(String.class)
                .list();

        boolean canView = false;
        boolean canManage = false;
        boolean canManageInterpreters = false;
        for (String perm : perms) {
            if (perm == null) {
                continue;
            }
            switch (perm) {
                case PERM_VIEW -> canView = true;
                case PERM_MANAGE -> canManage = true;
                case PERM_INTERPRETER_QUEUE -> canManageInterpreters = true;
                default -> { /* ignore unknown keys */ }
            }
        }
        return new ConferenceAccess(canView, canManage, canManageInterpreters);
    }

    /** Lists all active school IDs where {@code actorUserId} holds any {@code conferences.*} permission. */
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
                        JOIN dbo.users AS u
                          ON u.id = ura.user_id
                         AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key COLLATE DATABASE_DEFAULT LIKE N'conferences.%'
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

    /** Requires any conference visibility permission ({@code view}, {@code manage}, or {@code interpreter_queue}). */
    public ConferenceAccess requireViewAccess(DataSource ds, long actorUserId, long schoolId) {
        ConferenceAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.hasAnyAccess()) {
            throw new ConferenceAccessDeniedException(
                    "Not authorized to view conferences for school " + schoolId + ".");
        }
        return access;
    }

    /** Requires {@code conferences.manage} at {@code schoolId}. */
    public ConferenceAccess requireManageAccess(DataSource ds, long actorUserId, long schoolId) {
        ConferenceAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.canManage()) {
            throw new ConferenceAccessDeniedException(
                    "Not authorized to manage conferences for school " + schoolId + ".");
        }
        return access;
    }

    /** Requires {@code conferences.interpreter_queue} or {@code conferences.manage} at {@code schoolId}. */
    public ConferenceAccess requireInterpreterQueueAccess(DataSource ds, long actorUserId, long schoolId) {
        ConferenceAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.canManageInterpreters() && !access.canManage()) {
            throw new ConferenceAccessDeniedException(
                    "Not authorized to manage the conference interpreter queue for school " + schoolId + ".");
        }
        return access;
    }

    /**
     * Requires {@code conferences.manage} at {@code schoolId}, or {@code conferences.view} when the actor
     * is the slot's own teacher ({@code actorUserId == teacherUserId}).
     */
    public ConferenceAccess requireTeacherOrManageAccess(
            DataSource ds, long actorUserId, long schoolId, long teacherUserId) {
        ConferenceAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (access.canManage() || (access.canView() && actorUserId == teacherUserId)) {
            return access;
        }
        throw new ConferenceAccessDeniedException(
                "Not authorized to manage conference slots or check-ins for teacher " + teacherUserId + ".");
    }

    // ---- Family Portal Guardian Authorization --------------------------------------------------------------

    /** Resolves an active signed-in guardian's profile, or empty if the user is not an active guardian. */
    public Optional<PortalGuardianProfile> resolveGuardianProfile(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || !isModuleEnabled(ds)) {
            return Optional.empty();
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT g.id AS guardian_id,
                               g.user_id,
                               g.first_name,
                               g.last_name,
                               u.display_name,
                               g.preferred_language,
                               g.interpreter_needed
                        FROM dbo.guardians AS g
                        JOIN dbo.users AS u
                          ON u.id = g.user_id
                         AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        WHERE g.user_id = ?
                        """)
                .param(actorUserId)
                .query((rs, n) -> {
                    String name = formatGuardianName(
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("display_name"));
                    return new PortalGuardianProfile(
                            rs.getLong("guardian_id"),
                            rs.getLong("user_id"),
                            name,
                            cleanToNull(rs.getString("preferred_language")),
                            rs.getBoolean("interpreter_needed"));
                })
                .optional();
    }

    /** Requires the conferences module to be enabled and {@code actorUserId} to be an active guardian account. */
    public PortalGuardianProfile requireGuardianProfile(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds)) {
            throw new ConferenceAccessDeniedException("Parent-Teacher Conferences module is not enabled.");
        }
        return resolveGuardianProfile(ds, actorUserId)
                .orElseThrow(() -> new ConferenceAccessDeniedException(
                        "An active guardian portal account is required to access family conference scheduling."));
    }

    /**
     * Authorizes {@code actorUserId} as an active guardian for {@code studentId}, enforcing
     * {@link PortalAccessService} FERPA Age-18 transfer-of-rights, {@code educational_rights},
     * and {@code no_contact} flags fail-closed.
     */
    public PortalGuardianProfile requireGuardianForStudent(DataSource ds, long actorUserId, long studentId) {
        PortalGuardianProfile guardian = requireGuardianProfile(ds, actorUserId);
        if (studentId <= 0) {
            throw new ConferenceAccessDeniedException("Student is not linked to this guardian account.");
        }
        AccessDecision decision = portalAccessService.authorizeStudentAccess(ds, actorUserId, studentId);
        if (decision.viewerRole() != ViewerRole.GUARDIAN || decision.guardianId() == null) {
            throw new ConferenceAccessDeniedException("Only an actively linked guardian may schedule conferences.");
        }
        if (decision.guardianId().longValue() != guardian.guardianId()) {
            throw new ConferenceAccessDeniedException("Guardian identity mismatch for student " + studentId + ".");
        }
        if (!decision.allowed()) {
            if (decision.status() == AccessStatus.AGE_18_CONSENT_REQUIRED) {
                throw new ConferenceAccessDeniedException(
                        "FERPA adult consent waiver is required to schedule conferences for this student.");
            }
            if (decision.status() == AccessStatus.PORTAL_ACCESS_DISABLED) {
                throw new ConferenceAccessDeniedException(
                        "Conference scheduling is restricted for this guardian link.");
            }
            throw new ConferenceAccessDeniedException(
                    "Guardian is not authorized to schedule conferences for this student.");
        }

        // Defense-in-depth: confirm active link without no_contact / disabled educational rights.
        record LinkGuard(Boolean educationalRights, String flagsJson) {}
        Optional<LinkGuard> link = JdbcClient.create(ds)
                .sql("""
                        SELECT educational_rights, flags_json
                        FROM dbo.student_guardians
                        WHERE student_id = ?
                          AND guardian_id = ?
                          AND ended_at IS NULL
                        """)
                .params(studentId, guardian.guardianId())
                .query((rs, n) -> {
                    boolean hasVal = rs.getObject("educational_rights") != null;
                    boolean val = rs.getBoolean("educational_rights");
                    return new LinkGuard(hasVal ? val : null, rs.getString("flags_json"));
                })
                .optional();
        if (link.isEmpty()) {
            throw new ConferenceAccessDeniedException("Active guardian link not found for student " + studentId + ".");
        }
        GuardianPortalFlags flags = GuardianPortalFlags.fromLink(link.get().educationalRights(), link.get().flagsJson());
        if (!flags.hasPortalAccess()) {
            throw new ConferenceAccessDeniedException("Conference scheduling is restricted for this guardian link.");
        }
        return guardian;
    }

    /**
     * Lists all active student IDs for which {@code actorUserId} is an authorized guardian under
     * {@link PortalAccessService} (honoring FERPA Age-18 transfer-of-rights and {@code no_contact}).
     */
    public List<Long> listEligibleChildrenForGuardian(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || !isModuleEnabled(ds)) {
            return List.of();
        }
        PortalHomeView home = portalAccessService.resolvePortalHome(ds, actorUserId);
        if (home.primaryRole() != ViewerRole.GUARDIAN) {
            return List.of();
        }
        List<Long> allowed = new ArrayList<>();
        for (LinkedStudentCard card : home.linkedStudents()) {
            if (card.allowed()) {
                allowed.add(card.studentId());
            }
        }
        return List.copyOf(allowed);
    }

    static String formatGuardianName(String firstName, String lastName, String fallbackDisplayName) {
        String f = cleanToNull(firstName);
        String l = cleanToNull(lastName);
        if (f != null && l != null) {
            return f + " " + l;
        }
        if (f != null) {
            return f;
        }
        if (l != null) {
            return l;
        }
        String fb = cleanToNull(fallbackDisplayName);
        return fb != null ? fb : "Guardian";
    }

    static String cleanToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
