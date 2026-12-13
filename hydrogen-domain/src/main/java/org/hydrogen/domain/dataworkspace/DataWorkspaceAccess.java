package org.hydrogen.domain.dataworkspace;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Resolved Data Workspace permissions and school-scope summary for one signed-in user.
 *
 * <p>SQL Server's {@code sis_query} views remain the authoritative row-level boundary; this record gates
 * entry to the workspace routes, district-wide sharing of saved queries, and renders the scope badge.
 */
public record DataWorkspaceAccess(
        boolean canUseWorkspace,
        boolean canShareDistrict,
        boolean districtWide,
        Set<Long> schoolIds,
        List<String> schoolNames) {

    public static final DataWorkspaceAccess DENIED =
            new DataWorkspaceAccess(false, false, false, Set.of(), List.of());

    public DataWorkspaceAccess {
        schoolIds = Set.copyOf(Objects.requireNonNull(schoolIds, "schoolIds"));
        schoolNames = List.copyOf(Objects.requireNonNull(schoolNames, "schoolNames"));
    }

    /** Human-readable scope badge shown in the workspace toolbar. */
    public String scopeLabel() {
        if (!canUseWorkspace) {
            return "No workspace access";
        }
        if (districtWide) {
            return "Scope: All schools (district-wide)";
        }
        if (schoolNames.isEmpty()) {
            return "Scope: Assigned classes";
        }
        if (schoolNames.size() == 1) {
            return "Scope: " + schoolNames.getFirst();
        }
        if (schoolNames.size() == 2) {
            return "Scope: " + schoolNames.get(0) + ", " + schoolNames.get(1);
        }
        return "Scope: " + schoolNames.getFirst() + " +" + (schoolNames.size() - 1) + " more";
    }
}
