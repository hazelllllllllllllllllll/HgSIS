package org.hydrogen.domain.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable request and response data transfer objects for the standalone SIS Mobile API v1 ({@code /api/v1/**}).
 *
 * <p>All monetary amounts are represented as exact integer cents ({@code long}) and all percentages/scores use
 * exact {@link BigDecimal} values (zero approximate floating-point types). No model here exposes clinical notes,
 * meal eligibility determinations, confidential/ACP sheltered street addresses, birth dates, or raw secret material.
 */
public final class MobileApiV1Models {

    private MobileApiV1Models() {}

    /** Raised when an authenticated user lacks role or link permission for a requested operation (HTTP 403). */
    public static final class MobileApiForbiddenException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final String errorCode;

        public MobileApiForbiddenException(String errorCode, String message) {
            super(Objects.requireNonNull(message, "message"));
            this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
        }

        public String errorCode() {
            return errorCode;
        }
    }

    /** Raised when a mobile write payload fails domain validation rules (HTTP 422). */
    public static final class MobileApiValidationException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final String errorCode;

        public MobileApiValidationException(String errorCode, String message) {
            super(Objects.requireNonNull(message, "message"));
            this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
        }

        public String errorCode() {
            return errorCode;
        }
    }

    /** A student linked to the signed-in guardian or student account (FERPA Age-18 redaction already applied). */
    public record LinkedStudentDto(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            String schoolName,
            String relationship,
            boolean accessAllowed,
            boolean adultStudent,
            boolean canViewGrades,
            boolean canViewAttendance) {}

    /** Current signed-in mobile user profile, effective roles, linked students, and optional LMS base URL. */
    public record MeDto(
            long userId,
            String email,
            String displayName,
            List<String> roles,
            String districtSlug,
            String districtName,
            List<LinkedStudentDto> linkedStudents,
            String lmsBaseUrl) {

        public MeDto {
            roles = roles == null ? List.of() : List.copyOf(roles);
            linkedStudents = linkedStudents == null ? List.of() : List.copyOf(linkedStudents);
        }
    }

    /** Active scheduled section row for a student's class schedule. */
    public record ScheduleSectionDto(
            long sectionId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodLabel,
            String room,
            String teacherName,
            String termName) {}

    /** One published gradebook assignment score entry. */
    public record AssignmentGradeDto(
            long assignmentId,
            String title,
            String categoryName,
            LocalDate dueDate,
            BigDecimal score,
            BigDecimal pointsPossible,
            String statusCode) {}

    /** Per-section current grade summary with recent published assignments. */
    public record SectionGradeSummaryDto(
            long sectionId,
            String courseCode,
            String courseTitle,
            String markingPeriodName,
            BigDecimal currentPercent,
            String letterGrade,
            int missingCount,
            List<AssignmentGradeDto> recentAssignments) {

        public SectionGradeSummaryDto {
            recentAssignments = recentAssignments == null ? List.of() : List.copyOf(recentAssignments);
        }
    }

    /** One attendance mark or daily attendance rollup event. */
    public record AttendanceEventDto(
            LocalDate attendanceDate,
            Long sectionId,
            String courseCode,
            String courseTitle,
            String periodLabel,
            String code,
            String codeLabel,
            String category,
            Integer minutesPresent,
            Integer minutesPossible,
            String comment) {}

    /** Student attendance summary counts and recent events. */
    public record StudentAttendanceDto(
            int presentCount,
            int absentCount,
            int tardyCount,
            int excusedCount,
            BigDecimal attendanceRatePercent,
            List<AttendanceEventDto> events) {

        public StudentAttendanceDto {
            events = events == null ? List.of() : List.copyOf(events);
        }
    }

    /**
     * Non-sensitive operational transportation overview for a student.
     *
     * <p>Never exposes raw residential street addresses, alternate addresses, McKinney-Vento / Foster Care
     * status, or ACP / sheltered stop locations.
     */
    public record TransportationSummaryDto(
            String eligibilityStatus,
            String defaultAmMode,
            String defaultPmMode,
            String amRouteCode,
            String amStopLabel,
            String pmRouteCode,
            String pmStopLabel) {}

    /**
     * Non-sensitive operational cafeteria balance summary (zero USDA meal eligibility fields).
     */
    public record CafeteriaSummaryDto(
            long balanceCents,
            String accountStatus,
            int recentTransactionsCount) {}

    /** Non-sensitive open student fee balance summary (exact integer cents). */
    public record FeeSummaryDto(
            long openBalanceCents,
            int openChargeCount) {}

    /** Combined non-sensitive student services overview (transportation, cafeteria, fees). */
    public record StudentServicesOverviewDto(
            long studentId,
            TransportationSummaryDto transportation,
            CafeteriaSummaryDto cafeteria,
            FeeSummaryDto fees) {}

    /** One student attendance mark submitted by a teacher or clerk for a section. */
    public record AttendanceMarkInput(
            long studentId,
            String code,
            Integer minutesPresent,
            String comment) {}

    /** Summary returned after persisting section attendance inside an audited transaction. */
    public record AttendanceSubmissionResultDto(
            long sectionId,
            LocalDate attendanceDate,
            int savedCount,
            int skippedLockedCount,
            int totalRosterCount,
            Long submissionId) {}

    /** Summary row for a school/family message thread visible to the signed-in participant. */
    public record MessageThreadSummaryDto(
            long threadId,
            String subject,
            Long schoolId,
            String schoolName,
            String senderName,
            String priority,
            String preview,
            int messageCount,
            Instant lastMessageAt) {}

    /** One chronological message entry inside a message thread. */
    public record MessageEntryDto(
            long messageId,
            long threadId,
            Long senderUserId,
            String senderName,
            String body,
            Instant sentAt) {}

    /** Full message thread detail including the root message and all chronological replies. */
    public record MessageThreadDetailDto(
            long threadId,
            String subject,
            Long schoolId,
            String schoolName,
            String priority,
            Instant createdAt,
            List<MessageEntryDto> messages) {

        public MessageThreadDetailDto {
            messages = messages == null ? List.of() : List.copyOf(messages);
        }
    }

    /** Active district or school announcement visible to the signed-in user. */
    public record AnnouncementDto(
            long id,
            Long schoolId,
            String schoolName,
            String title,
            String body,
            String priority,
            String publishedByName,
            Instant publishedAt) {}

    /** Active district school directory row with LMS mode metadata (zero student PII). */
    public record MobileSchoolDto(
            long schoolId,
            String schoolCode,
            String name,
            String campusName,
            String gradeLow,
            String gradeHigh,
            boolean lmsEnabled,
            String lmsProviderLabel) {}

    /** Published gradebook assignment item across a student's active sections. */
    public record StudentAssignmentItemDto(
            long assignmentId,
            long sectionId,
            String courseCode,
            String courseTitle,
            String title,
            String categoryName,
            LocalDate dueDate,
            BigDecimal score,
            BigDecimal pointsPossible,
            String statusCode,
            boolean missing) {}

    /** One positive PBIS point recognition award for a student. */
    public record PbisRecognitionDto(
            LocalDate date,
            String expectation,
            int points,
            String note) {}

    /**
     * Strictly self-scoped behavior incident summary for one student.
     *
     * <p>Never includes other students' names, witness names, or internal administrative investigation notes.
     */
    public record BehaviorIncidentSummaryDto(
            long incidentId,
            LocalDate occurredDate,
            String behaviorLabel,
            String severity,
            String status,
            String schoolName) {}

    /** Combined PBIS recognitions and self-scoped behavior incident overview for a student. */
    public record StudentBehaviorOverviewDto(
            long studentId,
            int pbisPointsTotal,
            List<PbisRecognitionDto> recentRecognitions,
            List<BehaviorIncidentSummaryDto> incidents) {

        public StudentBehaviorOverviewDto {
            recentRecognitions = recentRecognitions == null ? List.of() : List.copyOf(recentRecognitions);
            incidents = incidents == null ? List.of() : List.copyOf(incidents);
        }
    }

    /** Unified digital form or portal-shared IEP/504 custom form item for Family/Student mobile apps. */
    public record MobileStudentFormDto(
            String formKey,
            String source,
            long recordId,
            String title,
            String category,
            String status,
            LocalDate dueDate,
            Instant signedAt,
            String signedByName,
            boolean canSign) {}

    /** Electronic signature submission payload for {@code POST /api/v1/students/{studentId}/forms/{formKey}/sign}. */
    public record FormSignInput(
            String typedSignatureName,
            Map<String, Object> responses) {

        public FormSignInput {
            responses = responses == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(responses));
        }
    }

    /** Active section taught by the signed-in teacher for mobile roll call and quick actions. */
    public record TeacherSectionDto(
            long sectionId,
            long schoolId,
            String schoolName,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodLabel,
            String room,
            String termName,
            int enrolledCount,
            boolean attendanceTakenToday) {}

    /** Available attendance code choice returned with a section roster. */
    public record AttendanceCodeOptionDto(
            String code,
            String label,
            String category,
            boolean countsAsPresent,
            boolean defaultPresent,
            boolean teacherSelectable) {}

    /** One scheduled student row on a teacher's section attendance roster. */
    public record SectionRosterStudentDto(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            String currentCode,
            Integer minutesPresent,
            boolean locked) {}

    /** Section attendance roster for a specific date with selectable attendance codes. */
    public record SectionRosterDto(
            long sectionId,
            String courseTitle,
            LocalDate attendanceDate,
            List<AttendanceCodeOptionDto> attendanceCodes,
            List<SectionRosterStudentDto> students) {

        public SectionRosterDto {
            attendanceCodes = attendanceCodes == null ? List.of() : List.copyOf(attendanceCodes);
            students = students == null ? List.of() : List.copyOf(students);
        }
    }

    /** Plain-English teacher behavior quick-chip mapped to a canonical behavior code. */
    public record BehaviorChipDto(
            long id,
            String severityTier,
            String label,
            String behaviorCode,
            int sortOrder) {}

    /** Staff behavior quick-chip catalog, classroom strategies already tried, and location choices. */
    public record BehaviorChipsCatalogDto(
            List<BehaviorChipDto> chips,
            List<String> alreadyTriedStrategies,
            List<String> locations) {

        public BehaviorChipsCatalogDto {
            chips = chips == null ? List.of() : List.copyOf(chips);
            alreadyTriedStrategies = alreadyTriedStrategies == null ? List.of() : List.copyOf(alreadyTriedStrategies);
            locations = locations == null ? List.of() : List.copyOf(locations);
        }
    }

    /** Staff behavior referral submission payload for {@code POST /api/v1/behavior/referrals}. */
    public record BehaviorReferralInput(
            long studentId,
            String behaviorCode,
            String severity,
            String location,
            String summary,
            List<String> alreadyTried) {

        public BehaviorReferralInput {
            alreadyTried = alreadyTried == null ? List.of() : List.copyOf(alreadyTried);
        }
    }

    /** Result returned after creating a staff behavior referral. */
    public record BehaviorReferralResultDto(
            long incidentId,
            String status,
            LocalDate occurredOn) {}
}
