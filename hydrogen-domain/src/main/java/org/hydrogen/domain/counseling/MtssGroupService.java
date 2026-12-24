package org.hydrogen.domain.counseling;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.counseling.CounselingAccessService.DeskAccess;
import org.hydrogen.domain.counseling.CounselingModels.StaffOption;
import org.hydrogen.domain.counseling.CounselingPhase2Models.LogFidelityRequest;
import org.hydrogen.domain.counseling.CounselingPhase2Models.RecordProbeRequest;
import org.hydrogen.domain.counseling.MtssGroupModels.AvailablePlanChoice;
import org.hydrogen.domain.counseling.MtssGroupModels.GroupMemberRow;
import org.hydrogen.domain.counseling.MtssGroupModels.GroupSummary;
import org.hydrogen.domain.counseling.MtssGroupModels.GroupWorkspaceView;
import org.hydrogen.domain.counseling.MtssGroupModels.LogGroupSessionResult;
import org.hydrogen.domain.counseling.MtssGroupModels.MemberSessionEntry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Small-group Tier 2/3 MTSS intervention group management and 20-second bulk session and progress-probe
 * logging ({@code dbo.mtss_intervention_groups} and {@code dbo.mtss_group_members}).
 *
 * <p>Delegates per-student fidelity and probe writes to {@link MtssInterventionService} so aimline
 * interpolation, trend classification, and audited FERPA writes stay identical to individual plan logging.
 */
@Service
public class MtssGroupService {

    private final CounselingAccessService access;
    private final CounselingCaseloadService caseloads;
    private final MtssInterventionService mtss;

    public MtssGroupService(
            CounselingAccessService access,
            CounselingCaseloadService caseloads,
            MtssInterventionService mtss) {
        this.access = Objects.requireNonNull(access, "access");
        this.caseloads = Objects.requireNonNull(caseloads, "caseloads");
        this.mtss = Objects.requireNonNull(mtss, "mtss");
    }

    public GroupWorkspaceView loadWorkspace(
            DataSource ds, long actorUserId, long schoolId, Long selectedGroupId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canOpenMtssPivot()) {
            throw new SecurityException("Not authorized to open MTSS intervention groups.");
        }
        if (schoolId > 0 && !canAccessSchool(ds, actorUserId, desk, schoolId)) {
            throw new SecurityException("Not authorized to view MTSS intervention groups for school " + schoolId);
        }

        long yearId = resolveCurrentSchoolYearId(ds);
        JdbcClient jdbc = JdbcClient.create(ds);

        List<GroupSummary> groups = queryActiveGroups(jdbc, actorUserId, desk, schoolId, yearId);
        GroupSummary selected = null;
        if (selectedGroupId != null && selectedGroupId > 0) {
            for (GroupSummary g : groups) {
                if (g.id() == selectedGroupId) {
                    selected = g;
                    break;
                }
            }
        }
        if (selected == null && !groups.isEmpty()) {
            selected = groups.getFirst();
        }

        List<GroupMemberRow> members = selected == null
                ? List.of()
                : queryGroupMembers(jdbc, selected.id());
        List<AvailablePlanChoice> availablePlans = selected == null
                ? List.of()
                : queryAvailablePlans(jdbc, actorUserId, desk, selected.id(), selected.schoolId(), yearId);

        Long staffSchoolId = schoolId > 0
                ? Long.valueOf(schoolId)
                : (selected != null ? Long.valueOf(selected.schoolId()) : null);
        List<StaffOption> staffOptions = queryAssignableStaff(jdbc, staffSchoolId);

