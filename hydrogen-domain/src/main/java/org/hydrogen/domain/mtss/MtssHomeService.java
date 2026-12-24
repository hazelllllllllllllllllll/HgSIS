package org.hydrogen.domain.mtss;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Loads the MTSS Command Home workspace for Hydrogen MTSS Standalone edition ({@code V097}).
 *
 * <p>Never queries or returns student names: Home may be displayed on a shared or classroom screen,
 * so every summary uses aggregate counts, tier/domain labels, intervention group names, and links only.
 * Every table query degrades safely to zero or an empty list when running against a partial test schema.
 */
@Service
public class MtssHomeService {

    private static final Logger log = LoggerFactory.getLogger(MtssHomeService.class);
    private static final int MAX_ATTENTION_ITEMS = 8;
    private static final int MAX_GROUPS = 6;
    private static final DateTimeFormatter PULSE_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);

    /** Immutable view model for the MTSS Command Home screen. */
    public record MtssHomeView(
            int activePlansCount,
            int tier2Count,
            int tier3Count,
            int iripCount,
            int highRiskEwsCount,
            int watchEwsCount,
            int dueProbesCount,
            int openReferralsCount,
            int activeStudentsCount,
            List<AttentionItem> attentionItems,
            List<GroupShortcut> myGroups,
            LastSyncPulse lastSync,
            String hostSisLabel) {

        public MtssHomeView {
            attentionItems = attentionItems == null ? List.of() : List.copyOf(attentionItems);
            myGroups = myGroups == null ? List.of() : List.copyOf(myGroups);
            hostSisLabel = normalizeHostSisLabel(hostSisLabel);
        }

        public int ewsAtRiskTotal() {
            return highRiskEwsCount + watchEwsCount;
        }
    }

    /** One actionable, non-PII queue item for MTSS teams on Home. */
    public record AttentionItem(
            String kind,
            String headline,
            String meta,
            String href,
            String tone) {}

    /** One active Tier 2/3 intervention group card with a direct session-logging link. */
    public record GroupShortcut(
            long id,
            String groupName,
            String tier,
            String domain,
            String scheduleLabel,
            String roomLabel,
            int plannedMinutes,
            int memberCount,
            String href) {

        public String tierLabel() {
            return "tier_3".equalsIgnoreCase(tier) ? "Tier 3" : "Tier 2";
        }

        public String domainLabel() {
            return formatDomainLabel(domain);
        }
    }

    /** Latest completed inbound sync run from {@code dbo.mtss_sync_runs}. */
    public record LastSyncPulse(
            long runId,
            String sourceKind,
            String sourceLabel,
            String status,
            int rowsTotal,
            int rowsUpserted,
            Instant finishedAt) {

        public String sourceKindLabel() {
            if (sourceKind == null || sourceKind.isBlank()) {
                return "Inbound sync";
            }
            return switch (sourceKind.trim().toLowerCase(Locale.ROOT)) {
                case "roster_oneroster" -> "OneRoster CSV";
                case "sis_attendance_csv" -> "Attendance CSV";
                case "sis_grades_csv" -> "Grades CSV";
                case "sis_discipline_csv" -> "Behavior CSV";
                case "screener_nwea" -> "NWEA MAP Screener";
                case "screener_iready" -> "i-Ready Screener";
                case "screener_acadience" -> "Acadience / DIBELS";
                case "screener_fastbridge" -> "FastBridge Screener";
                case "screener_warehouse_csv" -> "Assessment CSV";
                case "edfi_inbound" -> "Ed-Fi / MiDataHub Inbound";
                default -> sourceKind;
            };
        }

        public String formattedFinishedAt(ZoneId zone) {
            if (finishedAt == null) {
                return "Completed";
            }
            ZoneId target = zone != null ? zone : ZoneId.of("America/Detroit");
            return PULSE_FMT.format(finishedAt.atZone(target));
        }
    }

    /** Empty fallback view used when no service or database is bound. */
    public static MtssHomeView emptyView(String hostSisLabel) {
        return new MtssHomeView(
                0, 0, 0, 0, 0, 0, 0, 0, 0,
                List.of(), List.of(), null, normalizeHostSisLabel(hostSisLabel));
    }

    /** Loads counts, attention queue, intervention groups, and last sync pulse for the active scope. */
    public MtssHomeView loadHome(DataSource ds, long actorUserId, Long schoolId, String hostSisLabel) {
        String label = normalizeHostSisLabel(hostSisLabel);
        if (ds == null) {
            return emptyView(label);
        }

        int activePlansCount = 0;
        int tier2Count = 0;
        int tier3Count = 0;
        int iripCount = 0;
        int highRiskEwsCount = 0;
        int watchEwsCount = 0;
        int dueProbesCount = 0;
        int openReferralsCount = 0;
        int activeStudentsCount = 0;
        List<AttentionItem> attentionItems = new ArrayList<>(MAX_ATTENTION_ITEMS);
        List<GroupShortcut> myGroups = List.of();
        LastSyncPulse lastSync = null;

        try (Connection conn = ds.getConnection()) {
            PlanCounts plans = queryPlanCounts(conn, schoolId);
            activePlansCount = plans.active();
            tier2Count = plans.tier2();
            tier3Count = plans.tier3();
            iripCount = plans.irip();

            EwsCounts ews = queryEwsCounts(conn, schoolId);
            highRiskEwsCount = ews.highRisk();
            watchEwsCount = ews.watch();

            dueProbesCount = queryDueProbesCount(conn, schoolId);
            openReferralsCount = queryOpenReferralsCount(conn, schoolId);
            activeStudentsCount = queryActiveStudentsCount(conn, schoolId);

            populateAttentionItems(conn, schoolId, tier3Count, attentionItems);
            myGroups = queryMyGroups(conn, actorUserId, schoolId);
            lastSync = queryLastSyncPulse(conn);
        } catch (SQLException e) {
            log.debug("MTSS Command Home connection degraded to empty view: {}", e.getMessage());
            return emptyView(label);
        }

        return new MtssHomeView(
                activePlansCount,
                tier2Count,
                tier3Count,
                iripCount,
                highRiskEwsCount,
                watchEwsCount,
                dueProbesCount,
                openReferralsCount,
                activeStudentsCount,
                attentionItems,
                myGroups,
                lastSync,
                label);
    }

    private record PlanCounts(int active, int tier2, int tier3, int irip) {
        static final PlanCounts ZERO = new PlanCounts(0, 0, 0, 0);
    }

    private record EwsCounts(int highRisk, int watch) {
        static final EwsCounts ZERO = new EwsCounts(0, 0);
    }

    private static PlanCounts queryPlanCounts(Connection conn, Long schoolId) {
        String sql = schoolId != null
                ? """
                  SELECT COUNT(*) AS total,
                         COALESCE(SUM(CASE WHEN tier = N'tier_2' THEN 1 ELSE 0 END), 0) AS tier2_cnt,
                         COALESCE(SUM(CASE WHEN tier = N'tier_3' THEN 1 ELSE 0 END), 0) AS tier3_cnt,
                         COALESCE(SUM(CASE WHEN domain = N'reading_irip' OR irip_identified_on IS NOT NULL THEN 1 ELSE 0 END), 0) AS irip_cnt
                  FROM dbo.mtss_intervention_plans
                  WHERE status = N'active' AND school_id = ?
                  """
                : """
                  SELECT COUNT(*) AS total,
                         COALESCE(SUM(CASE WHEN tier = N'tier_2' THEN 1 ELSE 0 END), 0) AS tier2_cnt,
                         COALESCE(SUM(CASE WHEN tier = N'tier_3' THEN 1 ELSE 0 END), 0) AS tier3_cnt,
                         COALESCE(SUM(CASE WHEN domain = N'reading_irip' OR irip_identified_on IS NOT NULL THEN 1 ELSE 0 END), 0) AS irip_cnt
                  FROM dbo.mtss_intervention_plans
                  WHERE status = N'active'
                  """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (schoolId != null) {
                ps.setLong(1, schoolId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new PlanCounts(
                            rs.getInt("total"),
                            rs.getInt("tier2_cnt"),
                            rs.getInt("tier3_cnt"),
                            rs.getInt("irip_cnt"));
                }
            }
        } catch (SQLException e) {
            log.debug("MTSS plan count query skipped: {}", e.getMessage());
        }
        return PlanCounts.ZERO;
    }

    private static EwsCounts queryEwsCounts(Connection conn, Long schoolId) {
        String sql = schoolId != null
                ? """
                  SELECT COALESCE(SUM(CASE WHEN e.risk_tier = N'high_risk' THEN 1 ELSE 0 END), 0) AS high_cnt,
                         COALESCE(SUM(CASE WHEN e.risk_tier IN (N'watch', N'moderate') THEN 1 ELSE 0 END), 0) AS watch_cnt
                  FROM dbo.student_ews_snapshots e
                  WHERE e.school_id = ?
                    AND (e.school_year_id = (SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC)
                         OR NOT EXISTS (SELECT 1 FROM dbo.school_years WHERE is_current = 1))
                  """
                : """
                  SELECT COALESCE(SUM(CASE WHEN e.risk_tier = N'high_risk' THEN 1 ELSE 0 END), 0) AS high_cnt,
                         COALESCE(SUM(CASE WHEN e.risk_tier IN (N'watch', N'moderate') THEN 1 ELSE 0 END), 0) AS watch_cnt
                  FROM dbo.student_ews_snapshots e
                  WHERE e.school_year_id = (SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC)
                     OR NOT EXISTS (SELECT 1 FROM dbo.school_years WHERE is_current = 1)
                  """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (schoolId != null) {
                ps.setLong(1, schoolId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new EwsCounts(rs.getInt("high_cnt"), rs.getInt("watch_cnt"));
                }
            }
        } catch (SQLException e) {
            log.debug("EWS snapshot count query skipped: {}", e.getMessage());
        }
        return EwsCounts.ZERO;
    }

    private static int queryDueProbesCount(Connection conn, Long schoolId) {
        String sql = schoolId != null
                ? """
                  SELECT COUNT(*)
                  FROM dbo.mtss_intervention_plans p
                  LEFT JOIN (
                      SELECT plan_id, MAX(recorded_on) AS last_probe_on
                      FROM dbo.mtss_progress_points
                      WHERE voided_at IS NULL
                      GROUP BY plan_id
                  ) pp ON pp.plan_id = p.id
                  WHERE p.status = N'active'
                    AND p.school_id = ?
                    AND DATEDIFF(day, COALESCE(pp.last_probe_on, p.starts_on), CAST(SYSUTCDATETIME() AS DATE)) >= p.monitoring_cadence_days
                  """
                : """
                  SELECT COUNT(*)
                  FROM dbo.mtss_intervention_plans p
                  LEFT JOIN (
                      SELECT plan_id, MAX(recorded_on) AS last_probe_on
                      FROM dbo.mtss_progress_points
                      WHERE voided_at IS NULL
                      GROUP BY plan_id
                  ) pp ON pp.plan_id = p.id
                  WHERE p.status = N'active'
                    AND DATEDIFF(day, COALESCE(pp.last_probe_on, p.starts_on), CAST(SYSUTCDATETIME() AS DATE)) >= p.monitoring_cadence_days
                  """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (schoolId != null) {
                ps.setLong(1, schoolId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            log.debug("MTSS due probes count query skipped: {}", e.getMessage());
        }
        return 0;
    }

    private static int queryOpenReferralsCount(Connection conn, Long schoolId) {
        String sql = schoolId != null
                ? """
                  SELECT COUNT(*)
                  FROM dbo.counseling_support_referrals
                  WHERE status IN (N'submitted', N'under_review') AND school_id = ?
                  """
                : """
                  SELECT COUNT(*)
                  FROM dbo.counseling_support_referrals
                  WHERE status IN (N'submitted', N'under_review')
                  """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (schoolId != null) {
                ps.setLong(1, schoolId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            log.debug("Support referrals count query skipped: {}", e.getMessage());
        }
        return 0;
    }

    private static int queryActiveStudentsCount(Connection conn, Long schoolId) {
        String sql = schoolId != null
                ? """
                  SELECT COUNT(DISTINCT s.id)
                  FROM dbo.students s
                  JOIN dbo.enrollments e ON e.student_id = s.id
                  WHERE s.status = N'active' AND e.end_date IS NULL AND e.school_id = ?
                  """
                : "SELECT COUNT(*) FROM dbo.students WHERE status = N'active'";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (schoolId != null) {
                ps.setLong(1, schoolId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            log.debug("Active students count query skipped: {}", e.getMessage());
        }
        return 0;
    }

    private static void populateAttentionItems(
            Connection conn, Long schoolId, int tier3Count, List<AttentionItem> items) {
        // 1. Overdue progress-monitoring probes grouped by domain (no student names).
        String dueByDomainSql = schoolId != null
                ? """
                  SELECT TOP (3) p.domain, COUNT(*) AS due_cnt
                  FROM dbo.mtss_intervention_plans p
                  LEFT JOIN (
                      SELECT plan_id, MAX(recorded_on) AS last_probe_on
                      FROM dbo.mtss_progress_points
                      WHERE voided_at IS NULL
                      GROUP BY plan_id
                  ) pp ON pp.plan_id = p.id
                  WHERE p.status = N'active'
                    AND p.school_id = ?
                    AND DATEDIFF(day, COALESCE(pp.last_probe_on, p.starts_on), CAST(SYSUTCDATETIME() AS DATE)) >= p.monitoring_cadence_days
                  GROUP BY p.domain
                  ORDER BY COUNT(*) DESC, p.domain ASC
                  """
                : """
                  SELECT TOP (3) p.domain, COUNT(*) AS due_cnt
                  FROM dbo.mtss_intervention_plans p
                  LEFT JOIN (
                      SELECT plan_id, MAX(recorded_on) AS last_probe_on
                      FROM dbo.mtss_progress_points
                      WHERE voided_at IS NULL
                      GROUP BY plan_id
                  ) pp ON pp.plan_id = p.id
                  WHERE p.status = N'active'
                    AND DATEDIFF(day, COALESCE(pp.last_probe_on, p.starts_on), CAST(SYSUTCDATETIME() AS DATE)) >= p.monitoring_cadence_days
                  GROUP BY p.domain
                  ORDER BY COUNT(*) DESC, p.domain ASC
                  """;
        try (PreparedStatement ps = conn.prepareStatement(dueByDomainSql)) {
            if (schoolId != null) {
                ps.setLong(1, schoolId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && items.size() < MAX_ATTENTION_ITEMS) {
                    String domain = rs.getString("domain");
                    int count = rs.getInt("due_cnt");
                    if (count > 0) {
                        String domainLabel = formatDomainLabel(domain);
                        String href = "reading_irip".equalsIgnoreCase(domain)
                                ? "/counseling/mtss?iripOnly=true"
                                : "/counseling/mtss";
                        items.add(new AttentionItem(
                                "Probe due",
                                count + " " + domainLabel + (count == 1 ? " plan needs a progress probe" : " plans need a progress probe"),
                                "Past scheduled monitoring cadence",
                                href,
                                count >= 5 ? "alert" : "warn"));
                    }
                }
            }
        } catch (SQLException e) {
            log.debug("Overdue probes attention query skipped: {}", e.getMessage());
        }

        // 2. Open support referrals grouped by referral type.
        if (items.size() < MAX_ATTENTION_ITEMS) {
            String refSql = schoolId != null
                    ? """
                      SELECT referral_type, COUNT(*) AS ref_cnt
                      FROM dbo.counseling_support_referrals
                      WHERE status IN (N'submitted', N'under_review') AND school_id = ?
                      GROUP BY referral_type
                      ORDER BY COUNT(*) DESC, referral_type ASC
                      """
                    : """
                      SELECT referral_type, COUNT(*) AS ref_cnt
                      FROM dbo.counseling_support_referrals
                      WHERE status IN (N'submitted', N'under_review')
                      GROUP BY referral_type
                      ORDER BY COUNT(*) DESC, referral_type ASC
                      """;
            try (PreparedStatement ps = conn.prepareStatement(refSql)) {
                if (schoolId != null) {
                    ps.setLong(1, schoolId);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next() && items.size() < MAX_ATTENTION_ITEMS) {
                        String type = rs.getString("referral_type");
                        int count = rs.getInt("ref_cnt");
                        if (count > 0) {
                            String typeLabel = "plan_504".equalsIgnoreCase(type) ? "Section 504" : "IDEA evaluation";
                            items.add(new AttentionItem(
                                    "Referral",
                                    count + " " + typeLabel + (count == 1 ? " referral waiting for review" : " referrals waiting for review"),
                                    "Submitted or under MTSS team review",
                                    "/counseling/referrals",
                                    "alert"));
                        }
                    }
                }
            } catch (SQLException e) {
                log.debug("Support referral attention query skipped: {}", e.getMessage());
            }
        }

        // 3. Unreviewed high-risk EWS flags.
        if (items.size() < MAX_ATTENTION_ITEMS) {
            String ewsUnreviewedSql = schoolId != null
                    ? """
                      SELECT COUNT(*)
                      FROM dbo.student_ews_snapshots e
                      WHERE e.risk_tier = N'high_risk'
                        AND e.review_status = N'unreviewed'
                        AND e.school_id = ?
                        AND (e.school_year_id = (SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC)
                             OR NOT EXISTS (SELECT 1 FROM dbo.school_years WHERE is_current = 1))
                      """
                    : """
                      SELECT COUNT(*)
                      FROM dbo.student_ews_snapshots e
                      WHERE e.risk_tier = N'high_risk'
                        AND e.review_status = N'unreviewed'
                        AND (e.school_year_id = (SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC)
                             OR NOT EXISTS (SELECT 1 FROM dbo.school_years WHERE is_current = 1))
                      """;
            try (PreparedStatement ps = conn.prepareStatement(ewsUnreviewedSql)) {
                if (schoolId != null) {
                    ps.setLong(1, schoolId);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        int count = rs.getInt(1);
                        if (count > 0) {
                            items.add(new AttentionItem(
                                    "Early warning",
                                    count + " high-risk EWS " + (count == 1 ? "flag needs triage" : "flags need triage"),
                                    "Unreviewed attendance, behavior, or course alerts",
                                    "/counseling/ews?riskTier=high_risk&triage=unreviewed",
                                    "alert"));
                        }
                    }
                }
            } catch (SQLException e) {
                log.debug("Unreviewed EWS attention query skipped: {}", e.getMessage());
            }
        }

        // 4. Low-fidelity plans (< 80% delivered vs planned minutes in the last 30 days).
        if (items.size() < MAX_ATTENTION_ITEMS) {
            String lowFidelitySql = schoolId != null
                    ? """
                      SELECT COUNT(*)
                      FROM (
                          SELECT f.plan_id
                          FROM dbo.mtss_fidelity_logs f
                          JOIN dbo.mtss_intervention_plans p ON p.id = f.plan_id
                          WHERE p.status = N'active'
                            AND p.school_id = ?
                            AND f.session_date >= DATEADD(day, -30, CAST(SYSUTCDATETIME() AS DATE))
                          GROUP BY f.plan_id
                          HAVING SUM(f.planned_minutes) > 0
                             AND (SUM(f.delivered_minutes) * 100.0 / SUM(f.planned_minutes)) < 80.0
                      ) low_fid
                      """
                    : """
                      SELECT COUNT(*)
                      FROM (
                          SELECT f.plan_id
                          FROM dbo.mtss_fidelity_logs f
                          JOIN dbo.mtss_intervention_plans p ON p.id = f.plan_id
                          WHERE p.status = N'active'
                            AND f.session_date >= DATEADD(day, -30, CAST(SYSUTCDATETIME() AS DATE))
                          GROUP BY f.plan_id
                          HAVING SUM(f.planned_minutes) > 0
                             AND (SUM(f.delivered_minutes) * 100.0 / SUM(f.planned_minutes)) < 80.0
                      ) low_fid
                      """;
            try (PreparedStatement ps = conn.prepareStatement(lowFidelitySql)) {
                if (schoolId != null) {
                    ps.setLong(1, schoolId);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        int count = rs.getInt(1);
                        if (count > 0) {
                            items.add(new AttentionItem(
                                    "Fidelity",
                                    count + (count == 1 ? " active plan is" : " active plans are") + " below 80% delivery fidelity",
                                    "Last 30 days of logged intervention minutes",
                                    "/counseling/mtss",
                                    "warn"));
                        }
                    }
                }
            } catch (SQLException e) {
                log.debug("Fidelity attention query skipped: {}", e.getMessage());
            }
        }

        // 5. IRIP / Read by Grade Three plans awaiting parent notification.
        if (items.size() < MAX_ATTENTION_ITEMS) {
            String iripNotifySql = schoolId != null
                    ? """
                      SELECT COUNT(*)
                      FROM dbo.mtss_intervention_plans
                      WHERE status = N'active'
                        AND school_id = ?
                        AND (domain = N'reading_irip' OR irip_identified_on IS NOT NULL)
                        AND irip_parent_notified_on IS NULL
                      """
                    : """
                      SELECT COUNT(*)
                      FROM dbo.mtss_intervention_plans
                      WHERE status = N'active'
                        AND (domain = N'reading_irip' OR irip_identified_on IS NOT NULL)
                        AND irip_parent_notified_on IS NULL
                      """;
            try (PreparedStatement ps = conn.prepareStatement(iripNotifySql)) {
                if (schoolId != null) {
                    ps.setLong(1, schoolId);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        int count = rs.getInt(1);
                        if (count > 0) {
                            items.add(new AttentionItem(
                                    "IRIP review",
                                    count + " IRIP " + (count == 1 ? "plan awaits" : "plans await") + " family notification",
                                    "Read by Grade Three family notice check",
                                    "/counseling/mtss?iripOnly=true",
                                    "warn"));
                        }
                    }
                }
            } catch (SQLException e) {
                log.debug("IRIP notification attention query skipped: {}", e.getMessage());
            }
        }

        // 6. Active Tier 3 intensive plans reminder if space remains.
        if (items.size() < MAX_ATTENTION_ITEMS && tier3Count > 0) {
            items.add(new AttentionItem(
                    "Tier 3",
                    tier3Count + " active Tier 3 intensive " + (tier3Count == 1 ? "plan" : "plans"),
                    "Review progress aimlines and Child Find readiness",
                    "/counseling/mtss?tier=tier_3",
                    "info"));
        }
    }

    private static List<GroupShortcut> queryMyGroups(Connection conn, long actorUserId, Long schoolId) {
        String sql = schoolId != null
                ? """
                  SELECT TOP (6)
                         g.id,
                         g.group_name,
                         g.tier,
                         g.domain,
                         g.schedule_label,
                         g.room_label,
                         g.planned_minutes,
                         COUNT(gm.id) AS member_count
                  FROM dbo.mtss_intervention_groups g
                  LEFT JOIN dbo.mtss_group_members gm ON gm.group_id = g.id AND gm.active = 1
                  WHERE g.active = 1 AND g.school_id = ?
                  GROUP BY g.id, g.group_name, g.tier, g.domain, g.schedule_label, g.room_label, g.planned_minutes, g.lead_user_id
                  ORDER BY CASE WHEN g.lead_user_id = ? THEN 0 ELSE 1 END, g.group_name ASC, g.id ASC
                  """
                : """
                  SELECT TOP (6)
                         g.id,
                         g.group_name,
                         g.tier,
                         g.domain,
                         g.schedule_label,
                         g.room_label,
                         g.planned_minutes,
                         COUNT(gm.id) AS member_count
                  FROM dbo.mtss_intervention_groups g
                  LEFT JOIN dbo.mtss_group_members gm ON gm.group_id = g.id AND gm.active = 1
                  WHERE g.active = 1
                  GROUP BY g.id, g.group_name, g.tier, g.domain, g.schedule_label, g.room_label, g.planned_minutes, g.lead_user_id
                  ORDER BY CASE WHEN g.lead_user_id = ? THEN 0 ELSE 1 END, g.group_name ASC, g.id ASC
                  """;
        List<GroupShortcut> out = new ArrayList<>(MAX_GROUPS);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (schoolId != null) {
                ps.setLong(1, schoolId);
                ps.setLong(2, actorUserId);
            } else {
                ps.setLong(1, actorUserId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong("id");
                    out.add(new GroupShortcut(
                            id,
                            rs.getString("group_name"),
                            rs.getString("tier"),
                            rs.getString("domain"),
                            rs.getString("schedule_label"),
                            rs.getString("room_label"),
                            rs.getInt("planned_minutes"),
                            rs.getInt("member_count"),
                            "/counseling/mtss/groups?groupId=" + id));
                }
            }
        } catch (SQLException e) {
            log.debug("MTSS intervention groups query skipped: {}", e.getMessage());
            return List.of();
        }
        return List.copyOf(out);
    }

    private static LastSyncPulse queryLastSyncPulse(Connection conn) {
        String sql = """
                SELECT TOP (1)
                       id, source_kind, source_label, status, rows_total, rows_upserted, finished_at, started_at
                FROM dbo.mtss_sync_runs
                WHERE dry_run = 0 AND status = N'completed'
                ORDER BY COALESCE(finished_at, started_at) DESC, id DESC
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                Timestamp ts = rs.getTimestamp("finished_at");
                if (ts == null) {
                    ts = rs.getTimestamp("started_at");
                }
                return new LastSyncPulse(
                        rs.getLong("id"),
                        rs.getString("source_kind"),
                        rs.getString("source_label"),
                        rs.getString("status"),
                        rs.getInt("rows_total"),
                        rs.getInt("rows_upserted"),
                        ts == null ? null : ts.toInstant());
            }
        } catch (SQLException e) {
            log.debug("MTSS sync pulse query skipped: {}", e.getMessage());
        }
        return null;
    }

    private static String normalizeHostSisLabel(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Host SIS";
        }
        return raw.trim();
    }

    private static String formatDomainLabel(String domain) {
        if (domain == null || domain.isBlank()) {
            return "Intervention";
        }
        return switch (domain.trim().toLowerCase(Locale.ROOT)) {
            case "reading_irip" -> "Reading (IRIP)";
            case "reading_general" -> "Reading";
            case "math" -> "Math";
            case "behavior_cico" -> "Behavior / CICO";
            case "attendance_support" -> "Attendance";
            case "credit_recovery" -> "Credit recovery";
            case "social_emotional" -> "Social-emotional";
            default -> domain;
        };
    }
}
