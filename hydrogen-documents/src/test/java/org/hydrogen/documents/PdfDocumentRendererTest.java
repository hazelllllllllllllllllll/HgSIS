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
import org.hydrogen.spi.DocumentTemplatePack;
import org.junit.jupiter.api.Test;

/**
 * End-to-end rendering and PDFBox verification suite for {@link PdfDocumentRenderer}.
 */
class PdfDocumentRendererTest {

    private final PdfDocumentRenderer renderer = new PdfDocumentRenderer();

    @Test
    void rendersOfficialAndUnofficialTranscriptsWithExactDecimalsAmendmentsAndWatermarkDifferentiation() throws IOException {
        TranscriptDocument official = sampleTranscript(true);
        TranscriptDocument unofficial = sampleTranscript(false);

        byte[] officialPdf = renderer.renderPdf(official);
        byte[] unofficialPdf = renderer.renderPdf(unofficial);

        assertValidPdfHeader(officialPdf);
        assertValidPdfHeader(unofficialPdf);

        String officialText = extractText(officialPdf);
        String unofficialText = extractText(unofficialPdf);

        // Shared academic facts & exact BigDecimal formatting
        for (String text : List.of(officialText, unofficialText)) {
            assertThat(text)
                    .contains("Ann Arbor Public Schools")
                    .contains("81010")
                    .contains("Pioneer High School")
                    .contains("Elena Sofia Morales")
                    .contains("9012345678")
                    .contains("2028")
                    .contains("MTH-301")
                    .contains("AP Calculus AB")
                    .contains("3.875")
                    .contains("4.125")
                    .contains("18.50")
                    .contains("Mathematics")
                    .contains("4.00")
                    .contains("Amendment #1")
                    .contains("B+")
                    .contains("A-")
                    .contains("Grade recalculation approved after AP exam rubric review")
                    .contains("Dr. M. Vance, Principal");
        }

        // Official vs Unofficial distinctions (including mandatory 34 CFR 99.33 non-redisclosure legend)
        assertThat(officialText)
                .contains("OFFICIAL ACADEMIC TRANSCRIPT")
                .contains("OFFICIAL SCHOOL SEAL")
                .contains("VER-2026-AA-9941")
                .contains("FERPA Notice (34 CFR 99.33)")
                .contains("will not disclose them to any other party without prior written consent")
                .doesNotContain("UNOFFICIAL");

        assertThat(unofficialText)
                .contains("UNOFFICIAL TRANSCRIPT")
                .contains("UNOFFICIAL COPY")
                .doesNotContain("OFFICIAL SCHOOL SEAL");
    }

    @Test
    void rendersMichiganCa60WithFerpaRedisclosureNoticeAndStatementsOfDisagreement() throws IOException {
        MichiganCa60PacketRenderer ca60Renderer = new MichiganCa60PacketRenderer();
        DistrictHeader dist = new DistrictHeader("Ann Arbor Public Schools", "81010", "Pioneer High School", "03069");
        StudentHeader stu = new StudentHeader(
                "Elena Sofia", "Morales", LocalDate.of(2010, 3, 22), "AA-202844", "9012345678", "11", 2028, LocalDate.of(2024, 8, 27));

        // 17-argument backwards-compatible constructor still stamps 34 CFR 99.33 notice with zero disagreement section.
        MichiganCa60PacketDocument baseDoc = new MichiganCa60PacketDocument(
                dist, stu, "", "F", "active", "100 Main St, Ann Arbor, MI 48103",
                LocalDate.of(2026, 12, 13), List.of(), List.of(), List.of(), List.of(),
                new BigDecimal("3.875"), new BigDecimal("4.125"), new BigDecimal("18.50"), new BigDecimal("18.50"),
                null, null);
        String baseText = extractText(ca60Renderer.renderPdf(baseDoc));
        assertThat(baseText)
                .contains("FERPA Notice (34 CFR 99.33)")
                .contains("will not disclose them to any other party without prior written consent")
                .doesNotContain("FERPA Statements of Disagreement");

        // 18-argument constructor includes active Statements of Disagreement (34 CFR 99.21).
        MichiganCa60PacketDocument withStatements = new MichiganCa60PacketDocument(
                dist, stu, "", "F", "active", "100 Main St, Ann Arbor, MI 48103",
                LocalDate.of(2026, 12, 13), List.of(), List.of(), List.of(), List.of(),
                new BigDecimal("3.875"), new BigDecimal("4.125"), new BigDecimal("18.50"), new BigDecimal("18.50"),
                null, null,
                List.of("[attendance - 2026-10-25 by Elena Morales] Parent contests 2026-09-18 absence mark."));
        byte[] ca60Pdf = ca60Renderer.renderPdf(withStatements);
        assertValidPdfHeader(ca60Pdf);
        String withStatementsText = extractText(ca60Pdf);
        assertThat(withStatementsText)
                .contains("FERPA Notice (34 CFR 99.33)")
                .containsIgnoringCase("FERPA Statements of Disagreement (34 CFR 99.21)")
                .contains("Parent contests 2026-09-18 absence mark.");
    }

