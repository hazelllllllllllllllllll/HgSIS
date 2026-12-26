package org.hydrogen.domain.signage;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Immutable DTOs and commands for Hallway TV Signage, the Google Slides-style Visual Slide Studio,
 * School Branding Kits, Emergency Takeover Overrides, and Central Multi-School Device Pairing.
 *
 * <p>FERPA invariant: every student-facing live widget (such as Honor Roll) filters out all students with
 * any active {@code dbo.student_directory_opt_outs} record or active {@code dbo.student_stability_cases}
 * confidentiality record, and defaults to First Name + Last Initial only.
 */
public final class TvSignageModels {

    private TvSignageModels() {}

    // ---- Central Multi-District / Multi-School Pairing (ops DB V002) -----------------------------------

    public record StartedTvPairing(
            String formattedCode,
            String pollSecret,
            Instant expiresAt) {}

    public record TvPairingPollResult(
            String status,
            String districtSlug,
            String districtName,
            String districtBaseUrl,
            Long schoolId,
            String schoolName,
            Long stationId,
            String deviceToken) {

        public static TvPairingPollResult pending() {
            return new TvPairingPollResult("pending", null, null, null, null, null, null, null);
        }

        public static TvPairingPollResult expired() {
            return new TvPairingPollResult("expired", null, null, null, null, null, null, null);
        }
    }

    public record ClaimedTvResult(
            long stationId,
            long schoolId,
            String schoolName,
            String stationName,
            Long deckId) {}

    // ---- School Branding Kit ---------------------------------------------------------------------------

    public record SchoolBrandingView(
            long schoolId,
            String schoolName,
            String primaryColor,
            String accentColor,
            String bgTheme,
            String logoText,
            String logoUrl,
            boolean tickerEnabled,
            String tickerText,
            boolean showClockCorner,
            boolean showPeriodCorner,
            boolean showHonorRollLastInitialOnly) {

        public static SchoolBrandingView defaultsFor(long schoolId, String schoolName) {
            return new SchoolBrandingView(
                    schoolId,
                    schoolName == null ? "School" : schoolName,
                    "#1B365D",
                    "#0072C6",
                    "dark",
                    schoolName == null ? "SCHOOL" : schoolName,
                    null,
                    true,
                    "Welcome! Check StudentAccess for personal schedules, assignments, and messages.",
                    true,
                    true,
                    true);
        }
    }

    public record SaveBrandingCommand(
            long schoolId,
            String primaryColor,
            String accentColor,
            String bgTheme,
            String logoText,
            String logoUrl,
            boolean tickerEnabled,
            String tickerText,
            boolean showClockCorner,
            boolean showPeriodCorner,
            boolean showHonorRollLastInitialOnly) {}

    // ---- Visual Slide Studio (Decks, Slides, 12x8 Canvas Blocks) ---------------------------------------

    /**
     * One visual element placed on the 12x8 slide canvas.
     *
     * <p>Supported {@code kind} values:
     * {@code heading}, {@code text}, {@code image}, {@code qr}, {@code countdown},
     * {@code widget_bell_schedule}, {@code widget_announcements}, {@code widget_cafeteria_menu},
     * {@code widget_pbis_points}, {@code widget_honor_roll}, {@code widget_athletics},
     * {@code widget_bus_dismissal}, {@code widget_attendance_stat}.
     */
    public record SlideElement(
            String id,
            String kind,
            int x,
            int y,
            int w,
            int h,
            String title,
            String body,
            String align,
            String accentColor,
            String imageUrl,
            String qrUrl,
            String targetIsoDate,
            String textSize) {

        public SlideElement {
            String norm = textSize == null ? "" : textSize.trim().toLowerCase(java.util.Locale.ROOT);
            textSize = switch (norm) {
                case "sm", "lg", "xl" -> norm;
                default -> "md";
            };
        }

        public SlideElement(
                String id,
                String kind,
                int x,
                int y,
                int w,
                int h,
                String title,
                String body,
                String align,
                String accentColor,
                String imageUrl,
                String qrUrl,
                String targetIsoDate) {
            this(id, kind, x, y, w, h, title, body, align, accentColor, imageUrl, qrUrl, targetIsoDate, "md");
        }
    }

    public record SignageSlideView(
            long id,
            long deckId,
            String title,
            String layoutTemplate,
            String backgroundColor,
            String textTheme,
            int durationSeconds,
            int sortOrder,
            boolean enabled,
            LocalDate publishStartOn,
            LocalDate publishEndOn,
            String elementsJson,
            List<SlideElement> elements) {

        public SignageSlideView {
            elements = elements == null ? List.of() : List.copyOf(elements);
        }

        public boolean isScheduledFor(LocalDate today) {
            if (!enabled) {
                return false;
            }
            if (publishStartOn != null && today.isBefore(publishStartOn)) {
                return false;
            }
            if (publishEndOn != null && today.isAfter(publishEndOn)) {
                return false;
            }
            return true;
        }
    }

    public record SignageDeckSummary(
            long id,
            Long schoolId,
            String schoolName,
            String name,
            String description,
            String zoneLabel,
            int defaultSlideSeconds,
            boolean active,
            int slideCount,
            int assignedTvCount,
            Instant updatedAt) {}

