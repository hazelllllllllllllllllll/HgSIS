package org.hydrogen.domain.comms;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.comms.CommsModels.CommsPostDetail;
import org.hydrogen.domain.comms.CommsModels.CommsPostSummary;
import org.hydrogen.domain.comms.CommsModels.ComposerOption;
import org.hydrogen.domain.comms.CommsModels.IssuedMagicToken;
import org.hydrogen.domain.comms.CommsModels.NudgeResult;
import org.hydrogen.domain.comms.CommsModels.PostItemDraft;
import org.hydrogen.domain.comms.CommsModels.PostItemView;
import org.hydrogen.domain.comms.CommsModels.PostRecipientStatusRow;
import org.hydrogen.domain.comms.CommsModels.PostResponseRow;
import org.hydrogen.domain.comms.CommsModels.PublishPostCommand;
import org.hydrogen.domain.comms.CommsModels.PublishPostResult;
import org.hydrogen.domain.outreach.OutreachAccessDeniedException;
import org.hydrogen.domain.outreach.OutreachAccessService;
import org.hydrogen.domain.outreach.OutreachAccessService.SchoolScope;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.hydrogen.domain.signage.TvSignageModels.EmergencyOverrideView;
import org.hydrogen.domain.signage.TvSignageService;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Core service for publishing, querying, pinning, archiving, and nudging Unified Communications Hub
 * posts ({@code dbo.comms_posts}, {@code dbo.comms_post_items}, {@code dbo.comms_post_recipients}).
 *
 * <p>Enforces fail-closed custody / {@code no_contact} guardian exclusion, SMS opt-out awareness,
 * guardian Smart Digest vs. Instant preferences, optional 1-click Hallway TV Signage emergency takeover,
 * and SHA-256 hashed zero-login magic-link tokens.
 */
public class CommsPostService {

    private static final SecureRandom RNG = new SecureRandom();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAGIC_TOKEN_DAYS = 30;
    private static final int NUDGE_COOLDOWN_HOURS = 12;

    private final OutreachAccessService accessService;
    private final CommsGroupService groupService;
    private final TvSignageService tvSignageService;

    public CommsPostService(
            OutreachAccessService accessService,
            CommsGroupService groupService,
            TvSignageService tvSignageService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.groupService = Objects.requireNonNull(groupService, "groupService");
        this.tvSignageService = tvSignageService;
    }

    public List<CommsPostSummary> listFeed(
            DataSource ds, long actorUserId, Long schoolIdFilter, Long groupIdFilter, String kindFilter) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = resolveCommsPostScope(ds, actorUserId);

        List<CommsPostSummary> rows = JdbcClient.create(ds).sql("""
                        SELECT p.id, p.school_id, sc.name AS school_name, p.author_user_id,
                               COALESCE(u.display_name COLLATE DATABASE_DEFAULT, u.email COLLATE DATABASE_DEFAULT, N'Staff') AS author_name,
                               p.post_kind, p.title, p.body_text, p.audience_kind, p.audience_grade,
                               p.section_id, p.group_id, g.name AS group_name,
                               c.title AS course_title, sec.section_number,
                               p.delivery_mode, p.pinned, p.trigger_tv_takeover, p.tv_alert_id,
                               p.form_template_id,
                               COALESCE(JSON_VALUE(ft.labels_json, N'$.en.title') COLLATE DATABASE_DEFAULT, ft.template_key COLLATE DATABASE_DEFAULT) AS form_title,
                               p.event_starts_at, p.event_location, p.response_due_at,
                               p.status, p.published_at,
                               (SELECT COUNT(*) FROM dbo.comms_post_recipients r WHERE r.post_id = p.id) AS recipient_count,
                               (SELECT COUNT(*) FROM dbo.comms_post_recipients r WHERE r.post_id = p.id AND r.read_at IS NOT NULL) AS read_count,
                               (SELECT COUNT(DISTINCT resp.recipient_id) FROM dbo.comms_post_responses resp WHERE resp.post_id = p.id) AS response_count,
                               (SELECT COUNT(DISTINCT resp.recipient_id) FROM dbo.comms_post_responses resp WHERE resp.post_id = p.id AND resp.rsvp_status = N'attending') AS rsvp_attending,
                               (SELECT COUNT(DISTINCT resp.recipient_id) FROM dbo.comms_post_responses resp WHERE resp.post_id = p.id AND resp.rsvp_status = N'maybe') AS rsvp_maybe,
                               (SELECT COUNT(DISTINCT resp.recipient_id) FROM dbo.comms_post_responses resp WHERE resp.post_id = p.id AND resp.rsvp_status = N'not_attending') AS rsvp_declined
                        FROM dbo.comms_posts p
                        LEFT JOIN dbo.schools sc ON sc.id = p.school_id
                        LEFT JOIN dbo.users u ON u.id = p.author_user_id
                        LEFT JOIN dbo.comms_groups g ON g.id = p.group_id
                        LEFT JOIN dbo.sections sec ON sec.id = p.section_id
                        LEFT JOIN dbo.courses c ON c.id = sec.course_id
                        LEFT JOIN dbo.digital_form_templates ft ON ft.id = p.form_template_id
                        WHERE p.status = N'published'
                        ORDER BY p.pinned DESC,
                                 CASE WHEN p.post_kind = N'urgent' THEN 0 ELSE 1 END,
                                 p.published_at DESC, p.id DESC
                        """)
                .query((rs, n) -> mapSummary(rs))
                .list();

        String cleanKind = (kindFilter == null || kindFilter.isBlank())
                ? null
                : kindFilter.trim().toLowerCase(Locale.ROOT);

