package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.util.Locale;

/** One related-service minute allocation row from {@code dbo.plan_service_minutes} (Tier 2+). */
public record PlanServiceLog(
        long id,
        long supportPlanId,
        String serviceType,
        String providerRole,
        BigDecimal minutesPerPeriod,
        String frequencyUnit,
        String setting,
        boolean active) {

    public String frequencyLabel() {
        if (frequencyUnit == null || frequencyUnit.isBlank()) {
            return "";
        }
        return switch (frequencyUnit.toLowerCase(Locale.ROOT)) {
            case "week" -> "per week";
            case "month" -> "per month";
            case "grading_period" -> "per grading period";
            default -> frequencyUnit;
        };
    }
}
