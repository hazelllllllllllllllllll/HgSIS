package org.hydrogen.domain.academics;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable domain models, permission constants, and Michigan statutory code tables for
 * Section 21f virtual course entitlement, parent consent, 8 statutory denial grounds,
 * certificated mentor validation, and 4-week Count Day Wed-Tue two-way interaction logs
 * ({@code V066}, {@code MCL 388.1621f}, Michigan Pupil Accounting Manual § 5-O-D).
 */
public final class Section21fModels {

    private Section21fModels() {}

    public static final String PERM_SECTION_21F_MANAGE = "academics.section_21f_manage";
    public static final String PERM_VIRTUAL_TWI_LOG = "attendance.virtual_twi_log";

    /** The 8 exclusive statutory grounds for denying a virtual course request under MCL 388.1621f(5). */
    public static final Map<String, String> STATUTORY_DENIAL_REASONS = buildStatutoryDenialReasons();

    /** Allowed two-way interaction channels under Michigan Pupil Accounting Manual § 5-O-D. */
    public static final Map<String, String> TWI_CHANNELS = buildTwiChannels();

    private static Map<String, String> buildStatutoryDenialReasons() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("previously_gained_credit",
                "Student previously gained credit for the course");
        map.put("not_capable_generating_credit",
                "Course is not capable of generating academic credit");
        map.put("inconsistent_with_grad_plan",
                "Course is inconsistent with remaining graduation requirements or career interests");
        map.put("not_enrolled_prior_term",
                "Student was not enrolled in a Michigan public school in the immediately preceding term");
        map.put("failed_previous_virtual",
                "Student previously failed a virtual course in the same subject area");
        map.put("missing_prerequisite",
                "Student lacks the required prerequisite knowledge or skills");
        map.put("cost_exceeds_statutory_cap",
                "Course cost exceeds the statutory per-course funding cap (6.67% of minimum foundation allowance)");
        map.put("enrollment_limit_exceeded",
                "Request exceeds the statutory two-virtual-course-per-term entitlement without district/EDP approval");
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, String> buildTwiChannels() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("email", "Email");
        map.put("lms_message", "LMS Message");
        map.put("video_call", "Video Call");
        map.put("phone", "Phone Call");
        map.put("in_person", "In Person");
        map.put("break_waiver", "4+ Day Break Waiver");
        return Collections.unmodifiableMap(map);
    }

    // ---- Commands --------------------------------------------------------------------------------------

    public record SubmitRequestCmd(
            long studentId,
            long schoolYearId,
            String termCode,
            long courseId,
            String providerName,
            boolean parentConsentGiven,
            Long parentConsentByGuardianId,
            Instant parentConsentAt,
            boolean edpAligned,
            String notes) {}

    public record LogTwiCmd(
            Long section21fRequestId,
            long studentId,
            Long sectionId,
            Long countDayAuditId,
            int countWeekNumber,
            LocalDate weekStartsOn,
            LocalDate weekEndsOn,
            long mentorUserId,
            Instant interactionAt,
            String channel,
            boolean twoWayVerified,
            Instant studentRespondedAt,
            String courseContentSummary,
            boolean fourDayBreakWaiver) {}

    // ---- Options ---------------------------------------------------------------------------------------

    public record SchoolOption(
            long id,
            String code,
            String name) {}

    public record SchoolYearOption(
            long id,
            String name,
            LocalDate startDate,
            LocalDate endDate,
            boolean active) {}

    public record StudentOption(
            long studentId,
            long schoolId,
            String schoolName,
            String displayName,
            String localId,
            String gradeLevel,
            LocalDate birthDate,
            boolean adultStudent) {}

    public record CourseOption(
            long id,
            String courseCode,
            String title,
            String deliveryMode,
            String providerName) {}

    public record CertificatedMentorOption(
            long userId,
            String displayName,
            String email,
            String pic,
            String credentialSummary) {}

    public record CountDayAuditOption(
            long id,
            long schoolYearId,
            String cycleKind,
            LocalDate countDate,
            String status) {}

    // ---- Views & Compliance Summaries ------------------------------------------------------------------

    public record Section21fRequestView(
            long id,
            long studentId,
            String studentName,
            String localId,
            String gradeLevel,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String schoolYearName,
            String termCode,
            long courseId,
            String courseCode,
            String courseTitle,
            String providerName,
            boolean parentConsentGiven,
            Long parentConsentByGuardianId,
            String consentGuardianName,
            Instant parentConsentAt,
            Long mentorUserId,
            String mentorName,
            String mentorPic,
            boolean exceedsTwoCourseCap,
            boolean edpAligned,
            String status,
            String denialReasonCode,
            String denialReasonLabel,
            LocalDate denialWrittenNoticeSentOn,
            boolean isdAppealRightsIncluded,
            Long decidedByUserId,
            String decidedByName,
            Instant decidedAt,
            String notes,
            Instant createdAt,
            Instant updatedAt) {}

    public record TwoWayInteractionView(
            long id,
            Long section21fRequestId,
            long studentId,
            String studentName,
            String localId,
            long schoolId,
            Long sectionId,
            Long countDayAuditId,
            int countWeekNumber,
            LocalDate weekStartsOn,
            LocalDate weekEndsOn,
            long mentorUserId,
            String mentorName,
            String mentorPic,
            Instant interactionAt,
            String channel,
            boolean twoWayVerified,
            Instant studentRespondedAt,
            String courseContentSummary,
            boolean fourDayBreakWaiver,
            Instant createdAt) {}

    public record TwiWeekStatus(
            int weekNumber,
            LocalDate weekStartsOn,
            LocalDate weekEndsOn,
            boolean satisfied,
            boolean breakWaiver,
            String channel,
            Instant interactionAt,
            String mentorName) {}

    public record TwiComplianceSummary(
            long studentId,
            String studentName,
            String localId,
            String gradeLevel,
            long schoolId,
            String schoolName,
            LocalDate countDate,
            int completedWeeks,
            boolean compliant,
            List<TwiWeekStatus> weeks) {

        public TwiComplianceSummary {
            weeks = weeks == null ? List.of() : List.copyOf(weeks);
        }
    }

    public record Section21fDashboard(
            List<SchoolOption> schools,
            List<SchoolYearOption> schoolYears,
            List<StudentOption> studentOptions,
            List<CourseOption> courseOptions,
            List<CertificatedMentorOption> mentorOptions,
            List<CountDayAuditOption> countDayAudits,
            LocalDate activeCountDate,
            List<Section21fRequestView> requests,
            List<TwoWayInteractionView> recentInteractions,
            List<TwiComplianceSummary> twiComplianceSummaries,
            int pendingRequestCount,
            int approvedOrEnrolledCount,
            int deniedCount,
            int twiCompliantStudentCount,
            int twiNonCompliantStudentCount,
            boolean canManageRequests,
            boolean canLogTwi) {

        public Section21fDashboard {
            schools = schools == null ? List.of() : List.copyOf(schools);
            schoolYears = schoolYears == null ? List.of() : List.copyOf(schoolYears);
            studentOptions = studentOptions == null ? List.of() : List.copyOf(studentOptions);
            courseOptions = courseOptions == null ? List.of() : List.copyOf(courseOptions);
            mentorOptions = mentorOptions == null ? List.of() : List.copyOf(mentorOptions);
            countDayAudits = countDayAudits == null ? List.of() : List.copyOf(countDayAudits);
            requests = requests == null ? List.of() : List.copyOf(requests);
            recentInteractions = recentInteractions == null ? List.of() : List.copyOf(recentInteractions);
            twiComplianceSummaries = twiComplianceSummaries == null ? List.of() : List.copyOf(twiComplianceSummaries);
        }
    }
}
