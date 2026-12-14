package org.hydrogen.domain.counseling;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.spi.counseling.CounselingCompliancePack.CareerPathwaySpec;
import org.hydrogen.spi.grading.GraduationAudit;

/** Immutable domain models for Counseling Caseloads, Michigan 7-12 EDP, Tier-2 Desk, and Tier-3 Notes (Phase 1). */
public final class CounselingModels {

    private CounselingModels() {}

    // ---- Shared reference options -----------------------------------------------------------------------

    public record StaffOption(long userId, String displayName, String email) {}

    public record CourseOption(
            long courseId,
            String courseCode,
            String title,
            BigDecimal credits,
            String mmcRequirementArea) {}

    // ---- Caseload rules, overrides & workbench ----------------------------------------------------------

    public record CaseloadRule(
            long id,
            long schoolId,
            long schoolYearId,
            long counselorUserId,
            String counselorName,
            String ruleName,
            int priority,
            List<String> gradeLevels,
            String lastNameStart,
            String lastNameEnd,
            Integer graduationCohortYear,
            String customFieldKey,
            String customFieldValue,
            boolean active,
            int projectedStudentCount) {

        public CaseloadRule {
            gradeLevels = gradeLevels == null ? List.of() : List.copyOf(gradeLevels);
        }

        public String lastNameRangeLabel() {
            if (lastNameStart == null && lastNameEnd == null) {
                return "All names";
            }
            return (lastNameStart == null ? "" : lastNameStart) + "-" + (lastNameEnd == null ? "" : lastNameEnd);
        }

        public String gradeSummaryLabel() {
            return gradeLevels.isEmpty() ? "All grades" : String.join(", ", gradeLevels);
        }
    }

    public record SaveRuleRequest(
            Long ruleId,
            long schoolId,
            Long schoolYearId,
            long counselorUserId,
            String ruleName,
            int priority,
            List<String> gradeLevels,
            String lastNameStart,
            String lastNameEnd,
            Integer graduationCohortYear,
            String customFieldKey,
            String customFieldValue) {

        public SaveRuleRequest {
            gradeLevels = gradeLevels == null ? List.of() : List.copyOf(gradeLevels);
        }
    }

    public record CaseloadOverride(
            long id,
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            long schoolId,
            long schoolYearId,
            long counselorUserId,
            String counselorName,
            boolean primary,
            String assignmentReason,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            String notes,
            boolean active) {}

    public record AssignOverrideRequest(
            long studentId,
            long schoolId,
            Long schoolYearId,
            long counselorUserId,
            boolean primary,
            String assignmentReason,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            String notes) {}

    public record ResolvedCounselor(
            long counselorUserId,
            String counselorName,
            String assignmentSource,
            String ruleOrReason) {}

    public record CounselorHeadcount(
            long counselorUserId,
            String counselorName,
            int ruleCount,
            int overrideInCount,
            int totalCount) {}

    public record UnassignedStudent(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel) {}

    public record CaseloadDryRunPreview(
            long schoolId,
            long schoolYearId,
            String schoolYearName,
            int totalEnrolled,
            int unassignedCount,
            List<CounselorHeadcount> headcounts,
            List<UnassignedStudent> unassignedStudents,
            Map<Long, Integer> countByRuleId) {

        public CaseloadDryRunPreview {
            headcounts = headcounts == null ? List.of() : List.copyOf(headcounts);
            unassignedStudents = unassignedStudents == null ? List.of() : List.copyOf(unassignedStudents);
            countByRuleId = countByRuleId == null ? Map.of() : Map.copyOf(countByRuleId);
        }
    }

    public record CaseloadStudentRow(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String assignmentSource,
            String counselorName,
            boolean edpRequired,
            String edpStatus,
            String primaryPathwayLabel,
            String mmcStatus,
            String mmcSummaryNote,
            boolean hasActiveMtss,
            String nextStep) {}

