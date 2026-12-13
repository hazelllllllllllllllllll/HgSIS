package org.hydrogen.domain.sped;

import java.time.Instant;
import java.util.Locale;

/**
 * Decrypted Tier 3 restricted clinical/evaluation note from {@code dbo.plan_clinical_notes}.
 *
 * <p>NEVER constructed or returned unless {@link SpedAccessTier#CLINICAL_NOTES} has been verified for this
 * exact {@code supportPlanId} and {@code studentId}. Plaintext is decrypted exclusively in memory and never
 * written to SQL Server.
 */
public record ClinicalNote(
        long id,
        long supportPlanId,
        long studentId,
        String noteType,
        String title,
        String bodyPlaintext,
        String kekVersion,
        Long authorUserId,
        String authorName,
        Instant createdAt,
        Instant updatedAt) {

    public String noteTypeLabel() {
        if (noteType == null) {
            return "";
        }
        return switch (noteType.toLowerCase(Locale.ROOT)) {
            case "psych_eval" -> "Psychological Evaluation";
            case "clinical" -> "Clinical Note";
            case "meeting_notes" -> "Confidential Meeting Notes";
            case "behavior_plan" -> "Behavior Support Assessment";
            default -> noteType;
        };
    }
}
