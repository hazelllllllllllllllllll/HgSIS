package org.hydrogen.domain.discipline;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.discipline.DisciplineAccessService.DeskAccess;
import org.hydrogen.domain.discipline.DisciplineModels.*;
import org.hydrogen.domain.sped.SpedBehaviorMdrService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Discipline &amp; Behavior domain service: school-scoped incident logging, multi-student participation,
 * parent notification tracking, restorative/suspension actions with exact {@link BigDecimal} removal days,
 * and automatic IDEA 34 CFR 300.530 10-day Manifestation Determination Review (MDR) alerting.
 */
public class DisciplineService {

    /** Federal IDEA threshold: 10.00 cumulative school-year removal days triggers Manifestation Determination Review. */
    public static final BigDecimal IDEA_MDR_THRESHOLD = new BigDecimal("10.00");
    public static final BigDecimal IDEA_MDR_WARNING_THRESHOLD = new BigDecimal("7.00");
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal MAX_REMOVAL_DAYS = new BigDecimal("365.00");

    private final DisciplineAccessService access;
    private volatile ObjectProvider<SpedBehaviorMdrService> mdrServiceProvider;
    private volatile SpedBehaviorMdrService directMdrService;

    public DisciplineService(DisciplineAccessService access) {
        this.access = Objects.requireNonNull(access, "access");
    }

    public DisciplineService(DisciplineAccessService access, SpedBehaviorMdrService mdrService) {
        this.access = Objects.requireNonNull(access, "access");
        this.directMdrService = mdrService;
    }

    /** Optional Spring injection hook so removal actions auto-notify Special Programs MDR monitoring. */
    @Autowired(required = false)
    void bindSpedBehaviorMdrService(ObjectProvider<SpedBehaviorMdrService> provider) {
        this.mdrServiceProvider = provider;
    }

    /** Explicit setter for non-Spring / test wiring of the Special Programs MDR hook. */
    public void setSpedBehaviorMdrService(SpedBehaviorMdrService mdrService) {
        this.directMdrService = mdrService;
    }

    private SpedBehaviorMdrService resolveMdrService() {
        if (directMdrService != null) {
            return directMdrService;
        }
        ObjectProvider<SpedBehaviorMdrService> provider = mdrServiceProvider;
        return provider == null ? null : provider.getIfAvailable();
    }

    public record DeskView(DeskAccess access, DeskMetrics metrics, List<IncidentRow> incidents) {}

