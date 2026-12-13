package org.hydrogen.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.grading.GradeBand;
import org.junit.jupiter.api.Test;

/** Pins the public contract of the SPI: every surface is implementable by a plain class with no host dependencies. */
class SpiSurfaceTest {

    @Test
    void packKeyNormalisesAndDistinguishesSchoolYears() {
        assertThat(new PackKey(" mi ", 2026)).isEqualTo(new PackKey("MI", 2026)).hasToString("MI-2026");
        assertThat(new PackKey("MI", 2025)).isNotEqualTo(new PackKey("MI", 2026));
        assertThatThrownBy(() -> new PackKey(" ", 2026)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PackKey("MI", 26)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void everyProviderSurfaceIsImplementableAndVersioned() {
        GpaWeightingPolicy policy = (band, tier) -> band.gpaPoints().add(BigDecimal.ONE);
        GradeBand a = new GradeBand("A", new BigDecimal("93"), new BigDecimal("4.000"), new BigDecimal("4.500"),
                new BigDecimal("5.000"), true);
        assertThat(policy.weightedPoints(a, "x")).isEqualByComparingTo("5.000");
        assertThat(policy.spiVersion()).isEqualTo(SpiVersion.CURRENT);

        TodoRuleProvider todo = () -> List.of(new TodoRuleProvider.TodoRule("x.rule", "T", null,
                TodoRuleProvider.Severity.WARNING, "reporting.v", "1 = 1"));
        assertThat(todo.rules().getFirst().description()).isEmpty();

        DocumentTemplatePack pack = new DocumentTemplatePack() {
            public String packId() { return "t"; }
            public List<DocumentTemplate> templates() {
                return List.of(new DocumentTemplate(DocumentKind.REPORT_CARD, "x.Y", "x.css"));
            }
        };
        assertThat(pack.templates()).hasSize(1);

        RosterImportProvider roster = new RosterImportProvider() {
            public String providerId() { return "r"; }
            public RosterSnapshot fetch(Map<String, String> settings) { return new RosterSnapshot(List.of()); }
        };
        assertThat(roster.fetch(Map.of()).records()).isEmpty();

        LmsGradePassbackProvider lms = new LmsGradePassbackProvider() {
            public String providerId() { return "l"; }
            public PassbackReceipt push(List<GradePassbackItem> items) { return new PassbackReceipt(items.size(), List.of()); }
        };
        assertThat(lms.push(List.of()).accepted()).isZero();

        FeedExportProvider feed = new FeedExportProvider() {
            public String feedId() { return "f"; }
            public ExportedFeed export(Map<String, String> parameters) { return new ExportedFeed("a.csv", "text/csv", new byte[] {1}); }
        };
        byte[] first = feed.export(Map.of()).content();
        first[0] = 9;
        assertThat(feed.export(Map.of()).content()[0]).as("content is defensively copied").isEqualTo((byte) 1);

        OutreachProvider outreach = new OutreachProvider() {
            public String providerId() { return "o"; }
            public Set<Channel> channels() { return Set.of(Channel.SMS); }
            public OutreachReceipt send(OutreachMessage m) { return new OutreachReceipt("id", DeliveryStatus.QUEUED); }
        };
        assertThat(outreach.send(new OutreachProvider.OutreachMessage(OutreachProvider.Channel.SMS, "g1", "hi", false))
                .status()).isEqualTo(OutreachProvider.DeliveryStatus.QUEUED);
    }

    @Test
    void studentDataMayOnlyGoToAProviderWithVerifiedZeroDataRetention() {
        assertThat(ai(AiProvider.ZdrStatus.VERIFIED).mayReceiveStudentData()).isTrue();
        assertThat(ai(AiProvider.ZdrStatus.NOT_VERIFIED).mayReceiveStudentData()).isFalse();
        assertThat(ai(AiProvider.ZdrStatus.UNKNOWN).mayReceiveStudentData()).isFalse();
    }

    @Test
    void countDayInputCopiesDefensivelyAndKeepsTheNullVersusEmptyCaseloadDistinction() {
        CountDayInput everyone = new CountDayInput(LocalDate.of(2026, 10, 7), null, null, null, null, null, null,
                null, null, null, null, null, null);
        assertThat(everyone.studentIds()).isNull();
        assertThat(everyone.asOf()).isEqualTo(LocalDate.of(2026, 10, 7));
        assertThat(everyone.schools()).isEmpty();

        CountDayInput nobody = new CountDayInput(LocalDate.of(2026, 10, 7), null, null, null, null, null, null,
                null, null, null, null, null, List.of());
        assertThat(nobody.studentIds()).isEmpty();
    }

    private static AiProvider ai(AiProvider.ZdrStatus status) {
        return new AiProvider() {
            public String providerId() { return "ai"; }
            public ZdrStatus zdrStatus() { return status; }
            public AiResponse complete(AiRequest request) { return new AiResponse("ok", 1, 1); }
        };
    }
}
