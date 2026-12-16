package org.hydrogen.domain.discipline;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.SeclusionRestraintReportDocument;
import org.hydrogen.documents.SeclusionRestraintReportRenderer;
import org.hydrogen.documents.StudentHeader;
import org.hydrogen.domain.discipline.DisciplineModels.StudentOption;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.AnnualDisaggregatedRow;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.CreateEmergencyInterventionPlanCommand;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.EmergencyInterventionPlan;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.RecordDebriefCommand;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.RecordSeclusionRestraintCommand;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.SeclusionRestraintDeskMetrics;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.SeclusionRestraintDeskView;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.SeclusionRestraintEvent;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.StaffObserverOption;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Domain service implementing Michigan {@code MCL 380.1307}–{@code 380.1307h} (PA 394–402 of 2016)
 * emergency seclusion and emergency physical restraint compliance workflows:
 * <ul>
 *   <li>Permission-gated via {@code discipline.seclusion_restraint_manage} and
 *       {@code discipline.seclusion_restraint_view} (V068);</li>
 *   <li>Computes {@code written_report_due_on = min(next school day, occurredOn + 7 calendar days)};</li>
 *   <li>Flags {@code prohibited_practice_flagged = 1} for prone, mechanical, chemical, corporal punishment,
 *       or other prohibited holds for immediate compliance escalation;</li>
 *   <li>Enforces continuous adult observation verification on emergency interventions;</li>
 *   <li>Auto-flags {@code eip_required = 1} on pattern (&gt;= 2 events in the same school year);</li>
 *   <li>Manages {@code dbo.emergency_intervention_plans}, generates statutory {@code MCL 380.1307d}
 *       Parent Written Report PDFs, and exports annual disaggregated {@code MCL 380.1307f} CSV reports.</li>
 * </ul>
 */
public class SeclusionRestraintService {

    public static final String PERM_MANAGE = "discipline.seclusion_restraint_manage";
    public static final String PERM_VIEW = "discipline.seclusion_restraint_view";

    public static final Set<String> VALID_EVENT_KINDS = Set.of(
            "emergency_seclusion", "emergency_restraint");
    public static final Set<String> VALID_PROHIBITED_KINDS = Set.of(
            "prone", "mechanical", "chemical", "corporal_punishment", "other_prohibited");
    public static final Set<String> VALID_EIP_STATUSES = Set.of(
            "active", "reviewed", "retired");

    private static final Set<String> INSTRUCTIONAL_DAY_TYPES = Set.of(
            "instructional", "half_day", "count_day", "delayed_start", "early_release_weather");

    public record AccessScope(
            boolean canView,
            boolean canManage,
            boolean districtWideView,
            Set<Long> viewableSchoolIds,
            boolean districtWideManage,
            Set<Long> manageableSchoolIds) {

        public boolean canViewSchool(long schoolId) {
            return canView && (districtWideView || viewableSchoolIds.contains(schoolId));
        }

        public boolean canManageSchool(long schoolId) {
            return canManage && (districtWideManage || manageableSchoolIds.contains(schoolId));
        }
    }

