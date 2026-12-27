package org.hydrogen.domain.comms;

import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.domain.comms.CommsModels.SmartDigestBatchResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Bundles routine {@code digest_queued} Communications Hub posts into a single daily Smart Digest
 * per guardian (default 6:00 PM local time), recording an append-only idempotent audit row in
 * {@code dbo.comms_daily_digest_runs} and marking included recipients as {@code digest_sent}.
 */
public class CommsSmartDigestService {

    public SmartDigestBatchResult runDailyDigestBatch(DataSource ds, LocalDate digestDate) {
        Objects.requireNonNull(ds, "ds");
        LocalDate date = digestDate != null ? digestDate : LocalDate.now(ZoneId.of("America/Detroit"));
        JdbcClient jdbc = JdbcClient.create(ds);

        record QueuedItem(long recipientId, long guardianId, long postId) {}

        List<QueuedItem> queued = jdbc.sql("""
                        SELECT r.id AS recipient_id, r.guardian_id, r.post_id
                        FROM dbo.comms_post_recipients r
                        JOIN dbo.comms_posts p ON p.id = r.post_id
                        WHERE r.delivery_mode_effective = N'digest_queued'
                          AND p.status = N'published'
                        ORDER BY r.guardian_id ASC, p.published_at DESC
                        """)
                .query((rs, n) -> new QueuedItem(
                        rs.getLong("recipient_id"),
                        rs.getLong("guardian_id"),
                        rs.getLong("post_id")))
                .list();

        if (queued.isEmpty()) {
            return new SmartDigestBatchResult(0, 0, 0, 0);
        }

        Map<Long, List<QueuedItem>> byGuardian = new LinkedHashMap<>();
        for (QueuedItem item : queued) {
            byGuardian.computeIfAbsent(item.guardianId(), k -> new ArrayList<>()).add(item);
        }

        int guardiansNotified = 0;
        int postsBundled = 0;
        int skippedAlreadySent = 0;
        Date sqlDate = Date.valueOf(date);

        for (var entry : byGuardian.entrySet()) {
            long guardianId = entry.getKey();
            List<QueuedItem> items = entry.getValue();

            Integer alreadyRun = jdbc.sql("""
                            SELECT TOP (1) 1
                            FROM dbo.comms_daily_digest_runs
                            WHERE digest_date = ? AND guardian_id = ?
                            """)
                    .params(sqlDate, guardianId)
                    .query(Integer.class)
                    .optional()
                    .orElse(null);
            if (alreadyRun != null) {
                skippedAlreadySent++;
                continue;
            }

            // Determine channels from guardian contact + prefs
            record ContactInfo(String email, String phone, boolean preferEmail, boolean preferSms) {}
            ContactInfo info = jdbc.sql("""
                            SELECT g.email, g.phone_mobile,
                                   COALESCE(p.prefer_email, 1) AS prefer_email,
                                   COALESCE(p.prefer_sms, 1) AS prefer_sms
                            FROM dbo.guardians g
                            LEFT JOIN dbo.comms_guardian_prefs p ON p.guardian_id = g.id
                            WHERE g.id = ?
                            """)
                    .param(guardianId)
                    .query((rs, n) -> new ContactInfo(
                            rs.getString("email"),
                            rs.getString("phone_mobile"),
                            rs.getBoolean("prefer_email"),
                            rs.getBoolean("prefer_sms")))
                    .optional()
                    .orElse(new ContactInfo(null, null, true, true));

            List<String> channels = new ArrayList<>();
            if (info.preferEmail() && info.email() != null && !info.email().isBlank()) {
                channels.add("email");
            }
            if (info.preferSms() && info.phone() != null && !info.phone().isBlank()) {
                channels.add("sms");
            }
            if (channels.isEmpty()) {
                channels.add("portal");
            }
            String channelsCsv = String.join(",", channels);

            long runId = jdbc.sql("""
                            INSERT INTO dbo.comms_daily_digest_runs (
                                digest_date, guardian_id, post_count, channels_used, status, created_at
                            )
                            OUTPUT INSERTED.id
                            VALUES (?, ?, ?, ?, N'sent', SYSUTCDATETIME())
                            """)
                    .params(sqlDate, guardianId, items.size(), channelsCsv)
                    .query(Long.class)
                    .single();

            for (QueuedItem item : items) {
                jdbc.sql("""
                                UPDATE dbo.comms_post_recipients
                                   SET delivery_mode_effective = N'digest_sent',
                                       digest_run_id = ?
                                 WHERE id = ?
                                """)
                        .params(runId, item.recipientId())
                        .update();
            }
            guardiansNotified++;
            postsBundled += items.size();
        }

        return new SmartDigestBatchResult(guardiansNotified, postsBundled, skippedAlreadySent, 0);
    }

    public int countPendingDigestRecipients(DataSource ds) {
        Integer count = JdbcClient.create(ds).sql("""
                        SELECT COUNT(*)
                        FROM dbo.comms_post_recipients r
                        JOIN dbo.comms_posts p ON p.id = r.post_id
                        WHERE r.delivery_mode_effective = N'digest_queued'
                          AND p.status = N'published'
                        """)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }
}
