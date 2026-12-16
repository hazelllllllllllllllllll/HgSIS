package org.hydrogen.state.mi.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.hydrogen.spi.health.ImmunizationCompliancePack.*;
import org.hydrogen.state.mi.Michigan2026StatePack;
import org.junit.jupiter.api.Test;

/**
 * Pure-JVM statutory proofs for Michigan MCIR / SIRS &amp; Kindergarten Vision/Hearing/KOHA compliance.
 */
class MichiganImmunizationPackTest {

    private final MichiganImmunizationPack pack = new MichiganImmunizationPack();

    @Test
    void wiredIntoMichigan2026StatePackWithNov1AndFeb1Deadlines() {
        var opt = new Michigan2026StatePack().immunizationPack();
        assertThat(opt).isPresent();
        var deadlines = opt.get().deadlines(2026);
        assertThat(deadlines).hasSize(2);
        assertThat(deadlines.get(0).dueDate()).isEqualTo(LocalDate.of(2026, 11, 1));
        assertThat(deadlines.get(0).targetBps()).isEqualTo(9000);
        assertThat(deadlines.get(1).dueDate()).isEqualTo(LocalDate.of(2027, 2, 1));
        assertThat(deadlines.get(1).targetBps()).isEqualTo(9500);
    }

    @Test
    void deduplicatesPriorYearDkOrY5CompleteStudentsButRetainsPriorIncompletes() {
        assertThat(pack.classifyStudent(new CohortInput("K", LocalDate.of(2025, 8, 25), 2026, true, "complete")))
                .isEqualTo(CohortClassification.DEDUP_PRIOR_DK_Y5);
        assertThat(pack.classifyStudent(new CohortInput("KG", LocalDate.of(2025, 8, 25), 2026, true, "waiver")))
                .isEqualTo(CohortClassification.DEDUP_PRIOR_DK_Y5);
        assertThat(pack.classifyStudent(new CohortInput("K", LocalDate.of(2025, 8, 25), 2026, true, "incomplete")))
                .isEqualTo(CohortClassification.KINDERGARTEN_ENTRY);
        assertThat(pack.classifyStudent(new CohortInput("07", LocalDate.of(2020, 8, 25), 2026, false, null)))
                .isEqualTo(CohortClassification.GRADE_7);
        assertThat(pack.classifyStudent(new CohortInput("10", LocalDate.of(2026, 10, 14), 2026, false, null)))
                .isEqualTo(CohortClassification.NEW_ENTRANT_WINTER);
    }

    @Test
    void rejectsUncertifiedNonmedicalWaiverAndHonorsAuthoritativeMcirPrecedence() {
        // Parent letter without LHD certification -> UNCERTIFIED_WAIVER -> incomplete!
        WaiverRecord uncertified = new WaiverRecord(
                "nonmedical_philosophical", List.of("MMR", "VARICELLA"), false, null, null,
                null, false, LocalDate.of(2026, 8, 1), null, "kindergarten");
        LocalComplianceAssessment badWaiver = pack.evaluateLocally(new StudentImmunizationSnapshot(
                "K", CohortClassification.KINDERGARTEN_ENTRY, LocalDate.of(2026, 10, 15),
                null, null, List.of(), List.of(uncertified), List.of()));
        assertThat(badWaiver.effectiveStatus()).isEqualTo("incomplete");
        assertThat(badWaiver.flags()).contains("UNCERTIFIED_WAIVER");
        assertThat(badWaiver.missingScreenings()).containsExactly("vision", "hearing", "dental_koha");

        // Certified LHD waiver covering all groups -> waiver!
        WaiverRecord certified = new WaiverRecord(
                "nonmedical_religious", List.of("ALL"), true, "WAYNE-LHD", LocalDate.of(2026, 8, 20),
                null, false, LocalDate.of(2026, 8, 20), null, "kindergarten");
        LocalComplianceAssessment goodWaiver = pack.evaluateLocally(new StudentImmunizationSnapshot(
                "K", CohortClassification.KINDERGARTEN_ENTRY, LocalDate.of(2026, 10, 15),
                null, null, List.of(), List.of(certified),
                List.of(
                        new ScreeningRecord("vision", LocalDate.of(2026, 9, 1), "pass", null),
                        new ScreeningRecord("hearing", LocalDate.of(2026, 9, 1), "pass", null),
                        new ScreeningRecord("dental_koha", LocalDate.of(2026, 9, 1), "pass", "class_1_none"))));
        assertThat(goodWaiver.effectiveStatus()).isEqualTo("waiver");
        assertThat(goodWaiver.missingScreenings()).isEmpty();

        // Authoritative MCIR "incomplete" overrides locally-complete doses and flags discrepancy!
        LocalComplianceAssessment mcirWins = pack.evaluateLocally(new StudentImmunizationSnapshot(
                "K", CohortClassification.KINDERGARTEN_ENTRY, LocalDate.of(2026, 10, 15),
                "incomplete", null, List.of(), List.of(certified), List.of()));
        assertThat(mcirWins.effectiveStatus()).isEqualTo("incomplete");
        assertThat(mcirWins.localComputedStatus()).isEqualTo("waiver");
        assertThat(mcirWins.authoritativeUsed()).isTrue();
        assertThat(mcirWins.flags()).contains("MCIR_LOCAL_DISCREPANCY");
    }

