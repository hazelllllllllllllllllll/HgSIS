package org.hydrogen.domain.auth;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Admin Impersonation ("View As") domain service enforcing FERPA dual-actor auditability,
 * privilege/compartment guardrails, and a 60-minute hard TTL.
 *
 * <ul>
 *   <li>Requires {@code district.impersonate_users} on the real administrator.</li>
 *   <li>Strictly forbids impersonating self, inactive accounts, {@code district_admin},
 *       holders of {@code district.impersonate_users}, or holders of sealed Tier-3B compartments
 *       ({@code student_stability_liaison} or any {@code tier3.*} permission).</li>
 *   <li>Persists every session into the append-only {@code dbo.impersonation_sessions} ledger.</li>
 * </ul>
 */
@Service
public class ImpersonationService {

    public static final String PERMISSION_KEY = "district.impersonate_users";
    public static final Duration MAX_TTL = Duration.ofMinutes(60);
    public static final int MIN_REASON_LENGTH = 5;
    public static final int MAX_REASON_LENGTH = 300;
    private static final int MAX_IP_LENGTH = 64;
    private static final Set<String> VALID_END_REASONS = Set.of("stopped", "expired", "signed_out");

    /** One user eligible for View As selection. */
    public record ImpersonatableUser(
            long userId,
            String displayName,
            String email,
            List<String> roleLabels,
            String roleSummary,
            boolean portalOnly) {

        public ImpersonatableUser {
            roleLabels = List.copyOf(Objects.requireNonNull(roleLabels, "roleLabels"));
            displayName = displayName == null ? "" : displayName;
            email = email == null ? "" : email;
            roleSummary = roleSummary == null ? "" : roleSummary;
        }
    }

    /** One audit row from {@code dbo.impersonation_sessions}. */
    public record ImpersonationAuditRow(
            long id,
            long actorUserId,
            String actorName,
            String actorEmail,
            long targetUserId,
            String targetName,
            String targetEmail,
            String reason,
            Instant startedAt,
            Instant expiresAt,
            Instant endedAt,
            String endReason,
            String ipAddress) {

        public boolean isActive(Instant now) {
            return endedAt == null && (expiresAt == null || !now.isAfter(expiresAt));
        }

        public String statusLabel(Instant now) {
            if (endedAt == null) {
                return (expiresAt != null && now.isAfter(expiresAt)) ? "Expired" : "Active";
            }
            if ("expired".equalsIgnoreCase(endReason)) {
                return "Expired";
            }
            if ("signed_out".equalsIgnoreCase(endReason)) {
                return "Signed out";
            }
            return "Stopped";
        }
    }

    private final Clock clock;

    @Autowired
    public ImpersonationService(ObjectProvider<Clock> clockProvider) {
        this(clockProvider != null ? clockProvider.getIfAvailable(Clock::systemUTC) : Clock.systemUTC());
    }

    public ImpersonationService() {
        this(Clock.systemUTC());
    }

    public ImpersonationService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public Clock clock() {
        return clock;
    }

