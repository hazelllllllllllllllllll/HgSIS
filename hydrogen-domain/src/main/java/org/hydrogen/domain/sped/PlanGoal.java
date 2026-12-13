package org.hydrogen.domain.sped;

import java.time.LocalDate;

/** One measurable annual goal row from {@code dbo.plan_goals} (Tier 2+). */
public record PlanGoal(
        long id,
        long supportPlanId,
        String domain,
        String goalText,
        String baseline,
        String targetCriteria,
        String progressStatus,
        LocalDate targetDate,
        boolean active) {}
