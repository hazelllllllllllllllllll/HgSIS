package org.hydrogen.domain.security;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.security.ZeroTrustModels.AnomalyScanResult;
import org.hydrogen.domain.security.ZeroTrustModels.SecurityAnomalyView;
import org.hydrogen.domain.security.ZeroTrustModels.ZeroTrustPolicy;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real-Time FERPA Anomaly &amp; Exfiltration Detector ({@code dbo.security_anomaly_alerts}).
 *
 * <p>Scans {@code dbo.access_log_entries} for rapid student profile sweeps, off-hours bulk exports,
 * and repeated 403/404 access probing, records mid-session IP+device drift alerts, and optionally
 * auto-freezes compromised accounts when {@link ZeroTrustPolicy#autoFreezeCriticalAnomaly()} is enabled.
 */
public class ZeroTrustAnomalyService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> VALID_RESOLUTION_STATUSES = Set.of("acknowledged", "dismissed");
    private static final int PROBING_THRESHOLD_5_MIN = 15;

    private final ZeroTrustPolicyService policyService;
    private final ZeroTrustSessionService sessionService;

    public ZeroTrustAnomalyService(
            ZeroTrustPolicyService policyService,
            ZeroTrustSessionService sessionService) {
        this.policyService = Objects.requireNonNull(policyService, "policyService");
        this.sessionService = Objects.requireNonNull(sessionService, "sessionService");
    }

    public List<SecurityAnomalyView> listAlerts(DataSource ds, long actorUserId, boolean includeResolved) {
        Objects.requireNonNull(ds, "ds");
        policyService.requireZeroTrustView(ds, actorUserId);
        String where = includeResolved ? "" : "WHERE a.status = N'open'";
        return JdbcClient.create(ds).sql(
                        "SELECT TOP (100) a.id, a.user_id, "
                                + "COALESCE(u.display_name COLLATE DATABASE_DEFAULT, u.email COLLATE DATABASE_DEFAULT, N'System / Unknown') AS user_name, "
                                + "u.email AS user_email, a.alert_type, a.severity, a.summary, a.details_json, "
                                + "a.status, a.detected_at, "
                                + "COALESCE(r.display_name COLLATE DATABASE_DEFAULT, r.email COLLATE DATABASE_DEFAULT) AS resolved_by_name, "
                                + "a.resolved_at, a.resolution_note "
                                + "FROM dbo.security_anomaly_alerts a "
                                + "LEFT JOIN dbo.users u ON u.id = a.user_id "
                                + "LEFT JOIN dbo.users r ON r.id = a.resolved_by_user_id "
                                + where
                                + " ORDER BY CASE WHEN a.status = N'open' THEN 0 ELSE 1 END, "
                                + "CASE a.severity WHEN N'critical' THEN 0 WHEN N'high' THEN 1 ELSE 2 END, "
                                + "a.detected_at DESC, a.id DESC")
                .query((rs, n) -> mapAlert(rs))
                .list();
    }

    public int countOpenAlerts(DataSource ds) {
        try {
            Integer count = JdbcClient.create(ds)
                    .sql("SELECT COUNT(*) FROM dbo.security_anomaly_alerts WHERE status = N'open'")
                    .query(Integer.class)
                    .single();
            return count == null ? 0 : count;
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    /** Records a mid-session IP + device drift alert (deduplicated per user within 30 minutes). */
    public void recordSessionDriftAlert(
            DataSource ds, long userId, String newIpPrefix, String newDeviceLabel) {
        if (ds == null || userId <= 0) {
            return;
        }
        try {
            if (hasRecentOpenAlert(ds, userId, "session_drift")) {
                return;
            }
            String details = JSON.writeValueAsString(Map.of(
                    "newIpPrefix", newIpPrefix == null ? "unknown" : newIpPrefix,
                    "newDeviceLabel", newDeviceLabel == null ? "Web browser" : newDeviceLabel));
            insertAlert(
                    ds,
                    userId,
                    "session_drift",
                    "high",
                    "Active session switched both network prefix and browser fingerprint mid-session.",
                    details,
                    "open");
        } catch (RuntimeException ignored) {
            // Never disrupt user traffic if alert persistence encounters a transient error
        }
    }

    /**
     * Scans recent {@code dbo.access_log_entries} against the district's {@link ZeroTrustPolicy}
     * thresholds and raises deduplicated alerts.
     */
    public AnomalyScanResult runAnomalyScan(DataSource ds, long actorUserId, ZoneId districtZone) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId > 0) {
            policyService.requireZeroTrustView(ds, actorUserId);
        }
        ZeroTrustPolicy policy = policyService.loadPolicy(ds);
        ZoneId zone = districtZone != null ? districtZone : ZoneId.of("America/Detroit");
        JdbcClient jdbc = JdbcClient.create(ds);

        int raised = 0;
        int critical = 0;
        int autoFrozen = 0;

        // 1. Rapid student record sweep (>= threshold distinct student profile paths in last 5 minutes)
        record UserCount(long userId, int cnt) {}
        List<UserCount> sweeps = jdbc.sql("""
                        SELECT user_id, COUNT(DISTINCT path) AS cnt
                        FROM dbo.access_log_entries
                        WHERE user_id IS NOT NULL
                          AND path LIKE N'/students/%'
                          AND created_at >= DATEADD(MINUTE, -5, SYSUTCDATETIME())
                        GROUP BY user_id
                        HAVING COUNT(DISTINCT path) >= ?
                        """)
                .param(policy.studentSweepThreshold())
                .query((rs, n) -> new UserCount(rs.getLong("user_id"), rs.getInt("cnt")))
                .list();

        for (UserCount s : sweeps) {
            if (hasRecentOpenAlert(ds, s.userId(), "rapid_student_sweep")) {
                continue;
            }
            boolean shouldFreeze = policy.autoFreezeCriticalAnomaly();
            String status = shouldFreeze ? "auto_frozen" : "open";
            String summary = "Accessed " + s.cnt() + " distinct student paths within 5 minutes (threshold: "
                    + policy.studentSweepThreshold() + ").";
            String details = JSON.writeValueAsString(Map.of(
                    "distinctPaths5Min", s.cnt(),
                    "threshold", policy.studentSweepThreshold()));
            insertAlert(ds, s.userId(), "rapid_student_sweep", "critical", summary, details, status);
            raised++;
            critical++;
            if (shouldFreeze) {
                sessionService.autoFreezeForCriticalAnomaly(
                        ds, s.userId(), "Auto-frozen after rapid student record sweep (" + s.cnt() + " records/5 min).");
                autoFrozen++;
            }
        }

        // 2. Off-hours bulk exports (exports logged in last 24h occurring outside district operating hours)
        record ExportHit(long userId, String action, String path, Instant createdAt) {}
        List<ExportHit> exports = jdbc.sql("""
                        SELECT user_id, action, path, created_at
                        FROM dbo.access_log_entries
                        WHERE user_id IS NOT NULL
                          AND (LOWER(action) LIKE N'%export%' OR LOWER(path) LIKE N'%/export%')
                          AND created_at >= DATEADD(HOUR, -24, SYSUTCDATETIME())
                        ORDER BY created_at DESC
                        """)
                .query((rs, n) -> new ExportHit(
                        rs.getLong("user_id"),
                        rs.getString("action"),
                        rs.getString("path"),
                        toInstant(rs.getTimestamp("created_at"))))
                .list();

        for (ExportHit hit : exports) {
            if (hit.createdAt() == null) {
                continue;
            }
            int localHour = ZonedDateTime.ofInstant(hit.createdAt(), zone).getHour();
            boolean offHours = isOffHours(localHour, policy.operatingStartHour(), policy.operatingEndHour());
            if (!offHours || hasRecentOpenAlert(ds, hit.userId(), "off_hours_export")) {
                continue;
            }
            String summary = "Bulk data export (" + hit.action() + ") executed outside district hours at "
                    + String.format(Locale.ROOT, "%02d:00", localHour) + " local time.";
            String details = JSON.writeValueAsString(Map.of(
                    "action", hit.action() == null ? "" : hit.action(),
                    "path", hit.path() == null ? "" : hit.path(),
                    "localHour", localHour));
            insertAlert(ds, hit.userId(), "off_hours_export", "high", summary, details, "open");
            raised++;
        }

        // 3. Repeated 403/404 access probing burst in last 5 minutes
        List<UserCount> probes = jdbc.sql("""
                        SELECT user_id, COUNT(*) AS cnt
                        FROM dbo.access_log_entries
                        WHERE user_id IS NOT NULL
                          AND http_status IN (403, 404)
                          AND created_at >= DATEADD(MINUTE, -5, SYSUTCDATETIME())
                        GROUP BY user_id
                        HAVING COUNT(*) >= ?
                        """)
                .param(PROBING_THRESHOLD_5_MIN)
                .query((rs, n) -> new UserCount(rs.getLong("user_id"), rs.getInt("cnt")))
                .list();

        for (UserCount p : probes) {
            if (hasRecentOpenAlert(ds, p.userId(), "auth_probing")) {
                continue;
            }
            String summary = "Triggered " + p.cnt() + " denied/not-found responses within 5 minutes.";
            String details = JSON.writeValueAsString(Map.of("deniedCount5Min", p.cnt()));
            insertAlert(ds, p.userId(), "auth_probing", "high", summary, details, "open");
            raised++;
        }

        return new AnomalyScanResult(raised, critical, autoFrozen);
    }

    public void resolveAlert(
            DataSource ds, long actorUserId, long alertId, String newStatus, String note) {
        Objects.requireNonNull(ds, "ds");
        policyService.requireZeroTrustManage(ds, actorUserId);
        String cleanStatus = newStatus == null ? "" : newStatus.trim().toLowerCase(Locale.ROOT);
        if (!VALID_RESOLUTION_STATUSES.contains(cleanStatus)) {
            throw new IllegalArgumentException("Choose acknowledged or dismissed.");
        }
        String cleanNote = (note == null || note.isBlank()) ? null
                : (note.trim().length() > 400 ? note.trim().substring(0, 400) : note.trim());

        JdbcClient.create(ds).sql("""
                        UPDATE dbo.security_anomaly_alerts
                           SET status = ?,
                               resolved_by_user_id = ?,
                               resolved_at = SYSUTCDATETIME(),
                               resolution_note = ?
                         WHERE id = ?
                        """)
                .params(cleanStatus, actorUserId, cleanNote, alertId)
                .update();
    }

    public void freezeUserFromAlert(DataSource ds, long actorUserId, long alertId, String note) {
        Objects.requireNonNull(ds, "ds");
        policyService.requireZeroTrustManage(ds, actorUserId);
        Long targetUserId = JdbcClient.create(ds)
                .sql("SELECT user_id FROM dbo.security_anomaly_alerts WHERE id = ?")
                .param(alertId)
                .query((rs, n) -> {
                    long v = rs.getLong("user_id");
                    return rs.wasNull() ? null : v;
                })
                .optional()
                .orElse(null);
        if (targetUserId != null && targetUserId > 0) {
            String reason = (note == null || note.isBlank())
                    ? "Account frozen and sessions revoked from Zero-Trust anomaly alert #" + alertId
                    : note.trim();
            sessionService.executeKillSwitch(ds, actorUserId, targetUserId, true, reason);
        }
        resolveAlert(ds, actorUserId, alertId, "acknowledged",
                (note == null || note.isBlank()) ? "Account frozen and all sessions revoked." : note.trim());
    }

    private static boolean hasRecentOpenAlert(DataSource ds, long userId, String alertType) {
        Integer found = JdbcClient.create(ds).sql("""
                        SELECT TOP (1) 1
                        FROM dbo.security_anomaly_alerts
                        WHERE user_id = ?
                          AND alert_type = ?
                          AND status IN (N'open', N'auto_frozen')
                          AND detected_at >= DATEADD(MINUTE, -30, SYSUTCDATETIME())
                        """)
                .params(userId, alertType)
                .query(Integer.class)
                .optional()
                .orElse(null);
        return found != null;
    }

    private static void insertAlert(
            DataSource ds,
            Long userId,
            String alertType,
            String severity,
            String summary,
            String detailsJson,
            String status) {
        JdbcClient.create(ds).sql("""
                        INSERT INTO dbo.security_anomaly_alerts (
                            user_id, alert_type, severity, summary, details_json, status, detected_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, SYSUTCDATETIME())
                        """)
                .params(userId, alertType, severity, summary, detailsJson, status)
                .update();
    }

    static boolean isOffHours(int localHour, int startHour, int endHour) {
        if (startHour <= endHour) {
            return localHour < startHour || localHour >= endHour;
        }
        return localHour < startHour && localHour >= endHour;
    }

    private static SecurityAnomalyView mapAlert(ResultSet rs) throws SQLException {
        long uidRaw = rs.getLong("user_id");
        Long userId = rs.wasNull() ? null : uidRaw;
        return new SecurityAnomalyView(
                rs.getLong("id"),
                userId,
                rs.getString("user_name"),
                rs.getString("user_email"),
                rs.getString("alert_type"),
                rs.getString("severity"),
                rs.getString("summary"),
                rs.getString("details_json"),
                rs.getString("status"),
                toInstant(rs.getTimestamp("detected_at")),
                rs.getString("resolved_by_name"),
                toInstant(rs.getTimestamp("resolved_at")),
                rs.getString("resolution_note"));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
