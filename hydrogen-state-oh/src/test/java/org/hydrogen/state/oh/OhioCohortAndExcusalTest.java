package org.hydrogen.state.oh;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;
import org.hydrogen.spi.StateCompliancePackRegistry;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.state.oh.grading.OhioGraduationAudit;
import org.junit.jupiter.api.Test;

class OhioCohortAndExcusalTest {

    private final OhioGraduationAudit audit = new OhioGraduationAudit();

    @Test
    void pre2022CohortAndDivisionOExcusalShiftFinLitIntoElectivesKeepingTwentyUnitTotal() {
        List<TranscriptEntry> twentyUnitsWithoutFinLit = List.of(
                entry(1, "ela", "English 9-12", "4.00"),
                entry(2, "math", "Algebra I", "1.00"),
                entry(3, "math", "Geometry", "1.00"),
                entry(4, "math", "Algebra II", "1.00"),
                entry(5, "math", "Pre-Calculus", "1.00"),
                entry(6, "science.physical", "Physical Science", "1.00"),
                entry(7, "science.life", "Biology", "1.00"),
                entry(8, "science.advanced", "Chemistry", "1.00"),
                entry(9, "social_studies.american_history", "American History", "1.00"),
                entry(10, "social_studies.american_government", "American Government", "1.00"),
                entry(11, "social_studies.world_history", "World History", "1.00"),
                entry(12, "health", "Health", "0.50"),
                entry(13, "pe", "Physical Education", "0.50"),
                entry(14, "fine_arts", "Band", "1.00"),
                entry(15, "elective", "Electives", "4.00"));

        // 2022+ cohort without FinLit is NOT met (ORC 3313.603(C)(9)(a)).
        GraduationAudit post2022 = audit.audit(new GraduationAuditInput(
                List.of(), twentyUnitsWithoutFinLit, List.of(), "12", 2022, false));
        assertThat(post2022.status()).isNotEqualTo(GraduationAudit.Status.MET);

        // Pre-2022 cohort (e.g. 2021) is exempt from (C)(9)(a); 5.00 Electives keeps total at 20.00.
        GraduationAudit pre2022 = audit.audit(new GraduationAuditInput(
                List.of(), twentyUnitsWithoutFinLit, List.of(), "12", 2021, false));
        assertThat(pre2022.status()).isEqualTo(GraduationAudit.Status.MET);
        assertThat(pre2022.totalRequired()).isEqualByComparingTo("20.00");

        // 2022+ cohort with explicit ORC 3313.603(O) bank/credit-union excusal is MET with 5.00 Electives.
        GraduationAudit excused = audit.audit(new GraduationAuditInput(
                audit.defaultRequirements(), twentyUnitsWithoutFinLit, List.of(), "12", 2023, true));
        assertThat(excused.status()).isEqualTo(GraduationAudit.Status.MET);
        assertThat(excused.totalRequired()).isEqualByComparingTo("20.00");
    }

    @Test
    void sharedSpiRegistryDiscoversOhioPacksDirectlyWithoutMichiganDependency() {
        StateCompliancePackRegistry registry = StateCompliancePackRegistry.fromServiceLoader();
        assertThat(registry.require("OH", 2025)).isInstanceOf(Ohio2025StateCompliancePack.class);
        assertThat(registry.require("OH", 2026)).isInstanceOf(Ohio2026StateCompliancePack.class);
    }

    private static TranscriptEntry entry(long id, String area, String title, String credits) {
        BigDecimal c = new BigDecimal(credits);
        return new TranscriptEntry(
                id, "C-" + id, title, "A", "regular", true, area,
                c, c, true, c, new BigDecimal("4.00"), new BigDecimal("4.00"),
                false, false, null);
    }
}
