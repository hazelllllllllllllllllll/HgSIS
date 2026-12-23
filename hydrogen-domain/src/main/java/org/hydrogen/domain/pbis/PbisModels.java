package org.hydrogen.domain.pbis;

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
 * Immutable domain models, requests, and exact-arithmetic helpers for PBIS Points &amp; Store,
 * Daily CICO Check-Ins, and PBIS vs. Discipline Equity Analytics ({@code V091}).
 */
public final class PbisModels {

    public static final String ENTRY_TYPE_EARN = "earn";
    public static final String ENTRY_TYPE_SPEND = "spend";
    public static final String ENTRY_TYPE_ADJUSTMENT = "adjustment";

    public static final BigDecimal DEFAULT_CICO_GOAL_PCT = new BigDecimal("80.00");
    public static final BigDecimal ZERO_PCT = new BigDecimal("0.00");
    public static final BigDecimal ZERO_RATIO = new BigDecimal("0.0000");

    public static final Set<String> BADGE_COLORS = Set.of(
            "teal", "blue", "indigo", "emerald", "amber", "rose", "slate", "violet");

    public static final Set<String> STORE_CATEGORIES = Set.of(
            "privilege", "school_supply", "snack", "event", "merchandise", "recognition", "other");

    public static final Set<String> LOCATION_CODES = Set.of(
            "classroom", "hallway", "cafeteria", "bus", "playground", "gym", "library", "assembly", "other");

    private PbisModels() {}

    // ---- Access Models -------------------------------------------------------------------------------------

    /** School-scoped PBIS permission summary for a single school. */
    public record SchoolAccess(boolean canAward, boolean canManage) {

        public static SchoolAccess none() {
            return new SchoolAccess(false, false);
        }

        public boolean hasAnyAccess() {
            return canAward || canManage;
        }
    }

    /** District/school workspace PBIS permission summary across all assigned schools. */
    public record WorkspaceAccess(
            boolean canAward,
            boolean canManage,
            boolean districtWideAward,
            boolean districtWideManage,
            Set<Long> awardSchoolIds,
            Set<Long> manageSchoolIds) {

        public WorkspaceAccess {
            awardSchoolIds = awardSchoolIds == null ? Set.of() : Set.copyOf(awardSchoolIds);
            manageSchoolIds = manageSchoolIds == null ? Set.of() : Set.copyOf(manageSchoolIds);
        }

        public static WorkspaceAccess none() {
            return new WorkspaceAccess(false, false, false, false, Set.of(), Set.of());
        }

        public boolean hasAnyAccess() {
            return canAward || canManage;
        }

        public boolean allowsSchool(Long schoolId) {
            if (!hasAnyAccess() || schoolId == null) {
                return false;
            }
            return districtWideAward || districtWideManage
                    || awardSchoolIds.contains(schoolId)
                    || manageSchoolIds.contains(schoolId);
        }

        public boolean allowsManageSchool(Long schoolId) {
            if (!canManage || schoolId == null) {
                return false;
            }
            return districtWideManage || manageSchoolIds.contains(schoolId);
        }
    }

    // ---- PBIS Expectations & Store Inventory ---------------------------------------------------------------

    /** School-wide PBIS expectation category (e.g. Safe, Respectful, Responsible). */
    public record ExpectationRow(
            long id,
            long schoolId,
            String code,
            String label,
            String description,
            int defaultPoints,
            String badgeColor,
            int sortOrder,
            boolean active,
            Instant createdAt,
            Instant updatedAt) {}

    /** Request to create or update a PBIS expectation for a school. */
    public record SaveExpectationRequest(
            long schoolId,
            String code,
            String label,
            String description,
            int defaultPoints,
            String badgeColor,
            int sortOrder,
            boolean active) {}

    /** PBIS school store reward item. {@code stockQty == null} indicates unlimited stock. */
    public record StoreItemRow(
            long id,
            long schoolId,
            String title,
            String category,
            String description,
            int pointCost,
            Integer stockQty,
            boolean active,
            Instant createdAt,
            Instant updatedAt) {

        public boolean unlimitedStock() {
            return stockQty == null;
        }

        public boolean inStock() {
            return active && (stockQty == null || stockQty > 0);
        }
    }

    /** Request to create or update a PBIS school store item. */
    public record SaveStoreItemRequest(
            long schoolId,
            String title,
            String category,
            String description,
            int pointCost,
            Integer stockQty,
            boolean active) {}

    // ---- Append-Only Point Ledger, Awards & Redemptions ----------------------------------------------------

