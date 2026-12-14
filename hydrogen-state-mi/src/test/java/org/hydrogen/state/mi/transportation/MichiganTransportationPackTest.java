package org.hydrogen.state.mi.transportation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.hydrogen.spi.transportation.TransportationCompliancePack;
import org.hydrogen.spi.transportation.TransportationCompliancePack.CountWeekEvaluation;
import org.hydrogen.spi.transportation.TransportationCompliancePack.CountWeekLogInput;
import org.hydrogen.spi.transportation.TransportationCompliancePack.CountWeekRange;
import org.hydrogen.spi.transportation.TransportationCompliancePack.Se4094ReconciliationResult;
import org.hydrogen.spi.transportation.TransportationCompliancePack.Se4094StudentRecord;
import org.junit.jupiter.api.Test;

/** Pure-Java unit proof for Michigan SE-4159-RL/SL Count Week &amp; SE-4094 specialized transport reconciliation. */
class MichiganTransportationPackTest {

    private final MichiganTransportationPack pack = new MichiganTransportationPack();

    @Test
    void computesExactMichiganOctoberCountWeekContainingFirstWednesday() {
        // Oct 1, 2026 is Thursday -> first Wednesday is Oct 7 -> Mon Oct 5 to Fri Oct 9.
        CountWeekRange cw2026 = pack.fallCountWeek(2026);
        assertThat(cw2026.countWednesday()).isEqualTo(LocalDate.of(2026, 10, 7));
        assertThat(cw2026.monday()).isEqualTo(LocalDate.of(2026, 10, 5));
        assertThat(cw2026.friday()).isEqualTo(LocalDate.of(2026, 10, 9));
        assertThat(cw2026.operatingDates()).hasSize(5);

        // Oct 1, 2025 is Wednesday -> Mon Sep 29 to Fri Oct 3.
        CountWeekRange cw2025 = pack.fallCountWeek(2025);
        assertThat(cw2025.countWednesday()).isEqualTo(LocalDate.of(2025, 10, 1));
        assertThat(cw2025.monday()).isEqualTo(LocalDate.of(2025, 9, 29));
        assertThat(cw2025.friday()).isEqualTo(LocalDate.of(2025, 10, 3));

        assertThat(pack.retentionExpiryDate(LocalDate.of(2026, 10, 12)))
                .isEqualTo(LocalDate.of(2029, 10, 12));
        assertThatThrownBy(() -> pack.fallCountWeek(26)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void separatesSe4159RlAndSlComputesExactBigDecimalAveragesMileageAndExcludesPmTrips() {
        LocalDate mon = LocalDate.of(2026, 10, 5);
        LocalDate tue = LocalDate.of(2026, 10, 6);
        LocalDate wed = LocalDate.of(2026, 10, 7);
        LocalDate thu = LocalDate.of(2026, 10, 8);
        LocalDate fri = LocalDate.of(2026, 10, 9);

        List<CountWeekLogInput> logs = List.of(
                // Regular route R-14: 5 days -> riders 41+43+44+42+43 = 213 -> avg 42.60; 12.5 mi/day -> 62.5 mi.
                log(1L, "R-14", "Maple Run", "14", "am", "regular_vocational", mon, "1000.0", "1012.5", 41, 0, 2, 0, 1, true),
                log(1L, "R-14", "Maple Run", "14", "am", "regular_vocational", tue, "1025.0", "1037.5", 43, 0, 2, 0, 1, true),
                log(1L, "R-14", "Maple Run", "14", "am", "regular_vocational", wed, "1050.0", "1062.5", 44, 0, 2, 0, 1, true),
                log(1L, "R-14", "Maple Run", "14", "am", "regular_vocational", thu, "1075.0", "1087.5", 42, 0, 2, 0, 1, true),
                log(1L, "R-14", "Maple Run", "14", "am", "regular_vocational", fri, "1100.0", "1112.5", 43, 0, 2, 0, 1, true),
                // Accidental PM entry on same route -> excluded with diagnostic.
                log(1L, "R-14", "Maple Run", "14", "pm", "regular_vocational", mon, "1012.5", "1025.0", 40, 0, 0, 0, 0, false),
                // Specialized route SE-02: 3 days -> riders 7+8+7 = 22 -> avg 7.33; miles 20.4 + 20.6 + 19.0 = 60.0.
                log(2L, "SE-02", "Lift Bus 2", "52", "am", "specialized_se", mon, "500.0", "520.4", 7, 7, 0, 0, 0, false),
                log(2L, "SE-02", "Lift Bus 2", "52", "am", "specialized_se", tue, "540.0", "560.6", 8, 8, 0, 0, 0, false),
                log(2L, "SE-02", "Lift Bus 2", "52", "am", "specialized_se", wed, "580.0", "599.0", 7, 7, 0, 0, 0, false));

        CountWeekEvaluation eval = pack.evaluateCountWeek(2026, logs);
        assertThat(eval.regularVocationalRoutes()).hasSize(1);
        assertThat(eval.specializedRoutes()).hasSize(1);

        var rl = eval.regularVocationalRoutes().getFirst();
        assertThat(rl.formCode()).isEqualTo(TransportationCompliancePack.FORM_SE_4159_RL);
        assertThat(rl.daysLogged()).isEqualTo(5);
        assertThat(rl.totalMorningRiders()).isEqualTo(213);
        assertThat(rl.averageDailyRiders()).isEqualByComparingTo("42.60");
        assertThat(rl.totalMiles()).isEqualByComparingTo("62.5");
        assertThat(rl.allDaysCertified()).isTrue();
        assertThat(rl.retainUntilDate()).isEqualTo(LocalDate.of(2029, 10, 9));
        assertThat(rl.diagnostics()).anyMatch(d -> d.contains("Excluded non-morning trip"));

        var sl = eval.specializedRoutes().getFirst();
        assertThat(sl.formCode()).isEqualTo(TransportationCompliancePack.FORM_SE_4159_SL);
        assertThat(sl.daysLogged()).isEqualTo(3);
        assertThat(sl.averageDailyRiders()).isEqualByComparingTo("7.33");
        assertThat(sl.totalMiles()).isEqualByComparingTo("60.0");
        assertThat(sl.allDaysCertified()).isFalse();
        assertThat(sl.diagnostics()).anyMatch(d -> d.contains("3 of 5 operating days"));

        assertThat(eval.regularTotalAverageRiders()).isEqualByComparingTo("42.60");
        assertThat(eval.specializedTotalAverageRiders()).isEqualByComparingTo("7.33");
        assertThat(eval.totalCountWeekMiles()).isEqualByComparingTo("122.5");
    }

    @Test
    void reconcilesSe4094IepMandatesAgainstSpecializedRoutes() {
        List<Se4094StudentRecord> records = List.of(
                new Se4094StudentRecord(1L, "S-1", "Matched, Student", "04", 1L, true, true, false),
                new Se4094StudentRecord(2L, "S-2", "Alt, Student", "05", 1L, true, false, true),
                new Se4094StudentRecord(3L, "S-3", "Missing, Route", "03", 1L, true, false, false),
                new Se4094StudentRecord(4L, "S-4", "No, Mandate", "06", 1L, false, true, false),
                new Se4094StudentRecord(5L, "S-5", "Regular, Rider", "02", 1L, false, false, false));

        Se4094ReconciliationResult result = pack.reconcileSpecializedRoutes(records);
        assertThat(result.matchedCount()).isEqualTo(2);
        assertThat(result.iepMissingRouteCount()).isEqualTo(1);
        assertThat(result.routeWithoutIepCount()).isEqualTo(1);
        assertThat(result.diagnostics()).hasSize(2);
        assertThat(result.diagnostics()).anyMatch(d ->
                d.studentId() == 3L && TransportationCompliancePack.DIAG_IEP_MISSING_ROUTE.equals(d.code()));
        assertThat(result.diagnostics()).anyMatch(d ->
                d.studentId() == 4L && TransportationCompliancePack.DIAG_ROUTE_WITHOUT_IEP.equals(d.code()));
    }

    private static CountWeekLogInput log(
            long routeId, String code, String name, String bus, String leg, String vcat,
            LocalDate date, String startOdo, String endOdo,
            int am, int se, int ec, int np, int soc, boolean cert) {
        return new CountWeekLogInput(
                routeId, code, name, bus, leg, vcat, date,
                new BigDecimal(startOdo), new BigDecimal(endOdo),
                am, se, ec, np, soc, cert, cert ? date.plusYears(3) : null);
    }
}