    public DeskView listDesk(DataSource ds, long actorUserId, String statusFilter) {
        DeskAccess deskAccess = access.accessFor(ds, actorUserId);
        if (!deskAccess.canView()) {
            throw new SecurityException("Not authorized to view discipline incidents");
        }
        String normalizedStatus = (statusFilter != null && DisciplineTaxonomy.STATUSES.containsKey(statusFilter))
                ? statusFilter
                : null;

        StringBuilder sql = new StringBuilder("""
                SELECT di.id, di.incident_number, di.school_id, sc.name AS school_name,
                       di.occurred_on, di.occurred_time, di.location_code, di.behavior_code,
                       di.severity, di.seclusion_used, di.restraint_used, di.status, di.summary,
                       (SELECT COUNT(*) FROM dbo.discipline_participants dp WHERE dp.incident_id = di.id) AS participant_count,
                       ISNULL((SELECT CAST(SUM(da.removal_days) AS DECIMAL(5,2)) FROM dbo.discipline_actions da WHERE da.incident_id = di.id), CAST(0.00 AS DECIMAL(5,2))) AS total_removal_days,
                       ISNULL((SELECT MAX(CAST(da.idea_mdr_required AS INT)) FROM dbo.discipline_actions da WHERE da.incident_id = di.id AND da.idea_mdr_completed_on IS NULL), 0) AS mdr_open
                FROM dbo.discipline_incidents di
                JOIN dbo.schools sc ON sc.id = di.school_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (!deskAccess.districtWideView()) {
            String placeholders = deskAccess.viewableSchoolIds().stream().map(id -> "?").collect(Collectors.joining(","));
            sql.append(" AND di.school_id IN (").append(placeholders).append(")");
            params.addAll(deskAccess.viewableSchoolIds());
        }
        if (normalizedStatus != null) {
            sql.append(" AND di.status = ?");
            params.add(normalizedStatus);
        }
        sql.append(" ORDER BY di.occurred_on DESC, di.id DESC");

        List<IncidentRow> incidents = JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapIncidentRow(rs))
                .list();

        int openCount = 0;
        BigDecimal totalRemovalDays = ZERO;
        int mdrAlerts = 0;
        int secRestraint = 0;
        for (IncidentRow row : incidents) {
            if ("open".equals(row.status()) || "under_review".equals(row.status())) {
                openCount++;
            }
            totalRemovalDays = totalRemovalDays.add(row.totalRemovalDays());
            if (row.ideaMdrRequired()) {
                mdrAlerts++;
            }
            if (row.seclusionUsed() || row.restraintUsed()) {
                secRestraint++;
            }
        }
        DeskMetrics metrics = new DeskMetrics(incidents.size(), openCount, totalRemovalDays, mdrAlerts, secRestraint);
        return new DeskView(deskAccess, metrics, incidents);
    }

    public Optional<IncidentDetail> getIncident(DataSource ds, long actorUserId, long incidentId) {
        DeskAccess deskAccess = access.accessFor(ds, actorUserId);
        if (!deskAccess.canView()) {
            throw new SecurityException("Not authorized to view discipline incidents");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        record Head(IncidentRow row, long schoolYearId, String reporterName) {}
        Optional<Head> headOpt = jdbc.sql("""
                        SELECT di.id, di.incident_number, di.school_id, sc.name AS school_name, di.school_year_id,
                               di.occurred_on, di.occurred_time, di.location_code, di.behavior_code,
                               di.severity, di.seclusion_used, di.restraint_used, di.status, di.summary,
                               u.display_name AS reporter_name,
                               (SELECT COUNT(*) FROM dbo.discipline_participants dp WHERE dp.incident_id = di.id) AS participant_count,
                               ISNULL((SELECT CAST(SUM(da.removal_days) AS DECIMAL(5,2)) FROM dbo.discipline_actions da WHERE da.incident_id = di.id), CAST(0.00 AS DECIMAL(5,2))) AS total_removal_days,
                               ISNULL((SELECT MAX(CAST(da.idea_mdr_required AS INT)) FROM dbo.discipline_actions da WHERE da.incident_id = di.id AND da.idea_mdr_completed_on IS NULL), 0) AS mdr_open
                        FROM dbo.discipline_incidents di
                        JOIN dbo.schools sc ON sc.id = di.school_id
                        JOIN dbo.users u ON u.id = di.reported_by_user_id
                        WHERE di.id = ?
                        """)
                .param(incidentId)
                .query((rs, n) -> new Head(mapIncidentRow(rs), rs.getLong("school_year_id"), rs.getString("reporter_name")))
                .optional();

        if (headOpt.isEmpty()) {
            return Optional.empty();
        }
        Head head = headOpt.get();
        if (!deskAccess.canViewSchool(head.row().schoolId())) {
            throw new SecurityException("Incident is outside your assigned school scope");
        }

        List<ParticipantRow> participants = jdbc.sql("""
                        SELECT dp.id, dp.student_id, st.sis_id,
                               st.last_name + N', ' + st.first_name AS student_name,
                               st.grade_level, dp.role, dp.parent_notified, dp.parent_notified_at,
                               dp.parent_notification_method, dp.notes,
                               (SELECT TOP 1 sp.plan_type FROM dbo.support_plans sp
                                WHERE sp.student_id = dp.student_id
                                  AND sp.status = N'active'
                                  AND sp.plan_type IN (N'iep', N'plan_504')
                                ORDER BY CASE WHEN sp.plan_type = N'iep' THEN 0 ELSE 1 END, sp.id DESC) AS active_plan_type,
                               ISNULL((SELECT CAST(SUM(da.removal_days) AS DECIMAL(5,2))
                                       FROM dbo.discipline_actions da
                                       JOIN dbo.discipline_incidents di2 ON di2.id = da.incident_id
                                       WHERE da.student_id = dp.student_id AND di2.school_year_id = ?), CAST(0.00 AS DECIMAL(5,2))) AS ytd_days
                        FROM dbo.discipline_participants dp
                        JOIN dbo.students st ON st.id = dp.student_id
                        WHERE dp.incident_id = ?
                        ORDER BY CASE dp.role WHEN N'offender' THEN 0 WHEN N'victim' THEN 1 ELSE 2 END, st.last_name, st.first_name
                        """)
                .params(head.schoolYearId(), incidentId)
                .query((rs, n) -> {
                    Timestamp notifiedTs = rs.getTimestamp("parent_notified_at");
                    String planType = rs.getString("active_plan_type");
                    return new ParticipantRow(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("student_name"),
                            rs.getString("grade_level"),
                            rs.getString("role"),
                            rs.getBoolean("parent_notified"),
                            notifiedTs == null ? null : notifiedTs.toInstant(),
                            rs.getString("parent_notification_method"),
                            rs.getString("notes"),
                            planType != null,
                            planType,
                            scale2(rs.getBigDecimal("ytd_days")));
                })
                .list();

        List<ActionRow> actions = jdbc.sql("""
                        SELECT da.id, da.incident_id, da.student_id,
                               st.last_name + N', ' + st.first_name AS student_name,
                               da.action_type, da.removal_days, da.starts_on, da.ends_on,
                               da.restorative_plan, da.idea_mdr_required, da.idea_mdr_completed_on,
                               u.display_name AS decided_by_name, da.created_at
                        FROM dbo.discipline_actions da
                        JOIN dbo.students st ON st.id = da.student_id
                        JOIN dbo.users u ON u.id = da.decided_by_user_id
                        WHERE da.incident_id = ?
                        ORDER BY da.created_at DESC, da.id DESC
                        """)
                .param(incidentId)
                .query((rs, n) -> mapActionRow(rs))
                .list();

        return Optional.of(new IncidentDetail(head.row(), head.reporterName(), participants, actions));
    }

    public StudentDisciplineSummary getStudentSummary(DataSource ds, long actorUserId, long studentId) {
        if (!access.canViewStudent(ds, actorUserId, studentId)) {
            throw new SecurityException("Not authorized to view this student's discipline history");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        String yearName = jdbc.sql("SELECT TOP 1 name FROM dbo.school_years WHERE is_current = 1")
                .query(String.class).optional().orElse("Current Year");
        Long currentYearId = jdbc.sql("SELECT TOP 1 id FROM dbo.school_years WHERE is_current = 1")
                .query(Long.class).optional().orElse(null);

        String activePlanType = jdbc.sql("""
                        SELECT TOP 1 plan_type FROM dbo.support_plans
                        WHERE student_id = ?
                          AND status = N'active'
                          AND plan_type IN (N'iep', N'plan_504')
                        ORDER BY CASE WHEN plan_type = N'iep' THEN 0 ELSE 1 END, id DESC
                        """)
                .param(studentId).query(String.class).optional().orElse(null);

        BigDecimal ytdDays = ZERO;
        if (currentYearId != null) {
            BigDecimal sum = jdbc.sql("""
                            SELECT ISNULL(CAST(SUM(da.removal_days) AS DECIMAL(5,2)), CAST(0.00 AS DECIMAL(5,2)))
                            FROM dbo.discipline_actions da
                            JOIN dbo.discipline_incidents di ON di.id = da.incident_id
                            WHERE da.student_id = ? AND di.school_year_id = ?
                            """)
                    .params(studentId, currentYearId).query(BigDecimal.class).single();
            ytdDays = scale2(sum);
        }

        List<ActionRow> allActions = jdbc.sql("""
                        SELECT da.id, da.incident_id, da.student_id,
                               st.last_name + N', ' + st.first_name AS student_name,
                               da.action_type, da.removal_days, da.starts_on, da.ends_on,
                               da.restorative_plan, da.idea_mdr_required, da.idea_mdr_completed_on,
                               u.display_name AS decided_by_name, da.created_at
                        FROM dbo.discipline_actions da
                        JOIN dbo.students st ON st.id = da.student_id
                        JOIN dbo.users u ON u.id = da.decided_by_user_id
                        WHERE da.student_id = ?
                        ORDER BY da.created_at DESC, da.id DESC
                        """)
                .param(studentId).query((rs, n) -> mapActionRow(rs)).list();

        Map<Long, List<ActionRow>> actionsByIncident = new LinkedHashMap<>();
        int openMdrCount = 0;
        for (ActionRow a : allActions) {
            actionsByIncident.computeIfAbsent(a.incidentId(), k -> new ArrayList<>()).add(a);
            if (a.ideaMdrRequired() && a.ideaMdrCompletedOn() == null) {
                openMdrCount++;
            }
        }

        List<StudentIncidentEntry> entries = jdbc.sql("""
                        SELECT di.id, di.incident_number, di.occurred_on, sc.name AS school_name,
                               di.behavior_code, di.location_code, di.severity, di.status,
                               dp.role, dp.parent_notified, di.seclusion_used, di.restraint_used, di.summary
                        FROM dbo.discipline_participants dp
                        JOIN dbo.discipline_incidents di ON di.id = dp.incident_id
                        JOIN dbo.schools sc ON sc.id = di.school_id
                        WHERE dp.student_id = ?
                        ORDER BY di.occurred_on DESC, di.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    long incId = rs.getLong("id");
                    return new StudentIncidentEntry(
                            incId,
                            rs.getString("incident_number"),
                            rs.getDate("occurred_on").toLocalDate(),
                            rs.getString("school_name"),
                            rs.getString("behavior_code"),
                            rs.getString("location_code"),
                            rs.getString("severity"),
                            rs.getString("status"),
                            rs.getString("role"),
                            rs.getBoolean("parent_notified"),
                            rs.getBoolean("seclusion_used"),
                            rs.getBoolean("restraint_used"),
                            rs.getString("summary"),
                            List.copyOf(actionsByIncident.getOrDefault(incId, List.of())));
                })
                .list();

