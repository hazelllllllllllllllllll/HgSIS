package org.hydrogen.domain.schedulebuilder;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/** Immutable domain models and constants for rotating Flex/WIN intervention periods ({@code V093}). */
public final class FlexWinModels {

    private FlexWinModels() {}

    public static final String PERM_SCHEDULING_FLEX_WIN = "scheduling.flex_win";

    public static final String CATEGORY_INTERVENTION = "intervention";
    public static final String CATEGORY_ENRICHMENT = "enrichment";
    public static final String CATEGORY_REMEDIATION = "remediation";
    public static final String CATEGORY_ADVISORY = "advisory";

    public static final String OFFERING_OPEN = "open";
    public static final String OFFERING_LOCKED = "locked";
    public static final String OFFERING_COMPLETED = "completed";
    public static final String OFFERING_CANCELLED = "cancelled";

    public static final String SOURCE_STUDENT_CHOICE = "student_choice";
    public static final String SOURCE_TEACHER_REQUEST = "teacher_request";
    public static final String SOURCE_COUNSELOR_MANDATE = "counselor_mandate";

    public static final String ATTENDANCE_UNMARKED = "unmarked";
    public static final String ATTENDANCE_PRESENT = "present";
    public static final String ATTENDANCE_ABSENT = "absent";
    public static final String ATTENDANCE_TARDY = "tardy";

    /**
     * Assignment precedence order: {@code counselor_mandate (3) > teacher_request (2) > student_choice (1)}.
     */
    public static int assignmentPriorityRank(String source) {
        if (source == null) {
            throw new IllegalArgumentException("Assignment source is required.");
        }
        return switch (source.trim().toLowerCase(Locale.ROOT)) {
            case SOURCE_STUDENT_CHOICE -> 1;
            case SOURCE_TEACHER_REQUEST -> 2;
            case SOURCE_COUNSELOR_MANDATE -> 3;
            default -> throw new IllegalArgumentException("Unsupported assignment source: " + source);
        };
    }

    public record FlexWinBlock(
            long id,
            long schoolId,
            String schoolName,
            long schoolYearId,
            long bellPeriodId,
            String periodCode,
            String periodName,
            String rotationDayCode,
            String title,
            String category,
            long hostUserId,
            String hostName,
            String room,
            int maxSeats,
            boolean mandatePriority,
            boolean active,
            Instant createdAt,
            Instant updatedAt) {

        public String dayDisplay() {
            return rotationDayCode == null || rotationDayCode.isBlank() ? "Daily" : "Day " + rotationDayCode;
        }
    }

    public record CreateBlockRequest(
            long schoolId,
            long bellPeriodId,
            String rotationDayCode,
            String title,
            String category,
            long hostUserId,
            String room,
            int maxSeats,
            boolean mandatePriority) {}

    public record UpdateBlockRequest(
            long bellPeriodId,
            String rotationDayCode,
            String title,
            String category,
            long hostUserId,
            String room,
            int maxSeats,
            boolean mandatePriority,
            boolean active) {}

    public record FlexWinOffering(
            long id,
            long flexWinBlockId,
            long schoolId,
            String schoolName,
            long bellPeriodId,
            String periodCode,
            String periodName,
            String rotationDayCode,
            String blockTitle,
            String category,
            long hostUserId,
            String hostName,
            String room,
            int maxSeats,
            boolean mandatePriority,
            LocalDate sessionDate,
            Instant signupOpensAt,
            Instant signupClosesAt,
            String status,
            int enrolledCount,
            int mandateCount,
            int presentCount,
            int absentCount,
            int tardyCount,
            int unmarkedCount) {

        public int remainingSeats() {
            return Math.max(0, maxSeats - enrolledCount);
        }

        public boolean isFull() {
            return enrolledCount >= maxSeats;
        }

        public String dayDisplay() {
            return rotationDayCode == null || rotationDayCode.isBlank() ? "Daily" : "Day " + rotationDayCode;
        }
    }

    public record GenerateOfferingsRequest(
            long schoolId,
            LocalDate fromDate,
            LocalDate toDate,
            Instant signupOpensAt,
            Instant signupClosesAt) {}

    public record GenerateOfferingsResult(
            int createdCount,
            int skippedExistingCount,
            List<Long> createdOfferingIds) {

        public GenerateOfferingsResult {
            createdOfferingIds = createdOfferingIds == null ? List.of() : List.copyOf(createdOfferingIds);
        }
    }

    public record FlexWinSignup(
            long id,
            long offeringId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            String gradeLevel,
            String assignmentSource,
            String attendanceStatus,
            Long markedByUserId,
            String markedByName,
            Instant markedAt,
            Instant createdAt) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record SignupRequest(long offeringId, long studentId, String assignmentSource) {}

    public record SignupResult(
            long signupId,
            long offeringId,
            long studentId,
            String assignmentSource,
            Long bumpedStudentId,
            Long movedFromOfferingId) {}

    public record AttendanceMarkEntry(long studentId, String attendanceStatus) {}

    public record OfferingRosterDetail(FlexWinOffering offering, List<FlexWinSignup> roster) {
        public OfferingRosterDetail {
            roster = roster == null ? List.of() : List.copyOf(roster);
        }
    }
}
