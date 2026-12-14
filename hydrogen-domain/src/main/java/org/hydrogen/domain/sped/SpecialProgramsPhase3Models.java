package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable Phase 3 domain records and commands for the Special Programs Suite:
 * <ul>
 *   <li>English Learners ({@code dbo.student_el_profiles}): Home Language Survey, WIDA ACCESS composite/domain
 *       scores, 4-year FLEP monitoring, and Multilingual Title III Parent Notice View
 *       ({@code en}/{@code es}/{@code ar} RTL/{@code bn});</li>
 *   <li>Special Program Enrollments ({@code dbo.student_program_enrollments}): Gifted &amp; Talented ALP,
 *       Title I Targeted/Schoolwide, Section 31a At-Risk, and Migrant Education;</li>
 *   <li>Tier-3B Sealed Liaison Compartment ({@code dbo.student_stability_cases},
 *       {@code dbo.student_stability_access_grants}): McKinney-Vento Homeless &amp; Foster Care cases with
 *       AES-256-GCM encrypted liaison narratives and explicit time-limited grants.</li>
 * </ul>
 */
public final class SpecialProgramsPhase3Models {

    private SpecialProgramsPhase3Models() {}

    // ---- 1. English Learners (EL / Home Language Survey / WIDA ACCESS / 4-Year FLEP / Title III) -------

