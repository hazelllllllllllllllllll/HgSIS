package org.hydrogen.domain.attendance;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;

/**
 * Immutable domain models for Elementary AM/PM Roll-Call + 1-Click Lunch Count and the Kitchen Lunch Rollup
 * ({@code V088}, Track 10A / T2-04).
 *
 * <p>Strictly operational: carries zero confidential meal eligibility tiers.
 */
public final class ElementaryRollCallModels {

    private ElementaryRollCallModels() {}

    /** Raised when a user lacks permission or school/section reach for elementary roll-call or kitchen rollup. */
    public static final class ElementaryRollCallAccessDeniedException extends SecurityException {
        public ElementaryRollCallAccessDeniedException(String message) {
            super(message);
        }
    }

    /** Valid lunch chip values stored in {@code dbo.elementary_ampm_marks.lunch_choice}. */
    public static final List<String> LUNCH_CHOICES = List.of("hot", "cold", "sack", "milk", "home");

    /** Homeroom section header and cutoff metadata. */
    public record HomeroomSectionHeader(
            long sectionId,
            long schoolId,
            String schoolName,
            Long hostSchoolId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String room,
            String attendanceMode,
            LocalTime amRollcallCutoff,
            LocalTime pmRollcallCutoff,
            boolean lunchCountEnabled,
            LocalTime lunchCutoffTime,
            boolean pastLunchCutoff,
            boolean submitted,
            String submittedByName,
            Instant submittedAt,
            Instant lunchSubmittedAt,
            Instant syncedToCafeteriaAt) {}

    /** One student row on the combined elementary AM/PM roll-call &amp; lunch entry sheet. */
    public record HomeroomStudentRow(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            String seatNumber,
            String amCode,
            String amCategory,
            boolean amClerkLocked,
            String pmCode,
            String pmCategory,
            boolean pmClerkLocked,
            String dailyStatus,
            boolean dailyClerkOverride,
            boolean clerkLocked,
            String lunchChoice,
            boolean amAbsent) {}

    /** Aggregate meal counts for a homeroom or building. */
    public record RoomLunchTotals(
            int hotCount,
            int coldCount,
            int sackCount,
            int milkCount,
            int homeCount,
            int totalMeals,
            int excludedAbsentCount) {

        public static RoomLunchTotals of(
                int hotCount, int coldCount, int sackCount, int milkCount, int homeCount, int excludedAbsentCount) {
            return new RoomLunchTotals(
                    hotCount,
                    coldCount,
                    sackCount,
                    milkCount,
                    homeCount,
                    hotCount + coldCount + sackCount,
                    excludedAbsentCount);
        }
    }

    /** Complete sheet payload for {@code GET /attendance/elementary/{sectionId}}. */
    public record HomeroomSheet(
            HomeroomSectionHeader section,
            LocalDate attendanceDate,
            String defaultSessionSlot,
            List<AttendanceCode> selectableCodes,
            List<HomeroomStudentRow> roster,
            RoomLunchTotals totals,
            String lunchNotes) {

        public HomeroomSheet {
            Objects.requireNonNull(section, "section");
            Objects.requireNonNull(attendanceDate, "attendanceDate");
            selectableCodes = selectableCodes == null ? List.of() : List.copyOf(selectableCodes);
            roster = roster == null ? List.of() : List.copyOf(roster);
            Objects.requireNonNull(totals, "totals");
        }
    }

    /** Per-student input row submitted from the elementary roll-call + lunch form. */
    public record StudentRollCallEntry(
            long studentId,
            String amCode,
            String pmCode,
            String lunchChoice) {}

    /** Full submission payload for {@code ElementaryRollCallService#submitHomeroomRollCall}. */
    public record SubmitHomeroomRequest(
            String activeSession,
            List<StudentRollCallEntry> entries,
            String notes) {

        public SubmitHomeroomRequest {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }
    }

    /** Outcome of submitting elementary AM/PM roll-call and lunch counts atomically. */
    public record SubmitHomeroomResult(
            boolean ok,
            long sectionId,
            long schoolId,
            LocalDate attendanceDate,
            int savedMarksCount,
            int skippedLockedCount,
            List<Long> skippedLockedStudentIds,
            int dailyRollupUpdatedCount,
            Long submissionId,
            Long dailyLunchCountId,
            int cafeteriaSyncedCount,
            boolean cafeteriaMenuCycleAvailable,
            RoomLunchTotals totals,
            Instant submittedAt,
            String error) {

        public SubmitHomeroomResult {
            skippedLockedStudentIds = skippedLockedStudentIds == null ? List.of() : List.copyOf(skippedLockedStudentIds);
        }

        public static SubmitHomeroomResult failure(long sectionId, LocalDate attendanceDate, String error) {
            return new SubmitHomeroomResult(
                    false, sectionId, 0L, attendanceDate, 0, 0, List.of(), 0,
                    null, null, 0, false, RoomLunchTotals.of(0, 0, 0, 0, 0, 0), null, error);
        }
    }

    /** Per-room breakdown row on the Cafeteria Kitchen Lunch Rollup view. */
    public record KitchenRoomRow(
            long sectionId,
            String roomLabel,
            String courseTitle,
            String sectionNumber,
            String teacherName,
            int enrolledCount,
            boolean submitted,
            RoomLunchTotals totals,
            String notes,
            String submittedByName,
            Instant submittedAt,
            Instant syncedToCafeteriaAt,
            String rollCallHref) {}

    /** Building-wide Kitchen Lunch Rollup summary (strictly operational; zero confidential eligibility tiers). */
    public record KitchenLunchRollup(
            long schoolId,
            String schoolName,
            LocalDate serviceDate,
            LocalTime cutoffTime,
            boolean pastCutoff,
            int totalRooms,
            int submittedRooms,
            int pendingRooms,
            RoomLunchTotals buildingTotals,
            List<KitchenRoomRow> rooms,
            Instant generatedAt) {

        public KitchenLunchRollup {
            Objects.requireNonNull(serviceDate, "serviceDate");
            Objects.requireNonNull(buildingTotals, "buildingTotals");
            rooms = rooms == null ? List.of() : List.copyOf(rooms);
            Objects.requireNonNull(generatedAt, "generatedAt");
        }
    }
}
