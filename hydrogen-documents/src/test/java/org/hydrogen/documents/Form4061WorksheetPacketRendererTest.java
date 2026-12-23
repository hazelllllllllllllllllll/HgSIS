package org.hydrogen.documents;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.text.PDFTextStripper;
import org.hydrogen.documents.Form4061WorksheetPacketDocument.BuildingSummaryRow;
import org.hydrogen.documents.Form4061WorksheetPacketDocument.Ds4061Summary;
import org.hydrogen.documents.Form4061WorksheetPacketDocument.WorksheetARow;
import org.hydrogen.documents.Form4061WorksheetPacketDocument.WorksheetBRow;
import org.junit.jupiter.api.Test;

/**
 * Pure-JVM verification for {@link Form4061WorksheetPacketRenderer} covering Michigan Form DS-4061,
 * Worksheet A, and Worksheet B B&amp;W audit PDF rendering, RFC-4180 formula-safe CSV generation,
 * sanitized PDF metadata, and zero external URI resolution.
 */
class Form4061WorksheetPacketRendererTest {

    @Test
    void rendersAuditReadyBwPdfWithReconciledDs4061WorksheetAAndWorksheetB() throws IOException {
        List<String> blockedUris = new ArrayList<>();
        Form4061WorksheetPacketRenderer renderer = new Form4061WorksheetPacketRenderer(blockedUris::add);

        Form4061WorksheetPacketDocument doc = sampleDocument("Grand Traverse Area Schools", "certified");

        String xhtml = renderer.renderXhtml(doc);
        assertThat(xhtml)
                .doesNotContain("https://")
                .doesNotContain("file://");
        assertThat(xhtml.replace("xmlns=\"http://www.w3.org/1999/xhtml\"", ""))
                .doesNotContain("http://");

        byte[] pdfBytes = renderer.renderPdf(doc);
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(blockedUris).isEmpty();

        try (PDDocument pdf = Loader.loadPDF(pdfBytes)) {
            assertThat(pdf.getNumberOfPages()).isGreaterThanOrEqualTo(3);
            String text = new PDFTextStripper().getText(pdf).replaceAll("\\s+", " ");
            assertThat(text)
                    .contains("Grand Traverse Area Schools")
                    .contains("28010")
                    .contains("Form DS-4061")
                    .contains("Worksheet A")
                    .contains("Worksheet B")
                    .contains("Traverse Bay High School")
                    .contains("04112")
                    .contains("3.5000")
                    .contains("1.0000")
                    .contains("0.5000")
                    .contains("0.7500")
                    .contains("5.7500")
                    .contains("0.0000")
                    .contains("Jordan Accountant")
                    .contains("abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789");

            PDDocumentInformation info = pdf.getDocumentInformation();
            assertThat(info.getCreator()).isEqualTo("Hydrogen SIS");
            assertThat(info.getProducer()).isEqualTo("Hydrogen SIS");
            assertThat(info.getAuthor()).isNullOrEmpty();
        }
    }

    @Test
    void rendersRfc4180FormulaSafeCsvForAllThreeSections() {
        Form4061WorksheetPacketRenderer renderer = new Form4061WorksheetPacketRenderer();
        Form4061WorksheetPacketDocument doc = sampleDocument("=HYPERLINK(\"http://evil.test\",\"Bad\") District", "draft");

        String csv = renderer.renderCsv(doc);
        assertThat(csv).startsWith(Form4061WorksheetPacketRenderer.CSV_HEADER + "\r\n");
        assertThat(csv).contains("\r\n");
        // Leading '=' formula payload must be neutralized with leading single quote and RFC-4180 quoted.
        assertThat(csv).contains("\"'=HYPERLINK(\"\"http://evil.test\"\",\"\"Bad\"\") District\"");
        assertThat(csv)
                .contains("DS-4061,28010,")
                .contains("DS-4061,04112,Traverse Bay High School,ALL,BUILDING_TOTAL,")
                .contains("WORKSHEET_A,04112,Traverse Bay High School,10,14,Resident,3,3.5000,0.0000,0.0000,0.7500,4.2500")
                .contains("WORKSHEET_B,04112,Traverse Bay High School,10,10/194,Special Education Sec 52 / Sec 53a,2,0.0000,1.0000,0.5000,0.0000,1.5000");

        byte[] bytes = renderer.renderCsvBytes(doc);
        assertThat(new String(bytes, StandardCharsets.UTF_8)).isEqualTo(csv);
    }

    @Test
    void handlesEmptyWorksheetsGracefully() throws IOException {
        Form4061WorksheetPacketRenderer renderer = new Form4061WorksheetPacketRenderer();
        Form4061WorksheetPacketDocument emptyDoc = new Form4061WorksheetPacketDocument(
                new DistrictHeader("Pine River Area Schools", "67055", "", ""),
                "2026-27",
                "Spring February Count",
                LocalDate.of(2027, 2, 10),
                LocalDate.of(2027, 2, 11),
                "draft",
                null,
                null,
                null,
                new Ds4061Summary(0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, List.of()),
                List.of(),
                List.of());

        byte[] pdfBytes = renderer.renderPdf(emptyDoc);
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        try (PDDocument pdf = Loader.loadPDF(pdfBytes)) {
            String text = new PDFTextStripper().getText(pdf).replaceAll("\\s+", " ");
            assertThat(text)
                    .contains("Pine River Area Schools")
                    .contains("No General Education or Shared-Time FTE rows recorded")
                    .contains("No Special Education Section 52 or Section 53a FTE rows recorded");
        }
    }

    private static Form4061WorksheetPacketDocument sampleDocument(String districtName, String status) {
        Ds4061Summary summary = new Ds4061Summary(
                5,
                new BigDecimal("3.5000"),
                new BigDecimal("1.0000"),
                new BigDecimal("0.5000"),
                new BigDecimal("0.7500"),
                new BigDecimal("5.7500"),
                List.of(new BuildingSummaryRow(
                        "04112",
                        "Traverse Bay High School",
                        5,
                        new BigDecimal("3.5000"),
                        new BigDecimal("1.0000"),
                        new BigDecimal("0.5000"),
                        new BigDecimal("0.7500"),
                        new BigDecimal("5.7500"))));

        List<WorksheetARow> wsA = List.of(new WorksheetARow(
                "04112",
                "Traverse Bay High School",
                "10",
                "14",
                "Resident",
                3,
                new BigDecimal("3.5000"),
                new BigDecimal("0.7500"),
                new BigDecimal("4.2500")));

        List<WorksheetBRow> wsB = List.of(new WorksheetBRow(
                "04112",
                "Traverse Bay High School",
                "10",
                "10",
                "194",
                1,
                new BigDecimal("1.0000"),
                1,
                new BigDecimal("0.5000"),
                new BigDecimal("1.5000")));

        return new Form4061WorksheetPacketDocument(
                new DistrictHeader(districtName, "28010", "", ""),
                "2026-27",
                "Fall October Count",
                LocalDate.of(2026, 10, 7),
                LocalDate.of(2026, 10, 8),
                status,
                "certified".equals(status) ? "Jordan Accountant" : null,
                "certified".equals(status) ? Instant.parse("2026-10-08T14:30:00Z") : null,
                "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
                summary,
                wsA,
                wsB);
    }
}
