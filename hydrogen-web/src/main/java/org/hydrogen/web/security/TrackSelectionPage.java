package org.hydrogen.web.security;

import java.util.List;

/**
 * Immutable view model for the post-sign-in school track selection screen ({@code auth/choose_track.jte})
 * shown when Unified Suite Mode (Hydrogen SIS + Hydrogen LMS) is active for the district.
 */
public record TrackSelectionPage(
        String districtName,
        String userDisplayName,
        String userEmail,
        String roleLabel,
        boolean portalOnly,
        boolean federationActive,
        boolean showAllSchoolsOption,
        boolean anySchoolHasLms,
        List<SchoolTrackOption> tracks,
        String rememberedTrack,
        TemplateSecurity.Csrf csrf,
        String nonce) {

    public TrackSelectionPage {
        tracks = tracks == null ? List.of() : List.copyOf(tracks);
    }

    public record SchoolTrackOption(
            long schoolId,
            String schoolName,
            String schoolCode,
            String trackLabel,
            boolean lmsEnabled,
            String summaryLine) {}
}
