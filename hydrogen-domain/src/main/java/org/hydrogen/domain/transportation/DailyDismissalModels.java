package org.hydrogen.domain.transportation;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import org.hydrogen.domain.transportation.TransportationModels.AuthorizedPickupContact;
import org.hydrogen.domain.transportation.TransportationModels.RouteSummary;
import org.hydrogen.domain.transportation.TransportationModels.StopSummary;
import org.hydrogen.domain.transportation.TransportationModels.TransportHealthAlertChip;

/**
 * Immutable value objects and constants for Transportation &amp; Daily Dismissal Phase 2
 * (Live Tablet Board, 6-tier deterministic resolution, after-cutoff Front Desk override &amp;
 * Single-Day Bus Passes, Homeroom dismissal sheet, Portal self-service, and Pre-Trip Driver view).
 */
public final class DailyDismissalModels {

    private DailyDismissalModels() {}

    /**
     * Deterministic 6-tier daily PM dismissal resolution precedence (plus Tier 0 for live
     * early-departure/absence reconciliation from Front Desk, Health Clinic, or Daily Attendance).
     */
    public static final int TIER_RECONCILED_DEPARTURE = 0;
    public static final int TIER_FRONT_DESK_AFTER_CUTOFF_OVERRIDE = 1;
    public static final int TIER_PORTAL_SAME_DAY_CHANGE = 2;
    public static final int TIER_DATED_CALENDAR_EXCEPTION = 3;
    public static final int TIER_WEEKDAY_STANDING_PLAN = 4;
    public static final int TIER_ACTIVE_PM_BUS_ROUTE = 5;
    public static final int TIER_SCHOOL_DEFAULT_MODE = 6;

    public static final String MODE_BUS = "bus";
    public static final String MODE_CARLINE = "carline";
    public static final String MODE_WALKER = "walker";
    public static final String MODE_AFTERCARE = "aftercare";
    public static final String MODE_PARENT_PICKUP = "parent_pickup";
    public static final String MODE_OTHER = "other";
    public static final String MODE_LEFT_EARLY_FRONT_DESK = "left_early_front_desk";
    public static final String MODE_SENT_HOME_HEALTH = "sent_home_health";
    public static final String MODE_ABSENT_TODAY = "absent_today";
    public static final String MODE_UNASSIGNED = "unassigned";

    public static final String STATE_WAITING = "waiting";
    public static final String STATE_RELEASED = "released";
    public static final String STATE_BOARDED = "boarded";

    public record SchoolDismissalSettings(
            long schoolId,
            String schoolName,
            LocalTime cutoffTime,
            boolean allowPortalChanges,
            boolean autoApproveNonBusPortalChanges,
            LocalTime releaseBellTime,
            boolean carlineTagsEnabled,
            String aftercareLabel,
            String deskPhone) {}

    public record UpdateSchoolDismissalSettingsRequest(
            long schoolId,
            LocalTime cutoffTime,
            boolean allowPortalChanges,
            boolean autoApproveNonBusPortalChanges,
            LocalTime releaseBellTime,
            boolean carlineTagsEnabled,
            String aftercareLabel,
            String deskPhone) {}

    public record CutoffState(
            LocalTime cutoffTime,
            String cutoffTimeLabel,
            boolean pastCutoff,
            long minutesRemaining,
            boolean approachingCutoff,
            boolean allowPortalChanges,
            boolean autoApproveNonBus,
            String deskPhone) {}

