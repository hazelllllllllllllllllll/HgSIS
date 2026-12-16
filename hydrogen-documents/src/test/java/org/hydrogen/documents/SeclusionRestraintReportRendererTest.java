package org.hydrogen.documents;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

/**
 * Pure-JVM verification for {@link SeclusionRestraintReportRenderer} generating formal Michigan
 * {@code MCL 380.1307d} Parent Written Report PDFs with zero external egress and sanitized metadata.
 */
class SeclusionRestraintReportRendererTest {

    private final SeclusionRestraintReportRenderer renderer = new SeclusionRestraintReportRenderer();

    @Test
    void rendersStatutoryParentWrittenReportPdfWithEscalationAndEipDetails() throws IOException {
        SeclusionRestraintReportDocument doc = new SeclusionRestraintReportDocument(
                new DistrictHeader("Riverbend Public Schools", "82099", "Riverbend Middle School", "01234"),
                new StudentHeader("Jordan", "Ellis", LocalDate.of(2013, 5, 10), "RB-4011", "7788990011", "07", 2031, null),
                42L,
                "INC-2026-AB12CD34",
                "emergency_restraint",
                Instant.parse("2026-10-12T15:10:00Z"),
                Instant.parse("2026-10-12T15:16:00Z"),
                6,
                true,
                "Sam Principal",
                "Student attempted to strike peers with metal chair; brief upright escort used to prevent imminent physical harm.",
                true,
                "prone",
                Instant.parse("2026-10-12T16:00:00Z"),
                LocalDate.of(2026, 10, 13),
                Instant.parse("2026-10-13T13:00:00Z"),
                LocalDate.of(2026, 10, 14),
                "Team reviewed triggers and updated de-escalation cues with family.",
                true,
                LocalDate.of(2026, 10, 13));

        String xhtml = renderer.renderXhtml(doc);
        assertThat(xhtml)
                .doesNotContain("https://")
                .doesNotContain("file://");
        assertThat(xhtml.replace("xmlns=\"http://www.w3.org/1999/xhtml\"", ""))
                .doesNotContain("http://");

        byte[] pdfBytes = renderer.renderPdf(doc);
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        try (PDDocument pdf = Loader.loadPDF(pdfBytes)) {
            String text = new PDFTextStripper().getText(pdf).replaceAll("\\s+", " ");
            assertThat(text)
                    .contains("Riverbend Public Schools")
                    .contains("Riverbend Middle School")
                    .contains("Jordan Ellis")
                    .contains("SR-42")
                    .contains("Emergency Physical Restraint")
                    .contains("6 minute(s)")
                    .contains("URGENT COMPLIANCE ESCALATION")
                    .contains("Prone Restraint")
                    .contains("Sam Principal")
                    .contains("10/13/2026")
                    .contains("MCL 380.1307c")
                    .contains("FERPA 34 CFR 99.33");

            PDDocumentInformation info = pdf.getDocumentInformation();
            assertThat(info.getCreator()).isEqualTo("Hydrogen SIS");
            assertThat(info.getProducer()).isEqualTo("Hydrogen SIS");
            assertThat(info.getAuthor()).isNullOrEmpty();
        }
    }
}
