package org.hydrogen.domain.sped.intake;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable domain records and constants for strictly human-reviewed Transfer IEP intake drafts
 * ({@code V093} {@code dbo.transfer_iep_intake_drafts}).
 *
 * <p>Intake parsing writes exclusively to staging drafts ({@code review_status = 'pending_review'}) and
 * NEVER creates or mutates {@code dbo.support_plans} or Tier 3 {@code dbo.plan_clinical_notes}.
 */
public final class TransferIepDraftModels {

    public static final String PERM_TRANSFER_INTAKE = "sped.transfer_intake";
    public static final String AI_LEDGER_FEATURE = "iep_intake";

    public static final String STATUS_PENDING_REVIEW = "pending_review";
    public static final String STATUS_COMMITTED_DRAFT = "committed_draft";
    public static final String STATUS_DISCARDED = "discarded";

    public static final String MODE_AI_ZDR = "ai_zdr_verified";
    public static final String MODE_DETERMINISTIC = "deterministic_fallback";

    public static final String SOURCE_KIND_PDF = "pdf";
    public static final String SOURCE_KIND_PASTED_TEXT = "pasted_text";

    /** Hard 10 MiB binary upload cap for incoming transfer IEP PDFs. */
    public static final int MAX_PDF_BYTES = 10 * 1024 * 1024;

    /** Maximum normalized characters retained for structured parsing. */
    public static final int MAX_EXTRACTED_TEXT_CHARS = 200_000;

    /** Maximum characters stored in {@code dbo.transfer_iep_intake_drafts.extracted_text_excerpt}. */
    public static final int MAX_EXCERPT_CHARS = 4_000;

    private TransferIepDraftModels() {}

    /** Result of pure-JVM PDF or pasted-text extraction (zero network egress). */
    public record ExtractedDocument(
            String sourceFilename,
            String sourceSha256,
            String sourceKind,
            String fullText,
            String excerpt,
            int byteSize,
            int pageCount) {}

    /** Extracted candidate measurable annual goal awaiting human review. */
    public record ParsedGoal(
            String domain,
            String goalText,
            String baseline,
            String targetCriteria,
            LocalDate targetDate,
            String sourceQuote,
            BigDecimal confidence) {}

    /** Extracted candidate classroom/assessment accommodation awaiting human review. */
    public record ParsedAccommodation(
            String category,
            String description,
            boolean appliesToHostSchools,
            String accommodationScope,
            String sourceQuote,
            BigDecimal confidence) {}

    /** Extracted candidate related service minutes awaiting human review. */
    public record ParsedService(
            String serviceType,
            String providerRole,
            BigDecimal minutesPerPeriod,
            String frequencyUnit,
            String setting,
            String sourceQuote,
            BigDecimal confidence) {}

    /** Verbatim source quote supporting one extracted field. */
    public record SourceQuote(
            String field,
            String quote,
            BigDecimal confidence) {}

    /** Structured staging draft payload serialized into {@code dbo.transfer_iep_intake_drafts.draft_payload_json}. */
    public record TransferIepDraftPayload(
            String planType,
            String primaryDisabilityCode,
            LocalDate effectiveOn,
            LocalDate annualReviewDueOn,
            LocalDate reevalDueOn,
            String lreCode,
            BigDecimal lreGenEdPct,
            String plaafpSummary,
            String plaafpAcademic,
            String plaafpFunctional,
            List<ParsedGoal> goals,
            List<ParsedAccommodation> accommodations,
            List<ParsedService> services,
            List<SourceQuote> sourceQuotes,
            String extractionMode,
            String aiProviderId) {

        public TransferIepDraftPayload {
            planType = (planType == null || planType.isBlank()) ? "iep" : planType.trim().toLowerCase(Locale.ROOT);
            goals = goals == null ? List.of() : List.copyOf(goals);
            accommodations = accommodations == null ? List.of() : List.copyOf(accommodations);
            services = services == null ? List.of() : List.copyOf(services);
            sourceQuotes = sourceQuotes == null ? List.of() : List.copyOf(sourceQuotes);
            extractionMode = (extractionMode == null || extractionMode.isBlank())
                    ? MODE_DETERMINISTIC
                    : extractionMode.trim();
        }
    }

