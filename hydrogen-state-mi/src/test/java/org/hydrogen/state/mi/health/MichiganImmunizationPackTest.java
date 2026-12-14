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
        // 88 compliant out of 100 reportable -> 88.00%, needs 2 for 90% Nov 1 and 7 for 95% Feb 1.
        List<String> statuses = new java.util.ArrayList<>();
        for (int i = 0; i < 80; i++) statuses.add("complete");
        for (int i = 0; i < 8; i++) statuses.add("waiver");
        for (int i = 0; i < 4; i++) statuses.add("provisional");
        for (int i = 0; i < 8; i++) statuses.add("incomplete");
        BuildingComplianceSummary sum = pack.summarizeBuilding(statuses, 3, 9000, 9500);
        assertThat(sum.reportableCount()).isEqualTo(100);
        assertThat(sum.compliancePercent()).isEqualByComparingTo(new BigDecimal("88.00"));
        assertThat(sum.complianceBps()).isEqualTo(8800);
        assertThat(sum.neededForNov1()).isEqualTo(2);
        assertThat(sum.neededForFeb1()).isEqualTo(7);
        assertThat(sum.dedupedDkY5Count()).isEqualTo(3);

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
}
