package org.hydrogen.domain.calendar;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.hydrogen.spi.grading.GradeBand;

/** Domain records, commands, and constants for District Calendar & Academic Setup ({@code V040}). */
public final class CalendarSetupModels {

    private CalendarSetupModels() {}

    public static final Set<String> IN_SESSION_DAY_TYPES = Set.of(
            "instructional", "half_day", "count_day", "delayed_start", "early_release_weather");

    public static final Set<String> NON_SESSION_DAY_TYPES = Set.of(
            "no_school", "staff_only", "forgiven_weather", "forgiven_waiver", "pd_counted");

    public static final Set<String> ALL_DAY_TYPES = Set.of(
            "instructional", "half_day", "no_school", "staff_only", "count_day",
            "forgiven_weather", "forgiven_waiver", "delayed_start", "early_release_weather", "pd_counted");

    public static final Set<String> VALID_TERM_KINDS = Set.of(
            "year", "semester", "trimester", "quarter", "other");

    public static final Set<String> VALID_GRADING_PERIOD_STATUSES = Set.of(
            "open", "posted", "locked");

    public static final Set<String> VALID_SCALE_TYPES = Set.of(
            "letter", "standards", "pass_fail", "custom");

    public static final Set<String> VALID_ATTENDANCE_CATEGORIES = Set.of(
            "present", "absent_excused", "absent_unexcused", "tardy", "tardy_excused",
            "school_related", "suspended");

    public enum ComplianceStatus {
        ON_TRACK,
        WARNING_NEAR_CAP,
        DEFICIT_ACTION_REQUIRED
    }

    public record SchoolOption(long id, String name, String stateSchoolCode, boolean active) {}

