package org.hydrogen.domain.cafeteria;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack;

/**
 * Immutable domain value objects for Cafeteria POS &amp; Child Nutrition Phase 1 ({@code V026}/{@code V027}).
 */
public final class CafeteriaModels {

    private CafeteriaModels() {}

    // ---- District & School Settings (Fund 25 & Deployment Mode) ----------------------------------------

    public record DistrictSettings(
            boolean posEnabled,
            String deploymentMode,
            boolean stateUniversalFreeMeals,
            String fund25Code,
            boolean allowReimbursableNegative,
            int blockAlacarteBelowCents,
            int lowBalanceThresholdCents,
            int shiftVarianceAlertCents,
            boolean autoAddReimbursableOnScan,
            String pinScope,
            int retentionFiscalYears,
            String lowBalanceScheduleCron) {}

    public record UpdateDistrictSettingsRequest(
            boolean posEnabled,
            boolean stateUniversalFreeMeals,
            String fund25Code,
            boolean allowReimbursableNegative,
            int blockAlacarteBelowCents,
            int lowBalanceThresholdCents,
            int shiftVarianceAlertCents,
            boolean autoAddReimbursableOnScan,
            String pinScope,
            int retentionFiscalYears) {}

    public record SchoolSettings(
            long schoolId,
            String schoolName,
            String mealProgramMode,
            String cepGroupCode,
            BigDecimal cepIspPct,
            BigDecimal cepFreeClaimingPct,
            Integer cepCycleStartYear,
            boolean classroomLunchCountEnabled,
            LocalTime lunchCountCutoffTime,
            BigDecimal attendanceFactorPct,
            boolean breakfastEnabled,
            boolean lunchEnabled,
            boolean snackEnabled,
            boolean supperEnabled) {}

    public record UpdateSchoolSettingsRequest(
            long schoolId,
            String mealProgramMode,
            String cepGroupCode,
            boolean classroomLunchCountEnabled,
            LocalTime lunchCountCutoffTime,
            BigDecimal attendanceFactorPct,
            boolean breakfastEnabled,
            boolean lunchEnabled,
            boolean snackEnabled,
            boolean supperEnabled) {}

    public record GlMappingRow(
            long id,
            String mappingKey,
            String categoryCode,
            String debitAccountCode,
            String creditAccountCode,
            String description,
            boolean active) {}

    // ---- Eligibility Desk Dashboard --------------------------------------------------------------------

    public record NextUpItem(
            String kind,
            String label,
            int ageDays,
            String actionLabel,
            String actionHref) {}

    public record EligibilityDeskDashboard(
            long schoolYearId,
            String schoolYearName,
            String deploymentMode,
            int nearMatchesToConfirm,
            int applicationsToReview,
            int carryoverExpiringSoon,
            int verificationCasesOpen,
            boolean verificationSeasonActive,
            String directCertCheckpointLabel,
            boolean directCertCheckpointComplete,
            List<NextUpItem> nextUpItems) {

        public EligibilityDeskDashboard {
            nextUpItems = nextUpItems == null ? List.of() : List.copyOf(nextUpItems);
        }
    }

    // ---- Direct Certification & Household Sibling Extensions -------------------------------------------

    public record DirectCertBatchSummary(
            long id,
            long schoolYearId,
            String checkpointCode,
            String fileName,
            int totalRows,
            int matchedCount,
            int nearMatchCount,
            int siblingExtendedCount,
            int unmatchedCount,
            String importedByName,
            Instant importedAt) {}

    public record DirectCertNearMatchRow(
            long rowId,
            long batchId,
            String uicRaw,
            String rawFirstName,
            String rawLastName,
            LocalDate rawBirthDate,
            String programCode,
            Long candidateStudentId,
            String candidateDisplayName,
            String candidateSisId,
            LocalDate candidateBirthDate,
            BigDecimal matchScore) {}

    public record SiblingExtensionCandidate(
            long householdId,
            String householdLabel,
            long sourceStudentId,
            String sourceStudentName,
            String sourceProgramCode,
            long siblingStudentId,
            String siblingDisplayName,
            String siblingSisId,
            String siblingSchoolName,
            String targetEligibilityStatus) {}

