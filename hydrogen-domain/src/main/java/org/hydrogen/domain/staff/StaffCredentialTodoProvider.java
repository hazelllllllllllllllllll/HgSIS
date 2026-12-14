package org.hydrogen.domain.staff;

import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.home.TodoSeverity;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Smart Home To-Do provider for Staff Credentials &amp; Michigan PIC readiness ({@code V041}):
 * <ul>
 *   <li>{@code staff_credentials_expiring}: active educator certificates or permits expiring within 60 days
 *       (or already expired while still marked active);</li>
 *   <li>{@code staff_teachers_missing_pic}: active classroom teachers ({@code primary} / {@code co_teacher})
 *       missing a valid 6-digit Michigan PIC or active teaching credential/permit.</li>
 * </ul>
 *
 * <p><strong>Strict Zero-PII invariant:</strong> Emits counts, severity, generic labels, and links ONLY —
 * NEVER any staff name, email address, or 6-digit Michigan PIC in titles, descriptions, or keys.
 */
public final class StaffCredentialTodoProvider {

    public static final String PERM_STAFF_CREDENTIALS = "todos.staff_credentials";
    public static final String RULE_EXPIRING_CREDENTIALS = "staff_credentials_expiring";
    public static final String RULE_MISSING_TEACHER_PIC = "staff_teachers_missing_pic";

    private static final int EXPIRING_WINDOW_DAYS = 60;
    private static final Set<String> RULE_IDS = Set.of(RULE_EXPIRING_CREDENTIALS, RULE_MISSING_TEACHER_PIC);

    public static boolean hasRule(String ruleId) {
        return ruleId != null && RULE_IDS.contains(ruleId);
    }

    public boolean hasAnyPermission(HomeReach reach) {
        return reach != null && reach.hasPermission(PERM_STAFF_CREDENTIALS);
    }

    public List<TodoItem> evaluate(DataSource ds, HomeReach reach, long schoolYear, LocalDate today) {
        return evaluate(ds, reach, schoolYear, today, Map.of());
    }

    public List<TodoItem> evaluate(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (!hasAnyPermission(reach)) {
            return List.of();
        }
        PermissionScope scope = reach.permissionScope(PERM_STAFF_CREDENTIALS);
        if (scope.isEmpty()) {
            return List.of();
        }

        List<TodoItem> items = new ArrayList<>();
        evalExpiringCredentials(JdbcClient.create(ds), scope, today, schoolNames).ifPresent(items::add);
        if (schoolYear > 0) {
            evalMissingTeacherPicOrCredential(JdbcClient.create(ds), scope, schoolYear, today, schoolNames)
                    .ifPresent(items::add);
        }
        return List.copyOf(items);
    }

