package org.hydrogen.web.calendar;

import java.util.List;
import org.hydrogen.domain.calendar.CalendarSetupModels.SchoolOption;

/**
 * Immutable, JTE-friendly page models for District Calendar, School Years & Terms,
 * Grading Setup, and Attendance Codes. Every date, instant, and decimal is pre-formatted
 * as {@link String} so templates never pass raw {@code LocalDate} or {@code BigDecimal}
 * to JTE's {@code writeUserContent}.
 */
public final class CalendarPageModels {

    private CalendarPageModels() {}

    public record PivotPermissions(
            boolean canViewCalendar,
            boolean canManageCalendar,
            boolean canManageGrading,
            boolean canManageAttendanceCodes) {}

    public record BannerModel(
            String modifier,
            String role,
            String title,
            String detail,
            String actionLabel,
            String actionHref) {}

    public record OptionItem(String value, String label, boolean selected) {}

    // ---- /district/calendar ---------------------------------------------------------------------------------

    public record CalendarCellModel(
            String isoDate,
            String dayNumber,
            String shortDowLabel,
            boolean outsideMonth,
            boolean weekend,
            boolean today,
            String cellModifierClass,
            String dayType,
            String chipClass,
            String chipIcon,
            String chipLabel,
            String minutesLabel,
            String attendanceAlertLabel,
            String note,
            boolean snowDay,
            boolean canToggleSnow,
            String editHref) {}

    public record BuildingComplianceRowModel(
            long schoolId,
            String schoolName,
            int projectedDays,
            int requiredDays,
            String daysProgressClass,
            String daysAriaLabel,
            String projectedHoursValue,
            String requiredHoursValue,
            String projectedHoursLabel,
            String requiredHoursLabel,
            String hoursProgressClass,
            String hoursAriaLabel,
            String forgivenSummaryLabel,
            int daysBelowAttendanceThreshold,
            boolean compliant,
            boolean warning,
            String statusChipClass,
            String statusIcon,
            String statusLabel) {}

    public record CalendarIndexModel(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            PivotPermissions pivots,
            boolean canManageSelectedScope,
            boolean canManageDistrictPolicy,
            BannerModel banner,
            long selectedSchoolYearId,
            String selectedSchoolYearName,
            String selectedSchoolYearStartIso,
            String selectedSchoolYearEndIso,
            Long selectedSchoolId,
            String selectedSchoolIdText,
            String selectedScopeLabel,
            String selectedMonthIso,
            String monthHeading,
            String prevMonthHref,
            String nextMonthHref,
            int monthInstructionalCount,
            int monthSnowCount,
            String monthHoursLabel,
            // Top 4 KPIs
            int kpiProjectedDays,
            int kpiRequiredDays,
            String kpiDaysTileClass,
            String kpiProjectedHoursLabel,
            String kpiRequiredHoursLabel,
            String kpiHoursTileClass,
            int kpiForgivenWeatherUsed,
            int kpiForgivenWeatherCap,
            String kpiWeatherTileClass,
            int kpiForgivenWaiverUsed,
            int kpiForgivenWaiverCap,
            String kpiWaiverTileClass,
            // Selectors & Grid
            List<OptionItem> schoolYearOptions,
            List<OptionItem> schoolOptions,
            List<OptionItem> monthOptions,
            List<CalendarCellModel> cells,
            // Operational form pre-fills
            String editDateIso,
            String editDayType,
            String editMinutesText,
            String editWaiverDateIso,
            String editReason,
            // Policy form & per-building table
            int policyRequiredDays,
            String policyRequiredHoursText,
            int policyMaxForgivenDays,
            int policyMaxWaiverDays,
            String policyMinAttendancePctText,
            int policyDefaultFullMinutes,
            int policyDefaultHalfMinutes,
            String policyRowVersionHex,
            List<BuildingComplianceRowModel> buildingRows,
            List<SchoolOption> manageableSchools) {}

    // ---- /district/calendar/years ---------------------------------------------------------------------------

    public record SchoolYearRowModel(
            long id,
            String name,
            String startsOnIso,
            String endsOnIso,
            boolean current) {}

    public record TermRowModel(
            long id,
            String name,
            String codeOrDash,
            String schoolYearName,
            String scopeLabel,
            String termKindLabel,
            String startsOnIso,
            String endsOnIso,
            int sequenceNumber,
            boolean current,
            boolean canDelete) {}

    public record SchoolYearsPageModel(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            PivotPermissions pivots,
            boolean canManageDistrict,
            boolean canManageAnyCalendar,
            BannerModel banner,
            Long filterSchoolYearId,
            String filterSchoolYearIdText,
            List<OptionItem> schoolYearFilterOptions,
            List<SchoolYearRowModel> years,
            List<TermRowModel> terms,
            List<SchoolOption> manageableSchools) {}

    // ---- /district/grading-setup ----------------------------------------------------------------------------

    public record GradingPeriodRowModel(
            long id,
            String name,
            String code,
            String schoolYearName,
            String termOrDash,
            String scopeLabel,
            String startsOnIso,
            String endsOnIso,
            String gradesDueIso,
            String status,
            String statusChipClass,
            String statusLabel,
            String unlockReason,
            boolean canManage) {}

    public record GradingScaleRowModel(
            long id,
            String name,
            String scopeLabel,
            String scaleTypeLabel,
            int bandCount,
            boolean isDefault,
            boolean canManage) {}

    public record BandRowFormModel(
            int index,
            String letter,
            String minPercentText,
            String maxPercentText,
            String gpaPointsText,
            String honorsGpaPointsText,
            String apGpaPointsText,
            boolean earnsCredit) {}

    public record GradingSetupPageModel(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            PivotPermissions pivots,
            boolean canManageDistrict,
            BannerModel banner,
            long selectedSchoolYearId,
            List<OptionItem> schoolYearOptions,
            List<OptionItem> termOptions,
            List<SchoolOption> manageableSchools,
            List<GradingPeriodRowModel> periods,
            GradingPeriodRowModel unlockingPeriod,
            List<GradingScaleRowModel> scales,
            // Band editor state
            Long editingScaleId,
            String editingScaleIdText,
            String editingScaleName,
            String editingScaleType,
            String editingScaleSchoolIdText,
            boolean editingScaleDefault,
            List<BandRowFormModel> editingBands,
            String addBandRowHref) {}

    // ---- /district/attendance-codes -------------------------------------------------------------------------

    public record AttendanceCodeRowModel(
            long id,
            String code,
            String label,
            String category,
            String categoryLabel,
            boolean countsAsPresent,
            boolean countsForCountDay,
            boolean excused,
            boolean countsTowardTruancy,
            boolean defaultPresent,
            boolean requiresNote,
            boolean teacherSelectable,
            int sortOrder,
            boolean active) {}

    public record AttendanceCodesPageModel(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            PivotPermissions pivots,
            BannerModel banner,
            int activeCount,
            int totalCount,
            List<AttendanceCodeRowModel> codes,
            // Add/Edit form state
            boolean editing,
            String formIdText,
            String formCode,
            String formLabel,
            String formCategory,
            int formSortOrder,
            boolean formCountsAsPresent,
            boolean formCountsForCountDay,
            boolean formCountsTowardTruancy,
            boolean formDefaultPresent,
            boolean formRequiresNote,
            boolean formTeacherSelectable,
            boolean formActive) {}
}
