package org.hydrogen.domain.security;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.security.ZeroTrustModels.FrozenAccountView;
import org.hydrogen.domain.security.ZeroTrustModels.KillSwitchResult;
import org.hydrogen.domain.security.ZeroTrustModels.SessionCheckResult;
import org.hydrogen.domain.security.ZeroTrustModels.UserSessionView;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Tracks active web sessions in {@code dbo.user_session_registry}, enforces immediate revocation
 * and account freezes ({@code dbo.user_account_freezes}), detects mid-session network + device drift,
 * and powers the 1-click Compromise Kill-Switch (revoking both web sessions and mobile {@code dbo.oauth_tokens}).
 */
public class ZeroTrustSessionService {

    private static final Duration HEARTBEAT_INTERVAL = Duration.ofMinutes(2);

    private final ZeroTrustPolicyService policyService;

    public ZeroTrustSessionService(ZeroTrustPolicyService policyService) {
        this.policyService = Objects.requireNonNull(policyService, "policyService");
    }

    public boolean isAccountFrozen(DataSource ds, long userId) {
        if (ds == null || userId <= 0) {
            return false;
        }
        try {
            Integer found = JdbcClient.create(ds)
                    .sql("SELECT TOP (1) 1 FROM dbo.user_account_freezes WHERE user_id = ? AND frozen = 1")
                    .param(userId)
                    .query(Integer.class)
                    .optional()
                    .orElse(null);
            return found != null;
        } catch (RuntimeException ex) {
            if (isMissingObject(ex)) {
                return false;
            }
            throw ex;
        }
    }

