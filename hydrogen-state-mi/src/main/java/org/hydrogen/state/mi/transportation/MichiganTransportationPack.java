package org.hydrogen.state.mi.transportation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.Month;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.hydrogen.spi.transportation.TransportationCompliancePack;

/**
 * Pure-computation Michigan Pupil Transportation compliance pack:
 * <ul>
 *   <li>5-day Fall Count Week calculator (Monday-Friday containing the first Wednesday in October);</li>
 *   <li>SE-4159-RL (Regular/Vocational) and SE-4159-SL (Specialized Section 52/53a) morning ridership &amp;
 *       odometer mileage evaluator with 3-year audit retention (Michigan Administrative Code R. 388.374);</li>
 *   <li>SE-4094 IEP-to-Specialized-Route reconciliation diagnostics.</li>
 * </ul>
 */
public final class MichiganTransportationPack implements TransportationCompliancePack {

    public static final int RETENTION_YEARS = 3;
    private static final BigDecimal ZERO_AVG = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
    private static final BigDecimal ZERO_MILES = BigDecimal.ZERO.setScale(1, RoundingMode.HALF_UP);

    @Override
    public CountWeekRange fallCountWeek(int schoolYearStart) {
        if (schoolYearStart < 1990 || schoolYearStart > 2200) {
            throw new IllegalArgumentException("Invalid schoolYearStart: " + schoolYearStart);
        }
        LocalDate firstOct = LocalDate.of(schoolYearStart, Month.OCTOBER, 1);
        LocalDate countWednesday = firstOct.with(TemporalAdjusters.firstInMonth(DayOfWeek.WEDNESDAY));
        LocalDate monday = countWednesday.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate friday = monday.plusDays(4);
        List<LocalDate> dates = List.of(
                monday,
                monday.plusDays(1),
                monday.plusDays(2),
                monday.plusDays(3),
                friday);
        return new CountWeekRange(schoolYearStart, monday, friday, countWednesday, dates);
    }

    @Override
    public LocalDate retentionExpiryDate(LocalDate certifiedOn) {
        Objects.requireNonNull(certifiedOn, "certifiedOn");
        return certifiedOn.plusYears(RETENTION_YEARS);
    }

