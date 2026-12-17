package org.hydrogen.web.security;

/**
 * Immutable view model for the post-sign-in track selection screen ({@code auth/choose_track.jte})
 * shown when Unified Suite Mode (Hydrogen SIS + Hydrogen LMS) is active for the district.
 */
public record TrackSelectionPage(
        String districtName,
        String userDisplayName,
        String userEmail,
        String roleLabel,
        boolean portalOnly,
        String lmsTrackTitle,
        String lmsTrackDescription,
        String sisTrackTitle,
        String sisTrackDescription,
        String rememberedTrack,
        TemplateSecurity.Csrf csrf,
        String nonce) {}
