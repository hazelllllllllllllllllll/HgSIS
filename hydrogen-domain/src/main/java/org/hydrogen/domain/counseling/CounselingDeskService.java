package org.hydrogen.domain.counseling;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.counseling.CounselingAccessService.DeskAccess;
import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess;
import static org.hydrogen.domain.counseling.CounselingModels.*;
import org.hydrogen.domain.counseling.CounselingModels.*;
import org.hydrogen.spi.counseling.CounselingCompliancePack;
import org.hydrogen.state.mi.counseling.MichiganCounselingPack;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tier-2 Counseling Desk operations: family &amp; student conference logs, postsecondary / FAFSA /
 * scholarship milestone tracking, 504 / IEP referral handoffs (with MTSS evidence JSON snapshots),
 * and the Tier-1/Tier-2 student counseling summary (strictly zero Tier-3 note queries).
 */
public class CounselingDeskService {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final CounselingAccessService access;
    private final CounselingCaseloadService caseloads;
    private final CounselingEdpService edpService;
    private final CounselingCompliancePack counselingPack;

    public CounselingDeskService(
            CounselingAccessService access,
            CounselingCaseloadService caseloads,
            CounselingEdpService edpService,
            CounselingCompliancePack counselingPack) {
        this.access = Objects.requireNonNull(access, "access");
        this.caseloads = Objects.requireNonNull(caseloads, "caseloads");
        this.edpService = Objects.requireNonNull(edpService, "edpService");
        this.counselingPack = Objects.requireNonNull(counselingPack, "counselingPack");
    }

    // ---- Student Counseling Summary (Tier 1 + Tier 2, ZERO Tier-3 signal) -------------------------------

    public StudentCounselingSummaryView loadStudentSummary(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canViewAny()) {
            throw new SecurityException("Not authorized to view Counseling summary for student " + studentId);
        }
        StudentEdpWorkspace ws = edpService.loadStudentEdpWorkspace(ds, actorUserId, studentId);
        String grade = JdbcClient.create(ds)
                .sql("SELECT grade_level FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(String.class)
                .optional()
                .orElse(null);
        String normGrade = MichiganCounselingPack.normalizeGrade(grade);
        boolean edpRequired = normGrade != null && counselingPack.requiredEdpGrades().contains(normGrade);

        List<ConferenceLogRecord> conferences = sa.canViewTier2() ? listConferencesForStudent(ds, actorUserId, studentId) : List.of();
        List<PostsecondaryMilestoneRecord> milestones = sa.canViewTier2() ? listPostsecondaryForStudent(ds, actorUserId, studentId) : List.of();
        List<SupportReferralRecord> referrals = sa.canViewTier2() ? listReferralsForStudent(ds, actorUserId, studentId) : List.of();

        return new StudentCounselingSummaryView(
                studentId,
                ws.assignedCounselor(),
                ws.edp(),
                edpRequired,
                ws.earnedAudit().totalEarned(),
                ws.projectedAudit().totalEarned(),
                ws.earnedAudit().status(),
                conferences,
                milestones,
                referrals);
    }

    // ---- Conference Logs --------------------------------------------------------------------------------