    /** Immutable append-only row from {@code dbo.pbis_point_ledger}. */
    public record PointLedgerEntry(
            long id,
            long studentId,
            String studentName,
            String studentSisId,
            long schoolId,
            long schoolYearId,
            String entryType,
            int pointsDelta,
            Long expectationId,
            String expectationCode,
            String expectationLabel,
            Long storeItemId,
            String storeItemTitle,
            String locationCode,
            String note,
            long awardedByUserId,
            String awardedByName,
            Long reversedLedgerId,
            boolean reversed,
            Instant createdAt) {}

    /** Single-student 1-tap PBIS point award request. */
    public record AwardPointsRequest(
            long schoolId,
            long schoolYearId,
            long studentId,
            Long expectationId,
            Integer points,
            String locationCode,
            String note) {}

    /** Batch class-roster PBIS point award request. */
    public record BatchAwardRequest(
            long schoolId,
            long schoolYearId,
            List<Long> studentIds,
            Long expectationId,
            Integer points,
            String locationCode,
            String note) {

        public BatchAwardRequest {
            studentIds = studentIds == null ? List.of() : List.copyOf(studentIds);
        }
    }

    /** Summary result of a batch point award transaction. */
    public record BatchAwardResult(
            int awardedCount,
            int totalPointsAwarded,
            List<PointLedgerEntry> entries) {

        public BatchAwardResult {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }
    }

    /** Request to redeem a PBIS school store item for a student. */
    public record RedeemStoreItemRequest(
            long schoolId,
            long schoolYearId,
            long studentId,
            long storeItemId,
            String note) {}

    /** Atomic store redemption outcome with remaining balance and stock quantity. */
    public record RedemptionResult(
            PointLedgerEntry ledgerEntry,
            int remainingBalance,
            Integer remainingStockQty) {}

    /** Aggregate student PBIS point balance and totals for a school year. */
    public record StudentBalanceSummary(
            long studentId,
            String studentName,
            String studentSisId,
            String gradeLevel,
            long schoolId,
            long schoolYearId,
            int currentBalance,
            int totalEarned,
            int totalSpent,
            int totalAdjustments,
            int earnCount,
            Instant lastAwardedAt) {}

    /** School-level PBIS summary KPIs for a school year. */
    public record SchoolPbisSummary(
            long schoolId,
            long schoolYearId,
            int totalPointsEarned,
            int totalPointsSpent,
            int totalEarnEvents,
            int uniqueStudentsAwarded,
            int activeExpectationsCount,
            int activeStoreItemsCount) {}

    /** Compact student tile for 1-tap class roster point awards. */
    public record RosterStudentTile(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            int currentBalance,
            int earnedToday) {}

    // ---- Daily CICO Check-In / Check-Out -------------------------------------------------------------------

    /** Single period score entry stored inside {@code period_scores_json}. */
    public record CicoPeriodScore(
            String periodLabel,
            int pointsEarned,
            int pointsPossible,
            String note) {}

    /** Full daily Check-In / Check-Out record for a student and date. */
    public record CicoCheckinRow(
            long id,
            long studentId,
            String studentName,
            String studentSisId,
            String gradeLevel,
            long schoolId,
            long schoolYearId,
            Long mtssPlanId,
            LocalDate checkinDate,
            BigDecimal dailyGoalPct,
            Instant morningCheckedInAt,
            Instant afternoonCheckedOutAt,
            List<CicoPeriodScore> periodScores,
            int pointsEarned,
            int pointsPossible,
            BigDecimal achievedPct,
            boolean goalMet,
            LocalDate guardianSignedOn,
            String notes,
            long recordedByUserId,
            String recordedByName,
            Instant createdAt,
            Instant updatedAt) {

        public CicoCheckinRow {
            periodScores = periodScores == null ? List.of() : List.copyOf(periodScores);
        }
    }

    /** Request to create or update a daily CICO check-in/check-out point sheet. */
    public record SaveCicoCheckinRequest(
            long schoolId,
            long schoolYearId,
            long studentId,
            Long mtssPlanId,
            LocalDate checkinDate,
            BigDecimal dailyGoalPct,
            Instant morningCheckedInAt,
            Instant afternoonCheckedOutAt,
            List<CicoPeriodScore> periodScores,
            LocalDate guardianSignedOn,
            String notes) {

        public SaveCicoCheckinRequest {
            periodScores = periodScores == null ? List.of() : List.copyOf(periodScores);
        }
    }

