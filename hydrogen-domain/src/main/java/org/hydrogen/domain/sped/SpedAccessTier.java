package org.hydrogen.domain.sped;

/**
 * Three-tier IDEA/FERPA authorization levels for Special Education (IEP and Section 504) records.
 *
 * <ul>
 *   <li>{@link #NONE}: No Special Education access; requests must return HTTP 403.</li>
 *   <li>{@link #ACCOMMODATIONS_ONLY}: Tier 1 — active classroom accommodations only (and for visiting/hosted
 *       sections, strictly {@code applies_to_host_schools = 1}). Never exposes disability codes, LRE, goals,
 *       service logs, grants, or clinical notes.</li>
 *   <li>{@link #FULL_PLAN}: Tier 2 — educational plan metadata, accommodations, measurable goals, related
 *       service minutes, team members, access grants, and standard educational IEP/504 PDF packets.</li>
 *   <li>{@link #CLINICAL_NOTES}: Tier 3 — full plan access plus AES-256-GCM encrypted clinical/psych eval
 *       notes on this specific support plan. Never granted to host-school staff or regular classroom teachers.</li>
 * </ul>
 */
public enum SpedAccessTier {
    NONE(0),
    ACCOMMODATIONS_ONLY(1),
    FULL_PLAN(2),
    CLINICAL_NOTES(3);

    private final int rank;

    SpedAccessTier(int rank) {
        this.rank = rank;
    }

    public boolean canViewAccommodations() {
        return rank >= ACCOMMODATIONS_ONLY.rank;
    }

    public boolean canViewFullPlan() {
        return rank >= FULL_PLAN.rank;
    }

    public boolean canViewClinicalNotes() {
        return rank >= CLINICAL_NOTES.rank;
    }

    public boolean atLeast(SpedAccessTier required) {
        return rank >= required.rank;
    }

    public static SpedAccessTier max(SpedAccessTier a, SpedAccessTier b) {
        return a.rank >= b.rank ? a : b;
    }
}