    public record SchoolYearRecord(
            long id,
            String name,
            LocalDate startsOn,
            LocalDate endsOn,
            boolean current,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateSchoolYearCommand(
            String name,
            LocalDate startsOn,
            LocalDate endsOn,
            boolean setCurrent) {}

    public record UpdateSchoolYearCommand(
            long id,
            String name,
            LocalDate startsOn,
            LocalDate endsOn) {}

    public record TermRecord(
            long id,
            long schoolYearId,
            String schoolYearName,
            Long schoolId,
            String schoolName,
            String name,
            String code,
            String termKind,
            LocalDate startsOn,
            LocalDate endsOn,
            boolean current,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateTermCommand(
            long schoolYearId,
            Long schoolId,
            String name,
            String code,
            String termKind,
            LocalDate startsOn,
            LocalDate endsOn,
            boolean current) {}

    public record UpdateTermCommand(
            long id,
            String name,
            String code,
            String termKind,
            LocalDate startsOn,
            LocalDate endsOn,
            boolean current) {}

    public record DistrictCalendarPolicy(
            int requiredInstructionalDays,
            BigDecimal requiredInstructionalHours,
            int maxForgivenDays,
            int maxWaiverDays,
            BigDecimal minDailyAttendancePct,
            int defaultFullDayMinutes,
            int defaultHalfDayMinutes,
            Long updatedByUserId,
            String rowVersionHex,
            Instant updatedAt) {}

    public record UpdateCalendarPolicyCommand(
            int requiredInstructionalDays,
            BigDecimal requiredInstructionalHours,
            int maxForgivenDays,
            int maxWaiverDays,
            BigDecimal minDailyAttendancePct,
            int defaultFullDayMinutes,
            int defaultHalfDayMinutes,
            String rowVersionHex) {}

    public record CalendarDayRecord(
            long id,
            long schoolYearId,
            Long schoolId,
            LocalDate calendarDate,
            String dayType,
            String rotation,
            String label,
            Integer instructionalMinutes,
            String forgivenReason,
            LocalDate waiverApprovedOn,
            BigDecimal attendancePctSnapshot,
            Instant updatedAt) {}

    public record GenerateCalendarCommand(
            long schoolYearId,
            Long schoolId,
            LocalDate startsOn,
            LocalDate endsOn,
            Integer defaultFullDayMinutes,
            boolean overwriteExisting) {}

    public record GenerateCalendarResult(int insertedCount, int updatedCount, int skippedCount) {}

    public record UpsertCalendarDayCommand(
            long schoolYearId,
            Long schoolId,
            LocalDate calendarDate,
            String dayType,
            String rotation,
            String label,
            Integer instructionalMinutes,
            String forgivenReason,
            LocalDate waiverApprovedOn,
            BigDecimal attendancePctSnapshot) {}

    public record MarkSnowDaysCommand(
            long schoolYearId,
            Long schoolId,
            List<LocalDate> dates,
            String dayType,
            String forgivenReason,
            LocalDate waiverApprovedOn,
            Integer instructionalMinutes) {
        public MarkSnowDaysCommand {
            dates = dates == null ? List.of() : List.copyOf(dates);
        }
    }

    public record BuildingInstructionalCompliance(
            long schoolId,
            String schoolName,
            long schoolYearId,
            int scheduledInstructionalDays,
            int completedInstructionalDays,
            int forgivenWeatherDaysUsed,
            int forgivenWeatherDaysCap,
            int forgivenWeatherDaysExcess,
            int forgivenWaiverDaysUsed,
            int forgivenWaiverDaysCap,
            int forgivenWaiverDaysExcess,
            int pdCountedDays,
            int daysBelowAttendanceThreshold,
            int projectedTotalDays,
            int requiredDays,
            int daysDeficit,
            BigDecimal projectedTotalHours,
            BigDecimal requiredHours,
            BigDecimal hoursDeficit,
            ComplianceStatus status) {}

    public record GradingPeriodRecord(
            long id,
            long schoolYearId,
            String schoolYearName,
            Long schoolId,
            String schoolName,
            Long termId,
            String termName,
            String code,
            String name,
            LocalDate startsOn,
            LocalDate endsOn,
            Instant gradesDueAt,
            String status,
            Instant postedAt,
            Long postedByUserId,
            Instant unlockedAt,
            Long unlockedByUserId,
            String unlockReason,
            Instant updatedAt) {}

    public record CreateGradingPeriodCommand(
            long schoolYearId,
            Long schoolId,
            Long termId,
            String code,
            String name,
            LocalDate startsOn,
            LocalDate endsOn,
            Instant gradesDueAt) {}

    public record UpdateGradingPeriodCommand(
            long id,
            Long termId,
            String code,
            String name,
            LocalDate startsOn,
            LocalDate endsOn,
            Instant gradesDueAt) {}

    public record GradingScaleBandInput(
            String letter,
            BigDecimal minPercent,
            BigDecimal maxPercent,
            BigDecimal gpaPoints,
            BigDecimal honorsGpaPoints,
            BigDecimal apGpaPoints,
            boolean earnsCredit) {

        public GradingScaleBandInput(
                String letter,
                BigDecimal minPercent,
                BigDecimal gpaPoints,
                BigDecimal honorsGpaPoints,
                BigDecimal apGpaPoints,
                boolean earnsCredit) {
            this(letter, minPercent, null, gpaPoints, honorsGpaPoints, apGpaPoints, earnsCredit);
        }
    }

    public record GradingScaleRecord(
            long id,
            Long schoolId,
            String schoolName,
            String name,
            boolean isDefault,
            String scaleType,
            String rulesJson,
            List<GradeBand> bands,
            Instant updatedAt) {
        public GradingScaleRecord {
            bands = bands == null ? List.of() : List.copyOf(bands);
        }
    }

    public record SaveGradingScaleCommand(
            Long id,
            Long schoolId,
            String name,
            boolean isDefault,
            String scaleType,
            List<GradingScaleBandInput> bands) {
        public SaveGradingScaleCommand {
            bands = bands == null ? List.of() : List.copyOf(bands);
        }
    }

    public record AttendanceCodeRecord(
            long id,
            String code,
            String label,
            String category,
            boolean countsAsPresent,
            boolean countsForCountDay,
            boolean countsTowardTruancy,
            boolean defaultPresent,
            boolean requiresNote,
            boolean teacherSelectable,
            int sortOrder,
            boolean active,
            Instant updatedAt) {}

    public record SaveAttendanceCodeCommand(
            Long id,
            String code,
            String label,
            String category,
            boolean countsAsPresent,
            boolean countsForCountDay,
            boolean countsTowardTruancy,
            boolean defaultPresent,
            boolean requiresNote,
            boolean teacherSelectable,
            int sortOrder,
            boolean active) {}

    public static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public static String requireNonBlank(String value, String label) {
        String cleaned = trimToNull(value);
        if (cleaned == null) {
            throw new CalendarValidationException(label + " is required.");
        }
        return cleaned;
    }

    public static <T> T requireNotNull(T value, String label) {
        if (value == null) {
            throw new CalendarValidationException(label + " is required.");
        }
        return Objects.requireNonNull(value);
    }
}
