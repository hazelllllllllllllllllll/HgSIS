package org.hydrogen.domain.outreach;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Evaluates outreach permissions ({@code outreach.use}, {@code outreach.manage}, {@code outreach.district})
 * and combines them with {@link StudentScopeService} so school-scoped staff can never target, preview,
 * or read outreach outside their assigned school(s).
 *
 * <p>A district-wide broadcast (no school chosen) needs {@code outreach.district} on an assignment that is
 * itself district-wide ({@code school_id IS NULL}). {@code outreach.use} and {@code outreach.manage} never
 * grant it, and neither does {@code outreach.district} held only at one school. A district-wide assignment
 * of {@code use} or {@code manage} reaches every active school one at a time.
 */
public class OutreachAccessService {

    public static final String PERM_OUTREACH_USE = "outreach.use";
    public static final String PERM_OUTREACH_MANAGE = "outreach.manage";
    public static final String PERM_OUTREACH_DISTRICT = "outreach.district";

    public record SchoolScope(boolean districtWide, Set<Long> schoolIds) {
        public static final SchoolScope NONE = new SchoolScope(false, Set.of());

        public SchoolScope {
            schoolIds = Set.copyOf(Objects.requireNonNull(schoolIds, "schoolIds"));
        }

        public boolean isNone() {
            return !districtWide && schoolIds.isEmpty();
        }

        public boolean allowsDistrictWide() {
            return districtWide;
        }

        public boolean allowsSchool(long schoolId) {
            return districtWide || schoolIds.contains(schoolId);
        }

        public boolean allowsTarget(Long schoolId) {
            return schoolId == null ? districtWide : allowsSchool(schoolId);
        }
    }

    private final StudentScopeService studentScope;

    public OutreachAccessService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    public StudentScopeService studentScope() {
        return studentScope;
    }

    public boolean isModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'outreach'")
                .query(Boolean.class)
                .optional()
                .orElse(true);
    }

    public SchoolScope useScope(DataSource ds, long userId) {
        if (!isModuleEnabled(ds)) {
            return SchoolScope.NONE;
        }
        return scopeForPermissions(ds, userId,
                List.of(PERM_OUTREACH_USE, PERM_OUTREACH_MANAGE, PERM_OUTREACH_DISTRICT),
                hasDistrictWideBroadcastRight(ds, userId));
    }

    public SchoolScope manageScope(DataSource ds, long userId) {
        if (!isModuleEnabled(ds)) {
            return SchoolScope.NONE;
        }
        return scopeForPermissions(ds, userId,
                List.of(PERM_OUTREACH_MANAGE, PERM_OUTREACH_DISTRICT),
                hasDistrictWideBroadcastRight(ds, userId));
    }

    /**
     * Requires {@code outreach.manage} or {@code outreach.district}: the right to send emergency broadcasts
     * and to lift an opt-out. A bare {@code outreach.use} clerk does neither.
     *
     * @throws OutreachAccessDeniedException when the actor holds neither permission
     */
    public SchoolScope requireManageScope(DataSource ds, long actorUserId) {
        SchoolScope scope = manageScope(ds, actorUserId);
        if (scope.isNone()) {
            throw new OutreachAccessDeniedException(
                    "This needs the outreach manage or district-wide outreach permission.");
        }
        return scope;
    }

    public SchoolScope requireUseScope(DataSource ds, long actorUserId) {
        SchoolScope scope = useScope(ds, actorUserId);
        if (scope.isNone()) {
            throw new OutreachAccessDeniedException("You do not have permission to use family outreach.");
        }
        ScopeFilter studentFilter = studentScope.viewFilter(ds, actorUserId);
        if (studentFilter.isNone()) {
            throw new OutreachAccessDeniedException("Your role assignment does not cover any student scope.");
        }
        return scope;
    }

    public SchoolScope requireTargetSchoolAccess(DataSource ds, long actorUserId, Long targetSchoolId) {
        SchoolScope scope = requireUseScope(ds, actorUserId);
        if (targetSchoolId == null) {
            if (!scope.allowsDistrictWide()) {
                throw new OutreachAccessDeniedException(
                        "School-scoped staff must select an assigned school and cannot broadcast district-wide.");
            }
            return scope;
        }
        if (!scope.allowsSchool(targetSchoolId)) {
            throw new OutreachAccessDeniedException(
                    "You are not authorized to run outreach for school " + targetSchoolId + ".");
        }
        return scope;
    }

    private boolean hasDistrictWideBroadcastRight(DataSource ds, long userId) {
        if (userId <= 0) {
            return false;
        }
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.users u ON u.id = ura.user_id
                        JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND ura.school_id IS NULL
                          AND rp.permission_key = N'outreach.district'
                        """)
                .param(userId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private SchoolScope scopeForPermissions(
            DataSource ds, long userId, List<String> permissionKeys, boolean districtRight) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || permissionKeys.isEmpty()) {
            return SchoolScope.NONE;
        }
        String placeholders = String.join(", ", permissionKeys.stream().map(k -> "?").toList());
        Object[] params = new Object[permissionKeys.size() + 1];
        params[0] = userId;
        for (int i = 0; i < permissionKeys.size(); i++) {
            params[i + 1] = permissionKeys.get(i);
        }
        List<Long> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.users u ON u.id = ura.user_id
                        JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND rp.permission_key IN (""" + placeholders + ")")
                .params(params)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    return rs.wasNull() ? null : schoolId;
                })
                .list();
        if (rows.isEmpty()) {
            return SchoolScope.NONE;
        }
        Set<Long> schools = new LinkedHashSet<>();
        boolean nullScopedAssignment = false;
        for (Long schoolId : rows) {
            if (schoolId == null) {
                nullScopedAssignment = true;
            } else {
                schools.add(schoolId);
            }
        }
        if (districtRight) {
            return new SchoolScope(true, Set.of());
        }
        if (nullScopedAssignment) {
            // A district-wide assignment of use/manage reaches every school one at a time, but is not the
            // district-wide broadcast right (that is outreach.district at school_id IS NULL, checked above).
            schools.addAll(JdbcClient.create(ds)
                    .sql("SELECT id FROM dbo.schools WHERE active = 1")
                    .query(Long.class)
                    .list());
        }
        return schools.isEmpty() ? SchoolScope.NONE : new SchoolScope(false, schools);
    }
}
