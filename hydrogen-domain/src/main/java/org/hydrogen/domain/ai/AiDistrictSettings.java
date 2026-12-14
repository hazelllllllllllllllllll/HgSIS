package org.hydrogen.domain.ai;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * Singleton district AI configuration row ({@code dbo.ai_district_settings}, {@code id = 1}).
 */
public record AiDistrictSettings(
        boolean enabled,
        String providerId,
        String awsRegion,
        Instant zdrVerifiedAt,
        String zdrStatus,
        Long dailyTokenCap,
        Integer monthlyBudgetCents,
        Integer perUserHourlyCap,
        boolean haikuWhyEnabled,
        Long updatedByUserId,
        Instant updatedAt) {

    public static final String ZDR_UNVERIFIED = "unverified";
    public static final String ZDR_VERIFIED_NONE = "verified_none";
    public static final String ZDR_BLOCKED = "blocked";
    public static final String ZDR_ERROR = "error";

    public static final Set<String> VALID_ZDR_STATUSES =
            Set.of(ZDR_UNVERIFIED, ZDR_VERIFIED_NONE, ZDR_BLOCKED, ZDR_ERROR);

    public AiDistrictSettings {
        Objects.requireNonNull(zdrStatus, "zdrStatus");
    }

    public boolean isZdrVerifiedNone() {
        return ZDR_VERIFIED_NONE.equals(zdrStatus);
    }
}
