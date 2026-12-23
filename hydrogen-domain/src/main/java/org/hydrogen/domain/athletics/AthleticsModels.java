package org.hydrogen.domain.athletics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

/**
 * Immutable domain models, MHSAA eligibility constants, and exact-arithmetic / April-15 rule helpers
 * for Athletics/Activities Rosters, Non-Clinical Clearances, and Weekly MHSAA Eligibility Audits
 * ({@code V092}).
 *
 * <p>Privacy &amp; stigma contract: none of the models in this package carry clinical diagnoses,
 * clinical note bodies, fee dollar balances, or fee waiver justification details.
 */
public final class AthleticsModels {

    // ---- Team / Club Constants -------------------------------------------------------------------------

    public static final String TEAM_TYPE_ATHLETICS = "athletics";
    public static final String TEAM_TYPE_CLUB = "club";
    public static final String TEAM_TYPE_PERFORMING_ARTS = "performing_arts";
    public static final Set<String> VALID_TEAM_TYPES = Set.of(
            TEAM_TYPE_ATHLETICS, TEAM_TYPE_CLUB, TEAM_TYPE_PERFORMING_ARTS);

    public static final String SEASON_FALL = "fall";
    public static final String SEASON_WINTER = "winter";
    public static final String SEASON_SPRING = "spring";
    public static final String SEASON_YEAR_ROUND = "year_round";
    public static final Set<String> VALID_SEASONS = Set.of(
            SEASON_FALL, SEASON_WINTER, SEASON_SPRING, SEASON_YEAR_ROUND);

    public static final String LEVEL_VARSITY = "varsity";
    public static final String LEVEL_JV = "jv";
    public static final String LEVEL_FRESHMAN = "freshman";
    public static final String LEVEL_MIDDLE_SCHOOL = "middle_school";
    public static final String LEVEL_CLUB = "club";
    public static final String LEVEL_ALL_GRADES = "all_grades";
    public static final Set<String> VALID_LEVELS = Set.of(
            LEVEL_VARSITY, LEVEL_JV, LEVEL_FRESHMAN, LEVEL_MIDDLE_SCHOOL, LEVEL_CLUB, LEVEL_ALL_GRADES);

    // ---- Roster & Clearance Constants ------------------------------------------------------------------

    public static final String ROSTER_ACTIVE = "active";
    public static final String ROSTER_PROBATION = "probation";
    public static final String ROSTER_SUSPENDED = "suspended";
    public static final String ROSTER_CUT = "cut";
    public static final String ROSTER_WITHDRAWN = "withdrawn";
    public static final Set<String> VALID_ROSTER_STATUSES = Set.of(
            ROSTER_ACTIVE, ROSTER_PROBATION, ROSTER_SUSPENDED, ROSTER_CUT, ROSTER_WITHDRAWN);

    public static final String CLEARANCE_CLEARED = "cleared";
    public static final String CLEARANCE_EXPIRING_SOON = "expiring_soon";
    public static final String CLEARANCE_EXPIRED = "expired";
    public static final String CLEARANCE_MISSING = "missing";
    public static final Set<String> VALID_CLEARANCE_STATUSES = Set.of(
            CLEARANCE_CLEARED, CLEARANCE_EXPIRING_SOON, CLEARANCE_EXPIRED, CLEARANCE_MISSING);

    // ---- Eligibility Audit Constants -------------------------------------------------------------------

    public static final String ELIGIBILITY_ELIGIBLE = "eligible";
    public static final String ELIGIBILITY_PROBATION = "probation";
    public static final String ELIGIBILITY_INELIGIBLE = "ineligible";
    public static final Set<String> VALID_ELIGIBILITY_STATUSES = Set.of(
            ELIGIBILITY_ELIGIBLE, ELIGIBILITY_PROBATION, ELIGIBILITY_INELIGIBLE);

    public static final String TRIGGER_SCHEDULED = "scheduled";
    public static final String TRIGGER_MANUAL = "manual";
    public static final Set<String> VALID_TRIGGER_SOURCES = Set.of(
            TRIGGER_SCHEDULED, TRIGGER_MANUAL);