    public record DirectCertImportResult(
            long batchId,
            String checkpointCode,
            String fileName,
            int totalRows,
            int exactMatches,
            int nearMatches,
            int unmatchedCount,
            int siblingExtensionsApplied) {}

    public record DirectCertPageView(
            long schoolYearId,
            String schoolYearName,
            DirectCertBatchSummary lastBatch,
            List<DirectCertBatchSummary> recentBatches,
            List<DirectCertNearMatchRow> pendingNearMatches,
            List<SiblingExtensionCandidate> pendingSiblingExtensions) {

        public DirectCertPageView {
            recentBatches = recentBatches == null ? List.of() : List.copyOf(recentBatches);
            pendingNearMatches = pendingNearMatches == null ? List.of() : List.copyOf(pendingNearMatches);
            pendingSiblingExtensions = pendingSiblingExtensions == null ? List.of() : List.copyOf(pendingSiblingExtensions);
        }
    }

    // ---- Household Applications (FRL & Michigan EBF) ---------------------------------------------------

    public record IncomeLine(String memberName, int amountCents, String frequency) {}

    public record ApplicationSensitivePayload(
            String signerName,
            String lastFourSsn,
            String categoricalCaseNumber,
            String categoricalProgram,
            List<String> adultMemberNames,
            List<IncomeLine> incomes,
            String householdNotes) {

        public ApplicationSensitivePayload {
            adultMemberNames = adultMemberNames == null ? List.of() : List.copyOf(adultMemberNames);
            incomes = incomes == null ? List.of() : List.copyOf(incomes);
        }
    }

    public record SubmitApplicationRequest(
            long schoolYearId,
            String formType,
            Long householdId,
            String householdDisplayLabel,
            String submissionChannel,
            String languageCode,
            int householdSize,
            List<Long> studentIds,
            String signerName,
            String lastFourSsn,
            String categoricalProgram,
            String categoricalCaseNumber,
            List<String> adultMemberNames,
            List<IncomeLine> incomes,
            String householdNotes) {

        public SubmitApplicationRequest {
            studentIds = studentIds == null ? List.of() : List.copyOf(studentIds);
            adultMemberNames = adultMemberNames == null ? List.of() : List.copyOf(adultMemberNames);
            incomes = incomes == null ? List.of() : List.copyOf(incomes);
        }
    }

    public record ReviewApplicationRequest(
            String decisionStatus,
            String reviewerNote) {}

    public record ApplicationSummary(
            long id,
            String applicationNumber,
            long schoolYearId,
            String formType,
            String householdDisplayLabel,
            int childCount,
            int householdSize,
            String submissionChannel,
            String languageCode,
            String computedRecommendation,
            String finalStatus,
            String verificationStatus,
            Instant submittedAt,
            Instant reviewedAt) {}

    public record ApplicationStudentLink(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            String schoolName) {}

    public record ApplicationDetail(
            ApplicationSummary summary,
            List<ApplicationStudentLink> matchedStudents,
            ApplicationSensitivePayload decryptedPayload,
            String reviewerNote,
            String reviewedByName,
            LocalDate prospectiveEffectiveDate) {

        public ApplicationDetail {
            matchedStudents = matchedStudents == null ? List.of() : List.copyOf(matchedStudents);
        }
    }

    // ---- 30-Operating-Day Carryover --------------------------------------------------------------------

    public record CarryoverMonitorRow(
            long eligibilityId,
            long studentId,
            String sisId,
            String displayName,
            long schoolId,
            String schoolName,
            String gradeLevel,
            int currentOperatingDay,
            int operatingDaysLimit,
            LocalDate expiresOn,
            int operatingDaysRemaining,
            boolean warningZone) {}

