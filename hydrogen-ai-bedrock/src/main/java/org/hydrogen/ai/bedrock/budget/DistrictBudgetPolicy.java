package org.hydrogen.ai.bedrock.budget;

/**
 * Per-district daily budget limits (tokens and cost in cents).
 */
public record DistrictBudgetPolicy(long dailyTokenCap, long dailyCostCentsCap) {

    public static final DistrictBudgetPolicy DEFAULT = new DistrictBudgetPolicy(5_000_000L, 10_000L);

    public DistrictBudgetPolicy {
        if (dailyTokenCap < 0) {
            throw new IllegalArgumentException("dailyTokenCap must be >= 0");
        }
        if (dailyCostCentsCap < 0) {
            throw new IllegalArgumentException("dailyCostCentsCap must be >= 0");
        }
    }
}