    public static final String REASON_CREDIT_LOAD_BELOW_MIN = "credit_load_below_min";
    public static final String REASON_GPA_BELOW_MIN = "gpa_below_min";
    public static final String REASON_CLEARANCE_MISSING = "clearance_missing";
    public static final String REASON_CLEARANCE_EXPIRED = "clearance_expired";
    public static final String REASON_CLEARANCE_EXPIRING_SOON = "clearance_expiring_soon";
    public static final String REASON_FEE_PENDING = "fee_pending";
    public static final String REASON_ROSTER_PROBATION = "roster_probation";
    public static final String REASON_ROSTER_SUSPENDED = "roster_suspended";

    /** MHSAA statutory 66% full-credit-load passing threshold ({@code DECIMAL(5,2)}). */
    public static final BigDecimal DEFAULT_MHSAA_CREDIT_PCT_MIN = new BigDecimal("66.00");
    /** Default minimum term GPA threshold ({@code DECIMAL(5,3)}). */
    public static final BigDecimal DEFAULT_MIN_GPA = new BigDecimal("2.000");
    /** Number of days prior to expiration during which a valid physical surfaces as {@code expiring_soon}. */
    public static final int EXPIRING_SOON_DAYS = 30;

    public static final BigDecimal ZERO_CREDITS = new BigDecimal("0.00");
    public static final BigDecimal ZERO_PASS_PCT = new BigDecimal("0.000");
    public static final BigDecimal HUNDRED_PASS_PCT = new BigDecimal("100.000");

    private AthleticsModels() {}

    // ---- Access Models ---------------------------------------------------------------------------------

    /** School-scoped athletics permission summary for a single school. */
    public record SchoolAccess(
            boolean canManage,
            boolean canViewCoachSheet,
            boolean canVerifyClearances) {

        public static SchoolAccess none() {
            return new SchoolAccess(false, false, false);
        }

        public boolean hasAnyAccess() {
            return canManage || canViewCoachSheet || canVerifyClearances;
        }
    }

    /** District/school workspace athletics permission summary across assigned schools. */
    public record WorkspaceAccess(
            boolean canManage,
            boolean canViewCoachSheet,
            boolean canVerifyClearances,
            boolean districtWideManage,
            boolean districtWideCoachSheet,
            boolean districtWideClearances,
            Set<Long> manageSchoolIds,
            Set<Long> coachSheetSchoolIds,
            Set<Long> clearanceSchoolIds) {

        public WorkspaceAccess {
            manageSchoolIds = manageSchoolIds == null ? Set.of() : Set.copyOf(manageSchoolIds);
            coachSheetSchoolIds = coachSheetSchoolIds == null ? Set.of() : Set.copyOf(coachSheetSchoolIds);
            clearanceSchoolIds = clearanceSchoolIds == null ? Set.of() : Set.copyOf(clearanceSchoolIds);
        }

        public static WorkspaceAccess none() {
            return new WorkspaceAccess(
                    false, false, false,
                    false, false, false,
                    Set.of(), Set.of(), Set.of());
        }

        public boolean hasAnyAccess() {
            return canManage || canViewCoachSheet || canVerifyClearances;
        }

        public boolean allowsSchool(Long schoolId) {
            if (!hasAnyAccess() || schoolId == null) {
                return false;
            }
            return districtWideManage || districtWideCoachSheet || districtWideClearances
                    || manageSchoolIds.contains(schoolId)
                    || coachSheetSchoolIds.contains(schoolId)
                    || clearanceSchoolIds.contains(schoolId);
        }

        public boolean allowsManageSchool(Long schoolId) {
            if (!canManage || schoolId == null) {
                return false;
            }
            return districtWideManage || manageSchoolIds.contains(schoolId);
        }

        public boolean allowsCoachSheetSchool(Long schoolId) {
            if (!(canViewCoachSheet || canManage) || schoolId == null) {
                return false;
            }
            return districtWideCoachSheet || districtWideManage
                    || coachSheetSchoolIds.contains(schoolId)
                    || manageSchoolIds.contains(schoolId);
        }

        public boolean allowsClearancesSchool(Long schoolId) {
            if (!canVerifyClearances || schoolId == null) {
                return false;
            }
            return districtWideClearances || clearanceSchoolIds.contains(schoolId);
        }
    }