    public record StudentElProfile(
            long id,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String homeLanguageCode,
            String primaryLanguageCode,
            LocalDate hlsCompletedOn,
            String elStatus,
            LocalDate entryDate,
            LocalDate exitDate,
            Integer flepMonitoringYear,
            LocalDate flepMonitoringEndsOn,
            Integer latestWidaYear,
            BigDecimal widaCompositeScore,
            BigDecimal widaListeningScore,
            BigDecimal widaSpeakingScore,
            BigDecimal widaReadingScore,
            BigDecimal widaWritingScore,
            String titleIiiProgramCode,
            boolean parentWaivedElServices,
            LocalDate lastTitleIiiNoticeOn,
            Long linkedElPlanId,
            Instant createdAt,
            Instant updatedAt) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }

        public boolean isActiveEl() {
            return "active_el".equalsIgnoreCase(elStatus);
        }

        public boolean isFlepMonitoring() {
            return "flep_monitoring".equalsIgnoreCase(elStatus);
        }

        public String elStatusLabel() {
            if (elStatus == null || elStatus.isBlank()) {
                return "";
            }
            return switch (elStatus.toLowerCase(Locale.ROOT)) {
                case "initial_screening" -> "Initial Screening";
                case "active_el" -> parentWaivedElServices
                        ? "Active EL (Parent Waived Services)"
                        : "Active English Learner";
                case "flep_monitoring" -> flepMonitoringYear != null
                        ? "FLEP Monitoring (Year " + flepMonitoringYear + " of 4)"
                        : "FLEP Monitoring";
                case "exited_monitored" -> "Reclassified / Monitoring Complete";
                case "never_el" -> "Never EL";
                default -> elStatus;
            };
        }
    }

    public record UpsertElProfileCommand(
            long studentId,
            Long schoolId,
            String homeLanguageCode,
            String primaryLanguageCode,
            LocalDate hlsCompletedOn,
            String elStatus,
            LocalDate entryDate,
            LocalDate exitDate,
            Integer flepMonitoringYear,
            LocalDate flepMonitoringEndsOn,
            Integer latestWidaYear,
            BigDecimal widaCompositeScore,
            BigDecimal widaListeningScore,
            BigDecimal widaSpeakingScore,
            BigDecimal widaReadingScore,
            BigDecimal widaWritingScore,
            String titleIiiProgramCode,
            boolean parentWaivedElServices,
            LocalDate lastTitleIiiNoticeOn,
            Long linkedElPlanId) {}

    public record RecordWidaScoresCommand(
            int widaYear,
            BigDecimal compositeScore,
            BigDecimal listeningScore,
            BigDecimal speakingScore,
            BigDecimal readingScore,
            BigDecimal writingScore,
            LocalDate titleIiiNoticeDate) {}

    public record AdvanceFlepMonitoringCommand(
            LocalDate exitDate,
            Integer targetMonitoringYear,
            LocalDate monitoringEndsOn) {}

    public record ElDashboardSummary(
            int totalProfiles,
            int initialScreeningCount,
            int activeElCount,
            int flepMonitoringCount,
            int exitedMonitoredCount,
            int parentWaivedCount,
            int missingAnnualNoticeCount,
            List<StudentElProfile> profiles) {

        public ElDashboardSummary {
            profiles = profiles == null ? List.of() : List.copyOf(profiles);
        }
    }

    /** Multilingual Title III parent notification view ({@code en}/{@code es}/{@code ar} RTL/{@code bn}). */
    public record TitleIiiNoticeView(
            long profileId,
            String districtName,
            String schoolName,
            long studentId,
            String studentSisId,
            String studentFullName,
            String gradeLevel,
            String languageCode,
            boolean rtl,
            String noticeHeading,
            String greetingLine,
            String identificationSummary,
            String assessmentSummary,
            String programDescription,
            String parentRightsStatement,
            String homeLanguageCode,
            String primaryLanguageCode,
            String elStatus,
            Integer flepMonitoringYear,
            Integer latestWidaYear,
            BigDecimal widaCompositeScore,
            BigDecimal widaListeningScore,
            BigDecimal widaSpeakingScore,
            BigDecimal widaReadingScore,
            BigDecimal widaWritingScore,
            String titleIiiProgramCode,
            boolean parentWaivedElServices,
            LocalDate lastTitleIiiNoticeOn,
            LocalDate generatedOn) {}

    // ---- 2. Special Program Enrollments (Gifted ALP, Title I, Section 31a, Migrant Ed) -----------------

    public record StudentProgramEnrollment(
            long id,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String schoolYearName,
            String programCode,
            String status,
            LocalDate identifiedOn,
            LocalDate exitedOn,
            String areaOrFocus,
            Long linkedSupportPlanId,
            Long coordinatorUserId,
            String coordinatorName,
            String summaryJson,
            Instant createdAt,
            Instant updatedAt) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }

        public boolean isActive() {
            return "active".equalsIgnoreCase(status);
        }

        public String programLabel() {
            if (programCode == null || programCode.isBlank()) {
                return "";
            }
            return switch (programCode.toLowerCase(Locale.ROOT)) {
                case "gifted_alp" -> "Gifted & Talented (ALP)";
                case "title_i_targeted" -> "Title I Targeted Assistance";
                case "title_i_schoolwide" -> "Title I Schoolwide";
                case "migrant_ed" -> "Migrant Education";
                case "section_31a" -> "Section 31a At-Risk";
                default -> programCode;
            };
        }
    }

    public record CreateProgramEnrollmentCommand(
            long studentId,
            Long schoolId,
            Long schoolYearId,
            String programCode,
            String status,
            LocalDate identifiedOn,
            String areaOrFocus,
            Long linkedSupportPlanId,
            Long coordinatorUserId,
            String summaryJson) {}

    public record UpdateProgramEnrollmentCommand(
            String status,
            LocalDate exitedOn,
            String areaOrFocus,
            Long linkedSupportPlanId,
            Long coordinatorUserId,
            String summaryJson) {}

    public record ProgramEnrollmentDashboard(
            int totalEnrollments,
            int activeCount,
            int monitoringCount,
            int exitedCount,
            int giftedAlpCount,
            int titleICount,
            int section31aCount,
            int migrantEdCount,
            List<StudentProgramEnrollment> enrollments) {

        public ProgramEnrollmentDashboard {
            enrollments = enrollments == null ? List.of() : List.copyOf(enrollments);
        }
    }

    // ---- 3. Tier-3B Sealed Liaison Compartment (McKinney-Vento Homeless & Foster Care) -----------------

    /**
     * Metadata-only projection of a Tier-3B sealed stability case.
     * NEVER carries plaintext or raw ciphertext.
     */
    public record StabilityCaseSummary(
            long id,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            String gradeLevel,
            long schoolYearId,
            String schoolYearName,
            String programType,
            String status,
            LocalDate identifiedOn,
            LocalDate exitedOn,
            String nighttimeResidenceCode,
            boolean unaccompaniedYouth,
            long schoolOfOriginId,
            String schoolOfOriginName,
            LocalDate bestInterestDeterminedOn,
            Long linkedTransportArrangementId,
            long liaisonUserId,
            String liaisonDisplayName,
            boolean hasEncryptedNotes,
            String kekVersion,
            Instant createdAt,
            Instant updatedAt) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }

        public boolean isActive() {
            return "active".equalsIgnoreCase(status);
        }

        public String programLabel() {
            if (programType == null) {
                return "";
            }
            return switch (programType.toLowerCase(Locale.ROOT)) {
                case "mckinney_vento" -> "McKinney-Vento Homeless";
                case "foster_care" -> "Foster Care";
                default -> programType;
            };
        }

        public String nighttimeResidenceLabel() {
            if (nighttimeResidenceCode == null || nighttimeResidenceCode.isBlank()) {
                return "";
            }
            return switch (nighttimeResidenceCode.toLowerCase(Locale.ROOT)) {
                case "doubled_up" -> "Doubled-Up Housing";
                case "shelter_transitional" -> "Shelter / Transitional Housing";
                case "hotel_motel" -> "Hotel / Motel";
                case "unsheltered" -> "Unsheltered";
                case "foster_home" -> "Foster Home";
                case "group_home" -> "Group Home";
                default -> nighttimeResidenceCode;
            };
        }
    }

    public record StabilityAccessGrant(
            long id,
            long stabilityCaseId,
            long userId,
            String userDisplayName,
            String userEmail,
            long grantedByUserId,
            String grantedByDisplayName,
            Instant grantedAt,
            Instant expiresAt,
            Instant revokedAt,
            boolean active) {}

    /** Tier-3B-only decrypted stability case view. */
    public record DecryptedStabilityCase(
            StabilityCaseSummary summary,
            String decryptedNotes,
            List<StabilityAccessGrant> accessGrants) {

        public DecryptedStabilityCase {
            Objects.requireNonNull(summary, "summary");
            accessGrants = accessGrants == null ? List.of() : List.copyOf(accessGrants);
        }
    }

    public record CreateStabilityCaseCommand(
            long studentId,
            Long schoolYearId,
            String programType,
            LocalDate identifiedOn,
            String nighttimeResidenceCode,
            boolean unaccompaniedYouth,
            Long schoolOfOriginId,
            LocalDate bestInterestDeterminedOn,
            Long linkedTransportArrangementId,
            Long liaisonUserId,
            String notesPlaintext) {}

    public record UpdateStabilityCaseCommand(
            String status,
            LocalDate exitedOn,
            String nighttimeResidenceCode,
            Boolean unaccompaniedYouth,
            Long schoolOfOriginId,
            LocalDate bestInterestDeterminedOn,
            Long linkedTransportArrangementId,
            Long liaisonUserId,
            String notesPlaintext) {}

    public record GrantStabilityAccessCommand(
            long targetUserId,
            Instant expiresAt) {}

    public record StabilityLiaisonDashboard(
            int totalCases,
            int activeCases,
            int endedCases,
            int mckinneyVentoActiveCount,
            int fosterCareActiveCount,
            int unaccompaniedYouthCount,
            int transportLinkedCount,
            boolean canManageMcKinneyVento,
            boolean canManageFosterCare,
            List<StabilityCaseSummary> cases) {

        public StabilityLiaisonDashboard {
            cases = cases == null ? List.of() : List.copyOf(cases);
        }
    }
}