    @Test
    void rendersReportCardWithMarksCommentsAttendanceAndHonorRoll() throws IOException {
        ReportCardDocument reportCard = new ReportCardDocument(
                new DistrictHeader("Traverse City Area Public Schools", "28010", "Central High School", "00581"),
                new StudentHeader("Marcus", " Holloway", LocalDate.of(2010, 5, 19), "TC-4421", "4455667788", "10", 2028, LocalDate.of(2024, 9, 3)),
                "2026-2027",
                "Semester 1",
                LocalDate.of(2027, 1, 22),
                List.of(
                        new ReportCardDocument.CourseGradeRow(
                                "1", "ENG-201", "World Literature", "Ms. Patel",
                                "A", new BigDecimal("95.40"), new BigDecimal("0.50"), 1, 0,
                                "Insightful seminar contributions and strong textual evidence."
                        ),
                        new ReportCardDocument.CourseGradeRow(
                                "2", "CHM-210", "Honors Chemistry", "Mr. Lindqvist",
                                "A-", new BigDecimal("91.80"), new BigDecimal("0.50"), 2, 1,
                                "Thorough lab reports; review stoichiometry significant figures."
                        )
                ),
                new ReportCardDocument.AttendanceSummary(
                        new BigDecimal("90.0"),
                        new BigDecimal("87.5"),
                        new BigDecimal("2.5"),
                        1,
                        3,
                        1
                ),
                new ReportCardDocument.GpaHonorSummary(
                        new BigDecimal("3.850"),
                        new BigDecimal("4.100"),
                        new BigDecimal("3.820"),
                        new BigDecimal("4.010"),
                        "Principal's High Honor Roll"
                ),
                "Parent-teacher conferences take place February 11."
        );

        String xhtml = renderer.renderXhtml(reportCard);
        assertThat(xhtml).contains("World Literature").contains("Principal&#39;s High Honor Roll");

        byte[] pdfBytes = renderer.renderPdf(reportCard);
        assertValidPdfHeader(pdfBytes);

        String text = extractText(pdfBytes);
        assertThat(text)
                .contains("Traverse City Area Public Schools")
                .contains("Central High School")
                .contains("Marcus Holloway")
                .contains("2026-2027")
                .contains("Semester 1")
                .contains("World Literature")
                .contains("Ms. Patel")
                .contains("95.40")
                .contains("Insightful seminar contributions")
                .contains("Honors Chemistry")
                .contains("87.5")
                .contains("3.850")
                .contains("4.100")
                .contains("Principal's High Honor Roll");
    }

