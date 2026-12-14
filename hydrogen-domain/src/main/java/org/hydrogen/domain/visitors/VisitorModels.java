package org.hydrogen.domain.visitors;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.hydrogen.domain.scheduling.SchedulingClock;

/** Value types and code lists for the Front Desk visitor tracking and student sign-in / sign-out module. */
public final class VisitorModels {

    private VisitorModels() {}

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    public static final Map<String, String> VISITOR_TYPES = ordered(
            "guardian", "Parent / guardian",
            "volunteer", "Volunteer",
            "contractor", "Contractor / vendor",
            "substitute", "Substitute staff",
            "drop_off", "Drop-off / delivery",
            "guest", "Guest");

    public static final Map<String, String> ALERT_CATEGORIES = ordered(
            "custody_restriction", "Custody restriction",
            "no_trespass", "No trespass",
            "protective_order", "Protective order",
            "other_safety", "Other safety concern");

    public static final Map<String, String> DIRECTIONS = ordered(
            "late_arrival", "Late arrival",
            "early_dismissal", "Early dismissal");

    public static final Map<String, String> REASON_CODES = ordered(
            "medical_appointment", "Medical appointment",
            "illness", "Illness",
            "family_emergency", "Family emergency",
            "court_or_legal", "Court / legal appointment",
            "school_activity", "School-related activity",
            "transportation_delay", "Transportation delay",
            "other", "Other");

    /** Reasons the clerk can treat as excused when bridging into attendance marks. */
    public static final Set<String> EXCUSED_REASONS = Set.of(
            "medical_appointment", "illness", "family_emergency", "court_or_legal", "school_activity");

    public static final Map<String, String> SCREENING_LABELS = ordered(
            "cleared", "Cleared",
            "flagged_watchlist", "Flagged: watchlist",
            "flagged_custody", "Flagged: custody",
            "denied", "Entry denied",
            "false_positive_cleared", "Cleared after review");

    /** Roles that may use the Front Desk (check-in, check-out, student sign-in / sign-out). */
    public static final Set<String> DESK_ROLES =
            Set.of("district_admin", "school_admin", "attendance_clerk", "registrar");

    /** Roles that may manage the watchlist. */
    public static final Set<String> WATCHLIST_ROLES = Set.of("district_admin", "school_admin");

    private static Map<String, String> ordered(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return java.util.Collections.unmodifiableMap(map);
    }

    private static String label(Map<String, String> map, String key) {
        return map.getOrDefault(key, key);
    }

    private static ZoneId zone() {
        return SchedulingClock.districtZone();
    }

    private static String clock(Instant at) {
        return at == null ? "" : CLOCK.format(at.atZone(zone()));
    }

    private static String stamp(Instant at) {
        return at == null ? "" : STAMP.format(at.atZone(zone()));
    }

    // ---- Rows ---------------------------------------------------------------------------------------------

    public record VisitorRow(
            long id,
            long schoolId,
            String schoolName,
            String badgeCode,
            String visitorType,
            String firstName,
            String lastName,
            String organization,
            String destination,
            String hostStaffName,
            Long studentId,
            String studentName,
            String screeningStatus,
            String alertCategory,
            Instant checkedInAt,
            Instant checkedOutAt,
            String notes) {

        public String displayName() {
            return lastName + ", " + firstName;
        }

        public String typeLabel() {
            return label(VISITOR_TYPES, visitorType);
        }

        public String statusLabel() {
            return label(SCREENING_LABELS, screeningStatus);
        }

        public String alertLabel() {
            return alertCategory == null ? "" : label(ALERT_CATEGORIES, alertCategory);
        }

        public boolean flaggedPending() {
            return checkedOutAt == null && screeningStatus.startsWith("flagged_");
        }

        public boolean inBuilding() {
            return checkedOutAt == null
                    && ("cleared".equals(screeningStatus) || "false_positive_cleared".equals(screeningStatus));
        }

        public String checkedInClock() {
            return clock(checkedInAt);
        }

        public String checkedInStamp() {
            return stamp(checkedInAt);
        }

        public String checkedOutClock() {
            return clock(checkedOutAt);
        }
    }

    public record StudentLogRow(
            long id,
            long schoolId,
            String schoolName,
            long studentId,
            String studentName,
            String sisId,
            LocalDate logDate,
            String direction,
            Instant recordedAt,
            String reasonCode,
            String pickupPersonName,
            boolean pickupIdVerified,
            String overrideNote,
            boolean attendanceSynced) {

        public String directionLabel() {
            return label(DIRECTIONS, direction);
        }

        public String reasonLabel() {
            return label(REASON_CODES, reasonCode);
        }

        public String recordedClock() {
            return clock(recordedAt);
        }
    }

    public record WatchlistRow(
            long id,
            Long schoolId,
            String schoolName,
            String firstName,
            String lastName,
            LocalDate birthDate,
            String alertCategory,
            String notes,
            LocalDate effectiveOn,
            LocalDate expiresOn,
            boolean active) {

        public String displayName() {
            return lastName + ", " + firstName;
        }

        public String scopeLabel() {
            return schoolId == null ? "District-wide" : schoolName;
        }

        public String categoryLabel() {
            return label(ALERT_CATEGORIES, alertCategory);
        }
    }

    public record StudentOption(long id, String sisId, String displayName, String gradeLevel, long schoolId) {}

    // ---- Requests and results -----------------------------------------------------------------------------

    public record CheckInRequest(
            long schoolId,
            String visitorType,
            String firstName,
            String lastName,
            String organization,
            String destination,
            String hostStaffName,
            Long studentId,
            String notes) {}

    /**
     * Result of a check-in or of resolving a flagged visitor. {@code flagged} is true while the clerk must still
     * review a watchlist or custody hit; {@code badgeCode} is null until the visitor is cleared.
     */
    public record CheckInResult(
            long entryId, String screeningStatus, String badgeCode, boolean flagged, String alertMessage) {}

    public record WatchlistRequest(
            Long schoolId,
            String firstName,
            String lastName,
            LocalDate birthDate,
            String alertCategory,
            String notes,
            LocalDate effectiveOn,
            LocalDate expiresOn) {}

    public record StudentLogRequest(
            long schoolId,
            long studentId,
            String direction,
            String reasonCode,
            String pickupPersonName,
            Long pickupGuardianId,
            boolean pickupIdVerified,
            String overrideNote,
            LocalTime effectiveTime) {}

    public record StudentLogResult(long logId, boolean attendanceSynced, int marksWritten, String message) {}

    public record DeskMetrics(int inBuilding, int flaggedAlerts, int lateArrivalsToday, int earlyDismissalsToday) {}
}
