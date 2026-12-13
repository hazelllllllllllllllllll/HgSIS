package org.hydrogen.domain.roles;

import java.util.List;
import java.util.Set;

/**
 * What one person can do, from their active role assignments: each assignment is a {@link Grant} of its
 * role's permissions and reach, at one school or district-wide.
 *
 * <p>A grant at school X covers school X; a district-wide grant covers every school. Asking about
 * "district-wide" ({@code schoolId == null}) is stricter: only district-wide grants count, because
 * something that applies everywhere must be held everywhere.
 */
public record Access(List<Grant> grants) {

    /** One active assignment: its school (null = district-wide), its role's reach and its role's permissions. */
    public record Grant(long assignmentId, Long schoolId, RoleReach reach, Set<String> permissions) {

        boolean covers(Long wantedSchoolId) {
            return schoolId == null || schoolId.equals(wantedSchoolId);
        }
    }

    public Access {
        grants = List.copyOf(grants);
    }

    /** True if some assignment that covers {@code schoolId} (null = district-wide) holds {@code permission}. */
    public boolean has(String permission, Long schoolId) {
        return grants.stream().anyMatch(g -> g.covers(schoolId) && g.permissions().contains(permission));
    }

    /** True if some assignment that covers {@code schoolId} (null = district-wide) has a reach that covers {@code reach}. */
    public boolean reachCovers(RoleReach reach, Long schoolId) {
        return grants.stream().anyMatch(g -> g.covers(schoolId) && g.reach().covers(reach));
    }

    /**
     * A district admin is anyone who holds {@code district.settings} on an active assignment, at one school
     * or district-wide; not anyone who merely holds the {@code district_admin} role key.
     */
    public boolean isDistrictAdmin() {
        return grants.stream().anyMatch(g -> g.permissions().contains(PermissionCatalog.DISTRICT_SETTINGS));
    }
}
