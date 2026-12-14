package org.hydrogen.domain.sped;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;

/** Full educational metadata of one row in {@code dbo.support_plans} (Tier 2+). */
public record SupportPlan(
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
        String primaryDisabilityCode,
        String lreCode,
        String summaryJson,
        Long createdByUserId,
        Instant createdAt,
        Instant updatedAt) {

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

    public boolean isIep() {
        return "iep".equalsIgnoreCase(planType);
    }

    public boolean isActive() {
        return "active".equalsIgnoreCase(status);
    }

    public boolean isExited() {
        return "exited".equalsIgnoreCase(status);
    }
}