    @Override
    public CountWeekEvaluation evaluateCountWeek(int schoolYearStart, List<CountWeekLogInput> logs) {
        CountWeekRange range = fallCountWeek(schoolYearStart);
        List<CountWeekLogInput> safeLogs = logs == null ? List.of() : logs;
        List<String> globalDiagnostics = new ArrayList<>();

        Map<Long, List<CountWeekLogInput>> byRoute = new LinkedHashMap<>();
        for (CountWeekLogInput log : safeLogs) {
            if (log == null) {
                continue;
            }
            byRoute.computeIfAbsent(log.routeId(), k -> new ArrayList<>()).add(log);
        }

        List<RouteCountWeekSummary> regular = new ArrayList<>();
        List<RouteCountWeekSummary> specialized = new ArrayList<>();
        BigDecimal regularAvgTotal = ZERO_AVG;
        BigDecimal specializedAvgTotal = ZERO_AVG;
        BigDecimal totalMilesAll = ZERO_MILES;

        List<Map.Entry<Long, List<CountWeekLogInput>>> sortedRoutes = byRoute.entrySet().stream()
                .sorted(Comparator.comparing(
                        e -> safeCode(e.getValue().getFirst().routeCode()),
                        String.CASE_INSENSITIVE_ORDER))
                .toList();

        for (Map.Entry<Long, List<CountWeekLogInput>> entry : sortedRoutes) {
            List<CountWeekLogInput> routeLogs = entry.getValue();
            CountWeekLogInput sample = routeLogs.getFirst();
            String vCat = normalizeCategory(sample.vehicleCategory());
            boolean isSpecialized = VEHICLE_SPECIALIZED_SE.equals(vCat);
            String formCode = isSpecialized ? FORM_SE_4159_SL : FORM_SE_4159_RL;

            List<String> routeDiags = new ArrayList<>();
            Set<LocalDate> seenDates = new LinkedHashSet<>();
            int validDays = 0;
            int totalMorning = 0;
            int totalEarly = 0;
            int totalNonpublic = 0;
            int totalSoc = 0;
            BigDecimal routeMiles = ZERO_MILES;
            boolean allCertified = true;
            LocalDate maxRetain = null;

            for (CountWeekLogInput row : routeLogs) {
                if (row.legType() != null && !row.legType().isBlank() && !"am".equalsIgnoreCase(row.legType().trim())) {
                    routeDiags.add("Excluded non-morning trip (" + row.legType() + ") on " + row.logDate()
                            + "; SE-4159 counts morning trips to school only.");
                    continue;
                }
                if (row.logDate() == null) {
                    routeDiags.add("Missing log date on route " + safeCode(row.routeCode()) + ".");
                    continue;
                }
                if (!seenDates.add(row.logDate())) {
                    routeDiags.add("Duplicate count-week log date " + row.logDate() + " on route " + safeCode(row.routeCode()) + ".");
                    continue;
                }
                if (row.logDate().isBefore(range.monday()) || row.logDate().isAfter(range.friday())) {
                    routeDiags.add("Log date " + row.logDate() + " falls outside Michigan October Count Week ("
                            + range.monday() + " to " + range.friday() + ").");
                }
                if (row.morningRiderCount() < 0) {
                    routeDiags.add("Negative morning rider count on " + row.logDate() + ".");
                    continue;
                }

                validDays++;
                totalMorning += row.morningRiderCount();
                totalEarly += Math.max(0, row.earlyChildhoodRiderCount());
                totalNonpublic += Math.max(0, row.nonpublicRiderCount());
                totalSoc += Math.max(0, row.socRiderCount());

                if (row.startOdometer() != null && row.endOdometer() != null) {
                    BigDecimal diff = row.endOdometer().subtract(row.startOdometer()).setScale(1, RoundingMode.HALF_UP);
                    if (diff.signum() < 0) {
                        routeDiags.add("End odometer is less than start odometer on " + row.logDate() + ".");
                    } else {
                        routeMiles = routeMiles.add(diff);
                    }
                }
                if (!row.certified()) {
                    allCertified = false;
                } else {
                    LocalDate retain = row.retainUntilDate() != null
                            ? row.retainUntilDate()
                            : retentionExpiryDate(row.logDate());
                    if (maxRetain == null || retain.isAfter(maxRetain)) {
                        maxRetain = retain;
                    }
                }
            }

            if (validDays == 0) {
                allCertified = false;
                routeDiags.add("No valid morning count-week entries recorded.");
            } else if (validDays < 5) {
                routeDiags.add("Logged " + validDays + " of 5 operating days in Count Week.");
            }
            if (!allCertified && validDays > 0) {
                routeDiags.add("Pending certification (3-year retention starts on certification).");
            }
            if (totalEarly > 0) {
                routeDiags.add("Includes " + totalEarly + " Early 4s / Head Start rider-day(s) — retain eligibility documentation.");
            }
            if (totalNonpublic > 0) {
                routeDiags.add("Includes " + totalNonpublic + " nonpublic/parochial rider-day(s) — verify MDE criteria.");
            }
            if (totalSoc > 0) {
                routeDiags.add("Includes " + totalSoc + " School of Choice rider-day(s) — verify local transport policy.");
            }

            BigDecimal avg = validDays > 0
                    ? BigDecimal.valueOf(totalMorning).divide(BigDecimal.valueOf(validDays), 2, RoundingMode.HALF_UP)
                    : ZERO_AVG;

            RouteCountWeekSummary summary = new RouteCountWeekSummary(
                    sample.routeId(),
                    safeCode(sample.routeCode()),
                    sample.routeName() == null ? "" : sample.routeName(),
                    sample.busNumber(),
                    vCat,
                    formCode,
                    validDays,
                    totalMorning,
                    avg,
                    routeMiles,
                    totalEarly,
                    totalNonpublic,
                    totalSoc,
                    allCertified,
                    allCertified ? maxRetain : null,
                    routeDiags);

            if (isSpecialized) {
                specialized.add(summary);
                specializedAvgTotal = specializedAvgTotal.add(avg);
            } else {
                regular.add(summary);
                regularAvgTotal = regularAvgTotal.add(avg);
            }
            totalMilesAll = totalMilesAll.add(routeMiles);
        }

        if (regular.isEmpty() && specialized.isEmpty()) {
            globalDiagnostics.add("No SE-4159 Count Week ridership logs recorded for " + schoolYearStart + ".");
        }

        return new CountWeekEvaluation(
                range,
                regular,
                specialized,
                regularAvgTotal.setScale(2, RoundingMode.HALF_UP),
                specializedAvgTotal.setScale(2, RoundingMode.HALF_UP),
                totalMilesAll.setScale(1, RoundingMode.HALF_UP),
                globalDiagnostics);
    }

    @Override
    public Se4094ReconciliationResult reconcileSpecializedRoutes(List<Se4094StudentRecord> students) {
        if (students == null || students.isEmpty()) {
            return new Se4094ReconciliationResult(0, 0, 0, List.of());
        }
        int matched = 0;
        int missingRoute = 0;
        int withoutIep = 0;
        List<Se4094Diagnostic> diagnostics = new ArrayList<>();

        for (Se4094StudentRecord student : students) {
            if (student == null) {
                continue;
            }
            if (student.hasActiveIepTransportMandate()) {
                if (student.assignedSpecializedRoute() || student.hasAlternateArrangement()) {
                    matched++;
                } else {
                    missingRoute++;
                    diagnostics.add(new Se4094Diagnostic(
                            student.studentId(),
                            student.sisId(),
                            student.displayName(),
                            DIAG_IEP_MISSING_ROUTE,
                            "error",
                            "Active IEP mandates specialized transportation, but no active specialized route or alternate arrangement is assigned."));
                }
            } else if (student.assignedSpecializedRoute()) {
                withoutIep++;
                diagnostics.add(new Se4094Diagnostic(
                        student.studentId(),
                        student.sisId(),
                        student.displayName(),
                        DIAG_ROUTE_WITHOUT_IEP,
                        "warning",
                        "Assigned to a specialized_se route without an active IEP specialized transportation mandate (SE-4094 Sec. 52/53a audit risk)."));
            }
        }
        return new Se4094ReconciliationResult(matched, missingRoute, withoutIep, diagnostics);
    }

    private static String normalizeCategory(String raw) {
        if (raw == null || raw.isBlank()) {
            return VEHICLE_REGULAR_VOCATIONAL;
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case VEHICLE_SPECIALIZED_SE -> VEHICLE_SPECIALIZED_SE;
            case VEHICLE_VAN_ALTERNATE -> VEHICLE_VAN_ALTERNATE;
            default -> VEHICLE_REGULAR_VOCATIONAL;
        };
    }

    private static String safeCode(String s) {
        return s == null ? "" : s.trim();
    }
}
