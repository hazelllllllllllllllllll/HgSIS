package org.hydrogen.state.oh.attendance;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.hydrogen.spi.CountDayAuditor;
import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.attendance.CountDayReport;
import org.hydrogen.spi.attendance.CountDayReport.Row;
import org.hydrogen.spi.attendance.CountDayReport.Status;
import org.hydrogen.spi.attendance.CountDayReport.Summary;

/**
 * Pure-JDK Ohio EMIS ADM / FTE membership-funding auditor implementing {@link CountDayAuditor}.
 *
 * <p>Uses {@link BigDecimal} with {@link RoundingMode#HALF_UP} exclusively (zero {@code float} or {@code double}).
 * Evaluates active enrollment overlap on the target funding date, calendar-day proration
 * ({@code effectiveDays / totalDays}, scale 4 {@code HALF_UP}), percent-of-time bounds ({@code 0.00 < FTE <= 1.00}),
 * per-student split-enrollment FTE capping ({@code <= 1.0000}), deterministic {@link CountDayReport} row ordering,
 * and zero-PII validation diagnostics.
 *
 * <p>Stateless and thread-safe.
 */
public final class OhioEmisAdmAuditor implements CountDayAuditor {

    public static final int FTE_SCALE = 4;
    public static final BigDecimal ZERO_FTE = new BigDecimal("0.0000");
    public static final BigDecimal ONE_FTE = new BigDecimal("1.0000");

    public static final String ISSUE_INVALID_DATE_RANGE = "INVALID_DATE_RANGE";
    public static final String ISSUE_FTE_OUT_OF_RANGE = "FTE_OUT_OF_RANGE";
    public static final String ISSUE_FTE_SPLIT_EXCEEDS_ONE = "FTE_SPLIT_EXCEEDS_ONE";

    public static final String SEVERITY_ERROR = "ERROR";
    public static final String SEVERITY_WARNING = "WARNING";

    private static final Set<String> INSTRUCTIONAL_DAY_TYPES = Set.of("instructional", "half_day", "count_day");

    /** Zero-PII validation issue surfaced during Ohio EMIS ADM/FTE evaluation. */
    public record AdmValidationIssue(
            String severity,
            String code,
            long studentId,
            long enrollmentId,
            String field,
            String message) {}

    /** Detailed per-enrollment ADM/FTE breakdown alongside the SPI {@link CountDayReport.Row}. */
    public record AdmEnrollmentDetail(
            long studentId,
            long schoolId,
            long enrollmentId,
            BigDecimal reportedFte,
            BigDecimal prorationFactor,
            BigDecimal proratedFte,
            BigDecimal cappedFte,
            int effectiveDays,
            int totalDays,
            String status) {}

    /** Complete Ohio EMIS ADM audit output containing both the SPI {@link CountDayReport} and validation issues. */
    public record AdmAuditResult(
            CountDayReport report,
            List<AdmEnrollmentDetail> details,
            List<AdmValidationIssue> issues) {

        public AdmAuditResult {
            details = details == null ? List.of() : List.copyOf(details);
            issues = issues == null ? List.of() : List.copyOf(issues);
        }

        public boolean hasErrors() {
            return issues.stream().anyMatch(i -> SEVERITY_ERROR.equals(i.severity()));
        }
    }

    @Override
    public CountDayReport audit(CountDayInput input) {
        return auditAdm(input).report();
    }

