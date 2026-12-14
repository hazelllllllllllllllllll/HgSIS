package org.hydrogen.web.account;

import java.util.List;

/** View model for {@code account/district_passkeys.jte} ({@code GET /district/security/passkeys}). */
public record DistrictPasskeysPage(
        String districtName,
        boolean privacyBlurred,
        String notice,
        String noticeTone,
        int activePasskeys,
        int hardwareBoundPasskeys,
        int usersProtected,
        int cloneAlertsLast30Days,
        boolean policyEnabled,
        boolean requireUvForPrivileged,
        boolean requireUvForAllStaff,
        boolean hardwareOnlyForDistrictAdmin,
        boolean allowPortalPasskeys,
        int maxPasskeysPerUser,
        String privilegedRoleKeysDisplay,
        String policyRowVersionBase64,
        String searchQuery,
        String statusFilter,
        List<DistrictCredentialItem> credentials) {

    public DistrictPasskeysPage {
        credentials = credentials == null ? List.of() : List.copyOf(credentials);
    }

    public record DistrictCredentialItem(
            long id,
            String userDisplayName,
            String userEmail,
            String label,
            String typeSummary,
            boolean uvCapable,
            String lastUsedAtDisplay,
            boolean cloneSuspected,
            boolean revoked,
            String revokedByLabel) {}
}