    public List<ConferenceLogRecord> listConferencesForStudent(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canViewTier2()) {
            throw new SecurityException("Not authorized to view counseling conferences for student " + studentId);
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT c.id, c.student_id, st.sis_id, st.first_name, st.last_name,
                               c.school_id, c.school_year_id, c.occurred_on, c.contact_method,
                               c.topic_category, c.guardian_id, c.attendees_text, c.summary,
                               c.follow_up_due_on, u.display_name AS recorded_by_name, c.created_at
                        FROM dbo.counseling_conference_logs AS c
                        JOIN dbo.students AS st ON st.id = c.student_id
                        LEFT JOIN dbo.users AS u ON u.id = c.recorded_by_user_id
                        WHERE c.student_id = ?
                        ORDER BY c.occurred_on DESC, c.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    Date occ = rs.getDate("occurred_on");
                    Date due = rs.getDate("follow_up_due_on");
                    Timestamp created = rs.getTimestamp("created_at");
                    long guardId = rs.getLong("guardian_id");
                    boolean guardNull = rs.wasNull();
                    return new ConferenceLogRecord(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getString("last_name") + ", " + rs.getString("first_name"),
                            rs.getString("sis_id"),
                            rs.getLong("school_id"),
                            rs.getLong("school_year_id"),
                            occ != null ? occ.toLocalDate() : null,
                            rs.getString("contact_method"),
                            rs.getString("topic_category"),
                            guardNull ? null : guardId,
                            rs.getString("attendees_text"),
                            rs.getString("summary"),
                            due != null ? due.toLocalDate() : null,
                            rs.getString("recorded_by_name"),
                            created != null ? created.toInstant() : Instant.now());
                })
                .list();
    }

    public long logConference(DataSource ds, long actorUserId, LogConferenceRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!sa.moduleEnabled() || !sa.canManageConferencesPostsecondary()) {
            throw new SecurityException("Not authorized to log counseling conferences for student " + req.studentId());
        }
        String method = normalizeAllowed(req.contactMethod(), VALID_CONTACT_METHODS, "contact method");
        String topic = normalizeAllowed(req.topicCategory(), VALID_CONFERENCE_TOPICS, "topic category");
        String summary = requireTrimmed(req.summary(), "Conference summary", 1000);
        String attendees = blankToNull(req.attendeesText());
        if (attendees != null && attendees.length() > 300) {
            attendees = attendees.substring(0, 300);
        }
        LocalDate occurredOn = req.occurredOn() != null ? req.occurredOn() : LocalDate.now();
        long schoolId = requireStudentSchoolId(ds, req.studentId());
        long yearId = caseloads.currentSchoolYearId(ds);
        final String finalAttendees = attendees;

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.counseling_conference_logs
                            (student_id, school_id, school_year_id, occurred_on, contact_method,
                             topic_category, guardian_id, attendees_text, summary, follow_up_due_on,
                             recorded_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.studentId());
                    ps.setLong(2, schoolId);
                    ps.setLong(3, yearId);
                    ps.setDate(4, Date.valueOf(occurredOn));
                    ps.setString(5, method);
                    ps.setString(6, topic);
                    if (req.guardianId() != null && req.guardianId() > 0) {
                        ps.setLong(7, req.guardianId());
                    } else {
                        ps.setNull(7, Types.BIGINT);
                    }
                    setNullableString(ps, 8, finalAttendees);
                    ps.setString(9, summary);
                    if (req.followUpDueOn() != null) {
                        ps.setDate(10, Date.valueOf(req.followUpDueOn()));
                    } else {
                        ps.setNull(10, Types.DATE);
                    }
                    ps.setLong(11, actorUserId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to log counseling conference", e);
        }
    }

    // ---- Postsecondary / FAFSA / Scholarship Milestones -------------------------------------------------

    public List<PostsecondaryMilestoneRecord> listPostsecondaryForStudent(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canViewTier2()) {
            throw new SecurityException("Not authorized to view postsecondary milestones for student " + studentId);
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT m.id, m.student_id, m.school_id, m.school_year_id, m.milestone_type,
                               m.institution_or_program, m.status, m.target_date, m.completed_on,
                               m.award_amount_usd, m.notes, u.display_name AS recorded_by_name
                        FROM dbo.student_postsecondary_milestones AS m
                        LEFT JOIN dbo.users AS u ON u.id = m.recorded_by_user_id
                        WHERE m.student_id = ?
                        ORDER BY COALESCE(m.target_date, m.completed_on) DESC, m.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    Date target = rs.getDate("target_date");
                    Date comp = rs.getDate("completed_on");
                    BigDecimal award = rs.getBigDecimal("award_amount_usd");
                    return new PostsecondaryMilestoneRecord(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getLong("school_id"),
                            rs.getLong("school_year_id"),
                            rs.getString("milestone_type"),
                            rs.getString("institution_or_program"),
                            rs.getString("status"),
                            target != null ? target.toLocalDate() : null,
                            comp != null ? comp.toLocalDate() : null,
                            award == null ? null : award.setScale(2, RoundingMode.HALF_UP),
                            rs.getString("notes"),
                            rs.getString("recorded_by_name"));
                })
                .list();
    }

    public long savePostsecondaryMilestone(DataSource ds, long actorUserId, SavePostsecondaryRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!sa.moduleEnabled() || !sa.canManageConferencesPostsecondary()) {
            throw new SecurityException("Not authorized to manage postsecondary milestones for student " + req.studentId());
        }
        String type = normalizeAllowed(req.milestoneType(), VALID_MILESTONE_TYPES, "milestone type");
        String status = normalizeAllowed(req.status() == null ? "planned" : req.status(), VALID_MILESTONE_STATUSES, "milestone status");
        String inst = requireTrimmed(req.institutionOrProgram(), "Institution or program", 200);
        BigDecimal award = req.awardAmountUsd() == null ? null : req.awardAmountUsd().setScale(2, RoundingMode.HALF_UP);
        if (award != null && award.signum() < 0) {
            throw new IllegalArgumentException("Award amount cannot be negative.");
        }
        String notes = blankToNull(req.notes());
        if (notes != null && notes.length() > 500) {
            notes = notes.substring(0, 500);
        }
        long schoolId = requireStudentSchoolId(ds, req.studentId());
        long yearId = caseloads.currentSchoolYearId(ds);
        final String finalNotes = notes;

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.student_postsecondary_milestones
                            (student_id, school_id, school_year_id, milestone_type, institution_or_program,
                             status, target_date, completed_on, award_amount_usd, notes, recorded_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.studentId());
                    ps.setLong(2, schoolId);
                    ps.setLong(3, yearId);
                    ps.setString(4, type);
                    ps.setString(5, inst);
                    ps.setString(6, status);
                    if (req.targetDate() != null) ps.setDate(7, Date.valueOf(req.targetDate()));
                    else ps.setNull(7, Types.DATE);
                    if (req.completedOn() != null) ps.setDate(8, Date.valueOf(req.completedOn()));
                    else ps.setNull(8, Types.DATE);
                    if (award != null) ps.setBigDecimal(9, award);
                    else ps.setNull(9, Types.DECIMAL);
                    setNullableString(ps, 10, finalNotes);
                    ps.setLong(11, actorUserId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save postsecondary milestone", e);
        }
    }

    // ---- 504 / IEP Support Referral Handoffs ------------------------------------------------------------

    public ReferralsQueueView listReferrals(DataSource ds, long actorUserId, Long schoolId, String statusFilter) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.canOpenReferralsPivot()) {
            throw new SecurityException("Not authorized to view 504 / IEP referral handoffs.");
        }
        if (schoolId != null && !desk.allowsSchoolForDesk(schoolId)) {
            throw new SecurityException("Not authorized for school " + schoolId);
        }
        boolean useCaseloadOnly = desk.hasCaseloadReach() && !desk.hasEnrollmentReach();
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT r.id, r.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                       r.school_id, sc.name AS school_name, r.school_year_id, r.referral_type,
                       r.status, r.concern_summary, r.mtss_evidence_json,
                       su.display_name AS submitted_by_name, r.submitted_at,
                       ru.display_name AS reviewed_by_name, r.reviewed_at,
                       r.linked_support_plan_id, r.decision_note
                FROM dbo.counseling_support_referrals AS r
                JOIN dbo.students AS st ON st.id = r.student_id
                JOIN dbo.schools AS sc ON sc.id = r.school_id
                LEFT JOIN dbo.users AS su ON su.id = r.submitted_by_user_id
                LEFT JOIN dbo.users AS ru ON ru.id = r.reviewed_by_user_id
                WHERE 1 = 1
                """);
        if (schoolId != null) {
            sql.append(" AND r.school_id = ? ");
            params.add(schoolId);
        } else if (!desk.districtWide()) {
            Set<Long> schools = desk.visibleSchoolIds();
            if (schools.isEmpty()) {
                return new ReferralsQueueView(0, 0, List.of());
            }
            sql.append(" AND r.school_id IN (")
                    .append(schools.stream().map(id -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            params.addAll(schools);
        }
        if (useCaseloadOnly) {
            sql.append(" AND EXISTS (SELECT 1 FROM sis_internal.student_in_counselor_caseload(r.student_id, ?, r.school_id, r.school_year_id)) ");
            params.add(actorUserId);
        }
        sql.append(" ORDER BY r.submitted_at DESC, r.id DESC");

        List<SupportReferralRecord> all = JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(CounselingDeskService::mapReferral)
                .list();

        int awaiting = 0, sent = 0;
        String cleanFilter = statusFilter == null ? "all" : statusFilter.trim().toLowerCase(Locale.ROOT);
        List<SupportReferralRecord> filtered = new ArrayList<>();
        for (SupportReferralRecord rec : all) {
            if ("submitted".equals(rec.status()) || "under_review".equals(rec.status())) {
                awaiting++;
            }
            if ("accepted_plan_started".equals(rec.status())) {
                sent++;
            }
            if ("all".equals(cleanFilter) || cleanFilter.isEmpty() || cleanFilter.equals(rec.status())) {
                filtered.add(rec);
            }
        }
        return new ReferralsQueueView(awaiting, sent, filtered);
    }

    public List<SupportReferralRecord> listReferralsForStudent(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canViewTier2()) {
            throw new SecurityException("Not authorized to view referrals for student " + studentId);
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT r.id, r.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                               r.school_id, sc.name AS school_name, r.school_year_id, r.referral_type,
                               r.status, r.concern_summary, r.mtss_evidence_json,
                               su.display_name AS submitted_by_name, r.submitted_at,
                               ru.display_name AS reviewed_by_name, r.reviewed_at,
                               r.linked_support_plan_id, r.decision_note
                        FROM dbo.counseling_support_referrals AS r
                        JOIN dbo.students AS st ON st.id = r.student_id
                        JOIN dbo.schools AS sc ON sc.id = r.school_id
                        LEFT JOIN dbo.users AS su ON su.id = r.submitted_by_user_id
                        LEFT JOIN dbo.users AS ru ON ru.id = r.reviewed_by_user_id
                        WHERE r.student_id = ?
                        ORDER BY r.submitted_at DESC, r.id DESC
                        """)
                .param(studentId)
                .query(CounselingDeskService::mapReferral)
                .list();
    }

    /**
     * Submits a 504 or IEP evaluation referral handoff, freezing an immutable JSON snapshot of any
     * active MTSS intervention plans, progress counts, and fidelity delivery % (ZERO Tier-3 notes!).
     */
    public long submitSupportReferral(DataSource ds, long actorUserId, SubmitReferralRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!sa.moduleEnabled() || !sa.canManageConferencesPostsecondary()) {
            throw new SecurityException("Not authorized to submit support referral for student " + req.studentId());
        }
        String type = normalizeAllowed(req.referralType(), VALID_REFERRAL_TYPES, "referral type");
        String summary = requireTrimmed(req.concernSummary(), "Concern summary", 1000);
        long schoolId = requireStudentSchoolId(ds, req.studentId());
        long yearId = caseloads.currentSchoolYearId(ds);
        String evidenceJson = buildMtssEvidenceSnapshot(JdbcClient.create(ds), req.studentId());

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.counseling_support_referrals
                            (student_id, school_id, school_year_id, referral_type, status,
                             concern_summary, mtss_evidence_json, submitted_by_user_id)
                        VALUES (?, ?, ?, ?, N'submitted', ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.studentId());
                    ps.setLong(2, schoolId);
                    ps.setLong(3, yearId);
                    ps.setString(4, type);
                    ps.setString(5, summary);
                    ps.setString(6, evidenceJson);
                    ps.setLong(7, actorUserId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to submit support referral", e);
        }
    }

    public void updateReferralStatus(
            DataSource ds, long actorUserId, long referralId, String status, String decisionNote, Long linkedSupportPlanId) {
        Objects.requireNonNull(ds, "ds");
        Long studentId = JdbcClient.create(ds)
                .sql("SELECT student_id FROM dbo.counseling_support_referrals WHERE id = ?")
                .param(referralId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Support referral not found: " + referralId));
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!desk.moduleEnabled() || (!sa.canManageConferencesPostsecondary() && !desk.canReviewSpedReferrals())) {
            throw new SecurityException("Not authorized to review support referral " + referralId);
        }
        String cleanStatus = normalizeAllowed(status, VALID_REFERRAL_STATUSES, "referral status");
        String cleanNote = blankToNull(decisionNote);
        if (cleanNote != null && cleanNote.length() > 1000) {
            cleanNote = cleanNote.substring(0, 1000);
        }
        final String finalNote = cleanNote;

        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.counseling_support_referrals
                        SET status = ?,
                            reviewed_by_user_id = ?,
                            reviewed_at = SYSUTCDATETIME(),
                            linked_support_plan_id = COALESCE(?, linked_support_plan_id),
                            decision_note = COALESCE(?, decision_note),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setString(1, cleanStatus);
                    ps.setLong(2, actorUserId);
                    if (linkedSupportPlanId != null && linkedSupportPlanId > 0) {
                        ps.setLong(3, linkedSupportPlanId);
                    } else {
                        ps.setNull(3, Types.BIGINT);
                    }
                    setNullableString(ps, 4, finalNote);
                    ps.setLong(5, referralId);
                    ps.executeUpdate();
                    return null;
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update support referral", e);
        }
    }

    // ---- Internal helpers -------------------------------------------------------------------------------

    private static String buildMtssEvidenceSnapshot(JdbcClient jdbc, long studentId) {
        List<Map<String, Object>> plans = jdbc.sql("""
                        SELECT mp.id, mp.tier, mp.domain, mp.status, mp.starts_on, mp.metric_name,
                               (SELECT COUNT(*) FROM dbo.mtss_progress_points pp
                                WHERE pp.plan_id = mp.id AND pp.voided_at IS NULL) AS probe_count,
                               (SELECT CASE WHEN SUM(CAST(fl.planned_minutes AS DECIMAL(12,2))) > 0
                                            THEN CAST(ROUND(SUM(CAST(fl.delivered_minutes AS DECIMAL(12,2))) * 100.00
                                                 / SUM(CAST(fl.planned_minutes AS DECIMAL(12,2))), 2) AS DECIMAL(9,2))
                                            ELSE NULL END
                                FROM dbo.mtss_fidelity_logs fl WHERE fl.plan_id = mp.id) AS fidelity_pct
                        FROM dbo.mtss_intervention_plans AS mp
                        WHERE mp.student_id = ? AND mp.status IN (N'active', N'escalated', N'met_goal')
                        ORDER BY mp.starts_on DESC, mp.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("planId", rs.getLong("id"));
                    m.put("tier", rs.getString("tier"));
                    m.put("domain", rs.getString("domain"));
                    m.put("status", rs.getString("status"));
                    Date starts = rs.getDate("starts_on");
                    m.put("startsOn", starts != null ? starts.toLocalDate().toString() : null);
                    m.put("metricName", rs.getString("metric_name"));
                    m.put("probeCount", rs.getInt("probe_count"));
                    BigDecimal fid = rs.getBigDecimal("fidelity_pct");
                    m.put("fidelityDeliveryPct", fid == null ? null : fid.toPlainString());
                    return m;
                })
                .list();
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("capturedAtUtc", Instant.now().toString());
        envelope.put("mtssPlans", plans);
        return JSON.writeValueAsString(envelope);
    }

    private static SupportReferralRecord mapReferral(ResultSet rs, int rowNum) throws SQLException {
        Timestamp subAt = rs.getTimestamp("submitted_at");
        Timestamp revAt = rs.getTimestamp("reviewed_at");
        long linkedPlan = rs.getLong("linked_support_plan_id");
        boolean linkedNull = rs.wasNull();
        return new SupportReferralRecord(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("last_name") + ", " + rs.getString("first_name"),
                rs.getString("grade_level"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                rs.getString("referral_type"),
                rs.getString("status"),
                rs.getString("concern_summary"),
                rs.getString("mtss_evidence_json"),
                rs.getString("submitted_by_name"),
                subAt != null ? subAt.toInstant() : Instant.now(),
                rs.getString("reviewed_by_name"),
                revAt != null ? revAt.toInstant() : null,
                linkedNull ? null : linkedPlan,
                rs.getString("decision_note"));
    }

    private static long requireStudentSchoolId(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
    }

    private static String normalizeAllowed(String raw, Set<String> allowed, String field) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Missing " + field + ".");
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(clean)) {
            throw new IllegalArgumentException("Unsupported " + field + ": " + raw);
        }
        return clean;
    }

    private static String blankToNull(String s) {
        return (s == null || s.trim().isEmpty()) ? null : s.trim();
    }

    private static String requireTrimmed(String s, String field, int max) {
        String t = blankToNull(s);
        if (t == null) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) return rs.getLong(1);
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }
}
