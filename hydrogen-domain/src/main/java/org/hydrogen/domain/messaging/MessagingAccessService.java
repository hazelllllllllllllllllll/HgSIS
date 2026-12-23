package org.hydrogen.domain.messaging;

import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.messaging.MessagingModels.GuardianPrivacyCheck;
import org.hydrogen.domain.messaging.MessagingModels.GuardianProfile;
import org.hydrogen.domain.messaging.MessagingModels.MessagingAccessDeniedException;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.MessagingPermissions;
import org.hydrogen.domain.messaging.MessagingModels.MessagingPolicyBlockedException;
import org.hydrogen.domain.messaging.MessagingModels.ReachableGuardianOption;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachPriority;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.RoleReach;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Fail-closed authorization and privacy gate evaluator for Two-Way Teacher–Family Messaging and Weekly
 * Digests ({@code V089}).
 *
 * <p>Composes:
 * <ul>
 *   <li>{@code own_classes} section reach for teachers ({@code dbo.section_teachers.active = 1} +
 *       {@code dbo.student_schedules.status = N'active' AND end_date IS NULL});</li>
 *   <li>{@link StudentScopeService#viewFilter(DataSource, long)} for counselors, case managers, registrars,
 *       attendance clerks, and school/district administrators;</li>
 *   <li>Custody / {@code no_contact} / malformed {@code flags_json} fail-closed checks via
 *       {@link OutreachComplianceGuard#isGuardianLinkContactable};</li>
 *   <li>FERPA Age-18 transfer-of-rights gate via {@link PortalAccessService#isAdultStudent} and
 *       {@code dbo.student_ferpa_waivers}.</li>
 * </ul>
 */
public class MessagingAccessService {

    public static final String MODULE_KEY = "messaging";
    public static final String PERM_USE = "messaging.use";
    public static final String PERM_MANAGE = "messaging.manage";
    public static final String PERM_DIGEST_MANAGE = "messaging.digest_manage";

    private final StudentScopeService studentScopeService;
    private final OutreachComplianceGuard complianceGuard;
    private final PortalAccessService portalAccessService;

    public MessagingAccessService(
            StudentScopeService studentScopeService,
            OutreachComplianceGuard complianceGuard) {
        this(studentScopeService, complianceGuard, new PortalAccessService());
    }

    public MessagingAccessService(
            StudentScopeService studentScopeService,
            OutreachComplianceGuard complianceGuard,
            PortalAccessService portalAccessService) {
        this.studentScopeService = Objects.requireNonNull(studentScopeService, "studentScopeService");
        this.complianceGuard = Objects.requireNonNull(complianceGuard, "complianceGuard");
        this.portalAccessService = Objects.requireNonNull(portalAccessService, "portalAccessService");
    }

    public StudentScopeService studentScopeService() {
        return studentScopeService;
    }

    public OutreachComplianceGuard complianceGuard() {
        return complianceGuard;
    }

    public PortalAccessService portalAccessService() {
        return portalAccessService;
    }

    /** True unless {@code dbo.district_modules('messaging')} is explicitly disabled ({@code 0}). */
    public boolean isModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key COLLATE DATABASE_DEFAULT = N'messaging'")
                .query(Boolean.class)
                .optional()
                .orElse(true);
    }

    /** Evaluates aggregate {@code messaging.*} permissions held by {@code actorUserId} across all active assignments. */
    public MessagingPermissions staffPermissions(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || !isModuleEnabled(ds)) {
            return MessagingPermissions.none();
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
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                              N'messaging.use', N'messaging.manage', N'messaging.digest_manage'
                          )
                        """)
                .param(actorUserId)
                .query(String.class)
                .list();
        return toPermissions(perms);
    }

    /** Evaluates {@code messaging.*} permissions held by {@code actorUserId} covering {@code schoolId}. */
    public MessagingPermissions staffPermissionsForSchool(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || schoolId <= 0 || !isModuleEnabled(ds)) {
            return MessagingPermissions.none();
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
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                              N'messaging.use', N'messaging.manage', N'messaging.digest_manage'
                          )
                        """)
                .params(actorUserId, schoolId)
                .query(String.class)
                .list();
        return toPermissions(perms);
    }

    /** Active school IDs where {@code actorUserId} holds any {@code messaging.*} permission. */
    public List<Long> accessibleSchoolIds(DataSource ds, long actorUserId) {
        return schoolIdsForPermissions(ds, actorUserId, List.of(PERM_USE, PERM_MANAGE, PERM_DIGEST_MANAGE));
    }

    /** Active school IDs where {@code actorUserId} holds {@code messaging.manage}. */
    public List<Long> managedSchoolIds(DataSource ds, long actorUserId) {
        return schoolIdsForPermissions(ds, actorUserId, List.of(PERM_MANAGE));
    }

    /** Active school IDs where {@code actorUserId} holds {@code messaging.digest_manage}. */
    public List<Long> digestManageSchoolIds(DataSource ds, long actorUserId) {
        return schoolIdsForPermissions(ds, actorUserId, List.of(PERM_DIGEST_MANAGE));
    }

    /**
     * Checks whether {@code staffUserId} holds {@code messaging.use} or {@code messaging.manage} covering
     * {@code studentId}'s school AND reaches {@code studentId} via either:
     * <ol>
     *   <li>{@link StudentScopeService#viewFilter(DataSource, long)} (for non-{@code own_classes} messaging roles), or</li>
     *   <li>Active {@code own_classes} section roster ({@code dbo.section_teachers.active = 1} +
     *       {@code dbo.student_schedules.status = N'active' AND end_date IS NULL}).</li>
     * </ol>
     */
    public boolean canStaffReachStudent(DataSource ds, long staffUserId, long studentId, Long sectionId) {
        Objects.requireNonNull(ds, "ds");
        if (staffUserId <= 0 || studentId <= 0 || !isModuleEnabled(ds)) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<StudentSchoolRow> studentOpt = loadActiveStudentSchool(jdbc, studentId);
        if (studentOpt.isEmpty()) {
            return false;
        }
        long schoolId = studentOpt.get().schoolId();

        List<MessagingGrant> grants = loadMessagingGrants(jdbc, staffUserId, schoolId);
        if (grants.isEmpty()) {
            return false;
        }

        boolean hasScopeReachRole = grants.stream().anyMatch(g -> g.reach() != RoleReach.OWN_CLASSES && g.reach() != RoleReach.NONE);
        boolean hasOwnClassesRole = grants.stream().anyMatch(g -> g.reach() == RoleReach.OWN_CLASSES);

        if (hasScopeReachRole && studentScopeService.canView(ds, staffUserId, studentId)) {
            if (sectionId == null) {
                return true;
            }
            return isStudentActivelyRosteredInSection(jdbc, studentId, sectionId, schoolId);
        }

        if (hasOwnClassesRole) {
            return isStudentInTeacherActiveSection(jdbc, staffUserId, studentId, sectionId, schoolId);
        }

        return false;
    }

    /**
     * Evaluates mandatory custody/{@code no_contact} and FERPA Age-18 privacy gates for a
     * {@code (studentId, guardianId)} pair. Always fails closed on missing links, ended links,
     * malformed {@code flags_json}, custody restrictions, disabled notifications, {@code educational_rights = 0},
     * or adult students lacking an active unrevoked {@code dbo.student_ferpa_waivers} row.
     */
    public GuardianPrivacyCheck checkGuardianPrivacy(DataSource ds, long studentId, long guardianId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0 || guardianId <= 0) {
            return GuardianPrivacyCheck.blockedUnlinked(OutreachComplianceGuard.CODE_GUARDIAN_LINK_MISSING);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<StudentPrivacyRow> studentOpt = jdbc.sql("""
                        SELECT id, school_id, birth_date, status
                        FROM dbo.students
                        WHERE id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    java.sql.Date dob = rs.getDate("birth_date");
                    return new StudentPrivacyRow(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            dob == null ? null : dob.toLocalDate(),
                            rs.getString("status"));
                })
                .optional();
        if (studentOpt.isEmpty() || !"active".equalsIgnoreCase(studentOpt.get().status())) {
            return GuardianPrivacyCheck.blockedUnlinked(OutreachComplianceGuard.CODE_STUDENT_INACTIVE);
        }

        Optional<GuardianLinkRow> linkOpt = jdbc.sql("""
                        SELECT TOP (1) id, ended_at, flags_json, educational_rights
                        FROM dbo.student_guardians
                        WHERE student_id = ? AND guardian_id = ?
                        ORDER BY CASE WHEN ended_at IS NULL THEN 0 ELSE 1 END, id DESC
                        """)
                .params(studentId, guardianId)
                .query((rs, n) -> {
                    boolean ended = rs.getTimestamp("ended_at") != null;
                    String flagsJson = rs.getString("flags_json");
                    Object rightsRaw = rs.getObject("educational_rights");
                    Boolean educationalRights = rightsRaw == null ? null : rs.getBoolean("educational_rights");
                    return new GuardianLinkRow(rs.getLong("id"), ended, flagsJson, educationalRights);
                })
                .optional();
        if (linkOpt.isEmpty()) {
            return GuardianPrivacyCheck.blockedUnlinked(OutreachComplianceGuard.CODE_GUARDIAN_LINK_MISSING);
        }

        GuardianLinkRow link = linkOpt.get();
        if (!complianceGuard.isGuardianLinkContactable(
                link.ended(), link.flagsJson(), link.educationalRights(), OutreachPriority.ROUTINE)) {
            if (OutreachComplianceGuard.hasMalformedFlags(link.flagsJson())) {
                return GuardianPrivacyCheck.blockedCustody(OutreachComplianceGuard.CODE_LINK_FLAGS_MALFORMED);
            }
            return GuardianPrivacyCheck.blockedCustody(OutreachComplianceGuard.CODE_CUSTODY_RESTRICTED);
        }

        LocalDate today = complianceGuard.settings().today();
        boolean adult = PortalAccessService.isAdultStudent(studentOpt.get().birthDate(), today);
        if (adult) {
            boolean waiverActive = hasActiveFerpaWaiver(jdbc, studentId, guardianId, today);
            if (!waiverActive) {
                return GuardianPrivacyCheck.blockedFerpaAge18();
            }
            return GuardianPrivacyCheck.ok(true, true);
        }
        return GuardianPrivacyCheck.ok(false, false);
    }

    /**
     * Authorizes a staff member to initiate or continue messaging {@code (studentId, guardianId, sectionId)}.
     * Throws {@link MessagingAccessDeniedException} on missing permission or out-of-reach student/section,
     * and {@link MessagingPolicyBlockedException} on custody/{@code no_contact} or FERPA Age-18 blocks.
     */
    public long requireStaffCanMessage(
            DataSource ds, long staffUserId, long studentId, long guardianId, Long sectionId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds)) {
            throw new MessagingAccessDeniedException("Family messaging module is not enabled.");
        }
        if (!canStaffReachStudent(ds, staffUserId, studentId, sectionId)) {
            throw new MessagingAccessDeniedException(
                    "You are not authorized to message guardians for student " + studentId + ".");
        }
        GuardianPrivacyCheck privacy = checkGuardianPrivacy(ds, studentId, guardianId);
        if (!privacy.allowed()) {
            if (privacy.ferpaAge18Blocked()) {
                throw new MessagingPolicyBlockedException(
                        "ferpa_age_18",
                        "Guardian messaging is blocked under FERPA Age-18 transfer of rights without an active consent waiver.");
            }
            if (privacy.custodyBlocked()) {
                throw new MessagingPolicyBlockedException(
                        privacy.blockReason(),
                        "Guardian link is restricted from contact by custody, notification, or educational rights settings.");
            }
            throw new MessagingPolicyBlockedException(
                    privacy.blockReason(),
                    "Guardian is not actively linked to this active student.");
        }
        return loadActiveStudentSchool(JdbcClient.create(ds), studentId)
                .map(StudentSchoolRow::schoolId)
                .orElseThrow(() -> new MessagingAccessDeniedException("Student not found or inactive."));
    }

    /**
     * Authorizes a staff user to access an existing thread (either the thread's assigned staff member
     * holding {@code messaging.use}, or a school/district administrator holding {@code messaging.manage}).
     */
    public MessagingPermissions requireStaffCanAccessThread(DataSource ds, long staffUserId, long threadId) {
        Objects.requireNonNull(ds, "ds");
        if (staffUserId <= 0 || threadId <= 0 || !isModuleEnabled(ds)) {
            throw new MessagingAccessDeniedException("Family messaging access denied.");
        }
        Optional<ThreadScopeRow> threadOpt = loadThreadScope(JdbcClient.create(ds), threadId);
        if (threadOpt.isEmpty()) {
            throw new MessagingAccessDeniedException("Message thread not found.");
        }
        ThreadScopeRow thread = threadOpt.get();
        MessagingPermissions perms = staffPermissionsForSchool(ds, staffUserId, thread.schoolId());
        if (perms.canManage()) {
            return perms;
        }
        if (perms.canUse() && thread.staffUserId() == staffUserId) {
            return perms;
        }
        throw new MessagingAccessDeniedException("You are not authorized to access thread " + threadId + ".");
    }

    /** Requires {@code messaging.manage} covering {@code schoolId}. */
    public MessagingPermissions requireStaffCanManageSchool(DataSource ds, long staffUserId, long schoolId) {
        MessagingPermissions perms = staffPermissionsForSchool(ds, staffUserId, schoolId);
        if (!perms.canManage()) {
            throw new MessagingAccessDeniedException(
                    "Requires messaging.manage permission for school " + schoolId + ".");
        }
        return perms;
    }

    /** Requires {@code messaging.digest_manage} covering {@code schoolId} (or any school when {@code schoolId == null}). */
    public List<Long> requireDigestManageAccess(DataSource ds, long staffUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds)) {
            throw new MessagingAccessDeniedException("Family messaging module is not enabled.");
        }
        List<Long> allowedSchools = digestManageSchoolIds(ds, staffUserId);
        if (allowedSchools.isEmpty()) {
            throw new MessagingAccessDeniedException("Requires messaging.digest_manage permission.");
        }
        if (schoolId != null && !allowedSchools.contains(schoolId)) {
            throw new MessagingAccessDeniedException(
                    "Not authorized to manage weekly digests for school " + schoolId + ".");
        }
        return schoolId == null ? allowedSchools : List.of(schoolId);
    }

    // ---- Guardian Portal Authorization -----------------------------------------------------------------

    /** Resolves an active guardian profile linked to {@code actorUserId}. */
    public Optional<GuardianProfile> resolveGuardianProfile(DataSource ds, long actorUserId) {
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
                               g.email,
                               g.phone_mobile,
                               g.phone_home,
                               g.phone_work,
                               g.preferred_phone_kind,
                               g.preferred_language
                        FROM dbo.guardians AS g
                        JOIN dbo.users AS u
                          ON u.id = g.user_id
                         AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        WHERE g.user_id = ?
                        """)
                .param(actorUserId)
                .query((rs, n) -> {
                    String name = formatName(
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("display_name"));
                    String phone = pickPreferredPhone(
                            rs.getString("preferred_phone_kind"),
                            rs.getString("phone_mobile"),
                            rs.getString("phone_home"),
                            rs.getString("phone_work"));
                    return new GuardianProfile(
                            rs.getLong("guardian_id"),
                            rs.getLong("user_id"),
                            name,
                            cleanToNull(rs.getString("email")),
                            phone,
                            MessagingLanguage.fromCodeOrDefault(rs.getString("preferred_language")));
                })
                .optional();
    }

    /** Requires {@code actorUserId} to be an active guardian portal account. */
    public GuardianProfile requireGuardianProfile(DataSource ds, long actorUserId) {
        if (!isModuleEnabled(ds)) {
            throw new MessagingAccessDeniedException("Family messaging module is not enabled.");
        }
        return resolveGuardianProfile(ds, actorUserId)
                .orElseThrow(() -> new MessagingAccessDeniedException(
                        "An active guardian portal account is required."));
    }

    /**
     * Authorizes {@code guardianUserId} to interact regarding {@code studentId}, enforcing
     * custody/{@code no_contact} and FERPA Age-18 gates fail-closed.
     */
    public GuardianProfile requireGuardianForStudent(DataSource ds, long guardianUserId, long studentId) {
        GuardianProfile profile = requireGuardianProfile(ds, guardianUserId);
        GuardianPrivacyCheck privacy = checkGuardianPrivacy(ds, studentId, profile.guardianId());
        if (!privacy.allowed()) {
            if (privacy.ferpaAge18Blocked()) {
                throw new MessagingPolicyBlockedException(
                        "ferpa_age_18",
                        "Student has reached age 18; guardian access requires an active FERPA adult consent waiver.");
            }
            if (privacy.custodyBlocked()) {
                throw new MessagingPolicyBlockedException(
                        privacy.blockReason(),
                        "Access to messaging is restricted for this guardian link.");
            }
            throw new MessagingAccessDeniedException("Guardian is not actively linked to student " + studentId + ".");
        }
        return profile;
    }

    /**
     * Lists reachable {@code (student, guardian)} picker options for {@code staffUserId}, strictly respecting
     * teacher {@code own_classes} reach and counselor/admin {@link StudentScopeService#viewFilter}.
     */
    public List<ReachableGuardianOption> listReachableGuardians(
            DataSource ds,
            long staffUserId,
            Long schoolId,
            Long sectionId,
            String searchQuery) {
        Objects.requireNonNull(ds, "ds");
        if (staffUserId <= 0 || !isModuleEnabled(ds)) {
            return List.of();
        }
        List<Long> allowedSchools = schoolIdsForPermissions(ds, staffUserId, List.of(PERM_USE, PERM_MANAGE));
        if (allowedSchools.isEmpty()) {
            return List.of();
        }
        if (schoolId != null && !allowedSchools.contains(schoolId)) {
            return List.of();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<Long> targetSchools = schoolId == null ? allowedSchools : List.of(schoolId);
        Map<String, ReachableGuardianOption> deduped = new LinkedHashMap<>();

        // 1. Resolve teachers' own_classes active section rosters.
        List<Long> ownClassSchools = schoolsWithOwnClassesMessaging(jdbc, staffUserId, targetSchools);
        if (!ownClassSchools.isEmpty()) {
            String schoolPlaceholders = placeholders(ownClassSchools.size());
            List<Object> params = new ArrayList<>();
            params.add(staffUserId);
            params.addAll(ownClassSchools);
            StringBuilder sql = new StringBuilder("""
                    SELECT s.id AS student_id, s.first_name AS st_first, s.last_name AS st_last,
                           s.preferred_first_name AS st_pref, s.grade_level, s.birth_date,
                           s.school_id, sc.name AS school_name,
                           sec.id AS section_id, c.course_code, c.title AS course_title, sec.section_number,
                           g.id AS guardian_id, g.first_name AS g_first, g.last_name AS g_last,
                           g.preferred_language AS g_lang,
                           sg.relationship, sg.ended_at, sg.flags_json, sg.educational_rights,
                           COALESCE(fdp_s.preferred_language COLLATE DATABASE_DEFAULT,
                                    fdp_h.preferred_language COLLATE DATABASE_DEFAULT,
                                    g.preferred_language COLLATE DATABASE_DEFAULT) AS resolved_lang
                    FROM dbo.section_teachers AS st
                    JOIN dbo.sections AS sec ON sec.id = st.section_id AND sec.active = 1
                    JOIN dbo.courses AS c ON c.id = sec.course_id
                    JOIN dbo.student_schedules AS ss
                      ON ss.section_id = sec.id
                     AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                     AND ss.end_date IS NULL
                    JOIN dbo.students AS s ON s.id = ss.student_id AND s.status COLLATE DATABASE_DEFAULT = N'active'
                    JOIN dbo.schools AS sc ON sc.id = s.school_id
                    JOIN dbo.student_guardians AS sg ON sg.student_id = s.id AND sg.ended_at IS NULL
                    JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                    LEFT JOIN dbo.family_digest_preferences AS fdp_s
                      ON fdp_s.guardian_id = g.id AND fdp_s.student_id = s.id
                    LEFT JOIN dbo.family_digest_preferences AS fdp_h
                      ON fdp_h.guardian_id = g.id AND fdp_h.student_id IS NULL
                    WHERE st.user_id = ?
                      AND st.active = 1
                      AND sec.school_id IN (""");
            sql.append(schoolPlaceholders).append(")");
            if (sectionId != null) {
                sql.append(" AND sec.id = ?");
                params.add(sectionId);
            }
            appendSearchFilter(sql, params, searchQuery);
            sql.append(" ORDER BY s.last_name, s.first_name, g.last_name, g.first_name, sec.id");

            populateReachableOptions(jdbc, sql.toString(), params, deduped);
        }

        // 2. Resolve non-own_classes messaging roles via StudentScopeService.viewFilter.
        List<Long> scopeSchools = schoolsWithScopeMessaging(jdbc, staffUserId, targetSchools);
        if (!scopeSchools.isEmpty()) {
            ScopeFilter viewFilter = studentScopeService.viewFilter(ds, staffUserId);
            if (!viewFilter.isNone()) {
                String schoolPlaceholders = placeholders(scopeSchools.size());
                List<Object> params = new ArrayList<>(scopeSchools);
                StringBuilder sql = new StringBuilder("""
                        SELECT s.id AS student_id, s.first_name AS st_first, s.last_name AS st_last,
                               s.preferred_first_name AS st_pref, s.grade_level, s.birth_date,
                               s.school_id, sc.name AS school_name,
                               CAST(NULL AS BIGINT) AS section_id,
                               CAST(NULL AS NVARCHAR(40)) AS course_code,
                               CAST(NULL AS NVARCHAR(160)) AS course_title,
                               CAST(NULL AS NVARCHAR(24)) AS section_number,
                               g.id AS guardian_id, g.first_name AS g_first, g.last_name AS g_last,
                               g.preferred_language AS g_lang,
                               sg.relationship, sg.ended_at, sg.flags_json, sg.educational_rights,
                               COALESCE(fdp_s.preferred_language COLLATE DATABASE_DEFAULT,
                                        fdp_h.preferred_language COLLATE DATABASE_DEFAULT,
                                        g.preferred_language COLLATE DATABASE_DEFAULT) AS resolved_lang
                        FROM dbo.students AS s
                        JOIN dbo.schools AS sc ON sc.id = s.school_id
                        JOIN dbo.student_guardians AS sg ON sg.student_id = s.id AND sg.ended_at IS NULL
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        LEFT JOIN dbo.family_digest_preferences AS fdp_s
                          ON fdp_s.guardian_id = g.id AND fdp_s.student_id = s.id
                        LEFT JOIN dbo.family_digest_preferences AS fdp_h
                          ON fdp_h.guardian_id = g.id AND fdp_h.student_id IS NULL
                        WHERE s.status COLLATE DATABASE_DEFAULT = N'active'
                          AND s.school_id IN (""");
                sql.append(schoolPlaceholders).append(") AND ").append(viewFilter.sql());
                params.addAll(viewFilter.params());
                if (sectionId != null) {
                    sql.append(" ").append("""
                            AND EXISTS (
                                SELECT 1 FROM dbo.student_schedules AS ss
                                WHERE ss.student_id = s.id
                                  AND ss.section_id = ?
                                  AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                                  AND ss.end_date IS NULL
                            )""");
                    params.add(sectionId);
                }
                appendSearchFilter(sql, params, searchQuery);
                sql.append(" ORDER BY s.last_name, s.first_name, g.last_name, g.first_name");

                populateReachableOptions(jdbc, sql.toString(), params, deduped);
            }
        }

        return List.copyOf(deduped.values());
    }

    /** True when an active, unrevoked FERPA adult consent waiver exists for {@code (studentId, guardianId)} on {@code today}. */
    public boolean hasActiveFerpaWaiver(DataSource ds, long studentId, long guardianId, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(today, "today");
        return hasActiveFerpaWaiver(JdbcClient.create(ds), studentId, guardianId, today);
    }

    static boolean hasActiveFerpaWaiver(JdbcClient jdbc, long studentId, long guardianId, LocalDate today) {
        java.sql.Date sqlToday = java.sql.Date.valueOf(today);
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_ferpa_waivers
                        WHERE student_id = ?
                          AND guardian_id = ?
                          AND revoked_at IS NULL
                          AND effective_on <= ?
                          AND (expires_on IS NULL OR expires_on >= ?)
                        """)
                .params(studentId, guardianId, sqlToday, sqlToday)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private record MessagingGrant(Long schoolId, RoleReach reach) {}

    private record StudentSchoolRow(long studentId, long schoolId) {}

    private record StudentPrivacyRow(long id, long schoolId, LocalDate birthDate, String status) {}

    private record GuardianLinkRow(long id, boolean ended, String flagsJson, Boolean educationalRights) {}

    private record ThreadScopeRow(long id, long schoolId, long studentId, long guardianId, long staffUserId) {}

    private void populateReachableOptions(
            JdbcClient jdbc,
            String sql,
            List<Object> params,
            Map<String, ReachableGuardianOption> sink) {
        LocalDate today = complianceGuard.settings().today();
        jdbc.sql(sql)
                .params(params)
                .query((rs, n) -> {
                    long studentId = rs.getLong("student_id");
                    long secRaw = rs.getLong("section_id");
                    Long secId = rs.wasNull() ? null : secRaw;
                    long guardianId = rs.getLong("guardian_id");
                    String key = studentId + ":" + guardianId + ":" + (secId == null ? "0" : secId);
                    if (sink.containsKey(key)) {
                        return null;
                    }
                    java.sql.Date dob = rs.getDate("birth_date");
                    LocalDate birthDate = dob == null ? null : dob.toLocalDate();
                    boolean ended = rs.getTimestamp("ended_at") != null;
                    String flagsJson = rs.getString("flags_json");
                    Object rightsRaw = rs.getObject("educational_rights");
                    Boolean educationalRights = rightsRaw == null ? null : rs.getBoolean("educational_rights");

                    boolean contactable = complianceGuard.isGuardianLinkContactable(
                            ended, flagsJson, educationalRights, OutreachPriority.ROUTINE);
                    String blockReason = null;
                    if (!contactable) {
                        blockReason = OutreachComplianceGuard.hasMalformedFlags(flagsJson)
                                ? OutreachComplianceGuard.CODE_LINK_FLAGS_MALFORMED
                                : OutreachComplianceGuard.CODE_CUSTODY_RESTRICTED;
                    } else if (PortalAccessService.isAdultStudent(birthDate, today)
                            && !hasActiveFerpaWaiver(jdbc, studentId, guardianId, today)) {
                        contactable = false;
                        blockReason = "ferpa_age_18";
                    }

                    String stFirst = cleanToNull(rs.getString("st_pref"));
                    if (stFirst == null) {
                        stFirst = cleanToNull(rs.getString("st_first"));
                    }
                    String stName = formatName(stFirst, rs.getString("st_last"), "Student");
                    String gName = formatName(rs.getString("g_first"), rs.getString("g_last"), "Guardian");
                    String sectionLabel = formatSectionLabel(
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("section_number"));
                    MessagingLanguage lang = MessagingLanguage.fromCodeOrDefault(rs.getString("resolved_lang"));

                    sink.put(key, new ReachableGuardianOption(
                            studentId,
                            stName,
                            cleanToNull(rs.getString("grade_level")),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            secId,
                            sectionLabel,
                            guardianId,
                            gName,
                            cleanToNull(rs.getString("relationship")),
                            lang,
                            contactable,
                            blockReason));
                    return null;
                })
                .list();
    }

    private static void appendSearchFilter(StringBuilder sql, List<Object> params, String searchQuery) {
        String clean = cleanToNull(searchQuery);
        if (clean == null) {
            return;
        }
        String pattern = "%" + clean.toLowerCase(Locale.ROOT) + "%";
        sql.append(" ").append("""
                AND (
                    LOWER(COALESCE(s.first_name COLLATE DATABASE_DEFAULT, N'') + N' ' + COALESCE(s.last_name COLLATE DATABASE_DEFAULT, N'')) LIKE ?
                    OR LOWER(COALESCE(g.first_name COLLATE DATABASE_DEFAULT, N'') + N' ' + COALESCE(g.last_name COLLATE DATABASE_DEFAULT, N'')) LIKE ?
                )""");
        params.add(pattern);
        params.add(pattern);
    }

    private List<Long> schoolIdsForPermissions(DataSource ds, long actorUserId, List<String> permissionKeys) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || permissionKeys.isEmpty() || !isModuleEnabled(ds)) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Object> params = new ArrayList<>();
        params.add(actorUserId);
        params.addAll(permissionKeys);
        String placeholders = placeholders(permissionKeys.size());
        List<Long> assigned = jdbc.sql("""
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
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (""" + placeholders + ")")
                .params(params)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return rs.wasNull() ? null : s;
                })
                .list();

        if (assigned.isEmpty()) {
            return List.of();
        }
        boolean districtWide = false;
        Set<Long> scoped = new LinkedHashSet<>();
        for (Long s : assigned) {
            if (s == null) {
                districtWide = true;
                break;
            }
            scoped.add(s);
        }
        if (districtWide) {
            return jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1 ORDER BY id")
                    .query(Long.class)
                    .list();
        }
        String schoolPlaceholders = placeholders(scoped.size());
        return jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1 AND id IN (" + schoolPlaceholders + ") ORDER BY id")
                .params(List.copyOf(scoped))
                .query(Long.class)
                .list();
    }

    private static List<MessagingGrant> loadMessagingGrants(JdbcClient jdbc, long staffUserId, long schoolId) {
        return jdbc.sql("""
                        SELECT DISTINCT ura.school_id, r.reach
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
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (N'messaging.use', N'messaging.manage')
                        """)
                .params(staffUserId, schoolId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    Long sid = rs.wasNull() ? null : s;
                    return new MessagingGrant(sid, RoleReach.fromDb(rs.getString("reach")));
                })
                .list();
    }

    private static List<Long> schoolsWithOwnClassesMessaging(
            JdbcClient jdbc, long staffUserId, List<Long> candidateSchools) {
        return filterSchoolsByReachMode(jdbc, staffUserId, candidateSchools, true);
    }

    private static List<Long> schoolsWithScopeMessaging(
            JdbcClient jdbc, long staffUserId, List<Long> candidateSchools) {
        return filterSchoolsByReachMode(jdbc, staffUserId, candidateSchools, false);
    }

    private static List<Long> filterSchoolsByReachMode(
            JdbcClient jdbc, long staffUserId, List<Long> candidateSchools, boolean ownClasses) {
        String reachPredicate = ownClasses
                ? "r.reach COLLATE DATABASE_DEFAULT = N'own_classes'"
                : "r.reach COLLATE DATABASE_DEFAULT NOT IN (N'own_classes', N'none')";
        List<Long> assigned = jdbc.sql("""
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
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (N'messaging.use', N'messaging.manage')
                          AND""" + " " + reachPredicate)
                .param(staffUserId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return rs.wasNull() ? null : s;
                })
                .list();
        if (assigned.isEmpty()) {
            return List.of();
        }
        for (Long s : assigned) {
            if (s == null) {
                return candidateSchools;
            }
        }
        Set<Long> set = new LinkedHashSet<>(assigned);
        return candidateSchools.stream().filter(set::contains).toList();
    }

    private static Optional<StudentSchoolRow> loadActiveStudentSchool(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT id, school_id
                        FROM dbo.students
                        WHERE id = ? AND status COLLATE DATABASE_DEFAULT = N'active'
                        """)
                .param(studentId)
                .query((rs, n) -> new StudentSchoolRow(rs.getLong("id"), rs.getLong("school_id")))
                .optional();
    }

    private static boolean isStudentActivelyRosteredInSection(
            JdbcClient jdbc, long studentId, long sectionId, long schoolId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id
                        WHERE ss.student_id = ?
                          AND ss.section_id = ?
                          AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                          AND ss.end_date IS NULL
                          AND sec.active = 1
                          AND sec.school_id = ?
                        """)
                .params(studentId, sectionId, schoolId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static boolean isStudentInTeacherActiveSection(
            JdbcClient jdbc, long staffUserId, long studentId, Long sectionId, long schoolId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS sec ON sec.id = st.section_id
                        JOIN dbo.student_schedules AS ss ON ss.section_id = sec.id
                        WHERE st.user_id = ?
                          AND st.active = 1
                          AND sec.active = 1
                          AND sec.school_id = ?
                          AND ss.student_id = ?
                          AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                          AND ss.end_date IS NULL
                          AND (? IS NULL OR sec.id = ?)
                        """)
                .params(
                        staffUserId,
                        schoolId,
                        studentId,
                        sectionId == null ? new SqlParameterValue(Types.BIGINT, null) : sectionId,
                        sectionId == null ? new SqlParameterValue(Types.BIGINT, null) : sectionId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static Optional<ThreadScopeRow> loadThreadScope(JdbcClient jdbc, long threadId) {
        return jdbc.sql("""
                        SELECT id, school_id, student_id, guardian_id, staff_user_id
                        FROM dbo.family_message_threads
                        WHERE id = ?
                        """)
                .param(threadId)
                .query((rs, n) -> new ThreadScopeRow(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getLong("student_id"),
                        rs.getLong("guardian_id"),
                        rs.getLong("staff_user_id")))
                .optional();
    }

    private static MessagingPermissions toPermissions(List<String> perms) {
        boolean canUse = false;
        boolean canManage = false;
        boolean canManageDigests = false;
        for (String perm : perms) {
            if (perm == null) {
                continue;
            }
            switch (perm) {
                case PERM_USE -> canUse = true;
                case PERM_MANAGE -> canManage = true;
                case PERM_DIGEST_MANAGE -> canManageDigests = true;
                default -> { /* ignore */ }
            }
        }
        return new MessagingPermissions(canUse, canManage, canManageDigests);
    }

    static String placeholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
    }

    static String formatName(String firstName, String lastName, String fallback) {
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
        String fb = cleanToNull(fallback);
        return fb != null ? fb : "";
    }

    static String formatSectionLabel(String courseCode, String courseTitle, String sectionNumber) {
        String code = cleanToNull(courseCode);
        String title = cleanToNull(courseTitle);
        String secNum = cleanToNull(sectionNumber);
        if (code == null && title == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (code != null) {
            sb.append(code);
        }
        if (title != null) {
            if (!sb.isEmpty()) {
                sb.append(" — ");
            }
            sb.append(title);
        }
        if (secNum != null) {
            sb.append(" (Sec ").append(secNum).append(')');
        }
        return sb.toString();
    }

    static String pickPreferredPhone(String preferredKind, String mobile, String home, String work) {
        String candidate = switch (preferredKind == null ? "mobile" : preferredKind.trim().toLowerCase(Locale.ROOT)) {
            case "home" -> home;
            case "work" -> work;
            default -> mobile;
        };
        if (cleanToNull(candidate) != null) {
            return candidate.trim();
        }
        for (String p : new String[] {mobile, home, work}) {
            if (cleanToNull(p) != null) {
                return p.trim();
            }
        }
        return null;
    }

    static String cleanToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