    /** Deterministic resolved PM dismissal plan for one student on a given date. */
    public record ResolvedDismissalPlan(
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            long schoolId,
            Long homeroomSectionId,
            String homeroomLabel,
            LocalDate dismissalDate,
            int resolutionTier,
            String resolutionTierLabel,
            String resolvedMode,
            String resolvedModeLabel,
            Long routeId,
            String routeCode,
            String busNumber,
            Long stopId,
            String stopDescription,
            LocalTime stopScheduledTime,
            String carlineTagCode,
            boolean handToHandRequired,
            List<String> accommodationFlags,
            Long exceptionId,
            String exceptionSource,
            boolean afterCutoffOverride,
            String busPassCode,
            Long pickupGuardianId,
            String pickupPersonName,
            String baselinePlanLabel,
            boolean changedToday,
            boolean departedEarlyOrAbsent,
            String departureBadge,
            String liveState,
            String liveStateTimeLabel,
            String liveStateActorName,
            boolean hasDoNotReleaseContact,
            List<AuthorizedPickupContact> authorizedPickups) {

        public ResolvedDismissalPlan {
            accommodationFlags = accommodationFlags == null ? List.of() : List.copyOf(accommodationFlags);
            authorizedPickups = authorizedPickups == null ? List.of() : List.copyOf(authorizedPickups);
        }

        public boolean isBusRider() {
            return MODE_BUS.equals(resolvedMode) && !departedEarlyOrAbsent;
        }

        public boolean isCarRider() {
            return (MODE_CARLINE.equals(resolvedMode) || MODE_PARENT_PICKUP.equals(resolvedMode))
                    && !departedEarlyOrAbsent;
        }

        public boolean isCompleted() {
            return STATE_RELEASED.equals(liveState) || STATE_BOARDED.equals(liveState);
        }
    }

    /** Sibling-grouped car-rider line queue card (grouped by hangtag or individual student). */
    public record CarRiderQueueGroup(
            String hangtagCode,
            boolean hasHangtag,
            List<ResolvedDismissalPlan> students,
            boolean allReleased,
            boolean anyChangedToday,
            boolean anyHandToHand,
            boolean anyDoNotRelease) {

        public CarRiderQueueGroup {
            students = students == null ? List.of() : List.copyOf(students);
        }
    }

    /** One PM bus route pill & boarding progress summary for the Bus-Loading Queue tab. */
    public record BusRouteQueueSummary(
            long routeId,
            String routeCode,
            String routeName,
            String busNumber,
            int activeRiderCount,
            int boardedCount,
            int addedViaBusPassCount,
            int removedTodayCount) {

        public boolean allBoarded() {
            return activeRiderCount > 0 && boardedCount >= activeRiderCount;
        }
    }

    /** Selected PM bus route loading queue with pinned bus-pass additions & removed-today delta. */
    public record BusLoadingQueueView(
            BusRouteQueueSummary route,
            List<ResolvedDismissalPlan> addedViaBusPass,
            List<ResolvedDismissalPlan> scheduledRiders,
            List<ResolvedDismissalPlan> removedToday) {

        public BusLoadingQueueView {
            addedViaBusPass = addedViaBusPass == null ? List.of() : List.copyOf(addedViaBusPass);
            scheduledRiders = scheduledRiders == null ? List.of() : List.copyOf(scheduledRiders);
            removedToday = removedToday == null ? List.of() : List.copyOf(removedToday);
        }
    }

    /** One pending or approved same-day dismissal exception row (for Pending Requests & Bus Passes tabs). */
    public record DismissalExceptionSummary(
            long id,
            long schoolId,
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            LocalDate exceptionDate,
            String targetMode,
            String targetModeLabel,
            Long routeId,
            String routeCode,
            String busNumber,
            Long stopId,
            String stopDescription,
            String busPassCode,
            Long pickupGuardianId,
            String pickupPersonName,
            String source,
            String status,
            boolean afterCutoffOverride,
            String reasonNote,
            Instant submittedAt,
            String submittedTimeLabel,
            Instant reviewedAt,
            String reviewedByName) {}

    public record HomeroomOption(long sectionId, String label, String teacherName) {}

    public record StudentPickerOption(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            String carlineTagCode) {}