    @Test
    void computesExactBuildingBpsNeededCountsStrictCsvSrxfAndImportParsing() {
        // MCL 388.1767: complete + waiver + provisional count in the compliant numerator.
        // 80 complete + 8 waiver + 4 provisional = 92 compliant out of 100 reportable -> 92.00%,
        // meets 90% Nov 1 (0 needed), needs 3 for 95% Feb 1.
        List<String> statuses = new java.util.ArrayList<>();
        for (int i = 0; i < 80; i++) statuses.add("complete");
        for (int i = 0; i < 8; i++) statuses.add("waiver");
        for (int i = 0; i < 4; i++) statuses.add("provisional");
        for (int i = 0; i < 8; i++) statuses.add("incomplete");
        BuildingComplianceSummary sum = pack.summarizeBuilding(statuses, 3, 9000, 9500);
        assertThat(sum.reportableCount()).isEqualTo(100);
        assertThat(sum.compliantCount()).isEqualTo(92);
        assertThat(sum.provisionalCount()).isEqualTo(4);
        assertThat(sum.compliancePercent()).isEqualByComparingTo(new BigDecimal("92.00"));
        assertThat(sum.complianceBps()).isEqualTo(9200);
        assertThat(sum.neededForNov1()).isZero();
        assertThat(sum.neededForFeb1()).isEqualTo(3);
        assertThat(sum.dedupedDkY5Count()).isEqualTo(3);

        // Below 90%: 78 complete + 6 waiver + 4 provisional + 12 incomplete -> 88.00%, needs 2 for Nov 1 & 7 for Feb 1.
        List<String> belowNov1 = new java.util.ArrayList<>();
        for (int i = 0; i < 78; i++) belowNov1.add("complete");
        for (int i = 0; i < 6; i++) belowNov1.add("waiver");
        for (int i = 0; i < 4; i++) belowNov1.add("provisional");
        for (int i = 0; i < 12; i++) belowNov1.add("incomplete");
        BuildingComplianceSummary belowSum = pack.summarizeBuilding(belowNov1, 0, 9000, 9500);
        assertThat(belowSum.compliantCount()).isEqualTo(88);
        assertThat(belowSum.complianceBps()).isEqualTo(8800);
        assertThat(belowSum.neededForNov1()).isEqualTo(2);
        assertThat(belowSum.neededForFeb1()).isEqualTo(7);

        // Strict 4-column headerless MCIR CSV (UTF-8 no BOM, CRLF, stripped commas).
        RegistryExportRow row = new RegistryExportRow(
                1L, "A-1001", "9940281741", "Hernandez, Jr.", "Maya", "L",
                LocalDate.of(2019, 4, 15), "F", "K", "04123", "100 Main St", "Plymouth", "MI", "48170", "734-555-0100");
        ExportedFeed csv = pack.exportRoster(MichiganImmunizationPack.FORMAT_MCIR_CSV, List.of(row), Map.of("idField", "sis_id"));
        assertThat(csv.ok()).isTrue();
        String csvText = new String(csv.content(), StandardCharsets.UTF_8);
        assertThat(csvText).doesNotStartWith("\uFEFF");
        assertThat(csvText).isEqualTo("20190415,Hernandez Jr.,Maya,A-1001\r\n");

        // SRXF fails closed when stateSchoolCode is missing.
        RegistryExportRow badSrxfRow = new RegistryExportRow(
                2L, "A-1002", null, "Doe", "Sam", null, LocalDate.of(2019, 1, 1), "M", "K", null,
                null, null, null, null, null);
        ExportedFeed badSrxf = pack.exportRoster(MichiganImmunizationPack.FORMAT_MCIR_SRXF, List.of(badSrxfRow), Map.of());
        assertThat(badSrxf.ok()).isFalse();
        assertThat(badSrxf.errors()).anyMatch(e -> "stateSchoolCode".equals(e.field()));

        // SRXF succeeds with exact 166-char line + CRLF.
        ExportedFeed goodSrxf = pack.exportRoster(MichiganImmunizationPack.FORMAT_MCIR_SRXF, List.of(row), Map.of());
        assertThat(goodSrxf.ok()).isTrue();
        String srxfText = new String(goodSrxf.content(), StandardCharsets.UTF_8);
        assertThat(srxfText).startsWith("0412320190415Hernandez Jr.").endsWith("\r\n");

        // Parse MCIR status import CSV.
        String importCsv = "StudentID,LastName,FirstName,DOB,Status,MCIR_ID,ProvisionalDue,MissingVaccines\r\n"
                + "A-1001,Hernandez,Maya,20190415,P,MCIR9981,2026-12-01,MMR;VARICELLA\r\n";
        RegistryImportResult imported = pack.parseImport(MichiganImmunizationPack.FORMAT_STATUS_CSV, importCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(imported.parseErrors()).isEmpty();
        assertThat(imported.rows()).hasSize(1);
        assertThat(imported.rows().getFirst().reportedStatus()).isEqualTo("provisional");
        assertThat(imported.rows().getFirst().missingVaccines()).containsExactly("MMR", "VARICELLA");
    }

    @Test
    void enforcesGrade7AndNewEntrantTdapCvx115PolioAge4AndMcv4Rules() {
        LocalDate dob = LocalDate.of(2014, 3, 10);
        LocalDate evalDate = LocalDate.of(2026, 10, 15);

        List<DoseRecord> baseNonDtap = List.of(
                new DoseRecord("10", "POLIO", LocalDate.of(2014, 5, 10), false),
                new DoseRecord("10", "POLIO", LocalDate.of(2014, 7, 10), false),
                new DoseRecord("10", "POLIO", LocalDate.of(2018, 4, 1), false), // 3rd dose at age >= 4 -> valid!
                new DoseRecord("03", "MMR", LocalDate.of(2015, 4, 1), false),
                new DoseRecord("03", "MMR", LocalDate.of(2018, 4, 1), false),
                new DoseRecord("08", "HEPB", LocalDate.of(2014, 3, 11), false),
                new DoseRecord("08", "HEPB", LocalDate.of(2014, 5, 10), false),
                new DoseRecord("08", "HEPB", LocalDate.of(2014, 11, 10), false),
                new DoseRecord("21", "VARICELLA", LocalDate.of(2015, 4, 1), false),
                new DoseRecord("21", "VARICELLA", LocalDate.of(2018, 4, 1), false),
                new DoseRecord("114", "MCV4", LocalDate.of(2025, 8, 1), false));

        // 5 childhood DTaP doses (CVX 20, all before age 11) must NEVER pass 7th-grade Tdap!
        List<DoseRecord> fiveChildhoodDtap = new java.util.ArrayList<>(baseNonDtap);
        fiveChildhoodDtap.add(new DoseRecord("20", "DTAP_TDAP", LocalDate.of(2014, 5, 10), false));
        fiveChildhoodDtap.add(new DoseRecord("20", "DTAP_TDAP", LocalDate.of(2014, 7, 10), false));
        fiveChildhoodDtap.add(new DoseRecord("20", "DTAP_TDAP", LocalDate.of(2014, 9, 10), false));
        fiveChildhoodDtap.add(new DoseRecord("20", "DTAP_TDAP", LocalDate.of(2015, 6, 10), false));
        fiveChildhoodDtap.add(new DoseRecord("20", "DTAP_TDAP", LocalDate.of(2018, 4, 1), false));

        LocalComplianceAssessment failsChildhoodDtap = pack.evaluateLocally(new StudentImmunizationSnapshot(
                "07", CohortClassification.GRADE_7, evalDate, null, null,
                fiveChildhoodDtap, List.of(), List.of(), dob));
        assertThat(failsChildhoodDtap.effectiveStatus()).isEqualTo("incomplete");
        assertThat(failsChildhoodDtap.missingVaccineGroups()).containsExactly("DTAP_TDAP");
        assertThat(failsChildhoodDtap.flags()).contains("MISSING_ADOLESCENT_TDAP");

        // Adding CVX 115 (Tdap) passes 7th grade!
        List<DoseRecord> withCvx115 = new java.util.ArrayList<>(fiveChildhoodDtap);
        withCvx115.add(new DoseRecord("115", "DTAP_TDAP", LocalDate.of(2025, 8, 1), false));
        LocalComplianceAssessment passesCvx115 = pack.evaluateLocally(new StudentImmunizationSnapshot(
                "07", CohortClassification.GRADE_7, evalDate, null, null,
                withCvx115, List.of(), List.of(), dob));
        assertThat(passesCvx115.effectiveStatus()).isEqualTo("complete");
        assertThat(passesCvx115.missingVaccineGroups()).isEmpty();

        // 3 infant Polio doses (all before 4th birthday) fail Polio check!
        List<DoseRecord> infantPolio = new java.util.ArrayList<>();
        for (DoseRecord d : withCvx115) {
            if (!"POLIO".equals(d.vaccineGroup())) {
                infantPolio.add(d);
            }
        }
        infantPolio.add(new DoseRecord("10", "POLIO", LocalDate.of(2014, 5, 10), false));
        infantPolio.add(new DoseRecord("10", "POLIO", LocalDate.of(2014, 7, 10), false));
        infantPolio.add(new DoseRecord("10", "POLIO", LocalDate.of(2015, 9, 10), false)); // age 1.5 < 4!
        LocalComplianceAssessment failsInfantPolio = pack.evaluateLocally(new StudentImmunizationSnapshot(
                "07", CohortClassification.GRADE_7, evalDate, null, null,
                infantPolio, List.of(), List.of(), dob));
        assertThat(failsInfantPolio.effectiveStatus()).isEqualTo("incomplete");
        assertThat(failsInfantPolio.missingVaccineGroups()).containsExactly("POLIO");

        // Grade 10 new entrant requires BOTH adolescent Tdap AND MCV4.
        List<DoseRecord> noMcv4NoTdap = new java.util.ArrayList<>();
        for (DoseRecord d : fiveChildhoodDtap) {
            if (!"MCV4".equals(d.vaccineGroup())) {
                noMcv4NoTdap.add(d);
            }
        }
        LocalComplianceAssessment g10NewEntrantMissing = pack.evaluateLocally(new StudentImmunizationSnapshot(
                "10", CohortClassification.NEW_ENTRANT_FALL, evalDate, null, null,
                noMcv4NoTdap, List.of(), List.of(), dob));
        assertThat(g10NewEntrantMissing.effectiveStatus()).isEqualTo("incomplete");
        assertThat(g10NewEntrantMissing.missingVaccineGroups()).containsExactlyInAnyOrder("DTAP_TDAP", "MCV4");

        List<DoseRecord> g10Complete = new java.util.ArrayList<>(noMcv4NoTdap);
        g10Complete.add(new DoseRecord("115", "DTAP_TDAP", LocalDate.of(2025, 8, 1), false));
        g10Complete.add(new DoseRecord("114", "MCV4", LocalDate.of(2025, 8, 1), false));
        LocalComplianceAssessment g10Passes = pack.evaluateLocally(new StudentImmunizationSnapshot(
                "10", CohortClassification.NEW_ENTRANT_FALL, evalDate, null, null,
                g10Complete, List.of(), List.of(), dob));
        assertThat(g10Passes.effectiveStatus()).isEqualTo("complete");
        assertThat(g10Passes.missingVaccineGroups()).isEmpty();
    }
}
