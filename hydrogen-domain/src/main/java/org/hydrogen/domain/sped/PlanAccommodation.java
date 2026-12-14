package org.hydrogen.domain.sped;

import java.util.Locale;

/** One classroom or testing accommodation row from {@code dbo.plan_accommodations}. */
public record PlanAccommodation(
        long id,
        long supportPlanId,
        String planType,
        String category,
        String description,
        boolean appliesToHostSchools,
        boolean active,
        int sortOrder) {

    public String categoryLabel() {
        if (category == null || category.isBlank()) {
            return "Classroom";
        }
        return switch (category.toLowerCase(Locale.ROOT)) {
            case "instructional" -> "Instructional";
            case "testing" -> "Testing";
            case "behavioral" -> "Behavioral";
            case "assistive_tech" -> "Assistive Tech";
            case "environmental" -> "Environmental";
            default -> category;
        };
    }

    public String planTypeLabel() {
        return "plan_504".equalsIgnoreCase(planType) ? "Section 504" : "IEP";
    }
}
