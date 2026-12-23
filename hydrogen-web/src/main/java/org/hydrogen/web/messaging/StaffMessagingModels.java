package org.hydrogen.web.messaging;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.messaging.MessagingModels.DigestHealthSummary;
import org.hydrogen.domain.messaging.MessagingModels.DigestRunChannel;
import org.hydrogen.domain.messaging.MessagingModels.DigestRunStatus;
import org.hydrogen.domain.messaging.MessagingModels.MessageNotifyStatus;
import org.hydrogen.domain.messaging.MessagingModels.MessageThreadSummary;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.SenderRole;
import org.hydrogen.domain.messaging.MessagingModels.ThreadStatus;
import org.hydrogen.domain.messaging.MessagingModels.TranslationProvider;
import org.hydrogen.domain.scheduling.SchedulingClock;

/**
 * View models and JTE formatting helpers for the Staff Two-Way Family Messaging Console ({@code /messages/**}).
 */
public final class StaffMessagingModels {

    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);
    private static final DateTimeFormatter DATETIME_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a", Locale.US);
    private static final DateTimeFormatter SHORT_DATETIME_FMT =
            DateTimeFormatter.ofPattern("MMM d · h:mm a", Locale.US);

    private StaffMessagingModels() {}

    /** Section option for inbox filtering and composer context tagging. */
    public record SectionFilterOption(long id, long schoolId, String label) {}

    /** Top-of-page KPI counts for the staff messaging inbox. */
    public record InboxStats(
            int totalThreads,
            int openThreads,
            int unreadThreads,
            int deferredThreads) {}

    /** Selectable reachable guardian target for the admin weekly digest preview picker. */
    public record DigestPreviewTarget(
            long studentId,
            long guardianId,
            long schoolId,
            String studentName,
            String guardianName,
            String schoolName,
            MessagingLanguage language) {}

    // ---- Date & Time Formatting ------------------------------------------------------------------------

    public static String formatDate(LocalDate date) {
        return date == null ? "—" : DATE_FMT.format(date);
    }

    public static String formatDateTime(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return DATETIME_FMT.format(instant.atZone(SchedulingClock.districtZone()));
    }

    public static String formatShortDateTime(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return SHORT_DATETIME_FMT.format(instant.atZone(SchedulingClock.districtZone()));
    }

    // ---- Thread & Message Formatting -------------------------------------------------------------------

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

    public static String threadRowClass(MessageThreadSummary thread) {
        if (thread == null) {
            return "";
        }
        if (thread.unreadCount() > 0) {
            return "msg-row--unread";
        }
        if (thread.status() == ThreadStatus.LOCKED) {
            return "msg-row--locked";
        }
        return "";
    }

    public static String notifyStatusLabel(MessageNotifyStatus status) {
        if (status == null) {
            return "Pending";
        }
        return switch (status) {
            case PENDING -> "Notification queued";
            case SENT -> "Notification sent";
            case DEFERRED_QUIET_HOURS -> "Deferred for quiet hours";
            case SUPPRESSED_OPT_OUT -> "External alert opted out";
            case SUPPRESSED_POLICY -> "External alert held by policy";
            case PORTAL_ONLY -> "Portal only";
            case FAILED -> "External alert failed";
        };
    }

    public static String notifyStatusTagClass(MessageNotifyStatus status) {
        if (status == null) {
            return "msg-tag msg-tag--portal";
        }
        return switch (status) {
            case SENT -> "msg-tag msg-tag--sent";
            case DEFERRED_QUIET_HOURS -> "msg-tag msg-tag--deferred";
            case SUPPRESSED_OPT_OUT, SUPPRESSED_POLICY, FAILED -> "msg-tag msg-tag--suppressed";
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

    public static String blockReasonLabel(String reasonCode) {
        if (reasonCode == null || reasonCode.isBlank()) {
            return "Contact blocked by student privacy policy";
        }
        return switch (reasonCode.trim().toLowerCase(Locale.ROOT)) {
            case "ferpa_age_18" -> "FERPA Age-18 transfer of rights (no active student waiver)";
            case "custody", "no_contact", "custody_restricted", "restricted_contact" ->
                    "Custody or no-contact restriction";
            default -> "Contact restricted (" + reasonCode + ")";
        };
    }

    // ---- Weekly Digest Health Formatting ---------------------------------------------------------------

    public static String digestStatusLabel(DigestRunStatus status) {
        if (status == null) {
            return "Unknown";
        }
        return switch (status) {
            case SENT -> "Sent";
            case SKIPPED_OPTED_OUT -> "Skipped (opted out)";
            case SUPPRESSED_FERPA_AGE_18 -> "Suppressed (FERPA 18+)";
            case SUPPRESSED_CUSTODY -> "Suppressed (custody)";
            case SUPPRESSED_QUIET_HOURS -> "Deferred (quiet hours)";
            case FAILED -> "Failed";
        };
    }

    public static String digestStatusTagClass(DigestRunStatus status) {
        if (status == null) {
            return "msg-tag";
        }
        return switch (status) {
            case SENT -> "msg-tag msg-tag--sent";
            case SKIPPED_OPTED_OUT -> "msg-tag msg-tag--portal";
            case SUPPRESSED_FERPA_AGE_18, SUPPRESSED_CUSTODY -> "msg-tag msg-tag--suppressed";
            case SUPPRESSED_QUIET_HOURS -> "msg-tag msg-tag--deferred";
            case FAILED -> "msg-tag msg-tag--locked";
        };
    }

    public static String digestChannelLabel(DigestRunChannel channel) {
        if (channel == null) {
            return "Email";
        }
        return switch (channel) {
            case EMAIL -> "Email";
            case SMS -> "SMS";
            case PORTAL_ONLY -> "Portal only";
        };
    }

    public static String shortHash(String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            return "—";
        }
        String clean = sha256.trim();
        return clean.length() > 12 ? clean.substring(0, 12) + "…" : clean;
    }

    public static String schoolNameFor(List<SchoolOption> schools, Long selectedSchoolId) {
        if (schools == null || schools.isEmpty()) {
            return "Assigned schools";
        }
        if (selectedSchoolId != null) {
            for (SchoolOption school : schools) {
                if (school.id() == selectedSchoolId) {
                    return school.name();
                }
            }
        }
        return schools.size() == 1 ? schools.getFirst().name() : "All assigned schools";
    }

    public static boolean isStatus(String statusFilter, String target) {
        return target != null && target.equals(statusFilter);
    }

    public static String unreadTileClass(InboxStats stats) {
        return stats != null && stats.unreadThreads() > 0 ? "msg-fig--indigo" : "msg-fig--neutral";
    }

    public static String deferredTileClass(InboxStats stats) {
        return stats != null && stats.deferredThreads() > 0 ? "msg-fig--warn" : "msg-fig--neutral";
    }

    public static String messageEntryClass(SenderRole senderRole) {
        return senderRole == SenderRole.STAFF ? "msg-entry msg-entry--staff" : "msg-entry msg-entry--guardian";
    }

    public static String messageBodiesClass(boolean hasTranslation) {
        return hasTranslation ? "msg-entry__bodies msg-entry__bodies--dual" : "msg-entry__bodies";
    }

    public static String digestAlertTileClass(DigestHealthSummary health) {
        if (health != null && health.failedCount() > 0) {
            return "msg-fig--danger";
        }
        if (health != null && health.suppressedQuietHoursCount() > 0) {
            return "msg-fig--warn";
        }
        return "msg-fig--accent";
    }
}