    /** Complete live tablet board model for {@code GET /dismissal}. */
    public record LiveDismissalBoardView(
            long schoolId,
            String schoolName,
            LocalDate dismissalDate,
            String todayLabel,
            CutoffState cutoff,
            SchoolDismissalSettings settings,
            int changedTodayCount,
            int pendingRequestCount,
            int carRiderRemainingCount,
            int carRiderTotalCount,
            int busBoardedCount,
            int busTotalCount,
            int leftEarlyOrAbsentCount,
            int busPassCount,
            List<ResolvedDismissalPlan> allPlans,
            List<CarRiderQueueGroup> carRiderGroups,
            List<BusRouteQueueSummary> busRoutes,
            BusLoadingQueueView activeBusQueue,
            List<DismissalExceptionSummary> pendingExceptions,
            List<DismissalExceptionSummary> busPassesToday,
            List<HomeroomOption> homerooms,
            boolean canOverrideCutoff,
            boolean canManageSettings,
            boolean canTransportDesk,
            boolean canSync,
            boolean canCompliance) {

        public LiveDismissalBoardView {
            allPlans = allPlans == null ? List.of() : List.copyOf(allPlans);
            carRiderGroups = carRiderGroups == null ? List.of() : List.copyOf(carRiderGroups);
            busRoutes = busRoutes == null ? List.of() : List.copyOf(busRoutes);
            pendingExceptions = pendingExceptions == null ? List.of() : List.copyOf(pendingExceptions);
            busPassesToday = busPassesToday == null ? List.of() : List.copyOf(busPassesToday);
            homerooms = homerooms == null ? List.of() : List.copyOf(homerooms);
        }
    }

    /** Result of a one-tap Release, Boarded, or Undo transition. */
    public record TransitionResult(
            long studentId,
            LocalDate dismissalDate,
            String newState,
            String timeLabel,
            String actorDisplayName) {}

    /** Input for Front Desk same-day change / after-cutoff override & Single-Day Bus Pass issuance. */
    public record FrontDeskOverrideRequest(
            long schoolId,
            long studentId,
            LocalDate exceptionDate,
            String targetMode,
            Long routeId,
            Long stopId,
            Long pickupGuardianId,
            String pickupPersonName,
            String reasonNote) {}

    public record OverrideFormView(
            long schoolId,
            String schoolName,
            LocalDate dismissalDate,
            CutoffState cutoff,
            boolean canOverrideCutoff,
            List<StudentPickerOption> students,
            List<RouteSummary> pmRoutes,
            List<StopSummary> stops) {

        public OverrideFormView {
            students = students == null ? List.of() : List.copyOf(students);
            pmRoutes = pmRoutes == null ? List.of() : List.copyOf(pmRoutes);
            stops = stops == null ? List.of() : List.copyOf(stops);
        }
    }

    /** Homeroom teacher release sheet ({@code GET /dismissal/homeroom}). */
    public record HomeroomModeGroup(
            String modeKey,
            String modeHeading,
            List<ResolvedDismissalPlan> students) {

        public HomeroomModeGroup {
            students = students == null ? List.of() : List.copyOf(students);
        }
    }

    public record HomeroomDismissalView(
            LocalDate dismissalDate,
            String todayLabel,
            List<HomeroomOption> sections,
            HomeroomOption selectedSection,
            List<ResolvedDismissalPlan> changedAndEarlyDepartures,
            List<HomeroomModeGroup> modeGroups,
            int totalStudents) {

        public HomeroomDismissalView {
            sections = sections == null ? List.of() : List.copyOf(sections);
            changedAndEarlyDepartures = changedAndEarlyDepartures == null
                    ? List.of() : List.copyOf(changedAndEarlyDepartures);
            modeGroups = modeGroups == null ? List.of() : List.copyOf(modeGroups);
        }
    }

    /** Parent Portal cutoff-enforced dismissal view ({@code GET /portal/students/{studentId}/dismissal}). */
    public record PortalDismissalRequest(
            long studentId,
            String targetMode,
            Long routeId,
            Long stopId,
            Long pickupGuardianId,
            String pickupPersonName,
            String reasonNote) {}

