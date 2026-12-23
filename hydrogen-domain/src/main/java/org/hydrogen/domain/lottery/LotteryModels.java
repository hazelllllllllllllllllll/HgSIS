package org.hydrogen.domain.lottery;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/**
 * Immutable domain DTOs and controlled vocabularies for the Charter &amp; School-of-Choice
 * Cryptographic Lottery Engine ({@code V095}).
 */
public final class LotteryModels {

    private LotteryModels() {}

    // ---- Permissions -----------------------------------------------------------------------------------

    public static final String PERM_LOTTERY_MANAGE = "lottery.manage";
    public static final String PERM_LOTTERY_AUDIT = "lottery.audit";

    // ---- Cycle statuses --------------------------------------------------------------------------------

    public static final String CYCLE_DRAFT = "draft";
    public static final String CYCLE_OPEN = "open";
    public static final String CYCLE_COMMITTED = "committed";
    public static final String CYCLE_DRAWN = "drawn";
    public static final String CYCLE_CLOSED = "closed";

    // ---- Application statuses --------------------------------------------------------------------------

    public static final String APP_SUBMITTED = "submitted";
    public static final String APP_OFFERED = "offered";
    public static final String APP_ACCEPTED = "accepted";
    public static final String APP_DECLINED = "declined";
    public static final String APP_EXPIRED = "expired";
    public static final String APP_WAITLISTED = "waitlisted";
    public static final String APP_ENROLLED = "enrolled";

    // ---- Offer response statuses -----------------------------------------------------------------------

    public static final String OFFER_PENDING = "pending";
    public static final String OFFER_ACCEPTED = "accepted";
    public static final String OFFER_DECLINED = "declined";
    public static final String OFFER_EXPIRED = "expired";

    // ---- Statutory priority tiers ----------------------------------------------------------------------

    public static final int TIER_SIBLING = 1;
    public static final int TIER_STAFF_CHILD = 2;
    public static final int TIER_BOUNDARY_RESIDENT = 3;
    public static final int TIER_GENERAL = 4;

    public static final String TIER_CODE_SIBLING = "sibling";
    public static final String TIER_CODE_STAFF_CHILD = "staff_child";
    public static final String TIER_CODE_BOUNDARY_RESIDENT = "boundary_resident";
    public static final String TIER_CODE_GENERAL = "general";

    // ---- Append-only audit event types -----------------------------------------------------------------

    public static final String EVENT_CYCLE_CREATED = "CYCLE_CREATED";
    public static final String EVENT_CYCLE_OPENED = "CYCLE_OPENED";
    public static final String EVENT_CYCLE_CLOSED = "CYCLE_CLOSED";
    public static final String EVENT_APPLICATION_SUBMITTED = "APPLICATION_SUBMITTED";
    public static final String EVENT_PRIORITY_VERIFIED = "PRIORITY_VERIFIED";
    public static final String EVENT_SEED_COMMITTED = "SEED_COMMITTED";
    public static final String EVENT_DRAW_EXECUTED = "DRAW_EXECUTED";
    public static final String EVENT_OFFER_ISSUED = "OFFER_ISSUED";
    public static final String EVENT_OFFER_ACCEPTED = "OFFER_ACCEPTED";
    public static final String EVENT_OFFER_DECLINED = "OFFER_DECLINED";
    public static final String EVENT_OFFER_EXPIRED = "OFFER_EXPIRED";
    public static final String EVENT_WAITLIST_PROMOTED = "WAITLIST_PROMOTED";
    public static final String EVENT_PRE_ENROLLMENT_HANDOFF = "PRE_ENROLLMENT_HANDOFF";

    public static String priorityTierCode(int tier) {
        return switch (tier) {
            case TIER_SIBLING -> TIER_CODE_SIBLING;
            case TIER_STAFF_CHILD -> TIER_CODE_STAFF_CHILD;
            case TIER_BOUNDARY_RESIDENT -> TIER_CODE_BOUNDARY_RESIDENT;
            case TIER_GENERAL -> TIER_CODE_GENERAL;
            default -> throw new IllegalArgumentException("Priority tier must be between 1 and 4, got " + tier);
        };
    }

    public static String priorityTierLabel(int tier) {
        return switch (tier) {
            case TIER_SIBLING -> "Tier 1 — Sibling";
            case TIER_STAFF_CHILD -> "Tier 2 — Staff Child";
            case TIER_BOUNDARY_RESIDENT -> "Tier 3 — Boundary Resident";
            case TIER_GENERAL -> "Tier 4 — General";
            default -> "Tier " + tier;
        };
    }

