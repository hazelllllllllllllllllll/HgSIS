package org.hydrogen.ai.bedrock.budget;

import java.time.LocalDate;

/**
 * Immutable daily usage snapshot for one district. Staff-facing surfaces report percentages only
 * ({@code 0..100}, where {@code 100} is shown if and only if the cap is reached or zero).
 */
public record BudgetSnapshot(
        String districtId,
        LocalDate date,
        long usedTokens,
        long tokenCap,
        long usedCostCents,
        long costCentsCap) {

    public int tokenPercentUsed() {
        return percentUsed(usedTokens, tokenCap);
    }

    public int costPercentUsed() {
        return percentUsed(usedCostCents, costCentsCap);
    }

    public static int percentUsed(long used, long cap) {
        if (cap <= 0 || used >= cap) {
            return 100;
        }
        if (used <= 0) {
            return 0;
        }
        long floored = (used * 100L) / cap;
        return (int) Math.min(floored, 99L);
    }
}