    /**
     * Runs the full Ohio EMIS ADM/FTE audit, returning the SPI {@link CountDayReport}, per-enrollment proration
     * details, and zero-PII validation issues.
     */
    public AdmAuditResult auditAdm(CountDayInput input) {
        Objects.requireNonNull(input, "input");
        LocalDate fundingDate = input.countDay();

        if (input.studentIds() != null && input.studentIds().isEmpty()) {
            return emptyResult(fundingDate);
        }

        Set<Long> allowedSchools = new HashSet<>();
        for (CountDayInput.School school : input.schools()) {
            allowedSchools.add(school.id());
        }
        Set<Long> caseload = input.studentIds() == null ? null : new HashSet<>(input.studentIds());

        List<CountDayInput.Enrollment> orderedCandidates = input.enrollments().stream()
                .filter(Objects::nonNull)
                .filter(e -> allowedSchools.isEmpty() || allowedSchools.contains(e.schoolId()))
                .filter(e -> caseload == null || caseload.contains(e.studentId()))
                .sorted(Comparator
                        .comparing((CountDayInput.Enrollment e) -> lower(e.lastName()))
                        .thenComparing(e -> lower(e.firstName()))
                        .thenComparingLong(CountDayInput.Enrollment::studentId)
                        .thenComparingLong(CountDayInput.Enrollment::id))
                .toList();

        if (orderedCandidates.isEmpty()) {
            return emptyResult(fundingDate);
        }

        Map<LocalDate, CountDayInput.CalendarDay> districtCalendar = new HashMap<>();
        Map<Long, Map<LocalDate, CountDayInput.CalendarDay>> schoolCalendars = new HashMap<>();
        for (CountDayInput.CalendarDay day : input.calendarDays()) {
            if (day == null || day.date() == null) {
                continue;
            }
            if (day.schoolId() == null) {
                districtCalendar.put(day.date(), day);
            } else {
                schoolCalendars.computeIfAbsent(day.schoolId(), k -> new HashMap<>()).put(day.date(), day);
            }
        }

        Map<Long, List<LocalDate>> instructionalDatesBySchool = new HashMap<>();
        Map<Long, BigDecimal> remainingCapByStudent = new HashMap<>();
        Set<Long> splitCapFlaggedStudents = new HashSet<>();

        List<Row> rows = new ArrayList<>();
        List<AdmEnrollmentDetail> details = new ArrayList<>();
        List<AdmValidationIssue> issues = new ArrayList<>();

        for (CountDayInput.Enrollment enrollment : orderedCandidates) {
            if (hasInvertedDates(enrollment)) {
                issues.add(new AdmValidationIssue(
                        SEVERITY_ERROR,
                        ISSUE_INVALID_DATE_RANGE,
                        enrollment.studentId(),
                        enrollment.id(),
                        "exitDate",
                        "Enrollment exitDate precedes entryDate."));
                rows.add(new Row(
                        enrollment.studentId(),
                        enrollment.schoolId(),
                        enrollment.id(),
                        Status.NOT_COUNTED,
                        safeReportedFte(enrollment.fte()),
                        ZERO_FTE,
                        0,
                        0,
                        List.of(),
                        null,
                        null));
                details.add(new AdmEnrollmentDetail(
                        enrollment.studentId(),
                        enrollment.schoolId(),
                        enrollment.id(),
                        safeReportedFte(enrollment.fte()),
                        ZERO_FTE,
                        ZERO_FTE,
                        ZERO_FTE,
                        0,
                        0,
                        Status.NOT_COUNTED));
                continue;
            }

            if (!isActiveOnDate(enrollment, fundingDate)) {
                continue;
            }

            if (!isValidPercentOfTime(enrollment.fte())) {
                issues.add(new AdmValidationIssue(
                        SEVERITY_ERROR,
                        ISSUE_FTE_OUT_OF_RANGE,
                        enrollment.studentId(),
                        enrollment.id(),
                        "fte",
                        "Enrollment FTE must satisfy 0.00 < FTE <= 1.00."));
                BigDecimal reported = safeReportedFte(enrollment.fte());
                rows.add(new Row(
                        enrollment.studentId(),
                        enrollment.schoolId(),
                        enrollment.id(),
                        Status.NOT_COUNTED,
                        reported,
                        ZERO_FTE,
                        0,
                        0,
                        List.of(),
                        null,
                        null));
                details.add(new AdmEnrollmentDetail(
                        enrollment.studentId(),
                        enrollment.schoolId(),
                        enrollment.id(),
                        reported,
                        ZERO_FTE,
                        ZERO_FTE,
                        ZERO_FTE,
                        0,
                        0,
                        Status.NOT_COUNTED));
                continue;
            }

            BigDecimal reportedFte = enrollment.fte().setScale(FTE_SCALE, RoundingMode.HALF_UP);
            List<LocalDate> instructionalDates = instructionalDatesBySchool.computeIfAbsent(
                    enrollment.schoolId(),
                    sid -> resolveInstructionalDates(sid, districtCalendar, schoolCalendars));

            int totalDays;
            int effectiveDays;
            BigDecimal prorationFactor;
            if (instructionalDates.isEmpty()) {
                totalDays = 1;
                effectiveDays = 1;
                prorationFactor = ONE_FTE;
            } else {
                totalDays = instructionalDates.size();
                int activeDays = 0;
                for (LocalDate day : instructionalDates) {
                    if (isActiveOnDate(enrollment, day)) {
                        activeDays++;
                    }
                }
                effectiveDays = activeDays;
                prorationFactor = prorateRatio(effectiveDays, totalDays);
            }

            BigDecimal proratedFte = reportedFte.multiply(prorationFactor).setScale(FTE_SCALE, RoundingMode.HALF_UP);
            BigDecimal remainingCap = remainingCapByStudent.getOrDefault(enrollment.studentId(), ONE_FTE);
            BigDecimal cappedFte;
            if (proratedFte.compareTo(remainingCap) > 0) {
                cappedFte = remainingCap.setScale(FTE_SCALE, RoundingMode.HALF_UP);
                if (splitCapFlaggedStudents.add(enrollment.studentId())) {
                    issues.add(new AdmValidationIssue(
                            SEVERITY_WARNING,
                            ISSUE_FTE_SPLIT_EXCEEDS_ONE,
                            enrollment.studentId(),
                            enrollment.id(),
                            "fte",
                            "Combined prorated FTE across split enrollments exceeds 1.0000; capped at 1.0000."));
                }
            } else {
                cappedFte = proratedFte;
            }
            BigDecimal nextRemaining = remainingCap.subtract(cappedFte);
            if (nextRemaining.signum() < 0) {
                nextRemaining = ZERO_FTE;
            }
            remainingCapByStudent.put(enrollment.studentId(), nextRemaining);

            String status;
            if (cappedFte.signum() <= 0) {
                status = Status.NOT_COUNTED;
            } else if (cappedFte.compareTo(reportedFte) < 0) {
                status = Status.PARTIAL_FTE;
            } else {
                status = Status.COUNTED_FULL;
            }

            rows.add(new Row(
                    enrollment.studentId(),
                    enrollment.schoolId(),
                    enrollment.id(),
                    status,
                    reportedFte,
                    cappedFte,
                    totalDays,
                    effectiveDays,
                    List.of(),
                    null,
                    null));
            details.add(new AdmEnrollmentDetail(
                    enrollment.studentId(),
                    enrollment.schoolId(),
                    enrollment.id(),
                    reportedFte,
                    prorationFactor,
                    proratedFte,
                    cappedFte,
                    effectiveDays,
                    totalDays,
                    status));
        }

        CountDayReport report = new CountDayReport(fundingDate, summarize(rows), rows);
        return new AdmAuditResult(report, details, issues);
    }