    /** Whether {@code realUserId} is an active user holding {@code district.impersonate_users}. */
    public boolean canImpersonate(DataSource ds, long realUserId) {
        Objects.requireNonNull(ds, "ds");
        if (realUserId <= 0) {
            return false;
        }
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.users AS u
                        JOIN dbo.user_role_assignments AS ura
                          ON ura.user_id = u.id
                         AND ura.active = 1
                         AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        JOIN dbo.role_permissions AS rp
                          ON rp.role_id = ura.role_id
                         AND rp.permission_key COLLATE DATABASE_DEFAULT = N'district.impersonate_users'
                        WHERE u.id = ?
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        """)
                .param(realUserId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    /**
     * Searches active users eligible to be impersonated by {@code realUserId}, excluding self,
     * {@code district_admin}, holders of {@code district.impersonate_users}, and holders of sealed
     * Tier-3B roles ({@code student_stability_liaison} or any {@code tier3.*} permission).
     */
    public List<ImpersonatableUser> searchImpersonatableUsers(
            DataSource ds, long realUserId, String query, int limit) {
        Objects.requireNonNull(ds, "ds");
        if (!canImpersonate(ds, realUserId)) {
            throw new ImpersonationDeniedException("Your account does not have permission to impersonate users.");
        }
        int clampedLimit = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 100));
        String cleanedQuery = query == null ? "" : query.trim();
        boolean hasFilter = !cleanedQuery.isEmpty();

        StringBuilder sql = new StringBuilder("""
                SELECT TOP (?)
                    u.id,
                    u.display_name,
                    u.email,
                    CASE WHEN EXISTS (
                        SELECT 1 FROM dbo.guardians AS g WHERE g.user_id = u.id
                    ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS is_guardian,
                    CASE WHEN EXISTS (
                        SELECT 1
                        FROM dbo.students AS st
                        WHERE st.status COLLATE DATABASE_DEFAULT = N'active'
                          AND st.custom_fields_json IS NOT NULL
                          AND ISJSON(st.custom_fields_json) = 1
                          AND TRY_CAST(JSON_VALUE(st.custom_fields_json, N'$.portalUserId') AS BIGINT) = u.id
                    ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS is_student_portal
                FROM dbo.users AS u
                WHERE u.status COLLATE DATABASE_DEFAULT = N'active'
                  AND u.id <> ?
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.user_role_assignments AS ura
                      JOIN dbo.roles AS r ON r.id = ura.role_id
                      WHERE ura.user_id = u.id
                        AND ura.active = 1
                        AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        AND (
                            r.role_key COLLATE DATABASE_DEFAULT IN (N'district_admin', N'student_stability_liaison')
                            OR EXISTS (
                                SELECT 1
                                FROM dbo.role_permissions AS rp
                                WHERE rp.role_id = r.id
                                  AND (
                                      rp.permission_key COLLATE DATABASE_DEFAULT = N'district.impersonate_users'
                                      OR rp.permission_key COLLATE DATABASE_DEFAULT LIKE N'tier3.%'
                                  )
                            )
                        )
                  )
                """);
        if (hasFilter) {
            sql.append("""
                      AND (
                          u.display_name LIKE ? ESCAPE '\\'
                          OR u.email LIKE ? ESCAPE '\\'
                      )
                    """);
        }
        sql.append("ORDER BY u.display_name ASC, u.id ASC");

        record CandidateRow(long id, String displayName, String email, boolean guardian, boolean studentPortal) {}

        JdbcClient db = JdbcClient.create(ds);
        JdbcClient.StatementSpec spec = db.sql(sql.toString())
                .param(clampedLimit)
                .param(realUserId);
        if (hasFilter) {
            String likePattern = "%" + escapeLike(cleanedQuery) + "%";
            spec = spec.param(likePattern).param(likePattern);
        }

        List<CandidateRow> candidates = spec.query((rs, n) -> new CandidateRow(
                        rs.getLong("id"),
                        rs.getString("display_name"),
                        rs.getString("email"),
                        rs.getBoolean("is_guardian"),
                        rs.getBoolean("is_student_portal")))
                .list();
        if (candidates.isEmpty()) {
            return List.of();
        }

        Map<Long, List<RoleInfo>> rolesByUser = loadActiveRolesForUsers(
                db, candidates.stream().map(CandidateRow::id).toList());

        List<ImpersonatableUser> results = new ArrayList<>(candidates.size());
        for (CandidateRow candidate : candidates) {
            List<RoleInfo> userRoles = rolesByUser.getOrDefault(candidate.id(), List.of());
            boolean portalOnly = isPortalOnlyAccount(userRoles, candidate.guardian(), candidate.studentPortal());
            List<String> labels = buildRoleLabels(userRoles, candidate.guardian(), candidate.studentPortal());
            String summary = labels.isEmpty() ? "No active roles" : String.join(", ", labels);
            results.add(new ImpersonatableUser(
                    candidate.id(),
                    candidate.displayName(),
                    candidate.email(),
                    labels,
                    summary,
                    portalOnly));
        }
        return List.copyOf(results);
    }

    /**
     * Validates guardrails, writes a {@code dbo.impersonation_sessions} audit row with a 60-minute hard TTL,
     * and returns the immutable {@link ImpersonationState} to store in the HTTP session.
     */
    public ImpersonationState startImpersonation(
            DataSource ds, AuthUser realUser, long targetUserId, String reason, String ipAddress) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(realUser, "realUser");

        if (!canImpersonate(ds, realUser.userId())) {
            throw new ImpersonationDeniedException("Your account does not have permission to impersonate users.");
        }

        String trimmedReason = reason == null ? "" : reason.trim();
        if (trimmedReason.length() < MIN_REASON_LENGTH || trimmedReason.length() > MAX_REASON_LENGTH) {
            throw new IllegalArgumentException(
                    "Please enter a reason between " + MIN_REASON_LENGTH + " and " + MAX_REASON_LENGTH + " characters.");
        }

        if (targetUserId <= 0 || targetUserId == realUser.userId()) {
            throw new ImpersonationDeniedException("You cannot impersonate your own account.");
        }

        JdbcClient db = JdbcClient.create(ds);
        DirectoryUser target = db.sql("""
                        SELECT id, email, display_name
                        FROM dbo.users
                        WHERE id = ?
                          AND status COLLATE DATABASE_DEFAULT = N'active'
                        """)
                .param(targetUserId)
                .query((rs, n) -> new DirectoryUser(rs.getLong("id"), rs.getString("email"), rs.getString("display_name")))
                .optional()
                .orElseThrow(() -> new ImpersonationDeniedException("Target user is inactive or does not exist."));

        if (isBlockedTarget(db, targetUserId)) {
            throw new ImpersonationDeniedException(
                    "Cannot impersonate a district administrator, another impersonator, or a user with sealed Tier-3B compartment access.");
        }

        String roleSummary = summarizeTargetRoles(db, targetUserId);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Instant expiresAt = now.plus(MAX_TTL);
        String sanitizedIp = sanitizeIp(ipAddress);

        long sessionRowId = insertImpersonationSession(
                ds, realUser.userId(), targetUserId, trimmedReason, now, expiresAt, sanitizedIp);

        AuthUser effectiveUser = new AuthUser(
                target.id(),
                realUser.districtSlug(),
                target.email(),
                target.displayName(),
                realUser.method(),
                realUser.secondFactor(),
                realUser.signedInAt());

        return new ImpersonationState(
                sessionRowId,
                realUser.districtSlug(),
                realUser.userId(),
                realUser.displayName(),
                realUser.email(),
                effectiveUser,
                roleSummary,
                now,
                expiresAt,
                trimmedReason);
    }

    /** Closes an open impersonation session row once (no-op if already closed). */
    public void endImpersonation(DataSource ds, long sessionRowId, String endReason) {
        endImpersonation(ds, sessionRowId, endReason, null);
    }

    /** Closes an open impersonation session row once, attributing the audit change to {@code actorUserId} when known. */
    public void endImpersonation(DataSource ds, long sessionRowId, String endReason, Long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (sessionRowId <= 0) {
            return;
        }
        String normalizedReason = normalizeEndReason(endReason);
        String sql = """
                UPDATE dbo.impersonation_sessions
                SET ended_at = SYSUTCDATETIME(), end_reason = ?
                WHERE id = ? AND ended_at IS NULL
                """;
        if (actorUserId != null && actorUserId > 0) {
            try {
                new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, normalizedReason);
                        ps.setLong(2, sessionRowId);
                        ps.executeUpdate();
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to close impersonation session " + sessionRowId, e);
            }
        } else {
            JdbcClient.create(ds)
                    .sql(sql)
                    .params(normalizedReason, sessionRowId)
                    .update();
        }
    }

    /** Whether {@code targetUserId} is a family/student portal account rather than a staff account. */
    public boolean isPortalTarget(DataSource ds, long targetUserId) {
        Objects.requireNonNull(ds, "ds");
        if (targetUserId <= 0) {
            return false;
        }
        JdbcClient db = JdbcClient.create(ds);
        List<RoleInfo> roles = loadActiveRolesForUsers(db, List.of(targetUserId))
                .getOrDefault(targetUserId, List.of());
        PortalFlags flags = loadPortalFlags(db, targetUserId);
        return isPortalOnlyAccount(roles, flags.guardian(), flags.studentPortal());
    }

    /** Lists the most recent impersonation audit rows ordered newest first. */
    public List<ImpersonationAuditRow> listRecentSessions(DataSource ds, int limit) {
        Objects.requireNonNull(ds, "ds");
        int clampedLimit = Math.max(1, Math.min(limit <= 0 ? 30 : limit, 200));
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (?)
                            s.id,
                            s.actor_user_id,
                            a.display_name AS actor_name,
                            a.email AS actor_email,
                            s.target_user_id,
                            t.display_name AS target_name,
                            t.email AS target_email,
                            s.reason,
                            s.started_at,
                            s.expires_at,
                            s.ended_at,
                            s.end_reason,
                            s.ip_address
                        FROM dbo.impersonation_sessions AS s
                        JOIN dbo.users AS a ON a.id = s.actor_user_id
                        JOIN dbo.users AS t ON t.id = s.target_user_id
                        ORDER BY s.started_at DESC, s.id DESC
                        """)
                .param(clampedLimit)
                .query((rs, n) -> new ImpersonationAuditRow(
                        rs.getLong("id"),
                        rs.getLong("actor_user_id"),
                        rs.getString("actor_name"),
                        rs.getString("actor_email"),
                        rs.getLong("target_user_id"),
                        rs.getString("target_name"),
                        rs.getString("target_email"),
                        rs.getString("reason"),
                        readUtcInstant(rs, "started_at"),
                        readUtcInstant(rs, "expires_at"),
                        readUtcInstant(rs, "ended_at"),
                        rs.getString("end_reason"),
                        rs.getString("ip_address")))
                .list();
    }

