package org.hydrogen.domain.schedulebuilder;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Immutable value objects for the Master Schedule Builder ({@code V016}). */
public final class ScheduleBuilderModels {

    private ScheduleBuilderModels() {}

    public record CourseRequestRow(
            long id,
            long schoolId,
            String schoolName,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            String gradeLevel,
            long courseId,
            String courseCode,
            String courseTitle,
            String priority,
            String notes) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record ScenarioSummary(
            long id,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String schoolYearName,
            Long termId,
            String termName,
            String name,
            String status,
            int sectionCount,
            int totalSeats,
            int placedCount,
            BigDecimal placementRatePct,
            Instant lastLoadedAt,
            Instant publishedAt) {}

    public record ScenarioSectionRow(
            long id,
            long scenarioId,
            long courseId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            long bellPeriodId,
            String periodCode,
            String periodName,
            String rotationDayCode,
            Long teacherUserId,
            String teacherName,
            String room,
            int maxSeats,
            int placedSeats,
            Long publishedSectionId) {

        public String dayDisplay() {
            return rotationDayCode == null || rotationDayCode.isBlank() ? "Daily" : "Day " + rotationDayCode;
        }
    }

    public record CourseDemandRow(
            long courseId,
            String courseCode,
            String courseTitle,
            int primaryRequests,
            int alternateRequests,
            int draftSectionCount,
            int totalSeats,
            String offeringClass) {
        // offeringClass: "unscheduled", "singleton", "doubleton", "multi"
    }

    public record ConflictPair(
            long courseAId,
            String courseACode,
            String courseATitle,
            String courseAClass,
            long courseBId,
            String courseBCode,
            String courseBTitle,
            String courseBClass,
            int sharedStudentCount,
            boolean hardSingletonCollision) {}

    public record ResourceCollision(
            String kind, // "teacher", "room", "singleton_pair"
            String resourceLabel,
            String periodCode,
            String detail) {}

    public record ConflictMatrixReport(
            List<CourseDemandRow> courseDemand,
            List<ConflictPair> conflicts,
            List<ResourceCollision> resourceCollisions) {

        public int singletonCount() {
            return (int) courseDemand.stream().filter(c -> "singleton".equals(c.offeringClass())).count();
        }

        public int doubletonCount() {
            return (int) courseDemand.stream().filter(c -> "doubleton".equals(c.offeringClass())).count();
        }

        public int hardSingletonCollisionCount() {
            return (int) conflicts.stream().filter(ConflictPair::hardSingletonCollision).count();
        }
    }

    public record PlacementAssignment(
            long studentId,
            long scenarioSectionId,
            Long courseRequestId) {}

    public record UnplacedRequest(
            long studentId,
            long courseId,
            long courseRequestId,
            String reason) {}

    public record SeatLoadResult(
            int totalPrimaryRequests,
            int placedPrimaryRequests,
            int placedAlternateRequests,
            BigDecimal placementRatePct,
            List<PlacementAssignment> placements,
            List<UnplacedRequest> unplaced) {}

    public record PublishResult(
            long scenarioId,
            int sectionsCreated,
            int teacherAssignmentsCreated,
            int studentSchedulesCreated,
            LocalDate startDate) {}

    public record ScenarioDetail(
            ScenarioSummary summary,
            List<ScenarioSectionRow> sections,
            ConflictMatrixReport conflictReport,
            boolean canEdit) {}

    public record CourseOption(long id, String courseCode, String title) {}

    public record PeriodOption(long id, long schoolId, String code, String name) {}

    public record TeacherOption(long id, String displayName, String email) {}

    public record StudentOption(long id, long schoolId, String sisId, String firstName, String lastName, String gradeLevel) {
        public String displayName() {
            return lastName + ", " + firstName + " (" + sisId + ")";
        }
    }

    public record AddCourseRequestInput(long schoolId, long studentId, long courseId, String priority, String notes) {}

    public record CreateScenarioRequest(long schoolId, Long termId, String name) {}

    public record AddScenarioSectionRequest(
            long courseId,
            String sectionNumber,
            long bellPeriodId,
            String rotationDayCode,
            Long teacherUserId,
            String room,
            int maxSeats) {}
}