    public static int priorityTierFromCode(String code) {
        if (code == null || code.isBlank()) {
            return TIER_GENERAL;
        }
        return switch (code.trim().toLowerCase(Locale.ROOT)) {
            case TIER_CODE_SIBLING, "1" -> TIER_SIBLING;
            case TIER_CODE_STAFF_CHILD, "2" -> TIER_STAFF_CHILD;
            case TIER_CODE_BOUNDARY_RESIDENT, "3" -> TIER_BOUNDARY_RESIDENT;
            case TIER_CODE_GENERAL, "4" -> TIER_GENERAL;
            default -> throw new IllegalArgumentException("Unknown priority tier code: " + code);
        };
    }

    public static String publicStatusLabel(String status, Integer waitlistPosition) {
        if (status == null) {
            return "Unknown";
        }
        return switch (status) {
            case APP_SUBMITTED -> "Submitted (Awaiting Draw)";
            case APP_OFFERED -> "Offered";
            case APP_ACCEPTED -> "Accepted";
            case APP_DECLINED -> "Declined";
            case APP_EXPIRED -> "Offer Expired";
            case APP_WAITLISTED -> waitlistPosition != null
                    ? "Waitlist #" + waitlistPosition
                    : "Waitlisted";
            case APP_ENROLLED -> "Enrolled";
            default -> status;
        };
    }

    // ---- Command / Request Records ---------------------------------------------------------------------

    public record CreateCycleRequest(
            long schoolId,
            long schoolYearId,
            String cycleCode,
            String title,
            String gradeLevel,
            int seatCapacity,
            Instant opensAt,
            Instant closesAt,
            int offerExpiryHours) {}

    public record SubmitApplicationRequest(
            long cycleId,
            String applicantFirstName,
            String applicantLastName,
            LocalDate applicantBirthDate,
            String guardianName,
            String guardianEmail,
            String guardianPhone,
            int priorityTier) {}

    public record VerifyPriorityRequest(
            long applicationId,
            boolean verified,
            String verificationNote) {}

    // ---- Read / Projection Records ---------------------------------------------------------------------

    public record LotteryCycleSummary(
            long id,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String schoolYearName,
            String cycleCode,
            String title,
            String gradeLevel,
            int seatCapacity,
            Instant opensAt,
            Instant closesAt,
            int offerExpiryHours,
            String status,
            String seedCommitmentSha256,
            String revealedSeedHex,
            Instant committedAt,
            Instant drawnAt,
            int totalApplications,
            int offeredCount,
            int acceptedCount,
            int waitlistedCount,
            int enrolledCount,
            Instant createdAt,
            Instant updatedAt) {

        public int seatsFilled() {
            return offeredCount + acceptedCount + enrolledCount;
        }

        public int seatsRemaining() {
            return Math.max(0, seatCapacity - seatsFilled());
        }

        public boolean hasCommitment() {
            return seedCommitmentSha256 != null && !seedCommitmentSha256.isBlank();
        }

        public boolean isDrawn() {
            return CYCLE_DRAWN.equals(status) || CYCLE_CLOSED.equals(status);
        }
    }

    public record LotteryApplicationRow(
            long id,
            long cycleId,
            String publicLookupCode,
            String applicantFirstName,
            String applicantLastName,
            LocalDate applicantBirthDate,
            String guardianName,
            String guardianEmail,
            String guardianPhone,
            int priorityTier,
            boolean priorityVerified,
            int effectivePriorityTier,
            String drawHashSha256,
            Integer lotteryRank,
            String status,
            Long preEnrollmentPacketId,
            Instant submittedAt,
            Instant updatedAt) {

        public String applicantDisplayName() {
            return applicantLastName + ", " + applicantFirstName;
        }

        public String priorityTierCode() {
            return LotteryModels.priorityTierCode(priorityTier);
        }

        public String effectivePriorityTierCode() {
            return LotteryModels.priorityTierCode(effectivePriorityTier);
        }

        public String effectivePriorityLabel() {
            return LotteryModels.priorityTierLabel(effectivePriorityTier);
        }
    }

    public record LotteryWaitlistOfferRow(
            long id,
            long cycleId,
            long applicationId,
            String publicLookupCode,
            int offerSequence,
            int offeredRank,
            Instant offeredAt,
            Instant expiresAt,
            Instant respondedAt,
            String responseStatus,
            Long promotedFromOfferId,
            Long actorUserId,
            Instant createdAt) {}

