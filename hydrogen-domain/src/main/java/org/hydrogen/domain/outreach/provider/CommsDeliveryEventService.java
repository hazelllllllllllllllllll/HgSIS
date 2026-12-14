package org.hydrogen.domain.outreach.provider;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.ChannelStatusCount;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsDeliveryEventCommand;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsDeliveryEventView;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsHealthSummary;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Append-only communications delivery event recorder and health aggregator backed by
 * {@code dbo.comms_delivery_events} (protected by {@code THROW 51025} immutability trigger).
 *
 * <p>Strict zero-PII invariant: raw email addresses and phone numbers are NEVER stored; every row
 * persists only the 64-character lowercase SHA-256 hex digest of the normalized destination, and
 * {@code error_summary} is scrubbed of email/phone patterns before persistence.
 */
public class CommsDeliveryEventService {

    private static final int MAX_SUMMARY_LENGTH = 400;
    private static final int MAX_ERROR_CODE_LENGTH = 64;
    private static final int MAX_EXT_ID_LENGTH = 128;
    private static final int HASH_PREFIX_LENGTH = 12;

    private static final Set<String> VALID_CHANNELS = Set.of(
            CommsProviderModels.CHANNEL_EMAIL_OTP,
            CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
            CommsProviderModels.CHANNEL_EMAIL_REPORT,
            CommsProviderModels.CHANNEL_SMS,
            CommsProviderModels.CHANNEL_VOICE,
            CommsProviderModels.CHANNEL_TEST);

    private static final Set<String> VALID_PROVIDERS = Set.of(
            CommsProviderModels.EVENT_PROVIDER_SMTP,
            CommsProviderModels.EVENT_PROVIDER_TWILIO,
            CommsProviderModels.EVENT_PROVIDER_ENV_SMTP,
            CommsProviderModels.EVENT_PROVIDER_ENV_TWILIO,
            CommsProviderModels.EVENT_PROVIDER_NONE);