    // ---- Team / Club & Roster Models -------------------------------------------------------------------

    /** Athletic team, club, or performing arts activity row from {@code dbo.activity_teams}. */
    public record ActivityTeamRow(
            long id,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String schoolYearName,
            String teamType,
            String seasonCode,
            String name,
            String levelCode,
            Long coachUserId,
            String coachName,
            Long feeAthleticProgramId,
            BigDecimal mhsaaCreditPctMin,
            BigDecimal minGpa,
            boolean requiresPhysical,
            boolean active,
            int activeRosterCount,
            Instant createdAt,
            Instant updatedAt) {}

    /** Request to create or update an athletic team, club, or performing arts activity. */
    public record SaveTeamRequest(
            long schoolId,
            long schoolYearId,
            String teamType,
            String seasonCode,
            String name,
            String levelCode,
            Long coachUserId,
            Long feeAthleticProgramId,
            BigDecimal mhsaaCreditPctMin,
            BigDecimal minGpa,
            boolean requiresPhysical,
            boolean active) {}

    /**
     * Roster membership row enriched with non-clinical clearance status, stigma-free boolean
     * {@code feeCleared}, and the most recent eligibility audit badge.
     */
    public record RosterMemberRow(
            long id,
            long teamId,
            long studentId,
            String studentSisId,
            String studentName,
            String gradeLevel,
            String rosterStatus,
            LocalDate joinedOn,
            LocalDate leftOn,
            String jerseyNumber,
            String notes,
            String clearanceStatus,
            LocalDate physicalExpiresOn,
            boolean feeCleared,
            String latestEligibilityStatus,
            Instant createdAt,
            Instant updatedAt) {}

    /** Request to add a student to a team/club roster. */
    public record AddRosterMemberRequest(
            long teamId,
            long studentId,
            String rosterStatus,
            LocalDate joinedOn,
            String jerseyNumber,
            String notes) {}

    /** Request to update a student's roster status or details. */
    public record UpdateRosterStatusRequest(
            String rosterStatus,
            LocalDate leftOn,
            String jerseyNumber,
            String notes) {}

    // ---- Non-Clinical Clearance Models -----------------------------------------------------------------

    /**
     * Non-clinical MHSAA physical, concussion acknowledgment, and parent consent clearance record.
     * Deliberately carries zero clinical diagnoses and never joins {@code dbo.health_clinical_notes}.
     */
    public record AthleticClearanceRow(
            long id,
            long studentId,
            String studentSisId,
            String studentName,
            String gradeLevel,
            long schoolYearId,
            String schoolYearName,
            LocalDate physicalExamDate,
            LocalDate physicalExpiresOn,
            LocalDate concussionAckOn,
            LocalDate parentConsentOn,
            String clearanceStatus,
            Long verifiedByUserId,
            String verifiedByName,
            Instant verifiedAt,
            Instant createdAt,
            Instant updatedAt) {}

    /** Request to record or update a student's non-clinical MHSAA clearance for a school year. */
    public record UpsertClearanceRequest(
            long studentId,
            long schoolYearId,
            LocalDate physicalExamDate,
            LocalDate physicalExpiresOn,
            LocalDate concussionAckOn,
            LocalDate parentConsentOn) {}

    // ---- Append-Only MHSAA Eligibility Audit Models ----------------------------------------------------

    /** Immutable header row from {@code dbo.eligibility_audit_runs}. */
    public record EligibilityAuditRunRow(
            long id,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String schoolYearName,
            Long gradingPeriodId,
            String gradingPeriodName,
            LocalDate auditWeekOf,
            String triggerSource,
            int totalStudents,
            int eligibleCount,
            int probationCount,
            int ineligibleCount,
            Long createdByUserId,
            String createdByName,
            Instant createdAt) {}

