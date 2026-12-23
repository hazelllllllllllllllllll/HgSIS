package org.hydrogen.domain.messaging;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Domain value objects, enums, request/response records, and exceptions for Two-Way Teacher–Family Messaging
 * and Weekly Family Digests ({@code V089}).
 */
public final class MessagingModels {

    private MessagingModels() {}

    // ---- Enums -----------------------------------------------------------------------------------------

    public enum MessagingLanguage {
        EN("en", "English", "ltr"),
        ES("es", "Español", "ltr"),
        AR("ar", "العربية", "rtl"),
        BN("bn", "বাংলা", "ltr");

        private final String code;
        private final String displayName;
        private final String direction;

        MessagingLanguage(String code, String displayName, String direction) {
            this.code = code;
            this.displayName = displayName;
            this.direction = direction;
        }

        public String code() {
            return code;
        }

        public String displayName() {
            return displayName;
        }

        public String direction() {
            return direction;
        }

        public boolean isRtl() {
            return "rtl".equals(direction);
        }

        public static MessagingLanguage fromCode(String raw) {
            MessagingLanguage parsed = parseNullable(raw);
            if (parsed == null) {
                throw new IllegalArgumentException("Unsupported messaging language: " + raw);
            }
            return parsed;
        }

        public static MessagingLanguage fromCodeOrDefault(String raw) {
            MessagingLanguage parsed = parseNullable(raw);
            return parsed == null ? EN : parsed;
        }

        public static MessagingLanguage parseNullable(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            if (normalized.equals("en") || normalized.startsWith("en-") || normalized.startsWith("en_")
                    || normalized.equals("english")) {
                return EN;
            }
            if (normalized.equals("es") || normalized.startsWith("es-") || normalized.startsWith("es_")
                    || normalized.equals("spanish") || normalized.equals("español") || normalized.equals("espanol")) {
                return ES;
            }
            if (normalized.equals("ar") || normalized.startsWith("ar-") || normalized.startsWith("ar_")
                    || normalized.equals("arabic") || normalized.equals("العربية")) {
                return AR;
            }
            if (normalized.equals("bn") || normalized.startsWith("bn-") || normalized.startsWith("bn_")
                    || normalized.equals("bengali") || normalized.equals("bangla") || normalized.equals("বাংলা")) {
                return BN;
            }
            return null;
        }
    }

    public enum ThreadStatus {
        OPEN("open"),
        ARCHIVED("archived"),
        LOCKED("locked");

        private final String dbValue;

        ThreadStatus(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }

        public static ThreadStatus fromDb(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Thread status is required.");
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "open" -> OPEN;
                case "archived" -> ARCHIVED;
                case "locked" -> LOCKED;
                default -> throw new IllegalArgumentException("Unsupported thread status: " + raw);
            };
        }
    }

    public enum SenderRole {
        STAFF("staff"),
        GUARDIAN("guardian");

        private final String dbValue;

        SenderRole(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }

        public static SenderRole fromDb(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Sender role is required.");
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "staff" -> STAFF;
                case "guardian" -> GUARDIAN;
                default -> throw new IllegalArgumentException("Unsupported sender role: " + raw);
            };
        }
    }

    public enum TranslationProvider {
        NONE("none"),
        BEDROCK_ZDR("bedrock_zdr"),
        PLUGGABLE("pluggable");

        private final String dbValue;

        TranslationProvider(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }

        public static TranslationProvider fromDb(String raw) {
            if (raw == null || raw.isBlank()) {
                return NONE;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "none" -> NONE;
                case "bedrock_zdr" -> BEDROCK_ZDR;
                case "pluggable" -> PLUGGABLE;
                default -> throw new IllegalArgumentException("Unsupported translation provider: " + raw);
            };
        }
    }

    public enum MessageNotifyStatus {
        PENDING("pending"),
        SENT("sent"),
        DEFERRED_QUIET_HOURS("deferred_quiet_hours"),
        SUPPRESSED_OPT_OUT("suppressed_opt_out"),
        SUPPRESSED_POLICY("suppressed_policy"),
        PORTAL_ONLY("portal_only"),
        FAILED("failed");

        private final String dbValue;

        MessageNotifyStatus(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }

        public static MessageNotifyStatus fromDb(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Notify status is required.");
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "pending" -> PENDING;
                case "sent" -> SENT;
                case "deferred_quiet_hours" -> DEFERRED_QUIET_HOURS;
                case "suppressed_opt_out" -> SUPPRESSED_OPT_OUT;
                case "suppressed_policy" -> SUPPRESSED_POLICY;
                case "portal_only" -> PORTAL_ONLY;
                case "failed" -> FAILED;
                default -> throw new IllegalArgumentException("Unsupported notify status: " + raw);
            };
        }
    }

    public enum DigestDeliveryChannel {
        EMAIL("email"),
        PORTAL_ONLY("portal_only"),
        EMAIL_AND_SMS("email_and_sms");

        private final String dbValue;

        DigestDeliveryChannel(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }

        public static DigestDeliveryChannel fromDb(String raw) {
            if (raw == null || raw.isBlank()) {
                return EMAIL;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "email" -> EMAIL;
                case "portal_only" -> PORTAL_ONLY;
                case "email_and_sms" -> EMAIL_AND_SMS;
                default -> throw new IllegalArgumentException("Unsupported digest delivery channel: " + raw);
            };
        }
    }

    public enum DigestRunChannel {
        EMAIL("email"),
        SMS("sms"),
        PORTAL_ONLY("portal_only");

        private final String dbValue;

        DigestRunChannel(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }

        public static DigestRunChannel fromDb(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Digest run channel is required.");
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "email" -> EMAIL;
                case "sms" -> SMS;
                case "portal_only" -> PORTAL_ONLY;
                default -> throw new IllegalArgumentException("Unsupported digest run channel: " + raw);
            };
        }
    }

    public enum DigestRunStatus {
        SENT("sent"),
        SKIPPED_OPTED_OUT("skipped_opted_out"),
        SUPPRESSED_FERPA_AGE_18("suppressed_ferpa_age_18"),
        SUPPRESSED_CUSTODY("suppressed_custody"),
        SUPPRESSED_QUIET_HOURS("suppressed_quiet_hours"),
        FAILED("failed");

        private final String dbValue;

        DigestRunStatus(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }

        public static DigestRunStatus fromDb(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Digest run status is required.");
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "sent" -> SENT;
                case "skipped_opted_out" -> SKIPPED_OPTED_OUT;
                case "suppressed_ferpa_age_18" -> SUPPRESSED_FERPA_AGE_18;
                case "suppressed_custody" -> SUPPRESSED_CUSTODY;
                case "suppressed_quiet_hours" -> SUPPRESSED_QUIET_HOURS;
                case "failed" -> FAILED;
                default -> throw new IllegalArgumentException("Unsupported digest run status: " + raw);
            };
        }
    }

    // ---- Exceptions ------------------------------------------------------------------------------------

    /** Thrown when an actor lacks authorization, section reach, or ownership for a messaging action. */
    public static final class MessagingAccessDeniedException extends RuntimeException {
        public MessagingAccessDeniedException(String message) {
            super(message);
        }
    }

    /**
     * Thrown when a messaging action is blocked by a mandatory privacy or lifecycle policy
     * (custody/{@code no_contact}, FERPA Age-18 transfer-of-rights, or locked/archived thread).
     */
    public static final class MessagingPolicyBlockedException extends RuntimeException {
        private final String reasonCode;

        public MessagingPolicyBlockedException(String reasonCode, String message) {
            super(message);
            this.reasonCode = Objects.requireNonNull(reasonCode, "reasonCode");
        }

        public String reasonCode() {
            return reasonCode;
        }
    }

    // ---- Access & Privacy Records ----------------------------------------------------------------------

    public record MessagingPermissions(boolean canUse, boolean canManage, boolean canManageDigests) {
        public static MessagingPermissions none() {
            return new MessagingPermissions(false, false, false);
        }

        public boolean hasAnyAccess() {
            return canUse || canManage || canManageDigests;
        }
    }

    public record StaffQuietHours(LocalTime start, LocalTime end, String timeZone) {
        public StaffQuietHours {
            Objects.requireNonNull(start, "start");
            Objects.requireNonNull(end, "end");
            timeZone = (timeZone == null || timeZone.isBlank()) ? "America/Detroit" : timeZone.trim();
        }
    }

    public record GuardianProfile(
            long guardianId,
            long userId,
            String displayName,
            String email,
            String preferredPhone,
            MessagingLanguage preferredLanguage) {}

    public record GuardianPrivacyCheck(
            boolean allowed,
            String blockReason,
            boolean custodyBlocked,
            boolean ferpaAge18Blocked,
            boolean adultStudent,
            boolean ferpaWaiverActive) {

        public static GuardianPrivacyCheck ok(boolean adultStudent, boolean ferpaWaiverActive) {
            return new GuardianPrivacyCheck(true, null, false, false, adultStudent, ferpaWaiverActive);
        }

        public static GuardianPrivacyCheck blockedCustody(String reason) {
            return new GuardianPrivacyCheck(false, reason, true, false, false, false);
        }

        public static GuardianPrivacyCheck blockedFerpaAge18() {
            return new GuardianPrivacyCheck(false, "ferpa_age_18", false, true, true, false);
        }

        public static GuardianPrivacyCheck blockedUnlinked(String reason) {
            return new GuardianPrivacyCheck(false, reason, false, false, false, false);
        }
    }

    public record ReachableGuardianOption(
            long studentId,
            String studentDisplayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            Long sectionId,
            String sectionLabel,
            long guardianId,
            String guardianDisplayName,
            String relationship,
            MessagingLanguage preferredLanguage,
            boolean contactable,
            String blockReason) {}

    // ---- Thread & Message Records ----------------------------------------------------------------------

    public record MessageThreadSummary(
            long id,
            long schoolId,
            String schoolName,
            long studentId,
            String studentDisplayName,
            long guardianId,
            String guardianDisplayName,
            Long sectionId,
            String sectionLabel,
            long staffUserId,
            String staffDisplayName,
            String subject,
            ThreadStatus status,
            Instant lastMessageAt,
            Instant staffLastReadAt,
            Instant guardianLastReadAt,
            int unreadCount,
            String lastMessagePreview,
            MessagingLanguage guardianLanguage,
            boolean hasDeferredNotification,
            Instant createdAt,
            Instant updatedAt) {}

    public record FamilyMessageView(
            long id,
            long threadId,
            SenderRole senderRole,
            long senderUserId,
            String senderDisplayName,
            MessagingLanguage originalLanguage,
            String originalBody,
            MessagingLanguage translatedLanguage,
            String translatedBody,
            TranslationProvider translationProvider,
            MessageNotifyStatus notifyStatus,
            Instant deferredUntil,
            Instant createdAt) {

        public boolean hasTranslation() {
            return translatedLanguage != null && translatedBody != null && !translatedBody.isBlank();
        }
    }

    public record MessageThreadDetail(
            MessageThreadSummary thread,
            List<FamilyMessageView> messages,
            boolean canReply,
            boolean canManageThread,
            boolean ferpaAge18Locked,
            String lockReason) {

        public MessageThreadDetail {
            Objects.requireNonNull(thread, "thread");
            messages = List.copyOf(Objects.requireNonNull(messages, "messages"));
        }
    }

    public record CreateThreadRequest(
            long studentId,
            long guardianId,
            Long sectionId,
            String subject,
            String body,
            MessagingLanguage originalLanguage,
            StaffQuietHours staffQuietHours) {

        public CreateThreadRequest(
                long studentId,
                long guardianId,
                Long sectionId,
                String subject,
                String body,
                MessagingLanguage originalLanguage) {
            this(studentId, guardianId, sectionId, subject, body, originalLanguage, null);
        }
    }

    public record ReplyMessageRequest(
            long threadId,
            String body,
            MessagingLanguage originalLanguage) {}

    public record ThreadInboxFilter(
            Long schoolId,
            Long sectionId,
            ThreadStatus status,
            boolean unreadOnly,
            boolean includeManagedSchoolThreads,
            int limit) {

        public static ThreadInboxFilter defaults() {
            return new ThreadInboxFilter(null, null, null, false, false, 100);
        }
    }

    public record DeferredNotificationItem(
            long messageId,
            long threadId,
            long schoolId,
            long studentId,
            long guardianId,
            long staffUserId,
            SenderRole senderRole,
            String subject,
            String originalBody,
            String translatedBody,
            MessagingLanguage recipientLanguage,
            String recipientEmail,
            String recipientPhoneE164,
            boolean smsOptedOut,
            Instant deferredUntil) {}

    // ---- Digest Preferences & Weekly Digest Records ----------------------------------------------------

    public record FamilyDigestPreference(
            Long id,
            long guardianId,
            Long studentId,
            boolean enabled,
            DigestDeliveryChannel deliveryChannel,
            MessagingLanguage preferredLanguage,
            boolean includeGrades,
            boolean includeAttendance,
            boolean includeBalances,
            Long updatedByUserId,
            Instant updatedAt) {}

    public record UpsertDigestPreferenceRequest(
            Long studentId,
            boolean enabled,
            DigestDeliveryChannel deliveryChannel,
            MessagingLanguage preferredLanguage,
            boolean includeGrades,
            boolean includeAttendance,
            boolean includeBalances) {}

    public record MissingAssignmentItem(
            long assignmentId,
            String courseCode,
            String courseTitle,
            String title,
            LocalDate dueDate,
            BigDecimal pointsPossible) {}

    public record CourseGradeSnapshot(
            long sectionId,
            String courseCode,
            String courseTitle,
            BigDecimal percentage,
            String letterGrade,
            String gradingPeriodName) {}

    public record WeeklyAttendanceRollup(
            LocalDate weekStart,
            LocalDate weekEnd,
            int daysRecorded,
            int daysPresent,
            int daysTardy,
            int daysHalfDay,
            int daysAbsentExcused,
            int daysAbsentUnexcused) {

        public int totalAbsences() {
            return daysAbsentExcused + daysAbsentUnexcused;
        }
    }

    /**
     * Stigma-free student financial summary for weekly family digests.
     * Contains strictly fee obligations due ({@code V028}) and cafeteria balance ({@code V026}),
     * with zero meal eligibility or waiver labels.
     */
    public record StigmaFreeBalanceSummary(
            BigDecimal feeBalanceDue,
            BigDecimal cafeteriaBalanceDollars,
            boolean hasFeeBalanceDue,
            boolean hasLowOrNegativeCafeteriaBalance) {

        public StigmaFreeBalanceSummary {
            feeBalanceDue = feeBalanceDue == null ? BigDecimal.ZERO : feeBalanceDue;
            cafeteriaBalanceDollars = cafeteriaBalanceDollars == null ? BigDecimal.ZERO : cafeteriaBalanceDollars;
        }

        public boolean hasAnyBalanceAttention() {
            return hasFeeBalanceDue || hasLowOrNegativeCafeteriaBalance;
        }
    }

    public record WeeklyDigestPayload(
            LocalDate weekEndingDate,
            long schoolId,
            String schoolName,
            long studentId,
            String studentDisplayName,
            String gradeLevel,
            long guardianId,
            String guardianDisplayName,
            MessagingLanguage language,
            boolean includeGrades,
            boolean includeAttendance,
            boolean includeBalances,
            List<MissingAssignmentItem> missingAssignments,
            List<CourseGradeSnapshot> courseGrades,
            WeeklyAttendanceRollup attendance,
            StigmaFreeBalanceSummary balances) {

        public WeeklyDigestPayload {
            Objects.requireNonNull(weekEndingDate, "weekEndingDate");
            language = language == null ? MessagingLanguage.EN : language;
            missingAssignments = List.copyOf(Objects.requireNonNull(missingAssignments, "missingAssignments"));
            courseGrades = List.copyOf(Objects.requireNonNull(courseGrades, "courseGrades"));
            Objects.requireNonNull(attendance, "attendance");
            Objects.requireNonNull(balances, "balances");
        }

        public DigestSummaryCounts summaryCounts() {
            return new DigestSummaryCounts(
                    includeGrades ? missingAssignments.size() : 0,
                    includeAttendance ? attendance.totalAbsences() : 0,
                    includeBalances && balances.hasAnyBalanceAttention());
        }
    }

    public record RenderedWeeklyDigest(
            MessagingLanguage language,
            String direction,
            String subject,
            String textBody,
            String htmlBody,
            String smsSummary) {

        public RenderedWeeklyDigest {
            Objects.requireNonNull(language, "language");
            Objects.requireNonNull(direction, "direction");
            Objects.requireNonNull(subject, "subject");
            Objects.requireNonNull(textBody, "textBody");
            Objects.requireNonNull(htmlBody, "htmlBody");
            Objects.requireNonNull(smsSummary, "smsSummary");
        }
    }

    public record DigestSummaryCounts(int missingCount, int absencesCount, boolean hasBalanceDue) {}

    public record DigestRunRecord(
            long id,
            LocalDate weekEndingDate,
            long schoolId,
            String schoolName,
            long studentId,
            long guardianId,
            MessagingLanguage language,
            DigestRunChannel channel,
            String recipientHashSha256,
            DigestRunStatus status,
            DigestSummaryCounts summaryCounts,
            String providerMessageId,
            Instant createdAt) {}

    public record DigestHealthSummary(
            LocalDate weekEndingDate,
            int totalRuns,
            int sentCount,
            int skippedOptedOutCount,
            int suppressedFerpaCount,
            int suppressedCustodyCount,
            int suppressedQuietHoursCount,
            int failedCount,
            List<DigestRunRecord> recentRuns) {

        public DigestHealthSummary {
            recentRuns = List.copyOf(Objects.requireNonNull(recentRuns, "recentRuns"));
        }
    }

    public record DigestDispatchCandidate(
            long schoolId,
            long studentId,
            long guardianId,
            MessagingLanguage language,
            DigestDeliveryChannel deliveryChannel,
            String normalizedEmail,
            String normalizedPhoneE164,
            boolean smsOptedOut,
            boolean emailOptedOut,
            boolean preferenceEnabled,
            boolean custodyBlocked,
            boolean ferpaAge18Blocked,
            WeeklyDigestPayload payload) {}
}