    /** Summary of an active {@code behavior_cico} MTSS intervention plan ({@code V030}). */
    public record CicoMtssPlanSummary(
            long planId,
            long studentId,
            String studentName,
            String studentSisId,
            String gradeLevel,
            long schoolId,
            long schoolYearId,
            String tier,
            String status,
            String goalStatement,
            BigDecimal targetScore,
            LocalDate startsOn,
            LocalDate targetEndOn) {}

    /** Single day data point in a student's 10-day CICO trend rollup. */
    public record CicoTrendDay(
            LocalDate checkinDate,
            int pointsEarned,
            int pointsPossible,
            BigDecimal achievedPct,
            BigDecimal dailyGoalPct,
            boolean goalMet,
            boolean checkedIn,
            boolean checkedOut) {}

    /** 10-day CICO performance trend rollup for a student. */
    public record CicoTenDayTrend(
            long studentId,
            String studentName,
            String studentSisId,
            long schoolId,
            long schoolYearId,
            Long activeMtssPlanId,
            int daysRecorded,
            int daysGoalMet,
            BigDecimal averagePct,
            BigDecimal goalMetRatePct,
            List<CicoTrendDay> days) {

        public CicoTenDayTrend {
            days = days == null ? List.of() : List.copyOf(days);
        }
    }

    // ---- Subgroup PBIS vs. Discipline Equity Analytics -----------------------------------------------------

    /**
     * Subgroup equity metrics comparing PBIS positive award rates and {@code V014} discipline
     * referral risk ratios using exact {@code DECIMAL(7,4)} arithmetic.
     */
    public record SubgroupEquityRow(
            String dimension,
            String subgroupCode,
            String subgroupLabel,
            int enrolledStudents,
            int pbisAwardedStudents,
            int pbisTotalAwards,
            int pbisTotalPointsEarned,
            BigDecimal pbisAwardRate,
            BigDecimal pbisRateRatio,
            int disciplineReferredStudents,
            int disciplineReferralCount,
            BigDecimal disciplineReferralRate,
            BigDecimal disciplineRiskRatio) {}

    /** Complete school-level PBIS vs. discipline equity dashboard report for a school year. */
    public record SchoolEquityReport(
            long schoolId,
            String schoolName,
            long schoolYearId,
            String schoolYearName,
            int totalEnrolledStudents,
            int totalPbisAwardedStudents,
            int totalPbisAwards,
            int totalPbisPointsEarned,
            BigDecimal schoolPbisAwardRate,
            int totalDisciplineReferredStudents,
            int totalDisciplineReferrals,
            BigDecimal schoolDisciplineReferralRate,
            List<SubgroupEquityRow> byRaceEthnicity,
            List<SubgroupEquityRow> bySex,
            List<SubgroupEquityRow> byProgram) {

        public SchoolEquityReport {
            byRaceEthnicity = byRaceEthnicity == null ? List.of() : List.copyOf(byRaceEthnicity);
            bySex = bySex == null ? List.of() : List.copyOf(bySex);
            byProgram = byProgram == null ? List.of() : List.copyOf(byProgram);
        }
    }

    // ---- Exact Arithmetic & UTC Timestamp Helpers ----------------------------------------------------------

    /** Converts an {@link Instant} to a UTC {@link Timestamp} without JVM-local timezone drift. */
    public static Timestamp toUtcTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    /** Converts a UTC {@link Timestamp} from SQL Server {@code DATETIME2(3)} into an {@link Instant}. */
    public static Instant fromUtcTimestamp(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    /** Exact {@code DECIMAL(5,2)} CICO percentage calculation ({@code pointsEarned * 100 / pointsPossible}). */
    public static BigDecimal computeCicoPct(int pointsEarned, int pointsPossible) {
        if (pointsPossible <= 0) {
            return ZERO_PCT;
        }
        return BigDecimal.valueOf(pointsEarned)
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(pointsPossible), 2, RoundingMode.HALF_UP);
    }

    /** Exact {@code DECIMAL(5,2)} comparison deciding whether the daily CICO goal was met. */
    public static boolean isCicoGoalMet(int pointsEarned, int pointsPossible, BigDecimal dailyGoalPct) {
        if (pointsPossible <= 0) {
            return false;
        }
        BigDecimal threshold = (dailyGoalPct == null ? DEFAULT_CICO_GOAL_PCT : dailyGoalPct)
                .setScale(2, RoundingMode.HALF_UP);
        return computeCicoPct(pointsEarned, pointsPossible).compareTo(threshold) >= 0;
    }
}