        return rows.stream()
                .filter(p -> scope.districtWide()
                        || p.schoolId() == null
                        || scope.allowsSchool(p.schoolId())
                        || p.authorUserId() == actorUserId)
                .filter(p -> schoolIdFilter == null || p.schoolId() == null || Objects.equals(p.schoolId(), schoolIdFilter))
                .filter(p -> groupIdFilter == null || Objects.equals(loadPostGroupId(ds, p.id()), groupIdFilter))
                .filter(p -> cleanKind == null || cleanKind.equals(p.postKind()))
                .toList();
    }

    public Optional<CommsPostDetail> getPostDetail(DataSource ds, long actorUserId, long postId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = resolveCommsPostScope(ds, actorUserId);

        Optional<CommsPostSummary> summaryOpt = JdbcClient.create(ds).sql("""
                        SELECT p.id, p.school_id, sc.name AS school_name, p.author_user_id,
                               COALESCE(u.display_name COLLATE DATABASE_DEFAULT, u.email COLLATE DATABASE_DEFAULT, N'Staff') AS author_name,
                               p.post_kind, p.title, p.body_text, p.audience_kind, p.audience_grade,
                               p.section_id, p.group_id, g.name AS group_name,
                               c.title AS course_title, sec.section_number,
                               p.delivery_mode, p.pinned, p.trigger_tv_takeover, p.tv_alert_id,
                               p.form_template_id,
                               COALESCE(JSON_VALUE(ft.labels_json, N'$.en.title') COLLATE DATABASE_DEFAULT, ft.template_key COLLATE DATABASE_DEFAULT) AS form_title,
                               p.event_starts_at, p.event_location, p.response_due_at,
                               p.status, p.published_at,
                               (SELECT COUNT(*) FROM dbo.comms_post_recipients r WHERE r.post_id = p.id) AS recipient_count,
                               (SELECT COUNT(*) FROM dbo.comms_post_recipients r WHERE r.post_id = p.id AND r.read_at IS NOT NULL) AS read_count,
                               (SELECT COUNT(DISTINCT resp.recipient_id) FROM dbo.comms_post_responses resp WHERE resp.post_id = p.id) AS response_count,
                               (SELECT COUNT(DISTINCT resp.recipient_id) FROM dbo.comms_post_responses resp WHERE resp.post_id = p.id AND resp.rsvp_status = N'attending') AS rsvp_attending,
                               (SELECT COUNT(DISTINCT resp.recipient_id) FROM dbo.comms_post_responses resp WHERE resp.post_id = p.id AND resp.rsvp_status = N'maybe') AS rsvp_maybe,
                               (SELECT COUNT(DISTINCT resp.recipient_id) FROM dbo.comms_post_responses resp WHERE resp.post_id = p.id AND resp.rsvp_status = N'not_attending') AS rsvp_declined
                        FROM dbo.comms_posts p
                        LEFT JOIN dbo.schools sc ON sc.id = p.school_id
                        LEFT JOIN dbo.users u ON u.id = p.author_user_id
                        LEFT JOIN dbo.comms_groups g ON g.id = p.group_id
                        LEFT JOIN dbo.sections sec ON sec.id = p.section_id
                        LEFT JOIN dbo.courses c ON c.id = sec.course_id
                        LEFT JOIN dbo.digital_form_templates ft ON ft.id = p.form_template_id
                        WHERE p.id = ?
                        """)
                .param(postId)
                .query((rs, n) -> mapSummary(rs))
                .optional();

        if (summaryOpt.isEmpty()) {
            return Optional.empty();
        }
        CommsPostSummary summary = summaryOpt.get();
        if (!scope.districtWide()
                && summary.schoolId() != null
                && !scope.allowsSchool(summary.schoolId())
                && summary.authorUserId() != actorUserId) {
            throw new OutreachAccessDeniedException("Not authorized to view this post.");
        }

        List<PostItemView> items = loadItemsForPost(ds, postId);

        List<PostResponseRow> responses = JdbcClient.create(ds).sql("""
                        SELECT resp.id, resp.guardian_id,
                               CONCAT(g.first_name, N' ', g.last_name) AS guardian_name,
                               resp.student_id,
                               CASE WHEN s.id IS NOT NULL THEN CONCAT(s.first_name, N' ', s.last_name) END AS student_name,
                               resp.item_id, it.label AS item_label,
                               resp.response_kind, resp.rsvp_status, resp.quantity_claimed,
                               resp.note, resp.responded_via, resp.updated_at
                        FROM dbo.comms_post_responses resp
                        JOIN dbo.guardians g ON g.id = resp.guardian_id
                        LEFT JOIN dbo.students s ON s.id = resp.student_id
                        LEFT JOIN dbo.comms_post_items it ON it.id = resp.item_id
                        WHERE resp.post_id = ?
                        ORDER BY resp.updated_at DESC, resp.id DESC
                        """)
                .param(postId)
                .query((rs, n) -> new PostResponseRow(
                        rs.getLong("id"),
                        rs.getLong("guardian_id"),
                        rs.getString("guardian_name"),
                        getNullableLong(rs, "student_id"),
                        rs.getString("student_name"),
                        getNullableLong(rs, "item_id"),
                        rs.getString("item_label"),
                        rs.getString("response_kind"),
                        rs.getString("rsvp_status"),
                        rs.getInt("quantity_claimed"),
                        rs.getString("note"),
                        rs.getString("responded_via"),
                        toInstant(rs.getTimestamp("updated_at"))))
                .list();

        List<PostRecipientStatusRow> recipients = JdbcClient.create(ds).sql("""
                        SELECT r.id AS recipient_id, r.guardian_id,
                               CONCAT(g.first_name, N' ', g.last_name) AS guardian_name,
                               r.student_id,
                               CASE WHEN s.id IS NOT NULL THEN CONCAT(s.first_name, N' ', s.last_name) END AS student_name,
                               r.delivery_mode_effective, r.read_at, r.nudged_at,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.comms_post_responses resp WHERE resp.recipient_id = r.id
                               ) THEN 1 ELSE 0 END AS responded
                        FROM dbo.comms_post_recipients r
                        JOIN dbo.guardians g ON g.id = r.guardian_id
                        LEFT JOIN dbo.students s ON s.id = r.student_id
                        WHERE r.post_id = ?
                        ORDER BY responded ASC, r.read_at ASC, guardian_name ASC
                        """)
                .param(postId)
                .query((rs, n) -> new PostRecipientStatusRow(
                        rs.getLong("recipient_id"),
                        rs.getLong("guardian_id"),
                        rs.getString("guardian_name"),
                        getNullableLong(rs, "student_id"),
                        rs.getString("student_name"),
                        rs.getString("delivery_mode_effective"),
                        toInstant(rs.getTimestamp("read_at")),
                        rs.getInt("responded") == 1,
                        toInstant(rs.getTimestamp("nudged_at"))))
                .list();

        return Optional.of(new CommsPostDetail(summary, items, responses, recipients));
    }

    public PublishPostResult publishPost(DataSource ds, long actorUserId, PublishPostCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SchoolScope scope = resolveCommsPostScope(ds, actorUserId);

        String postKind = normalizeEnum(cmd.postKind(), CommsModels.VALID_POST_KINDS, "announcement");
        String audienceKind = normalizeEnum(cmd.audienceKind(), CommsModels.VALID_AUDIENCE_KINDS, "school");
        String deliveryMode = normalizeEnum(cmd.deliveryMode(), CommsModels.VALID_DELIVERY_MODES, "smart_digest");
        if ("urgent".equals(postKind)) {
            deliveryMode = "urgent_override";
        }
        String title = cleanRequired(cmd.title(), "Title", 200);
        String bodyText = cleanRequired(cmd.bodyText(), "Message body", 12000);
        String grade = cleanOptional(cmd.audienceGrade(), 16);
        String location = cleanOptional(cmd.eventLocation(), 200);

        if ("district".equals(audienceKind) && !scope.districtWide()) {
            throw new OutreachAccessDeniedException("District-wide posts require district-level communications scope.");
        }
        Long effectiveSchoolId = resolveEffectiveSchoolId(ds, cmd, scope, audienceKind);
        if ("group".equals(audienceKind)) {
            if (cmd.groupId() == null || cmd.groupId() <= 0) {
                throw new IllegalArgumentException("Choose a group for group-targeted posts.");
            }
            if (!groupService.canPostToGroup(ds, actorUserId, cmd.groupId())) {
                throw new OutreachAccessDeniedException("Not authorized to post to this group.");
            }
        }
        boolean urgentOrTv = "urgent_override".equals(deliveryMode) || cmd.triggerTvTakeover();
        if (urgentOrTv && !hasPermission(ds, actorUserId, CommsModels.PERM_COMMS_URGENT_OVERRIDE)) {
            throw new OutreachAccessDeniedException("Urgent override and Hallway TV Takeover require comms.urgent_override.");
        }

        Set<String> channels = new LinkedHashSet<>();
        if (cmd.channels() != null) {
            for (String ch : cmd.channels()) {
                if (ch != null && Set.of("portal", "email", "sms", "voice").contains(ch.trim().toLowerCase(Locale.ROOT))) {
                    channels.add(ch.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        if (channels.isEmpty()) {
            channels.add("portal");
            channels.add("email");
        }
        String channelsJson = JSON.writeValueAsString(channels);

        // Resolve reachable guardian/student audience fail-closed (excluding custody / no_contact links)
        AudienceResolution audience = resolveAudience(ds, audienceKind, effectiveSchoolId, grade, cmd.sectionId(), cmd.groupId());

        boolean effectiveTvTakeover = cmd.triggerTvTakeover() && tvSignageService != null;

        Map<Long, String> guardianDeliveryPrefs = loadGuardianDeliveryModes(ds);
        Instant now = Instant.now();
        Instant tokenExpires = now.plus(MAGIC_TOKEN_DAYS, ChronoUnit.DAYS);
        List<IssuedMagicToken> issuedTokens = new ArrayList<>();
        final String finalDeliveryMode = deliveryMode;
        final Long finalSchoolId = effectiveSchoolId;
        final boolean finalPinned = cmd.pinned() && hasPermission(ds, actorUserId, CommsModels.PERM_COMMS_MANAGE)
                || "urgent".equals(postKind);

        long postId;
        try {
            postId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    long newPostId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.comms_posts (
                                school_id, author_user_id, post_kind, title, body_text,
                                audience_kind, audience_grade, section_id, group_id,
                                delivery_mode, channels_json, pinned, trigger_tv_takeover, tv_alert_id,
                                form_template_id, event_starts_at, event_location, response_due_at,
                                status, published_at, created_at, updated_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, N'published', ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        setNullableLong(ps, 1, finalSchoolId);
                        ps.setLong(2, actorUserId);
                        ps.setString(3, postKind);
                        ps.setString(4, title);
                        ps.setString(5, bodyText);
                        ps.setString(6, audienceKind);
                        setNullableString(ps, 7, grade);
                        setNullableLong(ps, 8, cmd.sectionId());
                        setNullableLong(ps, 9, cmd.groupId());
                        ps.setString(10, finalDeliveryMode);
                        ps.setString(11, channelsJson);
                        ps.setBoolean(12, finalPinned);
                        ps.setBoolean(13, effectiveTvTakeover);
                        setNullableLong(ps, 14, cmd.formTemplateId());
                        setNullableTimestamp(ps, 15, cmd.eventStartsAt());
                        setNullableString(ps, 16, location);
                        setNullableTimestamp(ps, 17, cmd.responseDueAt());
                        Timestamp nowTs = Timestamp.from(now);
                        ps.setTimestamp(18, nowTs);
                        ps.setTimestamp(19, nowTs);
                        ps.setTimestamp(20, nowTs);
                        newPostId = readInsertedId(ps);
                    }

                    // Insert interactive items (volunteer slots, supply items, poll choices)
                    if (cmd.items() != null && !cmd.items().isEmpty()) {
                        int sort = 10;
                        for (PostItemDraft item : cmd.items()) {
                            if (item == null || item.label() == null || item.label().isBlank()) {
                                continue;
                            }
                            String itemKind = normalizeEnum(item.itemKind(), CommsModels.VALID_ITEM_KINDS,
                                    "poll".equals(postKind) ? "poll_option" : "volunteer_slot");
                            int qty = "poll_option".equals(itemKind)
                                    ? 500
                                    : Math.max(1, Math.min(500, item.quantityNeeded()));
                            try (PreparedStatement ips = conn.prepareStatement("""
                                    INSERT INTO dbo.comms_post_items (post_id, item_kind, label, detail_text, quantity_needed, sort_order)
                                    VALUES (?, ?, ?, ?, ?, ?)
                                    """)) {
                                ips.setLong(1, newPostId);
                                ips.setString(2, itemKind);
                                ips.setString(3, cleanRequired(item.label(), "Item label", 160));
                                setNullableString(ips, 4, cleanOptional(item.detailText(), 300));
                                ips.setInt(5, qty);
                                ips.setInt(6, sort);
                                ips.executeUpdate();
                            }
                            sort += 10;
                        }
                    }

                    // Insert per-guardian recipients with SHA-256 hashed magic-link tokens
                    Timestamp expiresTs = Timestamp.from(tokenExpires);
                    Timestamp nowTs = Timestamp.from(now);
                    for (AudienceTarget target : audience.targets()) {
                        String rawToken = generateRawToken();
                        String tokenHash = sha256Hex(rawToken);
                        String effectiveMode = computeEffectiveDelivery(
                                finalDeliveryMode, guardianDeliveryPrefs.getOrDefault(target.guardianId(), "smart_digest"));

                        long recipientId;
                        try (PreparedStatement rps = conn.prepareStatement("""
                                INSERT INTO dbo.comms_post_recipients (
                                    post_id, student_id, guardian_id, delivery_mode_effective,
                                    magic_token_hash, magic_token_expires_at, created_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)) {
                            rps.setLong(1, newPostId);
                            setNullableLong(rps, 2, target.studentId());
                            rps.setLong(3, target.guardianId());
                            rps.setString(4, effectiveMode);
                            rps.setString(5, tokenHash);
                            rps.setTimestamp(6, expiresTs);
                            rps.setTimestamp(7, nowTs);
                            recipientId = readInsertedId(rps);
                        }
                        issuedTokens.add(new IssuedMagicToken(recipientId, target.guardianId(), target.studentId(), rawToken));
                    }

                    conn.commit();
                    return newPostId;
                } catch (RuntimeException | SQLException ex) {
                    conn.rollback();
                    throw ex;
                } finally {
                    conn.setAutoCommit(prevAuto);
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to publish communications post", ex);
        }

        // Optional 1-click Hallway TV Signage emergency takeover (triggered after post commit)
        Long tvAlertId = null;
        if (effectiveTvTakeover) {
            EmergencyOverrideView override = tvSignageService.activateEmergency(
                    ds,
                    actorUserId,
                    effectiveSchoolId,
                    "urgent".equals(postKind) ? "emergency" : "warning",
                    title.length() > 160 ? title.substring(0, 160) : title,
                    bodyText.length() > 1000 ? bodyText.substring(0, 1000) : bodyText);
            tvAlertId = override.id();
            JdbcClient.create(ds)
                    .sql("UPDATE dbo.comms_posts SET tv_alert_id = ? WHERE id = ?")
                    .params(tvAlertId, postId)
                    .update();
        }

        return new PublishPostResult(
                postId,
                audience.targets().size(),
                audience.excludedRestricted(),
                audience.smsOptOutSkipped(),
                tvAlertId,
                List.copyOf(issuedTokens));
    }

    public NudgeResult nudgeNonResponders(DataSource ds, long actorUserId, long postId) {
        Objects.requireNonNull(ds, "ds");
        CommsPostDetail detail = getPostDetail(ds, actorUserId, postId)
                .orElseThrow(() -> new IllegalArgumentException("Post not found: " + postId));
        Instant now = Instant.now();
        Instant cooldownCutoff = now.minus(NUDGE_COOLDOWN_HOURS, ChronoUnit.HOURS);

        int nudged = 0;
        int skippedCooldown = 0;
        int alreadyResponded = 0;
        List<Long> toNudge = new ArrayList<>();
        boolean requiresAction = detail.summary().requiresAction();

        for (PostRecipientStatusRow r : detail.recipients()) {
            boolean done = requiresAction ? r.responded() : (r.readAt() != null || r.responded());
            if (done) {
                alreadyResponded++;
                continue;
            }
            if (r.nudgedAt() != null && r.nudgedAt().isAfter(cooldownCutoff)) {
                skippedCooldown++;
                continue;
            }
            toNudge.add(r.recipientId());
            nudged++;
        }

        if (!toNudge.isEmpty()) {
            Timestamp nowTs = Timestamp.from(now);
            try {
                new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                    for (Long rid : toNudge) {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.comms_post_recipients
                                   SET nudged_at = ?,
                                       delivery_mode_effective = CASE
                                           WHEN delivery_mode_effective = N'digest_queued' THEN N'instant_sent'
                                           ELSE delivery_mode_effective
                                       END
                                 WHERE id = ?
                                """)) {
                            ps.setTimestamp(1, nowTs);
                            ps.setLong(2, rid);
                            ps.executeUpdate();
                        }
                    }
                });
            } catch (SQLException ex) {
                throw new IllegalStateException("Failed to nudge non-responders", ex);
            }
        }

        return new NudgeResult(postId, nudged, skippedCooldown, alreadyResponded);
    }

    public void togglePin(DataSource ds, long actorUserId, long postId, boolean pinned) {
        Objects.requireNonNull(ds, "ds");
        CommsPostDetail detail = getPostDetail(ds, actorUserId, postId)
                .orElseThrow(() -> new IllegalArgumentException("Post not found: " + postId));
        if (detail.summary().authorUserId() != actorUserId
                && !hasPermission(ds, actorUserId, CommsModels.PERM_COMMS_MANAGE)
                && !hasPermission(ds, actorUserId, "outreach.manage")) {
            throw new OutreachAccessDeniedException("Not authorized to pin or unpin this post.");
        }
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE dbo.comms_posts SET pinned = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")) {
                    ps.setBoolean(1, pinned);
                    ps.setLong(2, postId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to update post pin state", ex);
        }
    }

    public void archivePost(DataSource ds, long actorUserId, long postId) {
        Objects.requireNonNull(ds, "ds");
        CommsPostDetail detail = getPostDetail(ds, actorUserId, postId)
                .orElseThrow(() -> new IllegalArgumentException("Post not found: " + postId));
        if (detail.summary().authorUserId() != actorUserId
                && !hasPermission(ds, actorUserId, CommsModels.PERM_COMMS_MANAGE)
                && !hasPermission(ds, actorUserId, "outreach.manage")) {
            throw new OutreachAccessDeniedException("Not authorized to archive this post.");
        }
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE dbo.comms_posts SET status = N'archived', pinned = 0, updated_at = SYSUTCDATETIME() WHERE id = ?")) {
                    ps.setLong(1, postId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to archive post", ex);
        }
    }

    public List<ComposerOption> listSectionOptions(DataSource ds, long actorUserId) {
        SchoolScope scope = resolveCommsPostScope(ds, actorUserId);
        return JdbcClient.create(ds).sql("""
                        SELECT TOP (120) sec.id, sec.school_id, sc.name AS school_name,
                               c.title AS course_title, sec.section_number, bp.code AS period_code
                        FROM dbo.sections sec
                        JOIN dbo.courses c ON c.id = sec.course_id
                        JOIN dbo.schools sc ON sc.id = sec.school_id
                        LEFT JOIN dbo.bell_periods bp ON bp.id = sec.bell_period_id
                        WHERE sec.active = 1
                        ORDER BY sc.name ASC, c.title ASC, sec.section_number ASC
                        """)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    if (!scope.districtWide() && !scope.allowsSchool(schoolId)) {
                        return null;
                    }
                    String period = rs.getString("period_code");
                    String label = rs.getString("course_title") + " (" + rs.getString("section_number") + ")"
                            + (period != null && !period.isBlank() ? " · P" + period : "");
                    return new ComposerOption(rs.getLong("id"), label, rs.getString("school_name"));
                })
                .list().stream().filter(Objects::nonNull).toList();
    }

    public List<ComposerOption> listFormTemplateOptions(DataSource ds) {
        return JdbcClient.create(ds).sql("""
                        SELECT TOP (60) id, template_key, category,
                               COALESCE(JSON_VALUE(labels_json, N'$.en.title') COLLATE DATABASE_DEFAULT, template_key COLLATE DATABASE_DEFAULT) AS title
                        FROM dbo.digital_form_templates
                        WHERE active = 1
                        ORDER BY title ASC
                        """)
                .query((rs, n) -> new ComposerOption(
                        rs.getLong("id"),
                        rs.getString("title"),
                        rs.getString("category")))
                .list();
    }

    public boolean canUseUrgentOverride(DataSource ds, long actorUserId) {
        return hasPermission(ds, actorUserId, CommsModels.PERM_COMMS_URGENT_OVERRIDE);
    }

    public boolean canManageHub(DataSource ds, long actorUserId) {
        return hasPermission(ds, actorUserId, CommsModels.PERM_COMMS_MANAGE)
                || hasPermission(ds, actorUserId, "outreach.manage");
    }

    public boolean canManageGroups(DataSource ds, long actorUserId) {
        return hasPermission(ds, actorUserId, CommsModels.PERM_COMMS_GROUPS_MANAGE)
                || hasPermission(ds, actorUserId, CommsModels.PERM_COMMS_MANAGE);
    }

    public List<PostItemView> loadItemsForPost(DataSource ds, long postId) {
        return JdbcClient.create(ds).sql("""
                        SELECT it.id, it.post_id, it.item_kind, it.label, it.detail_text,
                               it.quantity_needed, it.sort_order,
                               COALESCE((
                                   SELECT SUM(resp.quantity_claimed)
                                   FROM dbo.comms_post_responses resp
                                   WHERE resp.item_id = it.id
                               ), 0) AS quantity_claimed
                        FROM dbo.comms_post_items it
                        WHERE it.post_id = ?
                        ORDER BY it.sort_order ASC, it.id ASC
                        """)
                .param(postId)
                .query((rs, n) -> new PostItemView(
                        rs.getLong("id"),
                        rs.getLong("post_id"),
                        rs.getString("item_kind"),
                        rs.getString("label"),
                        rs.getString("detail_text"),
                        rs.getInt("quantity_needed"),
                        rs.getInt("quantity_claimed"),
                        rs.getInt("sort_order")))
                .list();
    }

    // ---- Audience resolution (fail-closed custody & SMS opt-out) ---------------------------------------

    private record AudienceTarget(long guardianId, Long studentId) {}

    private record AudienceResolution(
            List<AudienceTarget> targets,
            int excludedRestricted,
            int smsOptOutSkipped) {}

    private AudienceResolution resolveAudience(
            DataSource ds,
            String audienceKind,
            Long schoolId,
            String grade,
            Long sectionId,
            Long groupId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        Set<String> optedOutPhones = Set.copyOf(jdbc.sql("""
                        SELECT phone_e164
                        FROM dbo.sms_opt_outs
                        WHERE opted_out = 1
                        """)
                .query(String.class)
                .list());

        record Candidate(
                long guardianId,
                Long studentId,
                String flagsJson,
                Boolean educationalRights,
                String phoneMobile,
                boolean adultBlocked) {}

        String ferpaAge18Predicate = """
                CASE WHEN s.birth_date IS NOT NULL
                      AND DATEADD(YEAR, 18, s.birth_date) <= CAST(SYSUTCDATETIME() AS DATE)
                      AND NOT EXISTS (
                          SELECT 1 FROM dbo.student_ferpa_waivers fw
                          WHERE fw.student_id = s.id
                            AND fw.guardian_id = g.id
                            AND fw.revoked_at IS NULL
                            AND fw.effective_on <= CAST(SYSUTCDATETIME() AS DATE)
                            AND (fw.expires_on IS NULL OR fw.expires_on >= CAST(SYSUTCDATETIME() AS DATE))
                      )
                     THEN 1 ELSE 0 END AS adult_blocked
                """;

        List<Candidate> candidates = switch (audienceKind) {
            case "district" -> jdbc.sql(
                            "SELECT DISTINCT sg.guardian_id, sg.student_id, sg.flags_json, sg.educational_rights, g.phone_mobile, "
                                    + ferpaAge18Predicate
                                    + " FROM dbo.student_guardians sg "
                                    + "JOIN dbo.guardians g ON g.id = sg.guardian_id "
                                    + "JOIN dbo.students s ON s.id = sg.student_id AND s.status = N'active' "
                                    + "WHERE sg.ended_at IS NULL")
                    .query((rs, n) -> new Candidate(
                            rs.getLong("guardian_id"), rs.getLong("student_id"),
                            rs.getString("flags_json"), rs.getObject("educational_rights", Boolean.class),
                            rs.getString("phone_mobile"), rs.getInt("adult_blocked") == 1))
                    .list();
            case "grade" -> jdbc.sql(
                            "SELECT DISTINCT sg.guardian_id, sg.student_id, sg.flags_json, sg.educational_rights, g.phone_mobile, "
                                    + ferpaAge18Predicate
                                    + " FROM dbo.student_guardians sg "
                                    + "JOIN dbo.guardians g ON g.id = sg.guardian_id "
                                    + "JOIN dbo.students s ON s.id = sg.student_id AND s.status = N'active' "
                                    + "WHERE sg.ended_at IS NULL "
                                    + "AND (? IS NULL OR s.school_id = ?) "
                                    + "AND s.grade_level COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT")
                    .params(schoolId, schoolId, grade == null ? "" : grade)
                    .query((rs, n) -> new Candidate(
                            rs.getLong("guardian_id"), rs.getLong("student_id"),
                            rs.getString("flags_json"), rs.getObject("educational_rights", Boolean.class),
                            rs.getString("phone_mobile"), rs.getInt("adult_blocked") == 1))
                    .list();
            case "section" -> jdbc.sql(
                            "SELECT DISTINCT sg.guardian_id, sg.student_id, sg.flags_json, sg.educational_rights, g.phone_mobile, "
                                    + ferpaAge18Predicate
                                    + " FROM dbo.student_schedules ss "
                                    + "JOIN dbo.student_guardians sg ON sg.student_id = ss.student_id AND sg.ended_at IS NULL "
                                    + "JOIN dbo.guardians g ON g.id = sg.guardian_id "
                                    + "JOIN dbo.students s ON s.id = ss.student_id AND s.status = N'active' "
                                    + "WHERE ss.section_id = ? AND ss.status = N'active'")
                    .param(sectionId == null ? -1L : sectionId)
                    .query((rs, n) -> new Candidate(
                            rs.getLong("guardian_id"), rs.getLong("student_id"),
                            rs.getString("flags_json"), rs.getObject("educational_rights", Boolean.class),
                            rs.getString("phone_mobile"), rs.getInt("adult_blocked") == 1))
                    .list();
            case "group" -> {
                List<Candidate> viaStudents = jdbc.sql(
                                "SELECT DISTINCT sg.guardian_id, sg.student_id, sg.flags_json, sg.educational_rights, g.phone_mobile, "
                                        + ferpaAge18Predicate
                                        + " FROM dbo.comms_group_members gm "
                                        + "JOIN dbo.student_guardians sg ON sg.student_id = gm.student_id AND sg.ended_at IS NULL "
                                        + "JOIN dbo.guardians g ON g.id = sg.guardian_id "
                                        + "JOIN dbo.students s ON s.id = gm.student_id AND s.status = N'active' "
                                        + "WHERE gm.group_id = ? AND gm.member_kind = N'student'")
                        .param(groupId == null ? -1L : groupId)
                        .query((rs, n) -> new Candidate(
                                rs.getLong("guardian_id"), rs.getLong("student_id"),
                                rs.getString("flags_json"), rs.getObject("educational_rights", Boolean.class),
                                rs.getString("phone_mobile"), rs.getInt("adult_blocked") == 1))
                        .list();
                List<Candidate> directGuardians = jdbc.sql("""
                                SELECT DISTINCT gm.guardian_id, CAST(NULL AS BIGINT) AS student_id,
                                       CAST(NULL AS NVARCHAR(MAX)) AS flags_json, CAST(1 AS BIT) AS educational_rights,
                                       g.phone_mobile,
                                       CASE WHEN EXISTS (
                                           SELECT 1 FROM dbo.student_guardians sg
                                           WHERE sg.guardian_id = gm.guardian_id
                                             AND sg.ended_at IS NULL
                                             AND (sg.educational_rights = 0
                                                  OR LOWER(COALESCE(sg.flags_json, N'[]')) LIKE N'%no_contact%'
                                                  OR LOWER(COALESCE(sg.flags_json, N'[]')) LIKE N'%restraining_order%')
                                       ) THEN 1 ELSE 0 END AS adult_blocked
                                FROM dbo.comms_group_members gm
                                JOIN dbo.guardians g ON g.id = gm.guardian_id
                                WHERE gm.group_id = ? AND gm.member_kind = N'guardian'
                                """)
                        .param(groupId == null ? -1L : groupId)
                        .query((rs, n) -> new Candidate(
                                rs.getLong("guardian_id"), null, null, Boolean.TRUE,
                                rs.getString("phone_mobile"), rs.getInt("adult_blocked") == 1))
                        .list();
                List<Candidate> combined = new ArrayList<>(viaStudents.size() + directGuardians.size());
                combined.addAll(viaStudents);
                combined.addAll(directGuardians);
                yield combined;
            }
            default -> jdbc.sql(
                            "SELECT DISTINCT sg.guardian_id, sg.student_id, sg.flags_json, sg.educational_rights, g.phone_mobile, "
                                    + ferpaAge18Predicate
                                    + " FROM dbo.student_guardians sg "
                                    + "JOIN dbo.guardians g ON g.id = sg.guardian_id "
                                    + "JOIN dbo.students s ON s.id = sg.student_id AND s.status = N'active' "
                                    + "WHERE sg.ended_at IS NULL "
                                    + "AND (? IS NULL OR s.school_id = ?)")
                    .params(schoolId, schoolId)
                    .query((rs, n) -> new Candidate(
                            rs.getLong("guardian_id"), rs.getLong("student_id"),
                            rs.getString("flags_json"), rs.getObject("educational_rights", Boolean.class),
                            rs.getString("phone_mobile"), rs.getInt("adult_blocked") == 1))
                    .list();
        };

        Map<String, AudienceTarget> deduped = new LinkedHashMap<>();
        int excludedRestricted = 0;
        int smsOptOutSkipped = 0;

        for (Candidate c : candidates) {
            if (c.adultBlocked() || Boolean.FALSE.equals(c.educationalRights()) || isNoContactFlagged(c.flagsJson())) {
                excludedRestricted++;
                continue;
            }
            if (c.phoneMobile() != null && !c.phoneMobile().isBlank()) {
                String normPhone = OutreachDestinationNormalizer.normalizePhone(c.phoneMobile()).orElse(null);
                if (normPhone != null && optedOutPhones.contains(normPhone)) {
                    smsOptOutSkipped++;
                }
            }
            String key = c.guardianId() + ":" + (c.studentId() == null ? "direct" : c.studentId());
            deduped.putIfAbsent(key, new AudienceTarget(c.guardianId(), c.studentId()));
        }

        return new AudienceResolution(List.copyOf(deduped.values()), excludedRestricted, smsOptOutSkipped);
    }

    private static boolean isNoContactFlagged(String flagsJson) {
        if (flagsJson == null || flagsJson.isBlank()) {
            return false;
        }
        String lower = flagsJson.trim().toLowerCase(Locale.ROOT);
        if (!lower.startsWith("[") || !lower.endsWith("]")) {
            return true;
        }
        return lower.contains("no_contact")
                || lower.contains("custody_restricted")
                || lower.contains("restraining_order");
    }

    private static Map<Long, String> loadGuardianDeliveryModes(DataSource ds) {
        Map<Long, String> map = new LinkedHashMap<>();
        JdbcClient.create(ds)
                .sql("SELECT guardian_id, post_delivery_mode FROM dbo.comms_guardian_prefs")
                .query((rs, n) -> {
                    map.put(rs.getLong("guardian_id"), rs.getString("post_delivery_mode"));
                    return null;
                })
                .list();
        return map;
    }

    private static String computeEffectiveDelivery(String postDeliveryMode, String guardianPrefMode) {
        if ("urgent_override".equals(postDeliveryMode)) {
            return "urgent_sent";
        }
        if ("instant".equals(postDeliveryMode) || "instant".equalsIgnoreCase(guardianPrefMode)) {
            return "instant_sent";
        }
        return "digest_queued";
    }

    private Long resolveEffectiveSchoolId(
            DataSource ds, PublishPostCommand cmd, SchoolScope scope, String audienceKind) {
        if ("district".equals(audienceKind)) {
            return null;
        }
        if ("group".equals(audienceKind) && cmd.groupId() != null) {
            return JdbcClient.create(ds)
                    .sql("SELECT school_id FROM dbo.comms_groups WHERE id = ?")
                    .param(cmd.groupId())
                    .query((rs, n) -> getNullableLong(rs, "school_id"))
                    .optional()
                    .orElse(cmd.schoolId());
        }
        if ("section".equals(audienceKind) && cmd.sectionId() != null) {
            Long secSchoolId = JdbcClient.create(ds)
                    .sql("SELECT school_id FROM dbo.sections WHERE id = ? AND active = 1")
                    .param(cmd.sectionId())
                    .query((rs, n) -> getNullableLong(rs, "school_id"))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Selected class section not found."));
            if (!scope.districtWide() && (secSchoolId == null || !scope.allowsSchool(secSchoolId))) {
                throw new OutreachAccessDeniedException("Not authorized to publish to this class section.");
            }
            return secSchoolId;
        }
        Long sid = cmd.schoolId();
        if (!scope.districtWide() && (sid == null || !scope.allowsSchool(sid))) {
            throw new OutreachAccessDeniedException("Choose one of your assigned schools for this post.");
        }
        return sid;
    }

    private SchoolScope resolveCommsPostScope(DataSource ds, long actorUserId) {
        try {
            return accessService.requireUseScope(ds, actorUserId);
        } catch (OutreachAccessDeniedException ignored) {
            List<Long> schools = JdbcClient.create(ds).sql("""
                            SELECT DISTINCT ura.school_id
                            FROM dbo.user_role_assignments ura
                            JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                            WHERE ura.user_id = ?
                              AND ura.active = 1
                              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                              AND rp.permission_key IN (N'comms.post', N'comms.hub_manage', N'comms.groups_manage')
                            """)
                    .param(actorUserId)
                    .query((rs, n) -> getNullableLong(rs, "school_id"))
                    .list();
            if (schools.isEmpty()) {
                throw new OutreachAccessDeniedException("Missing communications hub permission.");
            }
            if (schools.stream().anyMatch(Objects::isNull)) {
                return new SchoolScope(true, Set.of());
            }
            return new SchoolScope(false, Set.copyOf(schools));
        }
    }

    private static boolean hasPermission(DataSource ds, long actorUserId, String permissionKey) {
        Integer found = JdbcClient.create(ds).sql("""
                        SELECT TOP (1) 1
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                        """)
                .params(actorUserId, permissionKey)
                .query(Integer.class)
                .optional()
                .orElse(null);
        return found != null;
    }

    private static Long loadPostGroupId(DataSource ds, long postId) {
        return JdbcClient.create(ds)
                .sql("SELECT group_id FROM dbo.comms_posts WHERE id = ?")
                .param(postId)
                .query((rs, n) -> getNullableLong(rs, "group_id"))
                .optional()
                .orElse(null);
    }

    private static CommsPostSummary mapSummary(ResultSet rs) throws SQLException {
        String body = rs.getString("body_text");
        String excerpt = body == null ? "" : (body.length() > 180 ? body.substring(0, 177).trim() + "…" : body);
        String audienceKind = rs.getString("audience_kind");
        String schoolName = rs.getString("school_name");
        String grade = rs.getString("audience_grade");
        String groupName = rs.getString("group_name");
        String courseTitle = rs.getString("course_title");
        String secNum = rs.getString("section_number");

        String audienceLabel = switch (audienceKind == null ? "school" : audienceKind) {
            case "district" -> "All Schools (District-wide)";
            case "grade" -> (schoolName != null ? schoolName + " · " : "") + "Grade " + (grade == null ? "" : grade);
            case "section" -> (courseTitle != null ? courseTitle : "Class") + (secNum != null ? " (" + secNum + ")" : "");
            case "group" -> groupName != null ? groupName : "Group";
            default -> schoolName != null ? schoolName : "All Schools";
        };

        return new CommsPostSummary(
                rs.getLong("id"),
                getNullableLong(rs, "school_id"),
                schoolName,
                rs.getLong("author_user_id"),
                rs.getString("author_name"),
                rs.getString("post_kind"),
                rs.getString("title"),
                excerpt,
                body,
                audienceKind,
                audienceLabel,
                rs.getString("delivery_mode"),
                rs.getBoolean("pinned"),
                rs.getBoolean("trigger_tv_takeover"),
                getNullableLong(rs, "tv_alert_id"),
                getNullableLong(rs, "form_template_id"),
                rs.getString("form_title"),
                toInstant(rs.getTimestamp("event_starts_at")),
                rs.getString("event_location"),
                toInstant(rs.getTimestamp("response_due_at")),
                rs.getString("status"),
                rs.getInt("recipient_count"),
                rs.getInt("read_count"),
                rs.getInt("response_count"),
                rs.getInt("rsvp_attending"),
                rs.getInt("rsvp_maybe"),
                rs.getInt("rsvp_declined"),
                toInstant(rs.getTimestamp("published_at")));
    }

    public static String generateRawToken() {
        byte[] bytes = new byte[32];
        RNG.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String normalizeEnum(String raw, Set<String> allowed, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String c = raw.trim().toLowerCase(Locale.ROOT);
        return allowed.contains(c) ? c : fallback;
    }

    private static String cleanRequired(String raw, String field, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        String t = raw.trim();
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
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

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null || val <= 0) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null || val.isBlank()) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, val);
        }
    }

    private static void setNullableTimestamp(PreparedStatement ps, int idx, Instant val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(idx, Timestamp.from(val));
        }
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        return rs.getLong(1);
                    }
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("No generated identity returned.");
            }
            hasResult = ps.getMoreResults();
        }
    }
}