    @Test
    void rendersIepAnd504PlansWithEligibilityGoalsAccommodationsServicesAndSignatures() throws IOException {
        IepPlanDocument iep = new IepPlanDocument(
                new DistrictHeader("Kalamazoo Public Schools", "39010", "Loy Norrix High School", "02249"),
                new StudentHeader("Liam", "Chen", LocalDate.of(2011, 2, 14), "KPS-8832", "5566778899", "09", 2029, LocalDate.of(2025, 8, 26)),
                IepPlanDocument.PlanKind.IEP,
                "Active",
                "Sarah Jenkins, M.Ed.",
                LocalDate.of(2026, 10, 15),
                LocalDate.of(2027, 10, 14),
                LocalDate.of(2029, 10, 14),
                new IepPlanDocument.EligibilitySummary(
                        "Specific Learning Disability (SLD)",
                        List.of("Speech and Language Impairment (SLI)"),
                        "General Education with Resource Support",
                        85,
                        false,
                        true,
                        LocalDate.of(2026, 9, 20),
                        LocalDate.of(2026, 10, 1)
                ),
                "Student demonstrates strong verbal reasoning and grade-level mathematics problem solving; decoding multi-syllabic unfamiliar academic vocabulary remains at 6th-grade instructional level.",
                List.of(
                        new IepPlanDocument.AnnualGoal(
                                1,
                                "Reading Comprehension",
                                "72% accuracy on grade-level informational passages",
                                "By October 2027, when given grade-level informational text, Liam will cite textual evidence to support inferences with 90% accuracy across 4 consecutive probes.",
                                "90% accuracy across 4 consecutive biweekly probes",
                                "Curriculum-based measurement & rubric",
                                "Every 6 weeks with report card distribution",
                                "MI-ELA-RI.9-10.1",
                                "Special Education Teacher"
                        )
                ),
                List.of(
                        new IepPlanDocument.AccommodationItem(
                                "Assessment & Classroom",
                                "Extended time (1.5x) on quizzes, tests, and state assessments",
                                "Small-group distraction-reduced testing room upon request"
                        ),
                        new IepPlanDocument.AccommodationItem(
                                "Instructional",
                                "Text-to-speech access for passages exceeding 500 words",
                                "Applies across Science and Social Studies"
                        )
                ),
                List.of(
                        new IepPlanDocument.RelatedService(
                                "Speech-Language Consultation",
                                "Related Service",
                                30,
                                "2 times per week",
                                LocalDate.of(2026, 10, 16),
                                LocalDate.of(2027, 6, 11),
                                "Speech Therapy Room 114",
                                "Speech-Language Pathologist"
                        )
                ),
                List.of(
                        new IepPlanDocument.TeamSignature("Sarah Jenkins, M.Ed.", "Case Manager / Special Ed Teacher", LocalDate.of(2026, 10, 15), true),
                        new IepPlanDocument.TeamSignature("Mei Chen", "Parent / Legal Guardian", LocalDate.of(2026, 10, 15), true)
                )
        );

        byte[] iepPdf = renderer.renderPdf(iep);
        assertValidPdfHeader(iepPdf);

        String iepText = extractText(iepPdf);
        assertThat(iepText)
                .contains("Individualized Education Program (IEP)")
                .contains("Liam Chen")
                .contains("Sarah Jenkins, M.Ed.")
                .contains("Specific Learning Disability (SLD)")
                .contains("85%")
                .contains("Reading Comprehension")
                .contains("90% accuracy across 4 consecutive")
                .contains("Extended time (1.5x)")
                .contains("Speech-Language Consultation")
                .contains("30 min")
                .contains("2 times per week")
                .contains("Mei Chen")
                .contains("Confidential education record");

        // Also verify Section 504 variant renders cleanly
        IepPlanDocument plan504 = new IepPlanDocument(
                iep.district(),
                iep.student(),
                IepPlanDocument.PlanKind.SECTION_504,
                "Active",
                "D. Alvarez, School Counselor",
                LocalDate.of(2026, 11, 1),
                LocalDate.of(2027, 11, 1),
                null,
                null,
                "Student manages Type 1 diabetes requiring continuous glucose monitor access.",
                List.of(),
                List.of(new IepPlanDocument.AccommodationItem("Health & Testing", "Stop-the-clock breaks for blood glucose checks", "All settings")),
                List.of(),
                List.of(new IepPlanDocument.TeamSignature("D. Alvarez", "504 Coordinator", LocalDate.of(2026, 11, 1), true))
        );

        String text504 = extractText(renderer.renderPdf(plan504));
        assertThat(text504)
                .contains("Section 504 Accommodation Plan")
                .contains("Stop-the-clock breaks for blood glucose checks");
    }

