package org.hydrogen.domain.messaging;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.messaging.FamilyMessageTranslator.TranslationRequest;
import org.hydrogen.domain.messaging.FamilyMessageTranslator.TranslationResult;
import org.hydrogen.domain.messaging.MessagingModels.CreateThreadRequest;
import org.hydrogen.domain.messaging.MessagingModels.DeferredNotificationItem;
import org.hydrogen.domain.messaging.MessagingModels.DigestDeliveryChannel;
import org.hydrogen.domain.messaging.MessagingModels.FamilyDigestPreference;
import org.hydrogen.domain.messaging.MessagingModels.FamilyMessageView;
import org.hydrogen.domain.messaging.MessagingModels.GuardianPrivacyCheck;
import org.hydrogen.domain.messaging.MessagingModels.GuardianProfile;
import org.hydrogen.domain.messaging.MessagingModels.MessageNotifyStatus;
import org.hydrogen.domain.messaging.MessagingModels.MessageThreadDetail;
import org.hydrogen.domain.messaging.MessagingModels.MessageThreadSummary;
import org.hydrogen.domain.messaging.MessagingModels.MessagingAccessDeniedException;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.MessagingPermissions;
import org.hydrogen.domain.messaging.MessagingModels.MessagingPolicyBlockedException;
import org.hydrogen.domain.messaging.MessagingModels.ReplyMessageRequest;
import org.hydrogen.domain.messaging.MessagingModels.SenderRole;
import org.hydrogen.domain.messaging.MessagingModels.StaffQuietHours;
import org.hydrogen.domain.messaging.MessagingModels.ThreadInboxFilter;
import org.hydrogen.domain.messaging.MessagingModels.ThreadStatus;
import org.hydrogen.domain.messaging.MessagingModels.TranslationProvider;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Core service for Two-Way Teacher–Family Messaging ({@code V089}).
 *
 * <p>Enforces on every create, reply, and read:
 * <ul>
 *   <li>Staff reach composition ({@code own_classes} + {@code StudentScopeService}) via
 *       {@link MessagingAccessService};</li>
 *   <li>Custody / {@code no_contact} / malformed {@code flags_json} fail-closed checks;</li>
 *   <li>FERPA Age-18 transfer-of-rights gate via {@code dbo.student_ferpa_waivers};</li>
 *   <li>TCPA {@code dbo.sms_opt_outs} enforcement;</li>
 *   <li>Quiet-hours deferral via {@link OutreachSettings#nextAllowedInstant(Instant)} while persisting
 *       in-portal messages immediately;</li>
 *   <li>ZDR-gated automatic translation ({@code hydrogen.messaging.translation.enabled=true} AND
 *       {@link FamilyMessageTranslator#isZdrVerified()}) while always preserving {@code original_body} verbatim.</li>
 * </ul>
 */
public class FamilyMessagingService {

    public static final int MAX_SUBJECT_LENGTH = 200;
    public static final int MAX_BODY_LENGTH = 4000;

    private static final Logger log = LoggerFactory.getLogger(FamilyMessagingService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final MessagingAccessService accessService;
    private final FamilyDigestPreferenceService preferenceService;
    private final OutreachComplianceGuard complianceGuard;
    private final FamilyMessageTranslator translator;
    private final boolean translationEnabled;

    public FamilyMessagingService(
            MessagingAccessService accessService,
            FamilyDigestPreferenceService preferenceService,
            OutreachComplianceGuard complianceGuard) {
        this(accessService, preferenceService, complianceGuard, new NoOpFamilyMessageTranslator(), false);
    }

    public FamilyMessagingService(
            MessagingAccessService accessService,
            FamilyDigestPreferenceService preferenceService,
            OutreachComplianceGuard complianceGuard,
            FamilyMessageTranslator translator,
            boolean translationEnabled) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.preferenceService = Objects.requireNonNull(preferenceService, "preferenceService");
        this.complianceGuard = Objects.requireNonNull(complianceGuard, "complianceGuard");
        this.translator = Objects.requireNonNull(translator, "translator");
        this.translationEnabled = translationEnabled;
    }

    /** True only when both {@code hydrogen.messaging.translation.enabled=true} AND translator ZDR is verified. */
    public boolean isTranslationActive() {
        return translationEnabled && translator.isZdrVerified();
    }

    /**
     * Starts a new open thread or reuses the existing open thread for
     * {@code (student_id, guardian_id, staff_user_id, section_id)} and appends the initial staff message.
     */
    public MessageThreadDetail createOrReuseThread(
            DataSource ds, long staffUserId, CreateThreadRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        long schoolId = accessService.requireStaffCanMessage(
                ds, staffUserId, request.studentId(), request.guardianId(), request.sectionId());

        String subject = validateSubject(request.subject());
        String body = validateBody(request.body());
        MessagingLanguage sourceLang = request.originalLanguage() == null
                ? MessagingLanguage.EN
                : request.originalLanguage();
        MessagingLanguage targetLang = preferenceService.resolveGuardianLanguage(
                ds, request.guardianId(), request.studentId());
        TranslationResult translation = attemptTranslation(body, sourceLang, targetLang);
        Instant now = complianceGuard.settings().nowInstant();
        NotifyDecision notify = evaluateGuardianNotification(ds, request.studentId(), request.guardianId(), now);
        String quietJson = serializeQuietHours(request.staffQuietHours());

        long threadId = audited(ds, staffUserId, () -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            Optional<Long> openThreadId = findOpenThreadId(
                    jdbc, request.studentId(), request.guardianId(), staffUserId, request.sectionId());
            long resolvedThreadId;
            if (openThreadId.isPresent()) {
                resolvedThreadId = openThreadId.get();
                if (quietJson != null) {
                    jdbc.sql("""
                            UPDATE dbo.family_message_threads
                            SET staff_quiet_hours_json = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(quietJson, resolvedThreadId)
                            .update();
                }
            } else {
                resolvedThreadId = jdbc.sql("""
                        INSERT INTO dbo.family_message_threads
                            (school_id, student_id, guardian_id, section_id, staff_user_id, subject, status,
                             staff_quiet_hours_json, last_message_at, staff_last_read_at, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, N'open', ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                        .params(
                                schoolId,
                                request.studentId(),
                                request.guardianId(),
                                nullableBigint(request.sectionId()),
                                staffUserId,
                                subject,
                                nullableText(quietJson),
                                utcTimestamp(now),
                                utcTimestamp(now),
                                utcTimestamp(now),
                                utcTimestamp(now))
                        .query(Long.class)
                        .single();
            }

            insertMessageRow(jdbc, resolvedThreadId, SenderRole.STAFF, staffUserId,
                    sourceLang, body, translation, notify, now);

            jdbc.sql("""
                    UPDATE dbo.family_message_threads
                    SET last_message_at = ?,
                        staff_last_read_at = ?,
                        updated_at = ?
                    WHERE id = ?
                    """)
                    .params(utcTimestamp(now), utcTimestamp(now), utcTimestamp(now), resolvedThreadId)
                    .update();

            return resolvedThreadId;
        });

        return getStaffThreadDetail(ds, staffUserId, threadId, false);
    }

    /** Appends a staff reply to an existing open thread, re-verifying reach, custody, and FERPA Age-18 gates. */
    public FamilyMessageView postStaffReply(DataSource ds, long staffUserId, ReplyMessageRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        accessService.requireStaffCanAccessThread(ds, staffUserId, request.threadId());

        JdbcClient readJdbc = JdbcClient.create(ds);
        ThreadMetaRow meta = loadThreadMeta(readJdbc, request.threadId())
                .orElseThrow(() -> new MessagingAccessDeniedException("Thread not found."));
        ensureThreadOpen(meta.status());
        enforceGuardianPrivacy(ds, meta.studentId(), meta.guardianId());

        String body = validateBody(request.body());
        MessagingLanguage sourceLang = request.originalLanguage() == null
                ? MessagingLanguage.EN
                : request.originalLanguage();
        MessagingLanguage targetLang = preferenceService.resolveGuardianLanguage(
                ds, meta.guardianId(), meta.studentId());
        TranslationResult translation = attemptTranslation(body, sourceLang, targetLang);
        Instant now = complianceGuard.settings().nowInstant();
        NotifyDecision notify = evaluateGuardianNotification(ds, meta.studentId(), meta.guardianId(), now);

        long messageId = audited(ds, staffUserId, () -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            long id = insertMessageRow(jdbc, meta.id(), SenderRole.STAFF, staffUserId,
                    sourceLang, body, translation, notify, now);
            jdbc.sql("""
                    UPDATE dbo.family_message_threads
                    SET last_message_at = ?,
                        staff_last_read_at = ?,
                        updated_at = ?
                    WHERE id = ?
                    """)
                    .params(utcTimestamp(now), utcTimestamp(now), utcTimestamp(now), meta.id())
                    .update();
            return id;
        });

        return loadMessageById(readJdbc, messageId).orElseThrow();
    }

    /** Appends a guardian reply to an open thread they own, enforcing custody and FERPA Age-18 gates. */
    public FamilyMessageView postGuardianReply(DataSource ds, long guardianUserId, ReplyMessageRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        GuardianProfile guardian = accessService.requireGuardianProfile(ds, guardianUserId);
        JdbcClient readJdbc = JdbcClient.create(ds);
        ThreadMetaRow meta = loadThreadMeta(readJdbc, request.threadId())
                .orElseThrow(() -> new MessagingAccessDeniedException("Thread not found."));
        if (meta.guardianId() != guardian.guardianId()) {
            throw new MessagingAccessDeniedException("You are not authorized to reply to this thread.");
        }
        enforceGuardianPrivacy(ds, meta.studentId(), meta.guardianId());
        ensureThreadOpen(meta.status());

        String body = validateBody(request.body());
        MessagingLanguage sourceLang = request.originalLanguage() != null
                ? request.originalLanguage()
                : preferenceService.resolveGuardianLanguage(ds, meta.guardianId(), meta.studentId());
        TranslationResult translation = attemptTranslation(body, sourceLang, MessagingLanguage.EN);
        Instant now = complianceGuard.settings().nowInstant();
        NotifyDecision notify = evaluateStaffNotification(meta.staffQuietHoursJson(), now);

        long messageId = audited(ds, guardianUserId, () -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            long id = insertMessageRow(jdbc, meta.id(), SenderRole.GUARDIAN, guardianUserId,
                    sourceLang, body, translation, notify, now);
            jdbc.sql("""
                    UPDATE dbo.family_message_threads
                    SET last_message_at = ?,
                        guardian_last_read_at = ?,
                        updated_at = ?
                    WHERE id = ?
                    """)
                    .params(utcTimestamp(now), utcTimestamp(now), utcTimestamp(now), meta.id())
                    .update();
            return id;
        });

        return loadMessageById(readJdbc, messageId).orElseThrow();
    }

    /**
     * Routes an authenticated inbound SMS reply from a guardian's phone number directly into their most
     * recent open teacher-family message thread (even when the guardian has never created a portal
     * account). Enforces custody/{@code no_contact} and FERPA Age-18 privacy gates fail-closed and
     * returns {@link Optional#empty()} if no unambiguous open thread matches so the caller can fall back
     * to the FCC 24-24 review queue.
     */
    public Optional<Long> postInboundSmsGuardianReply(DataSource ds, String fromPhoneRaw, String rawBody) {
        Objects.requireNonNull(ds, "ds");
        if (fromPhoneRaw == null || fromPhoneRaw.isBlank() || rawBody == null || rawBody.isBlank()) {
            return Optional.empty();
        }
        String normFrom = OutreachDestinationNormalizer.normalizePhone(fromPhoneRaw).orElse(null);
        if (normFrom == null) {
            return Optional.empty();
        }
        JdbcClient readJdbc = JdbcClient.create(ds);

        // Find guardian(s) whose mobile or home phone normalizes to normFrom
        record GuardianPhoneCandidate(long guardianId, Long userId, String phoneMobile, String phoneHome) {}
        List<GuardianPhoneCandidate> matchedGuardians = readJdbc.sql("""
                        SELECT id, user_id, phone_mobile, phone_home
                        FROM dbo.guardians
                        WHERE phone_mobile IS NOT NULL OR phone_home IS NOT NULL
                        """)
                .query((rs, n) -> new GuardianPhoneCandidate(
                        rs.getLong("id"),
                        rs.getObject("user_id") == null ? null : rs.getLong("user_id"),
                        rs.getString("phone_mobile"),
                        rs.getString("phone_home")))
                .list()
                .stream()
                .filter(g -> normFrom.equals(OutreachDestinationNormalizer.normalizePhone(g.phoneMobile()).orElse(null))
                        || normFrom.equals(OutreachDestinationNormalizer.normalizePhone(g.phoneHome()).orElse(null)))
                .toList();

        if (matchedGuardians.isEmpty()) {
            return Optional.empty();
        }

        // Locate the most recently active open thread across matched guardian(s) within 30 days
        ThreadMetaRow targetThread = null;
        Long senderUserId = null;
        Instant cutoff = complianceGuard.settings().nowInstant().minus(java.time.Duration.ofDays(30));

        for (GuardianPhoneCandidate g : matchedGuardians) {
            Optional<ThreadMetaRow> cand = readJdbc.sql("""
                            SELECT TOP (1) id, school_id, student_id, guardian_id, section_id,
                                   staff_user_id, status, staff_quiet_hours_json
                            FROM dbo.family_message_threads
                            WHERE guardian_id = ?
                              AND status COLLATE DATABASE_DEFAULT = N'open'
                              AND COALESCE(last_message_at, updated_at, created_at) >= ?
                            ORDER BY COALESCE(last_message_at, updated_at, created_at) DESC, id DESC
                            """)
                    .params(g.guardianId(), utcTimestamp(cutoff))
                    .query((rs, n) -> new ThreadMetaRow(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            rs.getLong("student_id"),
                            rs.getLong("guardian_id"),
                            rs.getObject("section_id") == null ? null : rs.getLong("section_id"),
                            rs.getLong("staff_user_id"),
                            ThreadStatus.fromDb(rs.getString("status")),
                            rs.getString("staff_quiet_hours_json")))
                    .optional();
            if (cand.isPresent()) {
                if (targetThread != null) {
                    // Ambiguous phone shared across two separate open threads — fail closed to review queue
                    return Optional.empty();
                }
                targetThread = cand.get();
                senderUserId = g.userId();
            }
        }

        if (targetThread == null) {
            return Optional.empty();
        }

        GuardianPrivacyCheck privacy = accessService.checkGuardianPrivacy(ds, targetThread.studentId(), targetThread.guardianId());
        if (!privacy.allowed()) {
            return Optional.empty();
        }

        String body = validateBody(rawBody);
        MessagingLanguage sourceLang = preferenceService.resolveGuardianLanguage(ds, targetThread.guardianId(), targetThread.studentId());
        TranslationResult translation = attemptTranslation(body, sourceLang, MessagingLanguage.EN);
        Instant now = complianceGuard.settings().nowInstant();
        NotifyDecision notify = evaluateStaffNotification(targetThread.staffQuietHoursJson(), now);
        boolean hasTranslation = translation != null && translation.translated();

        long msgId = readJdbc.sql("""
                        INSERT INTO dbo.family_messages
                            (thread_id, sender_role, sender_user_id, original_language, original_body,
                             translated_language, translated_body, translation_provider,
                             notify_status, deferred_until, created_at)
                        VALUES (?, N'guardian', ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(
                        targetThread.id(),
                        senderUserId != null ? senderUserId : new SqlParameterValue(Types.BIGINT, null),
                        sourceLang.code(),
                        body,
                        nullableText(hasTranslation ? translation.targetLanguage().code() : null),
                        nullableText(hasTranslation ? translation.translatedText() : null),
                        hasTranslation ? translation.provider().dbValue() : TranslationProvider.NONE.dbValue(),
                        notify.status().dbValue(),
                        notify.deferredUntil() == null
                                ? new SqlParameterValue(Types.TIMESTAMP, null)
                                : utcTimestamp(notify.deferredUntil()),
                        utcTimestamp(now))
                .query(Long.class)
                .single();

        readJdbc.sql("""
                        UPDATE dbo.family_message_threads
                           SET last_message_at = ?,
                               guardian_last_read_at = ?,
                               updated_at = ?
                         WHERE id = ?
                        """)
                .params(utcTimestamp(now), utcTimestamp(now), utcTimestamp(now), targetThread.id())
                .update();

        return Optional.of(msgId);
    }

    /** Updates thread lifecycle status ({@code open}, {@code archived}, {@code locked}); requires {@code messaging.manage}. */
    public MessageThreadSummary updateThreadStatus(
            DataSource ds, long staffUserId, long threadId, ThreadStatus newStatus) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(newStatus, "newStatus");
        JdbcClient readJdbc = JdbcClient.create(ds);
        ThreadMetaRow meta = loadThreadMeta(readJdbc, threadId)
                .orElseThrow(() -> new MessagingAccessDeniedException("Thread not found."));
        accessService.requireStaffCanManageSchool(ds, staffUserId, meta.schoolId());

        if (newStatus == ThreadStatus.OPEN && meta.status() != ThreadStatus.OPEN) {
            Optional<Long> conflict = findOpenThreadId(
                    readJdbc, meta.studentId(), meta.guardianId(), meta.staffUserId(), meta.sectionId());
            if (conflict.isPresent() && conflict.get().longValue() != threadId) {
                throw new IllegalStateException(
                        "An open thread already exists for this student, guardian, staff member, and section.");
            }
        }

        Instant now = complianceGuard.settings().nowInstant();
        audited(ds, staffUserId, () -> {
            JdbcClient.create(ds).sql("""
                    UPDATE dbo.family_message_threads
                    SET status = ?, updated_at = ?
                    WHERE id = ?
                    """)
                    .params(newStatus.dbValue(), utcTimestamp(now), threadId)
                    .update();
            return null;
        });

        return loadThreadSummary(readJdbc, threadId, true).orElseThrow();
    }

    /** Updates optional per-thread staff quiet hours JSON; allowed for thread owner or {@code messaging.manage}. */
    public MessageThreadSummary updateThreadQuietHours(
            DataSource ds, long staffUserId, long threadId, StaffQuietHours quietHours) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireStaffCanAccessThread(ds, staffUserId, threadId);
        String quietJson = serializeQuietHours(quietHours);
        Instant now = complianceGuard.settings().nowInstant();

        audited(ds, staffUserId, () -> {
            JdbcClient.create(ds).sql("""
                    UPDATE dbo.family_message_threads
                    SET staff_quiet_hours_json = ?, updated_at = ?
                    WHERE id = ?
                    """)
                    .params(nullableText(quietJson), utcTimestamp(now), threadId)
                    .update();
            return null;
        });

        return loadThreadSummary(JdbcClient.create(ds), threadId, true).orElseThrow();
    }

    /** Lists threads visible in the staff console (own threads, plus managed school threads when requested). */
    public List<MessageThreadSummary> listStaffThreads(
            DataSource ds, long staffUserId, ThreadInboxFilter filter) {
        Objects.requireNonNull(ds, "ds");
        ThreadInboxFilter effective = filter == null ? ThreadInboxFilter.defaults() : filter;
        MessagingPermissions perms = accessService.staffPermissions(ds, staffUserId);
        if (!perms.canUse() && !perms.canManage()) {
            throw new MessagingAccessDeniedException("Requires messaging.use or messaging.manage permission.");
        }

        int limit = Math.max(1, Math.min(effective.limit() <= 0 ? 100 : effective.limit(), 500));
        List<Long> managedSchools = effective.includeManagedSchoolThreads()
                ? accessService.managedSchoolIds(ds, staffUserId)
                : List.of();
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT TOP (" + limit + ") ");
        sql.append(THREAD_SUMMARY_SELECT);
        sql.append(" WHERE ");

        if (effective.includeManagedSchoolThreads() && !managedSchools.isEmpty()) {
            sql.append("(t.staff_user_id = ? OR t.school_id IN (")
                    .append(MessagingAccessService.placeholders(managedSchools.size()))
                    .append("))");
            params.add(staffUserId);
            params.addAll(managedSchools);
        } else {
            sql.append("t.staff_user_id = ?");
            params.add(staffUserId);
        }

        if (effective.schoolId() != null) {
            sql.append(" AND t.school_id = ?");
            params.add(effective.schoolId());
        }
        if (effective.sectionId() != null) {
            sql.append(" AND t.section_id = ?");
            params.add(effective.sectionId());
        }
        if (effective.status() != null) {
            sql.append(" AND t.status COLLATE DATABASE_DEFAULT = ?");
            params.add(effective.status().dbValue());
        }
        if (effective.unreadOnly()) {
            sql.append(" ").append("""
                    AND EXISTS (
                        SELECT 1 FROM dbo.family_messages AS um
                        WHERE um.thread_id = t.id
                          AND um.sender_role COLLATE DATABASE_DEFAULT = N'guardian'
                          AND (t.staff_last_read_at IS NULL OR um.created_at > t.staff_last_read_at)
                    )""");
        }
        sql.append(" ORDER BY COALESCE(t.last_message_at, t.created_at) DESC, t.id DESC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapThreadSummary(rs, true))
                .list();
    }

    /** Loads full thread detail for an authorized staff member and optionally advances {@code staff_last_read_at}. */
    public MessageThreadDetail getStaffThreadDetail(
            DataSource ds, long staffUserId, long threadId, boolean markRead) {
        Objects.requireNonNull(ds, "ds");
        MessagingPermissions perms = accessService.requireStaffCanAccessThread(ds, staffUserId, threadId);
        JdbcClient jdbc = JdbcClient.create(ds);

        if (markRead) {
            Instant now = complianceGuard.settings().nowInstant();
            audited(ds, staffUserId, () -> {
                JdbcClient.create(ds).sql("""
                        UPDATE dbo.family_message_threads
                        SET staff_last_read_at = ?, updated_at = ?
                        WHERE id = ? AND staff_user_id = ?
                        """)
                        .params(utcTimestamp(now), utcTimestamp(now), threadId, staffUserId)
                        .update();
                return null;
            });
        }

        MessageThreadSummary summary = loadThreadSummary(jdbc, threadId, true)
                .orElseThrow(() -> new MessagingAccessDeniedException("Thread not found."));
        List<FamilyMessageView> messages = loadMessagesForThread(jdbc, threadId);
        GuardianPrivacyCheck privacy = accessService.checkGuardianPrivacy(ds, summary.studentId(), summary.guardianId());
        boolean canReply = summary.status() == ThreadStatus.OPEN && privacy.allowed();
        String lockReason = resolveLockReason(summary.status(), privacy);
        return new MessageThreadDetail(
                summary, messages, canReply, perms.canManage(), privacy.ferpaAge18Blocked(), lockReason);
    }

    /** Lists threads for a signed-in guardian, excluding custody-restricted links and redacting FERPA-18 previews. */
    public List<MessageThreadSummary> listGuardianThreads(DataSource ds, long guardianUserId) {
        Objects.requireNonNull(ds, "ds");
        GuardianProfile guardian = accessService.requireGuardianProfile(ds, guardianUserId);
        List<MessageThreadSummary> raw = JdbcClient.create(ds)
                .sql("SELECT TOP (200) " + THREAD_SUMMARY_SELECT
                        + " WHERE t.guardian_id = ?"
                        + " ORDER BY COALESCE(t.last_message_at, t.created_at) DESC, t.id DESC")
                .param(guardian.guardianId())
                .query((rs, n) -> mapThreadSummary(rs, false))
                .list();

        List<MessageThreadSummary> filtered = new ArrayList<>(raw.size());
        for (MessageThreadSummary item : raw) {
            GuardianPrivacyCheck privacy = accessService.checkGuardianPrivacy(ds, item.studentId(), item.guardianId());
            if (privacy.custodyBlocked()) {
                continue;
            }
            if (!privacy.allowed() && !privacy.ferpaAge18Blocked()) {
                continue;
            }
            if (privacy.ferpaAge18Blocked()) {
                // Never leak message body previews when locked behind FERPA Age-18 transfer of rights.
                filtered.add(new MessageThreadSummary(
                        item.id(), item.schoolId(), item.schoolName(), item.studentId(), item.studentDisplayName(),
                        item.guardianId(), item.guardianDisplayName(), item.sectionId(), item.sectionLabel(),
                        item.staffUserId(), item.staffDisplayName(), item.subject(), item.status(),
                        item.lastMessageAt(), item.staffLastReadAt(), item.guardianLastReadAt(),
                        0, null, item.guardianLanguage(), false, item.createdAt(), item.updatedAt()));
            } else {
                filtered.add(item);
            }
        }
        return List.copyOf(filtered);
    }

    /**
     * Loads a thread for a signed-in guardian. Blocks custody-restricted links with
     * {@link MessagingPolicyBlockedException}; returns a locked view with zero message bodies when
     * gated by FERPA Age-18 transfer-of-rights so the portal can display the lock banner safely.
     */
    public MessageThreadDetail getGuardianThreadDetail(
            DataSource ds, long guardianUserId, long threadId, boolean markRead) {
        Objects.requireNonNull(ds, "ds");
        GuardianProfile guardian = accessService.requireGuardianProfile(ds, guardianUserId);
        JdbcClient jdbc = JdbcClient.create(ds);

        ThreadMetaRow meta = loadThreadMeta(jdbc, threadId)
                .orElseThrow(() -> new MessagingAccessDeniedException("Thread not found."));
        if (meta.guardianId() != guardian.guardianId()) {
            throw new MessagingAccessDeniedException("You are not authorized to view this thread.");
        }

        GuardianPrivacyCheck privacy = accessService.checkGuardianPrivacy(ds, meta.studentId(), meta.guardianId());
        if (privacy.custodyBlocked()) {
            throw new MessagingPolicyBlockedException(
                    privacy.blockReason(),
                    "Messaging access is restricted for this guardian link.");
        }
        if (!privacy.allowed() && !privacy.ferpaAge18Blocked()) {
            throw new MessagingAccessDeniedException("Guardian is not actively linked to this student.");
        }

        if (privacy.ferpaAge18Blocked()) {
            MessageThreadSummary raw = loadThreadSummary(jdbc, threadId, false).orElseThrow();
            MessageThreadSummary redacted = new MessageThreadSummary(
                    raw.id(), raw.schoolId(), raw.schoolName(), raw.studentId(), raw.studentDisplayName(),
                    raw.guardianId(), raw.guardianDisplayName(), raw.sectionId(), raw.sectionLabel(),
                    raw.staffUserId(), raw.staffDisplayName(), raw.subject(), raw.status(),
                    raw.lastMessageAt(), raw.staffLastReadAt(), raw.guardianLastReadAt(),
                    0, null, raw.guardianLanguage(), false, raw.createdAt(), raw.updatedAt());
            return new MessageThreadDetail(redacted, List.of(), false, false, true, "ferpa_age_18");
        }

        if (markRead) {
            Instant now = complianceGuard.settings().nowInstant();
            audited(ds, guardianUserId, () -> {
                JdbcClient.create(ds).sql("""
                        UPDATE dbo.family_message_threads
                        SET guardian_last_read_at = ?, updated_at = ?
                        WHERE id = ? AND guardian_id = ?
                        """)
                        .params(utcTimestamp(now), utcTimestamp(now), threadId, guardian.guardianId())
                        .update();
                return null;
            });
        }

        MessageThreadSummary summary = loadThreadSummary(jdbc, threadId, false).orElseThrow();
        List<FamilyMessageView> messages = loadMessagesForThread(jdbc, threadId);
        boolean canReply = summary.status() == ThreadStatus.OPEN;
        String lockReason = resolveLockReason(summary.status(), privacy);
        return new MessageThreadDetail(summary, messages, canReply, false, false, lockReason);
    }

    /**
     * Lists deferred quiet-hours message notifications whose {@code deferred_until <= asOf} so the worker
     * can dispatch them once quiet hours end. Re-checks custody, FERPA Age-18, and TCPA SMS opt-outs.
     */
    public List<DeferredNotificationItem> listDueDeferredNotifications(DataSource ds, Instant asOf, int limit) {
        Objects.requireNonNull(ds, "ds");
        Instant effectiveAsOf = asOf == null ? complianceGuard.settings().nowInstant() : asOf;
        int capped = Math.max(1, Math.min(limit <= 0 ? 100 : limit, 500));
        Set<String> activeOptOuts = complianceGuard.optOutService().loadActiveOptOutKeys(ds);

        record RawDeferred(
                long messageId, long threadId, long schoolId, long studentId, long guardianId,
                long staffUserId, SenderRole senderRole, String subject,
                String originalBody, String translatedBody,
                String gEmail, String gMobile, String gHome, String gWork, String gPrefPhone,
                String staffEmail, Instant deferredUntil) {}

        List<RawDeferred> rows = JdbcClient.create(ds)
                .sql("SELECT TOP (" + capped + ") " + """
                        m.id AS message_id, m.thread_id, t.school_id, t.student_id, t.guardian_id,
                        t.staff_user_id, m.sender_role, t.subject,
                        m.original_body, m.translated_body,
                        g.email AS guardian_email, g.phone_mobile, g.phone_home, g.phone_work, g.preferred_phone_kind,
                        su.email AS staff_email, m.deferred_until
                        FROM dbo.family_messages AS m
                        JOIN dbo.family_message_threads AS t ON t.id = m.thread_id
                        JOIN dbo.guardians AS g ON g.id = t.guardian_id
                        JOIN dbo.users AS su ON su.id = t.staff_user_id
                        WHERE m.notify_status COLLATE DATABASE_DEFAULT = N'deferred_quiet_hours'
                          AND m.deferred_until IS NOT NULL
                          AND m.deferred_until <= ?
                        ORDER BY m.deferred_until ASC, m.id ASC
                        """)
                .param(utcTimestamp(effectiveAsOf))
                .query((rs, n) -> {
                    Timestamp defTs = rs.getTimestamp("deferred_until");
                    return new RawDeferred(
                            rs.getLong("message_id"),
                            rs.getLong("thread_id"),
                            rs.getLong("school_id"),
                            rs.getLong("student_id"),
                            rs.getLong("guardian_id"),
                            rs.getLong("staff_user_id"),
                            SenderRole.fromDb(rs.getString("sender_role")),
                            rs.getString("subject"),
                            rs.getString("original_body"),
                            rs.getString("translated_body"),
                            rs.getString("guardian_email"),
                            rs.getString("phone_mobile"),
                            rs.getString("phone_home"),
                            rs.getString("phone_work"),
                            rs.getString("preferred_phone_kind"),
                            rs.getString("staff_email"),
                            defTs == null ? null : fromUtcTimestamp(defTs));
                })
                .list();

        List<DeferredNotificationItem> due = new ArrayList<>(rows.size());
        for (RawDeferred r : rows) {
            GuardianPrivacyCheck privacy = accessService.checkGuardianPrivacy(ds, r.studentId(), r.guardianId());
            if (!privacy.allowed()) {
                markNotificationStatus(ds, null, r.messageId(), MessageNotifyStatus.SUPPRESSED_POLICY, null);
                continue;
            }
            if (r.senderRole() == SenderRole.STAFF) {
                MessagingLanguage lang = preferenceService.resolveGuardianLanguage(ds, r.guardianId(), r.studentId());
                String normEmail = OutreachDestinationNormalizer.normalizeEmail(r.gEmail()).orElse(null);
                String rawPhone = MessagingAccessService.pickPreferredPhone(
                        r.gPrefPhone(), r.gMobile(), r.gHome(), r.gWork());
                String normPhone = OutreachDestinationNormalizer.normalizePhone(rawPhone).orElse(null);
                boolean smsOptedOut = normPhone != null
                        && complianceGuard.optOutService().isOptedOutInSnapshot(activeOptOuts, OutreachChannel.SMS, normPhone);
                due.add(new DeferredNotificationItem(
                        r.messageId(), r.threadId(), r.schoolId(), r.studentId(), r.guardianId(),
                        r.staffUserId(), r.senderRole(), r.subject(), r.originalBody(), r.translatedBody(),
                        lang, normEmail, normPhone, smsOptedOut, r.deferredUntil()));
            } else {
                String normStaffEmail = OutreachDestinationNormalizer.normalizeEmail(r.staffEmail()).orElse(null);
                due.add(new DeferredNotificationItem(
                        r.messageId(), r.threadId(), r.schoolId(), r.studentId(), r.guardianId(),
                        r.staffUserId(), r.senderRole(), r.subject(), r.originalBody(), r.translatedBody(),
                        MessagingLanguage.EN, normStaffEmail, null, false, r.deferredUntil()));
            }
        }
        return List.copyOf(due);
    }

    /** Updates {@code dbo.family_messages.notify_status} and optional {@code deferred_until} inside an audited tx. */
    public void markNotificationStatus(
            DataSource ds, Long actorUserId, long messageId, MessageNotifyStatus newStatus, Instant deferredUntil) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(newStatus, "newStatus");
        audited(ds, actorUserId, () -> {
            JdbcClient.create(ds).sql("""
                    UPDATE dbo.family_messages
                    SET notify_status = ?, deferred_until = ?
                    WHERE id = ?
                    """)
                    .params(
                            newStatus.dbValue(),
                            deferredUntil == null ? new SqlParameterValue(Types.TIMESTAMP, null) : utcTimestamp(deferredUntil),
                            messageId)
                    .update();
            return null;
        });
    }

    // ---- Package-Private Helpers (Unit Testable) -------------------------------------------------------

    TranslationResult attemptTranslation(
            String originalBody, MessagingLanguage sourceLang, MessagingLanguage targetLang) {
        if (!translationEnabled || !translator.isZdrVerified() || sourceLang == targetLang) {
            return TranslationResult.notTranslated();
        }
        try {
            TranslationResult result = translator.translate(
                    new TranslationRequest(originalBody, sourceLang, targetLang));
            if (result == null || !result.translated() || result.translatedText() == null
                    || result.translatedText().isBlank()) {
                return TranslationResult.notTranslated();
            }
            return result;
        } catch (RuntimeException ex) {
            log.warn("ZDR family message translation failed; preserving original message untranslated", ex);
            return TranslationResult.notTranslated();
        }
    }

    static OutreachSettings effectiveSettingsForQuietHours(OutreachSettings base, String staffQuietHoursJson) {
        if (staffQuietHoursJson == null || staffQuietHoursJson.isBlank()) {
            return base;
        }
        try {
            Map<String, Object> map = JSON.readValue(staffQuietHoursJson, MAP_TYPE);
            Object startObj = map.get("start");
            Object endObj = map.get("end");
            if (startObj == null || endObj == null) {
                return base;
            }
            LocalTime start = LocalTime.parse(startObj.toString().trim());
            LocalTime end = LocalTime.parse(endObj.toString().trim());
            Object tzObj = map.get("timeZone");
            ZoneId zone = (tzObj == null || tzObj.toString().isBlank())
                    ? base.zone()
                    : ZoneId.of(tzObj.toString().trim());
            return new OutreachSettings(base.clock().withZone(zone), zone, start, end);
        } catch (RuntimeException malformed) {
            return base;
        }
    }

    static String serializeQuietHours(StaffQuietHours quietHours) {
        if (quietHours == null) {
            return null;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("start", quietHours.start().toString());
        payload.put("end", quietHours.end().toString());
        payload.put("timeZone", quietHours.timeZone());
        return JSON.writeValueAsString(payload);
    }

    // ---- Internal Persistence & Queries ----------------------------------------------------------------

    private record NotifyDecision(MessageNotifyStatus status, Instant deferredUntil) {}

    private record ThreadMetaRow(
            long id, long schoolId, long studentId, long guardianId, Long sectionId,
            long staffUserId, ThreadStatus status, String staffQuietHoursJson) {}

    private NotifyDecision evaluateGuardianNotification(
            DataSource ds, long studentId, long guardianId, Instant now) {
        FamilyDigestPreference pref = preferenceService.getEffectivePreference(ds, guardianId, studentId);
        if (pref.deliveryChannel() == DigestDeliveryChannel.PORTAL_ONLY) {
            return new NotifyDecision(MessageNotifyStatus.PORTAL_ONLY, null);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record GuardianContactRow(
                String email, String phoneMobile, String phoneHome, String phoneWork,
                String preferredPhoneKind, String flagsJson) {}
        Optional<GuardianContactRow> contactOpt = jdbc.sql("""
                        SELECT g.email, g.phone_mobile, g.phone_home, g.phone_work, g.preferred_phone_kind,
                               sg.flags_json
                        FROM dbo.guardians AS g
                        JOIN dbo.student_guardians AS sg
                          ON sg.guardian_id = g.id AND sg.student_id = ? AND sg.ended_at IS NULL
                        WHERE g.id = ?
                        """)
                .params(studentId, guardianId)
                .query((rs, n) -> new GuardianContactRow(
                        rs.getString("email"),
                        rs.getString("phone_mobile"),
                        rs.getString("phone_home"),
                        rs.getString("phone_work"),
                        rs.getString("preferred_phone_kind"),
                        rs.getString("flags_json")))
                .optional();
        if (contactOpt.isEmpty()) {
            return new NotifyDecision(MessageNotifyStatus.SUPPRESSED_POLICY, null);
        }
        GuardianContactRow contact = contactOpt.get();

        String normEmail = OutreachDestinationNormalizer.normalizeEmail(contact.email()).orElse(null);
        boolean emailOptedOut = normEmail != null && (
                OutreachComplianceGuard.hasLinkChannelOptOut(contact.flagsJson(), OutreachChannel.EMAIL)
                        || complianceGuard.optOutService().isOptedOut(ds, OutreachChannel.EMAIL, normEmail));
        boolean emailDeliverable = normEmail != null && !emailOptedOut;

        String rawPhone = MessagingAccessService.pickPreferredPhone(
                contact.preferredPhoneKind(), contact.phoneMobile(), contact.phoneHome(), contact.phoneWork());
        String normPhone = OutreachDestinationNormalizer.normalizePhone(rawPhone).orElse(null);
        boolean smsRequested = pref.deliveryChannel() == DigestDeliveryChannel.EMAIL_AND_SMS;
        boolean smsOptedOut = normPhone != null && (
                OutreachComplianceGuard.hasLinkChannelOptOut(contact.flagsJson(), OutreachChannel.SMS)
                        || complianceGuard.optOutService().isOptedOut(ds, OutreachChannel.SMS, normPhone));
        boolean smsDeliverable = smsRequested && normPhone != null && !smsOptedOut;

        if (!emailDeliverable && !smsDeliverable) {
            if (emailOptedOut || (smsRequested && smsOptedOut)) {
                return new NotifyDecision(MessageNotifyStatus.SUPPRESSED_OPT_OUT, null);
            }
            return new NotifyDecision(MessageNotifyStatus.PORTAL_ONLY, null);
        }

        OutreachSettings settings = complianceGuard.settings();
        if (settings.isQuietHours(now)) {
            return new NotifyDecision(MessageNotifyStatus.DEFERRED_QUIET_HOURS, settings.nextAllowedInstant(now));
        }
        return new NotifyDecision(MessageNotifyStatus.PENDING, null);
    }

    private NotifyDecision evaluateStaffNotification(String staffQuietHoursJson, Instant now) {
        OutreachSettings effective = effectiveSettingsForQuietHours(complianceGuard.settings(), staffQuietHoursJson);
        if (effective.isQuietHours(now)) {
            return new NotifyDecision(MessageNotifyStatus.DEFERRED_QUIET_HOURS, effective.nextAllowedInstant(now));
        }
        return new NotifyDecision(MessageNotifyStatus.PENDING, null);
    }

    private void enforceGuardianPrivacy(DataSource ds, long studentId, long guardianId) {
        GuardianPrivacyCheck privacy = accessService.checkGuardianPrivacy(ds, studentId, guardianId);
        if (!privacy.allowed()) {
            if (privacy.ferpaAge18Blocked()) {
                throw new MessagingPolicyBlockedException(
                        "ferpa_age_18",
                        "Guardian messaging is blocked under FERPA Age-18 transfer of rights without an active consent waiver.");
            }
            throw new MessagingPolicyBlockedException(
                    privacy.blockReason() == null ? "privacy_blocked" : privacy.blockReason(),
                    "Messaging is blocked by guardian custody, notification, or link status policy.");
        }
    }

    private static void ensureThreadOpen(ThreadStatus status) {
        if (status == ThreadStatus.LOCKED) {
            throw new MessagingPolicyBlockedException("thread_locked", "This message thread is locked.");
        }
        if (status == ThreadStatus.ARCHIVED) {
            throw new MessagingPolicyBlockedException("thread_archived", "This message thread is archived.");
        }
    }

    private static String resolveLockReason(ThreadStatus status, GuardianPrivacyCheck privacy) {
        if (privacy.ferpaAge18Blocked()) {
            return "ferpa_age_18";
        }
        if (privacy.custodyBlocked()) {
            return privacy.blockReason();
        }
        if (status == ThreadStatus.LOCKED) {
            return "thread_locked";
        }
        if (status == ThreadStatus.ARCHIVED) {
            return "thread_archived";
        }
        return null;
    }

    private static Optional<Long> findOpenThreadId(
            JdbcClient jdbc, long studentId, long guardianId, long staffUserId, Long sectionId) {
        if (sectionId == null) {
            return jdbc.sql("""
                            SELECT id
                            FROM dbo.family_message_threads
                            WHERE student_id = ?
                              AND guardian_id = ?
                              AND staff_user_id = ?
                              AND section_id IS NULL
                              AND status COLLATE DATABASE_DEFAULT = N'open'
                            """)
                    .params(studentId, guardianId, staffUserId)
                    .query(Long.class)
                    .optional();
        }
        return jdbc.sql("""
                        SELECT id
                        FROM dbo.family_message_threads
                        WHERE student_id = ?
                          AND guardian_id = ?
                          AND staff_user_id = ?
                          AND section_id = ?
                          AND status COLLATE DATABASE_DEFAULT = N'open'
                        """)
                .params(studentId, guardianId, staffUserId, sectionId)
                .query(Long.class)
                .optional();
    }

    private static long insertMessageRow(
            JdbcClient jdbc,
            long threadId,
            SenderRole senderRole,
            long senderUserId,
            MessagingLanguage originalLanguage,
            String originalBody,
            TranslationResult translation,
            NotifyDecision notify,
            Instant createdAt) {
        boolean hasTranslation = translation != null && translation.translated();
        return jdbc.sql("""
                INSERT INTO dbo.family_messages
                    (thread_id, sender_role, sender_user_id, original_language, original_body,
                     translated_language, translated_body, translation_provider,
                     notify_status, deferred_until, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(
                        threadId,
                        senderRole.dbValue(),
                        senderUserId,
                        originalLanguage.code(),
                        originalBody,
                        nullableText(hasTranslation ? translation.targetLanguage().code() : null),
                        nullableText(hasTranslation ? translation.translatedText() : null),
                        hasTranslation ? translation.provider().dbValue() : TranslationProvider.NONE.dbValue(),
                        notify.status().dbValue(),
                        notify.deferredUntil() == null
                                ? new SqlParameterValue(Types.TIMESTAMP, null)
                                : utcTimestamp(notify.deferredUntil()),
                        utcTimestamp(createdAt))
                .query(Long.class)
                .single();
    }

    private static Optional<ThreadMetaRow> loadThreadMeta(JdbcClient jdbc, long threadId) {
        return jdbc.sql("""
                        SELECT id, school_id, student_id, guardian_id, section_id,
                               staff_user_id, status, staff_quiet_hours_json
                        FROM dbo.family_message_threads
                        WHERE id = ?
                        """)
                .param(threadId)
                .query((rs, n) -> {
                    long secRaw = rs.getLong("section_id");
                    Long secId = rs.wasNull() ? null : secRaw;
                    return new ThreadMetaRow(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            rs.getLong("student_id"),
                            rs.getLong("guardian_id"),
                            secId,
                            rs.getLong("staff_user_id"),
                            ThreadStatus.fromDb(rs.getString("status")),
                            rs.getString("staff_quiet_hours_json"));
                })
                .optional();
    }

    private static final String THREAD_SUMMARY_SELECT = """
            t.id, t.school_id, sc.name AS school_name,
            t.student_id, s.first_name AS st_first, s.last_name AS st_last, s.preferred_first_name AS st_pref,
            t.guardian_id, g.first_name AS g_first, g.last_name AS g_last,
            t.section_id, c.course_code, c.title AS course_title, sec.section_number,
            t.staff_user_id, su.display_name AS staff_display_name,
            t.subject, t.status, t.last_message_at, t.staff_last_read_at, t.guardian_last_read_at,
            t.created_at, t.updated_at,
            COALESCE(fdp_s.preferred_language COLLATE DATABASE_DEFAULT,
                     fdp_h.preferred_language COLLATE DATABASE_DEFAULT,
                     g.preferred_language COLLATE DATABASE_DEFAULT) AS guardian_lang,
            (SELECT COUNT(*)
             FROM dbo.family_messages AS ms
             WHERE ms.thread_id = t.id
               AND ms.sender_role COLLATE DATABASE_DEFAULT = N'guardian'
               AND (t.staff_last_read_at IS NULL OR ms.created_at > t.staff_last_read_at)) AS staff_unread_count,
            (SELECT COUNT(*)
             FROM dbo.family_messages AS mg
             WHERE mg.thread_id = t.id
               AND mg.sender_role COLLATE DATABASE_DEFAULT = N'staff'
               AND (t.guardian_last_read_at IS NULL OR mg.created_at > t.guardian_last_read_at)) AS guardian_unread_count,
            (SELECT TOP (1) LEFT(lm.original_body, 140)
             FROM dbo.family_messages AS lm
             WHERE lm.thread_id = t.id
             ORDER BY lm.created_at DESC, lm.id DESC) AS last_preview,
            CASE WHEN EXISTS (
                SELECT 1 FROM dbo.family_messages AS dm
                WHERE dm.thread_id = t.id
                  AND dm.notify_status COLLATE DATABASE_DEFAULT = N'deferred_quiet_hours'
            ) THEN 1 ELSE 0 END AS has_deferred
            FROM dbo.family_message_threads AS t
            JOIN dbo.schools AS sc ON sc.id = t.school_id
            JOIN dbo.students AS s ON s.id = t.student_id
            JOIN dbo.guardians AS g ON g.id = t.guardian_id
            JOIN dbo.users AS su ON su.id = t.staff_user_id
            LEFT JOIN dbo.sections AS sec ON sec.id = t.section_id
            LEFT JOIN dbo.courses AS c ON c.id = sec.course_id
            LEFT JOIN dbo.family_digest_preferences AS fdp_s
              ON fdp_s.guardian_id = t.guardian_id AND fdp_s.student_id = t.student_id
            LEFT JOIN dbo.family_digest_preferences AS fdp_h
              ON fdp_h.guardian_id = t.guardian_id AND fdp_h.student_id IS NULL""";

    private static Optional<MessageThreadSummary> loadThreadSummary(
            JdbcClient jdbc, long threadId, boolean staffPerspective) {
        return jdbc.sql("SELECT " + THREAD_SUMMARY_SELECT + " WHERE t.id = ?")
                .param(threadId)
                .query((rs, n) -> mapThreadSummary(rs, staffPerspective))
                .optional();
    }

    private static MessageThreadSummary mapThreadSummary(ResultSet rs, boolean staffPerspective) throws SQLException {
        long id = rs.getLong("id");
        long schoolId = rs.getLong("school_id");
        String schoolName = rs.getString("school_name");
        long studentId = rs.getLong("student_id");
        String stPref = MessagingAccessService.cleanToNull(rs.getString("st_pref"));
        String stFirst = stPref != null ? stPref : rs.getString("st_first");
        String studentName = MessagingAccessService.formatName(stFirst, rs.getString("st_last"), "Student");
        long guardianId = rs.getLong("guardian_id");
        String guardianName = MessagingAccessService.formatName(
                rs.getString("g_first"), rs.getString("g_last"), "Guardian");
        long secRaw = rs.getLong("section_id");
        Long sectionId = rs.wasNull() ? null : secRaw;
        String sectionLabel = MessagingAccessService.formatSectionLabel(
                rs.getString("course_code"), rs.getString("course_title"), rs.getString("section_number"));
        long staffUserId = rs.getLong("staff_user_id");
        String staffName = rs.getString("staff_display_name");
        String subject = rs.getString("subject");
        ThreadStatus status = ThreadStatus.fromDb(rs.getString("status"));
        Instant lastMessageAt = fromUtcTimestamp(rs.getTimestamp("last_message_at"));
        Instant staffLastReadAt = fromUtcTimestamp(rs.getTimestamp("staff_last_read_at"));
        Instant guardianLastReadAt = fromUtcTimestamp(rs.getTimestamp("guardian_last_read_at"));
        int unread = staffPerspective ? rs.getInt("staff_unread_count") : rs.getInt("guardian_unread_count");
        String preview = rs.getString("last_preview");
        MessagingLanguage guardianLang = MessagingLanguage.fromCodeOrDefault(rs.getString("guardian_lang"));
        boolean hasDeferred = rs.getInt("has_deferred") == 1;
        Instant createdAt = fromUtcTimestamp(rs.getTimestamp("created_at"));
        Instant updatedAt = fromUtcTimestamp(rs.getTimestamp("updated_at"));
        return new MessageThreadSummary(
                id, schoolId, schoolName, studentId, studentName, guardianId, guardianName,
                sectionId, sectionLabel, staffUserId, staffName, subject, status,
                lastMessageAt, staffLastReadAt, guardianLastReadAt, unread, preview,
                guardianLang, hasDeferred, createdAt, updatedAt);
    }

    private static List<FamilyMessageView> loadMessagesForThread(JdbcClient jdbc, long threadId) {
        return jdbc.sql("""
                        SELECT m.id, m.thread_id, m.sender_role, m.sender_user_id,
                               COALESCE(u.display_name COLLATE DATABASE_DEFAULT,
                                        CONCAT(g.first_name, N' ', g.last_name) COLLATE DATABASE_DEFAULT,
                                        N'Family (SMS)') AS sender_name,
                               m.original_language, m.original_body,
                               m.translated_language, m.translated_body, m.translation_provider,
                               m.notify_status, m.deferred_until, m.created_at
                        FROM dbo.family_messages AS m
                        LEFT JOIN dbo.users AS u ON u.id = m.sender_user_id
                        LEFT JOIN dbo.family_message_threads AS t ON t.id = m.thread_id
                        LEFT JOIN dbo.guardians AS g ON g.id = t.guardian_id
                        WHERE m.thread_id = ?
                        ORDER BY m.created_at ASC, m.id ASC
                        """)
                .param(threadId)
                .query((rs, n) -> mapMessageRow(rs))
                .list();
    }

    private static Optional<FamilyMessageView> loadMessageById(JdbcClient jdbc, long messageId) {
        return jdbc.sql("""
                        SELECT m.id, m.thread_id, m.sender_role, m.sender_user_id,
                               COALESCE(u.display_name COLLATE DATABASE_DEFAULT,
                                        CONCAT(g.first_name, N' ', g.last_name) COLLATE DATABASE_DEFAULT,
                                        N'Family (SMS)') AS sender_name,
                               m.original_language, m.original_body,
                               m.translated_language, m.translated_body, m.translation_provider,
                               m.notify_status, m.deferred_until, m.created_at
                        FROM dbo.family_messages AS m
                        LEFT JOIN dbo.users AS u ON u.id = m.sender_user_id
                        LEFT JOIN dbo.family_message_threads AS t ON t.id = m.thread_id
                        LEFT JOIN dbo.guardians AS g ON g.id = t.guardian_id
                        WHERE m.id = ?
                        """)
                .param(messageId)
                .query((rs, n) -> mapMessageRow(rs))
                .optional();
    }

    private static FamilyMessageView mapMessageRow(ResultSet rs) throws SQLException {
        long senderIdRaw = rs.getLong("sender_user_id");
        long senderUserId = rs.wasNull() ? 0L : senderIdRaw;
        return new FamilyMessageView(
                rs.getLong("id"),
                rs.getLong("thread_id"),
                SenderRole.fromDb(rs.getString("sender_role")),
                senderUserId,
                rs.getString("sender_name"),
                MessagingLanguage.fromCodeOrDefault(rs.getString("original_language")),
                rs.getString("original_body"),
                MessagingLanguage.parseNullable(rs.getString("translated_language")),
                rs.getString("translated_body"),
                TranslationProvider.fromDb(rs.getString("translation_provider")),
                MessageNotifyStatus.fromDb(rs.getString("notify_status")),
                fromUtcTimestamp(rs.getTimestamp("deferred_until")),
                fromUtcTimestamp(rs.getTimestamp("created_at")));
    }

    private static String validateSubject(String raw) {
        String clean = MessagingAccessService.cleanToNull(raw);
        if (clean == null) {
            throw new IllegalArgumentException("Message subject is required.");
        }
        if (clean.length() > MAX_SUBJECT_LENGTH) {
            throw new IllegalArgumentException("Message subject cannot exceed " + MAX_SUBJECT_LENGTH + " characters.");
        }
        return clean;
    }

    private static String validateBody(String raw) {
        String clean = MessagingAccessService.cleanToNull(raw);
        if (clean == null) {
            throw new IllegalArgumentException("Message body is required.");
        }
        if (clean.length() > MAX_BODY_LENGTH) {
            throw new IllegalArgumentException("Message body cannot exceed " + MAX_BODY_LENGTH + " characters.");
        }
        return clean;
    }

    private static Object nullableBigint(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    static Timestamp utcTimestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    static Instant fromUtcTimestamp(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    private static <T> T audited(DataSource ds, Long actorUserId, Supplier<T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> audited(ds, actorUserId, work));
        }
        if (actorUserId == null || actorUserId <= 0) {
            return work.get();
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, c -> work.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting messaging audit actor", null, e);
        }
    }
}
