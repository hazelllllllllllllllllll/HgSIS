package org.hydrogen.state.mi.standards;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.hydrogen.spi.standards.StandardsCatalogPack;
import org.hydrogen.spi.standards.StandardsCatalogPack.CsvParseResult;
import org.hydrogen.spi.standards.StandardsCatalogPack.CsvRow;
import org.hydrogen.spi.standards.StandardsCatalogPack.ReportingStandardSpec;
import org.hydrogen.spi.standards.StandardsCatalogPack.StandardDomainSpec;
import org.junit.jupiter.api.Test;

class MichiganK5StandardsPackTest {

    private final MichiganK5StandardsPack pack = new MichiganK5StandardsPack();

    @Test
    void everyK5GradeCoversCoreDomainsAndSharedCatalogCoversSpecialsAndHabits() {
        assertThat(pack.packCode()).isEqualTo("mi-mde-k5-2026");
        assertThat(pack.supportedGrades()).containsExactly("K", "1", "2", "3", "4", "5", "ALL_K5");

        for (String grade : List.of("K", "1", "2", "3", "4", "5")) {
            List<StandardDomainSpec> domains = pack.domainsForGrade(grade);
            assertThat(domains.stream().map(StandardDomainSpec::code))
                    .as("core domains for grade %s", grade)
                    .containsExactly("ELA", "MATH", "SCI", "SS");
            assertThat(domains).allSatisfy(d -> {
                assertThat(d.domainKind()).isEqualTo("core");
                assertThat(d.standards()).isNotEmpty();
                for (ReportingStandardSpec s : d.standards()) {
                    assertThat(s.stateRefCode()).isNotBlank();
                    assertThat(s.labelEn()).isNotBlank();
                    assertThat(s.labelTranslations()).containsKey("es");
                }
            });
        }

        List<StandardDomainSpec> shared = pack.domainsForGrade("ALL_K5");
        assertThat(shared.stream().map(StandardDomainSpec::code)).containsExactly("ART", "MUSIC", "PE", "HABITS");
        assertThat(shared.stream().filter(d -> d.domainKind().equals("specials"))).hasSize(3);
        assertThat(shared.stream().filter(d -> d.domainKind().equals("learner_habits"))).hasSize(1);
        assertThat(pack.domainsForGrade("9")).isEmpty();
    }

    @Test
    void domainTitlesCarryEnEsArAndBn() {
        List<StandardDomainSpec> all = pack.supportedGrades().stream()
                .flatMap(g -> pack.domainsForGrade(g).stream())
                .toList();
        assertThat(all).isNotEmpty().allSatisfy(d -> {
            assertThat(d.nameEn()).isNotBlank();
            assertThat(d.nameTranslations().keySet()).containsExactlyInAnyOrder("es", "ar", "bn");
            assertThat(d.nameTranslations().values()).allSatisfy(v -> assertThat(v).isNotBlank());
        });
        // Arabic and Bengali are real non-Latin text, not English fallbacks.
        StandardDomainSpec math = pack.domainsForGrade("2").stream().filter(d -> d.code().equals("MATH")).findFirst().orElseThrow();
        assertThat(math.nameTranslations().get("ar")).isEqualTo("\u0627\u0644\u0631\u064a\u0627\u0636\u064a\u0627\u062a");
        assertThat(math.nameTranslations().get("bn")).isEqualTo("\u0997\u09a3\u09bf\u09a4");
    }

    @Test
    void defaultScalesAreFourPointMasteryAndThreePointHabits() {
        var scales = pack.defaultScales();
        assertThat(scales).hasSize(2);
        assertThat(scales.get(0).levels().stream().map(StandardsCatalogPack.ScaleLevelSpec::code))
                .containsExactly("4", "3", "2", "1", "NA");
        assertThat(scales.get(0).levels().get(4).assessed()).isFalse();
        assertThat(scales.get(1).levels().stream().map(StandardsCatalogPack.ScaleLevelSpec::code))
                .containsExactly("C", "S", "R", "NA");
        assertThat(scales.get(0).levels().get(0).descriptionTranslations()).containsKeys("es", "ar", "bn");
    }

    @Test
    void csvRoundTripIsLossless() {
        String csv = pack.exportCsv();
        assertThat(csv).startsWith(StandardsCatalogPack.CSV_HEADER + "\n");

        CsvParseResult parsed = pack.importCsv(csv);
        assertThat(parsed.errors()).isEmpty();
        assertThat(parsed.ok()).isTrue();
        assertThat(parsed.rows()).isEqualTo(pack.toCsvRows());

        int expected = pack.supportedGrades().stream()
                .mapToInt(g -> pack.domainsForGrade(g).stream().mapToInt(d -> d.standards().size()).sum())
                .sum();
        assertThat(parsed.rows()).hasSize(expected);
        Set<String> grades = parsed.rows().stream().map(CsvRow::gradeLevel).collect(Collectors.toSet());
        assertThat(grades).containsExactlyInAnyOrder("K", "1", "2", "3", "4", "5", "ALL_K5");
    }

    @Test
    void csvQuotingSurvivesCommasQuotesAndNonLatinText() {
        CsvRow tricky = new CsvRow("2", "ART", "Art, \"visual\"", "ART.X", "Draws, paints and \"creates\"",
                "Dibuja", "\u0627\u0644\u0631\u0633\u0645", "\u0986\u0981\u0995\u09be", 7);
        String text = StandardsCatalogPack.writeCsv(List.of(tricky));
        CsvParseResult parsed = StandardsCatalogPack.parseCsv(text);
        assertThat(parsed.errors()).isEmpty();
        assertThat(parsed.rows()).containsExactly(tricky);
    }

    @Test
    void csvImportFailsClosedWithLineNumbers() {
        String bad = StandardsCatalogPack.CSV_HEADER + "\n"
                + "9,ELA,English,ELA.RL,Reading,,,,1\n"
                + "2,ELA,English,ELA.RL,Reading,,,,not-a-number\n"
                + "2,ELA,English,,Missing code,,,,1\n"
                + "2,ELA,English,ELA.OK,Fine,,,,1\n"
                + "2,ELA,English,ELA.OK,Duplicate,,,,2\n"
                + "2,ELA,English,short\n";
        CsvParseResult parsed = StandardsCatalogPack.parseCsv(bad);
        assertThat(parsed.ok()).isFalse();
        assertThat(parsed.errors()).hasSize(5);
        assertThat(parsed.errors().get(0)).startsWith("Line 2:").contains("grade_level");
        assertThat(parsed.errors().get(1)).startsWith("Line 3:").contains("sort_order");
        assertThat(parsed.errors().get(2)).startsWith("Line 4:");
        assertThat(parsed.errors().get(3)).startsWith("Line 6:").contains("duplicate");
        assertThat(parsed.errors().get(4)).startsWith("Line 7:").contains("columns");

        assertThat(StandardsCatalogPack.parseCsv("wrong,header\n").ok()).isFalse();
        assertThat(StandardsCatalogPack.parseCsv("").ok()).isFalse();
    }
}