    /**
     * Registers or touches a live session, checks account freeze &amp; session revocation, and detects
     * simultaneous IP-prefix + User-Agent drift mid-session.
     */
    public SessionCheckResult registerOrCheckSession(
            DataSource ds,
            String rawSessionId,
            long userId,
            String clientIp,
            String userAgent,
            String authMethod) {
        Objects.requireNonNull(ds, "ds");
        if (rawSessionId == null || rawSessionId.isBlank() || userId <= 0) {
            return SessionCheckResult.ok(false, null);
        }
        try {
            if (isAccountFrozen(ds, userId)) {
                return SessionCheckResult.denied("account_frozen");
            }
            String sessionHash = ZeroTrustPolicyService.sha256Hex(rawSessionId);
            String ipPrefix = ZeroTrustPolicyService.maskIpPrefix(clientIp);
            String uaHash = ZeroTrustPolicyService.sha256Hex(userAgent == null ? "" : userAgent.trim());
            String deviceLabel = ZeroTrustPolicyService.parseDeviceLabel(userAgent);
            String cleanMethod = (authMethod == null || authMethod.isBlank()) ? "session" : authMethod.trim();
            if (cleanMethod.length() > 32) {
                cleanMethod = cleanMethod.substring(0, 32);
            }

            JdbcClient jdbc = JdbcClient.create(ds);
            record Existing(
                    long id, long userId, String ipPrefix, String uaHash,
                    Instant lastSeenAt, Instant stepUpVerifiedAt, Instant revokedAt) {}

            Optional<Existing> existingOpt = jdbc.sql("""
                            SELECT id, user_id, ip_prefix, user_agent_hash, last_seen_at, step_up_verified_at, revoked_at
                            FROM dbo.user_session_registry
                            WHERE session_id_hash = ?
                            """)
                    .param(sessionHash)
                    .query((rs, n) -> new Existing(
                            rs.getLong("id"),
                            rs.getLong("user_id"),
                            rs.getString("ip_prefix"),
                            rs.getString("user_agent_hash"),
                            toInstant(rs.getTimestamp("last_seen_at")),
                            toInstant(rs.getTimestamp("step_up_verified_at")),
                            toInstant(rs.getTimestamp("revoked_at"))))
                    .optional();

            Instant now = Instant.now();
            if (existingOpt.isEmpty()) {
                jdbc.sql("""
                                INSERT INTO dbo.user_session_registry (
                                    session_id_hash, user_id, device_label, ip_prefix, user_agent_hash,
                                    auth_method, created_at, last_seen_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(sessionHash, userId, deviceLabel, ipPrefix, uaHash, cleanMethod,
                                Timestamp.from(now), Timestamp.from(now))
                        .update();
                return SessionCheckResult.ok(false, null);
            }

            Existing ex = existingOpt.get();
            if (ex.revokedAt() != null) {
                return SessionCheckResult.denied("session_revoked");
            }
            if (ex.userId() != userId) {
                return SessionCheckResult.denied("session_revoked");
            }

            boolean ipChanged = !ipPrefix.equalsIgnoreCase(ex.ipPrefix());
            boolean uaChanged = !uaHash.equalsIgnoreCase(ex.uaHash());
            boolean driftDetected = ipChanged && uaChanged;

            if (driftDetected || ex.lastSeenAt() == null
                    || Duration.between(ex.lastSeenAt(), now).compareTo(HEARTBEAT_INTERVAL) >= 0) {
                jdbc.sql("""
                                UPDATE dbo.user_session_registry
                                   SET last_seen_at = ?,
                                       ip_prefix = ?,
                                       user_agent_hash = ?,
                                       device_label = ?
                                 WHERE id = ?
                                """)
                        .params(Timestamp.from(now), ipPrefix, uaHash, deviceLabel, ex.id())
                        .update();
            }

            return SessionCheckResult.ok(driftDetected, ex.stepUpVerifiedAt());
        } catch (RuntimeException ex) {
            if (isMissingObject(ex)) {
                return SessionCheckResult.ok(false, null);
            }
            throw ex;
        }
    }

    public void markStepUpVerified(DataSource ds, String rawSessionId, long userId, Instant verifiedAt) {
        if (ds == null || rawSessionId == null || rawSessionId.isBlank() || userId <= 0) {
            return;
        }
        String hash = ZeroTrustPolicyService.sha256Hex(rawSessionId);
        Instant ts = verifiedAt != null ? verifiedAt : Instant.now();
        try {
            JdbcClient.create(ds).sql("""
                            UPDATE dbo.user_session_registry
                               SET step_up_verified_at = ?,
                                   last_seen_at = ?
                             WHERE session_id_hash = ? AND user_id = ? AND revoked_at IS NULL
                            """)
                    .params(Timestamp.from(ts), Timestamp.from(ts), hash, userId)
                    .update();
        } catch (RuntimeException ex) {
            if (!isMissingObject(ex)) {
                throw ex;
            }
        }
    }

    public List<UserSessionView> listMySessions(DataSource ds, long userId, String currentRawSessionId) {
        Objects.requireNonNull(ds, "ds");
        String currentHash = (currentRawSessionId == null || currentRawSessionId.isBlank())
                ? ""
                : ZeroTrustPolicyService.sha256Hex(currentRawSessionId);
        return JdbcClient.create(ds).sql("""
                        SELECT TOP (50) s.id, s.session_id_hash, s.user_id,
                               COALESCE(u.display_name COLLATE DATABASE_DEFAULT, u.email COLLATE DATABASE_DEFAULT, N'User') AS display_name,
                               u.email, s.device_label, s.ip_prefix, s.auth_method,
                               s.created_at, s.last_seen_at, s.step_up_verified_at, s.revoked_at, s.revoked_reason
                        FROM dbo.user_session_registry s
                        JOIN dbo.users u ON u.id = s.user_id
                        WHERE s.user_id = ?
                          AND (s.revoked_at IS NULL OR s.revoked_at >= DATEADD(DAY, -7, SYSUTCDATETIME()))
                        ORDER BY CASE WHEN s.revoked_at IS NULL THEN 0 ELSE 1 END,
                                 s.last_seen_at DESC, s.id DESC
                        """)
                .param(userId)
                .query((rs, n) -> mapSession(rs, currentHash))
                .list();
    }

    public List<UserSessionView> listDistrictActiveSessions(
            DataSource ds, long actorUserId, String currentRawSessionId, int limit) {
        Objects.requireNonNull(ds, "ds");
        policyService.requireZeroTrustView(ds, actorUserId);
        String currentHash = (currentRawSessionId == null || currentRawSessionId.isBlank())
                ? ""
                : ZeroTrustPolicyService.sha256Hex(currentRawSessionId);
        int safeLimit = Math.max(10, Math.min(200, limit));
        return JdbcClient.create(ds).sql("""
                        SELECT TOP (?) s.id, s.session_id_hash, s.user_id,
                               COALESCE(u.display_name COLLATE DATABASE_DEFAULT, u.email COLLATE DATABASE_DEFAULT, N'User') AS display_name,
                               u.email, s.device_label, s.ip_prefix, s.auth_method,
                               s.created_at, s.last_seen_at, s.step_up_verified_at, s.revoked_at, s.revoked_reason
                        FROM dbo.user_session_registry s
                        JOIN dbo.users u ON u.id = s.user_id
                        WHERE s.revoked_at IS NULL
                        ORDER BY s.last_seen_at DESC, s.id DESC
                        """)
                .param(safeLimit)
                .query((rs, n) -> mapSession(rs, currentHash))
                .list();
    }

    public List<FrozenAccountView> listFrozenAccounts(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        policyService.requireZeroTrustView(ds, actorUserId);
        return JdbcClient.create(ds).sql("""
                        SELECT f.user_id,
                               COALESCE(u.display_name COLLATE DATABASE_DEFAULT, u.email COLLATE DATABASE_DEFAULT, N'User') AS display_name,
                               u.email, f.reason,
                               COALESCE(a.display_name COLLATE DATABASE_DEFAULT, a.email COLLATE DATABASE_DEFAULT, N'Security Automation') AS frozen_by_name,
                               f.frozen_at
                        FROM dbo.user_account_freezes f
                        JOIN dbo.users u ON u.id = f.user_id
                        LEFT JOIN dbo.users a ON a.id = f.frozen_by_user_id
                        WHERE f.frozen = 1
                        ORDER BY f.frozen_at DESC
                        """)
                .query((rs, n) -> new FrozenAccountView(
                        rs.getLong("user_id"),
                        rs.getString("display_name"),
                        rs.getString("email"),
                        rs.getString("reason"),
                        rs.getString("frozen_by_name"),
                        toInstant(rs.getTimestamp("frozen_at"))))
                .list();
    }

    public void revokeOwnSession(DataSource ds, long userId, long sessionRegistryId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient.create(ds).sql("""
                        UPDATE dbo.user_session_registry
                           SET revoked_at = SYSUTCDATETIME(),
                               revoked_by_user_id = ?,
                               revoked_reason = N'Signed out by user'
                         WHERE id = ? AND user_id = ? AND revoked_at IS NULL
                        """)
                .params(userId, sessionRegistryId, userId)
                .update();
    }

    public int revokeAllOtherOwnSessions(DataSource ds, long userId, String currentRawSessionId) {
        Objects.requireNonNull(ds, "ds");
        String currentHash = (currentRawSessionId == null || currentRawSessionId.isBlank())
                ? ""
                : ZeroTrustPolicyService.sha256Hex(currentRawSessionId);
        return JdbcClient.create(ds).sql("""
                        UPDATE dbo.user_session_registry
                           SET revoked_at = SYSUTCDATETIME(),
                               revoked_by_user_id = ?,
                               revoked_reason = N'Signed out all other devices'
                         WHERE user_id = ?
                           AND revoked_at IS NULL
                           AND session_id_hash <> ?
                        """)
                .params(userId, userId, currentHash)
                .update();
    }

    public void adminRevokeSession(DataSource ds, long actorUserId, long sessionRegistryId, String reason) {
        Objects.requireNonNull(ds, "ds");
        policyService.requireZeroTrustManage(ds, actorUserId);
        String cleanReason = cleanReason(reason, "Revoked by district security admin");
        JdbcClient.create(ds).sql("""
                        UPDATE dbo.user_session_registry
                           SET revoked_at = SYSUTCDATETIME(),
                               revoked_by_user_id = ?,
                               revoked_reason = ?
                         WHERE id = ? AND revoked_at IS NULL
                        """)
                .params(actorUserId, cleanReason, sessionRegistryId)
                .update();
    }

    /**
     * 1-Click Compromise Kill-Switch: revokes all active web sessions in {@code dbo.user_session_registry},
     * revokes all active mobile/OAuth access and refresh tokens in {@code dbo.oauth_tokens}, and optionally
     * freezes the user account in {@code dbo.user_account_freezes}.
     */
    public KillSwitchResult executeKillSwitch(
            DataSource ds,
            long actorUserId,
            long targetUserId,
            boolean freezeAccount,
            String reason) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId > 0) {
            policyService.requireZeroTrustManage(ds, actorUserId);
        }
        String cleanReason = cleanReason(reason, "Compromise kill-switch triggered by IT security");
        int sessionsRevoked = JdbcClient.create(ds).sql("""
                        UPDATE dbo.user_session_registry
                           SET revoked_at = SYSUTCDATETIME(),
                               revoked_by_user_id = ?,
                               revoked_reason = ?
                         WHERE user_id = ? AND revoked_at IS NULL
                        """)
                .params(actorUserId > 0 ? actorUserId : null, cleanReason, targetUserId)
                .update();

        int oauthRevoked = 0;
        try {
            oauthRevoked = JdbcClient.create(ds).sql("""
                            UPDATE dbo.oauth_tokens
                               SET revoked_at = SYSUTCDATETIME(),
                                   revoked_reason = ?
                             WHERE user_id = ? AND revoked_at IS NULL
                            """)
                    .params(cleanReason, targetUserId)
                    .update();
        } catch (RuntimeException ex) {
            if (!isMissingObject(ex)) {
                throw ex;
            }
        }

        if (freezeAccount) {
            upsertFreezeState(ds, actorUserId, targetUserId, true, cleanReason);
        }
        return new KillSwitchResult(targetUserId, sessionsRevoked, oauthRevoked, freezeAccount);
    }

    public void unfreezeAccount(DataSource ds, long actorUserId, long targetUserId) {
        Objects.requireNonNull(ds, "ds");
        policyService.requireZeroTrustManage(ds, actorUserId);
        upsertFreezeState(ds, actorUserId, targetUserId, false, null);
    }

    /** Internal auto-freeze hook invoked by {@link ZeroTrustAnomalyService} on critical anomalies. */
    KillSwitchResult autoFreezeForCriticalAnomaly(DataSource ds, long targetUserId, String reason) {
        return executeKillSwitch(ds, 0L, targetUserId, true, reason);
    }

    private void upsertFreezeState(
            DataSource ds, long actorUserId, long targetUserId, boolean frozen, String reason) {
        try {
            if (actorUserId > 0) {
                new ActorContextConnection(ds).runAs(actorUserId, conn ->
                        writeFreezeRow(conn, actorUserId, targetUserId, frozen, reason));
            } else {
                try (var conn = ds.getConnection()) {
                    writeFreezeRow(conn, null, targetUserId, frozen, reason);
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update account freeze state", ex);
        }
    }

    private static void writeFreezeRow(
            java.sql.Connection conn, Long actorUserId, long targetUserId, boolean frozen, String reason)
            throws SQLException {
        int updated;
        if (frozen) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.user_account_freezes
                       SET frozen = 1,
                           reason = ?,
                           frozen_by_user_id = ?,
                           frozen_at = SYSUTCDATETIME(),
                           updated_at = SYSUTCDATETIME()
                     WHERE user_id = ?
                    """)) {
                ps.setString(1, reason);
                if (actorUserId == null) {
                    ps.setNull(2, java.sql.Types.BIGINT);
                } else {
                    ps.setLong(2, actorUserId);
                }
                ps.setLong(3, targetUserId);
                updated = ps.executeUpdate();
            }
            if (updated == 0) {
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.user_account_freezes (
                            user_id, frozen, reason, frozen_by_user_id, frozen_at, updated_at
                        )
                        VALUES (?, 1, ?, ?, SYSUTCDATETIME(), SYSUTCDATETIME())
                        """)) {
                    ins.setLong(1, targetUserId);
                    ins.setString(2, reason);
                    if (actorUserId == null) {
                        ins.setNull(3, java.sql.Types.BIGINT);
                    } else {
                        ins.setLong(3, actorUserId);
                    }
                    ins.executeUpdate();
                }
            }
        } else {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.user_account_freezes
                       SET frozen = 0,
                           unfrozen_by_user_id = ?,
                           unfrozen_at = SYSUTCDATETIME(),
                           updated_at = SYSUTCDATETIME()
                     WHERE user_id = ?
                    """)) {
                if (actorUserId == null) {
                    ps.setNull(1, java.sql.Types.BIGINT);
                } else {
                    ps.setLong(1, actorUserId);
                }
                ps.setLong(2, targetUserId);
                ps.executeUpdate();
            }
        }
    }

    private static UserSessionView mapSession(ResultSet rs, String currentHash) throws SQLException {
        String hash = rs.getString("session_id_hash");
        return new UserSessionView(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("display_name"),
                rs.getString("email"),
                rs.getString("device_label"),
                rs.getString("ip_prefix"),
                rs.getString("auth_method"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("last_seen_at")),
                toInstant(rs.getTimestamp("step_up_verified_at")),
                toInstant(rs.getTimestamp("revoked_at")),
                rs.getString("revoked_reason"),
                !currentHash.isEmpty() && currentHash.equalsIgnoreCase(hash));
    }

    private static String cleanReason(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String t = raw.trim();
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    private static boolean isMissingObject(Throwable ex) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sqlEx && (sqlEx.getErrorCode() == 208 || sqlEx.getErrorCode() == 207)) {
                return true;
            }
        }
        return false;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