    public record LotteryPriorityProofRow(
            long id,
            long applicationId,
            String tierCode,
            boolean verified,
            Long verifiedByUserId,
            Instant verifiedAt,
            String verificationNote,
            Instant createdAt) {}

    public record LotteryAuditEntry(
            long id,
            long cycleId,
            int sequenceNum,
            String prevEntrySha256,
            String entrySha256,
            String eventType,
            String payloadJson,
            Long actorUserId,
            Instant createdAt) {}

    public record LotteryCycleDetail(
            LotteryCycleSummary cycle,
            List<LotteryApplicationRow> applications,
            List<LotteryWaitlistOfferRow> offers,
            List<LotteryAuditEntry> auditLog,
            ChainVerificationResult chainVerification) {

        public LotteryCycleDetail {
            applications = applications != null ? List.copyOf(applications) : List.of();
            offers = offers != null ? List.copyOf(offers) : List.of();
            auditLog = auditLog != null ? List.copyOf(auditLog) : List.of();
        }
    }

    // ---- Cryptographic Commit, Draw, Verification & Transcript Records ---------------------------------

    public record CommitSeedResult(
            long cycleId,
            String cycleCode,
            String seedCommitmentSha256,
            String secretSeedHex,
            Instant committedAt) {}

    public record RankedEntry(
            long applicationId,
            int effectivePriorityTier,
            String drawHashSha256,
            int lotteryRank) {}

    public record DrawExecutionResult(
            long cycleId,
            String cycleCode,
            String seedCommitmentSha256,
            String revealedSeedHex,
            Instant drawnAt,
            int totalRanked,
            int initialOffersIssued,
            int waitlistedCount,
            List<RankedEntry> rankings) {

        public DrawExecutionResult {
            rankings = rankings != null ? List.copyOf(rankings) : List.of();
        }
    }

    public record ChainVerificationResult(
            long cycleId,
            boolean valid,
            int entryCount,
            String headEntrySha256,
            String failureReason) {}

    public record DrawReplayEntry(
            long applicationId,
            String publicLookupCode,
            int effectivePriorityTier,
            String storedDrawHashSha256,
            String recomputedDrawHashSha256,
            Integer storedRank,
            int recomputedRank,
            boolean hashMatches,
            boolean rankMatches) {}

    /**
     * Anonymized cryptographic verification transcript for independent audit replay.
     * Contains ZERO student or guardian PII (names, birth dates, emails, phones, or addresses).
     */
    public record VerificationTranscript(
            long cycleId,
            String cycleCode,
            String schoolName,
            String schoolYearName,
            String title,
            String gradeLevel,
            int seatCapacity,
            String status,
            String seedCommitmentSha256,
            String revealedSeedHex,
            boolean commitmentMatchesRevealedSeed,
            Instant committedAt,
            Instant drawnAt,
            ChainVerificationResult chainVerification,
            boolean drawReplayValid,
            List<DrawReplayEntry> replayEntries,
            List<LotteryAuditEntry> auditLog,
            Instant exportedAt) {

        public VerificationTranscript {
            replayEntries = replayEntries != null ? List.copyOf(replayEntries) : List.of();
            auditLog = auditLog != null ? List.copyOf(auditLog) : List.of();
        }
    }

    /**
     * Strictly anonymized public status response for {@code /lottery/status}.
     * Contains ZERO student or guardian PII.
     */
    public record PublicLotteryStatus(
            String cycleCode,
            String cycleTitle,
            String schoolName,
            String gradeLevel,
            String publicLookupCode,
            String status,
            String statusLabel,
            Integer waitlistPosition,
            Integer lotteryRank,
            Instant offerExpiresAt,
            Instant updatedAt) {}

    // ---- Waitlist & Pre-Enrollment Handoff Result Records ----------------------------------------------

    public record OfferResponseResult(
            long offerId,
            long applicationId,
            String responseStatus,
            Long preEnrollmentPacketId,
            Long promotedOfferId,
            Long promotedApplicationId) {}

    public record WaitlistExpirySweepResult(
            int expiredOffersCount,
            int promotedOffersCount,
            List<Long> expiredOfferIds,
            List<Long> promotedOfferIds) {

        public WaitlistExpirySweepResult {
            expiredOfferIds = expiredOfferIds != null ? List.copyOf(expiredOfferIds) : List.of();
            promotedOfferIds = promotedOfferIds != null ? List.copyOf(promotedOfferIds) : List.of();
        }
    }

    public record PreEnrollmentHandoffResult(
            long applicationId,
            long preEnrollmentPacketId,
            String packetNumber,
            String applicationStatus) {}
}
