package org.hydrogen.domain.comms;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Immutable domain models, permission keys, and enumerations for the Unified Communications Hub
 * ({@code V104}: School/Class/Group Feed, Smart 6 PM Daily Digest, Sign-Ups, RSVPs, Polls,
 * Zero-Login Magic-Link Responses, and Contact Hygiene Reachability Radar).
 */
public final class CommsModels {

    private CommsModels() {}

    public static final String PERM_COMMS_POST = "comms.post";
    public static final String PERM_COMMS_MANAGE = "comms.hub_manage";
    public static final String PERM_COMMS_GROUPS_MANAGE = "comms.groups_manage";
    public static final String PERM_COMMS_URGENT_OVERRIDE = "comms.urgent_override";

    public static final Set<String> VALID_POST_KINDS =
            Set.of("announcement", "urgent", "rsvp", "signup", "poll", "form_notice");
    public static final Set<String> VALID_AUDIENCE_KINDS =
            Set.of("district", "school", "grade", "section", "group");
    public static final Set<String> VALID_DELIVERY_MODES =
            Set.of("smart_digest", "instant", "urgent_override");
    public static final Set<String> VALID_GROUP_TYPES =
            Set.of("club", "athletics", "bus", "pto", "staff", "custom");
    public static final Set<String> VALID_ITEM_KINDS =
            Set.of("volunteer_slot", "supply_item", "poll_option");
    public static final Set<String> VALID_RSVP_STATUSES =
            Set.of("attending", "not_attending", "maybe");

    /** Custom communication group (clubs, athletics, bus routes, PTO, staff teams). */
    public record CommsGroupView(
            long id,
            Long schoolId,
            String schoolName,
            String name,
            String slug,
            String groupType,
            String description,
            boolean allowFamilyReplies,
            boolean active,
            int memberCount,
            int moderatorCount,
            Instant createdAt) {

        public String groupTypeLabel() {
            return switch (groupType == null ? "custom" : groupType.toLowerCase(Locale.ROOT)) {
                case "athletics" -> "Athletics";
                case "club" -> "Club & Activity";
                case "bus" -> "Bus Route";
                case "pto" -> "PTO / Booster";
                case "staff" -> "Staff Team";
                default -> "Custom Group";
            };
        }
    }

    /** Single member inside a custom communication group. */
    public record CommsGroupMemberView(
            long id,
            long groupId,
            String memberKind,
            Long userId,
            Long studentId,
            Long guardianId,
            String displayName,
            String secondaryLabel,
            String role,
            Instant createdAt) {}

    /** Detailed group view with current member roster. */
    public record CommsGroupDetail(
            CommsGroupView group,
            List<CommsGroupMemberView> members) {}

    /** Request to create a custom communication group. */
    public record CreateGroupCommand(
            Long schoolId,
            String name,
            String groupType,
            String description,
            boolean allowFamilyReplies) {}

    /** Interactive slot or poll option attached to a post. */
    public record PostItemDraft(
            String itemKind,
            String label,
            String detailText,
            int quantityNeeded) {}

    /** Stored post item with live claimed/vote tally. */
    public record PostItemView(
            long id,
            long postId,
            String itemKind,
            String label,
            String detailText,
            int quantityNeeded,
            int quantityClaimed,
            int sortOrder) {

        public int remaining() {
            return Math.max(0, quantityNeeded - quantityClaimed);
        }

        public boolean isFull() {
            return !"poll_option".equalsIgnoreCase(itemKind) && quantityClaimed >= quantityNeeded;
        }
    }

    /** Request to compose and publish a Communications Hub post. */
    public record PublishPostCommand(
            Long schoolId,
            String postKind,
            String title,
            String bodyText,
            String audienceKind,
            String audienceGrade,
            Long sectionId,
            Long groupId,
            String deliveryMode,
            Set<String> channels,
            boolean pinned,
            boolean triggerTvTakeover,
            Long formTemplateId,
            Instant eventStartsAt,
            String eventLocation,
            Instant responseDueAt,
            List<PostItemDraft> items) {}

    /** Live engagement summary rendered on staff feed cards and post detail screens. */
    public record CommsPostSummary(
            long id,
            Long schoolId,
            String schoolName,
            long authorUserId,
            String authorName,
            String postKind,
            String title,
            String bodyExcerpt,
            String bodyText,
            String audienceKind,
            String audienceLabel,
            String deliveryMode,
            boolean pinned,
            boolean triggerTvTakeover,
            Long tvAlertId,
            Long formTemplateId,
            String formTemplateTitle,
            Instant eventStartsAt,
            String eventLocation,
            Instant responseDueAt,
            String status,
            int recipientCount,
            int readCount,
            int responseCount,
            int rsvpAttendingCount,
            int rsvpMaybeCount,
            int rsvpDeclinedCount,
            Instant publishedAt) {

        public int readPercent() {
            return recipientCount <= 0 ? 0 : Math.min(100, (int) Math.round(readCount * 100.0 / recipientCount));
        }

        public int responsePercent() {
            return recipientCount <= 0 ? 0 : Math.min(100, (int) Math.round(responseCount * 100.0 / recipientCount));
        }

        public int nonResponderCount() {
            return Math.max(0, recipientCount - responseCount);
        }

        public boolean requiresAction() {
            return "rsvp".equals(postKind)
                    || "signup".equals(postKind)
                    || "poll".equals(postKind)
                    || "form_notice".equals(postKind);
        }

        public String postKindLabel() {
            return switch (postKind == null ? "announcement" : postKind.toLowerCase(Locale.ROOT)) {
                case "urgent" -> "Urgent Alert";
                case "rsvp" -> "RSVP Event";
                case "signup" -> "Volunteer & Supply Sign-Up";
                case "poll" -> "Family Poll";
                case "form_notice" -> "Permission Slip / Form";
                default -> "Announcement";
            };
        }

        public String deliveryModeLabel() {
            return switch (deliveryMode == null ? "smart_digest" : deliveryMode.toLowerCase(Locale.ROOT)) {
                case "urgent_override" -> "Urgent Override (Instant)";
                case "instant" -> "Instant Delivery";
                default -> "6 PM Smart Digest";
            };
        }
    }

