package org.hydrogen.web.security;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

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

    /**
     * One school card on the track picker. {@code colorClass} is the school's accent body class
     * ({@code school-color--<preset>} or {@code school-color--school-<id>}), {@code logoUrl} its uploaded
     * logo (or {@code null}), {@code mascotName} its optional mascot, and {@code monogram} the 2-3 letter
     * initials shown in the icon tile when there is no logo.
     */
    public record SchoolTrackOption(
            long schoolId,
            String schoolName,
            String schoolCode,
            String trackLabel,
            boolean lmsEnabled,
            String summaryLine,
            String colorClass,
            String logoUrl,
            String mascotName,
            String monogram) {

        public SchoolTrackOption {
            colorClass = blankToNull(colorClass);
            logoUrl = blankToNull(logoUrl);
            mascotName = blankToNull(mascotName);
            monogram = blankToNull(monogram) == null ? monogramOf(schoolName) : monogram.trim();
        }

        /** Backward-compatible constructor for callers that carry no school branding. */
        public SchoolTrackOption(
                long schoolId,
                String schoolName,
                String schoolCode,
                String trackLabel,
                boolean lmsEnabled,
                String summaryLine) {
            this(schoolId, schoolName, schoolCode, trackLabel, lmsEnabled, summaryLine, null, null, null, null);
        }
    }

    private static final Set<String> MONOGRAM_SKIP_WORDS = Set.of(
            "the", "of", "and", "at", "for", "school", "schools", "high", "middle", "elementary", "primary",
            "junior", "senior", "academy", "college", "prep", "preparatory", "campus", "center", "centre");

    /**
     * Derives 2-3 uppercase letters from a school name for the icon tile, e.g. "Alder Ridge High School"
     * becomes "AR". Generic words (High, School, ...) are skipped; a single distinctive word yields its
     * first two letters.
     */
    public static String monogramOf(String schoolName) {
        if (schoolName == null || schoolName.isBlank()) {
            return "S";
        }
        List<String> words = new ArrayList<>();
        List<String> allWords = new ArrayList<>();
        for (String raw : schoolName.trim().split("[^\\p{L}\\p{Nd}]+")) {
            if (raw.isEmpty()) {
                continue;
            }
            allWords.add(raw);
            if (!MONOGRAM_SKIP_WORDS.contains(raw.toLowerCase(Locale.ROOT))) {
                words.add(raw);
            }
        }
        if (words.isEmpty()) {
            words = allWords;
        }
        if (words.isEmpty()) {
            return "S";
        }
        StringBuilder sb = new StringBuilder();
        if (words.size() == 1) {
            String only = words.get(0);
            sb.append(only, 0, only.offsetByCodePoints(0, Math.min(2, only.codePointCount(0, only.length()))));
        } else {
            for (int i = 0; i < Math.min(3, words.size()); i++) {
                String w = words.get(i);
                sb.appendCodePoint(w.codePointAt(0));
            }
        }
        return sb.toString().toUpperCase(Locale.ROOT);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