    public List<TodoItem> evaluateRule(
            DataSource ds,
            HomeReach reach,
            long schoolYear,
            LocalDate today,
            Map<Long, String> schoolNames,
            String ruleId) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (!hasAnyPermission(reach) || !hasRule(ruleId)) {
            return List.of();
        }
        PermissionScope scope = reach.permissionScope(PERM_STAFF_CREDENTIALS);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        return switch (ruleId) {
            case RULE_EXPIRING_CREDENTIALS -> evalExpiringCredentials(jdbc, scope, today, schoolNames)
                    .map(List::of).orElse(List.of());
            case RULE_MISSING_TEACHER_PIC -> schoolYear > 0
                    ? evalMissingTeacherPicOrCredential(jdbc, scope, schoolYear, today, schoolNames)
                            .map(List::of).orElse(List.of())
                    : List.of();
            default -> List.of();
        };
    }

    private static java.util.Optional<TodoItem> evalExpiringCredentials(
            JdbcClient jdbc, PermissionScope scope, LocalDate today, Map<Long, String> schoolNames) {
        LocalDate cutoff = today.plusDays(EXPIRING_WINDOW_DAYS);
        record Counts(long total, long expired) {}

        StringBuilder sql = new StringBuilder("""
                SELECT COUNT(*) AS total_n,
                       SUM(CASE WHEN sc.expires_on < ? THEN 1 ELSE 0 END) AS expired_n
                FROM dbo.staff_credentials AS sc
                JOIN dbo.users AS u ON u.id = sc.user_id AND u.status = N'active'
                LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                WHERE sc.status = N'active'
                  AND sc.expires_on IS NOT NULL
                  AND sc.expires_on <= ?
                  AND (sp.employment_status IS NULL OR sp.employment_status IN (N'active', N'on_leave', N'contracted'))
                """);
        List<Object> params = new ArrayList<>();
        params.add(Date.valueOf(today));
        params.add(Date.valueOf(cutoff));
        if (!scope.districtWide()) {
            appendSchoolInClause(sql, params, "sp.primary_school_id", scope.schoolIds());
        }

        var spec = jdbc.sql(sql.toString());
        for (Object p : params) {
            spec = spec.param(p);
        }
        Counts c = spec.query((rs, n) -> {
            long total = rs.getLong("total_n");
            long exp = rs.getLong("expired_n");
            return new Counts(total, rs.wasNull() ? 0L : exp);
        }).single();

        if (c.total() <= 0) {
            return java.util.Optional.empty();
        }
        TodoSeverity severity = c.expired() > 0 ? TodoSeverity.CRITICAL : TodoSeverity.WARNING;
        Long singleSchoolId = singleSchool(scope);
        String scopeKey = singleSchoolId == null ? "district" : "school-" + singleSchoolId;
        String scopeLabel = scopeLabel(scope, singleSchoolId, schoolNames);
        String href = singleSchoolId == null
                ? "/district/staff?filter=expiring"
                : "/district/staff?filter=expiring&schoolId=" + singleSchoolId;

        return java.util.Optional.of(new TodoItem(
                RULE_EXPIRING_CREDENTIALS + ":" + scopeKey,
                RULE_EXPIRING_CREDENTIALS,
                "Staff credentials expiring soon",
                "Educator certificates or permits expire within 60 days.",
                severity,
                c.total(),
                href,
                singleSchoolId,
                scopeLabel,
                false,
                null,
                false,
                true));
    }

    private static java.util.Optional<TodoItem> evalMissingTeacherPicOrCredential(
            JdbcClient jdbc,
            PermissionScope scope,
            long schoolYear,
            LocalDate today,
            Map<Long, String> schoolNames) {
        StringBuilder sql = new StringBuilder("""
                SELECT COUNT(DISTINCT st.user_id) AS affected_n
                FROM dbo.section_teachers AS st
                JOIN dbo.sections AS sec ON sec.id = st.section_id AND sec.active = 1
                JOIN dbo.users AS u ON u.id = st.user_id AND u.status = N'active'
                LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                WHERE st.active = 1
                  AND st.teacher_role IN (N'primary', N'co_teacher')
                  AND sec.school_year_id = ?
                  AND (
                      COALESCE(sp.pic, u.state_staff_id) IS NULL
                      OR LEN(LTRIM(RTRIM(COALESCE(sp.pic, u.state_staff_id)))) <> 6
                      OR LTRIM(RTRIM(COALESCE(sp.pic, u.state_staff_id))) LIKE N'%[^0-9]%'
                      OR NOT EXISTS (
                          SELECT 1
                          FROM dbo.staff_credentials AS sc
                          WHERE sc.user_id = st.user_id
                            AND sc.status = N'active'
                            AND (sc.expires_on IS NULL OR sc.expires_on >= ?)
                            AND sc.credential_type IN (
                                N'standard_teaching', N'professional_teaching', N'advanced_professional',
                                N'interim', N'daily_permit', N'full_year_permit', N'expert_in_residence'
                            )
                      )
                  )
                """);
        List<Object> params = new ArrayList<>();
        params.add(schoolYear);
        params.add(Date.valueOf(today));
        if (!scope.districtWide()) {
            appendSchoolInClause(sql, params, "sec.school_id", scope.schoolIds());
        }

        var spec = jdbc.sql(sql.toString());
        for (Object p : params) {
            spec = spec.param(p);
        }
        long count = spec.query(Long.class).single();
        if (count <= 0) {
            return java.util.Optional.empty();
        }

        Long singleSchoolId = singleSchool(scope);
        String scopeKey = singleSchoolId == null ? "district" : "school-" + singleSchoolId;
        String scopeLabel = scopeLabel(scope, singleSchoolId, schoolNames);
        String href = singleSchoolId == null
                ? "/district/staff?filter=endorsement_gaps"
                : "/district/staff?filter=endorsement_gaps&schoolId=" + singleSchoolId;

        return java.util.Optional.of(new TodoItem(
                RULE_MISSING_TEACHER_PIC + ":" + scopeKey,
                RULE_MISSING_TEACHER_PIC,
                "Active teachers missing PIC or credential",
                "Assigned classroom teachers need a 6-digit Michigan PIC or active teaching credential for TSDL/REP.",
                TodoSeverity.CRITICAL,
                count,
                href,
                singleSchoolId,
                scopeLabel,
                false,
                null,
                false,
                true));
    }

    private static void appendSchoolInClause(
            StringBuilder sql, List<Object> params, String column, Set<Long> schoolIds) {
        sql.append(" AND ").append(column).append(" IN (");
        boolean first = true;
        for (Long sid : schoolIds) {
            if (!first) {
                sql.append(", ");
            }
            first = false;
            sql.append("?");
            params.add(sid);
        }
        sql.append(")");
    }

    private static Long singleSchool(PermissionScope scope) {
        if (scope.districtWide() || scope.schoolIds().size() != 1) {
            return null;
        }
        return scope.schoolIds().iterator().next();
    }

    private static String scopeLabel(PermissionScope scope, Long singleSchoolId, Map<Long, String> schoolNames) {
        if (scope.districtWide()) {
            return "District";
        }
        if (singleSchoolId != null && schoolNames != null) {
            String name = schoolNames.get(singleSchoolId);
            if (name != null && !name.isBlank()) {
                return name;
            }
        }
        return "Assigned schools";
    }
}