        return new GroupWorkspaceView(groups, selected, members, availablePlans, staffOptions);
    }

    public long createGroup(
            DataSource ds,
            long actorUserId,
            long schoolId,
            String groupName,
            String tier,
            String domain,
            String scheduleLabel,
            String roomLabel,
            int plannedMinutes,
            Long leadUserId) {
        Objects.requireNonNull(ds, "ds");
        if (schoolId <= 0) {
            throw new IllegalArgumentException("Please select a school for this intervention group.");
        }
        requireSchoolWriteAccess(ds, actorUserId, schoolId);

        long yearId = resolveCurrentSchoolYearId(ds);
        if (yearId <= 0) {
            throw new IllegalArgumentException("We could not find an active school year.");
        }

        String normName = requireText(groupName, "Group name", 120);
        String normTier = requireEnum(tier, CounselingPhase2Models.VALID_MTSS_TIERS, "tier");
        String normDomain = requireEnum(domain, CounselingPhase2Models.VALID_MTSS_DOMAINS, "domain");
        String normSchedule = trimToNull(scheduleLabel, 80);
        String normRoom = trimToNull(roomLabel, 40);
        int minutes = plannedMinutes <= 0 ? 30 : plannedMinutes;
        if (minutes < 1 || minutes > 240) {
            throw new IllegalArgumentException("Planned session minutes must be between 1 and 240.");
        }
        long resolvedLeadId = (leadUserId != null && leadUserId > 0) ? leadUserId : actorUserId;

        boolean leadActive = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(resolvedLeadId)
                .query(Integer.class)
                .optional()
                .orElse(0) > 0;
        if (!leadActive) {
            throw new IllegalArgumentException("Selected lead interventionist was not found or is inactive.");
        }

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.mtss_intervention_groups (
                            school_id, school_year_id, group_name, tier, domain,
                            schedule_label, room_label, planned_minutes, lead_user_id,
                            active, created_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, SYSUTCDATETIME(), SYSUTCDATETIME())
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, schoolId);
                    ps.setLong(2, yearId);
                    ps.setString(3, normName);
                    ps.setString(4, normTier);
                    ps.setString(5, normDomain);
                    setNullableString(ps, 6, normSchedule);
                    setNullableString(ps, 7, normRoom);
                    ps.setInt(8, minutes);
                    ps.setLong(9, resolvedLeadId);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Failed to retrieve generated intervention group id.");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create MTSS intervention group", e);
        }
    }

    public long addMember(DataSource ds, long actorUserId, long groupId, long planId) {
        Objects.requireNonNull(ds, "ds");
        GroupHeader group = requireActiveGroupForWrite(ds, actorUserId, groupId);

        PlanRow plan = JdbcClient.create(ds)
                .sql("""
                        SELECT id, student_id, school_id, status
                        FROM dbo.mtss_intervention_plans
                        WHERE id = ?
                        """)
                .param(planId)
                .query((rs, n) -> new PlanRow(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        rs.getString("status")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("We could not find that MTSS intervention plan."));

        if (plan.schoolId() != group.schoolId()) {
            throw new IllegalArgumentException("Only intervention plans from the group's school can be added.");
        }
        if (!"active".equals(plan.status())) {
            throw new IllegalArgumentException("Only active MTSS intervention plans can be added to a group.");
        }

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement findActive = conn.prepareStatement("""
                        SELECT id FROM dbo.mtss_group_members
                        WHERE group_id = ? AND plan_id = ? AND active = 1
                        """)) {
                    findActive.setLong(1, groupId);
                    findActive.setLong(2, planId);
                    try (ResultSet rs = findActive.executeQuery()) {
                        if (rs.next()) {
                            return rs.getLong(1);
                        }
                    }
                }

                Long inactiveId = null;
                try (PreparedStatement findInactive = conn.prepareStatement("""
                        SELECT TOP (1) id FROM dbo.mtss_group_members
                        WHERE group_id = ? AND plan_id = ? AND active = 0
                        ORDER BY id DESC
                        """)) {
                    findInactive.setLong(1, groupId);
                    findInactive.setLong(2, planId);
                    try (ResultSet rs = findInactive.executeQuery()) {
                        if (rs.next()) {
                            inactiveId = rs.getLong(1);
                        }
                    }
                }

                long memberId;
                if (inactiveId != null) {
                    try (PreparedStatement reactivate = conn.prepareStatement("""
                            UPDATE dbo.mtss_group_members
                            SET active = 1, removed_at = NULL, added_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        reactivate.setLong(1, inactiveId);
                        reactivate.executeUpdate();
                    }
                    memberId = inactiveId;
                } else {
                    try (PreparedStatement insert = conn.prepareStatement("""
                            INSERT INTO dbo.mtss_group_members (group_id, plan_id, student_id, active, added_at)
                            VALUES (?, ?, ?, 1, SYSUTCDATETIME())
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        insert.setLong(1, groupId);
                        insert.setLong(2, planId);
                        insert.setLong(3, plan.studentId());
                        insert.executeUpdate();
                        try (ResultSet keys = insert.getGeneratedKeys()) {
                            if (!keys.next()) {
                                throw new IllegalStateException("Failed to retrieve generated group member id.");
                            }
                            memberId = keys.getLong(1);
                        }
                    }
                }

                touchGroupUpdated(conn, groupId);
                return memberId;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add member to MTSS intervention group " + groupId, e);
        }
    }

    public void removeMember(DataSource ds, long actorUserId, long groupId, long memberId) {
        Objects.requireNonNull(ds, "ds");
        requireGroupForWrite(ds, actorUserId, groupId);

        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.mtss_group_members
                        SET active = 0, removed_at = SYSUTCDATETIME()
                        WHERE id = ? AND group_id = ? AND active = 1
                        """)) {
                    ps.setLong(1, memberId);
                    ps.setLong(2, groupId);
                    ps.executeUpdate();
                }
                touchGroupUpdated(conn, groupId);
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to remove member from MTSS intervention group " + groupId, e);
        }
    }

    public void archiveGroup(DataSource ds, long actorUserId, long groupId) {
        Objects.requireNonNull(ds, "ds");
        requireGroupForWrite(ds, actorUserId, groupId);

        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.mtss_intervention_groups
                        SET active = 0, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setLong(1, groupId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to archive MTSS intervention group " + groupId, e);
        }
    }

    public LogGroupSessionResult logGroupSession(
            DataSource ds,
            long actorUserId,
            long groupId,
            LocalDate sessionDate,
            int deliveredMinutes,
            String sessionNotes,
            List<MemberSessionEntry> entries) {
        Objects.requireNonNull(ds, "ds");
        GroupHeader group = requireActiveGroupForWrite(ds, actorUserId, groupId);

        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("Please include at least one group member to log a session.");
        }
        if (deliveredMinutes < 0 || deliveredMinutes > 480) {
            throw new IllegalArgumentException("Delivered minutes must be between 0 and 480.");
        }
        LocalDate effectiveDate = sessionDate == null ? LocalDate.now() : sessionDate;
        String sharedNote = trimToNull(sessionNotes, 260);

        Set<Long> activePlanIds = new LinkedHashSet<>(JdbcClient.create(ds)
                .sql("SELECT plan_id FROM dbo.mtss_group_members WHERE group_id = ? AND active = 1")
                .param(groupId)
                .query(Long.class)
                .list());
        if (activePlanIds.isEmpty()) {
            throw new IllegalArgumentException("This intervention group has no active students to log.");
        }

        // Validate all entries before writing any rows so malformed input fails cleanly.
        record NormalizedEntry(long planId, String attendance, BigDecimal probeScore, String combinedNote) {}
        List<NormalizedEntry> normalized = new ArrayList<>(entries.size());
        Set<Long> seenPlans = new LinkedHashSet<>();
        for (MemberSessionEntry entry : entries) {
            if (entry == null) {
                continue;
            }
            if (!activePlanIds.contains(entry.planId())) {
                throw new IllegalArgumentException("Plan " + entry.planId() + " is not an active member of this group.");
            }
            if (!seenPlans.add(entry.planId())) {
                continue;
            }
            String att = requireEnum(entry.attendanceStatus(), CounselingPhase2Models.VALID_FIDELITY_ATTENDANCE,
                    "attendance status");
            String combinedNote = combineNotes(sharedNote, trimToNull(entry.note(), 220));
            normalized.add(new NormalizedEntry(entry.planId(), att, entry.probeScore(), combinedNote));
        }

        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Please include at least one group member to log a session.");
        }

        int fidelityWritten = 0;
        int probesWritten = 0;
        int absentCount = 0;

        for (NormalizedEntry item : normalized) {
            boolean attended = "present".equals(item.attendance()) || "tardy".equals(item.attendance());
            int effectiveDelivered = attended ? deliveredMinutes : 0;
            boolean fidelityMet = attended && effectiveDelivered >= group.plannedMinutes();

            mtss.logFidelitySession(
                    ds,
                    actorUserId,
                    item.planId(),
                    new LogFidelityRequest(
                            effectiveDate,
                            group.plannedMinutes(),
                            effectiveDelivered,
                            item.attendance(),
                            fidelityMet,
                            item.combinedNote()));
            fidelityWritten++;

            if ("absent".equals(item.attendance())) {
                absentCount++;
            }

            if (item.probeScore() != null && attended) {
                mtss.recordProbe(
                        ds,
                        actorUserId,
                        item.planId(),
                        new RecordProbeRequest(effectiveDate, item.probeScore(), item.combinedNote()));
                probesWritten++;
            }
        }

        return new LogGroupSessionResult(groupId, fidelityWritten, probesWritten, absentCount);
    }

    // ---- Internal queries & access checks ---------------------------------------------------------------

    private record GroupHeader(long id, long schoolId, int plannedMinutes, long leadUserId, boolean active) {}

    private record PlanRow(long planId, long studentId, long schoolId, String status) {}

    private long resolveCurrentSchoolYearId(DataSource ds) {
        return caseloads.currentSchoolYearId(ds);
    }

    private boolean canAccessSchool(DataSource ds, long actorUserId, DeskAccess desk, long schoolId) {
        if (desk.allowsSchoolForDesk(schoolId)) {
            return true;
        }
        return desk.hasInterventionistRoleOnly() && access.canManageMtssAtSchool(ds, actorUserId, schoolId);
    }

    private void requireSchoolWriteAccess(DataSource ds, long actorUserId, long schoolId) {
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageMtss()) {
            throw new SecurityException("Not authorized to manage MTSS intervention groups.");
        }
        boolean allowed = desk.allowsSchoolForDesk(schoolId) || access.canManageMtssAtSchool(ds, actorUserId, schoolId);
        if (!allowed) {
            throw new SecurityException("Not authorized to manage MTSS intervention groups for school " + schoolId);
        }
    }

    private GroupHeader requireGroupForWrite(DataSource ds, long actorUserId, long groupId) {
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageMtss()) {
            throw new SecurityException("Not authorized to manage MTSS intervention groups.");
        }
        GroupHeader group = JdbcClient.create(ds)
                .sql("""
                        SELECT id, school_id, planned_minutes, lead_user_id, active
                        FROM dbo.mtss_intervention_groups
                        WHERE id = ?
                        """)
                .param(groupId)
                .query((rs, n) -> new GroupHeader(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getInt("planned_minutes"),
                        rs.getLong("lead_user_id"),
                        rs.getBoolean("active")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("We could not find that MTSS intervention group."));

        boolean schoolAllowed = desk.allowsSchoolForDesk(group.schoolId())
                || access.canManageMtssAtSchool(ds, actorUserId, group.schoolId());
        if (!schoolAllowed) {
            throw new SecurityException("Not authorized to manage MTSS intervention group " + groupId);
        }
        return group;
    }

    private GroupHeader requireActiveGroupForWrite(DataSource ds, long actorUserId, long groupId) {
        GroupHeader group = requireGroupForWrite(ds, actorUserId, groupId);
        if (!group.active()) {
            throw new IllegalArgumentException("This intervention group has been archived.");
        }
        return group;
    }

    private List<GroupSummary> queryActiveGroups(
            JdbcClient jdbc, long actorUserId, DeskAccess desk, long schoolId, long yearId) {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT g.id, g.school_id, sc.name AS school_name, g.group_name,
                       g.tier, g.domain, g.schedule_label, g.room_label,
                       g.planned_minutes, g.lead_user_id, lead.display_name AS lead_name,
                       COALESCE(mc.member_count, 0) AS member_count,
                       ls.last_session_date, g.active
                FROM dbo.mtss_intervention_groups AS g
                JOIN dbo.schools AS sc ON sc.id = g.school_id
                JOIN dbo.users AS lead ON lead.id = g.lead_user_id
                OUTER APPLY (
                    SELECT COUNT(*) AS member_count
                    FROM dbo.mtss_group_members AS gm1
                    WHERE gm1.group_id = g.id AND gm1.active = 1
                ) AS mc
                OUTER APPLY (
                    SELECT MAX(fl.session_date) AS last_session_date
                    FROM dbo.mtss_group_members AS gm2
                    JOIN dbo.mtss_fidelity_logs AS fl ON fl.plan_id = gm2.plan_id
                    WHERE gm2.group_id = g.id AND gm2.active = 1
                ) AS ls
                WHERE g.active = 1
                """);
        if (yearId > 0) {
            sql.append(" AND g.school_year_id = ? ");
            params.add(yearId);
        }
        if (schoolId > 0) {
            sql.append(" AND g.school_id = ? ");
            params.add(schoolId);
        } else if (desk.hasInterventionistRoleOnly()) {
            sql.append("""
                      AND (
                          g.lead_user_id = ?
                          OR EXISTS (
                              SELECT 1
                              FROM dbo.user_role_assignments AS ura
                              JOIN dbo.roles AS r ON r.id = ura.role_id
                              JOIN dbo.role_permissions AS rp
                                ON rp.role_id = r.id AND rp.permission_key = N'counseling.mtss_manage'
                              WHERE ura.user_id = ?
                                AND ura.active = 1
                                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                AND (ura.school_id IS NULL OR ura.school_id = g.school_id)
                          )
                      )
                    """);
            params.add(actorUserId);
            params.add(actorUserId);
        } else if (!desk.districtWide()) {
            Set<Long> schools = desk.visibleSchoolIds();
            if (schools.isEmpty()) {
                return List.of();
            }
            sql.append(" AND g.school_id IN (")
                    .append(schools.stream().map(id -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            params.addAll(schools);
        }

        if (desk.hasInterventionistRoleOnly()) {
            sql.append("""
                      AND (
                          g.lead_user_id = ?
                          OR EXISTS (
                              SELECT 1
                              FROM dbo.mtss_group_members AS gm3
                              JOIN dbo.mtss_plan_staff AS mps
                                ON mps.plan_id = gm3.plan_id AND mps.user_id = ? AND mps.active = 1
                              WHERE gm3.group_id = g.id AND gm3.active = 1
                          )
                      )
                    """);
            params.add(actorUserId);
            params.add(actorUserId);
        }

        sql.append(" ORDER BY CASE WHEN g.lead_user_id = ? THEN 0 ELSE 1 END, g.tier DESC, g.group_name, g.id ");
        params.add(actorUserId);

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new GroupSummary(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("group_name"),
                        rs.getString("tier"),
                        rs.getString("domain"),
                        rs.getString("schedule_label"),
                        rs.getString("room_label"),
                        rs.getInt("planned_minutes"),
                        rs.getLong("lead_user_id"),
                        rs.getString("lead_name"),
                        rs.getInt("member_count"),
                        toLocalDate(rs.getDate("last_session_date")),
                        rs.getBoolean("active")))
                .list();
    }

    private List<GroupMemberRow> queryGroupMembers(JdbcClient jdbc, long groupId) {
        return jdbc.sql("""
                        SELECT gm.id AS member_id, gm.plan_id, gm.student_id,
                               st.sis_id, st.first_name, st.last_name,
                               COALESCE(e.grade_level, st.grade_level) COLLATE DATABASE_DEFAULT AS grade_level,
                               mp.tier AS plan_tier, mp.metric_name, mp.metric_unit,
                               mp.baseline_score, mp.target_score,
                               lp.score_value AS latest_score, lp.recorded_on AS latest_probe_date
                        FROM dbo.mtss_group_members AS gm
                        JOIN dbo.mtss_intervention_plans AS mp ON mp.id = gm.plan_id
                        JOIN dbo.students AS st ON st.id = gm.student_id
                        LEFT JOIN dbo.enrollments AS e
                          ON e.student_id = mp.student_id
                         AND e.school_year_id = mp.school_year_id
                         AND e.is_primary = 1
                         AND e.end_date IS NULL
                        OUTER APPLY (
                            SELECT TOP (1) pp.score_value, pp.recorded_on
                            FROM dbo.mtss_progress_points AS pp
                            WHERE pp.plan_id = mp.id AND pp.voided_at IS NULL
                            ORDER BY pp.recorded_on DESC, pp.id DESC
                        ) AS lp
                        WHERE gm.group_id = ?
                          AND gm.active = 1
                        ORDER BY st.last_name, st.first_name, gm.id
                        """)
                .param(groupId)
                .query((rs, n) -> new GroupMemberRow(
                        rs.getLong("member_id"),
                        rs.getLong("plan_id"),
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("grade_level"),
                        rs.getString("plan_tier"),
                        rs.getString("metric_name"),
                        rs.getString("metric_unit"),
                        rs.getBigDecimal("baseline_score"),
                        rs.getBigDecimal("target_score"),
                        rs.getBigDecimal("latest_score"),
                        toLocalDate(rs.getDate("latest_probe_date"))))
                .list();
    }

    private List<AvailablePlanChoice> queryAvailablePlans(
            JdbcClient jdbc, long actorUserId, DeskAccess desk, long groupId, long schoolId, long yearId) {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT mp.id AS plan_id, mp.student_id, st.first_name, st.last_name, st.sis_id,
                       mp.tier, mp.domain, mp.metric_name
                FROM dbo.mtss_intervention_plans AS mp
                JOIN dbo.students AS st ON st.id = mp.student_id
                WHERE mp.school_id = ?
                  AND mp.status = N'active'
                  AND NOT EXISTS (
                      SELECT 1 FROM dbo.mtss_group_members AS gm
                      WHERE gm.group_id = ? AND gm.plan_id = mp.id AND gm.active = 1
                  )
                """);
        params.add(schoolId);
        params.add(groupId);
        if (yearId > 0) {
            sql.append(" AND mp.school_year_id = ? ");
            params.add(yearId);
        }
        if (desk.hasInterventionistRoleOnly()) {
            sql.append("""
                      AND (
                          mp.lead_user_id = ?
                          OR EXISTS (
                              SELECT 1 FROM dbo.mtss_plan_staff AS mps
                              WHERE mps.plan_id = mp.id AND mps.user_id = ? AND mps.active = 1
                          )
                      )
                    """);
            params.add(actorUserId);
            params.add(actorUserId);
        } else if (desk.hasCaseloadReach() && !desk.hasEnrollmentReach()) {
            sql.append("""
                      AND (
                          EXISTS (
                              SELECT 1 FROM sis_internal.student_in_counselor_caseload(
                                  mp.student_id, ?, mp.school_id, mp.school_year_id)
                          )
                          OR EXISTS (
                              SELECT 1 FROM dbo.mtss_plan_staff AS mps
                              WHERE mps.plan_id = mp.id AND mps.user_id = ? AND mps.active = 1
                          )
                      )
                    """);
            params.add(actorUserId);
            params.add(actorUserId);
        }
        sql.append(" ORDER BY st.last_name, st.first_name, mp.id ");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new AvailablePlanChoice(
                        rs.getLong("plan_id"),
                        rs.getLong("student_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("sis_id"),
                        rs.getString("tier"),
                        rs.getString("domain"),
                        rs.getString("metric_name")))
                .list();
    }

    private List<StaffOption> queryAssignableStaff(JdbcClient jdbc, Long schoolId) {
        if (schoolId != null && schoolId > 0) {
            return jdbc.sql("""
                            SELECT DISTINCT u.id, u.display_name, u.email
                            FROM dbo.users AS u
                            JOIN dbo.user_role_assignments AS ura ON ura.user_id = u.id
                            JOIN dbo.roles AS r ON r.id = ura.role_id
                            JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                            WHERE u.status = N'active'
                              AND ura.active = 1
                              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                              AND (ura.school_id IS NULL OR ura.school_id = ?)
                              AND rp.permission_key IN (N'counseling.mtss_manage', N'counseling.mtss_view', N'counseling.desk')
                            ORDER BY u.display_name, u.id
                            """)
                    .param(schoolId)
                    .query((rs, n) -> new StaffOption(
                            rs.getLong("id"),
                            rs.getString("display_name"),
                            rs.getString("email")))
                    .list();
        }
        return jdbc.sql("""
                        SELECT DISTINCT u.id, u.display_name, u.email
                        FROM dbo.users AS u
                        JOIN dbo.user_role_assignments AS ura ON ura.user_id = u.id
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE u.status = N'active'
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key IN (N'counseling.mtss_manage', N'counseling.mtss_view', N'counseling.desk')
                        ORDER BY u.display_name, u.id
                        """)
                .query((rs, n) -> new StaffOption(
                        rs.getLong("id"),
                        rs.getString("display_name"),
                        rs.getString("email")))
                .list();
    }

    private static void touchGroupUpdated(java.sql.Connection conn, long groupId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.mtss_intervention_groups
                SET updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)) {
            ps.setLong(1, groupId);
            ps.executeUpdate();
        }
    }

    private static String combineNotes(String sharedNote, String memberNote) {
        if (sharedNote == null && memberNote == null) {
            return null;
        }
        if (sharedNote == null) {
            return memberNote;
        }
        if (memberNote == null) {
            return sharedNote;
        }
        String joined = sharedNote + " — " + memberNote;
        return joined.length() > 500 ? joined.substring(0, 500) : joined;
    }

    private static String requireEnum(String raw, Set<String> allowed, String label) {
        String norm = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(norm)) {
            throw new IllegalArgumentException("Unsupported " + label + ": " + raw);
        }
        return norm;
    }

    private static String requireText(String raw, String label, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }
        String trimmed = raw.trim();
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static LocalDate toLocalDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null || val.isBlank()) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, val);
        }
    }
}
