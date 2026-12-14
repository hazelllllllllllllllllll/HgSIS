package org.hydrogen.domain.calendar;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Evaluates district-wide vs. building-scoped authorization for District Calendar, Grading Setup,
 * and Attendance Codes administration ({@code V040}).
 */
public class CalendarAccessService {

    public static final String PERM_CALENDAR_VIEW = "calendar.view";
    public static final String PERM_CALENDAR_MANAGE = "calendar.manage";
    public static final String PERM_GRADING_SETUP = "academics.grading_setup";
    public static final String PERM_ATTENDANCE_CODES = "academics.attendance_codes";
    public static final String PERM_DISTRICT_SETTINGS = "district.settings";

    /** District-wide or building-scoped permission reach for a signed-in user. */
    public record SchoolScope(boolean districtWide, Set<Long> schoolIds) {
        public static final SchoolScope NONE = new SchoolScope(false, Set.of());

        public SchoolScope {
            schoolIds = schoolIds == null ? Set.of() : Set.copyOf(schoolIds);
        }

        public boolean hasAccess() {
            return districtWide || !schoolIds.isEmpty();
        }

        /**
         * Returns true if this scope authorizes an action targeting {@code schoolId}
         * ({@code null} means district-wide and requires {@link #districtWide}).
         */
        public boolean coversSchool(Long schoolId) {
            if (schoolId == null) {
                return districtWide;
            }
            return districtWide || schoolIds.contains(schoolId);
        }
    }

    public SchoolScope calendarViewScope(DataSource ds, long userId) {
        return resolveScope(ds, userId, Set.of(PERM_CALENDAR_VIEW, PERM_CALENDAR_MANAGE, PERM_DISTRICT_SETTINGS));
    }

    public SchoolScope calendarManageScope(DataSource ds, long userId) {
        return resolveScope(ds, userId, Set.of(PERM_CALENDAR_MANAGE, PERM_DISTRICT_SETTINGS));
    }

    public SchoolScope gradingSetupScope(DataSource ds, long userId) {
        return resolveScope(ds, userId, Set.of(PERM_GRADING_SETUP, PERM_DISTRICT_SETTINGS));
    }

    public SchoolScope attendanceCodesScope(DataSource ds, long userId) {
        return resolveScope(ds, userId, Set.of(PERM_ATTENDANCE_CODES, PERM_DISTRICT_SETTINGS));
    }

    public SchoolScope requireCalendarView(DataSource ds, long userId) {
        SchoolScope scope = calendarViewScope(ds, userId);
        if (!scope.hasAccess()) {
            throw new CalendarAccessDeniedException("Calendar viewing requires calendar.view or calendar.manage permission.");
        }
        return scope;
    }

    public SchoolScope requireCalendarViewForSchool(DataSource ds, long userId, Long schoolId) {
        SchoolScope scope = requireCalendarView(ds, userId);
        if (schoolId != null && !scope.coversSchool(schoolId)) {
            throw new CalendarAccessDeniedException("You do not have calendar viewing access for this building.");
        }
        return scope;
    }

    public SchoolScope requireCalendarManage(DataSource ds, long userId, Long schoolId) {
        SchoolScope scope = calendarManageScope(ds, userId);
        if (!scope.hasAccess()) {
            throw new CalendarAccessDeniedException("Calendar management requires calendar.manage permission.");
        }
        if (!scope.coversSchool(schoolId)) {
            if (schoolId == null) {
                throw new CalendarAccessDeniedException(
                        "District-wide calendar changes require district-wide calendar.manage access.");
            }
            throw new CalendarAccessDeniedException(
                    "You do not have calendar.manage access for the selected building.");
        }
        return scope;
    }

    public SchoolScope requireDistrictCalendarManage(DataSource ds, long userId) {
        return requireCalendarManage(ds, userId, null);
    }

    public SchoolScope requireGradingSetupView(DataSource ds, long userId) {
        SchoolScope scope = gradingSetupScope(ds, userId);
        if (!scope.hasAccess()) {
            throw new CalendarAccessDeniedException("Grading setup requires academics.grading_setup permission.");
        }
        return scope;
    }

    public SchoolScope requireGradingSetupManage(DataSource ds, long userId, Long schoolId) {
        SchoolScope scope = requireGradingSetupView(ds, userId);
        if (!scope.coversSchool(schoolId)) {
            if (schoolId == null) {
                throw new CalendarAccessDeniedException(
                        "District-wide grading periods and scales require district-wide academics.grading_setup access.");
            }
            throw new CalendarAccessDeniedException(
                    "You do not have academics.grading_setup access for the selected building.");
        }
        return scope;
    }

    public SchoolScope requireAttendanceCodesManage(DataSource ds, long userId) {
        SchoolScope scope = attendanceCodesScope(ds, userId);
        if (!scope.hasAccess()) {
            throw new CalendarAccessDeniedException(
                    "Attendance code administration requires academics.attendance_codes permission.");
        }
        return scope;
    }

    private SchoolScope resolveScope(DataSource ds, long userId, Set<String> requiredPermissions) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || requiredPermissions.isEmpty()) {
            return SchoolScope.NONE;
        }
        List<Long> schoolIds = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = :userId
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND rp.permission_key IN (:perms)
                        """)
                .param("userId", userId)
                .param("perms", requiredPermissions)
                .query((rs, rowNum) -> {
                    long raw = rs.getLong("school_id");
                    return rs.wasNull() ? null : raw;
                })
                .list();
        if (schoolIds.isEmpty()) {
            return SchoolScope.NONE;
        }
        boolean districtWide = false;
        Set<Long> buildings = new LinkedHashSet<>();
        for (Long sid : schoolIds) {
            if (sid == null) {
                districtWide = true;
            } else {
                buildings.add(sid);
            }
        }
        return new SchoolScope(districtWide, buildings);
    }
}
