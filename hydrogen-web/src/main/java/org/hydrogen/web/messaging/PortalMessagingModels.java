package org.hydrogen.web.messaging;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.hydrogen.domain.messaging.MessagingModels.DigestDeliveryChannel;
import org.hydrogen.domain.messaging.MessagingModels.FamilyDigestPreference;
import org.hydrogen.domain.messaging.MessagingModels.FamilyMessageView;
import org.hydrogen.domain.messaging.MessagingModels.MessageNotifyStatus;
import org.hydrogen.domain.messaging.MessagingModels.MessageThreadSummary;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.SenderRole;
import org.hydrogen.domain.messaging.MessagingModels.ThreadStatus;
import org.hydrogen.domain.messaging.MessagingModels.TranslationProvider;
import org.hydrogen.domain.outreach.OutreachSettings;

/**
 * Immutable view models and pure JTE formatting helpers for the Family Portal Messaging Inbox,
 * Threaded Conversation, and Weekly Digest Preferences screens ({@code /portal/messages},
 * {@code /portal/digest-preferences}).
 */
public final class PortalMessagingModels {

    private static final DateTimeFormatter DATETIME_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a", Locale.US);
    private static final DateTimeFormatter SHORT_DATETIME_FMT =
            DateTimeFormatter.ofPattern("MMM d · h:mm a", Locale.US);
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    private PortalMessagingModels() {}

    /** Top-of-page summary counts for {@code GET /portal/messages}. */
    public record PortalInboxStats(
            int totalThreads,
            int openThreads,
            int unreadMessages,
            int eligibleChildrenCount,
            int lockedChildrenCount) {}

    /** Filter option for one FERPA-eligible linked child in the family inbox. */
    public record PortalChildOption(
            long studentId,
            String displayName,
            String gradeLevel,
            String schoolName) {}

    /** District quiet-hours status displayed in the family inbox and thread conversation. */
    public record PortalQuietHoursNotice(
            boolean currentlyQuietHours,
            String windowLabel,
            String timeZoneLabel,
            String nextAllowedLabel) {}

    /** Privacy-safe row view for one conversation in the family portal inbox. */
    public record PortalThreadRowView(
            long threadId,
            long studentId,
            String studentDisplayName,
            String schoolName,
            String sectionLabel,
            String staffDisplayName,
            String subject,
            ThreadStatus status,
            String statusLabel,
            String statusTagClass,
            int unreadCount,
            String lastMessagePreview,
            String lastActivityLabel,
            MessagingLanguage guardianLanguage,
            boolean hasDeferredNotification,
            String threadHref) {}

    /** View model for one message entry inside {@code portal_thread.jte}. */
    public record PortalMessageEntryView(
            long messageId,
            SenderRole senderRole,
            String senderDisplayName,
            MessagingLanguage originalLanguage,
            String originalBody,
            MessagingLanguage translatedLanguage,
            String translatedBody,
            TranslationProvider translationProvider,
            boolean hasTranslation,
            MessageNotifyStatus notifyStatus,
            String notifyStatusLabel,
            String notifyStatusTagClass,
            String deferredUntilLabel,
            String createdAtLabel) {}

    /** Summary row for one linked child on {@code /portal/digest-preferences}. */
    public record DigestStudentSummary(
            long studentId,
            String displayName,
            String gradeLevel,
            String schoolName,
            boolean hasStudentOverride,
            FamilyDigestPreference effectivePreference) {}

    // ---- Builders --------------------------------------------------------------------------------------

    public static PortalQuietHoursNotice buildQuietHoursNotice(OutreachSettings settings) {
        OutreachSettings effective = settings == null ? OutreachSettings.defaults() : settings;
        Instant now = effective.nowInstant();
        boolean active = effective.isQuietHours(now);
        String windowLabel = formatLocalTime(effective.quietStart()) + " – " + formatLocalTime(effective.quietEnd());
        String nextAllowedLabel = active ? formatShortDateTime(effective.nextAllowedInstant(now), effective.zone()) : null;
        return new PortalQuietHoursNotice(active, windowLabel, effective.zone().getId(), nextAllowedLabel);
    }

    public static PortalThreadRowView toThreadRow(MessageThreadSummary summary, ZoneId zone) {
        Instant activity = summary.lastMessageAt() != null ? summary.lastMessageAt() : summary.createdAt();
        return new PortalThreadRowView(
                summary.id(),
                summary.studentId(),
                summary.studentDisplayName(),
                summary.schoolName(),
                summary.sectionLabel() == null ? "" : summary.sectionLabel(),
                summary.staffDisplayName(),
                summary.subject(),
                summary.status(),
                threadStatusLabel(summary.status()),
                threadStatusTagClass(summary.status()),
                summary.unreadCount(),
                summary.lastMessagePreview(),
                formatShortDateTime(activity, zone),
                summary.guardianLanguage() == null ? MessagingLanguage.EN : summary.guardianLanguage(),
                summary.hasDeferredNotification(),
                "/portal/messages/" + summary.id());
    }

    public static PortalMessageEntryView toMessageEntry(FamilyMessageView msg, ZoneId zone) {
        String deferredLabel = (msg.notifyStatus() == MessageNotifyStatus.DEFERRED_QUIET_HOURS
                        && msg.deferredUntil() != null)
                ? formatShortDateTime(msg.deferredUntil(), zone)
                : null;
        return new PortalMessageEntryView(
                msg.id(),
                msg.senderRole(),
                msg.senderDisplayName(),
                msg.originalLanguage() == null ? MessagingLanguage.EN : msg.originalLanguage(),
                msg.originalBody(),
                msg.translatedLanguage(),
                msg.translatedBody(),
                msg.translationProvider() == null ? TranslationProvider.NONE : msg.translationProvider(),
                msg.hasTranslation(),
                msg.notifyStatus() == null ? MessageNotifyStatus.PENDING : msg.notifyStatus(),
                notifyStatusLabel(msg.notifyStatus()),
                notifyStatusTagClass(msg.notifyStatus()),
                deferredLabel,
                formatDateTime(msg.createdAt(), zone));
    }