    /**
     * Computes exact inclusive calendar-day proration ({@code effectiveDays / totalDays}, scale 4
     * {@link RoundingMode#HALF_UP}) for an enrollment over a calendar period {@code [periodStart, periodEnd]}.
     */
    public static BigDecimal prorateCalendarDays(
            LocalDate periodStart,
            LocalDate periodEnd,
            LocalDate entryDate,
            LocalDate exitDate) {
        Objects.requireNonNull(periodStart, "periodStart");
        Objects.requireNonNull(periodEnd, "periodEnd");
        if (periodEnd.isBefore(periodStart)) {
            throw new IllegalArgumentException("periodEnd must not precede periodStart");
        }
        if (entryDate != null && exitDate != null && exitDate.isBefore(entryDate)) {
            throw new IllegalArgumentException("exitDate must not precede entryDate");
        }
        LocalDate overlapStart = (entryDate == null || entryDate.isBefore(periodStart)) ? periodStart : entryDate;
        LocalDate overlapEnd = (exitDate == null || exitDate.isAfter(periodEnd)) ? periodEnd : exitDate;
        if (overlapEnd.isBefore(overlapStart)) {
            return ZERO_FTE;
        }
        long totalDays = ChronoUnit.DAYS.between(periodStart, periodEnd) + 1L;
        long effectiveDays = ChronoUnit.DAYS.between(overlapStart, overlapEnd) + 1L;
        return BigDecimal.valueOf(effectiveDays).divide(BigDecimal.valueOf(totalDays), FTE_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * Computes {@code effectiveDays / totalDays} at scale 4 {@link RoundingMode#HALF_UP}.
     */
    public static BigDecimal prorateRatio(int effectiveDays, int totalDays) {
        if (totalDays <= 0) {
            throw new IllegalArgumentException("totalDays must be positive");
        }
        if (effectiveDays < 0 || effectiveDays > totalDays) {
            throw new IllegalArgumentException("effectiveDays must be between 0 and totalDays inclusive");
        }
        return BigDecimal.valueOf(effectiveDays).divide(BigDecimal.valueOf(totalDays), FTE_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * Checks whether a reported FTE satisfies Ohio percent-of-time bounds ({@code 0.00 < FTE <= 1.00}) and safe
     * {@link BigDecimal} precision limits.
     */
    public static boolean isValidPercentOfTime(BigDecimal fte) {
        if (fte == null || fte.signum() <= 0) {
            return false;
        }
        if (fte.unscaledValue().bitLength() > 67 || fte.precision() > 20) {
            return false;
        }
        long magnitude = (long) fte.precision() - fte.scale() - 1L;
        if (magnitude > 2L) {
            return false;
        }
        return fte.compareTo(BigDecimal.ONE) <= 0;
    }

    private static boolean hasInvertedDates(CountDayInput.Enrollment e) {
        return e.entryDate() != null && e.exitDate() != null && e.exitDate().isBefore(e.entryDate());
    }

    private static boolean isActiveOnDate(CountDayInput.Enrollment e, LocalDate date) {
        boolean started = e.entryDate() == null || !e.entryDate().isAfter(date);
        boolean notExited = e.exitDate() == null || !e.exitDate().isBefore(date);
        return started && notExited;
    }

    private static BigDecimal safeReportedFte(BigDecimal raw) {
        if (raw == null || raw.signum() <= 0) {
            return ZERO_FTE;
        }
        if (raw.unscaledValue().bitLength() > 67 || raw.precision() > 20) {
            return ZERO_FTE;
        }
        long magnitude = (long) raw.precision() - raw.scale() - 1L;
        if (magnitude > 6L || magnitude < -6L) {
            return ZERO_FTE;
        }
        return raw.setScale(FTE_SCALE, RoundingMode.HALF_UP);
    }

    private static List<LocalDate> resolveInstructionalDates(
            long schoolId,
            Map<LocalDate, CountDayInput.CalendarDay> districtCalendar,
            Map<Long, Map<LocalDate, CountDayInput.CalendarDay>> schoolCalendars) {
        Map<LocalDate, CountDayInput.CalendarDay> merged = new LinkedHashMap<>(districtCalendar);
        Map<LocalDate, CountDayInput.CalendarDay> own = schoolCalendars.get(schoolId);
        if (own != null) {
            merged.putAll(own);
        }
        if (merged.isEmpty()) {
            return List.of();
        }
        List<LocalDate> instructional = new ArrayList<>();
        for (Map.Entry<LocalDate, CountDayInput.CalendarDay> entry : merged.entrySet()) {
            CountDayInput.CalendarDay day = entry.getValue();
            if (day != null && day.dayType() != null && INSTRUCTIONAL_DAY_TYPES.contains(day.dayType())) {
                instructional.add(entry.getKey());
            }
        }
        instructional.sort(Comparator.naturalOrder());
        return List.copyOf(instructional);
    }

    private static AdmAuditResult emptyResult(LocalDate fundingDate) {
        return new AdmAuditResult(new CountDayReport(fundingDate, summarize(List.of()), List.of()), List.of(), List.of());
    }

    private static Summary summarize(List<Row> rows) {
        int countedFull = 0;
        int partialFte = 0;
        int notCounted = 0;
        BigDecimal enrolled = ZERO_FTE;
        BigDecimal countable = ZERO_FTE;
        for (Row row : rows) {
            if (Status.COUNTED_FULL.equals(row.status())) {
                countedFull++;
            } else if (Status.PARTIAL_FTE.equals(row.status())) {
                partialFte++;
            } else {
                notCounted++;
            }
            enrolled = enrolled.add(row.enrolledFte());
            countable = countable.add(row.countableFte());
        }
        return new Summary(
                rows.size(),
                countedFull,
                0,
                0,
                0,
                partialFte,
                notCounted,
                enrolled.setScale(FTE_SCALE, RoundingMode.HALF_UP),
                countable.setScale(FTE_SCALE, RoundingMode.HALF_UP));
    }

    private static String lower(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT);
    }
}
