package org.hydrogen.domain.transportation;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Three-tier FERPA / McKinney-Vento access evaluator for Transportation &amp; Daily Dismissal ({@code V022}/{@code V023}).
 *
 * <p>Checks {@code dbo.district_modules('transportation') = 1} fail-closed on every call. Strictly separates:
 * <ul>
 *   <li>Tier 1: Operational routes, stops, ridership schedules, and pre-trip driver rosters (route-scoped for {@code bus_driver});</li>
 *   <li>Tier 2: Vendor sync, change queues, and Michigan SE-4159 / SE-4094 compliance;</li>
 *   <li>Tier 3: Confidential McKinney-Vento &amp; Foster Care arrangements ({@code transportation.confidential_eligible} ONLY).</li>
 * </ul>
 */
public class TransportationAccessService {

    private final StudentScopeService studentScope;

    public TransportationAccessService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    public record DeskAccess(
            boolean moduleEnabled,
            boolean canViewDesk,
            boolean canManageRoutes,
            boolean canAssignStudents,
            boolean canSync,
            boolean canDownloadRosterPdf,
            boolean canSendDelayAlerts,
            boolean canDismissalDesk,
            boolean canOverrideCutoff,
            boolean canViewCompliance,
            boolean canAccessConfidential,
            boolean canViewDriverRoster,
            boolean busDriverOnly,
            boolean districtWide,
            Set<Long> schoolIds,
            Set<Long> assignedRouteIds) {

        public static DeskAccess denied(boolean moduleEnabled) {
            return new DeskAccess(
                    moduleEnabled, false, false, false, false, false, false,
                    false, false, false, false, false, false, false, Set.of(), Set.of());
        }

        public boolean allowsSchool(Long schoolId) {
            if (!moduleEnabled) {
                return false;
            }
            if (districtWide) {
                return true;
            }
            return schoolId == null || schoolIds.contains(schoolId);
        }

        public boolean allowsRouteForOperationalUse(long routeId, Long routeSchoolId) {
            if (!moduleEnabled) {
                return false;
            }
            if ((canViewDesk || canDismissalDesk || canViewCompliance || canManageRoutes
                    || canDownloadRosterPdf || canSendDelayAlerts)
                    && allowsSchool(routeSchoolId)) {
                return true;
            }
            return canViewDriverRoster && assignedRouteIds.contains(routeId);
        }
    }

    public record StudentAccess(
            boolean moduleEnabled,
            boolean canViewTier1,
            boolean canEditAssignments,
            boolean canAccessConfidential,
            boolean driverScopedOnly) {

        public boolean canViewAny() {
            return moduleEnabled && (canViewTier1 || canEditAssignments || canAccessConfidential);
        }
    }