        boolean hasPlan = activePlanType != null;
        boolean mdrReached = hasPlan && ytdDays.compareTo(IDEA_MDR_THRESHOLD) >= 0;
        boolean approaching = hasPlan && !mdrReached && ytdDays.compareTo(IDEA_MDR_WARNING_THRESHOLD) >= 0;
        return new StudentDisciplineSummary(
                studentId, yearName, ytdDays, hasPlan, activePlanType, mdrReached, approaching, openMdrCount, entries);
    }

    public List<StudentOption> listSelectableStudents(DataSource ds, long actorUserId) {
        DeskAccess deskAccess = access.accessFor(ds, actorUserId);
        if (!deskAccess.canManage()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT TOP 200 st.id, st.sis_id, st.last_name + N', ' + st.first_name AS display_name,
                       st.grade_level, st.school_id, sc.name AS school_name
                FROM dbo.students st
                JOIN dbo.schools sc ON sc.id = st.school_id
                WHERE st.status = N'active'
                """);
        List<Object> params = new ArrayList<>();
        if (!deskAccess.districtWideManage()) {
            String placeholders = deskAccess.manageableSchoolIds().stream().map(id -> "?").collect(Collectors.joining(","));
            sql.append(" AND st.school_id IN (").append(placeholders).append(")");
            params.addAll(deskAccess.manageableSchoolIds());
        }
        sql.append(" ORDER BY st.last_name, st.first_name");
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> new StudentOption(
                        rs.getLong("id"), rs.getString("sis_id"), rs.getString("display_name"),
                        rs.getString("grade_level"), rs.getLong("school_id"), rs.getString("school_name")))
                .list();
    }

    public long createIncident(DataSource ds, long actorUserId, CreateIncidentRequest req) {
        Objects.requireNonNull(req, "req");
        if (!access.canManageStudent(ds, actorUserId, req.primaryStudentId(), req.schoolId())) {
            throw new SecurityException("Not authorized to log discipline incidents for this school or student");
        }
        validateCode(DisciplineTaxonomy.LOCATIONS, req.locationCode(), "location");
        validateCode(DisciplineTaxonomy.BEHAVIORS, req.behaviorCode(), "behavior");
        validateCode(DisciplineTaxonomy.SEVERITIES, req.severity(), "severity");
        String role = (req.participantRole() == null || req.participantRole().isBlank()) ? "offender" : req.participantRole().trim();
        validateCode(DisciplineTaxonomy.PARTICIPANT_ROLES, role, "participant role");
        if (req.occurredOn() == null) {
            throw new IllegalArgumentException("Incident date is required.");
        }
        String summary = req.summary() == null ? "" : req.summary().trim();
        if (summary.isEmpty() || summary.length() > 1000) {
            throw new IllegalArgumentException("Incident summary must be 1 to 1000 characters.");
        }
        String time = (req.occurredTime() == null || req.occurredTime().isBlank()) ? null : req.occurredTime().trim();
        if (time != null && time.length() > 16) {
            throw new IllegalArgumentException("Occurred time must be at most 16 characters.");
        }
        String notes = (req.participantNotes() == null || req.participantNotes().isBlank()) ? null : req.participantNotes().trim();
        if (notes != null && notes.length() > 1000) {
            throw new IllegalArgumentException("Participant notes must be at most 1000 characters.");
        }

        String incidentNumber = "INC-" + req.occurredOn().getYear() + "-"
                + UUID.randomUUID().toString().substring(0, 8).toUpperCase();

        return inAuditedTransaction(ds, actorUserId, conn -> {
            long yearId;
            try (PreparedStatement ps = conn.prepareStatement("SELECT TOP 1 id FROM dbo.school_years WHERE is_current = 1");
                    ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("No current school year is configured.");
                }
                yearId = rs.getLong(1);
            }
            long incidentId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.discipline_incidents
                        (school_id, school_year_id, incident_number, occurred_on, occurred_time,
                         location_code, behavior_code, severity, seclusion_used, restraint_used,
                         status, summary, reported_by_user_id, assigned_admin_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'open', ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, req.schoolId());
                ps.setLong(2, yearId);
                ps.setString(3, incidentNumber);
                ps.setDate(4, Date.valueOf(req.occurredOn()));
                ps.setString(5, time);
                ps.setString(6, req.locationCode());
                ps.setString(7, req.behaviorCode());
                ps.setString(8, req.severity());
                ps.setBoolean(9, req.seclusionUsed());
                ps.setBoolean(10, req.restraintUsed());
                ps.setString(11, summary);
                ps.setLong(12, actorUserId);
                ps.setLong(13, actorUserId);
                boolean hasResult = ps.execute();
                while (!hasResult && ps.getUpdateCount() != -1) {
                    hasResult = ps.getMoreResults();
                }
                try (ResultSet rs = ps.getResultSet()) {
                    rs.next();
                    incidentId = rs.getLong(1);
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.discipline_participants (incident_id, student_id, role, notes)
                    VALUES (?, ?, ?, ?)
                    """)) {
                ps.setLong(1, incidentId);
                ps.setLong(2, req.primaryStudentId());
                ps.setString(3, role);
                ps.setString(4, notes);
                ps.executeUpdate();
            }
            return incidentId;
        });
    }

    public ActionRow addAction(DataSource ds, long actorUserId, AddActionRequest req) {
        Objects.requireNonNull(req, "req");
        validateCode(DisciplineTaxonomy.ACTION_TYPES, req.actionType(), "action type");
        BigDecimal removalDays = req.removalDays() == null ? ZERO : req.removalDays().setScale(2, RoundingMode.HALF_UP);
        if (removalDays.compareTo(ZERO) < 0 || removalDays.compareTo(MAX_REMOVAL_DAYS) > 0) {
            throw new IllegalArgumentException("Removal days must be between 0.00 and 365.00.");
        }
        if (req.startsOn() != null && req.endsOn() != null && req.endsOn().isBefore(req.startsOn())) {
            throw new IllegalArgumentException("Action end date must be on or after start date.");
        }
        String plan = (req.restorativePlan() == null || req.restorativePlan().isBlank()) ? null : req.restorativePlan().trim();
        if (plan != null && plan.length() > 1000) {
            throw new IllegalArgumentException("Restorative plan must be at most 1000 characters.");
        }

        // Verify school scope + participation
        record IncMeta(long schoolId, long schoolYearId, String behaviorCode) {}
        IncMeta meta = JdbcClient.create(ds)
                .sql("SELECT school_id, school_year_id, behavior_code FROM dbo.discipline_incidents WHERE id = ?")
                .param(req.incidentId())
                .query((rs, n) -> new IncMeta(rs.getLong(1), rs.getLong(2), rs.getString(3)))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Incident not found."));
        if (!access.canManageStudent(ds, actorUserId, req.studentId(), meta.schoolId())) {
            throw new SecurityException("Not authorized to record actions on this incident");
        }
        int participantExists = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.discipline_participants WHERE incident_id = ? AND student_id = ?")
                .params(req.incidentId(), req.studentId())
                .query(Integer.class).single();
        if (participantExists == 0) {
            throw new IllegalArgumentException("Student is not a participant on this incident.");
        }

        boolean isSpecialCircumstance = SpedBehaviorMdrService.isSpecialCircumstanceBehaviorCode(meta.behaviorCode());

        long actionId = inAuditedTransaction(ds, actorUserId, conn -> {
            // Check IDEA 34 CFR 300.530 / Section 504: ONLY active IEP/504 plans (never EL/Title I/Gifted!).
            boolean hasActivePlan = false;
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT COUNT(*)
                    FROM dbo.support_plans
                    WHERE student_id = ?
                      AND status = N'active'
                      AND plan_type IN (N'iep', N'plan_504')
                    """)) {
                ps.setLong(1, req.studentId());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    hasActivePlan = rs.getInt(1) > 0;
                }
            }
            BigDecimal priorDays = ZERO;
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT ISNULL(CAST(SUM(da.removal_days) AS DECIMAL(5,2)), CAST(0.00 AS DECIMAL(5,2)))
                    FROM dbo.discipline_actions da
                    JOIN dbo.discipline_incidents di ON di.id = da.incident_id
                    WHERE da.student_id = ? AND di.school_year_id = ?
                    """)) {
                ps.setLong(1, req.studentId());
                ps.setLong(2, meta.schoolYearId());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    priorDays = scale2(rs.getBigDecimal(1));
                }
            }
            BigDecimal cumulativeDays = priorDays.add(removalDays);
            boolean mdrRequired = hasActivePlan
                    && removalDays.compareTo(ZERO) > 0
                    && (cumulativeDays.compareTo(IDEA_MDR_THRESHOLD) >= 0 || isSpecialCircumstance);

            String actionStatus = "executed";
            if (hasActivePlan && removalDays.compareTo(ZERO) > 0) {
                if (isSpecialCircumstance) {
                    actionStatus = "iaes_45d";
                } else if (cumulativeDays.compareTo(IDEA_MDR_THRESHOLD) > 0) {
                    actionStatus = "pending_mdr_hold";
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.discipline_actions
                        (incident_id, student_id, action_type, removal_days, starts_on, ends_on,
                         restorative_plan, idea_mdr_required, action_status, decided_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, req.incidentId());
                ps.setLong(2, req.studentId());
                ps.setString(3, req.actionType());
                ps.setBigDecimal(4, removalDays);
                ps.setObject(5, req.startsOn() == null ? null : Date.valueOf(req.startsOn()));
                ps.setObject(6, req.endsOn() == null ? null : Date.valueOf(req.endsOn()));
                ps.setString(7, plan);
                ps.setBoolean(8, mdrRequired);
                ps.setString(9, actionStatus);
                ps.setLong(10, actorUserId);
                boolean hasResult = ps.execute();
                while (!hasResult && ps.getUpdateCount() != -1) {
                    hasResult = ps.getMoreResults();
                }
                try (ResultSet rs = ps.getResultSet()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });

        if (removalDays.compareTo(ZERO) > 0) {
            SpedBehaviorMdrService mdrService = resolveMdrService();
            if (mdrService != null) {
                LocalDate decisionDate = req.startsOn() != null ? req.startsOn() : LocalDate.now();
                mdrService.onDisciplineRemovalRecorded(
                        ds,
                        actorUserId,
                        req.studentId(),
                        meta.schoolId(),
                        meta.schoolYearId(),
                        req.incidentId(),
                        actionId,
                        removalDays,
                        decisionDate,
                        meta.behaviorCode());
            }
        }

        return JdbcClient.create(ds)
                .sql("""
                        SELECT da.id, da.incident_id, da.student_id,
                               st.last_name + N', ' + st.first_name AS student_name,
                               da.action_type, da.removal_days, da.starts_on, da.ends_on,
                               da.restorative_plan, da.idea_mdr_required, da.idea_mdr_completed_on,
                               u.display_name AS decided_by_name, da.created_at
                        FROM dbo.discipline_actions da
                        JOIN dbo.students st ON st.id = da.student_id
                        JOIN dbo.users u ON u.id = da.decided_by_user_id
                        WHERE da.id = ?
                        """)
                .param(actionId)
                .query((rs, n) -> mapActionRow(rs))
                .single();
    }

    public void markParentNotified(DataSource ds, long actorUserId, long incidentId, long participantId, String method) {
        validateCode(DisciplineTaxonomy.NOTIFICATION_METHODS, method, "notification method");
        long schoolId = requireManageableIncidentSchool(ds, actorUserId, incidentId);
        if (schoolId <= 0) {
            throw new IllegalArgumentException("Incident not found.");
        }
        inAuditedTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.discipline_participants
                    SET parent_notified = 1,
                        parent_notified_at = SYSUTCDATETIME(),
                        parent_notification_method = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND incident_id = ?
                    """)) {
                ps.setString(1, method);
                ps.setLong(2, participantId);
                ps.setLong(3, incidentId);
                if (ps.executeUpdate() == 0) {
                    throw new IllegalArgumentException("Participant not found on this incident.");
                }
            }
            return null;
        });
    }

    public void updateStatus(DataSource ds, long actorUserId, long incidentId, String newStatus) {
        validateCode(DisciplineTaxonomy.STATUSES, newStatus, "status");
        requireManageableIncidentSchool(ds, actorUserId, incidentId);
        inAuditedTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.discipline_incidents
                    SET status = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setString(1, newStatus);
                ps.setLong(2, incidentId);
                ps.executeUpdate();
            }
            return null;
        });
    }

    /** Returns the V068 stay-put / IAES {@code action_status} for a single discipline action. */
    public String getActionStatus(DataSource ds, long actionId) {
        return JdbcClient.create(ds)
                .sql("SELECT action_status FROM dbo.discipline_actions WHERE id = ?")
                .param(actionId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Discipline action not found."));
    }

    /** Returns a map of {@code actionId -> action_status} for all actions on {@code incidentId}. */
    public Map<Long, String> listActionStatusesForIncident(DataSource ds, long incidentId) {
        Map<Long, String> out = new LinkedHashMap<>();
        JdbcClient.create(ds)
                .sql("SELECT id, action_status FROM dbo.discipline_actions WHERE incident_id = ?")
                .param(incidentId)
                .query((rs, n) -> {
                    out.put(rs.getLong("id"), rs.getString("action_status"));
                    return null;
                })
                .list();
        return Map.copyOf(out);
    }

    /**
     * Direct MDR completion without a formal 2-prong determination in {@code dbo.sped_mdr_reviews} is
     * strictly prohibited under IDEA 34 CFR 300.530(e). Only permits syncing {@code idea_mdr_completed_on}
     * when a completed {@code dbo.sped_mdr_reviews} record already exists for the action's student.
     */
    public void completeMdr(DataSource ds, long actorUserId, long incidentId, long actionId, LocalDate completedOn) {
        Objects.requireNonNull(completedOn, "completedOn");
        requireManageableIncidentSchool(ds, actorUserId, incidentId);
        Integer completedFormalMdr = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.sped_mdr_reviews m
                        JOIN dbo.discipline_actions da ON da.id = ? AND da.incident_id = ?
                        WHERE m.student_id = da.student_id
                          AND m.status = N'completed'
                          AND m.mdr_held_on IS NOT NULL
                        """)
                .params(actionId, incidentId)
                .query(Integer.class)
                .single();
        if (completedFormalMdr == null || completedFormalMdr == 0) {
            throw new IllegalStateException(
                    "Direct MDR completion is prohibited under 34 CFR 300.530(e); complete the formal "
                            + "2-prong determination in the Special Education MDR workflow first.");
        }
        inAuditedTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.discipline_actions
                    SET idea_mdr_completed_on = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND incident_id = ? AND idea_mdr_required = 1
                    """)) {
                ps.setDate(1, Date.valueOf(completedOn));
                ps.setLong(2, actionId);
                ps.setLong(3, incidentId);
                if (ps.executeUpdate() == 0) {
                    throw new IllegalArgumentException("Action with open MDR requirement not found.");
                }
            }
            return null;
        });
    }

    private long requireManageableIncidentSchool(DataSource ds, long actorUserId, long incidentId) {
        Long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.discipline_incidents WHERE id = ?")
                .param(incidentId).query(Long.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("Incident not found."));
        if (!access.accessFor(ds, actorUserId).canManageSchool(schoolId)) {
            throw new SecurityException("Not authorized to manage incidents for this school");
        }
        return schoolId;
    }

    private static void validateCode(Map<String, String> allowed, String code, String label) {
        if (code == null || !allowed.containsKey(code)) {
            throw new IllegalArgumentException("Invalid " + label + " value.");
        }
    }

    private static BigDecimal scale2(BigDecimal v) {
        return v == null ? ZERO : v.setScale(2, RoundingMode.HALF_UP);
    }

    private static IncidentRow mapIncidentRow(ResultSet rs) throws SQLException {
        return new IncidentRow(
                rs.getLong("id"),
                rs.getString("incident_number"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getDate("occurred_on").toLocalDate(),
                rs.getString("occurred_time"),
                rs.getString("location_code"),
                rs.getString("behavior_code"),
                rs.getString("severity"),
                rs.getBoolean("seclusion_used"),
                rs.getBoolean("restraint_used"),
                rs.getString("status"),
                rs.getString("summary"),
                rs.getInt("participant_count"),
                scale2(rs.getBigDecimal("total_removal_days")),
                rs.getInt("mdr_open") > 0);
    }

    private static ActionRow mapActionRow(ResultSet rs) throws SQLException {
        Date starts = rs.getDate("starts_on");
        Date ends = rs.getDate("ends_on");
        Date mdrDone = rs.getDate("idea_mdr_completed_on");
        return new ActionRow(
                rs.getLong("id"),
                rs.getLong("incident_id"),
                rs.getLong("student_id"),
                rs.getString("student_name"),
                rs.getString("action_type"),
                scale2(rs.getBigDecimal("removal_days")),
                starts == null ? null : starts.toLocalDate(),
                ends == null ? null : ends.toLocalDate(),
                rs.getString("restorative_plan"),
                rs.getBoolean("idea_mdr_required"),
                mdrDone == null ? null : mdrDone.toLocalDate(),
                rs.getString("decided_by_name"),
                rs.getTimestamp("created_at").toInstant());
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection conn) throws SQLException;
    }

    private static <T> T inAuditedTransaction(DataSource ds, long actorUserId, SqlWork<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    T result = work.run(conn);
                    conn.commit();
                    return result;
                } catch (Exception e) {
                    try {
                        conn.rollback();
                    } catch (SQLException ignored) {}
                    if (e instanceof RuntimeException re) {
                        throw re;
                    }
                    if (e instanceof SQLException se) {
                        throw se;
                    }
                    throw new IllegalStateException("Discipline database operation failed", e);
                } finally {
                    try {
                        conn.setAutoCommit(prevAutoCommit);
                    } catch (SQLException ignored) {}
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Discipline database connection failed", e);
        }
    }
}
