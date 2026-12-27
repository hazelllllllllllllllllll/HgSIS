package org.hydrogen.domain.comms;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.comms.CommsModels.FamilyFeedPostView;
import org.hydrogen.domain.comms.CommsModels.GuardianDeliveryPrefs;
import org.hydrogen.domain.comms.CommsModels.MagicLinkRespondView;
import org.hydrogen.domain.comms.CommsModels.PostItemView;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Handles Family Portal feed loading, guardian Smart Digest preferences, atomic capacity-checked
 * volunteer/supply sign-ups, RSVPs, poll votes, and zero-login magic-link responses
 * ({@code /comms/respond/{token}}).
 */
public class CommsResponseService {

    private final CommsPostService postService;

    public CommsResponseService(CommsPostService postService) {
        this.postService = Objects.requireNonNull(postService, "postService");
    }

    public Optional<Long> findGuardianIdByUserId(DataSource ds, long userId) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.guardians WHERE user_id = ?")
                .param(userId)
                .query(Long.class)
                .optional();
    }

    public GuardianDeliveryPrefs loadGuardianPrefs(DataSource ds, long guardianId) {
        return JdbcClient.create(ds).sql("""
                        SELECT guardian_id, post_delivery_mode, digest_hour_local, prefer_email, prefer_sms
                        FROM dbo.comms_guardian_prefs
                        WHERE guardian_id = ?
                        """)
                .param(guardianId)
                .query((rs, n) -> new GuardianDeliveryPrefs(
                        rs.getLong("guardian_id"),
                        rs.getString("post_delivery_mode"),
                        rs.getInt("digest_hour_local"),
                        rs.getBoolean("prefer_email"),
                        rs.getBoolean("prefer_sms")))
                .optional()
                .orElseGet(() -> GuardianDeliveryPrefs.defaults(guardianId));
    }

    public GuardianDeliveryPrefs saveGuardianPrefs(
            DataSource ds,
            long guardianId,
            String rawDeliveryMode,
            int digestHourLocal,
            boolean preferEmail,
            boolean preferSms) {
        String mode = "instant".equalsIgnoreCase(rawDeliveryMode) ? "instant" : "smart_digest";
        int hour = Math.max(6, Math.min(21, digestHourLocal));
        JdbcClient jdbc = JdbcClient.create(ds);
        int updated = jdbc.sql("""
                        UPDATE dbo.comms_guardian_prefs
                           SET post_delivery_mode = ?,
                               digest_hour_local = ?,
                               prefer_email = ?,
                               prefer_sms = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE guardian_id = ?
                        """)
                .params(mode, hour, preferEmail, preferSms, guardianId)
                .update();
        if (updated == 0) {
            jdbc.sql("""
                            INSERT INTO dbo.comms_guardian_prefs
                                (guardian_id, post_delivery_mode, digest_hour_local, prefer_email, prefer_sms, updated_at)
                            VALUES (?, ?, ?, ?, ?, SYSUTCDATETIME())
                            """)
                    .params(guardianId, mode, hour, preferEmail, preferSms)
                    .update();
        }
        return new GuardianDeliveryPrefs(guardianId, mode, hour, preferEmail, preferSms);
    }

    public List<FamilyFeedPostView> listFamilyFeed(DataSource ds, long guardianId) {
        Objects.requireNonNull(ds, "ds");
        record Row(
                long postId, long recipientId, Long schoolId, String schoolName, String authorName,
                String postKind, String title, String bodyText, String audienceKind,
                String groupName, String courseTitle, String sectionNumber,
                boolean pinned, Long formTemplateId, String formTitle,
                Instant eventStartsAt, String eventLocation, Instant responseDueAt,
                Instant publishedAt, Instant readAt, String studentFirstName) {}

        List<Row> rows = JdbcClient.create(ds).sql("""
                        SELECT TOP (80)
                               p.id AS post_id, r.id AS recipient_id, p.school_id, sc.name AS school_name,
                               COALESCE(u.display_name COLLATE DATABASE_DEFAULT, u.email COLLATE DATABASE_DEFAULT, N'School Staff') AS author_name,
                               p.post_kind, p.title, p.body_text, p.audience_kind,
                               g.name AS group_name, c.title AS course_title, sec.section_number,
                               p.pinned, p.form_template_id,
                               COALESCE(JSON_VALUE(ft.labels_json, N'$.en.title') COLLATE DATABASE_DEFAULT, ft.template_key COLLATE DATABASE_DEFAULT) AS form_title,
                               p.event_starts_at, p.event_location, p.response_due_at,
                               p.published_at, r.read_at, st.first_name AS student_first_name
                        FROM dbo.comms_post_recipients r
                        JOIN dbo.comms_posts p ON p.id = r.post_id
                        LEFT JOIN dbo.schools sc ON sc.id = p.school_id
                        LEFT JOIN dbo.users u ON u.id = p.author_user_id
                        LEFT JOIN dbo.comms_groups g ON g.id = p.group_id
                        LEFT JOIN dbo.sections sec ON sec.id = p.section_id
                        LEFT JOIN dbo.courses c ON c.id = sec.course_id
                        LEFT JOIN dbo.digital_form_templates ft ON ft.id = p.form_template_id
                        LEFT JOIN dbo.students st ON st.id = r.student_id
                        WHERE r.guardian_id = ?
                          AND p.status = N'published'
                          AND (
                              r.student_id IS NULL
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.student_guardians sg
                                  JOIN dbo.students st2 ON st2.id = sg.student_id AND st2.status = N'active'
                                  WHERE sg.student_id = r.student_id
                                    AND sg.guardian_id = r.guardian_id
                                    AND sg.ended_at IS NULL
                                    AND COALESCE(sg.educational_rights, 1) <> 0
                                    AND (sg.flags_json IS NULL OR (
                                        LOWER(sg.flags_json) NOT LIKE N'%no_contact%'
                                        AND LOWER(sg.flags_json) NOT LIKE N'%custody_restricted%'
                                        AND LOWER(sg.flags_json) NOT LIKE N'%restraining_order%'
                                    ))
                                    AND (
                                        st2.birth_date IS NULL
                                        OR DATEADD(YEAR, 18, st2.birth_date) > CAST(SYSUTCDATETIME() AS DATE)
                                        OR EXISTS (
                                            SELECT 1 FROM dbo.student_ferpa_waivers fw
                                            WHERE fw.student_id = st2.id
                                              AND fw.guardian_id = r.guardian_id
                                              AND fw.revoked_at IS NULL
                                              AND fw.effective_on <= CAST(SYSUTCDATETIME() AS DATE)
                                              AND (fw.expires_on IS NULL OR fw.expires_on >= CAST(SYSUTCDATETIME() AS DATE))
                                        )
                                    )
                              )
                          )
                        ORDER BY p.pinned DESC,
                                 CASE WHEN p.post_kind = N'urgent' THEN 0 ELSE 1 END,
                                 p.published_at DESC, p.id DESC
                        """)
                .param(guardianId)
                .query((rs, n) -> new Row(
                        rs.getLong("post_id"),
                        rs.getLong("recipient_id"),
                        getNullableLong(rs, "school_id"),
                        rs.getString("school_name"),
                        rs.getString("author_name"),
                        rs.getString("post_kind"),
                        rs.getString("title"),
                        rs.getString("body_text"),
                        rs.getString("audience_kind"),
                        rs.getString("group_name"),
                        rs.getString("course_title"),
                        rs.getString("section_number"),
                        rs.getBoolean("pinned"),
                        getNullableLong(rs, "form_template_id"),
                        rs.getString("form_title"),
                        toInstant(rs.getTimestamp("event_starts_at")),
                        rs.getString("event_location"),
                        toInstant(rs.getTimestamp("response_due_at")),
                        toInstant(rs.getTimestamp("published_at")),
                        toInstant(rs.getTimestamp("read_at")),
                        rs.getString("student_first_name")))
                .list();

        List<FamilyFeedPostView> out = new ArrayList<>(rows.size());
        for (Row row : rows) {
            out.add(buildFeedView(ds, row.postId(), row.recipientId(), row.schoolId(), row.schoolName(),
                    row.authorName(), row.postKind(), row.title(), row.bodyText(),
                    formatAudienceLabel(row.audienceKind(), row.schoolName(), row.groupName(), row.courseTitle(), row.sectionNumber()),
                    row.pinned(), row.formTemplateId(), row.formTitle(), row.eventStartsAt(), row.eventLocation(),
                    row.responseDueAt(), row.publishedAt(), row.readAt(), row.studentFirstName()));
        }
        return out;
    }

    public Optional<MagicLinkRespondView> resolveMagicToken(DataSource ds, String rawToken) {
        Objects.requireNonNull(ds, "ds");
        if (rawToken == null || rawToken.isBlank() || rawToken.length() > 128) {
            return Optional.empty();
        }
        String hash = CommsPostService.sha256Hex(rawToken.trim());
        record TokenRow(
                long recipientId, long postId, long guardianId, Long studentId,
                Long schoolId, String schoolName, String guardianFirstName, String studentFirstName,
                String authorName, String postKind, String title, String bodyText,
                String audienceKind, String groupName, String courseTitle, String sectionNumber,
                boolean pinned, Long formTemplateId, String formTitle,
                Instant eventStartsAt, String eventLocation, Instant responseDueAt,
                Instant publishedAt, Instant readAt, Instant expiresAt) {}

        Optional<TokenRow> opt = JdbcClient.create(ds).sql("""
                        SELECT r.id AS recipient_id, r.post_id, r.guardian_id, r.student_id,
                               p.school_id, sc.name AS school_name,
                               g.first_name AS guardian_first_name, st.first_name AS student_first_name,
                               COALESCE(u.display_name COLLATE DATABASE_DEFAULT, u.email COLLATE DATABASE_DEFAULT, N'School Staff') AS author_name,
                               p.post_kind, p.title, p.body_text, p.audience_kind,
                               cg.name AS group_name, c.title AS course_title, sec.section_number,
                               p.pinned, p.form_template_id,
                               COALESCE(JSON_VALUE(ft.labels_json, N'$.en.title') COLLATE DATABASE_DEFAULT, ft.template_key COLLATE DATABASE_DEFAULT) AS form_title,
                               p.event_starts_at, p.event_location, p.response_due_at,
                               p.published_at, r.read_at, r.magic_token_expires_at
                        FROM dbo.comms_post_recipients r
                        JOIN dbo.comms_posts p ON p.id = r.post_id
                        JOIN dbo.guardians g ON g.id = r.guardian_id
                        LEFT JOIN dbo.students st ON st.id = r.student_id
                        LEFT JOIN dbo.schools sc ON sc.id = p.school_id
                        LEFT JOIN dbo.users u ON u.id = p.author_user_id
                        LEFT JOIN dbo.comms_groups cg ON cg.id = p.group_id
                        LEFT JOIN dbo.sections sec ON sec.id = p.section_id
                        LEFT JOIN dbo.courses c ON c.id = sec.course_id
                        LEFT JOIN dbo.digital_form_templates ft ON ft.id = p.form_template_id
                        WHERE r.magic_token_hash = ?
                          AND p.status = N'published'
                        """)
                .param(hash)
                .query((rs, n) -> new TokenRow(
                        rs.getLong("recipient_id"),
                        rs.getLong("post_id"),
                        rs.getLong("guardian_id"),
                        getNullableLong(rs, "student_id"),
                        getNullableLong(rs, "school_id"),
                        rs.getString("school_name"),
                        rs.getString("guardian_first_name"),
                        rs.getString("student_first_name"),
                        rs.getString("author_name"),
                        rs.getString("post_kind"),
                        rs.getString("title"),
                        rs.getString("body_text"),
                        rs.getString("audience_kind"),
                        rs.getString("group_name"),
                        rs.getString("course_title"),
                        rs.getString("section_number"),
                        rs.getBoolean("pinned"),
                        getNullableLong(rs, "form_template_id"),
                        rs.getString("form_title"),
                        toInstant(rs.getTimestamp("event_starts_at")),
                        rs.getString("event_location"),
                        toInstant(rs.getTimestamp("response_due_at")),
                        toInstant(rs.getTimestamp("published_at")),
                        toInstant(rs.getTimestamp("read_at")),
                        toInstant(rs.getTimestamp("magic_token_expires_at"))))
                .optional();

        if (opt.isEmpty()) {
            return Optional.empty();
        }
        TokenRow row = opt.get();
        if (row.studentId() != null && !isGuardianCurrentlyAuthorizedForStudent(ds, row.guardianId(), row.studentId())) {
            return Optional.empty();
        }
        boolean expired = row.expiresAt() != null && row.expiresAt().isBefore(Instant.now());
        if (!expired && row.readAt() == null) {
            markRead(ds, row.recipientId());
        }
        FamilyFeedPostView postView = buildFeedView(ds, row.postId(), row.recipientId(), row.schoolId(), row.schoolName(),
                row.authorName(), row.postKind(), row.title(), row.bodyText(),
                formatAudienceLabel(row.audienceKind(), row.schoolName(), row.groupName(), row.courseTitle(), row.sectionNumber()),
                row.pinned(), row.formTemplateId(), row.formTitle(), row.eventStartsAt(), row.eventLocation(),
                row.responseDueAt(), row.publishedAt(), row.readAt() != null ? row.readAt() : Instant.now(),
                row.studentFirstName());
        return Optional.of(new MagicLinkRespondView(
                row.recipientId(),
                row.postId(),
                row.schoolId(),
                row.schoolName(),
                row.guardianFirstName(),
                row.studentFirstName(),
                postView,
                expired));
    }

    public void markRead(DataSource ds, long recipientId) {
        JdbcClient.create(ds)
                .sql("UPDATE dbo.comms_post_recipients SET read_at = COALESCE(read_at, SYSUTCDATETIME()) WHERE id = ?")
                .param(recipientId)
                .update();
    }

    public void submitRsvp(
            DataSource ds, long recipientId, String rawStatus, String note, String via) {
        String status = rawStatus == null ? "" : rawStatus.trim().toLowerCase(Locale.ROOT);
        if (!CommsModels.VALID_RSVP_STATUSES.contains(status)) {
            throw new IllegalArgumentException("Choose Attending, Maybe, or Cannot Attend.");
        }
        RecipientRow rec = requireRecipient(ds, recipientId);
        if (!"rsvp".equalsIgnoreCase(rec.postKind())) {
            throw new IllegalArgumentException("This post does not accept RSVPs.");
        }
        String cleanNote = cleanOptional(note, 400);
        String safeVia = normalizeVia(via);
        markRead(ds, recipientId);

        JdbcClient jdbc = JdbcClient.create(ds);
        int updated = jdbc.sql("""
                        UPDATE dbo.comms_post_responses
                           SET rsvp_status = ?,
                               note = ?,
                               responded_via = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE recipient_id = ? AND response_kind = N'rsvp'
                        """)
                .params(status, cleanNote, safeVia, recipientId)
                .update();
        if (updated == 0) {
            jdbc.sql("""
                            INSERT INTO dbo.comms_post_responses (
                                post_id, recipient_id, guardian_id, student_id, response_kind,
                                rsvp_status, quantity_claimed, note, responded_via, created_at, updated_at
                            )
                            VALUES (?, ?, ?, ?, N'rsvp', ?, 1, ?, ?, SYSUTCDATETIME(), SYSUTCDATETIME())
                            """)
                    .params(rec.postId(), rec.recipientId(), rec.guardianId(), rec.studentId(), status, cleanNote, safeVia)
                    .update();
        }
    }

    public void submitPollVote(DataSource ds, long recipientId, long itemId, String via) {
        RecipientRow rec = requireRecipient(ds, recipientId);
        Integer valid = JdbcClient.create(ds).sql("""
                        SELECT TOP (1) 1
                        FROM dbo.comms_post_items
                        WHERE id = ? AND post_id = ? AND item_kind = N'poll_option'
                        """)
                .params(itemId, rec.postId())
                .query(Integer.class)
                .optional()
                .orElse(null);
        if (valid == null) {
            throw new IllegalArgumentException("Invalid poll choice.");
        }
        String safeVia = normalizeVia(via);
        markRead(ds, recipientId);
        JdbcClient jdbc = JdbcClient.create(ds);
        int updated = jdbc.sql("""
                        UPDATE dbo.comms_post_responses
                           SET item_id = ?,
                               responded_via = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE recipient_id = ? AND response_kind = N'poll_vote'
                        """)
                .params(itemId, safeVia, recipientId)
                .update();
        if (updated == 0) {
            jdbc.sql("""
                            INSERT INTO dbo.comms_post_responses (
                                post_id, recipient_id, guardian_id, student_id, item_id, response_kind,
                                quantity_claimed, responded_via, created_at, updated_at
                            )
                            VALUES (?, ?, ?, ?, ?, N'poll_vote', 1, ?, SYSUTCDATETIME(), SYSUTCDATETIME())
                            """)
                    .params(rec.postId(), rec.recipientId(), rec.guardianId(), rec.studentId(), itemId, safeVia)
                    .update();
        }
    }

    /**
     * Atomically claims a volunteer shift or supply item slot with {@code UPDLOCK, HOLDLOCK}
     * capacity enforcement so concurrent family clicks can never overbook a slot.
     */
    public void claimSignupItem(
            DataSource ds, long recipientId, long itemId, int requestedQty, String note, String via) {
        if (requestedQty <= 0 || requestedQty > 20) {
            throw new IllegalArgumentException("Choose a quantity between 1 and 20.");
        }
        int qty = requestedQty;
        RecipientRow rec = requireRecipient(ds, recipientId);
        String cleanNote = cleanOptional(note, 400);
        String safeVia = normalizeVia(via);
        markRead(ds, recipientId);

        try (Connection conn = ds.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int needed;
                try (PreparedStatement lockPs = conn.prepareStatement("""
                        SELECT quantity_needed
                        FROM dbo.comms_post_items WITH (UPDLOCK, HOLDLOCK)
                        WHERE id = ? AND post_id = ? AND item_kind IN (N'volunteer_slot', N'supply_item')
                        """)) {
                    lockPs.setLong(1, itemId);
                    lockPs.setLong(2, rec.postId());
                    try (ResultSet rs = lockPs.executeQuery()) {
                        if (!rs.next()) {
                            throw new IllegalArgumentException("Sign-up slot not found.");
                        }
                        needed = rs.getInt(1);
                    }
                }

                // Check existing claim by this recipient for this slot
                Long existingId = null;
                int existingQty = 0;
                try (PreparedStatement exPs = conn.prepareStatement("""
                        SELECT id, quantity_claimed
                        FROM dbo.comms_post_responses
                        WHERE recipient_id = ? AND item_id = ? AND response_kind = N'signup_claim'
                        """)) {
                    exPs.setLong(1, recipientId);
                    exPs.setLong(2, itemId);
                    try (ResultSet rs = exPs.executeQuery()) {
                        if (rs.next()) {
                            existingId = rs.getLong(1);
                            existingQty = rs.getInt(2);
                        }
                    }
                }

                int totalClaimed = 0;
                try (PreparedStatement sumPs = conn.prepareStatement("""
                        SELECT COALESCE(SUM(quantity_claimed), 0)
                        FROM dbo.comms_post_responses
                        WHERE item_id = ? AND response_kind = N'signup_claim'
                        """)) {
                    sumPs.setLong(1, itemId);
                    try (ResultSet rs = sumPs.executeQuery()) {
                        if (rs.next()) {
                            totalClaimed = rs.getInt(1);
                        }
                    }
                }

                int otherClaimed = totalClaimed - existingQty;
                if (otherClaimed + qty > needed) {
                    throw new IllegalStateException("This sign-up slot is already full.");
                }

                if (existingId != null) {
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.comms_post_responses
                               SET quantity_claimed = ?,
                                   note = ?,
                                   responded_via = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE id = ?
                            """)) {
                        upd.setInt(1, qty);
                        if (cleanNote == null) {
                            upd.setNull(2, Types.NVARCHAR);
                        } else {
                            upd.setString(2, cleanNote);
                        }
                        upd.setString(3, safeVia);
                        upd.setLong(4, existingId);
                        upd.executeUpdate();
                    }
                } else {
                    try (PreparedStatement ins = conn.prepareStatement("""
                            INSERT INTO dbo.comms_post_responses (
                                post_id, recipient_id, guardian_id, student_id, item_id,
                                response_kind, quantity_claimed, note, responded_via, created_at, updated_at
                            )
                            VALUES (?, ?, ?, ?, ?, N'signup_claim', ?, ?, ?, SYSUTCDATETIME(), SYSUTCDATETIME())
                            """)) {
                        ins.setLong(1, rec.postId());
                        ins.setLong(2, rec.recipientId());
                        ins.setLong(3, rec.guardianId());
                        if (rec.studentId() == null) {
                            ins.setNull(4, Types.BIGINT);
                        } else {
                            ins.setLong(4, rec.studentId());
                        }
                        ins.setLong(5, itemId);
                        ins.setInt(6, qty);
                        if (cleanNote == null) {
                            ins.setNull(7, Types.NVARCHAR);
                        } else {
                            ins.setString(7, cleanNote);
                        }
                        ins.setString(8, safeVia);
                        ins.executeUpdate();
                    }
                }
                conn.commit();
            } catch (RuntimeException | SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to save sign-up claim", ex);
        }
    }

    public void releaseSignupClaim(DataSource ds, long recipientId, long itemId) {
        JdbcClient.create(ds).sql("""
                        DELETE FROM dbo.comms_post_responses
                        WHERE recipient_id = ? AND item_id = ? AND response_kind = N'signup_claim'
                        """)
                .params(recipientId, itemId)
                .update();
    }

    public void acknowledgePost(DataSource ds, long recipientId, String via) {
        RecipientRow rec = requireRecipient(ds, recipientId);
        markRead(ds, recipientId);
        Integer exists = JdbcClient.create(ds).sql("""
                        SELECT TOP (1) 1
                        FROM dbo.comms_post_responses
                        WHERE recipient_id = ? AND response_kind = N'ack'
                        """)
                .param(recipientId)
                .query(Integer.class)
                .optional()
                .orElse(null);
        if (exists == null) {
            JdbcClient.create(ds).sql("""
                            INSERT INTO dbo.comms_post_responses (
                                post_id, recipient_id, guardian_id, student_id, response_kind,
                                quantity_claimed, responded_via, created_at, updated_at
                            )
                            VALUES (?, ?, ?, ?, N'ack', 1, ?, SYSUTCDATETIME(), SYSUTCDATETIME())
                            """)
                    .params(rec.postId(), rec.recipientId(), rec.guardianId(), rec.studentId(), normalizeVia(via))
                    .update();
        }
    }

    public boolean recipientBelongsToGuardian(DataSource ds, long recipientId, long guardianId) {
        record Pair(Long studentId) {}
        Optional<Pair> found = JdbcClient.create(ds).sql("""
                        SELECT r.student_id
                        FROM dbo.comms_post_recipients r
                        JOIN dbo.comms_posts p ON p.id = r.post_id
                        WHERE r.id = ? AND r.guardian_id = ? AND p.status = N'published'
                        """)
                .params(recipientId, guardianId)
                .query((rs, n) -> new Pair(getNullableLong(rs, "student_id")))
                .optional();
        if (found.isEmpty()) {
            return false;
        }
        Long studentId = found.get().studentId();
        return studentId == null || isGuardianCurrentlyAuthorizedForStudent(ds, guardianId, studentId);
    }

    // ---- Internal helpers ------------------------------------------------------------------------------

    private record RecipientRow(long recipientId, long postId, long guardianId, Long studentId, String postKind) {}

    private RecipientRow requireRecipient(DataSource ds, long recipientId) {
        RecipientRow row = JdbcClient.create(ds).sql("""
                        SELECT r.id, r.post_id, r.guardian_id, r.student_id, p.post_kind
                        FROM dbo.comms_post_recipients r
                        JOIN dbo.comms_posts p ON p.id = r.post_id
                        WHERE r.id = ? AND p.status = N'published'
                        """)
                .param(recipientId)
                .query((rs, n) -> new RecipientRow(
                        rs.getLong("id"),
                        rs.getLong("post_id"),
                        rs.getLong("guardian_id"),
                        getNullableLong(rs, "student_id"),
                        rs.getString("post_kind")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Recipient link not found or post is no longer open."));
        if (row.studentId() != null && !isGuardianCurrentlyAuthorizedForStudent(ds, row.guardianId(), row.studentId())) {
            throw new IllegalArgumentException("This link is no longer active for this guardian.");
        }
        return row;
    }

    private static boolean isGuardianCurrentlyAuthorizedForStudent(
            DataSource ds, long guardianId, long studentId) {
        record LinkCheck(String flagsJson, Boolean educationalRights) {}
        Optional<LinkCheck> opt = JdbcClient.create(ds).sql("""
                        SELECT TOP (1) sg.flags_json, sg.educational_rights
                        FROM dbo.student_guardians sg
                        JOIN dbo.students st ON st.id = sg.student_id AND st.status = N'active'
                        WHERE sg.guardian_id = ?
                          AND sg.student_id = ?
                          AND sg.ended_at IS NULL
                          AND (
                              st.birth_date IS NULL
                              OR DATEADD(YEAR, 18, st.birth_date) > CAST(SYSUTCDATETIME() AS DATE)
                              OR EXISTS (
                                  SELECT 1 FROM dbo.student_ferpa_waivers fw
                                  WHERE fw.student_id = st.id
                                    AND fw.guardian_id = sg.guardian_id
                                    AND fw.revoked_at IS NULL
                                    AND fw.effective_on <= CAST(SYSUTCDATETIME() AS DATE)
                                    AND (fw.expires_on IS NULL OR fw.expires_on >= CAST(SYSUTCDATETIME() AS DATE))
                              )
                          )
                        """)
                .params(guardianId, studentId)
                .query((rs, n) -> new LinkCheck(
                        rs.getString("flags_json"),
                        rs.getObject("educational_rights", Boolean.class)))
                .optional();
        if (opt.isEmpty()) {
            return false;
        }
        LinkCheck link = opt.get();
        if (Boolean.FALSE.equals(link.educationalRights())) {
            return false;
        }
        if (link.flagsJson() != null && !link.flagsJson().isBlank()) {
            String lower = link.flagsJson().trim().toLowerCase(Locale.ROOT);
            if (!lower.startsWith("[") || !lower.endsWith("]")) {
                return false;
            }
            if (lower.contains("no_contact")
                    || lower.contains("custody_restricted")
                    || lower.contains("restraining_order")) {
                return false;
            }
        }
        return true;
    }

    private FamilyFeedPostView buildFeedView(
            DataSource ds,
            long postId,
            long recipientId,
            Long schoolId,
            String schoolName,
            String authorName,
            String postKind,
            String title,
            String bodyText,
            String audienceLabel,
            boolean pinned,
            Long formTemplateId,
            String formTitle,
            Instant eventStartsAt,
            String eventLocation,
            Instant responseDueAt,
            Instant publishedAt,
            Instant readAt,
            String studentFirstName) {
        List<PostItemView> items = postService.loadItemsForPost(ds, postId);

        String[] myRsvp = {null};
        Long[] myPoll = {null};
        Set<Long> myClaims = new LinkedHashSet<>();
        boolean[] hasAck = {false};

        JdbcClient.create(ds).sql("""
                        SELECT response_kind, rsvp_status, item_id
                        FROM dbo.comms_post_responses
                        WHERE recipient_id = ?
                        """)
                .param(recipientId)
                .query((rs, n) -> {
                    String kind = rs.getString("response_kind");
                    if ("rsvp".equals(kind)) {
                        myRsvp[0] = rs.getString("rsvp_status");
                    } else if ("poll_vote".equals(kind)) {
                        myPoll[0] = getNullableLong(rs, "item_id");
                    } else if ("signup_claim".equals(kind)) {
                        Long id = getNullableLong(rs, "item_id");
                        if (id != null) {
                            myClaims.add(id);
                        }
                    } else if ("ack".equals(kind)) {
                        hasAck[0] = true;
                    }
                    return null;
                })
                .list();

        boolean actionNeeded = switch (postKind == null ? "" : postKind) {
            case "rsvp" -> myRsvp[0] == null;
            case "poll" -> myPoll[0] == null;
            case "signup" -> myClaims.isEmpty() && items.stream().anyMatch(it -> !it.isFull());
            case "form_notice" -> !hasAck[0];
            case "urgent" -> !hasAck[0] && readAt == null;
            default -> false;
        };

        return new FamilyFeedPostView(
                postId,
                recipientId,
                schoolId,
                schoolName,
                authorName,
                postKind,
                title,
                bodyText,
                audienceLabel,
                pinned,
                "urgent".equals(postKind),
                formTemplateId,
                formTitle,
                eventStartsAt,
                eventLocation,
                responseDueAt,
                publishedAt,
                readAt,
                actionNeeded,
                myRsvp[0],
                myPoll[0],
                Set.copyOf(myClaims),
                items,
                studentFirstName);
    }

    private static String formatAudienceLabel(
            String audienceKind, String schoolName, String groupName, String courseTitle, String secNum) {
        return switch (audienceKind == null ? "school" : audienceKind) {
            case "district" -> "District-wide";
            case "group" -> groupName != null ? groupName : "Group";
            case "section" -> (courseTitle != null ? courseTitle : "Class") + (secNum != null ? " (" + secNum + ")" : "");
            default -> schoolName != null ? schoolName : "School";
        };
    }

    private static String normalizeVia(String via) {
        if (via == null) {
            return "portal";
        }
        return switch (via.trim().toLowerCase(Locale.ROOT)) {
            case "magic_link" -> "magic_link";
            case "sms" -> "sms";
            default -> "portal";
        };
    }

    private static String cleanOptional(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String t = raw.trim();
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static Long getNullableLong(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