    // ---- Date, Status & Language Formatting ------------------------------------------------------------

    public static String formatDateTime(Instant instant, ZoneId zone) {
        if (instant == null) {
            return "—";
        }
        ZoneId effectiveZone = zone == null ? OutreachSettings.DEFAULT_ZONE : zone;
        return DATETIME_FMT.format(instant.atZone(effectiveZone));
    }

    public static String formatShortDateTime(Instant instant, ZoneId zone) {
        if (instant == null) {
            return "—";
        }
        ZoneId effectiveZone = zone == null ? OutreachSettings.DEFAULT_ZONE : zone;
        return SHORT_DATETIME_FMT.format(instant.atZone(effectiveZone));
    }

    public static String formatLocalTime(LocalTime time) {
        return time == null ? "—" : TIME_FMT.format(time);
    }

    public static String threadStatusLabel(ThreadStatus status) {
        if (status == null) {
            return "Open";
        }
        return switch (status) {
            case OPEN -> "Open";
            case ARCHIVED -> "Archived";
            case LOCKED -> "Locked";
        };
    }

    public static String threadStatusTagClass(ThreadStatus status) {
        if (status == null) {
            return "msg-tag msg-tag--open";
        }
        return switch (status) {
            case OPEN -> "msg-tag msg-tag--open";
            case ARCHIVED -> "msg-tag msg-tag--archived";
            case LOCKED -> "msg-tag msg-tag--locked";
        };
    }

    public static String notifyStatusLabel(MessageNotifyStatus status) {
        if (status == null) {
            return "Saved in portal";
        }
        return switch (status) {
            case PENDING -> "Alert queued";
            case SENT -> "Alert sent";
            case DEFERRED_QUIET_HOURS -> "Alert queued for after quiet hours";
            case SUPPRESSED_OPT_OUT -> "Portal only (alerts opted out)";
            case SUPPRESSED_POLICY -> "Portal only";
            case PORTAL_ONLY -> "Portal only";
            case FAILED -> "Saved in portal";
        };
    }

    public static String notifyStatusTagClass(MessageNotifyStatus status) {
        if (status == null) {
            return "msg-tag msg-tag--portal";
        }
        return switch (status) {
            case SENT -> "msg-tag msg-tag--sent";
            case DEFERRED_QUIET_HOURS -> "msg-tag msg-tag--deferred";
            case SUPPRESSED_OPT_OUT, SUPPRESSED_POLICY, FAILED -> "msg-tag msg-tag--warn";
            case PENDING, PORTAL_ONLY -> "msg-tag msg-tag--portal";
        };
    }

    public static String languageLabel(MessagingLanguage lang) {
        MessagingLanguage effective = lang == null ? MessagingLanguage.EN : lang;
        return effective.displayName() + " (" + effective.code() + ")";
    }

    public static String textDir(MessagingLanguage lang) {
        return lang != null && lang.isRtl() ? "rtl" : "ltr";
    }

    public static String translationBadgeLabel(TranslationProvider provider, MessagingLanguage targetLanguage) {
        String langPart = targetLanguage == null ? "" : " · " + targetLanguage.displayName();
        if (provider == TranslationProvider.BEDROCK_ZDR) {
            return "Translated (ZDR)" + langPart;
        }
        if (provider == TranslationProvider.PLUGGABLE) {
            return "Translated" + langPart;
        }
        return "Original text";
    }

    public static String deliveryChannelLabel(DigestDeliveryChannel channel) {
        if (channel == null) {
            return "Email";
        }
        return switch (channel) {
            case EMAIL -> "Email";
            case PORTAL_ONLY -> "Portal only (no email or SMS)";
            case EMAIL_AND_SMS -> "Email and SMS text";
        };
    }

    public static String deliveryChannelHint(DigestDeliveryChannel channel) {
        if (channel == null) {
            return "Receive your weekly summary every Friday afternoon by email.";
        }
        return switch (channel) {
            case EMAIL -> "Receive your weekly summary every Friday afternoon by email.";
            case PORTAL_ONLY -> "Skip external emails and texts; check updates whenever you sign in to the Family Portal.";
            case EMAIL_AND_SMS -> "Receive your Friday email plus a concise text summary (respects quiet hours and STOP opt-outs).";
        };
    }

    public static String lockReasonMessage(String lockReason) {
        if (lockReason == null || lockReason.isBlank()) {
            return "Replies are currently paused on this conversation.";
        }
        return switch (lockReason.trim().toLowerCase(Locale.ROOT)) {
            case "ferpa_age_18" ->
                    "FERPA transfers educational rights at age 18. Messages for this student are locked until the student grants adult consent in their Student Portal.";
            case "thread_locked" ->
                    "Your school locked this conversation so new replies cannot be added.";
            case "thread_archived" ->
                    "This conversation has been archived and is read-only.";
            default ->
                    "Replies are currently paused on this conversation.";
        };
    }

    public static String normalizeViewMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "both";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "original" -> "original";
            case "translated" -> "translated";
            default -> "both";
        };
    }
}