    public record CaseloadWorkbenchView(
            long schoolYearId,
            String schoolYearName,
            String scopeHeadline,
            int onCaseloadCount,
            int edpNeededCount,
            int mmcActionNeededCount,
            int referralsAwaitingReview,
            int conferencesThisMonth,
            List<CaseloadStudentRow> rows) {

        public CaseloadWorkbenchView {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    // ---- Michigan 7-12 EDP, 4-Year Plan & Personal Curriculum -------------------------------------------

    public record StudentEdpRecord(
            long id,
            long studentId,
            long schoolId,
            long schoolYearId,
            String schoolYearName,
            String primaryPathwayCode,
            String primaryPathwayLabel,
            String secondaryPathwayCode,
            String secondaryPathwayLabel,
            String postsecondaryGoalCode,
            String postsecondaryGoalLabel,
            List<String> careerInterests,
            String externalPortfolioUrl,
            boolean personalCurriculumActive,
            String status,
            LocalDate reviewedOn,
            String reviewedByName,
            Instant studentAcknowledgedAt,
            Instant guardianAcknowledgedAt,
            Long guardianAcknowledgedById,
            String counselorSummary) {

        public StudentEdpRecord {
            careerInterests = careerInterests == null ? List.of() : List.copyOf(careerInterests);
        }
    }

    public record PlannedCourseItem(
            long id,
            long edpId,
            long studentId,
            String targetGradeLevel,
            String termSlot,
            Long courseId,
            String courseCode,
            String courseTitle,
            String mmcRequirementArea,
            BigDecimal plannedCredits,
            String status,
            int sortOrder) {}

    public record PersonalCurriculumOverrideRecord(
            long id,
            long studentId,
            long schoolId,
            String mmcRequirementArea,
            String areaLabel,
            BigDecimal requiredCredits,
            String modificationBasis,
            String modificationBasisLabel,
            LocalDate parentRequestedOn,
            LocalDate approvedOn,
            Long approvedByUserId,
            String approvedByName,
            LocalDate annualReviewDueOn,
            String rationale,
            boolean active) {}

    public record DualMmcAreaRow(
            String area,
            String label,
            BigDecimal required,
            BigDecimal earned,
            BigDecimal projected,
            boolean earnedMet,
            boolean projectedMet,
            boolean hasPersonalCurriculum,
            boolean hasUnrecoveredFailure) {}

    public record StudentEdpWorkspace(
            long studentId,
            long schoolYearId,
            String schoolYearName,
            StudentEdpRecord edp,
            ResolvedCounselor assignedCounselor,
            List<CareerPathwaySpec> availablePathways,
            Map<String, List<PlannedCourseItem>> plannedByGrade,
            Map<String, BigDecimal> plannedCreditsByGrade,
            List<DualMmcAreaRow> mmcAreas,
            GraduationAudit earnedAudit,
            GraduationAudit projectedAudit,
            boolean seniorYearMathPlanned,
            List<PersonalCurriculumOverrideRecord> personalCurriculumOverrides,
            List<CourseOption> catalogCourses) {

        public StudentEdpWorkspace {
            availablePathways = availablePathways == null ? List.of() : List.copyOf(availablePathways);
            plannedByGrade = plannedByGrade == null ? Map.of() : Map.copyOf(plannedByGrade);
            plannedCreditsByGrade = plannedCreditsByGrade == null ? Map.of() : Map.copyOf(plannedCreditsByGrade);
            mmcAreas = mmcAreas == null ? List.of() : List.copyOf(mmcAreas);
            personalCurriculumOverrides = personalCurriculumOverrides == null ? List.of() : List.copyOf(personalCurriculumOverrides);
            catalogCourses = catalogCourses == null ? List.of() : List.copyOf(catalogCourses);
        }

        public int mmcAreasShortProjected() {
            int count = 0;
            for (DualMmcAreaRow row : mmcAreas) {
                if (!row.projectedMet()) {
                    count++;
                }
            }
            return count;
        }
    }

    public record SaveEdpRequest(
            String primaryPathwayCode,
            String secondaryPathwayCode,
            String postsecondaryGoalCode,
            List<String> careerInterests,
            String externalPortfolioUrl,
            String counselorSummary) {

        public SaveEdpRequest {
            careerInterests = careerInterests == null ? List.of() : List.copyOf(careerInterests);
        }
    }

    public record AddPlannedCourseRequest(
            String targetGradeLevel,
            String termSlot,
            Long courseId,
            String courseCode,
            String courseTitle,
            String mmcRequirementArea,
            BigDecimal plannedCredits) {}

    public record SavePersonalCurriculumRequest(
            String mmcRequirementArea,
            BigDecimal requiredCredits,
            String modificationBasis,
            LocalDate parentRequestedOn,
            LocalDate approvedOn,
            LocalDate annualReviewDueOn,
            String rationale) {}

    public record EdpTrackerRow(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            String schoolName,
            String counselorName,
            String status,
            String primaryPathwayLabel,
            boolean personalCurriculumActive,
            LocalDate reviewedOn,
            boolean studentAcknowledged,
            boolean guardianAcknowledged,
            BigDecimal plannedCreditsTotal) {}

    public record EdpTrackerView(
            long schoolYearId,
            String schoolYearName,
            int totalRequiredStudents,
            int reviewedCount,
            int inProgressCount,
            int notStartedCount,
            int personalCurriculumCount,
            BigDecimal completionPercent,
            List<EdpTrackerRow> rows) {

        public EdpTrackerView {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    /** Parent / Student Portal read-only EDP summary (FERPA Age-18 gated; zero Tier-2/3 data). */
    public record PortalEdpSummary(
            boolean moduleEnabled,
            boolean edpRequiredForGrade,
            long studentId,
            String schoolYearName,
            String assignedCounselorName,
            String status,
            String primaryPathwayLabel,
            String secondaryPathwayLabel,
            String postsecondaryGoalLabel,
            List<String> careerInterests,
            LocalDate reviewedOn,
            boolean allowPortalAck,
            Instant studentAcknowledgedAt,
            Instant guardianAcknowledgedAt,
            Map<String, List<PlannedCourseItem>> plannedByGrade,
            List<DualMmcAreaRow> mmcAreas,
            BigDecimal earnedCredits,
            BigDecimal projectedCredits,
            BigDecimal requiredCredits) {

        public PortalEdpSummary {
            careerInterests = careerInterests == null ? List.of() : List.copyOf(careerInterests);
            plannedByGrade = plannedByGrade == null ? Map.of() : Map.copyOf(plannedByGrade);
            mmcAreas = mmcAreas == null ? List.of() : List.copyOf(mmcAreas);
        }

        public static PortalEdpSummary disabled(long studentId) {
            return new PortalEdpSummary(false, false, studentId, "", null, "not_started",
                    null, null, null, List.of(), null, false, null, null,
                    Map.of(), List.of(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
    }

    // ---- Tier-2 Counseling Desk: Conferences, Postsecondary, Referrals ----------------------------------

    public record ConferenceLogRecord(
            long id,
            long studentId,
            String studentDisplayName,
            String sisId,
            long schoolId,
            long schoolYearId,
            LocalDate occurredOn,
            String contactMethod,
            String topicCategory,
            Long guardianId,
            String attendeesText,
            String summary,
            LocalDate followUpDueOn,
            String recordedByName,
            Instant createdAt) {}

    public record LogConferenceRequest(
            long studentId,
            LocalDate occurredOn,
            String contactMethod,
            String topicCategory,
            Long guardianId,
            String attendeesText,
            String summary,
            LocalDate followUpDueOn) {}

    public record PostsecondaryMilestoneRecord(
            long id,
            long studentId,
            long schoolId,
            long schoolYearId,
            String milestoneType,
            String institutionOrProgram,
            String status,
            LocalDate targetDate,
            LocalDate completedOn,
            BigDecimal awardAmountUsd,
            String notes,
            String recordedByName) {}

    public record SavePostsecondaryRequest(
            long studentId,
            String milestoneType,
            String institutionOrProgram,
            String status,
            LocalDate targetDate,
            LocalDate completedOn,
            BigDecimal awardAmountUsd,
            String notes) {}

    public record SupportReferralRecord(
            long id,
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String referralType,
            String status,
            String concernSummary,
            String mtssEvidenceJson,
            String submittedByName,
            Instant submittedAt,
            String reviewedByName,
            Instant reviewedAt,
            Long linkedSupportPlanId,
            String decisionNote) {}

    public record SubmitReferralRequest(
            long studentId,
            String referralType,
            String concernSummary) {}

    public record ReferralsQueueView(
            int awaitingReviewCount,
            int sentToSpecialEdCount,
            List<SupportReferralRecord> referrals) {

        public ReferralsQueueView {
            referrals = referrals == null ? List.of() : List.copyOf(referrals);
        }
    }

    public record StudentCounselingSummaryView(
            long studentId,
            ResolvedCounselor assignedCounselor,
            StudentEdpRecord edp,
            boolean edpRequired,
            BigDecimal earnedCredits,
            BigDecimal projectedCredits,
            String mmcStatus,
            List<ConferenceLogRecord> recentConferences,
            List<PostsecondaryMilestoneRecord> milestones,
            List<SupportReferralRecord> referrals) {

        public StudentCounselingSummaryView {
            recentConferences = recentConferences == null ? List.of() : List.copyOf(recentConferences);
            milestones = milestones == null ? List.of() : List.copyOf(milestones);
            referrals = referrals == null ? List.of() : List.copyOf(referrals);
        }
    }

    // ---- Tier-3 Confidential Counselor Notes & Explicit Grants ------------------------------------------

    /** Metadata-only view shown on default locked GET — NEVER carries plaintext or ciphertext. */
    public record ConfidentialNoteMetadata(
            long id,
            long studentId,
            long schoolId,
            String noteType,
            String title,
            String kekVersion,
            String authorName,
            Instant createdAt) {}

    /** On-demand decrypted view shown ONLY in POST response with Cache-Control: no-store. */
    public record DecryptedConfidentialNote(
            long id,
            long studentId,
            long schoolId,
            String noteType,
            String title,
            String bodyPlaintext,
            String kekVersion,
            String authorName,
            Instant createdAt) {}

    public record CounselingAccessGrantRecord(
            long id,
            long studentId,
            long userId,
            String userName,
            String grantLevel,
            String reason,
            String grantedByName,
            Instant grantedAt,
            Instant expiresAt,
            Instant revokedAt) {}

    /** Thrown when a Personal Curriculum override violates state statutory floors. */
    public static final class PersonalCurriculumValidationException extends IllegalArgumentException {

        private final List<String> problems;

        public PersonalCurriculumValidationException(List<String> problems) {
            super(problems == null || problems.isEmpty()
                    ? "Personal Curriculum override failed statutory validation."
                    : String.join(" ", problems));
            this.problems = problems == null ? List.of() : List.copyOf(problems);
        }

        public List<String> problems() {
            return problems;
        }
    }

    // ---- Valid constants for domain validation ----------------------------------------------------------

    public static final Set<String> VALID_EDP_GRADES = Set.of("08", "09", "10", "11", "12");
    public static final Set<String> VALID_MMC_AREAS = Set.of(
            "ela", "math", "science", "social_studies", "world_language", "vp_arts", "pe_health", "elective");
    public static final Set<String> VALID_POSTSECONDARY_GOALS = Set.of(
            "four_year_university", "community_college", "apprenticeship_trades",
            "cte_certification", "military", "workforce", "undecided");
    public static final Set<String> VALID_ASSIGNMENT_REASONS = Set.of(
            "manual_override", "sibling_alignment", "academy_cohort",
            "special_program", "temporary_coverage", "secondary_specialist");
    public static final Set<String> VALID_CONTACT_METHODS = Set.of(
            "in_person", "phone", "video", "email", "home_visit");
    public static final Set<String> VALID_CONFERENCE_TOPICS = Set.of(
            "academic_progress", "edp_career", "attendance", "mtss_irip",
            "behavior_support", "college_financial_aid", "family_coordination", "other");
    public static final Set<String> VALID_MILESTONE_TYPES = Set.of(
            "college_application", "fafsa", "scholarship", "cte_credential",
            "dual_enrollment", "work_based_learning", "military_enlistment", "recommendation_letter");
    public static final Set<String> VALID_MILESTONE_STATUSES = Set.of(
            "planned", "in_progress", "submitted", "accepted", "completed", "awarded", "declined");
    public static final Set<String> VALID_REFERRAL_TYPES = Set.of("plan_504", "iep_evaluation");
    public static final Set<String> VALID_REFERRAL_STATUSES = Set.of(
            "submitted", "under_review", "accepted_plan_started", "declined_continue_mtss", "withdrawn");
}