    public boolean isModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'transportation'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    public boolean isHealthModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'health'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    public DeskAccess deskAccessFor(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0) {
            return DeskAccess.denied(false);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record Row(Long schoolId, String reach, String perm) {}
        List<Row> rows = jdbc.sql("""
                        SELECT ura.school_id, r.reach, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key LIKE N'transportation.%'
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return new Row(rs.wasNull() ? null : s, rs.getString("reach"), rs.getString("permission_key"));
                })
                .list();

        boolean desk = false, manageRoutes = false, assignStudents = false, sync = false;
        boolean rosterPdf = false, delayAlerts = false, dismissalDesk = false, overrideCutoff = false;
        boolean compliance = false, confidential = false, driverRoster = false;
        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();
        boolean confidentialDistrictWide = false;
        Set<Long> confidentialSchools = new LinkedHashSet<>();

        for (Row row : rows) {
            switch (row.perm()) {
                case "transportation.desk" -> desk = true;
                case "transportation.manage_routes" -> manageRoutes = true;
                case "transportation.assign_students" -> assignStudents = true;
                case "transportation.sync" -> sync = true;
                case "transportation.roster_pdf" -> rosterPdf = true;
                case "transportation.delay_alerts" -> delayAlerts = true;
                case "transportation.dismissal_desk" -> dismissalDesk = true;
                case "transportation.dismissal_override_cutoff" -> overrideCutoff = true;
                case "transportation.compliance" -> compliance = true;
                case "transportation.confidential_eligible" -> {
                    confidential = true;
                    if (row.schoolId() == null) {
                        confidentialDistrictWide = true;
                    } else {
                        confidentialSchools.add(row.schoolId());
                    }
                }
                case "transportation.driver_roster" -> driverRoster = true;
                default -> { /* ignore */ }
            }
            if ("open_enrollments".equals(row.reach()) || "all_enrollments".equals(row.reach())) {
                if (row.schoolId() == null) {
                    districtWide = true;
                } else {
                    schools.add(row.schoolId());
                }
            }
        }

        // student_stability_liaison holds transportation.confidential_eligible with reach = 'none';
        // preserve its confidential desk scope without widening operational reach.
        if (confidential && !desk && !manageRoutes && !assignStudents && !sync
                && !rosterPdf && !delayAlerts && !dismissalDesk && !compliance) {
            districtWide = confidentialDistrictWide;
            schools.addAll(confidentialSchools);
        }

        Set<Long> assignedRoutes = driverRoster ? loadAssignedRouteIds(jdbc, userId) : Set.of();
        boolean driverOnly = driverRoster && !desk && !manageRoutes && !assignStudents
                && !sync && !rosterPdf && !delayAlerts && !dismissalDesk && !compliance && !confidential;

        return new DeskAccess(
                true, desk, manageRoutes, assignStudents, sync, rosterPdf, delayAlerts,
                dismissalDesk, overrideCutoff, compliance, confidential, driverRoster, driverOnly,
                districtWide, Set.copyOf(schools), Set.copyOf(assignedRoutes));
    }

    public StudentAccess studentAccessFor(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0 || studentId <= 0) {
            return new StudentAccess(false, false, false, false, false);
        }
        DeskAccess desk = deskAccessFor(ds, userId);
        // Bus drivers have reach = 'none' and NEVER open /students/{id}/transportation.
        if (desk.busDriverOnly()) {
            return new StudentAccess(true, false, false, false, true);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        boolean primaryInScope = studentScope.canView(ds, userId, studentId);
        boolean teachesStudent = !primaryInScope && teachesActiveSection(jdbc, userId, studentId);

        boolean canViewTier1 = (primaryInScope && (desk.canViewDesk() || desk.canAssignStudents()
                || desk.canDismissalDesk() || desk.canViewCompliance()))
                || teachesStudent;
        boolean canEdit = primaryInScope && desk.canAssignStudents();
        // Explicitly permit student_stability_liaison (reach = 'none') holding transportation.confidential_eligible.
        boolean canConfidential = desk.canAccessConfidential()
                && (primaryInScope || hasConfidentialReachForStudent(jdbc, userId, studentId));

        return new StudentAccess(true, canViewTier1, canEdit, canConfidential, false);
    }

    private static boolean hasConfidentialReachForStudent(JdbcClient jdbc, long userId, long studentId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u
                          ON u.id = ura.user_id
                         AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        JOIN dbo.role_permissions AS rp
                          ON rp.role_id = r.id
                         AND rp.permission_key COLLATE DATABASE_DEFAULT = N'transportation.confidential_eligible'
                        JOIN dbo.students AS st ON st.id = ?
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (
                              ura.school_id IS NULL
                              OR ura.school_id = st.school_id
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.enrollments AS e
                                  WHERE e.student_id = st.id
                                    AND e.school_id = ura.school_id
                                    AND (e.end_date IS NULL OR r.reach COLLATE DATABASE_DEFAULT IN (N'all_enrollments', N'none'))
                              )
                          )
                        """)
                .params(studentId, userId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static Set<Long> loadAssignedRouteIds(JdbcClient jdbc, long userId) {
        List<Long> ids = jdbc.sql("""
                        SELECT DISTINCT tr.id
                        FROM dbo.transport_routes AS tr
                        WHERE tr.active = 1
                          AND (
                              tr.driver_user_id = ?
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.transport_route_staff AS trs
                                  WHERE trs.route_id = tr.id
                                    AND trs.user_id = ?
                                    AND trs.active = 1
                                    AND trs.starts_on <= CAST(SYSUTCDATETIME() AS DATE)
                                    AND (trs.ends_on IS NULL OR trs.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                              )
                          )
                        ORDER BY tr.id
                        """)
                .params(userId, userId)
                .query(Long.class)
                .list();
        return new LinkedHashSet<>(ids);
    }

    private static boolean teachesActiveSection(JdbcClient jdbc, long userId, long studentId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.section_teachers AS st ON st.section_id = ss.section_id
                        WHERE ss.student_id = ?
                          AND ss.status = N'active'
                          AND st.user_id = ?
                          AND st.active = 1
                          AND (st.ends_on IS NULL OR st.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                        """)
                .params(studentId, userId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }
}