    @Test
    void rendersMultiPageTranscriptAndMultiPageTabularReportWithRunningPageNumbers() throws IOException {
        // 1. Multi-page transcript (12 terms x 6 courses = 72 courses)
        List<TranscriptDocument.TermBlock> manyTerms = new ArrayList<>();
        for (int t = 1; t <= 12; t++) {
            List<TranscriptDocument.CourseRow> courses = new ArrayList<>();
            for (int c = 1; c <= 6; c++) {
                courses.add(new TranscriptDocument.CourseRow(
                        "CRS-" + t + "0" + c,
                        "0205" + c,
                        "Advanced Interdisciplinary Seminar Block " + t + "." + c,
                        "Honors",
                        "A",
                        new BigDecimal("4.500"),
                        new BigDecimal("0.50"),
                        new BigDecimal("0.50"),
                        List.of()
                ));
            }
            manyTerms.add(new TranscriptDocument.TermBlock(
                    (2022 + (t - 1) / 3) + "-" + (2023 + (t - 1) / 3),
                    "Trimester " + ((t - 1) % 3 + 1),
                    "Pioneer High School",
                    new BigDecimal("4.000"),
                    courses
            ));
        }

        TranscriptDocument longTranscript = new TranscriptDocument(
                new DistrictHeader("Ann Arbor Public Schools", "81010", "Pioneer High School", "03069"),
                new StudentHeader("Nadia", "Kowalski", LocalDate.of(2009, 1, 20), "AA-9001", "1122334455", "12", 2027, LocalDate.of(2023, 9, 1)),
                false,
                LocalDate.of(2026, 12, 13),
                manyTerms,
                new TranscriptDocument.GpaSummary(
                        new BigDecimal("4.000"),
                        new BigDecimal("4.500"),
                        new BigDecimal("36.00"),
                        new BigDecimal("36.00"),
                        72
                ),
                null,
                List.of(),
                null
        );

        byte[] longTranscriptPdf = renderer.renderPdf(longTranscript);
        try (PDDocument doc = Loader.loadPDF(longTranscriptPdf)) {
            assertThat(doc.getNumberOfPages()).as("72-course transcript must span multiple pages").isGreaterThan(1);
            String fullText = new PDFTextStripper().getText(doc);
            assertThat(fullText)
                    .contains("Page 1 of " + doc.getNumberOfPages())
                    .contains("Page 2 of " + doc.getNumberOfPages())
                    .contains("CRS-1206");
        }

        // 2. Multi-page M4 TabularReportDocument (85 rows)
        List<List<String>> rows = new ArrayList<>();
        for (int r = 1; r <= 85; r++) {
            rows.add(List.of(
                    "STU-%04d".formatted(r),
                    "Student Row #" + r,
                    String.valueOf(9 + (r % 4)),
                    "96.%d%%".formatted(r % 10),
                    r % 5 == 0 ? "At-Risk Review" : "On Track"
            ));
        }

        TabularReportDocument tabular = new TabularReportDocument(
                "Chronic Absenteeism Early Warning Export",
                "Scope: District-Wide Active Secondary Enrollments (2026-2027)",
                Instant.parse("2026-12-13T10:30:00Z"),
                new DistrictHeader("Grand Rapids Public Schools", "41010", "District Analytics Office", "00000"),
                List.of("SIS ID", "Student Name", "Grade", "Attendance Rate", "Tier Status"),
                rows
        );

        byte[] tabularPdf = renderer.renderPdf(tabular);
        assertValidPdfHeader(tabularPdf);
        try (PDDocument doc = Loader.loadPDF(tabularPdf)) {
            assertThat(doc.getNumberOfPages()).as("85-row report must span multiple pages").isGreaterThan(1);
            String text = new PDFTextStripper().getText(doc);
            assertThat(text)
                    .contains("Chronic Absenteeism Early Warning Export")
                    .contains("Scope: District-Wide Active Secondary Enrollments")
                    .contains("2026-12-13 10:30 UTC")
                    .contains("STU-0001")
                    .contains("STU-0085")
                    .contains("Page 1 of " + doc.getNumberOfPages())
                    .contains("Page " + doc.getNumberOfPages() + " of " + doc.getNumberOfPages());
        }
    }