    public record PortalDismissalView(
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            LocalDate dismissalDate,
            String todayLabel,
            CutoffState cutoff,
            ResolvedDismissalPlan todayPlan,
            List<DismissalExceptionSummary> todayRequests,
            List<AuthorizedPickupContact> authorizedPickups,
            List<RouteSummary> schoolPmRoutes,
            boolean canSubmitChange) {

        public PortalDismissalView {
            todayRequests = todayRequests == null ? List.of() : List.copyOf(todayRequests);
            authorizedPickups = authorizedPickups == null ? List.of() : List.copyOf(authorizedPickups);
            schoolPmRoutes = schoolPmRoutes == null ? List.of() : List.copyOf(schoolPmRoutes);
        }
    }

    /** Phase 2 pre-trip / depot {@code bus_driver} view with pinned Added/Removed deltas (zero Tier-3 data). */
    public record DriverDepotRiderRow(
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            String schoolName,
            Long stopId,
            Integer stopSequence,
            String stopDescription,
            LocalTime scheduledTime,
            String daysLabel,
            boolean handToHandRequired,
            boolean addedViaBusPass,
            String busPassCode,
            boolean removedToday,
            String todayStatusBadge,
            List<String> accommodationFlags,
            List<TransportHealthAlertChip> healthAlerts,
            List<AuthorizedPickupContact> authorizedPickups) {

        public DriverDepotRiderRow {
            accommodationFlags = accommodationFlags == null ? List.of() : List.copyOf(accommodationFlags);
            healthAlerts = healthAlerts == null ? List.of() : List.copyOf(healthAlerts);
            authorizedPickups = authorizedPickups == null ? List.of() : List.copyOf(authorizedPickups);
        }
    }

    public record DriverDepotRosterView(
            RouteSummary route,
            LocalDate today,
            List<DriverDepotRiderRow> addedToday,
            List<DriverDepotRiderRow> removedToday,
            List<DriverDepotRiderRow> riders,
            int totalActiveRiders,
            int excludedTodayCount) {

        public DriverDepotRosterView {
            addedToday = addedToday == null ? List.of() : List.copyOf(addedToday);
            removedToday = removedToday == null ? List.of() : List.copyOf(removedToday);
            riders = riders == null ? List.of() : List.copyOf(riders);
        }
    }

    public record DriverDepotView(
            LocalDate today,
            boolean disciplineModuleEnabled,
            List<RouteSummary> assignedRoutes,
            DriverDepotRosterView activeRoster) {

        public DriverDepotView {
            assignedRoutes = assignedRoutes == null ? List.of() : List.copyOf(assignedRoutes);
        }
    }

    public static String labelForMode(String mode, String aftercareLabel) {
        if (mode == null || mode.isBlank()) {
            return "Unassigned";
        }
        return switch (mode.trim().toLowerCase(java.util.Locale.ROOT)) {
            case MODE_BUS -> "Bus";
            case MODE_CARLINE -> "Car-rider line";
            case MODE_WALKER -> "Walker";
            case MODE_AFTERCARE -> (aftercareLabel != null && !aftercareLabel.isBlank()) ? aftercareLabel : "Aftercare";
            case MODE_PARENT_PICKUP -> "Parent pickup";
            case MODE_LEFT_EARLY_FRONT_DESK -> "Left early · Front Desk";
            case MODE_SENT_HOME_HEALTH -> "Sent home · Health";
            case MODE_ABSENT_TODAY -> "Absent today";
            case MODE_OTHER -> "Other";
            default -> "Unassigned";
        };
    }

    public static String labelForTier(int tier) {
        return switch (tier) {
            case TIER_RECONCILED_DEPARTURE -> "Reconciled departure";
            case TIER_FRONT_DESK_AFTER_CUTOFF_OVERRIDE -> "Tier 1 · Front Desk override";
            case TIER_PORTAL_SAME_DAY_CHANGE -> "Tier 2 · Same-day approved change";
            case TIER_DATED_CALENDAR_EXCEPTION -> "Tier 3 · Dated calendar exception";
            case TIER_WEEKDAY_STANDING_PLAN -> "Tier 4 · Weekday standing plan";
            case TIER_ACTIVE_PM_BUS_ROUTE -> "Tier 5 · Active PM bus route";
            default -> "Tier 6 · School default mode";
        };
    }
}
