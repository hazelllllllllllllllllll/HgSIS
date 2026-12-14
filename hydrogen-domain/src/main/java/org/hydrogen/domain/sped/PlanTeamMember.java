package org.hydrogen.domain.sped;

import java.time.LocalDate;

/** One IEP/504 team participant row from {@code dbo.plan_team_members} (Tier 2+). */
public record PlanTeamMember(
        long id,
        long supportPlanId,
        Long userId,
        String memberName,
        String roleLabel,
        LocalDate attendedOn) {}
