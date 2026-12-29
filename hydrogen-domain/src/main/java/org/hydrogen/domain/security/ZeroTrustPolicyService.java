package org.hydrogen.domain.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.security.ZeroTrustModels.SaveZeroTrustPolicyCommand;
import org.hydrogen.domain.security.ZeroTrustModels.ZeroTrustPolicy;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Loads and updates district Zero-Trust policy ({@code dbo.zero_trust_policies}) and provides
 * privacy-safe device/IP fingerprinting helpers.
 */
public class ZeroTrustPolicyService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final Pattern SAFE_HOST =
            Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$");

    public ZeroTrustPolicy loadPolicy(DataSource ds) {
        if (ds == null) {
            return ZeroTrustPolicy.DEFAULT;
        }
        try {
            return JdbcClient.create(ds).sql("""
                            SELECT step_up_enabled, step_up_window_minutes,
                                   require_step_up_exports, require_step_up_roles,
                                   require_step_up_impersonation, require_step_up_sealed,
                                   auto_freeze_critical_anomaly, student_sweep_threshold,
                                   operating_start_hour, operating_end_hour,
                                   egress_allowlist_json, updated_at
                            FROM dbo.zero_trust_policies
                            WHERE id = 1
                            """)
                    .query((rs, n) -> new ZeroTrustPolicy(
                            rs.getBoolean("step_up_enabled"),
                            rs.getInt("step_up_window_minutes"),
                            rs.getBoolean("require_step_up_exports"),
                            rs.getBoolean("require_step_up_roles"),
                            rs.getBoolean("require_step_up_impersonation"),
                            rs.getBoolean("require_step_up_sealed"),
                            rs.getBoolean("auto_freeze_critical_anomaly"),
                            rs.getInt("student_sweep_threshold"),
                            rs.getInt("operating_start_hour"),
                            rs.getInt("operating_end_hour"),
                            parseAllowlist(rs.getString("egress_allowlist_json")),
                            toInstant(rs.getTimestamp("updated_at"))))
                    .optional()
                    .orElse(ZeroTrustPolicy.DEFAULT);
        } catch (RuntimeException ex) {
            if (isMissingObject(ex)) {
                return ZeroTrustPolicy.DEFAULT;
            }
            throw ex;
        }
    }

    public ZeroTrustPolicy savePolicy(DataSource ds, long actorUserId, SaveZeroTrustPolicyCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        requireZeroTrustManage(ds, actorUserId);

        int windowMinutes = Math.max(2, Math.min(60, cmd.stepUpWindowMinutes()));
        int sweepThreshold = Math.max(10, Math.min(500, cmd.studentSweepThreshold()));
        int startHour = Math.max(0, Math.min(23, cmd.operatingStartHour()));
        int endHour = Math.max(0, Math.min(23, cmd.operatingEndHour()));
        List<String> sanitizedHosts = sanitizeEgressAllowlist(cmd.egressAllowlist());
        String egressJson = JSON.writeValueAsString(sanitizedHosts);

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                int updated;
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.zero_trust_policies
                           SET step_up_enabled = ?,
                               step_up_window_minutes = ?,
                               require_step_up_exports = ?,
                               require_step_up_roles = ?,
                               require_step_up_impersonation = ?,
                               require_step_up_sealed = ?,
                               auto_freeze_critical_anomaly = ?,
                               student_sweep_threshold = ?,
                               operating_start_hour = ?,
                               operating_end_hour = ?,
                               egress_allowlist_json = ?,
                               updated_by_user_id = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = 1
                        """)) {
                    ps.setBoolean(1, cmd.stepUpEnabled());
                    ps.setInt(2, windowMinutes);
                    ps.setBoolean(3, cmd.requireStepUpExports());
                    ps.setBoolean(4, cmd.requireStepUpRoles());
                    ps.setBoolean(5, cmd.requireStepUpImpersonation());
                    ps.setBoolean(6, cmd.requireStepUpSealed());
                    ps.setBoolean(7, cmd.autoFreezeCriticalAnomaly());
                    ps.setInt(8, sweepThreshold);
                    ps.setInt(9, startHour);
                    ps.setInt(10, endHour);
                    ps.setString(11, egressJson);
                    ps.setLong(12, actorUserId);
                    updated = ps.executeUpdate();
                }
                if (updated == 0) {
                    try (PreparedStatement ins = conn.prepareStatement("""
                            INSERT INTO dbo.zero_trust_policies (
                                id, step_up_enabled, step_up_window_minutes,
                                require_step_up_exports, require_step_up_roles,
                                require_step_up_impersonation, require_step_up_sealed,
                                auto_freeze_critical_anomaly, student_sweep_threshold,
                                operating_start_hour, operating_end_hour,
                                egress_allowlist_json, updated_by_user_id, updated_at
                            )
                            VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME())
                            """)) {
                        ins.setBoolean(1, cmd.stepUpEnabled());
                        ins.setInt(2, windowMinutes);
                        ins.setBoolean(3, cmd.requireStepUpExports());
                        ins.setBoolean(4, cmd.requireStepUpRoles());
                        ins.setBoolean(5, cmd.requireStepUpImpersonation());
                        ins.setBoolean(6, cmd.requireStepUpSealed());
                        ins.setBoolean(7, cmd.autoFreezeCriticalAnomaly());
                        ins.setInt(8, sweepThreshold);
                        ins.setInt(9, startHour);
                        ins.setInt(10, endHour);
                        ins.setString(11, egressJson);
                        ins.setLong(12, actorUserId);
                        ins.executeUpdate();
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to save Zero-Trust policy", ex);
        }

        return loadPolicy(ds);
    }

    public boolean canViewZeroTrust(DataSource ds, long actorUserId) {
        return hasAnyPermission(ds, actorUserId, Set.of(
                ZeroTrustModels.PERM_ZERO_TRUST_VIEW,
                ZeroTrustModels.PERM_ZERO_TRUST_MANAGE,
                "district.settings"));
    }

    public boolean canManageZeroTrust(DataSource ds, long actorUserId) {
        return hasAnyPermission(ds, actorUserId, Set.of(
                ZeroTrustModels.PERM_ZERO_TRUST_MANAGE,
                "district.settings"));
    }

    public void requireZeroTrustView(DataSource ds, long actorUserId) {
        if (!canViewZeroTrust(ds, actorUserId)) {
            throw new SecurityException("Not authorized to view Zero-Trust security.");
        }
    }

    public void requireZeroTrustManage(DataSource ds, long actorUserId) {
        if (!canManageZeroTrust(ds, actorUserId)) {
            throw new SecurityException("Not authorized to manage Zero-Trust security.");
        }
    }

    public static List<String> sanitizeEgressAllowlist(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> clean = new LinkedHashSet<>();
        for (String entry : raw) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            for (String token : entry.split("[,\\r\\n\\s]+")) {
                String host = token.trim().toLowerCase(Locale.ROOT);
                if (host.isEmpty()) {
                    continue;
                }
                if (host.startsWith("https://")) {
                    host = host.substring("https://".length());
                } else if (host.startsWith("http://")) {
                    host = host.substring("http://".length());
                }
                int slash = host.indexOf('/');
                if (slash >= 0) {
                    host = host.substring(0, slash);
                }
                if (!SAFE_HOST.matcher(host).matches() || host.length() > 180) {
                    throw new IllegalArgumentException("Invalid egress domain name: " + token.trim());
                }
                clean.add(host);
                if (clean.size() >= 64) {
                    break;
                }
            }
        }
        return List.copyOf(clean);
    }

    /**
     * Parses a human-friendly browser + device label from the User-Agent without storing raw UA strings
     * or banned competitor/OS brand strings.
     */
    public static String parseDeviceLabel(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return "Web browser";
        }
        String ua = userAgent.toLowerCase(Locale.ROOT);
        String browser = ua.contains("edg/") ? "Edge"
                : ua.contains("firefox/") ? "Firefox"
                : ua.contains("crios/") || (ua.contains("chrome/") && !ua.contains("edg/")) ? "Chrome"
                : ua.contains("safari/") && !ua.contains("chrome/") ? "Safari"
                : "Browser";
        String platform = ua.contains("iphone") ? "iPhone"
                : ua.contains("ipad") ? "iPad"
                : ua.contains("android") ? "Android"
                : ua.contains("cros") ? "Chromebook"
                : ua.contains("mac os x") || ua.contains("macintosh") ? "Mac"
                : ua.contains("linux") ? "Linux"
                : "Desktop PC";
        return browser + " on " + platform;
    }

    /** Masks an IP address to its network prefix (/24 IPv4 or /48 IPv6) for privacy-safe drift detection. */
    public static String maskIpPrefix(String rawIp) {
        if (rawIp == null || rawIp.isBlank()) {
            return "unknown";
        }
        String ip = rawIp.trim();
        if (ip.contains(".")) {
            String[] octets = ip.split("\\.");
            if (octets.length == 4) {
                return octets[0] + "." + octets[1] + "." + octets[2] + ".0/24";
            }
        }
        if (ip.contains(":")) {
            String[] parts = ip.split(":");
            List<String> head = new ArrayList<>(3);
            for (int i = 0; i < Math.min(3, parts.length); i++) {
                head.add(parts[i].isEmpty() ? "0" : parts[i]);
            }
            return String.join(":", head) + "::/48";
        }
        return ip.length() > 48 ? ip.substring(0, 48) : ip;
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static boolean hasAnyPermission(DataSource ds, long userId, Set<String> keys) {
        if (userId <= 0 || keys.isEmpty()) {
            return false;
        }
        String placeholders = String.join(",", keys.stream().map(k -> "?").toList());
        List<Object> params = new ArrayList<>();
        params.add(userId);
        params.addAll(keys);
        Integer found = JdbcClient.create(ds)
                .sql("SELECT TOP (1) 1 FROM dbo.user_role_assignments ura "
                        + "JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id "
                        + "WHERE ura.user_id = ? AND ura.active = 1 "
                        + "AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME()) "
                        + "AND rp.permission_key COLLATE DATABASE_DEFAULT IN (" + placeholders + ")")
                .params(params)
                .query(Integer.class)
                .optional()
                .orElse(null);
        return found != null;
    }

    private static List<String> parseAllowlist(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JSON.readValue(json, STRING_LIST);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (RuntimeException ignored) {
            return List.of();
        }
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
