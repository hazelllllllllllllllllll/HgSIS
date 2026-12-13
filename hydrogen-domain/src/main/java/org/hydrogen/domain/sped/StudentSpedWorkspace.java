package org.hydrogen.domain.sped;

import java.util.List;
import java.util.Objects;

/**
 * Tiered view model for one student's Special Education workspace ({@code GET /students/{studentId}/sped}).
 *
 * <p>When {@code access.tier()} is {@link SpedAccessTier#ACCOMMODATIONS_ONLY}, {@code plans},
 * {@code selectedPlan}, {@code goals}, {@code serviceLogs}, {@code teamMembers}, {@code accessGrants}, and
 * {@code clinicalNoteCount} are guaranteed empty/null/zero so Tier 2 and Tier 3 data can never reach
 * classroom or host-building teacher views.
 */
public record StudentSpedWorkspace(
        SpedAccessDecision access,
        List<SupportPlan> plans,
        SupportPlan selectedPlan,
        List<PlanAccommodation> accommodations,
        List<PlanGoal> goals,
        List<PlanServiceLog> serviceLogs,
        List<PlanTeamMember> teamMembers,
        List<PlanAccessGrant> accessGrants,
        int clinicalNoteCount,
        List<StaffOption> staffOptions) {

    public StudentSpedWorkspace {
        Objects.requireNonNull(access, "access");
        plans = plans == null ? List.of() : List.copyOf(plans);
        accommodations = accommodations == null ? List.of() : List.copyOf(accommodations);
        goals = goals == null ? List.of() : List.copyOf(goals);
        serviceLogs = serviceLogs == null ? List.of() : List.copyOf(serviceLogs);
        teamMembers = teamMembers == null ? List.of() : List.copyOf(teamMembers);
        accessGrants = accessGrants == null ? List.of() : List.copyOf(accessGrants);
        staffOptions = staffOptions == null ? List.of() : List.copyOf(staffOptions);

        // Defense-in-depth invariant: Tier 1 never carries Tier 2 or Tier 3 data.
        if (!access.tier().canViewFullPlan()) {
            plans = List.of();
            selectedPlan = null;
            goals = List.of();
            serviceLogs = List.of();
            teamMembers = List.of();
            accessGrants = List.of();
            clinicalNoteCount = 0;
            staffOptions = List.of();
        } else if (!access.tier().canViewClinicalNotes()) {
            clinicalNoteCount = 0;
        }
    }
}
