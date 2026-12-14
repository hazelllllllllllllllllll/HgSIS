package org.hydrogen.spi.transportation;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Pure-computation SPI for state pupil transportation compliance rules (e.g., Michigan SE-4159-RL/SL
 * 5-day Count Week morning ridership evaluation and SE-4094 IEP-to-Specialized-Route reconciliation).
 *
 * <p>Zero external dependencies and zero database/network I/O.
 */
public interface TransportationCompliancePack {

    String FORM_SE_4159_RL = "SE-4159-RL";
    String FORM_SE_4159_SL = "SE-4159-SL";

    String VEHICLE_REGULAR_VOCATIONAL = "regular_vocational";
    String VEHICLE_SPECIALIZED_SE = "specialized_se";
    String VEHICLE_VAN_ALTERNATE = "van_alternate";

    String DIAG_IEP_MISSING_ROUTE = "IEP_MISSING_SPECIALIZED_ROUTE";
    String DIAG_ROUTE_WITHOUT_IEP = "SPECIALIZED_ROUTE_WITHOUT_IEP_MANDATE";

    record CountWeekRange(
            int schoolYearStart,
            LocalDate monday,
            LocalDate friday,
            LocalDate countWednesday,
            List<LocalDate> operatingDates) {

        public CountWeekRange {
            operatingDates = operatingDates == null ? List.of() : List.copyOf(operatingDates);
        }
    }

    record CountWeekLogInput(
            long routeId,
            String routeCode,
            String routeName,
            String busNumber,
            String legType,
            String vehicleCategory,
            LocalDate logDate,
            BigDecimal startOdometer,
            BigDecimal endOdometer,
            int morningRiderCount,
            int specializedRiderCount,
            int earlyChildhoodRiderCount,
            int nonpublicRiderCount,
            int socRiderCount,
            boolean certified,
            LocalDate retainUntilDate) {}

    record RouteCountWeekSummary(
            long routeId,
            String routeCode,
            String routeName,
            String busNumber,
            String vehicleCategory,
            String formCode,
            int daysLogged,
            int totalMorningRiders,
            BigDecimal averageDailyRiders,
            BigDecimal totalMiles,
            int earlyChildhoodRiders,
            int nonpublicRiders,
            int socRiders,
            boolean allDaysCertified,
            LocalDate retainUntilDate,
            List<String> diagnostics) {

        public RouteCountWeekSummary {
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        }
    }

    record CountWeekEvaluation(
            CountWeekRange countWeek,
            List<RouteCountWeekSummary> regularVocationalRoutes,
            List<RouteCountWeekSummary> specializedRoutes,
            BigDecimal regularTotalAverageRiders,
            BigDecimal specializedTotalAverageRiders,
            BigDecimal totalCountWeekMiles,
            List<String> diagnostics) {

        public CountWeekEvaluation {
            regularVocationalRoutes = regularVocationalRoutes == null ? List.of() : List.copyOf(regularVocationalRoutes);
            specializedRoutes = specializedRoutes == null ? List.of() : List.copyOf(specializedRoutes);
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        }
    }

    record Se4094StudentRecord(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            boolean hasActiveIepTransportMandate,
            boolean assignedSpecializedRoute,
            boolean hasAlternateArrangement) {}

    record Se4094Diagnostic(
            long studentId,
            String sisId,
            String displayName,
            String code,
            String severity,
            String message) {}

    record Se4094ReconciliationResult(
            int matchedCount,
            int iepMissingRouteCount,
            int routeWithoutIepCount,
            List<Se4094Diagnostic> diagnostics) {

        public Se4094ReconciliationResult {
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        }
    }

    /** Computes the statutory 5-day Fall Count Week (Mon-Fri) for the given school year start (e.g., 2026). */
    CountWeekRange fallCountWeek(int schoolYearStart);

    /** Returns the statutory audit retention date for a certified count-week log (e.g., +3 years in Michigan). */
    LocalDate retentionExpiryDate(LocalDate certifiedOn);

    /** Validates and summarizes 5-day morning ridership logs split into regular/vocational vs. specialized forms. */
    CountWeekEvaluation evaluateCountWeek(int schoolYearStart, List<CountWeekLogInput> logs);

    /** Reconciles active IEP specialized-transportation mandates against active specialized bus assignments. */
    Se4094ReconciliationResult reconcileSpecializedRoutes(List<Se4094StudentRecord> students);
}