    @Test
    void escapesXmlUnsafeCharactersStripsControlBytesPreservesUnicodeAccentsAndSanitizesPdfMetadata() throws IOException {
        String adversarialFirst = "José\u0000\u0007\u000B María";
        String adversarialLast = "Hernández-O'Brien <img src=x onerror=\"alert(1)\"> & \"Co.\"\u001F";

        TranscriptDocument docModel = new TranscriptDocument(
                new DistrictHeader("Distrito & Schools <North>", "81010", "Escuela 'Central' – High", "01010"),
                new StudentHeader(
                        adversarialFirst,
                        adversarialLast,
                        LocalDate.of(2009, 8, 3),
                        "ID<99>&1",
                        "7788990011",
                        "11",
                        2027,
                        LocalDate.of(2023, 9, 5)
                ),
                true,
                LocalDate.of(2026, 12, 13),
                List.of(new TranscriptDocument.TermBlock(
                        "2025–2026",
                        "Fall & Winter",
                        "Escuela 'Central'",
                        new BigDecimal("4.000"),
                        List.of(new TranscriptDocument.CourseRow(
                                "ESP-401",
                                "24054",
                                "Literatura Española: Siglo XIX & XX <Honors>",
                                "AP/IB",
                                "A",
                                new BigDecimal("5.000"),
                                new BigDecimal("1.00"),
                                new BigDecimal("1.00"),
                                List.of("Note <1> & 'verified'\u0000")
                        ))
                )),
                new TranscriptDocument.GpaSummary(
                        new BigDecimal("4.000"),
                        new BigDecimal("5.000"),
                        new BigDecimal("1.00"),
                        new BigDecimal("1.00"),
                        1
                ),
                null,
                List.of(),
                null
        );

        String xhtml = renderer.renderXhtml(docModel);
        assertThat(xhtml)
                .doesNotContain("\u0000")
                .doesNotContain("\u0007")
                .doesNotContain("\u000B")
                .doesNotContain("\u001F")
                .doesNotContain("<img src=x")
                .contains("&lt;img src=x onerror=&quot;alert(1)&quot;&gt;")
                .contains("José María")
                .contains("Hernández-O&#39;Brien");

        byte[] pdfBytes = renderer.renderPdf(docModel);
        assertValidPdfHeader(pdfBytes);

        try (PDDocument pdf = Loader.loadPDF(pdfBytes)) {
            String text = new PDFTextStripper().getText(pdf).replaceAll("\\s+", " ").strip();
            assertThat(text)
                    .contains("José María")
                    .contains("Hernández-O'Brien")
                    .contains("<img src=x onerror=\"alert(1)\"> & \"Co.\"")
                    .contains("Literatura Española: Siglo XIX & XX <Honors>");

            // Metadata hygiene checks
            PDDocumentInformation info = pdf.getDocumentInformation();
            assertThat(info).isNotNull();
            assertThat(info.getCreator()).isEqualTo("Hydrogen SIS");
            assertThat(info.getProducer()).isEqualTo("Hydrogen SIS");
            assertThat(info.getAuthor()).isNullOrEmpty();

            String osUser = System.getProperty("user.name", "");
            String userHome = System.getProperty("user.home", "");
            if (!osUser.isBlank()) {
                assertThat(info.getTitle()).doesNotContain(osUser);
                assertThat(info.getCreator()).doesNotContain(osUser);
                assertThat(info.getProducer()).doesNotContain(osUser);
            }
            if (!userHome.isBlank()) {
                String rawPdf = new String(pdfBytes, StandardCharsets.ISO_8859_1);
                assertThat(rawPdf).doesNotContain(userHome);
            }
        }
    }

    @Test
    void supportsCustomSignedDocumentTemplatePackStylesheetOverride() throws IOException {
        DocumentTemplatePack customPack = new DocumentTemplatePack() {
            @Override
            public String packId() {
                return "templates-thurston";
            }

            @Override
            public List<DocumentTemplate> templates() {
                return List.of(new DocumentTemplate(
                        DocumentKind.OFFICIAL_TRANSCRIPT,
                        "org.hydrogen.documents.template.OfficialTranscriptTemplate",
                        "/test-packs/thurston-transcript.css"
                ));
            }
        };

        PdfDocumentRenderer customRenderer = new PdfDocumentRenderer(customPack);
        byte[] pdfBytes = customRenderer.renderPdf(sampleTranscript(true));

        String text = extractText(pdfBytes);
        assertThat(text)
                .contains("Elena Sofia Morales")
                .contains("District Pack Page 1 / 1");
    }

