package org.hydrogen.domain.home;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Objects;

/**
 * Immutable domain models for the Principal Morning Briefing ({@code V088}, Track 10A / T2-04).
 */
public final class BriefingModels {

    private BriefingModels() {}

    /** Raised when a user lacks permission or school reach for the Principal Morning Briefing or nudge action. */
    public static final class BriefingAccessDeniedException extends SecurityException {
        public BriefingAccessDeniedException(String message) {
            super(message);
        }
    }

    /** Active school option visible to the signed-in principal or building administrator. */
    public record SchoolOption(
            long schoolId,
            String schoolName,
            String attendanceMode,
            LocalTime amRollcallCutoff,
            LocalTime pmRollcallCutoff,
            boolean lunchCountEnabled) {

        public boolean isElementaryAmPm() {
            return "elementary_ampm".equalsIgnoreCase(attendanceMode);
        }
    }

    /** Section meeting on the briefing date with no {@code dbo.attendance_submissions} row yet. */
    public record UnsubmittedSectionItem(
            long sectionId,
            long schoolId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String room,
            String periodCode,
            LocalTime startsAt,
            Long primaryTeacherUserId,
            String teacherNames,
            int enrolledCount,
            boolean pastCutoff,
            Instant lastNudgedAt,
            boolean nudgeOnCooldown,
            long cooldownSecondsRemaining,
            String attendanceHref) {}

    /** Active substitute assignment that is unfilled or has an unredeemed Day Pass. */
    public record UncoveredSubItem(
            long assignmentId,
            long schoolId,
            long absentTeacherUserId,
            String absentTeacherName,
            String coverageTier,
            String coverageSpan,
            String reasonKind,
            String statusLabel,
            int affectedSectionCount,
            String sectionSummary,
            String substitutesHref) {}

    /** Student who crossed a chronic-absenteeism or truancy tier threshold since the prior instructional day. */
    public record ChronicMoverItem(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            int enrolledDays,
            BigDecimal absenceRatePct,
            BigDecimal priorAbsenceRatePct,
            BigDecimal unexcusedDays,
            String crossedThreshold,
            String studentHref) {}

    /** Aggregate building volume today versus 14-day rolling instructional-day baseline (zero clinical note text). */
    public record SpikeMetric(
            int todayCount,
            BigDecimal baselineDailyAvg,
            BigDecimal deltaFromBaseline,
            boolean spike,
            int baselineDaysSampled) {

        public SpikeMetric {
            baselineDailyAvg = Objects.requireNonNullElse(baselineDailyAvg, BigDecimal.ZERO);
            deltaFromBaseline = Objects.requireNonNullElse(deltaFromBaseline, BigDecimal.ZERO);
        }
    }

    /** Live building lunch count summary (strictly aggregate; zero confidential meal eligibility tiers). */
    public record LunchSummary(
            boolean lunchCountEnabled,
            LocalTime cutoffTime,
            boolean pastCutoff,
            int expectedRooms,
            int submittedRooms,
            int hotTotal,
            int coldTotal,
            int sackTotal,
            int milkTotal,
            int homeTotal,
            int totalMeals,
            int excludedAbsentCount,
            Instant lastSubmittedAt,
            String kitchenRollupHref) {}

    /** Persisted daily Principal Morning Briefing snapshot metadata & counters. */
    public record BriefingSnapshotSummary(
            long id,
            long schoolId,
            LocalDate briefingDate,
            Instant capturedAt,
            long capturedByUserId,
            String capturedByName,
            int unsubmittedSectionsCount,
            int uncoveredSubCount,
            int chronicMoversCount,
            int clinicVisitsToday,
            int behaviorIncidentsToday,
            int lunchTotalMeals) {}

    /** Complete school-scoped Principal Morning Briefing payload for one building and date. */
    public record PrincipalBriefing(
            SchoolOption school,
            List<SchoolOption> availableSchools,
            LocalDate briefingDate,
            Instant generatedAt,
            boolean canNudge,
            boolean canCaptureSnapshot,
            int expectedAttendanceSections,
            int submittedAttendanceSections,
            List<UnsubmittedSectionItem> unsubmittedSections,
            List<UncoveredSubItem> uncoveredSubs,
            List<ChronicMoverItem> chronicMovers,
            SpikeMetric clinicSpikes,
            SpikeMetric behaviorSpikes,
            LunchSummary lunchSummary,
            BriefingSnapshotSummary latestSnapshot) {

        public PrincipalBriefing {
            Objects.requireNonNull(school, "school");
            availableSchools = availableSchools == null ? List.of() : List.copyOf(availableSchools);
            Objects.requireNonNull(briefingDate, "briefingDate");
            Objects.requireNonNull(generatedAt, "generatedAt");
            unsubmittedSections = unsubmittedSections == null ? List.of() : List.copyOf(unsubmittedSections);
            uncoveredSubs = uncoveredSubs == null ? List.of() : List.copyOf(uncoveredSubs);
            chronicMovers = chronicMovers == null ? List.of() : List.copyOf(chronicMovers);
            Objects.requireNonNull(clinicSpikes, "clinicSpikes");
            Objects.requireNonNull(behaviorSpikes, "behaviorSpikes");
            Objects.requireNonNull(lunchSummary, "lunchSummary");
        }

        public Integer attendanceSubmissionPercent() {
            if (expectedAttendanceSections <= 0) {
                return null;
            }
            return Math.round(100f * submittedAttendanceSections / expectedAttendanceSections);
        }
    }

    /** Outcome of sending a 1-click roll-call submission reminder. */
    public record NudgeResult(
            boolean ok,
            boolean onCooldown,
            Long nudgeId,
            long schoolId,
            long sectionId,
            LocalDate attendanceDate,
            Long targetUserId,
            String channel,
            Instant nudgedAt,
            long cooldownSecondsRemaining,
            String message) {}

    /** Outcome of idempotently capturing or updating a daily Principal Morning Briefing snapshot. */
    public record SnapshotResult(
            boolean ok,
            boolean created,
            BriefingSnapshotSummary snapshot,
            String message) {}
}
