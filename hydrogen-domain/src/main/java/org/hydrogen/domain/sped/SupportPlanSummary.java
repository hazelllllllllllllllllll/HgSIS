package org.hydrogen.domain.sped;

import java.time.LocalDate;
import java.util.Locale;

/** Caseload / index row for {@code GET /sped}, scoped strictly to plans where the viewer holds Tier 2+ reach. */
public record SupportPlanSummary(
        long id,
        long studentId,
        String studentSisId,
        String studentFirstName,
        String studentLastName,
        long schoolId,
        String schoolName,
        String planType,
        String status,
        LocalDate effectiveOn,
        LocalDate annualReviewDueOn,
        LocalDate reevalDueOn,
        Long caseManagerUserId,
        String caseManagerName,
        int activeAccommodationCount,
        int activeGoalCount,
        int activeServiceCount) {

    public String studentDisplayName() {
        return studentLastName + ", " + studentFirstName;
    }

    public String planTypeLabel() {
        return "plan_504".equalsIgnoreCase(planType) ? "Section 504" : "IEP";
    }

    public String statusLabel() {
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.toLowerCase(Locale.ROOT)) {
            case "transferred_in" -> "Transferred In";
            default -> status.substring(0, 1).toUpperCase(Locale.ROOT) + status.substring(1);
        };
    }
}