    @Test
    void handlesEmptyStatesNullOptionalFieldsExtendedUnicodeAndAllXml10ControlCharacters() throws IOException {
        // Exhaustive check of all 0x00..0x1F control bytes in XmlEscaper
        StringBuilder controls = new StringBuilder();
        for (char c = 0; c < 0x20; c++) {
            controls.append(c);
        }
        String escapedControls = XmlEscaper.escape("A" + controls + "B");
        assertThat(escapedControls).isEqualTo("A\t\n\rB");
        assertThat(XmlEscaper.escape(null)).isEmpty();

        // Extended Unicode outside CP1252 (Polish, Vietnamese, Cyrillic, Nordic, curly apostrophe) + empty optional blocks
        TranscriptDocument minimalFreshman = new TranscriptDocument(
                new DistrictHeader("Detroit Public Schools Community District", "82015", "Cass Technical High School", "00533"),
                new StudentHeader("Łukasz\u200B Иван", "Żółć-Nguyễn Ångström O\u2019Brien", null, "", "", "09", null, null),
                true,
                LocalDate.of(2026, 9, 15),
                List.of(),
                new TranscriptDocument.GpaSummary(
                        new BigDecimal("3.4567"),
                        new BigDecimal("4"),
                        new BigDecimal("0.00"),
                        new BigDecimal("0.00"),
                        0
                ),
                null,
                List.of(),
                null
        );

        byte[] freshmanPdf = renderer.renderPdf(minimalFreshman);
        assertValidPdfHeader(freshmanPdf);
        String freshmanText = extractText(freshmanPdf);
        assertThat(freshmanText)
                .contains("Cass Technical High School")
                .contains("Łukasz")
                .contains("Иван")
                .contains("Żółć-Nguyễn")
                .contains("Ångström")
                .contains("O\u2019")
                .contains("Brien")
                .contains("3.457")
                .contains("4.000")
                .doesNotContain("#ukasz")
                .doesNotContain("Nguy#n")
                .contains("No high school credit entries recorded.")
                .contains("Registrar Signature:");

        // Fail closed rather than silently corrupting unrepresentable scripts/emoji to '#'
        TranscriptDocument unrepresentable = new TranscriptDocument(
                new DistrictHeader("Detroit Public Schools Community District", "82015", "Cass Technical High School", "00533"),
                new StudentHeader("Test 😀", "Student", null, "", "", "09", null, null),
                true,
                LocalDate.of(2026, 9, 15),
                List.of(),
                new TranscriptDocument.GpaSummary(null, null, BigDecimal.ZERO, BigDecimal.ZERO, 0),
                null,
                List.of(),
                null
        );
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> renderer.renderPdf(unrepresentable))
                .isInstanceOf(DocumentRenderException.class)
                .hasMessageContaining("Unrepresentable Unicode character");

