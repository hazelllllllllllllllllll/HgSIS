package org.hydrogen.domain.sped;

import java.util.Objects;

/**
 * Effective IDEA/FERPA access decision for one actor viewing or managing a student's Special Education records.
 *
 * @param tier the highest tier granted ({@link SpedAccessTier#NONE} means deny with 403)
 * @param hostOnlyAccommodations when {@code true} (only meaningful under {@link SpedAccessTier#ACCOMMODATIONS_ONLY}),
 *     the actor serves the student exclusively through a host/visiting section and may see ONLY active
 *     accommodations with {@code applies_to_host_schools = 1}
 * @param canManageIep whether the actor may create or edit IEPs (and their goals, accommodations, service minutes)
 * @param canManage504 whether the actor may create or edit Section 504 plans
 * @param canManageGrants whether the actor may grant or revoke explicit {@code plan_access_grants}
 * @param canCreateClinicalNotes whether the actor may author encrypted Tier 3 clinical notes on this plan
 */
public record SpedAccessDecision(
        SpedAccessTier tier,
        boolean hostOnlyAccommodations,
        boolean canManageIep,
        boolean canManage504,
        boolean canManageGrants,
        boolean canCreateClinicalNotes) {

    public static final SpedAccessDecision DENIED =
            new SpedAccessDecision(SpedAccessTier.NONE, false, false, false, false, false);

    public SpedAccessDecision {
        Objects.requireNonNull(tier, "tier");
        if (tier.canViewFullPlan()) {
            hostOnlyAccommodations = false;
        }
        if (!tier.canViewClinicalNotes()) {
            canCreateClinicalNotes = false;
        }
    }

    public boolean allowed() {
        return tier != SpedAccessTier.NONE;
    }

    public boolean canManagePlanType(String planType) {
        if ("iep".equalsIgnoreCase(planType)) {
            return canManageIep;
        }
        if ("plan_504".equalsIgnoreCase(planType)) {
            return canManage504 || canManageIep;
        }
        return false;
    }
}