    public AccessScope accessFor(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return new AccessScope(false, false, false, Set.of(), false, Set.of());
        }
        record Row(Long schoolId, String permissionKey) {}
        List<Row> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT ura.school_id, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key IN (N'discipline.seclusion_restraint_manage', N'discipline.seclusion_restraint_view')
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return new Row(rs.wasNull() ? null : s, rs.getString("permission_key"));
                })
                .list();

        boolean districtView = false;
        boolean districtManage = false;
        Set<Long> viewSchools = new LinkedHashSet<>();
        Set<Long> manageSchools = new LinkedHashSet<>();
        for (Row row : rows) {
            if (PERM_MANAGE.equals(row.permissionKey())) {
                if (row.schoolId() == null) {
                    districtManage = true;
                    districtView = true;
                } else {
                    manageSchools.add(row.schoolId());
                    viewSchools.add(row.schoolId());
                }
            } else if (PERM_VIEW.equals(row.permissionKey())) {
                if (row.schoolId() == null) {
                    districtView = true;
                } else {
                    viewSchools.add(row.schoolId());
                }
            }
        }
        boolean canView = districtView || !viewSchools.isEmpty();
        boolean canManage = districtManage || !manageSchools.isEmpty();
        return new AccessScope(
                canView, canManage, districtView, Set.copyOf(viewSchools), districtManage, Set.copyOf(manageSchools));
    }

    /**
     * Computes the statutory Michigan {@code MCL 380.1307d} Parent Written Report due date:
     * {@code min(next school day, occurredOn + 7 calendar days)}.
     */
    public LocalDate computeWrittenReportDueOn(DataSource ds, long schoolId, LocalDate occurredOn) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(occurredOn, "occurredOn");
        CalendarWindow cal = loadCalendarWindow(JdbcClient.create(ds), schoolId, occurredOn);
        LocalDate nextSchoolDay = MichiganSpecialProgramsPack.INSTANCE.addInstructionalDays(
                occurredOn, 1, cal.instructional(), cal.nonSchool());
        LocalDate sevenCalendarDays = occurredOn.plusDays(7);
        return nextSchoolDay.isBefore(sevenCalendarDays) ? nextSchoolDay : sevenCalendarDays;
    }

    public SeclusionRestraintDeskView loadDesk(DataSource ds, long actorUserId, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        AccessScope scope = accessFor(ds, actorUserId);
        if (!scope.canView()) {
            throw new SecurityException("Not authorized to view seclusion and restraint records");
        }
        if (schoolIdFilter != null && schoolIdFilter > 0 && !scope.canViewSchool(schoolIdFilter)) {
            throw new SecurityException("School is outside your authorized seclusion and restraint scope");
        }

        List<SeclusionRestraintEvent> events = listEventsInternal(ds, scope, schoolIdFilter, null);
        List<EmergencyInterventionPlan> plans = listPlansInternal(ds, scope, schoolIdFilter, null);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);

        int seclusionCount = 0;
        int restraintCount = 0;
        int prohibitedCount = 0;
        int overdueCount = 0;
        int eipReqCount = 0;
        for (SeclusionRestraintEvent ev : events) {
            if ("emergency_seclusion".equalsIgnoreCase(ev.eventKind())) {
                seclusionCount++;
            } else {
                restraintCount++;
            }
            if (ev.prohibitedPracticeFlagged()) {
                prohibitedCount++;
            }
            if (ev.writtenReportOverdue(today)) {
                overdueCount++;
            }
            if (ev.eipRequired()) {
                eipReqCount++;
            }
        }
        int activeEipCount = (int) plans.stream().filter(p -> "active".equalsIgnoreCase(p.status())).count();

        SeclusionRestraintDeskMetrics metrics = new SeclusionRestraintDeskMetrics(
                events.size(), seclusionCount, restraintCount, prohibitedCount, overdueCount, eipReqCount, activeEipCount);
        return new SeclusionRestraintDeskView(
                scope.canView(), scope.canManage(), scope.districtWideView(), metrics, events, plans);
    }

    public Optional<SeclusionRestraintEvent> getEvent(DataSource ds, long actorUserId, long eventId) {
        Objects.requireNonNull(ds, "ds");
        AccessScope scope = accessFor(ds, actorUserId);
        if (!scope.canView()) {
            throw new SecurityException("Not authorized to view seclusion and restraint records");
        }
        Optional<SeclusionRestraintEvent> found = loadEventById(JdbcClient.create(ds), eventId);
        if (found.isPresent() && !scope.canViewSchool(found.get().schoolId())) {
            throw new SecurityException("Seclusion/restraint event is outside your assigned school scope");
        }
        return found;
    }

    public SeclusionRestraintEvent recordEvent(
            DataSource ds, long actorUserId, RecordSeclusionRestraintCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        AccessScope scope = accessFor(ds, actorUserId);
        if (!scope.canManageSchool(cmd.schoolId())) {
            throw new SecurityException("Not authorized to record seclusion or restraint events for this school");
        }
        String eventKind = normalizeEnum(cmd.eventKind(), VALID_EVENT_KINDS, "event_kind");
        if (cmd.occurredAt() == null || cmd.endedAt() == null) {
            throw new IllegalArgumentException("occurred_at and ended_at timestamps are required.");
        }
        if (cmd.endedAt().isBefore(cmd.occurredAt())) {
            throw new IllegalArgumentException("ended_at must be on or after occurred_at.");
        }
        long minutesLong = Duration.between(cmd.occurredAt(), cmd.endedAt()).toMinutes();
        if (minutesLong > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Duration exceeds supported bounds.");
        }
        int durationMinutes = (int) minutesLong;

        String prohibitedKind = (cmd.prohibitedPracticeKind() == null || cmd.prohibitedPracticeKind().isBlank())
                ? null
                : normalizeEnum(cmd.prohibitedPracticeKind(), VALID_PROHIBITED_KINDS, "prohibited_practice_kind");
        boolean prohibitedFlagged = prohibitedKind != null;

        if (!prohibitedFlagged && !cmd.continuousObservationVerified()) {
            throw new IllegalArgumentException(
                    "Continuous adult observation must be verified under MCL 380.1307c (or flag a prohibited practice escalation).");
        }

        String justification = requireTrimmed(cmd.emergencyJustification(), "emergency_justification", 1000);
        if (cmd.observerUserId() <= 0) {
            throw new IllegalArgumentException("observer_user_id is required.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        verifyStudentAndObserver(jdbc, cmd.studentId(), cmd.observerUserId(), cmd.disciplineIncidentId());

        LocalDate occurredOn = cmd.occurredAt().atOffset(ZoneOffset.UTC).toLocalDate();
        LocalDate writtenReportDueOn = computeWrittenReportDueOn(ds, cmd.schoolId(), occurredOn);

        long eventId = inAuditedTransaction(ds, actorUserId, conn -> {
            int priorEventsInYear = countStudentEventsInSchoolYear(conn, cmd.studentId(), occurredOn);
            boolean eipRequired = (priorEventsInYear + 1) >= 2;

            long insertedId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.seclusion_restraint_events (
                        student_id, school_id, discipline_incident_id, event_kind,
                        occurred_at, ended_at, duration_minutes,
                        prohibited_practice_flagged, prohibited_practice_kind,
                        continuous_observation_verified, observer_user_id,
                        emergency_justification, parent_verbal_notice_at,
                        written_report_due_on, eip_required, recorded_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, cmd.studentId());
                ps.setLong(2, cmd.schoolId());
                setNullableLong(ps, 3, cmd.disciplineIncidentId());
                ps.setString(4, eventKind);
                ps.setTimestamp(5, toUtcTimestamp(cmd.occurredAt()));
                ps.setTimestamp(6, toUtcTimestamp(cmd.endedAt()));
                ps.setInt(7, durationMinutes);
                ps.setBoolean(8, prohibitedFlagged);
                setNullableString(ps, 9, prohibitedKind);
                ps.setBoolean(10, cmd.continuousObservationVerified());
                ps.setLong(11, cmd.observerUserId());
                ps.setString(12, justification);
                setNullableTimestamp(ps, 13, cmd.parentVerbalNoticeAt());
                ps.setDate(14, Date.valueOf(writtenReportDueOn));
                ps.setBoolean(15, eipRequired);
                ps.setLong(16, actorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into seclusion_restraint_events returned no key");
                    }
                    insertedId = keys.getLong(1);
                }
            }
            return insertedId;
        });

        return loadEventById(JdbcClient.create(ds), eventId)
                .orElseThrow(() -> new IllegalStateException("Recorded seclusion/restraint event not found"));
    }

    public SeclusionRestraintEvent recordParentVerbalNotice(
            DataSource ds, long actorUserId, long eventId, Instant noticedAt) {
        Objects.requireNonNull(ds, "ds");
        SeclusionRestraintEvent existing = requireManageableEvent(ds, actorUserId, eventId);
        Instant effective = noticedAt != null ? noticedAt : Instant.now();
        inAuditedTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.seclusion_restraint_events
                    SET parent_verbal_notice_at = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setTimestamp(1, toUtcTimestamp(effective));
                ps.setLong(2, existing.id());
                ps.executeUpdate();
            }
            return null;
        });
        return loadEventById(JdbcClient.create(ds), eventId).orElseThrow();
    }

    public SeclusionRestraintEvent recordWrittenReportSent(
            DataSource ds, long actorUserId, long eventId, Instant sentAt) {
        Objects.requireNonNull(ds, "ds");
        SeclusionRestraintEvent existing = requireManageableEvent(ds, actorUserId, eventId);
        Instant effective = sentAt != null ? sentAt : Instant.now();
        inAuditedTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.seclusion_restraint_events
                    SET written_report_sent_at = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setTimestamp(1, toUtcTimestamp(effective));
                ps.setLong(2, existing.id());
                ps.executeUpdate();
            }
            return null;
        });
        return loadEventById(JdbcClient.create(ds), eventId).orElseThrow();
    }

    public SeclusionRestraintEvent recordDebrief(
            DataSource ds, long actorUserId, long eventId, RecordDebriefCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SeclusionRestraintEvent existing = requireManageableEvent(ds, actorUserId, eventId);
        LocalDate completedOn = cmd.debriefCompletedOn() != null ? cmd.debriefCompletedOn() : LocalDate.now(ZoneOffset.UTC);
        String notes = requireTrimmed(cmd.debriefNotes(), "debrief_notes", 1000);
        inAuditedTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.seclusion_restraint_events
                    SET debrief_completed_on = ?, debrief_notes = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setDate(1, Date.valueOf(completedOn));
                ps.setString(2, notes);
                ps.setLong(3, existing.id());
                ps.executeUpdate();
            }
            return null;
        });
        return loadEventById(JdbcClient.create(ds), eventId).orElseThrow();
    }

    public EmergencyInterventionPlan createEmergencyInterventionPlan(
            DataSource ds, long actorUserId, CreateEmergencyInterventionPlanCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        AccessScope scope = accessFor(ds, actorUserId);
        if (!scope.canManageSchool(cmd.schoolId())) {
            throw new SecurityException("Not authorized to create Emergency Intervention Plans for this school");
        }
        LocalDate developedOn = cmd.developedOn() != null ? cmd.developedOn() : LocalDate.now(ZoneOffset.UTC);
        String summary = requireTrimmed(cmd.planSummary(), "plan_summary", 2000);
        String status = (cmd.status() == null || cmd.status().isBlank())
                ? "active"
                : normalizeEnum(cmd.status(), VALID_EIP_STATUSES, "status");

        long eipId = inAuditedTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.emergency_intervention_plans (
                        student_id, school_id, developed_on, parent_consulted,
                        medical_review_completed, plan_summary, status, created_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, cmd.studentId());
                ps.setLong(2, cmd.schoolId());
                ps.setDate(3, Date.valueOf(developedOn));
                ps.setBoolean(4, cmd.parentConsulted());
                ps.setBoolean(5, cmd.medicalReviewCompleted());
                ps.setString(6, summary);
                ps.setString(7, status);
                ps.setLong(8, actorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into emergency_intervention_plans returned no key");
                    }
                    return keys.getLong(1);
                }
            }
        });

        return loadPlanById(JdbcClient.create(ds), eipId)
                .orElseThrow(() -> new IllegalStateException("Created Emergency Intervention Plan not found"));
    }

    public EmergencyInterventionPlan updateEmergencyInterventionPlanStatus(
            DataSource ds, long actorUserId, long eipId, String newStatus) {
        Objects.requireNonNull(ds, "ds");
        String status = normalizeEnum(newStatus, VALID_EIP_STATUSES, "status");
        EmergencyInterventionPlan existing = loadPlanById(JdbcClient.create(ds), eipId)
                .orElseThrow(() -> new IllegalArgumentException("Emergency Intervention Plan not found."));
        AccessScope scope = accessFor(ds, actorUserId);
        if (!scope.canManageSchool(existing.schoolId())) {
            throw new SecurityException("Not authorized to update Emergency Intervention Plans for this school");
        }
        inAuditedTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE dbo.emergency_intervention_plans SET status = ? WHERE id = ?")) {
                ps.setString(1, status);
                ps.setLong(2, eipId);
                ps.executeUpdate();
            }
            return null;
        });
        return loadPlanById(JdbcClient.create(ds), eipId).orElseThrow();
    }

    /** Generates the formal statutory {@code MCL 380.1307d} Parent Written Report PDF bytes. */
    public byte[] renderParentWrittenReportPdf(
            DataSource ds,
            String districtName,
            String stateDistrictCode,
            long actorUserId,
            long eventId,
            SeclusionRestraintReportRenderer renderer) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(renderer, "renderer");
        SeclusionRestraintEvent ev = getEvent(ds, actorUserId, eventId)
                .orElseThrow(() -> new IllegalArgumentException("Seclusion/restraint event not found."));

        JdbcClient jdbc = JdbcClient.create(ds);
        record StudentMeta(String firstName, String lastName, LocalDate birthDate, String sisId, String uic,
                String gradeLevel, Integer gradYear, String buildingCode) {}
        StudentMeta meta = jdbc.sql("""
                        SELECT st.first_name, st.last_name, st.birth_date, st.sis_id, st.uic,
                               st.grade_level, st.graduation_cohort_year, sc.state_school_code
                        FROM dbo.students st
                        JOIN dbo.schools sc ON sc.id = ?
                        WHERE st.id = ?
                        """)
                .params(ev.schoolId(), ev.studentId())
                .query((rs, n) -> {
                    int gy = rs.getInt("graduation_cohort_year");
                    Integer gradYear = rs.wasNull() ? null : gy;
                    return new StudentMeta(
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            localDate(rs.getDate("birth_date")),
                            rs.getString("sis_id"),
                            rs.getString("uic"),
                            rs.getString("grade_level"),
                            gradYear,
                            rs.getString("state_school_code"));
                })
                .single();

        DistrictHeader districtHeader = new DistrictHeader(
                districtName == null || districtName.isBlank() ? "District" : districtName.trim(),
                stateDistrictCode == null ? "" : stateDistrictCode.trim(),
                ev.schoolName(),
                meta.buildingCode() == null ? "" : meta.buildingCode().trim());
        StudentHeader studentHeader = new StudentHeader(
                meta.firstName(),
                meta.lastName(),
                meta.birthDate(),
                meta.sisId(),
                meta.uic() == null ? "" : meta.uic(),
                meta.gradeLevel() == null ? "" : meta.gradeLevel(),
                meta.gradYear(),
                null);

        SeclusionRestraintReportDocument doc = new SeclusionRestraintReportDocument(
                districtHeader,
                studentHeader,
                ev.id(),
                ev.incidentNumber(),
                ev.eventKind(),
                ev.occurredAt(),
                ev.endedAt(),
                ev.durationMinutes(),
                ev.continuousObservationVerified(),
                ev.observerName(),
                ev.emergencyJustification(),
                ev.prohibitedPracticeFlagged(),
                ev.prohibitedPracticeKind(),
                ev.parentVerbalNoticeAt(),
                ev.writtenReportDueOn(),
                ev.writtenReportSentAt(),
                ev.debriefCompletedOn(),
                ev.debriefNotes(),
                ev.eipRequired(),
                LocalDate.now(ZoneOffset.UTC));

        return renderer.renderPdf(doc);
    }

    /**
     * Exports the annual disaggregated Michigan {@code MCL 380.1307f} seclusion &amp; restraint summary
     * as UTF-8 CSV (disaggregated by school, overall, grade level, gender, and IDEA/504 plan status).
     */
    public byte[] exportAnnualDisaggregatedCsv(DataSource ds, long actorUserId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        AccessScope scope = accessFor(ds, actorUserId);
        if (!scope.canView()) {
            throw new SecurityException("Not authorized to export seclusion and restraint annual reports");
        }
        List<AnnualDisaggregatedRow> rows = buildAnnualDisaggregatedSummary(ds, scope, schoolYearId);
        StringBuilder csv = new StringBuilder();
        csv.append("school_id,school_name,subgroup_category,subgroup_value,total_events,")
                .append("emergency_seclusion_count,emergency_restraint_count,unique_students,prohibited_practice_flagged_count\n");
        for (AnnualDisaggregatedRow r : rows) {
            csv.append(r.schoolId()).append(',')
                    .append(csvCell(r.schoolName())).append(',')
                    .append(csvCell(r.subgroupCategory())).append(',')
                    .append(csvCell(r.subgroupValue())).append(',')
                    .append(r.totalEvents()).append(',')
                    .append(r.seclusionEvents()).append(',')
                    .append(r.restraintEvents()).append(',')
                    .append(r.uniqueStudents()).append(',')
                    .append(r.prohibitedFlaggedCount()).append('\n');
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    public List<AnnualDisaggregatedRow> buildAnnualDisaggregatedSummary(
            DataSource ds, AccessScope scope, Long schoolYearId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate startsOn = null;
        LocalDate endsOn = null;
        if (schoolYearId != null && schoolYearId > 0) {
            record Yr(LocalDate s, LocalDate e) {}
            Optional<Yr> yr = jdbc.sql("SELECT starts_on, ends_on FROM dbo.school_years WHERE id = ?")
                    .param(schoolYearId)
                    .query((rs, n) -> new Yr(localDate(rs.getDate(1)), localDate(rs.getDate(2))))
                    .optional();
            if (yr.isPresent()) {
                startsOn = yr.get().s();
                endsOn = yr.get().e();
            }
        }

        StringBuilder sql = new StringBuilder("""
                SELECT e.school_id,
                       sc.name AS school_name,
                       e.student_id,
                       e.event_kind,
                       e.prohibited_practice_flagged,
                       COALESCE(NULLIF(LTRIM(RTRIM(st.grade_level)), N''), N'Unspecified') AS grade_level,
                       COALESCE(NULLIF(LTRIM(RTRIM(st.gender)), N''), N'Unspecified') AS gender,
                       CASE WHEN EXISTS (
                           SELECT 1 FROM dbo.support_plans sp
                           WHERE sp.student_id = e.student_id
                             AND sp.plan_type IN (N'iep', N'plan_504')
                             AND sp.status = N'active'
                       ) THEN N'IEP_or_504' ELSE N'General_Education' END AS sped_group
                FROM dbo.seclusion_restraint_events e
                JOIN dbo.schools sc ON sc.id = e.school_id
                JOIN dbo.students st ON st.id = e.student_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (!scope.districtWideView()) {
            if (scope.viewableSchoolIds().isEmpty()) {
                return List.of();
            }
            String placeholders = scope.viewableSchoolIds().stream().map(id -> "?").collect(Collectors.joining(","));
            sql.append(" AND e.school_id IN (").append(placeholders).append(")");
            params.addAll(scope.viewableSchoolIds());
        }
        if (startsOn != null && endsOn != null) {
            sql.append(" AND CAST(e.occurred_at AS DATE) >= ? AND CAST(e.occurred_at AS DATE) <= ?");
            params.add(Date.valueOf(startsOn));
            params.add(Date.valueOf(endsOn));
        }

        record RawEv(long schoolId, String schoolName, long studentId, String eventKind,
                boolean prohibited, String gradeLevel, String gender, String spedGroup) {}
        List<RawEv> raw = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new RawEv(
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getLong("student_id"),
                        rs.getString("event_kind"),
                        rs.getBoolean("prohibited_practice_flagged"),
                        rs.getString("grade_level"),
                        rs.getString("gender"),
                        rs.getString("sped_group")))
                .list();

        record BucketKey(long schoolId, String schoolName, String category, String value) {}
        class Acc {
            int total;
            int seclusion;
            int restraint;
            int prohibited;
            final Set<Long> students = new LinkedHashSet<>();

            void add(RawEv r) {
                total++;
                if ("emergency_seclusion".equalsIgnoreCase(r.eventKind())) {
                    seclusion++;
                } else {
                    restraint++;
                }
                if (r.prohibited()) {
                    prohibited++;
                }
                students.add(r.studentId());
            }
        }

        Map<BucketKey, Acc> buckets = new LinkedHashMap<>();
        for (RawEv r : raw) {
            buckets.computeIfAbsent(new BucketKey(r.schoolId(), r.schoolName(), "overall", "All Students"), k -> new Acc()).add(r);
            buckets.computeIfAbsent(new BucketKey(r.schoolId(), r.schoolName(), "grade_level", r.gradeLevel()), k -> new Acc()).add(r);
            buckets.computeIfAbsent(new BucketKey(r.schoolId(), r.schoolName(), "gender", r.gender()), k -> new Acc()).add(r);
            buckets.computeIfAbsent(new BucketKey(r.schoolId(), r.schoolName(), "program_status", r.spedGroup()), k -> new Acc()).add(r);
        }

        List<AnnualDisaggregatedRow> out = new ArrayList<>(buckets.size());
        for (Map.Entry<BucketKey, Acc> entry : buckets.entrySet()) {
            BucketKey k = entry.getKey();
            Acc a = entry.getValue();
            out.add(new AnnualDisaggregatedRow(
                    k.schoolId(), k.schoolName(), k.category(), k.value(),
                    a.total, a.seclusion, a.restraint, a.students.size(), a.prohibited));
        }
        return List.copyOf(out);
    }

    public List<StudentOption> listSelectableStudents(DataSource ds, long actorUserId) {
        AccessScope scope = accessFor(ds, actorUserId);
        if (!scope.canManage()) {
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
        if (!scope.districtWideManage()) {
            String placeholders = scope.manageableSchoolIds().stream().map(id -> "?").collect(Collectors.joining(","));
            sql.append(" AND st.school_id IN (").append(placeholders).append(")");
            params.addAll(scope.manageableSchoolIds());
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

    public List<StaffObserverOption> listActiveObservers(DataSource ds, long actorUserId) {
        AccessScope scope = accessFor(ds, actorUserId);
        if (!scope.canManage()) {
            return List.of();
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP 200 id, display_name, email
                        FROM dbo.users
                        WHERE status = N'active'
                        ORDER BY display_name ASC, id ASC
                        """)
                .query((rs, n) -> new StaffObserverOption(
                        rs.getLong("id"), rs.getString("display_name"), rs.getString("email")))
                .list();
    }

    // ---- Internal Queries & Helpers --------------------------------------------------------------------

    private static final String EVENT_SELECT_SQL = """
            SELECT e.id, e.student_id, st.sis_id,
                   st.last_name + N', ' + st.first_name AS student_name, st.grade_level,
                   e.school_id, sc.name AS school_name,
                   e.discipline_incident_id, di.incident_number,
                   e.event_kind, e.occurred_at, e.ended_at, e.duration_minutes,
                   e.prohibited_practice_flagged, e.prohibited_practice_kind,
                   e.continuous_observation_verified, e.observer_user_id,
                   obs.display_name AS observer_name, e.emergency_justification,
                   e.parent_verbal_notice_at, e.written_report_due_on, e.written_report_sent_at,
                   e.debrief_completed_on, e.debrief_notes, e.eip_required,
                   e.recorded_by_user_id, rec.display_name AS recorded_by_name,
                   e.created_at, e.updated_at
            FROM dbo.seclusion_restraint_events e
            JOIN dbo.students st ON st.id = e.student_id
            JOIN dbo.schools sc ON sc.id = e.school_id
            JOIN dbo.users obs ON obs.id = e.observer_user_id
            LEFT JOIN dbo.discipline_incidents di ON di.id = e.discipline_incident_id
            LEFT JOIN dbo.users rec ON rec.id = e.recorded_by_user_id
            """;

    private static final String PLAN_SELECT_SQL = """
            SELECT p.id, p.student_id, st.sis_id,
                   st.last_name + N', ' + st.first_name AS student_name,
                   p.school_id, sc.name AS school_name,
                   p.developed_on, p.parent_consulted, p.medical_review_completed,
                   p.plan_summary, p.status, p.created_by_user_id,
                   u.display_name AS created_by_name, p.created_at
            FROM dbo.emergency_intervention_plans p
            JOIN dbo.students st ON st.id = p.student_id
            JOIN dbo.schools sc ON sc.id = p.school_id
            LEFT JOIN dbo.users u ON u.id = p.created_by_user_id
            """;

    private Optional<SeclusionRestraintEvent> loadEventById(JdbcClient jdbc, long eventId) {
        return jdbc.sql(EVENT_SELECT_SQL + " WHERE e.id = ?")
                .param(eventId)
                .query((rs, n) -> mapEvent(rs))
                .optional();
    }

    private Optional<EmergencyInterventionPlan> loadPlanById(JdbcClient jdbc, long eipId) {
        return jdbc.sql(PLAN_SELECT_SQL + " WHERE p.id = ?")
                .param(eipId)
                .query((rs, n) -> mapPlan(rs))
                .optional();
    }

    private List<SeclusionRestraintEvent> listEventsInternal(
            DataSource ds, AccessScope scope, Long schoolIdFilter, Long studentIdFilter) {
        StringBuilder sql = new StringBuilder(EVENT_SELECT_SQL + " WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (!scope.districtWideView()) {
            if (scope.viewableSchoolIds().isEmpty()) {
                return List.of();
            }
            String placeholders = scope.viewableSchoolIds().stream().map(id -> "?").collect(Collectors.joining(","));
            sql.append(" AND e.school_id IN (").append(placeholders).append(")");
            params.addAll(scope.viewableSchoolIds());
        }
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND e.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (studentIdFilter != null && studentIdFilter > 0) {
            sql.append(" AND e.student_id = ?");
            params.add(studentIdFilter);
        }
        sql.append(" ORDER BY e.occurred_at DESC, e.id DESC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> mapEvent(rs)).list();
    }

    private List<EmergencyInterventionPlan> listPlansInternal(
            DataSource ds, AccessScope scope, Long schoolIdFilter, Long studentIdFilter) {
        StringBuilder sql = new StringBuilder(PLAN_SELECT_SQL + " WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (!scope.districtWideView()) {
            if (scope.viewableSchoolIds().isEmpty()) {
                return List.of();
            }
            String placeholders = scope.viewableSchoolIds().stream().map(id -> "?").collect(Collectors.joining(","));
            sql.append(" AND p.school_id IN (").append(placeholders).append(")");
            params.addAll(scope.viewableSchoolIds());
        }
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND p.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (studentIdFilter != null && studentIdFilter > 0) {
            sql.append(" AND p.student_id = ?");
            params.add(studentIdFilter);
        }
        sql.append(" ORDER BY CASE p.status WHEN N'active' THEN 0 WHEN N'reviewed' THEN 1 ELSE 2 END, p.developed_on DESC, p.id DESC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> mapPlan(rs)).list();
    }

    private SeclusionRestraintEvent requireManageableEvent(DataSource ds, long actorUserId, long eventId) {
        SeclusionRestraintEvent ev = loadEventById(JdbcClient.create(ds), eventId)
                .orElseThrow(() -> new IllegalArgumentException("Seclusion/restraint event not found."));
        if (!accessFor(ds, actorUserId).canManageSchool(ev.schoolId())) {
            throw new SecurityException("Not authorized to update seclusion/restraint events for this school");
        }
        return ev;
    }

    private static void verifyStudentAndObserver(
            JdbcClient jdbc, long studentId, long observerUserId, Long incidentId) {
        Integer studentExists = jdbc.sql("SELECT COUNT(*) FROM dbo.students WHERE id = ?")
                .param(studentId).query(Integer.class).single();
        if (studentExists == null || studentExists == 0) {
            throw new IllegalArgumentException("Student not found.");
        }
        Integer observerExists = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(observerUserId).query(Integer.class).single();
        if (observerExists == null || observerExists == 0) {
            throw new IllegalArgumentException("Observer must be an active staff user.");
        }
        if (incidentId != null) {
            Integer incExists = jdbc.sql("SELECT COUNT(*) FROM dbo.discipline_incidents WHERE id = ?")
                    .param(incidentId).query(Integer.class).single();
            if (incExists == null || incExists == 0) {
                throw new IllegalArgumentException("Linked discipline incident not found.");
            }
        }
    }

    private static int countStudentEventsInSchoolYear(Connection conn, long studentId, LocalDate occurredOn)
            throws SQLException {
        LocalDate start = null;
        LocalDate end = null;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) starts_on, ends_on
                FROM dbo.school_years
                WHERE ? BETWEEN starts_on AND ends_on
                ORDER BY is_current DESC, id DESC
                """)) {
            ps.setDate(1, Date.valueOf(occurredOn));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    start = localDate(rs.getDate(1));
                    end = localDate(rs.getDate(2));
                }
            }
        }
        if (start == null || end == null) {
            int startYear = occurredOn.getMonthValue() >= 8 ? occurredOn.getYear() : occurredOn.getYear() - 1;
            start = LocalDate.of(startYear, 8, 1);
            end = LocalDate.of(startYear + 1, 7, 31);
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.seclusion_restraint_events
                WHERE student_id = ?
                  AND CAST(occurred_at AS DATE) >= ?
                  AND CAST(occurred_at AS DATE) <= ?
                """)) {
            ps.setLong(1, studentId);
            ps.setDate(2, Date.valueOf(start));
            ps.setDate(3, Date.valueOf(end));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private record CalendarWindow(Set<LocalDate> instructional, Set<LocalDate> nonSchool) {}

    private static CalendarWindow loadCalendarWindow(JdbcClient jdbc, long schoolId, LocalDate anchorDate) {
        Long yearId = jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.school_years
                        WHERE ? BETWEEN starts_on AND ends_on
                        ORDER BY is_current DESC, id DESC
                        """)
                .param(Date.valueOf(anchorDate))
                .query(Long.class)
                .optional()
                .orElseGet(() -> jdbc.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, id DESC")
                        .query(Long.class)
                        .optional()
                        .orElse(null));
        if (yearId == null) {
            return new CalendarWindow(Set.of(), Set.of());
        }
        Set<LocalDate> instructional = new LinkedHashSet<>();
        Set<LocalDate> nonSchool = new LinkedHashSet<>();
        jdbc.sql("""
                        SELECT calendar_date, day_type
                        FROM dbo.calendar_days
                        WHERE school_year_id = ?
                          AND (school_id = ? OR school_id IS NULL)
                        ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END, calendar_date ASC
                        """)
                .params(yearId, schoolId, schoolId)
                .query((rs, n) -> {
                    LocalDate day = localDate(rs.getDate("calendar_date"));
                    if (day != null && !instructional.contains(day) && !nonSchool.contains(day)) {
                        String dt = rs.getString("day_type");
                        if (dt != null && INSTRUCTIONAL_DAY_TYPES.contains(dt.trim().toLowerCase(Locale.ROOT))) {
                            instructional.add(day);
                        } else {
                            nonSchool.add(day);
                        }
                    }
                    return null;
                })
                .list();
        return new CalendarWindow(Set.copyOf(instructional), Set.copyOf(nonSchool));
    }

    private static SeclusionRestraintEvent mapEvent(ResultSet rs) throws SQLException {
        return new SeclusionRestraintEvent(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("student_name"),
                rs.getString("grade_level"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                nullableLong(rs, "discipline_incident_id"),
                rs.getString("incident_number"),
                rs.getString("event_kind"),
                utcInstant(rs, "occurred_at"),
                utcInstant(rs, "ended_at"),
                rs.getInt("duration_minutes"),
                rs.getBoolean("prohibited_practice_flagged"),
                rs.getString("prohibited_practice_kind"),
                rs.getBoolean("continuous_observation_verified"),
                rs.getLong("observer_user_id"),
                rs.getString("observer_name"),
                rs.getString("emergency_justification"),
                utcInstant(rs, "parent_verbal_notice_at"),
                localDate(rs.getDate("written_report_due_on")),
                utcInstant(rs, "written_report_sent_at"),
                localDate(rs.getDate("debrief_completed_on")),
                rs.getString("debrief_notes"),
                rs.getBoolean("eip_required"),
                nullableLong(rs, "recorded_by_user_id"),
                rs.getString("recorded_by_name"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static EmergencyInterventionPlan mapPlan(ResultSet rs) throws SQLException {
        return new EmergencyInterventionPlan(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("student_name"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                localDate(rs.getDate("developed_on")),
                rs.getBoolean("parent_consulted"),
                rs.getBoolean("medical_review_completed"),
                rs.getString("plan_summary"),
                rs.getString("status"),
                nullableLong(rs, "created_by_user_id"),
                rs.getString("created_by_name"),
                utcInstant(rs, "created_at"));
    }

    private static String normalizeEnum(String raw, Set<String> allowed, String field) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(norm)) {
            throw new IllegalArgumentException("Invalid " + field + ": " + raw);
        }
        return norm;
    }

    private static String requireTrimmed(String raw, String field, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new IllegalArgumentException(field + " must be at most " + maxLen + " characters.");
        }
        return trimmed;
    }

    private static String csvCell(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        boolean quote = value.indexOf(',') >= 0 || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0;
        return quote ? "\"" + value.replace("\"", "\"\"") + "\"" : value;
    }

    private static LocalDate localDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Instant utcInstant(ResultSet rs, String col) throws SQLException {
        LocalDateTime ldt = rs.getObject(col, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    private static Timestamp toUtcTimestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, val);
        }
    }

    private static void setNullableTimestamp(PreparedStatement ps, int idx, Instant val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(idx, toUtcTimestamp(val));
        }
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
                    throw new IllegalStateException("Seclusion & restraint database operation failed", e);
                } finally {
                    try {
                        conn.setAutoCommit(prevAutoCommit);
                    } catch (SQLException ignored) {}
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Seclusion & restraint database connection failed", e);
        }
    }
}