    /**
     * Immutable per-team/student eligibility snapshot from {@code dbo.eligibility_audit_rows}.
     * Exposes only boolean {@code feeCleared} and non-clinical {@code clearanceStatus}.
     */
    public record EligibilityAuditStudentRow(
            long id,
            long auditRunId,
            long teamId,
            String teamName,
            String teamType,
            String seasonCode,
            String levelCode,
            long studentId,
            String studentSisId,
            String studentName,
            String gradeLevel,
            BigDecimal creditsAttempted,
            BigDecimal creditsPassing,
            BigDecimal creditPassPct,
            BigDecimal termGpa,
            String clearanceStatus,
            boolean feeCleared,
            String eligibilityStatus,
            List<String> reasonCodes,
            Instant createdAt) {

        public EligibilityAuditStudentRow {
            reasonCodes = reasonCodes == null ? List.of() : List.copyOf(reasonCodes);
        }
    }

    /** Complete immutable eligibility audit run header plus all per-student evaluation rows. */
    public record EligibilityAuditRunDetail(
            EligibilityAuditRunRow run,
            List<EligibilityAuditStudentRow> rows) {

        public EligibilityAuditRunDetail {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    /**
     * Stigma-free, non-clinical Coach &amp; AD Eligibility Sheet row.
     * Exposes ONLY clearance status badges, eligibility flags, academic summary metrics, and boolean
     * {@code feeCleared}—never clinical notes, dollar balances, or waiver grounds.
     */
    public record CoachSheetRow(
            long teamId,
            String teamName,
            String teamType,
            String levelCode,
            String seasonCode,
            long studentId,
            String studentSisId,
            String studentName,
            String gradeLevel,
            String rosterStatus,
            String clearanceStatus,
            LocalDate physicalExpiresOn,
            boolean feeCleared,
            String eligibilityStatus,
            BigDecimal creditPassPct,
            BigDecimal termGpa,
            List<String> reasonCodes) {

        public CoachSheetRow {
            reasonCodes = reasonCodes == null ? List.of() : List.copyOf(reasonCodes);
        }
    }

    // ---- Pure MHSAA April-15 Rule, Arithmetic & UTC Helpers --------------------------------------------

    /** Converts an {@link Instant} to a UTC {@link Timestamp} without JVM-local timezone drift. */
    public static Timestamp toUtcTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    /** Converts a UTC {@link Timestamp} from SQL Server {@code DATETIME2(3)} into an {@link Instant}. */
    public static Instant fromUtcTimestamp(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    /**
     * Returns the MHSAA April-15 cutoff date immediately preceding the start of the target school year
     * (e.g., {@code 2025-04-15} for a {@code 2025-2026} school year starting in August 2025).
     */
    public static LocalDate mhsaaApril15Cutoff(LocalDate schoolYearStartsOn) {
        if (schoolYearStartsOn == null) {
            throw new IllegalArgumentException("schoolYearStartsOn is required.");
        }
        return LocalDate.of(schoolYearStartsOn.getYear(), 4, 15);
    }

    /**
     * Returns the MHSAA June-30 end-of-school-year expiration date for the target school year
     * (e.g., {@code 2026-06-30} for a {@code 2025-2026} school year).
     */
    public static LocalDate mhsaaSchoolYearExpiration(LocalDate schoolYearStartsOn, LocalDate schoolYearEndsOn) {
        if (schoolYearStartsOn == null) {
            throw new IllegalArgumentException("schoolYearStartsOn is required.");
        }
        int endYear = (schoolYearEndsOn != null && schoolYearEndsOn.getYear() > schoolYearStartsOn.getYear())
                ? schoolYearEndsOn.getYear()
                : schoolYearStartsOn.getYear() + 1;
        return LocalDate.of(endYear, 6, 30);
    }

    /**
     * Computes the MHSAA expiration date for a physical exam relative to the target school year:
     * <ul>
     *   <li>If {@code physicalExamDate >= April 15} prior to the target school year, expires June 30 of
     *       the target school year.</li>
     *   <li>If {@code physicalExamDate < April 15} prior to the target school year, expires on the
     *       June 30 of the earlier MHSAA cycle in which the exam fell (so it is expired for the target year).</li>
     * </ul>
     */
    public static LocalDate computeMhsaaPhysicalExpiration(
            LocalDate physicalExamDate,
            LocalDate schoolYearStartsOn,
            LocalDate schoolYearEndsOn) {
        if (physicalExamDate == null) {
            return null;
        }
        LocalDate cutoff = mhsaaApril15Cutoff(schoolYearStartsOn);
        if (!physicalExamDate.isBefore(cutoff)) {
            return mhsaaSchoolYearExpiration(schoolYearStartsOn, schoolYearEndsOn);
        }
        LocalDate examYearApril15 = LocalDate.of(physicalExamDate.getYear(), 4, 15);
        int expYear = physicalExamDate.isBefore(examYearApril15)
                ? physicalExamDate.getYear()
                : physicalExamDate.getYear() + 1;
        return LocalDate.of(expYear, 6, 30);
    }

    /**
     * Derives the non-clinical MHSAA clearance status ({@code cleared}, {@code expiring_soon},
     * {@code expired}, or {@code missing}) as of {@code asOfDate}.
     *
     * <p>Rules:
     * <ol>
     *   <li>No {@code physicalExamDate} &rarr; {@code missing}.</li>
     *   <li>{@code physicalExamDate} before April 15 prior to target school year, or effective
     *       {@code physicalExpiresOn} strictly before {@code asOfDate} &rarr; {@code expired}.</li>
     *   <li>Missing {@code concussionAckOn} or {@code parentConsentOn} &rarr; {@code missing}.</li>
     *   <li>Effective {@code physicalExpiresOn} within {@value #EXPIRING_SOON_DAYS} days of
     *       {@code asOfDate} (inclusive) &rarr; {@code expiring_soon}.</li>
     *   <li>Otherwise &rarr; {@code cleared}.</li>
     * </ol>
     */
    public static String deriveClearanceStatus(
            LocalDate physicalExamDate,
            LocalDate physicalExpiresOn,
            LocalDate concussionAckOn,
            LocalDate parentConsentOn,
            LocalDate schoolYearStartsOn,
            LocalDate schoolYearEndsOn,
            LocalDate asOfDate) {
        if (physicalExamDate == null) {
            return CLEARANCE_MISSING;
        }
        LocalDate evalDate = asOfDate != null ? asOfDate : LocalDate.now(ZoneOffset.UTC);
        LocalDate cutoff = mhsaaApril15Cutoff(schoolYearStartsOn);
        LocalDate effectiveExpiry = physicalExpiresOn != null
                ? physicalExpiresOn
                : computeMhsaaPhysicalExpiration(physicalExamDate, schoolYearStartsOn, schoolYearEndsOn);

        if (physicalExamDate.isBefore(cutoff)
                || effectiveExpiry == null
                || effectiveExpiry.isBefore(evalDate)) {
            return CLEARANCE_EXPIRED;
        }
        if (concussionAckOn == null || parentConsentOn == null) {
            return CLEARANCE_MISSING;
        }
        if (!effectiveExpiry.isAfter(evalDate.plusDays(EXPIRING_SOON_DAYS))) {
            return CLEARANCE_EXPIRING_SOON;
        }
        return CLEARANCE_CLEARED;
    }

    /**
     * Computes exact {@code DECIMAL(6,3)} credit pass percentage
     * ({@code creditsPassing * 100 / creditsAttempted}), clamped to {@code [0.000, 100.000]}.
     */
    public static BigDecimal computeCreditPassPct(BigDecimal creditsPassing, BigDecimal creditsAttempted) {
        if (creditsAttempted == null || creditsAttempted.signum() <= 0) {
            return ZERO_PASS_PCT;
        }
        BigDecimal passing = creditsPassing == null ? ZERO_CREDITS : creditsPassing;
        if (passing.signum() <= 0) {
            return ZERO_PASS_PCT;
        }
        BigDecimal pct = passing
                .multiply(BigDecimal.valueOf(100))
                .divide(creditsAttempted, 3, RoundingMode.HALF_UP);
        if (pct.compareTo(HUNDRED_PASS_PCT) > 0) {
            return HUNDRED_PASS_PCT;
        }
        if (pct.signum() < 0) {
            return ZERO_PASS_PCT;
        }
        return pct;
    }
}