    /** Per-field and overall confidence summary stored in {@code dbo.transfer_iep_intake_drafts.confidence_json}. */
    public record ConfidenceSummary(
            BigDecimal overall,
            Map<String, BigDecimal> byField,
            String extractionMode,
            boolean aiUsed,
            String aiReason) {

        public ConfidenceSummary {
            overall = overall == null ? BigDecimal.ZERO : overall;
            byField = byField == null || byField.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(byField));
            extractionMode = (extractionMode == null || extractionMode.isBlank())
                    ? MODE_DETERMINISTIC
                    : extractionMode.trim();
            aiReason = aiReason == null ? "" : aiReason;
        }
    }

    /** Current runtime AI posture for Transfer IEP intake (used for transparent UI banners and ZDR gating). */
    public record IntakeAiPosture(
            boolean aiActive,
            boolean providerPresent,
            String providerId,
            boolean providerZdrVerified,
            boolean districtEnabled,
            boolean districtZdrVerified,
            String mode,
            String summary) {}

    /** Persisted staging draft row from {@code dbo.transfer_iep_intake_drafts}. */
    public record TransferIepDraft(
            long id,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            String schoolName,
            String sourceFilename,
            String sourceSha256,
            String extractedTextExcerpt,
            String draftPayloadJson,
            String confidenceJson,
            TransferIepDraftPayload payload,
            ConfidenceSummary confidence,
            String reviewStatus,
            Long committedSupportPlanId,
            long uploadedByUserId,
            String uploadedByName,
            Long reviewedByUserId,
            String reviewedByName,
            Instant reviewedAt,
            Instant createdAt) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }

        public boolean isPendingReview() {
            return STATUS_PENDING_REVIEW.equalsIgnoreCase(reviewStatus);
        }

        public boolean isCommitted() {
            return STATUS_COMMITTED_DRAFT.equalsIgnoreCase(reviewStatus);
        }

        public boolean isDiscarded() {
            return STATUS_DISCARDED.equalsIgnoreCase(reviewStatus);
        }
    }

    /** Input request for parsing either an uploaded PDF or pasted transfer IEP text into a staging draft. */
    public record ParseDraftRequest(
            long studentId,
            Long schoolId,
            String sourceFilename,
            byte[] pdfBytes,
            String pastedText) {}

    /**
     * Explicit human-reviewed commit command. Requires {@code staffAttested == true}; otherwise rejected
     * before any {@code dbo.support_plans} write is attempted.
     */
    public record CommitTransferDraftCommand(
            long draftId,
            boolean staffAttested,
            String planType,
            String primaryDisabilityCode,
            LocalDate effectiveOn,
            LocalDate annualReviewDueOn,
            LocalDate reevalDueOn,
            String lreCode,
            BigDecimal lreGenEdPct,
            String plaafpAcademic,
            String plaafpFunctional,
            Long caseManagerUserId,
            List<ParsedGoal> goals,
            List<ParsedAccommodation> accommodations,
            List<ParsedService> services) {

        public CommitTransferDraftCommand {
            goals = goals == null ? List.of() : List.copyOf(goals);
            accommodations = accommodations == null ? List.of() : List.copyOf(accommodations);
            services = services == null ? List.of() : List.copyOf(services);
        }
    }

    /** Result returned after a Tier 2+ SPED staff member explicitly commits an attested draft. */
    public record CommitTransferDraftResult(
            long draftId,
            long supportPlanId,
            long studentId,
            String planStatus,
            int goalsCreated,
            int accommodationsCreated,
            int servicesCreated) {}
}