    public record SignageDeckDetail(
            SignageDeckSummary deck,
            List<SignageSlideView> slides) {

        public SignageDeckDetail {
            slides = slides == null ? List.of() : List.copyOf(slides);
        }
    }

    public record SaveSlideCommand(
            long slideId,
            String title,
            String layoutTemplate,
            String backgroundColor,
            String textTheme,
            int durationSeconds,
            boolean enabled,
            LocalDate publishStartOn,
            LocalDate publishEndOn,
            String elementsJson) {}

    // ---- Paired TVs, Emergency Overrides & MDM Fleet Tokens --------------------------------------------

    public record PairedTvScreenView(
            long stationId,
            long schoolId,
            String schoolName,
            String stationName,
            String roomLabel,
            String status,
            Long signageDeckId,
            String signageDeckName,
            Instant lastSeenAt,
            Instant pairedAt) {}

    public record EmergencyOverrideView(
            long id,
            Long schoolId,
            String schoolName,
            String alertLevel,
            String headline,
            String instructions,
            boolean active,
            String activatedByName,
            Instant activatedAt,
            Instant clearedAt) {}

    public record MdmEnrollmentTokenView(
            long id,
            long schoolId,
            String schoolName,
            Long deckId,
            String deckName,
            String label,
            boolean active,
            Instant createdAt,
            Instant lastUsedAt) {}

    public record IssuedMdmToken(
            MdmEnrollmentTokenView view,
            String rawEnrollmentToken) {}

    // ---- FERPA-Safe Live SIS Data Snapshot for TV Playback ---------------------------------------------

    public record BellPeriodSlot(
            int periodNumber,
            String code,
            String name,
            String startsAt,
            String endsAt,
            boolean current) {}

    public record LiveBellScheduleBlock(
            String scheduleName,
            String scheduleKind,
            String currentPeriodName,
            Integer minutesRemaining,
            String nextPeriodName,
            String nextStartsAt,
            List<BellPeriodSlot> periods) {

        public LiveBellScheduleBlock {
            periods = periods == null ? List.of() : List.copyOf(periods);
        }
    }

    public record LiveAnnouncementItem(
            String title,
            String body,
            String audienceLabel,
            String publishedDate) {}

    public record LivePbisGradeRow(
            String gradeLevel,
            int totalPoints) {}

    public record LivePbisStandingsBlock(
            int schoolTotalPoints,
            int schoolGoalPoints,
            List<LivePbisGradeRow> byGrade) {

        public LivePbisStandingsBlock {
            byGrade = byGrade == null ? List.of() : List.copyOf(byGrade);
        }
    }

    public record LiveHonorRollEntry(
            String displayName,
            String gradeLevel,
            String tierName) {}

    public record LiveHonorRollBlock(
            String termLabel,
            int eligibleCount,
            int suppressedOptOutCount,
            List<LiveHonorRollEntry> entries) {

        public LiveHonorRollBlock {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }
    }

    public record LiveCafeteriaMenuItem(
            String mealPeriod,
            String name,
            String shortCode) {}

    public record LiveCafeteriaMenuBlock(
            String serviceDate,
            List<LiveCafeteriaMenuItem> items) {

        public LiveCafeteriaMenuBlock {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record LiveAthleticsItem(
            String programName,
            String seasonName,
            String levelLabel) {}

    public record LiveBusItem(
            String routeCode,
            String busNumber,
            String routeName,
            String legType) {}

    public record LiveAttendanceMilestoneBlock(
            BigDecimal presentPercent,
            BigDecimal goalPercent,
            boolean metGoal,
            String asOfDate) {}

    public record LiveSignageWidgetsData(
            LiveBellScheduleBlock bellSchedule,
            List<LiveAnnouncementItem> announcements,
            LivePbisStandingsBlock pbis,
            LiveHonorRollBlock honorRoll,
            LiveCafeteriaMenuBlock cafeteriaMenu,
            List<LiveAthleticsItem> athletics,
            List<LiveBusItem> buses,
            LiveAttendanceMilestoneBlock attendance) {

        public LiveSignageWidgetsData {
            announcements = announcements == null ? List.of() : List.copyOf(announcements);
            athletics = athletics == null ? List.of() : List.copyOf(athletics);
            buses = buses == null ? List.of() : List.copyOf(buses);
        }
    }

    public record ResolvedTvPlaybackPayload(
            long stationId,
            String stationName,
            String roomLabel,
            long schoolId,
            String schoolName,
            String districtName,
            SchoolBrandingView branding,
            SignageDeckSummary deck,
            List<SignageSlideView> activeSlides,
            EmergencyOverrideView emergencyOverride,
            LiveSignageWidgetsData liveData,
            Instant generatedAt,
            Map<String, Object> meta) {

        public ResolvedTvPlaybackPayload {
            activeSlides = activeSlides == null ? List.of() : List.copyOf(activeSlides);
            meta = meta == null ? Map.of() : Map.copyOf(meta);
        }
    }
}