        // Reject custom DocumentTemplatePack declaring an unsupported renderClass instead of silently ignoring it
        org.hydrogen.spi.DocumentTemplatePack unsupportedRenderClassPack = new org.hydrogen.spi.DocumentTemplatePack() {
            @Override
            public String packId() {
                return "custom-unsupported-renderer";
            }

            @Override
            public List<DocumentTemplate> templates() {
                return List.of(new DocumentTemplate(
                        DocumentKind.OFFICIAL_TRANSCRIPT,
                        "com.example.CustomTranscriptTemplate",
                        "/org/hydrogen/documents/css/official-transcript.css"));
            }
        };
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> new PdfDocumentRenderer(unsupportedRenderClassPack).renderPdf(minimalFreshman))
                .isInstanceOf(DocumentRenderException.class)
                .hasMessageContaining("Unsupported custom renderClass");

        // Blocked resource listener captures denied SSRF attempts
        java.util.List<String> blocked = new java.util.ArrayList<>();
        PdfDocumentRenderer auditedRenderer = new PdfDocumentRenderer(new HydrogenDocumentTemplatePack(), blocked::add);
        auditedRenderer.renderRawXhtmlForTesting(
                "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><img src=\"http://169.254.169.254/latest/meta-data/\"/>OK</body></html>",
                "Audit");
        assertThat(blocked).anyMatch(uri -> uri.contains("169.254.169.254"));

        // TabularReportDocument bounds maximum row count
        java.util.List<List<String>> tooManyRows = java.util.Collections.nCopies(
                TabularReportDocument.MAX_ROWS + 1, List.of("x"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new TabularReportDocument(
                        "Too Large", null, Instant.parse("2026-12-13T12:00:00Z"),
                        new DistrictHeader("Lansing", "33020", "", ""), List.of("A"), tooManyRows))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum");

        // TabularReportDocument with null cells and 0-row state
        TabularReportDocument withNullCells = new TabularReportDocument(
                "Null-Safe Export",
                null,
                Instant.parse("2026-12-13T12:00:00Z"),
                new DistrictHeader("Lansing School District", "33020", "", ""),
                List.of("Col A", "Col B", "Col C"),
                java.util.Arrays.asList(
                        java.util.Arrays.asList("val-1", null, "val-3"),
                        java.util.Arrays.asList("only-one-cell")
                )
        );
        byte[] nullSafePdf = renderer.renderPdf(withNullCells);
        assertValidPdfHeader(nullSafePdf);
        assertThat(extractText(nullSafePdf))
                .contains("Null-Safe Export")
                .contains("val-1")
                .contains("val-3")
                .contains("only-one-cell");
    }

    private static TranscriptDocument sampleTranscript(boolean official) {
        return new TranscriptDocument(
                new DistrictHeader("Ann Arbor Public Schools", "81010", "Pioneer High School", "03069", "601 W Stadium Blvd, Ann Arbor, MI 48103", "(734) 994-2120"),
                new StudentHeader("Elena Sofia", "Morales", LocalDate.of(2010, 3, 22), "AA-202844", "9012345678", "11", 2028, LocalDate.of(2024, 8, 27)),
                official,
                LocalDate.of(2026, 12, 13),
                List.of(
                        new TranscriptDocument.TermBlock(
                                "2025-2026",
                                "Semester 1",
                                "Pioneer High School",
                                new BigDecimal("3.875"),
                                List.of(
                                        new TranscriptDocument.CourseRow(
                                                "MTH-301", "02124", "AP Calculus AB", "AP/IB",
                                                "A-", new BigDecimal("4.700"), new BigDecimal("0.50"), new BigDecimal("0.50"),
                                                List.of("Amended [1]")
                                        ),
                                        new TranscriptDocument.CourseRow(
                                                "ENG-301", "01003", "English 11", "Standard",
                                                "A", new BigDecimal("4.000"), new BigDecimal("0.50"), new BigDecimal("0.50"),
                                                List.of()
                                        )
                                )
                        )
                ),
                new TranscriptDocument.GpaSummary(
                        new BigDecimal("3.875"),
                        new BigDecimal("4.125"),
                        new BigDecimal("18.50"),
                        new BigDecimal("18.50"),
                        37
                ),
                new TranscriptDocument.MmcSummary(
                        "On Track",
                        new BigDecimal("14.50"),
                        new BigDecimal("18.00"),
                        List.of(
                                new TranscriptDocument.MmcAreaRow(
                                        "Mathematics",
                                        new BigDecimal("4.00"),
                                        new BigDecimal("4.00"),
                                        new BigDecimal("0.00"),
                                        true,
                                        false
                                ),
                                new TranscriptDocument.MmcAreaRow(
                                        "English Language Arts",
                                        new BigDecimal("3.00"),
                                        new BigDecimal("4.00"),
                                        new BigDecimal("1.00"),
                                        false,
                                        false
                                )
                        )
                ),
                List.of(
                        new TranscriptDocument.AmendmentFootnote(
                                1,
                                LocalDate.of(2026, 2, 10),
                                "MTH-301",
                                "B+",
                                "A-",
                                "Grade recalculation approved after AP exam rubric review",
                                "Dr. M. Vance, Principal"
                        )
                ),
                new TranscriptDocument.RegistrarSignatureBlock(
                        "R. Sterling",
                        "District Registrar",
                        LocalDate.of(2026, 12, 13),
                        "VER-2026-AA-9941"
                )
        );
    }

    private static void assertValidPdfHeader(byte[] pdfBytes) {
        assertThat(pdfBytes).isNotNull().hasSizeGreaterThan(100);
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
    }

    private static String extractText(byte[] pdfBytes) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
            return new PDFTextStripper().getText(doc).replaceAll("\\s+", " ").strip();
        }
    }
}