    /** Individual guardian response row visible to staff on the post detail screen. */
    public record PostResponseRow(
            long id,
            long guardianId,
            String guardianName,
            Long studentId,
            String studentName,
            Long itemId,
            String itemLabel,
            String responseKind,
            String rsvpStatus,
            int quantityClaimed,
            String note,
            String respondedVia,
            Instant updatedAt) {}

    /** Recipient row showing read, digest, and response status for staff tracking and nudging. */
    public record PostRecipientStatusRow(
            long recipientId,
            long guardianId,
            String guardianName,
            Long studentId,
            String studentName,
            String deliveryModeEffective,
            Instant readAt,
            boolean responded,
            Instant nudgedAt) {}

    /** Full post detail view for staff. */
    public record CommsPostDetail(
            CommsPostSummary summary,
            List<PostItemView> items,
            List<PostResponseRow> responses,
            List<PostRecipientStatusRow> recipients) {}

    /** Result of publishing a post (including any issued sample magic tokens for delivery/testing). */
    public record PublishPostResult(
            long postId,
            int recipientCount,
            int excludedRestrictedGuardians,
            int smsOptOutSkipped,
            Long tvAlertId,
            List<IssuedMagicToken> issuedTokens) {}

    /** One-time raw magic-link token returned immediately after creation for dispatch. */
    public record IssuedMagicToken(
            long recipientId,
            long guardianId,
            Long studentId,
            String rawToken) {}

    /** Result of nudging non-responders on a post. */
    public record NudgeResult(
            long postId,
            int nudgedCount,
            int skippedCooldownCount,
            int alreadyRespondedCount) {}

    /** Family portal feed card with the guardian's own action/response state. */
    public record FamilyFeedPostView(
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
            boolean urgent,
            Long formTemplateId,
            String formTemplateTitle,
            Instant eventStartsAt,
            String eventLocation,
            Instant responseDueAt,
            Instant publishedAt,
            Instant readAt,
            boolean actionNeeded,
            String myRsvpStatus,
            Long myPollItemId,
            Set<Long> myClaimedItemIds,
            List<PostItemView> items,
            String studentFirstName) {

        public String postKindLabel() {
            return switch (postKind == null ? "announcement" : postKind.toLowerCase(Locale.ROOT)) {
                case "urgent" -> "Urgent Alert";
                case "rsvp" -> "RSVP Event";
                case "signup" -> "Volunteer & Supply Sign-Up";
                case "poll" -> "Family Poll";
                case "form_notice" -> "Permission Slip / Form";
                default -> "Announcement";
            };
        }
    }

    /** Per-guardian Smart Daily Digest vs. Instant notification preference. */
    public record GuardianDeliveryPrefs(
            long guardianId,
            String postDeliveryMode,
            int digestHourLocal,
            boolean preferEmail,
            boolean preferSms) {

        public static GuardianDeliveryPrefs defaults(long guardianId) {
            return new GuardianDeliveryPrefs(guardianId, "smart_digest", 18, true, true);
        }

        public boolean isSmartDigest() {
            return !"instant".equalsIgnoreCase(postDeliveryMode);
        }
    }

    /** Zero-login magic-link responder view loaded strictly by SHA-256 token hash. */
    public record MagicLinkRespondView(
            long recipientId,
            long postId,
            Long schoolId,
            String schoolName,
            String guardianFirstName,
            String studentFirstName,
            FamilyFeedPostView post,
            boolean expired) {}

    /** Result of running or previewing the 6:00 PM Smart Daily Digest batch. */
    public record SmartDigestBatchResult(
            int guardiansNotified,
            int postsBundled,
            int guardiansSkippedAlreadySent,
            int guardiansSkippedEmpty) {}

    /** Building/district contact hygiene metrics for the Reachability Radar. */
    public record ReachabilitySummary(
            Long schoolId,
            int totalActiveStudents,
            int reachableStudents,
            int smsReachableStudents,
            int emailReachableStudents,
            int unreachableStudents,
            int recentBouncedDestinations,
            int smsOptOutCount,
            List<ReachabilityIssueRow> issues) {

        public int reachablePercent() {
            return totalActiveStudents <= 0
                    ? 100
                    : Math.min(100, (int) Math.round(reachableStudents * 100.0 / totalActiveStudents));
        }

        public int smsReachablePercent() {
            return totalActiveStudents <= 0
                    ? 0
                    : Math.min(100, (int) Math.round(smsReachableStudents * 100.0 / totalActiveStudents));
        }

        public int emailReachablePercent() {
            return totalActiveStudents <= 0
                    ? 0
                    : Math.min(100, (int) Math.round(emailReachableStudents * 100.0 / totalActiveStudents));
        }
    }

    /** Actionable student/guardian contact hygiene gap surfaced on the Reachability Radar. */
    public record ReachabilityIssueRow(
            long studentId,
            String studentName,
            String gradeLevel,
            String schoolName,
            String issueCode,
            String issueLabel,
            String detail) {}

    /** Lightweight option row for post composer selectors (sections, forms, groups). */
    public record ComposerOption(long id, String label, String meta) {}
}