    // ---- internal helpers ------------------------------------------------------------------------------

    private record RoleInfo(String roleKey, String name) {}

    private record PortalFlags(boolean guardian, boolean studentPortal) {}

    private boolean isBlockedTarget(JdbcClient db, long targetUserId) {
        Integer blocked = db.sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (
                              r.role_key COLLATE DATABASE_DEFAULT IN (N'district_admin', N'student_stability_liaison')
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.role_permissions AS rp
                                  WHERE rp.role_id = r.id
                                    AND (
                                        rp.permission_key COLLATE DATABASE_DEFAULT = N'district.impersonate_users'
                                        OR rp.permission_key COLLATE DATABASE_DEFAULT LIKE N'tier3.%'
                                    )
                              )
                          )
                        """)
                .param(targetUserId)
                .query(Integer.class)
                .single();
        return blocked != null && blocked > 0;
    }

    private long insertImpersonationSession(
            DataSource ds,
            long actorUserId,
            long targetUserId,
            String reason,
            Instant startedAt,
            Instant expiresAt,
            String ipAddress) {
        String sql = """
                INSERT INTO dbo.impersonation_sessions
                    (actor_user_id, target_user_id, reason, started_at, expires_at, ip_address)
                VALUES (?, ?, ?, ?, ?, ?)
                """;
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, actorUserId);
                    ps.setLong(2, targetUserId);
                    ps.setNString(3, reason);
                    ps.setObject(4, LocalDateTime.ofInstant(startedAt, ZoneOffset.UTC));
                    ps.setObject(5, LocalDateTime.ofInstant(expiresAt, ZoneOffset.UTC));
                    if (ipAddress == null) {
                        ps.setNull(6, Types.NVARCHAR);
                    } else {
                        ps.setNString(6, ipAddress);
                    }
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new SQLException("No generated key returned for dbo.impersonation_sessions");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record impersonation session", e);
        }
    }

    private String summarizeTargetRoles(JdbcClient db, long targetUserId) {
        List<RoleInfo> roles = loadActiveRolesForUsers(db, List.of(targetUserId))
                .getOrDefault(targetUserId, List.of());
        PortalFlags flags = loadPortalFlags(db, targetUserId);
        List<String> labels = buildRoleLabels(roles, flags.guardian(), flags.studentPortal());
        return labels.isEmpty() ? "No active roles" : String.join(", ", labels);
    }

    private Map<Long, List<RoleInfo>> loadActiveRolesForUsers(JdbcClient db, List<Long> userIds) {
        if (userIds.isEmpty()) {
            return Map.of();
        }
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < userIds.size(); i++) {
            if (i > 0) {
                placeholders.append(", ");
            }
            placeholders.append('?');
        }
        JdbcClient.StatementSpec spec = db.sql("""
                SELECT DISTINCT ura.user_id, r.role_key, r.name
                FROM dbo.user_role_assignments AS ura
                JOIN dbo.roles AS r ON r.id = ura.role_id
                WHERE ura.user_id IN (""" + placeholders + """
                )
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                ORDER BY ura.user_id ASC, r.name ASC
                """);
        for (Long id : userIds) {
            spec = spec.param(id);
        }
        record UserRoleRow(long userId, String roleKey, String name) {}
        List<UserRoleRow> rows = spec.query((rs, n) -> new UserRoleRow(
                        rs.getLong("user_id"),
                        rs.getString("role_key"),
                        rs.getString("name")))
                .list();
        Map<Long, List<RoleInfo>> map = new LinkedHashMap<>();
        for (UserRoleRow row : rows) {
            map.computeIfAbsent(row.userId(), k -> new ArrayList<>())
                    .add(new RoleInfo(row.roleKey(), row.name()));
        }
        return map;
    }

    private PortalFlags loadPortalFlags(JdbcClient db, long userId) {
        return db.sql("""
                        SELECT
                            CASE WHEN EXISTS (
                                SELECT 1 FROM dbo.guardians AS g WHERE g.user_id = ?
                            ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS is_guardian,
                            CASE WHEN EXISTS (
                                SELECT 1
                                FROM dbo.students AS st
                                WHERE st.status COLLATE DATABASE_DEFAULT = N'active'
                                  AND st.custom_fields_json IS NOT NULL
                                  AND ISJSON(st.custom_fields_json) = 1
                                  AND TRY_CAST(JSON_VALUE(st.custom_fields_json, N'$.portalUserId') AS BIGINT) = ?
                            ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS is_student_portal
                        """)
                .params(userId, userId)
                .query((rs, n) -> new PortalFlags(rs.getBoolean("is_guardian"), rs.getBoolean("is_student_portal")))
                .single();
    }

    private static boolean isPortalOnlyAccount(List<RoleInfo> roles, boolean guardian, boolean studentPortal) {
        boolean hasNonPortalStaffRole = false;
        boolean hasPortalRoleKey = false;
        for (RoleInfo role : roles) {
            String key = role.roleKey() == null ? "" : role.roleKey().trim().toLowerCase(Locale.ROOT);
            if ("guardian".equals(key) || "student".equals(key) || "parent".equals(key)) {
                hasPortalRoleKey = true;
            } else if (!key.isEmpty()) {
                hasNonPortalStaffRole = true;
            }
        }
        return !hasNonPortalStaffRole && (guardian || studentPortal || hasPortalRoleKey);
    }

    private static List<String> buildRoleLabels(List<RoleInfo> roles, boolean guardian, boolean studentPortal) {
        List<String> labels = new ArrayList<>();
        for (RoleInfo role : roles) {
            if (role.name() != null && !role.name().isBlank()) {
                labels.add(role.name().trim());
            }
        }
        if (labels.isEmpty()) {
            if (guardian) {
                labels.add("Family Portal (Guardian)");
            }
            if (studentPortal) {
                labels.add("Student Portal");
            }
        }
        return labels;
    }

    private static String normalizeEndReason(String endReason) {
        if (endReason == null || endReason.isBlank()) {
            return "stopped";
        }
        String normalized = endReason.trim().toLowerCase(Locale.ROOT);
        if (!VALID_END_REASONS.contains(normalized)) {
            throw new IllegalArgumentException("Invalid end_reason: " + endReason);
        }
        return normalized;
    }

    private static String sanitizeIp(String ipAddress) {
        if (ipAddress == null || ipAddress.isBlank()) {
            return null;
        }
        String trimmed = ipAddress.trim();
        return trimmed.length() > MAX_IP_LENGTH ? trimmed.substring(0, MAX_IP_LENGTH) : trimmed;
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
                .replace("[", "\\[");
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }
}
