package org.hydrogen.domain.sped;

import java.time.Instant;
import java.util.Locale;

/** One explicit per-plan access grant row from {@code dbo.plan_access_grants}, preserving revocation history. */
public record PlanAccessGrant(
        long id,
        long supportPlanId,
        long userId,
        String userDisplayName,
        String userEmail,
        String grantLevel,
        Long grantedByUserId,
        String grantedByName,
        Instant grantedAt,
        Instant revokedAt) {

    public boolean isActive() {
        return revokedAt == null;
    }

    public String grantLevelLabel() {
        if (grantLevel == null) {
            return "";
        }
        return switch (grantLevel.toLowerCase(Locale.ROOT)) {
            case "accommodations_only" -> "Accommodations Only";
            case "full_plan" -> "Full Plan";
            case "clinical_notes" -> "Clinical Notes (Tier 3)";
            default -> grantLevel;
        };
    }
}