    public record CarryoverDashboard(
            long schoolYearId,
            String schoolYearName,
            int onCarryoverCount,
            int expiringWithin5DaysCount,
            int renewedThisYearCount,
            List<CarryoverMonitorRow> rows) {

        public CarryoverDashboard {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    // ---- 3% Federal Verification (Oct 1 - Nov 15 & FNS-742) --------------------------------------------

    public record VerificationCaseSummary(
            long id,
            String caseCode,
            long applicationId,
            String applicationNumber,
            String householdDisplayLabel,
            String samplingMethod,
            boolean errorProne,
            String originalStatus,
            String stage,
            LocalDate firstRequestSentOn,
            LocalDate followupSentOn,
            LocalDate responseReceivedOn,
            LocalDate adverseNoticeSentOn,
            LocalDate adverseEffectiveOn,
            String finalResult,
            String notes) {}

    public record VerificationDashboard(
            long schoolYearId,
            String schoolYearName,
            LocalDate deadlineDate,
            int daysRemaining,
            boolean urgentBanner,
            int sampleSize,
            int responsesInCount,
            int noResponseCount,
            int adverseNoticesDueCount,
            List<VerificationCaseSummary> cases) {

        public VerificationDashboard {
            cases = cases == null ? List.of() : List.copyOf(cases);
        }
    }

    public record Fns742Summary(
            long schoolYearId,
            String schoolYearName,
            String samplingMethod,
            int totalSelected,
            int verifiedNoChange,
            int changedFreeToReduced,
            int changedFreeToPaid,
            int changedReducedToFree,
            int changedReducedToPaid,
            int terminatedNoResponse,
            int stillPending) {}

    // ---- CEP ISP x 1.6 & Grouping Simulator ------------------------------------------------------------

    public record CepSchoolRow(
            long schoolId,
            String schoolName,
            Integer identifiedStudents,
            int enrolledStudents,
            boolean suppressedSmallN,
            BigDecimal ispPct,
            BigDecimal freeClaimingPct,
            BigDecimal paidClaimingPct,
            boolean eligibleForCep) {}

    public record CepDashboard(
            long schoolYearId,
            String schoolYearName,
            boolean tier3Viewer,
            BigDecimal districtIspPct,
            BigDecimal districtClaimingPct,
            int schoolsAtOrAbove25Count,
            int schoolsBelow25Count,
            List<CepSchoolRow> schools) {

        public CepDashboard {
            schools = schools == null ? List.of() : List.copyOf(schools);
        }
    }

    public record CepSimulationView(
            String groupName,
            boolean tier3Viewer,
            ChildNutritionCompliancePack.CepGroupSimulation simulation) {}

    // ---- Student Profile Cafeteria Pivot ---------------------------------------------------------------

    public record OperationalAllergyChip(
            String sourceKind,
            String label,
            boolean hardStop,
            List<String> allergenTags) {

        public OperationalAllergyChip {
            allergenTags = allergenTags == null ? List.of() : List.copyOf(allergenTags);
        }
    }

    public record StudentEligibilityRecord(
            long id,
            long studentId,
            long schoolYearId,
            String schoolYearName,
            String eligibilityStatus,
            String basisCode,
            boolean carryover,
            LocalDate carryoverExpiresOn,
            boolean cepIdentified,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            String verificationStatus,
            Instant determinedAt) {}

    public record StudentCafeteriaProfile(
            long studentId,
            boolean canViewOperational,
            boolean canViewConfidential,
            List<OperationalAllergyChip> safetyChips,
            StudentEligibilityRecord confidentialEligibility) {

        public StudentCafeteriaProfile {
            safetyChips = safetyChips == null ? List.of() : List.copyOf(safetyChips);
        }
    }

    // ---- Parent Portal Meal Benefits Card (ZERO Overt Identification!) ---------------------------------

    /**
     * Strictly neutral read-only Parent Portal card model.
     *
     * <p>NEVER carries "Free", "Reduced", or "Paid" determination text! Status is strictly one of
     * {@code not_started}, {@code submitted}, {@code more_info_needed}, or {@code decision_ready}.
     * The actual determination appears ONLY inside the downloadable PDF notice.
     */
    public record PortalMealBenefitsCard(
            boolean moduleEnabled,
            long studentId,
            String schoolYearName,
            String formTitle,
            String statusCode,
            String statusLabel,
            boolean actionNeeded,
            boolean canDownloadNoticePdf,
            String applicationNumber,
            LocalDate lastUpdatedOn) {

        public static PortalMealBenefitsCard disabled(long studentId) {
            return new PortalMealBenefitsCard(
                    false, studentId, "", "Meal Benefits Application",
                    "not_started", "Not started", false, false, null, null);
        }
    }
}