    private static final Set<String> VALID_STATUSES = Set.of(
            CommsProviderModels.STATUS_SENT,
            CommsProviderModels.STATUS_DELIVERED,
            CommsProviderModels.STATUS_FAILED,
            CommsProviderModels.STATUS_BOUNCED,
            CommsProviderModels.STATUS_SUPPRESSED_OPT_OUT,
            CommsProviderModels.STATUS_SUPPRESSED_QUIET_HOURS,
            CommsProviderModels.STATUS_INBOUND_STOP,
            CommsProviderModels.STATUS_INBOUND_START,
            CommsProviderModels.STATUS_INBOUND_HELP);

    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}");
    private static final Pattern PHONE_PATTERN =
            Pattern.compile("(?:\\+?1[\\s\\-.]?)?(?:\\(?\\d{3}\\)?[\\s\\-.]?\\d{3}[\\s\\-.]?\\d{4}|\\+[2-9]\\d{7,14})");
    private static final Pattern CTRL_CHARS = Pattern.compile("[\\r\\n\\t]+");

    private final CommsAccessService accessService;

    public CommsDeliveryEventService(CommsAccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    /** Computes the 64-character lowercase SHA-256 hex digest of a normalized destination. */
    public static String sha256Hex(String rawDestination) {
        String normalized = (rawDestination == null || rawDestination.isBlank())
                ? "unknown"
                : rawDestination.trim().toLowerCase(Locale.ROOT);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(normalized.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Strips email addresses, phone numbers, and control characters from an error summary. */
    public static String sanitizeSummary(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = CTRL_CHARS.matcher(raw).replaceAll(" ").trim();
        cleaned = EMAIL_PATTERN.matcher(cleaned).replaceAll("[redacted-email]");
        cleaned = PHONE_PATTERN.matcher(cleaned).replaceAll("[redacted-phone]");
        if (cleaned.length() > MAX_SUMMARY_LENGTH) {
            cleaned = cleaned.substring(0, MAX_SUMMARY_LENGTH);
        }
        return cleaned.isEmpty() ? null : cleaned;
    }

    /** Appends one immutable event row into {@code dbo.comms_delivery_events}. */
    public long recordEvent(DataSource ds, CommsDeliveryEventCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");

        String channel = requireAllowed(cmd.channel(), VALID_CHANNELS, "channel");
        String provider = requireAllowed(cmd.providerType(), VALID_PROVIDERS, "providerType");
        String status = requireAllowed(cmd.status(), VALID_STATUSES, "status");
        String hash = sha256Hex(cmd.rawRecipient());
        String extId = trimToNull(cmd.externalMessageId(), MAX_EXT_ID_LENGTH);
        String errorCode = trimToNull(cmd.errorCode(), MAX_ERROR_CODE_LENGTH);
        String errorSummary = sanitizeSummary(cmd.errorSummary());

        return JdbcClient.create(ds)
                .sql("""
                        INSERT INTO dbo.comms_delivery_events
                            (channel, provider_type, status, external_message_id, recipient_hash_sha256,
                             http_status, error_code, error_summary)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(
                        channel,
                        provider,
                        status,
                        nullable(extId, Types.NVARCHAR),
                        hash,
                        nullable(cmd.httpStatus(), Types.INTEGER),
                        nullable(errorCode, Types.NVARCHAR),
                        nullable(errorSummary, Types.NVARCHAR))
                .query(Long.class)
                .single();
    }

    /**
     * Loads 24-hour & 7-day aggregate delivery health counts plus up to 50 recent anonymized events
     * (12-char SHA-256 prefix only). Requires {@code comms.view} or {@code comms.manage}.
     */
    public CommsHealthSummary loadHealthSummary(
            DataSource ds, long actorUserId, String channelFilter, String statusFilter) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireViewAccess(ds, actorUserId);

        JdbcClient jdbc = JdbcClient.create(ds);

        List<ChannelStatusCount> breakdown7d = jdbc.sql("""
                        SELECT channel, status, COUNT(*) AS cnt
                        FROM dbo.comms_delivery_events
                        WHERE created_at >= DATEADD(DAY, -7, SYSUTCDATETIME())
                        GROUP BY channel, status
                        ORDER BY channel, status
                        """)
                .query((rs, n) -> new ChannelStatusCount(
                        rs.getString("channel"),
                        rs.getString("status"),
                        rs.getLong("cnt")))
                .list();

        List<ChannelStatusCount> breakdown24h = jdbc.sql("""
                        SELECT channel, status, COUNT(*) AS cnt
                        FROM dbo.comms_delivery_events
                        WHERE created_at >= DATEADD(HOUR, -24, SYSUTCDATETIME())
                        GROUP BY channel, status
                        """)
                .query((rs, n) -> new ChannelStatusCount(
                        rs.getString("channel"),
                        rs.getString("status"),
                        rs.getLong("cnt")))
                .list();

        long[] kpis7d = summarize(breakdown7d);
        long[] kpis24h = summarize(breakdown24h);

        List<CommsDeliveryEventView> recent = queryRecentEvents(jdbc, channelFilter, statusFilter);

        return new CommsHealthSummary(
                kpis7d[0], kpis7d[1], kpis7d[2], kpis7d[3],
                kpis24h[0], kpis24h[1], kpis24h[2], kpis24h[3],
                breakdown7d,
                recent);
    }

    private static List<CommsDeliveryEventView> queryRecentEvents(
            JdbcClient jdbc, String channelFilter, String statusFilter) {
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (50)
                       id, channel, provider_type, status, external_message_id,
                       recipient_hash_sha256, http_status, error_code, error_summary, created_at
                FROM dbo.comms_delivery_events
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();

        if (channelFilter != null && !channelFilter.isBlank()) {
            String cf = channelFilter.trim().toLowerCase(Locale.ROOT);
            if ("email".equals(cf)) {
                sql.append(" AND channel IN (N'email_otp', N'email_outreach', N'email_report')");
            } else if (VALID_CHANNELS.contains(cf)) {
                sql.append(" AND channel = ?");
                params.add(cf);
            }
        }
        if (statusFilter != null && !statusFilter.isBlank()) {
            String sf = statusFilter.trim().toLowerCase(Locale.ROOT);
            if (VALID_STATUSES.contains(sf)) {
                sql.append(" AND status = ?");
                params.add(sf);
            }
        }
        sql.append(" ORDER BY created_at DESC, id DESC");

        var spec = jdbc.sql(sql.toString());
        if (!params.isEmpty()) {
            spec = spec.params(params);
        }
        return spec.query((rs, n) -> {
            String fullHash = rs.getString("recipient_hash_sha256");
            String prefix = (fullHash != null && fullHash.length() >= HASH_PREFIX_LENGTH)
                    ? fullHash.substring(0, HASH_PREFIX_LENGTH).toLowerCase(Locale.ROOT)
                    : "unknown";
            int rawHttp = rs.getInt("http_status");
            Integer httpStatus = rs.wasNull() ? null : rawHttp;
            Timestamp ts = rs.getTimestamp("created_at");
            return new CommsDeliveryEventView(
                    rs.getLong("id"),
                    rs.getString("channel"),
                    rs.getString("provider_type"),
                    rs.getString("status"),
                    rs.getString("external_message_id"),
                    prefix,
                    httpStatus,
                    rs.getString("error_code"),
                    rs.getString("error_summary"),
                    ts == null ? null : ts.toInstant());
        }).list();
    }

    private static long[] summarize(List<ChannelStatusCount> rows) {
        long emailsDelivered = 0;
        long smsVoiceDelivered = 0;
        long failedOrBounced = 0;
        long suppressed = 0;

        for (ChannelStatusCount row : rows) {
            String ch = row.channel();
            String st = row.status();
            long c = row.count();
            boolean deliveredLike = CommsProviderModels.STATUS_SENT.equals(st)
                    || CommsProviderModels.STATUS_DELIVERED.equals(st);
            if (deliveredLike) {
                if (CommsProviderModels.CHANNEL_EMAIL_OTP.equals(ch)
                        || CommsProviderModels.CHANNEL_EMAIL_OUTREACH.equals(ch)
                        || CommsProviderModels.CHANNEL_EMAIL_REPORT.equals(ch)) {
                    emailsDelivered += c;
                } else if (CommsProviderModels.CHANNEL_SMS.equals(ch)
                        || CommsProviderModels.CHANNEL_VOICE.equals(ch)) {
                    smsVoiceDelivered += c;
                }
            } else if (CommsProviderModels.STATUS_FAILED.equals(st)
                    || CommsProviderModels.STATUS_BOUNCED.equals(st)) {
                failedOrBounced += c;
            } else if (CommsProviderModels.STATUS_SUPPRESSED_OPT_OUT.equals(st)
                    || CommsProviderModels.STATUS_SUPPRESSED_QUIET_HOURS.equals(st)
                    || CommsProviderModels.STATUS_INBOUND_STOP.equals(st)) {
                suppressed += c;
            }
        }
        return new long[] {emailsDelivered, smsVoiceDelivered, failedOrBounced, suppressed};
    }

    private static String requireAllowed(String value, Set<String> allowed, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        String norm = value.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(norm)) {
            throw new IllegalArgumentException("Invalid " + field + ": " + value);
        }
        return norm;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private static Object nullable(Object value, int sqlType) {
        return value == null ? new SqlParameterValue(sqlType, null) : value;
    }
}
